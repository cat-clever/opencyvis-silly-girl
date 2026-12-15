package ai.sillygirl.remoteim.dingtalk

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * DingTalk Stream Mode (v1.0) WebSocket long connection.
 *
 * Lifecycle:
 * 1. `POST /v1.0/gateway/connections/open` -> single-use `(endpoint, ticket)`
 * 2. Connect WebSocket to `wss://<endpoint>/connect?ticket=<ticket>`
 * 3. Reply with ACK JSON frames to `SYSTEM/ping` (echoing `data`),
 *    `SYSTEM/disconnect` (triggering immediate reconnect), and `CALLBACK` frames.
 * 4. Reconnect with exponential backoff on disconnect/failure, always fetching a
 *    fresh ticket since DingTalk tickets are single-use and expire after 90s.
 */
class DingTalkWsClient(
    private val api: DingTalkOpenApi,
    private val onMessage: suspend (DingTalkInbound) -> Unit
) {
    companion object {
        private const val TAG = "DingTalkWsClient"
        private const val DEDUP_CAPACITY = 128
        private val BACKOFF_MS = longArrayOf(2_000, 5_000, 10_000, 30_000, 60_000)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = ai.sillygirl.network.HttpClientProvider.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    private val reconnectLock = Any()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var connectJob: Job? = null

    @Volatile
    private var running = false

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
            _connected.value = true
            backoffIndex = 0
            Log.i(TAG, "DingTalk Stream WebSocket connected")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (generation != connectionGeneration) return
            scope.launch {
                if (generation == connectionGeneration) handleFrame(webSocket, text)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (generation != connectionGeneration) return
            Log.i(TAG, "DingTalk Stream WebSocket closed: $code $reason")
            handleSocketGone()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (generation != connectionGeneration) return
            Log.e(TAG, "DingTalk Stream WebSocket failure: ${t.message}")
            handleSocketGone()
        }
    }

    fun connect() {
        if (running) return
        running = true
        backoffIndex = 0
        launchConnect()
    }

    fun disconnect() {
        running = false
        connectionGeneration++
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
            runCatching { ws.cancel() }
        }
        _connected.value = false
    }

    fun onNetworkChanged() {
        if (!running) return
        Log.i(TAG, "Network changed; resetting DingTalk Stream connection")
        backoffIndex = 0
        _connected.value = false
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
        ai.sillygirl.network.HttpClientProvider.resetConnections()
        launchConnect()
    }

    private fun launchConnect() {
        connectJob?.cancel()
        connectJob = scope.launch {
            connectInternal()
        }
    }

    private suspend fun connectInternal() {
        if (!running) return

        val ticket = try {
            api.openStreamConnection()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open DingTalk stream connection, will retry", e)
            scheduleReconnect()
            return
        }

        if (!running) return

        val wsUrl = DingTalkProtocol.buildWsUrl(ticket.endpoint, ticket.ticket)
        Log.i(TAG, "Connecting to DingTalk Stream endpoint: ${ticket.endpoint}")

        connectionGeneration++
        val generation = connectionGeneration
        webSocket?.cancel()
        webSocket = client.newWebSocket(
            Request.Builder().url(wsUrl).build(),
            newListener(generation)
        )
    }

    private suspend fun handleFrame(socket: WebSocket, raw: String) {
        val json = try {
            JSONObject(raw)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed DingTalk frame: ${raw.take(200)}", e)
            return
        }

        val type = json.optString("type", "")
        val headers = json.optJSONObject("headers")
        val topic = headers?.optString("topic", "").orEmpty()
        val headerMessageId = headers?.optString("messageId", "").orEmpty()

        when (type) {
            DingTalkProtocol.TYPE_SYSTEM -> {
                when (topic) {
                    DingTalkProtocol.TOPIC_PING -> {
                        if (headerMessageId.isNotBlank()) {
                            val dataStr = json.optString("data", "{}")
                            val ack = DingTalkProtocol.buildAckFrame(headerMessageId, data = dataStr)
                            socket.send(ack.toString())
                            Log.v(TAG, "Responded to SYSTEM ping")
                        }
                    }
                    DingTalkProtocol.TOPIC_DISCONNECT -> {
                        Log.i(TAG, "DingTalk server requested disconnect; reconnecting")
                        if (headerMessageId.isNotBlank()) {
                            socket.send(DingTalkProtocol.buildAckFrame(headerMessageId).toString())
                        }
                        _connected.value = false
                        backoffIndex = 0
                        connectionGeneration++
                        socket.close(1000, "server disconnect")
                        scheduleReconnect()
                    }
                    else -> {
                        if (headerMessageId.isNotBlank()) {
                            socket.send(DingTalkProtocol.buildAckFrame(headerMessageId).toString())
                        }
                        Log.d(TAG, "Unhandled SYSTEM topic=$topic")
                    }
                }
            }

            DingTalkProtocol.TYPE_CALLBACK -> {
                // ACK immediately so DingTalk does not retry while the agent runs.
                if (headerMessageId.isNotBlank()) {
                    socket.send(DingTalkProtocol.buildAckFrame(headerMessageId).toString())
                }
                val inbound = DingTalkProtocol.parseInbound(json)
                if (inbound != null) {
                    val fresh = synchronized(recentMessageIds) {
                        recentMessageIds.add(inbound.messageId)
                    }
                    if (!fresh) {
                        Log.d(TAG, "Duplicate DingTalk message ignored: ${inbound.messageId}")
                        return
                    }
                    try {
                        onMessage(inbound)
                    } catch (e: Exception) {
                        Log.e(TAG, "Inbound handler failed", e)
                    }
                }
            }

            DingTalkProtocol.TYPE_EVENT -> {
                if (headerMessageId.isNotBlank()) {
                    socket.send(DingTalkProtocol.buildAckFrame(headerMessageId).toString())
                }
            }

            else -> Log.d(TAG, "Unhandled DingTalk frame type=$type topic=$topic")
        }
    }

    private fun handleSocketGone() {
        _connected.value = false
        if (!running) return
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (!running) return
        synchronized(reconnectLock) {
            if (reconnectJob?.isActive == true) return

            val delayMs = BACKOFF_MS[backoffIndex.coerceAtMost(BACKOFF_MS.lastIndex)]
            if (backoffIndex < BACKOFF_MS.lastIndex) backoffIndex++

            Log.i(TAG, "Reconnecting DingTalk Stream in ${delayMs}ms")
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
                if (running) launchConnect()
            }
        }
    }
}
