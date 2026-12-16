package ai.sillygirl.webremote

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

/**
 * Protocol-level tests for the hand-rolled HTTP/WebSocket server. These run on
 * the JVM under Robolectric and use real loopback sockets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebRemoteServerTest {

    private var server: WebRemoteServer? = null

    private class FakeBridge(
        private val frame: ByteArray? = null,
        private val generation: Long? = null,
        private val maxFps: Int = 60,
        private var destroyError: String? = null,
        private val imeResponse: Pair<Boolean, String> = true to "已呼出安卓系统键盘",
    ) : WebRemoteBridge {
        @Volatile
        var controlEnabled: Boolean = false

        @Volatile
        var displayAlive: Boolean = true

        @Volatile
        var imeRequestCount: Int = 0

        @Volatile
        var screenOn: Boolean = true

        val injectedKeys = java.util.concurrent.CopyOnWriteArrayList<String>()

        override fun displayInfo() = WebDisplayInfo(
            displayId = if (displayAlive) 7 else -1,
            width = if (displayAlive) 1080 else 0,
            height = if (displayAlive) 2400 else 0,
            agentState = "running",
            displayState = "CHAT",
            maxFps = maxFps,
            screenOn = screenOn,
        )

        override fun destroyVirtualDisplay(): String? {
            destroyError?.let { return it }
            displayAlive = false
            return null
        }

        override fun createVirtualDisplay() {
            displayAlive = true
        }

        override fun currentFrameGeneration(): Long? = generation
        override fun captureFrame(maxWidth: Int, quality: Int): WebCapturedFrame? =
            frame?.let { WebCapturedFrame(it, generation) }
        override fun injectTouch(action: Int, x: Float, y: Float, downTime: Long): Boolean = true
        override fun injectKey(name: String): Boolean {
            injectedKeys.add(name)
            if (name == "power") {
                screenOn = !screenOn
            }
            return true
        }
        override suspend fun injectText(text: String): Boolean = true
        override suspend fun showSystemKeyboard(): Pair<Boolean, String> {
            imeRequestCount++
            return imeResponse
        }
        override fun setControlActive(active: Boolean) {
            controlEnabled = active
        }
    }

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    private fun startServer(bridge: WebRemoteBridge = FakeBridge()): Int {
        val port = ServerSocket(0).use { it.localPort }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instance = WebRemoteServer(context, port, TOKEN, bridge)
        assertTrue("server should bind to loopback port $port", instance.start())
        server = instance
        return port
    }

    @Test
    fun `serves health and index page`() {
        val port = startServer()

        assertEquals("ok", httpGet("http://127.0.0.1:$port/health"))
        val page = httpGet("http://127.0.0.1:$port/")
        assertNotNull(page)
        assertTrue("index should be the web remote page", page!!.contains("<title>傻妞</title>"))
        assertTrue("index should include action menu button", page.contains(">菜单</button>") && page.contains("id=\"actionMenu\""))
        assertTrue("index should include show remote keyboard action in menu", page.contains("data-action=\"show_ime\"") && page.contains("显示远程键盘"))
        assertTrue("index should include direct compose input", page.contains("id=\"compose\"") && page.contains("id=\"composeInput\""))
        assertTrue("index should not include removed Android keyboard menu or power/backspace buttons", !page.contains("id=\"inputOptionAndroidIme\"") && !page.contains("id=\"btnPower\"") && !page.contains("id=\"btnBackspace\""))
        assertTrue("index should include gesture and wheel settings modal", page.contains("id=\"settingsModal\"") && page.contains("id=\"settingHomeDouble\"") && page.contains("id=\"settingHomeLong\""))
    }

    @Test
    fun `streams state and echoes control toggle`() {
        val bridge = FakeBridge()
        val port = startServer(bridge)
        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val messages = LinkedBlockingQueue<String>()

        val webSocket = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port/ws?token=$TOKEN").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    messages.offer(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    messages.offer("FAILURE:${t.message}")
                }
            }
        )
        webSocket.send("""{"t":"hello"}""")

        val state = awaitMessage(messages) { it.contains("\"t\":\"state\"") }
        assertNotNull("expected a state message", state)
        val stateText = state!!
        assertTrue("state should carry the display id: $stateText", stateText.contains("\"displayId\":7"))
        assertTrue("state should carry the dimensions: $stateText", stateText.contains("\"width\":1080"))
        assertTrue("state should default to control=true: $stateText", stateText.contains("\"control\":true"))
        assertTrue("bridge should default to control active on connect", bridge.controlEnabled)

        webSocket.send("""{"t":"control","enabled":false}""")
        val controlOff = awaitMessage(messages) {
            it.contains("\"t\":\"control\"") && it.contains("\"enabled\":false")
        }
        assertNotNull(controlOff)
        assertTrue("bridge should see control release", !bridge.controlEnabled)

        webSocket.send("""{"t":"control","enabled":true}""")
        val controlOn = awaitMessage(messages) {
            it.contains("\"t\":\"control\"") && it.contains("\"enabled\":true")
        }
        assertNotNull(controlOn)
        assertTrue("bridge should see takeover", bridge.controlEnabled)

        webSocket.close(1000, "done")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun `rejects a bad token`() {
        val port = startServer()
        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val failed = CountDownLatch(1)

        client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port/ws?token=wrong").build(),
            object : WebSocketListener() {
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    failed.countDown()
                }
            }
        )

        assertTrue("handshake should fail with a bad token", failed.await(5, TimeUnit.SECONDS))
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun `broadcasts captured frames over websocket`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        val bridge = FakeBridge(frame = jpeg, generation = 1L)
        val port = startServer(bridge)
        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val binaries = LinkedBlockingQueue<ByteArray>()
        val opened = CountDownLatch(1)

        val webSocket = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port/ws?token=$TOKEN").build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened.countDown()
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    binaries.offer(bytes.toByteArray())
                }
            }
        )

        assertTrue("websocket should open", opened.await(5, TimeUnit.SECONDS))
        val frame = binaries.poll(5, TimeUnit.SECONDS)
        assertNotNull("expected a binary JPEG frame", frame)
        assertArrayEquals("frame bytes should pass through", jpeg, frame)

        webSocket.close(1000, "done")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun `more than 5 bad token attempts shuts down server and notifies bridge`() {
        val lockoutLatch = CountDownLatch(1)
        var lockoutAttempts = 0
        val bridge = object : WebRemoteBridge {
            override fun displayInfo() = WebDisplayInfo(1, 540, 1170, "idle", "chat")
            override fun currentFrameGeneration(): Long? = null
            override fun captureFrame(maxWidth: Int, quality: Int): WebCapturedFrame? = null
            override fun injectTouch(action: Int, x: Float, y: Float, downTime: Long) = true
            override fun injectKey(name: String) = true
            override suspend fun injectText(text: String) = true
            override fun setControlActive(active: Boolean) {}
            override fun onTooManyFailedAuthAttempts(attempts: Int, remoteAddress: String?) {
                lockoutAttempts = attempts
                lockoutLatch.countDown()
            }
        }
        val port = startServer(bridge)
        val instance = server!!

        repeat(WebRemoteServer.MAX_FAILED_AUTH_ATTEMPTS) {
            val conn = URL("http://127.0.0.1:$port/ws?token=wrong-$it").openConnection() as HttpURLConnection
            assertEquals(401, conn.responseCode)
            conn.disconnect()
            assertTrue("Server should stay running on attempt ${it + 1}", instance.isRunning)
        }

        val sixth = URL("http://127.0.0.1:$port/ws?token=wrong-final").openConnection() as HttpURLConnection
        assertEquals(401, sixth.responseCode)
        sixth.disconnect()

        assertTrue("Lockout callback should fire", lockoutLatch.await(5, TimeUnit.SECONDS))
        assertEquals(WebRemoteServer.MAX_FAILED_AUTH_ATTEMPTS + 1, lockoutAttempts)
        assertTrue("Server should stop after > 5 bad attempts", !instance.isRunning)
    }

    @Test
    fun `handles fps selection and clamps 120fps when unsupported`() {
        val bridge60 = FakeBridge(maxFps = 60)
        val port60 = startServer(bridge60)
        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val messages = LinkedBlockingQueue<String>()

        val ws = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port60/ws?token=$TOKEN").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    messages.offer(text)
                }
            }
        )
        ws.send("""{"t":"hello","fps":30}""")
        val initialState = awaitMessage(messages) { it.contains("\"t\":\"state\"") }
        assertNotNull(initialState)
        assertTrue("state should include maxFps=60: $initialState", initialState!!.contains("\"maxFps\":60"))
        assertTrue("state should include fps=30: $initialState", initialState.contains("\"fps\":30"))

        ws.send("""{"t":"fps","fps":120}""")
        val clamped = awaitMessage(messages) { it.contains("\"t\":\"fps\"") }
        assertNotNull(clamped)
        assertTrue("120fps should clamp to 60 when maxFps=60: $clamped", clamped!!.contains("\"fps\":60"))

        ws.send("""{"t":"fps","fps":0}""")
        val autoMsg = awaitMessage(messages) { it.contains("\"t\":\"fps\"") && it.contains("\"fps\":0") }
        assertNotNull("auto fps (0) should be accepted", autoMsg)

        ws.close(1000, "done")
        server?.stop()

        val bridge120 = FakeBridge(maxFps = 120)
        val port120 = startServer(bridge120)
        val messages120 = LinkedBlockingQueue<String>()
        val ws120 = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port120/ws?token=$TOKEN").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    messages120.offer(text)
                }
            }
        )
        ws120.send("""{"t":"hello","fps":120}""")
        val state120 = awaitMessage(messages120) { it.contains("\"t\":\"state\"") }
        assertNotNull(state120)
        assertTrue("state should include maxFps=120: $state120", state120!!.contains("\"maxFps\":120"))
        assertTrue("120fps should be kept when maxFps=120: $state120", state120.contains("\"fps\":120"))

        ws120.close(1000, "done")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun `destroy_display destroys idle display and releases control, or returns error when busy`() {
        val busyBridge = FakeBridge(destroyError = "task running")
        val busyPort = startServer(busyBridge)
        val client = OkHttpClient()
        val busyMessages = LinkedBlockingQueue<String>()
        val wsBusy = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$busyPort/ws?token=$TOKEN").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    busyMessages.offer(text)
                }
            }
        )
        wsBusy.send("""{"t":"hello"}""")
        assertNotNull(awaitMessage(busyMessages) { it.contains("\"t\":\"state\"") })

        wsBusy.send("""{"t":"destroy_display"}""")
        val errorMsg = awaitMessage(busyMessages) { it.contains("\"t\":\"error\"") }
        assertNotNull(errorMsg)
        assertTrue(errorMsg!!.contains("task running"))
        assertTrue(busyBridge.displayAlive)
        wsBusy.close(1000, "done")
        server?.stop()

        val idleBridge = FakeBridge()
        val idlePort = startServer(idleBridge)
        val idleMessages = LinkedBlockingQueue<String>()
        val wsIdle = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$idlePort/ws?token=$TOKEN").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    idleMessages.offer(text)
                }
            }
        )
        wsIdle.send("""{"t":"hello"}""")
        assertNotNull(awaitMessage(idleMessages) { it.contains("\"t\":\"state\"") && it.contains("\"control\":true") && it.contains("\"fps\":30") })
        assertTrue(idleBridge.controlEnabled)

        wsIdle.send("""{"t":"destroy_display"}""")
        val destroyedMsg = awaitMessage(idleMessages) { it.contains("\"t\":\"display_destroyed\"") }
        assertNotNull(destroyedMsg)
        val newState = awaitMessage(idleMessages) { it.contains("\"t\":\"state\"") && it.contains("\"displayId\":-1") }
        assertNotNull(newState)
        assertEquals(false, idleBridge.displayAlive)
        assertEquals(false, idleBridge.controlEnabled)

        wsIdle.send("""{"t":"create_display"}""")
        val recreatedState = awaitMessage(idleMessages) { it.contains("\"t\":\"state\"") && it.contains("\"displayId\":7") }
        assertNotNull(recreatedState)
        assertEquals(true, idleBridge.displayAlive)

        wsIdle.close(1000, "done")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun `handles show_ime command when control is active`() {
        val bridge = FakeBridge(imeResponse = true to "已呼出安卓系统键盘")
        val port = startServer(bridge)
        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val messages = LinkedBlockingQueue<String>()

        val ws = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port/ws?token=$TOKEN").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    messages.offer(text)
                }
            }
        )
        ws.send("""{"t":"hello"}""")
        assertNotNull(awaitMessage(messages) { it.contains("\"t\":\"state\"") })

        ws.send("""{"t":"show_ime"}""")
        val imeReply = awaitMessage(messages) { it.contains("\"t\":\"ime\"") }
        assertNotNull("expected ime response", imeReply)
        assertTrue("ime response should report shown=true: $imeReply", imeReply!!.contains("\"shown\":true"))
        assertEquals(1, bridge.imeRequestCount)

        // When control is released, show_ime should be ignored.
        ws.send("""{"t":"control","enabled":false}""")
        assertNotNull(awaitMessage(messages) { it.contains("\"t\":\"control\"") && it.contains("\"enabled\":false") })
        ws.send("""{"t":"show_ime"}""")
        ws.send("""{"t":"ping"}""")
        assertNotNull(awaitMessage(messages) { it.contains("\"t\":\"pong\"") })
        assertEquals(1, bridge.imeRequestCount)

        ws.close(1000, "done")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun `wake_takeover wakes screen and takes control when screen is off, and is idempotent when already on`() {
        val bridge = FakeBridge()
        bridge.screenOn = false
        val port = startServer(bridge)
        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val messages = LinkedBlockingQueue<String>()

        val ws = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port/ws?token=$TOKEN").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    messages.offer(text)
                }
            }
        )
        ws.send("""{"t":"hello"}""")
        val initialState = awaitMessage(messages) { it.contains("\"t\":\"state\"") }
        assertNotNull(initialState)
        assertTrue("state should include screenOn=false: $initialState", initialState!!.contains("\"screenOn\":false"))

        // Release control first so we verify wake_takeover re-acquires control.
        ws.send("""{"t":"control","enabled":false}""")
        assertNotNull(awaitMessage(messages) { it.contains("\"t\":\"control\"") && it.contains("\"enabled\":false") })
        assertEquals(false, bridge.controlEnabled)

        ws.send("""{"t":"wake_takeover"}""")
        val wakeReply = awaitMessage(messages) { it.contains("\"t\":\"wake_takeover\"") }
        assertNotNull("expected wake_takeover reply", wakeReply)
        assertTrue("reply should report woke=true: $wakeReply", wakeReply!!.contains("\"woke\":true"))
        assertTrue("reply should report control=true: $wakeReply", wakeReply.contains("\"control\":true"))
        assertTrue("reply should report tookOver=true: $wakeReply", wakeReply.contains("\"tookOver\":true"))
        assertEquals(true, bridge.controlEnabled)
        assertEquals(true, bridge.screenOn)
        assertEquals(listOf("power"), bridge.injectedKeys.toList())

        val awakeState = awaitMessage(messages) {
            it.contains("\"t\":\"state\"") && it.contains("\"screenOn\":true")
        }
        assertNotNull("state should update to screenOn=true", awakeState)

        // Calling wake_takeover again while screen is already on should NOT press power again.
        ws.send("""{"t":"wake_takeover"}""")
        val secondReply = awaitMessage(messages) {
            it.contains("\"t\":\"wake_takeover\"") && it.contains("\"woke\":false")
        }
        assertNotNull("second wake_takeover should not press power", secondReply)
        assertEquals(listOf("power"), bridge.injectedKeys.toList())
        assertEquals(true, bridge.screenOn)

        ws.close(1000, "done")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun `serves gzip-compressed index page when client accepts gzip`() {
        val port = startServer()

        val plainConn = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
        plainConn.setRequestProperty("Accept-Encoding", "identity")
        val plainBytes = plainConn.inputStream.use { it.readBytes() }
        plainConn.disconnect()

        val gzipConn = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
        gzipConn.setRequestProperty("Accept-Encoding", "gzip, deflate")
        assertEquals(200, gzipConn.responseCode)
        assertEquals("gzip", gzipConn.getHeaderField("Content-Encoding"))
        val compressedBytes = gzipConn.inputStream.use { it.readBytes() }
        gzipConn.disconnect()

        assertTrue(
            "gzip payload (${compressedBytes.size}) should be much smaller than plain (${plainBytes.size})",
            compressedBytes.size * 2 < plainBytes.size
        )
        val decompressed = GZIPInputStream(compressedBytes.inputStream()).use { it.readBytes() }
        assertArrayEquals("decompressed HTML should match plain HTML", plainBytes, decompressed)
    }

    @Test
    fun `streams frames smoothly with ack flow control`() {
        val gen = AtomicLong(1L)
        val bridge = object : WebRemoteBridge {
            override fun displayInfo() = WebDisplayInfo(7, 1080, 2400, "idle", "CHAT", 60, true)
            override fun currentFrameGeneration(): Long = gen.get()
            override fun captureFrame(maxWidth: Int, quality: Int): WebCapturedFrame {
                val g = gen.get()
                return WebCapturedFrame(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), g.toByte(), 0xFF.toByte(), 0xD9.toByte()), g)
            }
            override fun injectTouch(action: Int, x: Float, y: Float, downTime: Long) = true
            override fun injectKey(name: String) = true
            override suspend fun injectText(text: String) = true
            override fun setControlActive(active: Boolean) {}
        }
        val port = startServer(bridge)
        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val binaries = LinkedBlockingQueue<ByteArray>()
        val opened = CountDownLatch(1)

        val ws = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port/ws?token=$TOKEN").build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened.countDown()
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    binaries.offer(bytes.toByteArray())
                }
            }
        )
        assertTrue("websocket should open", opened.await(5, TimeUnit.SECONDS))
        ws.send("""{"t":"hello","fps":60,"ack":true}""")

        val first = binaries.poll(5, TimeUnit.SECONDS)
        assertNotNull("expected first frame", first)
        ws.send("""{"t":"ack"}""")

        gen.incrementAndGet()
        val second = binaries.poll(5, TimeUnit.SECONDS)
        assertNotNull("expected second frame after ack", second)
        assertEquals(2.toByte(), second!![2])

        ws.close(1000, "done")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test
    fun `packs H264 binary packet header and aligns encoder dimensions`() {
        val (w1, h1) = H264StreamEncoder.resolveDimensions(1080, 2400)
        assertEquals(720, w1)
        assertEquals(0, w1 % 16)
        assertEquals(0, h1 % 16)

        val (w2, h2) = H264StreamEncoder.resolveDimensions(540, 1170)
        assertEquals(528, w2)
        assertEquals(1168, h2)

        val payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte())
        val ptsUs = 0x0102030405060708L
        val packet = WebRemoteServer.packH264Packet(
            H264EncodedFrame(isConfig = false, isKeyFrame = true, ptsUs = ptsUs, data = payload)
        )
        assertEquals(WebRemoteServer.H264_HEADER_BYTES + payload.size, packet.size)
        assertEquals(WebRemoteServer.H264_MAGIC_0, packet[0])
        assertEquals(WebRemoteServer.H264_MAGIC_1, packet[1])
        assertEquals(WebRemoteServer.H264_FLAG_KEYFRAME.toByte(), packet[2])
        assertEquals(0x01.toByte(), packet[4])
        assertEquals(0x08.toByte(), packet[11])
        assertArrayEquals(payload, packet.copyOfRange(WebRemoteServer.H264_HEADER_BYTES, packet.size))
    }

    @Test
    fun `falls back to jpeg codec in state when bridge does not support H264`() {
        val port = startServer(FakeBridge())
        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val messages = LinkedBlockingQueue<String>()

        val ws = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port/ws?token=$TOKEN").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    messages.offer(text)
                }
            }
        )
        ws.send("""{"t":"hello","codec":"h264-webcodecs","ack":true}""")
        val state = awaitMessage(messages) { it.contains("\"t\":\"state\"") }
        assertNotNull(state)
        assertTrue("state should fall back to codec=jpeg: $state", state!!.contains("\"codec\":\"jpeg\""))

        ws.close(1000, "done")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun httpGet(url: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        return try {
            if (connection.responseCode != 200) return null
            connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            connection.disconnect()
        }
    }

    private fun awaitMessage(
        queue: LinkedBlockingQueue<String>,
        predicate: (String) -> Boolean
    ): String? {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val message = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (message.startsWith("FAILURE:")) return null
            if (predicate(message)) return message
        }
        return null
    }

    private companion object {
        const val TOKEN = "test-token-123"
    }
}
