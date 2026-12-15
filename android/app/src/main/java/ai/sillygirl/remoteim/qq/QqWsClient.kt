package ai.sillygirl.remoteim.qq

import android.util.Log
import ai.sillygirl.network.HttpClientProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * QQ official-bot WebSocket long connection.
 *
 * Lifecycle: get gateway URL -> connect -> receive Hello (op 10) -> send
 * Identify (op 2) or Resume (op 6) -> heartbeat (op 1) until closed.
 * All events are text JSON frames.
 */
class QqWsClient internal constructor(
    private val tokenProvider: suspend (forceRefresh: Boolean) -> String,
    private val gatewayUrlProvider: suspend () -> String,
    private val onMessage: suspend (QqInbound) -> Unit,
    private val socketFactory: (String, WebSocketListener) -> WebSocket,
    private val backoffMs: LongArray = BACKOFF_MS,
    private val handshakeTimeoutMs: Long = HANDSHAKE_TIMEOUT_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onResetConnections: () -> Unit = { HttpClientProvider.resetConnections() }
) {
    constructor(
        api: QqOpenApi,
        onMessage: suspend (QqInbound) -> Unit
    ) : this(
        tokenProvider = { forceRefresh -> api.getAccessToken(forceRefresh) },
        gatewayUrlProvider = { api.getGatewayUrl() },
        onMessage = onMessage,
        socketFactory = defaultSocketFactory()
    )

    companion object {
        private const val TAG = "QqWsClient"
        private const val DEDUP_CAPACITY = 128
        private const val HANDSHAKE_TIMEOUT_MS = 20_000L
        private val BACKOFF_MS = longArrayOf(2_000, 5_000, 10_000, 30_000, 60_000)

        /** Close codes that must not be retried. */
        private val FATAL_CLOSE_CODES = setOf(
            4001, 4002, 4010, 4011, 4012, 4013, 4014, 4914, 4915
        )

        /** Close codes that require a fresh Identify (session is no longer valid). */
        private val SESSION_RESET_CODES = setOf(4004, 4006, 4007, 4009)

        private fun defaultSocketFactory(): (String, WebSocketListener) -> WebSocket {
            val client = HttpClientProvider.newBuilder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .build()
            return { url, listener ->
                client.newWebSocket(Request.Builder().url(url).build(), listener)
            }
        }
    }

    private val reconnectLock = Any()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var heartbeatJob: Job? = null

    @Volatile
    private var handshakeTimeoutJob: Job? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var connectJob: Job? = null

    @Volatile
    private var running = false

    @Volatile
    private var fatal = false

    @Volatile
    private var currentToken: String = ""

    @Volatile
    private var forceTokenRefresh = false

    @Volatile
    private var sessionId: String? = null

    @Volatile
    private var lastSeq: Long? = null

    @Volatile
    private var attemptingResume = false

    @Volatile
    private var heartbeatIntervalMs: Long = 45_000L

    @Volatile
    private var awaitingHeartbeatAck = false

    @Volatile
    private var backoffIndex = 0

    /** Incremented per connection so late callbacks from old sockets are ignored. */
    @Volatile
    private var connectionGeneration = 0

    private val recentMessageIds: MutableSet<String> = Collections.newSetFromMap(
        object : LinkedHashMap<String, Boolean>(DEDUP_CAPACITY, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
                return size > DEDUP_CAPACITY
            }
        }
    )

    private fun newListener(generation: Int) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (generation != connectionGeneration) return
            Log.i(TAG, "WebSocket connected, waiting for Hello")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (generation != connectionGeneration) return
            scope.launch {
                if (generation == connectionGeneration) handlePayload(text)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (generation != connectionGeneration) return
            Log.i(TAG, "WebSocket closed: $code $reason")
            handleSocketGone(code)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (generation != connectionGeneration) return
            Log.e(TAG, "WebSocket failure: ${t.message}")
            handleSocketGone(response?.code ?: -1)
        }
    }

    fun connect() {
        if (running) return
        running = true
        fatal = false
        backoffIndex = 0
        launchConnect()
    }

    fun disconnect() {
        running = false
        connectionGeneration++
        stopHeartbeat()
        stopHandshakeTimeout()
        synchronized(reconnectLock) {
            reconnectJob?.cancel()
            reconnectJob = null
        }
        connectJob?.cancel()
        connectJob = null
        val ws = webSocket
        webSocket = null
        if (ws != null) {
            runCatching { ws.close(1000, "disconnect") }
            // Cancel immediately after close so a dead/half-open TCP socket never lingers for 60s.
            runCatching { ws.cancel() }
        }
        sessionId = null
        lastSeq = null
        attemptingResume = false
        _connected.value = false
    }

    /**
     * Triggered when the device's active network changes (e.g. Wi-Fi <-> cellular or
     * recovery from outage). Drops any stale socket / backoff timer and reconnects
     * immediately, preserving session state so Resume can succeed if still valid.
     */
    fun onNetworkChanged() {
        if (!running || fatal) return
        Log.i(TAG, "Network changed; resetting QQ gateway connection")
        backoffIndex = 0
        _connected.value = false
        stopHeartbeat()
        stopHandshakeTimeout()
        synchronized(reconnectLock) {
            reconnectJob?.cancel()
            reconnectJob = null
        }
        connectJob?.cancel()
        connectJob = null
        connectionGeneration++
        val ws = webSocket
        webSocket = null
        if (ws != null) {
            runCatching { ws.cancel() }
        }
        onResetConnections()
        launchConnect()
    }

    private fun launchConnect() {
        connectJob?.cancel()
        connectJob = scope.launch {
            connectInternal()
        }
    }

    private suspend fun connectInternal() {
        if (!running || fatal) return

        val refresh = forceTokenRefresh
        val token = try {
            tokenProvider(refresh)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get access token, will retry", e)
            onResetConnections()
            scheduleReconnect()
            return
        }
        val url = try {
            gatewayUrlProvider()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get gateway URL, will retry", e)
            onResetConnections()
            scheduleReconnect()
            return
        }

        if (!running || fatal) return

        currentToken = token
        forceTokenRefresh = false
        Log.i(TAG, "Connecting to QQ gateway: $url")

        connectionGeneration++
        val generation = connectionGeneration
        val oldSocket = webSocket
        webSocket = null
        oldSocket?.cancel()

        startHandshakeTimeout(generation)
        webSocket = try {
            socketFactory(url, newListener(generation))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open QQ WebSocket, will retry", e)
            stopHandshakeTimeout()
            onResetConnections()
            scheduleReconnect()
            null
        }
    }

    private suspend fun handlePayload(raw: String) {
        val json = try {
            JSONObject(raw)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed frame: ${raw.take(200)}", e)
            return
        }

        when (val op = json.optInt("op", -1)) {
            QqProtocol.OP_HELLO -> handleHello(json)
            QqProtocol.OP_HEARTBEAT_ACK -> {
                awaitingHeartbeatAck = false
                Log.v(TAG, "Heartbeat ACK")
            }
            QqProtocol.OP_DISPATCH -> handleDispatch(json)
            QqProtocol.OP_RECONNECT -> {
                Log.i(TAG, "Server requested reconnect")
                _connected.value = false
                stopHeartbeat()
                stopHandshakeTimeout()
                backoffIndex = 0
                connectionGeneration++
                webSocket?.cancel()
                webSocket = null
                scheduleReconnect()
            }
            QqProtocol.OP_INVALID_SESSION -> {
                Log.w(TAG, "Invalid session, re-identifying")
                _connected.value = false
                stopHeartbeat()
                stopHandshakeTimeout()
                sessionId = null
                lastSeq = null
                attemptingResume = false
                forceTokenRefresh = true
                backoffIndex = 0
                connectionGeneration++
                webSocket?.cancel()
                webSocket = null
                scheduleReconnect()
            }
            else -> Log.d(TAG, "Unhandled op=$op")
        }
    }

    private fun handleHello(json: JSONObject) {
        val interval = json.optJSONObject("d")
            ?.optLong("heartbeat_interval", 45_000L)
            ?: 45_000L
        heartbeatIntervalMs = interval.coerceAtLeast(1_000L)
        Log.i(TAG, "Hello received, heartbeat=${heartbeatIntervalMs}ms")

        val sid = sessionId
        val seq = lastSeq
        val frame = if (sid != null && seq != null) {
            attemptingResume = true
            Log.i(TAG, "Resuming session $sid at seq=$seq")
            QqProtocol.buildResume(currentToken, sid, seq)
        } else {
            attemptingResume = false
            Log.i(TAG, "Sending Identify")
            QqProtocol.buildIdentify(
                accessToken = currentToken,
                device = android.os.Build.MODEL ?: "android"
            )
        }
        webSocket?.send(frame.toString())
        startHeartbeat()
    }

    private suspend fun handleDispatch(json: JSONObject) {
        json.optLong("s", -1L).takeIf { it >= 0 }?.let { lastSeq = it }

        val eventType = json.optString("t", "")
        when (eventType) {
            QqProtocol.EVENT_READY -> {
                sessionId = json.optJSONObject("d")?.optString("session_id")?.ifBlank { null }
                onConnected()
            }
            QqProtocol.EVENT_RESUMED -> onConnected()
            else -> {
                val inbound = QqProtocol.parseInbound(eventType, json.optJSONObject("d"))
                if (inbound != null) {
                    val fresh = synchronized(recentMessageIds) {
                        recentMessageIds.add(inbound.messageId)
                    }
                    if (!fresh) {
                        Log.d(TAG, "Duplicate message ignored: ${inbound.messageId}")
                        return
                    }
                    try {
                        onMessage(inbound)
                    } catch (e: Exception) {
                        Log.e(TAG, "Inbound handler failed", e)
                    }
                }
            }
        }
    }

    private fun onConnected() {
        stopHandshakeTimeout()
        attemptingResume = false
        forceTokenRefresh = false
        _connected.value = true
        backoffIndex = 0
        Log.i(TAG, "QQ gateway ready")
    }

    private fun startHandshakeTimeout(generation: Int) {
        stopHandshakeTimeout()
        handshakeTimeoutJob = scope.launch {
            delay(handshakeTimeoutMs)
            if (!running || generation != connectionGeneration || _connected.value) return@launch
            Log.w(TAG, "QQ gateway handshake timed out (${handshakeTimeoutMs}ms) — reconnecting")
            if (attemptingResume) {
                Log.w(TAG, "Resume handshake timed out, clearing session for fresh Identify")
                sessionId = null
                lastSeq = null
                attemptingResume = false
            }
            stopHeartbeat()
            connectionGeneration++
            webSocket?.cancel()
            webSocket = null
            onResetConnections()
            scheduleReconnect()
        }
    }

    private fun stopHandshakeTimeout() {
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = null
    }

    private fun startHeartbeat() {
        stopHeartbeat()
        awaitingHeartbeatAck = false
        heartbeatJob = scope.launch {
            while (isActive && running) {
                delay(heartbeatIntervalMs)
                if (!running) break
                if (awaitingHeartbeatAck) {
                    Log.w(TAG, "Heartbeat ACK timeout — zombie QQ connection, reconnecting")
                    _connected.value = false
                    awaitingHeartbeatAck = false
                    stopHandshakeTimeout()
                    connectionGeneration++
                    webSocket?.cancel()
                    webSocket = null
                    onResetConnections()
                    scheduleReconnect()
                    break
                }
                awaitingHeartbeatAck = true
                val sent = webSocket?.send(QqProtocol.buildHeartbeat(lastSeq).toString()) == true
                if (!sent) {
                    Log.w(TAG, "Failed to send heartbeat — reconnecting")
                    _connected.value = false
                    awaitingHeartbeatAck = false
                    stopHandshakeTimeout()
                    connectionGeneration++
                    webSocket?.cancel()
                    webSocket = null
                    onResetConnections()
                    scheduleReconnect()
                    break
                }
            }
        }
    }

    private fun stopHeartbeat() {
        awaitingHeartbeatAck = false
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun handleSocketGone(code: Int) {
        _connected.value = false
        stopHeartbeat()
        stopHandshakeTimeout()
        webSocket = null

        if (!running) return

        if (code in FATAL_CLOSE_CODES) {
            Log.e(TAG, "Fatal QQ gateway close code $code, stopping")
            fatal = true
            running = false
            return
        }

        if (code == 4004) {
            Log.w(TAG, "Auth failed (code 4004), forcing token refresh and re-identify")
            forceTokenRefresh = true
            sessionId = null
            lastSeq = null
            attemptingResume = false
        } else if (code in SESSION_RESET_CODES || attemptingResume) {
            Log.w(TAG, "Session invalidated (code=$code, attemptingResume=$attemptingResume), will re-identify")
            sessionId = null
            lastSeq = null
            attemptingResume = false
        }

        onResetConnections()
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (!running || fatal) return
        synchronized(reconnectLock) {
            if (reconnectJob?.isActive == true) return

            val delayMs = backoffMs[backoffIndex.coerceAtMost(backoffMs.lastIndex)]
            if (backoffIndex < backoffMs.lastIndex) backoffIndex++

            Log.i(TAG, "Reconnecting in ${delayMs}ms")
            reconnectJob = scope.launch {
                try {
                    delay(delayMs)
                } finally {
                    synchronized(reconnectLock) {
                        if (reconnectJob === coroutineContext[Job]) {
                            reconnectJob = null
                        }
                    }
                }
                if (running && !fatal) launchConnect()
            }
        }
    }
}
