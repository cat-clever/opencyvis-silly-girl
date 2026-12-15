package ai.sillygirl.acp

import android.annotation.SuppressLint
import android.util.Log
import ai.sillygirl.engine.DebugLogBuffer
import ai.sillygirl.engine.SubAgentResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URI
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

sealed class AcpEvent {
    data class Connected(val agentLabel: String, val sessionId: String) : AcpEvent()
    data class MessageChunk(val text: String) : AcpEvent()
    data class ThoughtChunk(val text: String) : AcpEvent()
    data class ToolUpdate(val title: String, val isNewCall: Boolean) : AcpEvent()
    data class PermissionRequested(val prompt: AcpProtocol.PermissionPrompt) : AcpEvent()
    data class TurnFinished(val stopReason: String) : AcpEvent()
    data class Error(val message: String) : AcpEvent()
    data class Disconnected(val reason: String) : AcpEvent()
}

enum class AcpConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    BUSY,
}

data class AcpProgress(
    val kind: Kind,
    val message: String,
    val toolCalls: Int = 0,
    val outputChars: Int = 0,
) {
    enum class Kind {
        STATUS,
        THOUGHT,
        TOOL,
        OUTPUT,
    }
}

/**
 * Long-lived interactive ACP WebSocket session for [AcpConsoleActivity].
 * Supports multi-turn conversation, streaming updates, manual or automatic
 * permission approval, and mid-turn cancellation.
 */
class AcpInteractiveSession(
    private val server: AcpServerConfig,
    private val httpClient: OkHttpClient = AcpClient.httpClientFor(server),
) {
    companion object {
        private const val TAG = "AcpInteractiveSession"
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val TURN_TIMEOUT_MS = 10 * 60_000L
    }

    private val _state = MutableStateFlow(AcpConnectionState.DISCONNECTED)
    val state: StateFlow<AcpConnectionState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<AcpEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<AcpEvent> = _events.asSharedFlow()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var socketOpened = false
    @Volatile
    private var sessionId: String? = null
    @Volatile
    private var firstTurnSent = false
    @Volatile
    var autoApprove: Boolean = server.autoApprove

    private val reqIdGen = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()

    suspend fun connect(): String {
        val url = server.url.trim()
        require(url.startsWith("ws://") || url.startsWith("wss://")) {
            "URL must start with ws:// or wss://"
        }
        close()
        _state.value = AcpConnectionState.CONNECTING

        val openDeferred = CompletableDeferred<Unit>()
        val reqBuilder = Request.Builder().url(url)
        if (server.token.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${server.token.trim()}")
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (webSocket != null && ws !== webSocket) {
                    runCatching { ws.close(1000, "stale") }
                    return
                }
                webSocket = ws
                socketOpened = true
                openDeferred.complete(Unit)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== webSocket) return
                for (rawLine in text.lineSequence()) {
                    val line = rawLine.trim()
                    if (line.isNotEmpty()) handleLine(ws, line)
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val detail = buildString {
                    if (response != null) append("HTTP ${response.code}: ")
                    append(t.message ?: t.javaClass.simpleName)
                }
                val err = IllegalStateException(detail, t)
                openDeferred.completeExceptionally(err)
                if (ws !== webSocket) return
                socketOpened = false
                failAllPending(err)
                _state.value = AcpConnectionState.DISCONNECTED
                _events.tryEmit(AcpEvent.Error(detail))
                _events.tryEmit(AcpEvent.Disconnected(detail))
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                val detail = reason.ifBlank { "closed ($code)" }
                val err = IllegalStateException("ACP connection closed: $detail")
                openDeferred.completeExceptionally(err)
                if (ws !== webSocket) return
                socketOpened = false
                failAllPending(err)
                _state.value = AcpConnectionState.DISCONNECTED
                _events.tryEmit(AcpEvent.Disconnected(detail))
            }
        }

        val ws = httpClient.newWebSocket(reqBuilder.build(), listener)
        webSocket = ws

        return try {
            withTimeout(CONNECT_TIMEOUT_MS) {
                val t0 = System.currentTimeMillis()
                openDeferred.await()
                val wsMs = System.currentTimeMillis() - t0

                val t1 = System.currentTimeMillis()
                val initResult = sendRequest(AcpProtocol.buildInitializeRequest(nextId()))
                val initMs = System.currentTimeMillis() - t1
                val agentLabel = AcpProtocol.formatAgentInfo(initResult)

                val t2 = System.currentTimeMillis()
                val newSession = sendRequest(AcpProtocol.buildSessionNewRequest(nextId(), server.cwd))
                val newSessionMs = System.currentTimeMillis() - t2
                val sid = newSession.optString("sessionId")
                if (sid.isBlank()) throw IllegalStateException("ACP server returned no sessionId")
                sessionId = sid
                firstTurnSent = false
                _state.value = AcpConnectionState.CONNECTED
                val totalMs = System.currentTimeMillis() - t0
                DebugLogBuffer.i(
                    TAG,
                    "Connected [${server.name}]: $agentLabel (ws=${wsMs}ms init=${initMs}ms session=${newSessionMs}ms total=${totalMs}ms)"
                )
                _events.tryEmit(AcpEvent.Connected(agentLabel, sid))
                agentLabel
            }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    suspend fun connectSerialized(): String {
        val mutex = AcpClient.mutexFor(server.url)
        if (_state.value == AcpConnectionState.DISCONNECTED) {
            _state.value = AcpConnectionState.CONNECTING
        }
        return try {
            mutex.withLock {
                if (webSocket != null &&
                    sessionId != null &&
                    (_state.value == AcpConnectionState.CONNECTED || _state.value == AcpConnectionState.BUSY)
                ) {
                    return@withLock sessionId ?: ""
                }
                connect()
            }
        } catch (e: CancellationException) {
            if (webSocket == null && _state.value == AcpConnectionState.CONNECTING) {
                _state.value = AcpConnectionState.DISCONNECTED
            }
            throw e
        } catch (e: Exception) {
            if (webSocket == null && _state.value == AcpConnectionState.CONNECTING) {
                _state.value = AcpConnectionState.DISCONNECTED
            }
            throw e
        }
    }

    suspend fun startNewSession(): String {
        val ws = webSocket
        if (ws == null || _state.value == AcpConnectionState.DISCONNECTED) {
            return connect()
        }
        val newSession = withTimeout(CONNECT_TIMEOUT_MS) {
            sendRequest(AcpProtocol.buildSessionNewRequest(nextId(), server.cwd))
        }
        val sid = newSession.optString("sessionId")
        if (sid.isBlank()) throw IllegalStateException("ACP server returned no sessionId")
        sessionId = sid
        firstTurnSent = false
        _state.value = AcpConnectionState.CONNECTED
        return sid
    }

    suspend fun startNewSessionSerialized(): String {
        val mutex = AcpClient.mutexFor(server.url)
        if (_state.value == AcpConnectionState.DISCONNECTED) {
            _state.value = AcpConnectionState.CONNECTING
        }
        return try {
            mutex.withLock {
                if (webSocket == null || _state.value == AcpConnectionState.DISCONNECTED ||
                    _state.value == AcpConnectionState.CONNECTING
                ) {
                    connect()
                } else {
                    startNewSession()
                }
            }
        } catch (e: CancellationException) {
            if (webSocket == null && _state.value == AcpConnectionState.CONNECTING) {
                _state.value = AcpConnectionState.DISCONNECTED
            }
            throw e
        } catch (e: Exception) {
            if (webSocket == null && _state.value == AcpConnectionState.CONNECTING) {
                _state.value = AcpConnectionState.DISCONNECTED
            }
            throw e
        }
    }

    suspend fun sendPromptSerialized(userText: String): String {
        val mutex = AcpClient.mutexFor(server.url)
        if (_state.value == AcpConnectionState.DISCONNECTED) {
            _state.value = AcpConnectionState.CONNECTING
        }
        return try {
            mutex.withLock {
                if (webSocket == null || sessionId == null ||
                    _state.value == AcpConnectionState.DISCONNECTED ||
                    _state.value == AcpConnectionState.CONNECTING
                ) {
                    connect()
                }
                sendPrompt(userText)
            }
        } catch (e: CancellationException) {
            if (webSocket == null && _state.value == AcpConnectionState.CONNECTING) {
                _state.value = AcpConnectionState.DISCONNECTED
            }
            throw e
        } catch (e: Exception) {
            if (webSocket == null && _state.value == AcpConnectionState.CONNECTING) {
                _state.value = AcpConnectionState.DISCONNECTED
            }
            throw e
        }
    }

    suspend fun sendPrompt(userText: String): String {
        val sid = sessionId ?: throw IllegalStateException("Not connected to ACP server")
        val prompt = if (!firstTurnSent && server.instructions.isNotBlank()) {
            firstTurnSent = true
            AcpProtocol.composeTaskPrompt(server.instructions, userText)
        } else {
            firstTurnSent = true
            userText
        }
        _state.value = AcpConnectionState.BUSY
        return try {
            val result = withTimeout(TURN_TIMEOUT_MS) {
                sendRequest(AcpProtocol.buildSessionPromptRequest(nextId(), sid, prompt))
            }
            val stopReason = result.optString("stopReason", "end_turn")
            _state.value = AcpConnectionState.CONNECTED
            _events.tryEmit(AcpEvent.TurnFinished(stopReason))
            stopReason
        } catch (e: CancellationException) {
            cancelCurrentTurn()
            _state.value = if (webSocket != null) AcpConnectionState.CONNECTED else AcpConnectionState.DISCONNECTED
            throw e
        } catch (e: Exception) {
            if (_state.value == AcpConnectionState.BUSY) {
                _state.value = AcpConnectionState.CONNECTED
            }
            _events.tryEmit(AcpEvent.Error(e.message ?: e.javaClass.simpleName))
            throw e
        }
    }

    fun cancelCurrentTurn() {
        val sid = sessionId ?: return
        val ws = webSocket ?: return
        runCatching { ws.send(AcpProtocol.buildSessionCancelNotification(sid)) }
    }

    fun respondPermission(requestId: Any, optionId: String?) {
        val ws = webSocket ?: return
        val payload = if (optionId != null) {
            AcpProtocol.buildPermissionResponseSelected(requestId, optionId)
        } else {
            AcpProtocol.buildPermissionResponseCancelled(requestId)
        }
        ws.send(payload)
    }

    fun close() {
        val ws = webSocket
        val wasOpened = socketOpened
        webSocket = null
        socketOpened = false
        sessionId = null
        failAllPending(IllegalStateException("Session closed"))
        if (ws != null) {
            runCatching {
                if (wasOpened) {
                    ws.close(1000, "closed")
                } else {
                    // Abort an in-flight handshake immediately so it cannot complete
                    // late on the bridge and kick a newer client.
                    ws.cancel()
                }
            }
        }
        _state.value = AcpConnectionState.DISCONNECTED
    }

    private fun nextId(): Int = reqIdGen.incrementAndGet()

    private suspend fun sendRequest(payload: String): JSONObject {
        val ws = webSocket ?: throw IllegalStateException("ACP WebSocket is not connected")
        val id = JSONObject(payload).getInt("id")
        val deferred = CompletableDeferred<JSONObject>()
        pending[id] = deferred
        if (!ws.send(payload)) {
            pending.remove(id)
            throw IllegalStateException("Failed to send ACP frame")
        }
        return deferred.await()
    }

    private fun handleLine(ws: WebSocket, line: String) {
        val msg = try {
            JSONObject(line)
        } catch (_: Exception) {
            return
        }
        val method = msg.optString("method")
        val hasId = msg.has("id") && !msg.isNull("id")

        if (method.isNotEmpty() && hasId) {
            val reqId = msg.get("id")
            if (method == "session/request_permission") {
                val params = msg.optJSONObject("params")
                if (autoApprove) {
                    ws.send(AcpProtocol.buildPermissionResponse(reqId, params, autoApprove = true))
                } else {
                    val prompt = AcpProtocol.parsePermissionPrompt(reqId, params)
                    _events.tryEmit(AcpEvent.PermissionRequested(prompt))
                }
            } else {
                val errReply = JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", reqId)
                    put("error", JSONObject().apply {
                        put("code", -32601)
                        put("message", "Method not supported: $method")
                    })
                }.toString()
                ws.send(errReply)
            }
            return
        }

        if (method.isNotEmpty() && !hasId) {
            if (method == "session/update") {
                val params = msg.optJSONObject("params")
                AcpProtocol.extractMessageChunk(params)?.let {
                    _events.tryEmit(AcpEvent.MessageChunk(it))
                }
                AcpProtocol.extractThoughtChunk(params)?.let {
                    _events.tryEmit(AcpEvent.ThoughtChunk(it))
                }
                AcpProtocol.extractToolCallTitle(params)?.let { title ->
                    _events.tryEmit(AcpEvent.ToolUpdate(title, AcpProtocol.isNewToolCall(params)))
                }
            }
            return
        }

        if (hasId) {
            val id = msg.optInt("id", -1)
            val deferred = pending.remove(id) ?: return
            val error = msg.optJSONObject("error")
            if (error != null) {
                val code = error.optInt("code", -1)
                val errMsg = error.optString("message", "ACP error")
                deferred.completeExceptionally(IllegalStateException("ACP error ($code): $errMsg"))
            } else {
                deferred.complete(msg.optJSONObject("result") ?: JSONObject())
            }
        }
    }

    private fun failAllPending(err: Throwable) {
        val keys = pending.keys().toList()
        for (k in keys) {
            pending.remove(k)?.completeExceptionally(err)
        }
    }
}

/**
 * Stateless helper for one-shot connection tests and main-agent task delegation.
 */
class AcpClient(
    private val httpClient: OkHttpClient? = null,
) {
    companion object {
        private const val TAG = "AcpClient"
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val MAX_RESULT_CHARS = 8_000
        private const val REPLACED_RETRY_DELAY_MS = 500L

        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .build()
        }

        private val trustAllManager: X509TrustManager by lazy {
            @SuppressLint("CustomX509TrustManager")
            object : X509TrustManager {
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

                @SuppressLint("TrustAllX509TrustManager")
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        }

        private val insecureSslSocketFactory: SSLSocketFactory by lazy {
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf<TrustManager>(trustAllManager), SecureRandom())
            sslContext.socketFactory
        }

        private val insecureHttpClient: OkHttpClient by lazy {
            applySelfSignedTrust(sharedHttpClient.newBuilder()).build()
        }

        private fun applySelfSignedTrust(builder: OkHttpClient.Builder): OkHttpClient.Builder =
            builder
                .sslSocketFactory(insecureSslSocketFactory, trustAllManager)
                .hostnameVerifier { _, _ -> true }

        private val serverMutexes = ConcurrentHashMap<String, Mutex>()

        internal fun mutexFor(wsUrl: String): Mutex =
            serverMutexes.computeIfAbsent(wsUrl.trim()) { Mutex() }

        internal fun isReplacedByNewerClientError(error: Throwable): Boolean {
            val msg = error.message ?: return false
            return msg.contains("replaced by newer client", ignoreCase = true)
        }

        fun defaultHttpClient(): OkHttpClient = sharedHttpClient

        fun httpClientFor(server: AcpServerConfig): OkHttpClient =
            if (server.allowSelfSignedCert) insecureHttpClient else sharedHttpClient

        /**
         * Derives the bridge `/health` HTTP(S) URL from an ACP `ws://` or `wss://` URL.
         */
        fun healthCheckUrl(wsUrl: String): String? {
            val uri = parseWsUri(wsUrl) ?: return null
            val httpScheme = if (uri.scheme.equals("wss", ignoreCase = true)) "https" else "http"
            val authority = uri.rawAuthority?.takeIf { it.isNotBlank() } ?: return null
            return "$httpScheme://$authority/health"
        }

        /**
         * Converts an ACP `ws://` or `wss://` URL to its matching `http://` or `https://` URL.
         */
        fun httpEndpointUrl(wsUrl: String): String? {
            val uri = parseWsUri(wsUrl) ?: return null
            val httpScheme = if (uri.scheme.equals("wss", ignoreCase = true)) "https" else "http"
            val authority = uri.rawAuthority?.takeIf { it.isNotBlank() } ?: return null
            val path = uri.rawPath.orEmpty().ifEmpty { "/" }
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            return "$httpScheme://$authority$path$query"
        }

        /**
         * HTTP status codes on a non-upgraded GET to the ACP WebSocket endpoint that
         * indicate the server is up and accepted our credentials (e.g. 426 Upgrade Required).
         */
        internal fun isEndpointProbeOnlineCode(code: Int): Boolean =
            code == 101 || code in 200..299 || code == 400 || code == 426

        /**
         * Lightweight, non-disruptive online check for a remote ACP server.
         * Prefers `/health` (does not disturb any active WebSocket session or spawn `agy acp`);
         * falls back to a plain HTTP GET on the ACP endpoint if `/health` returns 404/405.
         */
        suspend fun checkOnline(server: AcpServerConfig, probeClient: OkHttpClient): Boolean =
            withContext(Dispatchers.IO) {
                val effectiveClient = if (server.allowSelfSignedCert) {
                    applySelfSignedTrust(probeClient.newBuilder()).build()
                } else {
                    probeClient
                }
                val healthUrl = healthCheckUrl(server.url) ?: return@withContext false
                try {
                    val healthReq = Request.Builder().url(healthUrl).get().build()
                    val healthCode = effectiveClient.newCall(healthReq).execute().use { it.code }
                    if (healthCode in 200..299) return@withContext true
                    if (healthCode != 404 && healthCode != 405) return@withContext false
                } catch (_: Exception) {
                    return@withContext false
                }

                val endpointUrl = httpEndpointUrl(server.url) ?: return@withContext false
                try {
                    val reqBuilder = Request.Builder().url(endpointUrl).get()
                    val token = server.token.trim()
                    if (token.isNotEmpty()) {
                        reqBuilder.header("Authorization", "Bearer $token")
                    }
                    effectiveClient.newCall(reqBuilder.build()).execute().use { resp ->
                        isEndpointProbeOnlineCode(resp.code)
                    }
                } catch (_: Exception) {
                    false
                }
            }

        private fun parseWsUri(wsUrl: String): URI? {
            val trimmed = wsUrl.trim()
            if (!trimmed.startsWith("ws://", ignoreCase = true) &&
                !trimmed.startsWith("wss://", ignoreCase = true)
            ) {
                return null
            }
            return runCatching { URI(trimmed) }.getOrNull()
        }
    }

    data class ConnectionTestResult(
        val success: Boolean,
        val message: String,
    )

    suspend fun testConnection(
        url: String,
        token: String,
        allowSelfSignedCert: Boolean = false,
    ): ConnectionTestResult {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("ws://") && !cleanUrl.startsWith("wss://")) {
            return ConnectionTestResult(false, "URL must start with ws:// or wss://")
        }
        return mutexFor(cleanUrl).withLock {
            val probeConfig = AcpServerConfig(
                name = "probe",
                url = cleanUrl,
                token = token.trim(),
                allowSelfSignedCert = allowSelfSignedCert,
            )
            val session = AcpInteractiveSession(probeConfig, httpClient ?: httpClientFor(probeConfig))
            try {
                val label = withTimeout(CONNECT_TIMEOUT_MS) { session.connect() }
                ConnectionTestResult(true, "Connected: $label")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ConnectionTestResult(false, e.message ?: e.javaClass.simpleName)
            } finally {
                session.close()
            }
        }
    }

    suspend fun runTask(
        server: AcpServerConfig,
        task: String,
        onProgress: (suspend (AcpProgress) -> Unit)? = null,
    ): SubAgentResult {
        val mutex = mutexFor(server.url)
        if (mutex.isLocked) {
            runCatching {
                onProgress?.invoke(
                    AcpProgress(
                        kind = AcpProgress.Kind.STATUS,
                        message = "Waiting for active ACP session...",
                    )
                )
            }
        }
        return mutex.withLock {
            val maxAttempts = 2
            var lastError: Exception? = null
            var lastToolCalls = 0
            for (attempt in 1..maxAttempts) {
                val startedAt = System.currentTimeMillis()
                // Delegated runs from the main agent run headlessly, so autoApprove follows server setting
                val session = AcpInteractiveSession(server, httpClient ?: httpClientFor(server))
                val output = StringBuilder()
                val thoughtBuffer = StringBuilder()
                var toolCalls = 0

                try {
                    runCatching {
                        onProgress?.invoke(
                            AcpProgress(
                                kind = AcpProgress.Kind.STATUS,
                                message = "Connecting to ${server.name}...",
                            )
                        )
                    }
                    val agentLabel = session.connect()
                    runCatching {
                        onProgress?.invoke(
                            AcpProgress(
                                kind = AcpProgress.Kind.STATUS,
                                message = "Connected: $agentLabel",
                            )
                        )
                    }
                    val collector = coroutineScope {
                        val collectJob = launch {
                            session.events.collect { event ->
                                when (event) {
                                    is AcpEvent.MessageChunk -> {
                                        val chars = synchronized(output) {
                                            output.append(event.text)
                                            output.length
                                        }
                                        synchronized(thoughtBuffer) { thoughtBuffer.setLength(0) }
                                        runCatching {
                                            onProgress?.invoke(
                                                AcpProgress(
                                                    kind = AcpProgress.Kind.OUTPUT,
                                                    message = "",
                                                    toolCalls = toolCalls,
                                                    outputChars = chars,
                                                )
                                            )
                                        }
                                    }
                                    is AcpEvent.ThoughtChunk -> {
                                        val snippet = synchronized(thoughtBuffer) {
                                            thoughtBuffer.append(event.text)
                                            if (thoughtBuffer.length > 600) {
                                                thoughtBuffer.delete(0, thoughtBuffer.length - 600)
                                            }
                                            thoughtBuffer.toString().trim()
                                        }
                                        if (snippet.isNotEmpty()) {
                                            val chars = synchronized(output) { output.length }
                                            runCatching {
                                                onProgress?.invoke(
                                                    AcpProgress(
                                                        kind = AcpProgress.Kind.THOUGHT,
                                                        message = snippet,
                                                        toolCalls = toolCalls,
                                                        outputChars = chars,
                                                    )
                                                )
                                            }
                                        }
                                    }
                                    is AcpEvent.ToolUpdate -> {
                                        if (event.isNewCall) toolCalls++
                                        synchronized(thoughtBuffer) { thoughtBuffer.setLength(0) }
                                        val chars = synchronized(output) { output.length }
                                        runCatching {
                                            onProgress?.invoke(
                                                AcpProgress(
                                                    kind = AcpProgress.Kind.TOOL,
                                                    message = event.title,
                                                    toolCalls = toolCalls,
                                                    outputChars = chars,
                                                )
                                            )
                                        }
                                    }
                                    is AcpEvent.PermissionRequested -> {
                                        // Headless delegation cannot prompt interactively: obey server.autoApprove
                                        val optId = AcpProtocol.selectPermissionOptionId(
                                            event.prompt.options,
                                            server.autoApprove,
                                        )
                                        session.respondPermission(event.prompt.requestId, optId)
                                        val decision = if (optId != null) "auto-approved" else "rejected"
                                        val chars = synchronized(output) { output.length }
                                        runCatching {
                                            onProgress?.invoke(
                                                AcpProgress(
                                                    kind = AcpProgress.Kind.TOOL,
                                                    message = "${event.prompt.title} ($decision)",
                                                    toolCalls = toolCalls,
                                                    outputChars = chars,
                                                )
                                            )
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        }
                        try {
                            session.sendPrompt(task)
                        } finally {
                            collectJob.cancel()
                        }
                    }
                    val elapsedMs = System.currentTimeMillis() - startedAt
                    val text = synchronized(output) { output.toString().trim() }
                    DebugLogBuffer.i(
                        TAG,
                        "ACP [${server.name}] delegated done in ${elapsedMs}ms: stopReason=$collector toolCalls=$toolCalls chars=${text.length}"
                    )
                    val summary = text.ifBlank {
                        "Remote ACP agent completed (stopReason=$collector, no text output)."
                    }.let {
                        if (it.length > MAX_RESULT_CHARS) it.take(MAX_RESULT_CHARS) + "\n...[truncated]" else it
                    }
                    val ok = collector != "cancelled" && collector != "error"
                    return@withLock SubAgentResult(
                        agentName = server.name,
                        success = ok,
                        summary = summary,
                        steps = 1,
                        toolCalls = toolCalls,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    lastToolCalls = toolCalls
                    val hasPartialProgress = synchronized(output) { output.isNotEmpty() } || toolCalls > 0
                    if (attempt < maxAttempts && !hasPartialProgress && isReplacedByNewerClientError(e)) {
                        DebugLogBuffer.w(
                            TAG,
                            "ACP [${server.name}] connection replaced before output; retrying once in ${REPLACED_RETRY_DELAY_MS}ms"
                        )
                        delay(REPLACED_RETRY_DELAY_MS)
                        continue
                    }
                    break
                } finally {
                    session.close()
                }
            }

            val err = lastError
            val msg = "ACP error (${server.name}): ${err?.message ?: err?.javaClass?.simpleName ?: "Unknown error"}"
            Log.w(TAG, msg, err)
            DebugLogBuffer.w(TAG, msg)
            SubAgentResult(
                agentName = server.name,
                success = false,
                summary = msg,
                steps = 1,
                toolCalls = lastToolCalls,
            )
        }
    }
}
