package ai.sillygirl.remoteim.dingtalk

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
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
class DingTalkWsClientTest {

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

    private fun fakeOpenResponse(url: String): Response = Response.Builder()
        .request(Request.Builder().url(url).build())
        .protocol(Protocol.HTTP_1_1)
        .code(101)
        .message("Switching Protocols")
        .build()

    @Test
    fun `keeps retrying when openStreamConnection fails repeatedly and resets connections`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wsScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeWebSocket>()
        var ticketAttempts = 0
        var resetCount = 0

        val client = DingTalkWsClient(
            ticketProvider = {
                ticketAttempts++
                if (ticketAttempts <= 3) throw IOException("temporary outage #$ticketAttempts")
                DingTalkStreamTicket("wss://dingtalk.test/connect", "ticket-$ticketAttempts")
            },
            onMessage = {},
            socketFactory = { url, listener ->
                FakeWebSocket(url, listener).also { sockets.add(it) }
            },
            backoffMs = longArrayOf(100, 200, 400),
            handshakeTimeoutMs = 5_000,
            scope = wsScope,
            onResetConnections = { resetCount++ }
        )

        client.connect()
        wsScope.runCurrent()
        assertEquals(1, ticketAttempts)
        assertEquals(1, resetCount)
        assertTrue(sockets.isEmpty())

        wsScope.advanceTimeBy(100); wsScope.runCurrent()
        assertEquals(2, ticketAttempts)
        assertEquals(2, resetCount)

        wsScope.advanceTimeBy(200); wsScope.runCurrent()
        assertEquals(3, ticketAttempts)
        assertEquals(3, resetCount)

        wsScope.advanceTimeBy(400); wsScope.runCurrent()
        assertEquals(4, ticketAttempts)
        assertEquals(1, sockets.size)

        val ws = sockets.first()
        ws.listener.onOpen(ws, fakeOpenResponse(ws.url))
        wsScope.runCurrent()
        assertTrue(client.connected.value)

        client.disconnect()
    }

    @Test
    fun `handshake timeout cancels hung socket, resets connections, and reconnects`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wsScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeWebSocket>()
        var ticketSeq = 0
        var resetCount = 0

        val client = DingTalkWsClient(
            ticketProvider = {
                ticketSeq++
                DingTalkStreamTicket("wss://dingtalk.test/connect", "ticket-$ticketSeq")
            },
            onMessage = {},
            socketFactory = { url, listener ->
                FakeWebSocket(url, listener).also { sockets.add(it) }
            },
            backoffMs = longArrayOf(100, 200),
            handshakeTimeoutMs = 1_000,
            scope = wsScope,
            onResetConnections = { resetCount++ }
        )

        client.connect()
        wsScope.runCurrent()
        assertEquals(1, sockets.size)
        assertFalse(client.connected.value)

        // Never invoke onOpen -> handshake timeout should fire after 1000ms.
        wsScope.advanceTimeBy(1_000); wsScope.runCurrent()
        assertTrue("hung socket must be cancelled", sockets[0].cancelled)
        assertEquals(1, resetCount)

        // Reconnect scheduled after 100ms backoff.
        wsScope.advanceTimeBy(100); wsScope.runCurrent()
        assertEquals(2, sockets.size)
        assertTrue(sockets[1].url.contains("ticket-2"))

        // Second socket opens cleanly.
        sockets[1].listener.onOpen(sockets[1], fakeOpenResponse(sockets[1].url))
        wsScope.runCurrent()
        assertTrue(client.connected.value)

        client.disconnect()
    }

    @Test
    fun `disconnect and reconnect cleanly ignores stale socket callbacks`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wsScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeWebSocket>()
        var ticketSeq = 0

        val client = DingTalkWsClient(
            ticketProvider = {
                ticketSeq++
                DingTalkStreamTicket("wss://dingtalk.test/connect", "ticket-$ticketSeq")
            },
            onMessage = {},
            socketFactory = { url, listener ->
                FakeWebSocket(url, listener).also { sockets.add(it) }
            },
            backoffMs = longArrayOf(100),
            handshakeTimeoutMs = 5_000,
            scope = wsScope,
            onResetConnections = {}
        )

        client.connect()
        wsScope.runCurrent()
        val first = sockets[0]
        first.listener.onOpen(first, fakeOpenResponse(first.url))
        wsScope.runCurrent()
        assertTrue(client.connected.value)

        // Simulate service restart: disconnect then connect again.
        client.disconnect()
        assertFalse(client.connected.value)
        assertTrue(first.closed)
        assertTrue(first.cancelled)

        client.connect()
        wsScope.runCurrent()
        assertEquals(2, sockets.size)
        val second = sockets[1]

        // Late onFailure from first socket must not disturb second socket.
        first.listener.onFailure(first, IOException("late close"), null)
        wsScope.runCurrent()

        second.listener.onOpen(second, fakeOpenResponse(second.url))
        wsScope.runCurrent()
        assertTrue(client.connected.value)

        client.disconnect()
    }

    @Test
    fun `onNetworkChanged drops hung socket, resets connections, and reconnects immediately`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wsScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeWebSocket>()
        var ticketSeq = 0
        var resetCount = 0

        val client = DingTalkWsClient(
            ticketProvider = {
                ticketSeq++
                DingTalkStreamTicket("wss://dingtalk.test/connect", "ticket-$ticketSeq")
            },
            onMessage = {},
            socketFactory = { url, listener ->
                FakeWebSocket(url, listener).also { sockets.add(it) }
            },
            backoffMs = longArrayOf(5_000),
            handshakeTimeoutMs = 10_000,
            scope = wsScope,
            onResetConnections = { resetCount++ }
        )

        client.connect()
        wsScope.runCurrent()
        assertEquals(1, sockets.size)

        client.onNetworkChanged()
        wsScope.runCurrent()
        assertTrue(sockets[0].cancelled)
        assertEquals(1, resetCount)
        assertEquals(2, sockets.size)

        sockets[1].listener.onOpen(sockets[1], fakeOpenResponse(sockets[1].url))
        wsScope.runCurrent()
        assertTrue(client.connected.value)

        client.disconnect()
    }

    @Test
    fun `server SYSTEM disconnect triggers clean reconnect`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wsScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeWebSocket>()
        var ticketSeq = 0

        val client = DingTalkWsClient(
            ticketProvider = {
                ticketSeq++
                DingTalkStreamTicket("wss://dingtalk.test/connect", "ticket-$ticketSeq")
            },
            onMessage = {},
            socketFactory = { url, listener ->
                FakeWebSocket(url, listener).also { sockets.add(it) }
            },
            backoffMs = longArrayOf(100),
            handshakeTimeoutMs = 5_000,
            scope = wsScope,
            onResetConnections = {}
        )

        client.connect()
        wsScope.runCurrent()
        val first = sockets[0]
        first.listener.onOpen(first, fakeOpenResponse(first.url))
        wsScope.runCurrent()
        assertTrue(client.connected.value)

        val disconnectFrame = JSONObject()
            .put("type", DingTalkProtocol.TYPE_SYSTEM)
            .put("headers", JSONObject()
                .put("topic", DingTalkProtocol.TOPIC_DISCONNECT)
                .put("messageId", "disc-1"))
            .toString()
        first.listener.onMessage(first, disconnectFrame)
        wsScope.runCurrent()

        assertFalse(client.connected.value)
        assertTrue(first.closed)
        assertTrue(first.cancelled)

        wsScope.advanceTimeBy(100); wsScope.runCurrent()
        assertEquals(2, sockets.size)
        sockets[1].listener.onOpen(sockets[1], fakeOpenResponse(sockets[1].url))
        wsScope.runCurrent()
        assertTrue(client.connected.value)

        client.disconnect()
    }
}
