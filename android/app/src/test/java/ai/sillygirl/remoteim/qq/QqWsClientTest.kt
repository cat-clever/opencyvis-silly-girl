package ai.sillygirl.remoteim.qq

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QqWsClientTest {

    private class FakeWebSocket(
        val url: String,
        val listener: WebSocketListener
    ) : WebSocket {
        val sentFrames = mutableListOf<String>()
        var cancelled = false
        var closed = false

        override fun request(): Request = Request.Builder().url(url).build()
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean {
            if (cancelled || closed) return false
            sentFrames.add(text)
            return true
        }
        override fun send(bytes: ByteString): Boolean = !cancelled && !closed
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }
        override fun cancel() {
            cancelled = true
        }
    }

    private fun helloFrame(intervalMs: Long = 30_000L): String =
        JSONObject()
            .put("op", QqProtocol.OP_HELLO)
            .put("d", JSONObject().put("heartbeat_interval", intervalMs))
            .toString()

    private fun readyFrame(sessionId: String = "sess-1", seq: Long = 1L): String =
        JSONObject()
            .put("op", QqProtocol.OP_DISPATCH)
            .put("t", QqProtocol.EVENT_READY)
            .put("s", seq)
            .put("d", JSONObject().put("session_id", sessionId))
            .toString()

    @Test
    fun `keeps retrying when token fetch fails repeatedly during reconnect`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wsScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeWebSocket>()
        var tokenAttempts = 0

        val client = QqWsClient(
            tokenProvider = {
                tokenAttempts++
                if (tokenAttempts <= 3) throw IOException("temporary network outage #$tokenAttempts")
                "tok-ok"
            },
            gatewayUrlProvider = { "wss://example.test/ws" },
            onMessage = {},
            socketFactory = { url, listener ->
                FakeWebSocket(url, listener).also { sockets.add(it) }
            },
            backoffMs = longArrayOf(100L, 200L, 400L),
            handshakeTimeoutMs = 5_000L,
            scope = wsScope,
            onResetConnections = {}
        )

        client.connect()
        wsScope.runCurrent()
        assertEquals(1, tokenAttempts)
        assertEquals(0, sockets.size)

        // Previously, attempt #2 failed inside reconnectJob while reconnectJob.isActive == true,
        // causing scheduleReconnect() to silently return and leave QQ permanently dead.
        wsScope.advanceTimeBy(100L)
        wsScope.runCurrent()
        assertEquals(2, tokenAttempts)
        assertEquals(0, sockets.size)

        wsScope.advanceTimeBy(200L)
        wsScope.runCurrent()
        assertEquals(3, tokenAttempts)
        assertEquals(0, sockets.size)

        wsScope.advanceTimeBy(400L)
        wsScope.runCurrent()
        assertEquals(4, tokenAttempts)
        assertEquals(1, sockets.size)

        sockets.last().listener.onMessage(sockets.last(), helloFrame())
        wsScope.runCurrent()
        sockets.last().listener.onMessage(sockets.last(), readyFrame())
        wsScope.runCurrent()
        assertTrue(client.connected.value)

        client.disconnect()
    }

    @Test
    fun `reconnects when gateway handshake times out without Hello or Ready`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wsScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeWebSocket>()
        var resetCalls = 0

        val client = QqWsClient(
            tokenProvider = { "tok-1" },
            gatewayUrlProvider = { "wss://example.test/ws" },
            onMessage = {},
            socketFactory = { url, listener ->
                FakeWebSocket(url, listener).also { sockets.add(it) }
            },
            backoffMs = longArrayOf(100L),
            handshakeTimeoutMs = 1_000L,
            scope = wsScope,
            onResetConnections = { resetCalls++ }
        )

        client.connect()
        wsScope.runCurrent()
        assertEquals(1, sockets.size)
        assertFalse(client.connected.value)

        // Socket never delivers Hello -> handshake timeout fires at 1_000ms
        wsScope.advanceTimeBy(1_000L)
        wsScope.runCurrent()
        assertTrue(sockets[0].cancelled)
        assertEquals(1, resetCalls)

        // Reconnect fires after 100ms backoff
        wsScope.advanceTimeBy(100L)
        wsScope.runCurrent()
        assertEquals(2, sockets.size)

        sockets[1].listener.onMessage(sockets[1], helloFrame())
        wsScope.runCurrent()
        sockets[1].listener.onMessage(sockets[1], readyFrame())
        wsScope.runCurrent()
        assertTrue(client.connected.value)

        client.disconnect()
    }

    @Test
    fun `falls back to fresh Identify when Resume closes before RESUMED`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wsScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeWebSocket>()

        val client = QqWsClient(
            tokenProvider = { "tok-1" },
            gatewayUrlProvider = { "wss://example.test/ws" },
            onMessage = {},
            socketFactory = { url, listener ->
                FakeWebSocket(url, listener).also { sockets.add(it) }
            },
            backoffMs = longArrayOf(100L),
            handshakeTimeoutMs = 5_000L,
            scope = wsScope,
            onResetConnections = {}
        )

        client.connect()
        wsScope.runCurrent()

        // First connection: Identify -> READY (establishes sessionId + seq)
        sockets[0].listener.onMessage(sockets[0], helloFrame())
        wsScope.runCurrent()
        assertEquals(QqProtocol.OP_IDENTIFY, JSONObject(sockets[0].sentFrames.first()).getInt("op"))
        sockets[0].listener.onMessage(sockets[0], readyFrame("sess-old", 10L))
        wsScope.runCurrent()
        assertTrue(client.connected.value)

        // Drop with abnormal close -> second connection tries OP_RESUME
        sockets[0].listener.onClosed(sockets[0], 1006, "abnormal")
        wsScope.advanceTimeBy(100L)
        wsScope.runCurrent()
        assertEquals(2, sockets.size)

        sockets[1].listener.onMessage(sockets[1], helloFrame())
        wsScope.runCurrent()
        assertEquals(QqProtocol.OP_RESUME, JSONObject(sockets[1].sentFrames.first()).getInt("op"))

        // Server closes with 4009 (session timed out) before RESUMED arrives
        sockets[1].listener.onClosed(sockets[1], 4009, "session timeout")
        wsScope.advanceTimeBy(100L)
        wsScope.runCurrent()
        assertEquals(3, sockets.size)

        // Third connection must send fresh OP_IDENTIFY, not OP_RESUME
        sockets[2].listener.onMessage(sockets[2], helloFrame())
        wsScope.runCurrent()
        assertEquals(QqProtocol.OP_IDENTIFY, JSONObject(sockets[2].sentFrames.first()).getInt("op"))

        client.disconnect()
    }

    @Test
    fun `forces token refresh after close code 4004`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wsScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeWebSocket>()
        val refreshFlags = mutableListOf<Boolean>()

        val client = QqWsClient(
            tokenProvider = { forceRefresh ->
                refreshFlags.add(forceRefresh)
                if (forceRefresh) "tok-fresh" else "tok-stale"
            },
            gatewayUrlProvider = { "wss://example.test/ws" },
            onMessage = {},
            socketFactory = { url, listener ->
                FakeWebSocket(url, listener).also { sockets.add(it) }
            },
            backoffMs = longArrayOf(100L),
            handshakeTimeoutMs = 5_000L,
            scope = wsScope,
            onResetConnections = {}
        )

        client.connect()
        wsScope.runCurrent()
        assertEquals(listOf(false), refreshFlags)

        sockets[0].listener.onClosed(sockets[0], 4004, "auth failed")
        wsScope.advanceTimeBy(100L)
        wsScope.runCurrent()
        assertEquals(listOf(false, true), refreshFlags)
        assertEquals(2, sockets.size)

        client.disconnect()
    }

    @Test
    fun `onNetworkChanged cancels backoff and reconnects immediately`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wsScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeWebSocket>()
        var failToken = true
        var resetCalls = 0

        val client = QqWsClient(
            tokenProvider = {
                if (failToken) throw IOException("offline")
                "tok-ok"
            },
            gatewayUrlProvider = { "wss://example.test/ws" },
            onMessage = {},
            socketFactory = { url, listener ->
                FakeWebSocket(url, listener).also { sockets.add(it) }
            },
            backoffMs = longArrayOf(60_000L),
            handshakeTimeoutMs = 5_000L,
            scope = wsScope,
            onResetConnections = { resetCalls++ }
        )

        client.connect()
        wsScope.runCurrent()
        assertEquals(0, sockets.size)

        // Network returns while sitting in 60s backoff -> onNetworkChanged reconnects immediately
        failToken = false
        client.onNetworkChanged()
        wsScope.runCurrent()
        assertEquals(1, sockets.size)
        assertTrue(resetCalls >= 2)

        client.disconnect()
        assertTrue(sockets[0].cancelled)
    }
}
