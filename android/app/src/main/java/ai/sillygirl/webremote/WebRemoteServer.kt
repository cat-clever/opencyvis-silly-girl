package ai.sillygirl.webremote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import androidx.core.content.ContextCompat
import ai.sillygirl.AppIconManager
import ai.sillygirl.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

/**
 * Snapshot of the display the browser is allowed to see.
 *
 * [width]/[height] are the virtual-display pixel dimensions; the client sends
 * normalized coordinates and the server maps them back to these pixels.
 */
data class WebDisplayInfo(
    val displayId: Int,
    val width: Int,
    val height: Int,
    val agentState: String,
    val displayState: String,
    val maxFps: Int = 60,
    val screenOn: Boolean = true,
)

/** One captured JPEG plus the VD frame generation it came from (null if unknown). */
data class WebCapturedFrame(
    val jpeg: ByteArray,
    val generation: Long?,
)

/** A launchable app entry shown in the web remote app switcher. */
data class WebAppEntry(
    val packageName: String,
    val label: String,
    val isTop: Boolean,
    val isSystem: Boolean,
)

/**
 * The Android-side operations the web remote needs. Implemented by AgentService,
 * which owns the virtual display, privilege backend and agent engine.
 */
interface WebRemoteBridge {
    fun displayInfo(): WebDisplayInfo

    /**
     * Latest ImageReader generation, or null when frames must be captured through
     * the privilege backend (remote VD, or the VD surface is attached to the
     * on-device SurfaceView).
     */
    fun currentFrameGeneration(): Long?

    /**
     * Wait up to [timeoutMs] for [currentFrameGeneration] to advance past [lastGeneration].
     * Implementations with a local ImageReader can wake immediately when a new frame arrives.
     */
    fun waitForNextFrame(lastGeneration: Long, timeoutMs: Long): Long? {
        if (timeoutMs > 0L) Thread.sleep(timeoutMs)
        return currentFrameGeneration()
    }

    /** Whether this bridge can feed raw bitmaps directly to [H264StreamEncoder]. */
    fun supportsH264(): Boolean = false

    /**
     * Draw the latest display frame directly onto [encoder]'s hardware input surface.
     * Returns the rendered frame generation, or null if unavailable.
     */
    fun renderLatestFrameForH264(encoder: H264StreamEncoder): Long? = null

    fun captureFrame(maxWidth: Int, quality: Int): WebCapturedFrame?

    /** [action] is a MotionEvent action; coordinates are VD pixels. */
    fun injectTouch(action: Int, x: Float, y: Float, downTime: Long): Boolean

    fun injectKey(name: String): Boolean

    suspend fun injectText(text: String): Boolean

    /**
     * Request showing the Android device's own system soft keyboard (IME)
     * inside the virtual display. Returns a pair of (shown, status message).
     */
    suspend fun showSystemKeyboard(): Pair<Boolean, String> =
        false to "当前环境不支持呼出安卓系统键盘"

    /** Called when a browser starts/stops taking exclusive control. */
    fun setControlActive(active: Boolean)

    /**
     * Destroy the current virtual display when idle.
     * Returns null on success, or an error message if destruction is rejected.
     */
    fun destroyVirtualDisplay(): String? = null

    /** Request creating the virtual display if none currently exists. */
    fun createVirtualDisplay() {
        onClientConnected()
    }

    /** List launchable apps along with the current top package on the virtual display. */
    suspend fun listLaunchableApps(): Pair<String?, List<WebAppEntry>> = null to emptyList()

    /** Launch [packageName] onto the virtual display. */
    suspend fun launchAppOnDisplay(packageName: String): Pair<Boolean, String> =
        false to "当前环境不支持应用启动"

    /** Force-stop (and optionally relaunch) the current foreground app on the virtual display. */
    suspend fun stopOrRestartCurrentApp(restart: Boolean): Pair<Boolean, String> =
        false to "当前环境不支持停止应用"

    /** Read the Android device clipboard text. */
    suspend fun getClipboardText(): Pair<Boolean, String> = false to ""

    /** Write [text] to the Android device clipboard, optionally pasting it into the virtual display. */
    suspend fun setClipboardText(text: String, paste: Boolean): Pair<Boolean, String> =
        false to "当前环境不支持剪贴板同步"

    /** Toggle virtual display orientation between portrait and landscape. */
    suspend fun rotateVirtualDisplay(): Pair<Boolean, String> =
        false to "当前环境不支持切换横竖屏"

    /** Destroy and recreate the virtual display when idle. */
    suspend fun recreateVirtualDisplay(): Pair<Boolean, String> =
        false to "当前环境不支持重置虚拟桌面"

    /**
     * Called when a browser connects. Implementations can lazily create the
     * virtual display if it does not exist yet.
     */
    fun onClientConnected() {}

    /**
     * Called when repeated failed token attempts exceed [WebRemoteServer.MAX_FAILED_AUTH_ATTEMPTS].
     * Implementations should shut down the web remote service and notify the user.
     */
    fun onTooManyFailedAuthAttempts(attempts: Int, remoteAddress: String?) {}
}

/**
 * Minimal noVNC-style remote desktop server.
 *
 * - `GET /` serves a self-contained HTML/JS page.
 * - `GET /ws?token=...` upgrades to WebSocket.
 * - Server -> browser: binary JPEG frames, JSON state/control messages.
 * - Browser -> server: normalized touch events, key names, text and a control toggle.
 *
 * Deliberately dependency-free: a small hand-rolled HTTP + RFC 6455 server is
 * enough for a single LAN page and keeps the APK small. The access token is the
 * only authentication, so the server is intended for a trusted LAN.
 */
class WebRemoteServer(
    private val context: Context,
    private val port: Int,
    private val token: String,
    private val bridge: WebRemoteBridge,
) {

    companion object {
        private const val TAG = "WebRemoteServer"
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val HIGH_WIDTH = 720
        private const val HIGH_QUALITY = 78
        private const val MEDIUM_WIDTH = 640
        private const val MEDIUM_QUALITY = 68
        private const val LOW_WIDTH = 540
        private const val LOW_QUALITY = 58
        private const val SHARPEN_QUALITY = 84
        private const val IDLE_SHARPEN_DELAY_NS = 350_000_000L
        private const val MAX_IN_FLIGHT_FRAMES = 2
        private const val MAX_H264_IN_FLIGHT_FRAMES = 4
        private const val ACK_STALL_TIMEOUT_NS = 1_200_000_000L
        private const val SOCKET_BUFFER_BYTES = 64 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_MESSAGE_BYTES = 1 shl 20
        private const val MAX_CLIENTS = 4
        const val MAX_FAILED_AUTH_ATTEMPTS = 5

        internal const val H264_MAGIC_0: Byte = 0x48 // 'H'
        internal const val H264_MAGIC_1: Byte = 0x32 // '2'
        internal const val H264_FLAG_CONFIG: Int = 1 shl 0
        internal const val H264_FLAG_KEYFRAME: Int = 1 shl 1
        internal const val H264_HEADER_BYTES = 12

        private const val OP_CONTINUATION = 0x0
        private const val OP_TEXT = 0x1
        private const val OP_BINARY = 0x2
        private const val OP_CLOSE = 0x8
        private const val OP_PING = 0x9
        private const val OP_PONG = 0xA

        internal fun packH264Packet(frame: H264EncodedFrame): ByteArray {
            val packet = ByteArray(H264_HEADER_BYTES + frame.data.size)
            packet[0] = H264_MAGIC_0
            packet[1] = H264_MAGIC_1
            var flags = 0
            if (frame.isConfig) flags = flags or H264_FLAG_CONFIG
            if (frame.isKeyFrame) flags = flags or H264_FLAG_KEYFRAME
            packet[2] = flags.toByte()
            packet[3] = 0
            val pts = frame.ptsUs
            for (i in 0 until 8) {
                packet[4 + i] = ((pts ushr (56 - 8 * i)) and 0xFF).toByte()
            }
            System.arraycopy(frame.data, 0, packet, H264_HEADER_BYTES, frame.data.size)
            return packet
        }
    }

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clients = CopyOnWriteArrayList<WsConnection>()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var pumpThread: Thread? = null

    private val h264Lock = Any()
    private var h264Encoder: H264StreamEncoder? = null
    private var h264DisplayKey: String = ""
    @Volatile
    private var h264Unavailable = false

    @Volatile
    private var forceNextFrame = false
    @Volatile
    private var requestedFps = 30
    private val failedAuthAttempts = AtomicInteger(0)
    private val authLockoutTriggered = AtomicBoolean(false)

    private val pageBytes: ByteArray by lazy {
        try {
            context.assets.open("webremote/index.html").use { it.readBytes() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load web remote page", e)
            "<!doctype html><meta charset=utf-8><h1>Silly Girl web page missing</h1>"
                .toByteArray(Charsets.UTF_8)
        }
    }

    private val pageBytesGzip: ByteArray by lazy { gzipBytes(pageBytes) }

    @Volatile
    private var cachedIconKey: Int = -1
    @Volatile
    private var cachedIconPng: ByteArray = ByteArray(0)

    private fun gzipBytes(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream((input.size / 3).coerceAtLeast(256))
        GZIPOutputStream(out).use { it.write(input) }
        return out.toByteArray()
    }

    // ── Lifecycle ────────────────────────────────────────────────────────

    fun start(): Boolean {
        if (isRunning) return true
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            serverSocket = ss
            isRunning = true
            lastError = null
            failedAuthAttempts.set(0)
            authLockoutTriggered.set(false)
            acceptThread = thread(name = "WebRemoteAccept", isDaemon = true) { acceptLoop() }
            pumpThread = thread(name = "WebRemotePump", isDaemon = true) { pumpLoop() }
            Log.i(TAG, "Web remote listening on 0.0.0.0:$port (all interfaces, including VPN)")
            true
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "Failed to bind port $port", e)
            runCatching { serverSocket?.close() }
            serverSocket = null
            isRunning = false
            false
        }
    }

    fun stop() {
        if (!isRunning && serverSocket == null) return
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        stopH264Encoder()
        for (client in clients.toList()) client.close()
        clients.clear()
        acceptThread?.interrupt()
        pumpThread?.interrupt()
        acceptThread = null
        pumpThread = null
        scope.cancel()
        Log.i(TAG, "Web remote stopped")
    }

    private fun ensureH264Encoder(width: Int, height: Int, fps: Int): H264StreamEncoder? {
        if (h264Unavailable || !bridge.supportsH264()) return null
        val key = "${width}x${height}"
        synchronized(h264Lock) {
            val existing = h264Encoder
            if (existing != null && existing.isAlive() && h264DisplayKey == key) {
                return existing
            }
            existing?.stop()
            h264Encoder = null
            val encoder = H264StreamEncoder(
                requestedWidth = width,
                requestedHeight = height,
                targetFps = if (fps > 0) fps else 30,
                onFrame = { encoded -> broadcastH264Frame(encoded) }
            )
            if (!encoder.start()) {
                h264Unavailable = true
                Log.w(TAG, "Hardware H.264 unavailable on this device; falling back to JPEG")
                for (client in clients) {
                    if (client.useH264) {
                        client.fallbackToJpeg()
                    }
                }
                return null
            }
            h264Encoder = encoder
            h264DisplayKey = key
            return encoder
        }
    }

    private fun stopH264Encoder() {
        synchronized(h264Lock) {
            h264Encoder?.stop()
            h264Encoder = null
            h264DisplayKey = ""
        }
    }

    private fun requestH264KeyFrame() {
        synchronized(h264Lock) {
            h264Encoder?.requestKeyFrame()
        }
    }

    private fun broadcastH264Frame(frame: H264EncodedFrame) {
        val packet = packH264Packet(frame)
        val item = OutboundFrame(
            bytes = packet,
            isH264 = true,
            isConfig = frame.isConfig,
            isKeyFrame = frame.isKeyFrame,
        )
        for (client in clients) {
            if (client.useH264) {
                client.enqueueH264(item)
            }
        }
    }

    // ── Accept / HTTP ────────────────────────────────────────────────────

    private fun acceptLoop() {
        while (isRunning) {
            val socket = try {
                serverSocket?.accept() ?: break
            } catch (e: IOException) {
                if (isRunning) Log.w(TAG, "Accept failed: ${e.message}")
                break
            }
            if (clients.size >= MAX_CLIENTS) {
                runCatching {
                    val out = socket.getOutputStream()
                    val body = "Too many clients".toByteArray()
                    out.write(
                        ("HTTP/1.1 503 Service Unavailable\r\nContent-Length: ${body.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                    )
                    out.write(body)
                    out.flush()
                }
                runCatching { socket.close() }
                continue
            }
            thread(name = "WebRemoteClient", isDaemon = true) {
                try {
                    socket.tcpNoDelay = true
                    handleConnection(socket)
                } catch (e: Exception) {
                    Log.d(TAG, "Client disconnected: ${e.message}")
                } finally {
                    runCatching { socket.close() }
                }
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        socket.soTimeout = 15_000
        val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
        val output = BufferedOutputStream(socket.getOutputStream(), SOCKET_BUFFER_BYTES)

        val request = readRequest(input) ?: run {
            respond(output, "400 Bad Request", "text/plain; charset=utf-8", "Bad request".toByteArray())
            return
        }

        val path = request.target.substringBefore('?')
        if (path == "/ws") {
            handleWebSocket(socket, input, output, request)
            return
        }

        if (request.method != "GET" && request.method != "HEAD") {
            respond(output, "405 Method Not Allowed", "text/plain; charset=utf-8", "Method not allowed".toByteArray())
            return
        }

        val acceptsGzip = (request.headers["accept-encoding"] ?: "").contains("gzip", ignoreCase = true)

        when (path) {
            "/", "/index.html" -> {
                val body = if (acceptsGzip) pageBytesGzip else pageBytes
                val encodingHeader = if (acceptsGzip) "Content-Encoding: gzip\r\nVary: Accept-Encoding\r\n" else ""
                respond(
                    output, "200 OK", "text/html; charset=utf-8", body,
                    extraHeaders = encodingHeader +
                        "Content-Security-Policy: default-src 'self'; " +
                        "style-src 'unsafe-inline'; script-src 'unsafe-inline'; " +
                        "img-src 'self' blob: data:; connect-src 'self' ws: wss:\r\n"
                )
            }
            "/health" -> respond(output, "200 OK", "text/plain; charset=utf-8", "ok".toByteArray())
            "/favicon.ico", "/icon.png" -> {
                val icon = loadAppIconPng()
                if (icon.isNotEmpty()) {
                    respond(
                        output, "200 OK", "image/png", icon,
                        cacheControl = "public, max-age=86400"
                    )
                } else {
                    respond(output, "204 No Content", "image/x-icon", ByteArray(0))
                }
            }
            else -> respond(output, "404 Not Found", "text/plain; charset=utf-8", "Not found".toByteArray())
        }
    }

    private fun handleWebSocket(
        socket: Socket,
        input: BufferedInputStream,
        output: BufferedOutputStream,
        request: HttpRequest,
    ) {
        if (!tokenMatches(queryParam(request.target, "token"))) {
            val attempts = failedAuthAttempts.incrementAndGet()
            val remoteAddr = socket.inetAddress?.hostAddress
            Log.w(TAG, "Rejected WebSocket: bad token (attempt=$attempts, from=$remoteAddr)")
            respond(output, "401 Unauthorized", "text/plain; charset=utf-8", "Invalid access token".toByteArray())
            if (attempts > MAX_FAILED_AUTH_ATTEMPTS && authLockoutTriggered.compareAndSet(false, true)) {
                Log.e(TAG, "Too many failed token attempts ($attempts); shutting down web remote")
                lastError = "Too many failed token attempts ($attempts)"
                runCatching { socket.close() }
                stop()
                bridge.onTooManyFailedAuthAttempts(attempts, remoteAddr)
            }
            return
        }
        failedAuthAttempts.set(0)

        val upgrade = request.headers["upgrade"] ?: ""
        val connection = request.headers["connection"] ?: ""
        val key = request.headers["sec-websocket-key"]
        if (!upgrade.equals("websocket", ignoreCase = true) ||
            !connection.contains("upgrade", ignoreCase = true) ||
            key.isNullOrBlank()
        ) {
            respond(output, "400 Bad Request", "text/plain; charset=utf-8", "Expected WebSocket upgrade".toByteArray())
            return
        }

        val accept = MessageDigest.getInstance("SHA-1")
            .digest((key + WS_GUID).toByteArray(Charsets.ISO_8859_1))
        val acceptBase64 = android.util.Base64.encodeToString(accept, android.util.Base64.NO_WRAP)
        val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $acceptBase64\r\n\r\n"
        output.write(handshake.toByteArray(Charsets.ISO_8859_1))
        output.flush()

        val client = WsConnection(socket, input, output)
        clients.add(client)
        forceNextFrame = true
        bridge.onClientConnected()
        bridge.setControlActive(true)
        client.start()
    }

    // ── Frame pump ───────────────────────────────────────────────────────

    private data class QualityProfile(val maxWidth: Int, val quality: Int)

    private fun selectQualityProfile(currentTier: Int, slowestFrameMs: Double): Pair<Int, QualityProfile> {
        // Hysteresis prevents rapid oscillation between quality tiers.
        val nextTier = when (currentTier) {
            0 -> when { // HIGH
                slowestFrameMs >= 145.0 -> 2
                slowestFrameMs >= 65.0 -> 1
                else -> 0
            }
            1 -> when { // MEDIUM
                slowestFrameMs >= 145.0 -> 2
                slowestFrameMs <= 42.0 -> 0
                else -> 1
            }
            else -> when { // LOW
                slowestFrameMs <= 42.0 -> 0
                slowestFrameMs <= 105.0 -> 1
                else -> 2
            }
        }
        val profile = when (nextTier) {
            0 -> QualityProfile(HIGH_WIDTH, HIGH_QUALITY)
            1 -> QualityProfile(MEDIUM_WIDTH, MEDIUM_QUALITY)
            else -> QualityProfile(LOW_WIDTH, LOW_QUALITY)
        }
        return nextTier to profile
    }

    private fun pumpLoop() {
        var lastGeneration: Long? = null
        var lastHash = 0
        var lastCaptureAtNs = 0L
        var lastMotionAtNs = 0L
        var lastSentQuality = HIGH_QUALITY
        var qualityTier = 0
        var lastSignature = ""

        while (isRunning) {
            try {
                if (clients.isEmpty()) {
                    lastGeneration = null
                    lastHash = 0
                    lastSignature = ""
                    qualityTier = 0
                    lastSentQuality = HIGH_QUALITY
                    stopH264Encoder()
                    Thread.sleep(250)
                    continue
                }

                val info = bridge.displayInfo()
                val signature = "${info.displayId}/${info.width}x${info.height}/${info.agentState}/${info.displayState}/${info.maxFps}/${info.screenOn}"
                if (signature != lastSignature) {
                    lastSignature = signature
                    for (client in clients) client.sendState()
                }

                if (info.displayId < 0 || info.width <= 0 || info.height <= 0) {
                    stopH264Encoder()
                    Thread.sleep(300)
                    continue
                }

                val nowNs = System.nanoTime()
                val force = forceNextFrame

                val h264Requested = clients.any { it.useH264 }
                val activeEncoder = if (h264Requested && bridge.supportsH264()) {
                    ensureH264Encoder(info.width, info.height, effectiveFps(requestedFps, info.maxFps))
                } else {
                    if (h264Encoder != null) stopH264Encoder()
                    null
                }

                val readyH264 = if (activeEncoder != null) {
                    clients.filter { it.useH264 && (force || it.canAcceptFrame(nowNs)) }
                } else {
                    emptyList()
                }
                val readyJpeg = clients.filter {
                    (!it.useH264 || activeEncoder == null) && (force || it.canAcceptFrame(nowNs))
                }

                if (readyH264.isEmpty() && readyJpeg.isEmpty()) {
                    Thread.sleep(6)
                    continue
                }

                val generation = bridge.currentFrameGeneration()
                val hasLocalReader = generation != null
                val minIntervalNs = frameIntervalNs(requestedFps, hasLocalReader, info.maxFps)
                val elapsedNs = nowNs - lastCaptureAtNs
                if (!force && lastCaptureAtNs != 0L && elapsedNs < minIntervalNs) {
                    val remainingMs = ((minIntervalNs - elapsedNs) / 1_000_000L).coerceIn(1L, 10L)
                    Thread.sleep(remainingMs)
                    continue
                }

                val needIdleSharpen = readyJpeg.isNotEmpty() &&
                    !force &&
                    lastSentQuality < HIGH_QUALITY &&
                    lastMotionAtNs != 0L &&
                    (nowNs - lastMotionAtNs) >= IDLE_SHARPEN_DELAY_NS

                if (hasLocalReader && !force && !needIdleSharpen && generation == lastGeneration) {
                    val waitMs = if (readyJpeg.isNotEmpty() && lastSentQuality < HIGH_QUALITY) 50L else 120L
                    bridge.waitForNextFrame(generation!!, waitMs)
                    continue
                }

                lastCaptureAtNs = nowNs
                var updatedGeneration: Long? = null

                // Fast hardware H.264 path (zero JPEG encode, zero full-res Bitmap copy).
                if (activeEncoder != null && readyH264.isNotEmpty()) {
                    val slowestH264Ms = readyH264.maxOfOrNull { it.estimatedFrameMs() } ?: 20.0
                    val targetBitrate = when {
                        slowestH264Ms >= 130.0 -> 1_600_000
                        slowestH264Ms >= 65.0 -> 2_600_000
                        else -> 3_800_000
                    }
                    activeEncoder.updateBitrate(targetBitrate)
                    if (force || readyH264.any { it.needsKeyFrame }) {
                        activeEncoder.requestKeyFrame()
                    }
                    val renderedGen = bridge.renderLatestFrameForH264(activeEncoder)
                    if (renderedGen != null) {
                        updatedGeneration = renderedGen
                    }
                }

                // Fallback / compatible JPEG path for clients not using H.264.
                if (readyJpeg.isNotEmpty()) {
                    val slowestMs = readyJpeg.maxOfOrNull { it.estimatedFrameMs() } ?: 20.0
                    val (nextTier, adaptiveProfile) = selectQualityProfile(qualityTier, slowestMs)
                    qualityTier = nextTier
                    val profile = if (needIdleSharpen) {
                        QualityProfile(HIGH_WIDTH, SHARPEN_QUALITY)
                    } else {
                        adaptiveProfile
                    }

                    val frame = bridge.captureFrame(profile.maxWidth, profile.quality)
                    if (frame == null) {
                        if (updatedGeneration == null) {
                            Thread.sleep(60)
                            continue
                        }
                    } else {
                        val newGen = frame.generation ?: generation
                        val genChanged = hasLocalReader && newGen != lastGeneration
                        updatedGeneration = newGen

                        val shouldSend = if (force || needIdleSharpen || genChanged) {
                            true
                        } else {
                            val hash = crc32(frame.jpeg)
                            if (hash != lastHash) {
                                lastHash = hash
                                true
                            } else {
                                false
                            }
                        }

                        if (shouldSend) {
                            if (genChanged || force) {
                                lastHash = crc32(frame.jpeg)
                            }
                            if (!needIdleSharpen) {
                                lastMotionAtNs = nowNs
                            }
                            lastSentQuality = profile.quality
                            val item = OutboundFrame(bytes = frame.jpeg, isH264 = false)
                            for (client in readyJpeg) client.enqueueJpeg(item)
                        }
                    }
                }

                if (updatedGeneration != null) {
                    lastGeneration = updatedGeneration
                } else if (hasLocalReader) {
                    lastGeneration = generation
                }
                forceNextFrame = false
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                Log.w(TAG, "Frame pump error: ${e.message}")
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun normalizeFps(raw: Int): Int = when (raw) {
        15, 30, 60, 120 -> raw
        else -> 0
    }

    private fun effectiveFps(requested: Int, maxFps: Int): Int {
        val normalized = normalizeFps(requested)
        return if (normalized == 120 && maxFps < 120) 60 else normalized
    }

    private fun frameIntervalNs(requested: Int, hasLocalReader: Boolean, maxFps: Int): Long {
        val effective = effectiveFps(requested, maxFps)
        return if (effective > 0) {
            1_000_000_000L / effective
        } else if (hasLocalReader) {
            33_333_333L
        } else {
            66_666_667L
        }
    }

    private fun crc32(bytes: ByteArray): Int {
        val crc = CRC32()
        crc.update(bytes)
        return crc.value.toInt()
    }

    // ── HTTP helpers ─────────────────────────────────────────────────────

    private data class HttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
    )

    private fun readRequest(input: BufferedInputStream): HttpRequest? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(' ', limit = 3)
        if (parts.size < 2) return null

        val headers = HashMap<String, String>()
        var total = requestLine.length
        while (true) {
            val line = readLine(input) ?: return null
            total += line.length
            if (total > MAX_HEADER_BYTES) return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        return HttpRequest(parts[0].uppercase(), parts[1], headers)
    }

    /** Read one CRLF-terminated line without buffering past the line. */
    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var previous = -1
        var count = 0
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buffer.size() == 0) null else buffer.toString("ISO-8859-1")
            }
            count++
            if (count > MAX_HEADER_BYTES) return null
            if (b == '\n'.code && previous == '\r'.code) {
                val bytes = buffer.toByteArray()
                return String(bytes, 0, (bytes.size - 1).coerceAtLeast(0), Charsets.ISO_8859_1)
            }
            buffer.write(b)
            previous = b
        }
    }

    private fun loadAppIconPng(): ByteArray {
        val selected = AppIconManager.selected(context)
        if (cachedIconKey == selected && cachedIconPng.isNotEmpty()) {
            return cachedIconPng
        }
        val iconRes = when (selected) {
            1 -> R.mipmap.ic_launcher_v1
            2 -> R.mipmap.ic_launcher_v2
            3 -> R.mipmap.ic_launcher_v3
            4 -> R.mipmap.ic_launcher_v4
            5 -> R.mipmap.ic_launcher_v5
            6 -> R.mipmap.ic_launcher_v6
            7 -> R.mipmap.ic_launcher_v7
            else -> R.mipmap.ic_launcher_v8
        }
        return try {
            val drawable = ContextCompat.getDrawable(context, iconRes) ?: return ByteArray(0)
            val size = 128
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            val png = out.toByteArray()
            cachedIconPng = png
            cachedIconKey = selected
            png
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load app icon for favicon: ${e.message}")
            ByteArray(0)
        }
    }

    private fun respond(
        output: OutputStream,
        status: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: String = "",
        cacheControl: String = "no-store",
    ) {
        val head = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: $cacheControl\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n" +
            extraHeaders +
            "\r\n"
        try {
            output.write(head.toByteArray(Charsets.ISO_8859_1))
            output.write(body)
            output.flush()
        } catch (_: Exception) {
            // Client went away.
        }
    }

    private fun tokenMatches(candidate: String?): Boolean {
        if (candidate.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            token.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8)
        )
    }

    private fun queryParam(target: String, name: String): String? {
        val query = target.substringAfter('?', "")
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val separator = pair.indexOf('=')
            val key = if (separator >= 0) pair.substring(0, separator) else pair
            if (key != name) continue
            val raw = if (separator >= 0) pair.substring(separator + 1) else ""
            return try {
                URLDecoder.decode(raw, "UTF-8")
            } catch (_: Exception) {
                raw
            }
        }
        return null
    }

    // ── WebSocket connection ─────────────────────────────────────────────

    private data class OutboundFrame(
        val bytes: ByteArray,
        val isH264: Boolean,
        val isConfig: Boolean = false,
        val isKeyFrame: Boolean = false,
    )

    private inner class WsConnection(
        private val socket: Socket,
        private val input: BufferedInputStream,
        private val output: BufferedOutputStream,
    ) {
        private val writeLock = Any()
        private val queueLock = Any()
        private val frameQueue = ArrayBlockingQueue<OutboundFrame>(8)
        private var writerThread: Thread? = null

        @Volatile
        private var open = true
        @Volatile
        private var control = true
        @Volatile
        var useH264 = false
            private set
        @Volatile
        var needsKeyFrame = false
            private set
        @Volatile
        private var sentConfig = false
        @Volatile
        private var clientSupportsAck = false
        private val inFlightFrames = AtomicInteger(0)
        @Volatile
        private var lastFrameSentAtNs = 0L
        @Volatile
        private var smoothedFrameMs = 20.0
        private val sentTimestampsNs = ArrayDeque<Long>()
        private val metricsLock = Any()

        private var pointerDown = false
        private var downTime = 0L
        private var lastX = 0f
        private var lastY = 0f

        private var fragmentOpcode = -1
        private val fragmentBuffer = ByteArrayOutputStream()

        fun start() {
            writerThread = thread(name = "WebRemoteWriter", isDaemon = true) { writerLoop() }
            try {
                readLoop()
            } catch (e: Exception) {
                if (open) Log.d(TAG, "WebSocket read ended: ${e.message}")
            } finally {
                close()
            }
        }

        fun canAcceptFrame(nowNs: Long): Boolean {
            if (!open) return false
            if (!clientSupportsAck) {
                return frameQueue.remainingCapacity() > 0
            }
            val limit = if (useH264) MAX_H264_IN_FLIGHT_FRAMES else MAX_IN_FLIGHT_FRAMES
            val inFlight = inFlightFrames.get()
            if (inFlight < limit) return true
            val lastSent = lastFrameSentAtNs
            if (lastSent != 0L && (nowNs - lastSent) >= ACK_STALL_TIMEOUT_NS) {
                // Safety valve in case an ACK was lost or the browser tab was throttled.
                inFlightFrames.set(0)
                synchronized(metricsLock) { sentTimestampsNs.clear() }
                return true
            }
            return false
        }

        fun estimatedFrameMs(): Double = smoothedFrameMs

        fun enqueueJpeg(frame: OutboundFrame) {
            if (!open) return
            synchronized(queueLock) {
                frameQueue.clear()
                frameQueue.offer(frame)
            }
        }

        fun enqueueH264(frame: OutboundFrame) {
            if (!open || !useH264) return
            synchronized(queueLock) {
                if (frame.isConfig) {
                    sentConfig = true
                    frameQueue.clear()
                    frameQueue.offer(frame)
                    return
                }
                if (!sentConfig) {
                    val cfg = synchronized(h264Lock) { h264Encoder?.latestConfig }
                    if (cfg != null) {
                        val cfgPacket = packH264Packet(H264EncodedFrame(isConfig = true, isKeyFrame = false, ptsUs = 0L, data = cfg))
                        frameQueue.clear()
                        frameQueue.offer(OutboundFrame(cfgPacket, isH264 = true, isConfig = true))
                        sentConfig = true
                    }
                }
                if (frame.isKeyFrame) {
                    // Keep any queued config packet, drop stale P-frames so keyframe renders immediately.
                    val preserved = ArrayList<OutboundFrame>(2)
                    while (true) {
                        val item = frameQueue.poll() ?: break
                        if (item.isConfig) preserved.add(item)
                    }
                    for (item in preserved) frameQueue.offer(item)
                    frameQueue.offer(frame)
                    needsKeyFrame = false
                    return
                }
                if (needsKeyFrame) {
                    // Wait for next IDR keyframe so decoder never sees broken P-frame references.
                    return
                }
                if (!frameQueue.offer(frame)) {
                    // Network congested: drop this P-frame and ask encoder for a clean recovery IDR.
                    needsKeyFrame = true
                    requestH264KeyFrame()
                }
            }
        }

        fun fallbackToJpeg() {
            if (!useH264) return
            useH264 = false
            needsKeyFrame = false
            sentConfig = false
            synchronized(queueLock) { frameQueue.clear() }
            forceNextFrame = true
            sendState()
        }

        fun sendState() {
            if (!open) return
            val info = bridge.displayInfo()
            val effective = effectiveFps(requestedFps, info.maxFps)
            val activeCodec = if (useH264 && !h264Unavailable && bridge.supportsH264()) "h264" else "jpeg"
            sendJson(
                JSONObject()
                    .put("t", "state")
                    .put("displayId", info.displayId)
                    .put("width", info.width)
                    .put("height", info.height)
                    .put("agent", info.agentState)
                    .put("displayState", info.displayState)
                    .put("control", control)
                    .put("maxFps", info.maxFps)
                    .put("fps", effective)
                    .put("screenOn", info.screenOn)
                    .put("codec", activeCodec)
            )
        }

        fun sendFps(fps: Int) {
            if (!open) return
            sendJson(JSONObject().put("t", "fps").put("fps", fps))
        }

        fun sendDisplayDestroyed() {
            if (!open) return
            sendJson(JSONObject().put("t", "display_destroyed"))
        }

        fun sendActionResult(action: String, ok: Boolean, message: String) {
            if (!open) return
            sendJson(
                JSONObject()
                    .put("t", "action_result")
                    .put("action", action)
                    .put("ok", ok)
                    .put("message", message)
            )
        }

        fun releaseControlIfActive() {
            if (control) setControl(false)
        }

        fun close() {
            if (!open) return
            open = false
            val wasControl = control
            control = false
            pointerDown = false
            if (wasControl) {
                runCatching { bridge.setControlActive(false) }
            }
            clients.remove(this)
            runCatching { socket.close() }
        }

        // ── writer ──────────────────────────────────────────────────────

        private fun writerLoop() {
            while (open) {
                val frame = try {
                    frameQueue.poll(500, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                val startNs = System.nanoTime()
                if (!writeFrame(OP_BINARY, frame.bytes)) break
                val endNs = System.nanoTime()
                val writeMs = (endNs - startNs) / 1_000_000.0
                lastFrameSentAtNs = endNs
                if (clientSupportsAck) {
                    if (!frame.isConfig) {
                        inFlightFrames.incrementAndGet()
                        synchronized(metricsLock) {
                            sentTimestampsNs.addLast(startNs)
                            while (sentTimestampsNs.size > 8) sentTimestampsNs.removeFirst()
                        }
                    }
                } else {
                    updateSmoothedFrameMs(writeMs)
                }
            }
        }

        private fun updateSmoothedFrameMs(sampleMs: Double) {
            val clamped = sampleMs.coerceIn(1.0, 2000.0)
            // Faster ramp-down on congestion, gentler recovery to avoid jitter.
            val alpha = if (clamped > smoothedFrameMs) 0.35 else 0.15
            smoothedFrameMs = smoothedFrameMs * (1.0 - alpha) + clamped * alpha
        }

        private fun onFrameAck() {
            clientSupportsAck = true
            inFlightFrames.updateAndGet { (it - 1).coerceAtLeast(0) }
            val sentAt = synchronized(metricsLock) {
                if (sentTimestampsNs.isNotEmpty()) sentTimestampsNs.removeFirst() else 0L
            }
            if (sentAt != 0L) {
                val rttMs = (System.nanoTime() - sentAt) / 1_000_000.0
                updateSmoothedFrameMs(rttMs)
            }
        }

        private fun sendJson(obj: JSONObject) {
            writeFrame(OP_TEXT, obj.toString().toByteArray(Charsets.UTF_8))
        }

        private fun writeFrame(opcode: Int, payload: ByteArray): Boolean {
            synchronized(writeLock) {
                if (!open) return false
                return try {
                    output.write(frameHeader(opcode, payload.size))
                    output.write(payload)
                    output.flush()
                    true
                } catch (e: Exception) {
                    close()
                    false
                }
            }
        }

        private fun frameHeader(opcode: Int, length: Int): ByteArray {
            val first = (0x80 or opcode).toByte()
            return when {
                length < 126 -> byteArrayOf(first, length.toByte())
                length <= 0xFFFF -> byteArrayOf(
                    first, 126.toByte(),
                    (length ushr 8).toByte(), length.toByte()
                )
                else -> {
                    val header = ByteArray(10)
                    header[0] = first
                    header[1] = 127.toByte()
                    val value = length.toLong()
                    for (i in 0 until 8) {
                        header[2 + i] = ((value ushr (56 - 8 * i)) and 0xFF).toByte()
                    }
                    header
                }
            }
        }

        // ── reader ──────────────────────────────────────────────────────

        private fun readLoop() {
            socket.soTimeout = 0
            while (open) {
                val frame = readFrame() ?: break
                when (frame.opcode) {
                    OP_CLOSE -> {
                        writeFrame(OP_CLOSE, ByteArray(0))
                        break
                    }
                    OP_PING -> writeFrame(OP_PONG, frame.payload)
                    OP_PONG -> Unit
                    OP_TEXT, OP_BINARY -> {
                        if (frame.fin) {
                            dispatch(frame.opcode, frame.payload)
                        } else {
                            fragmentOpcode = frame.opcode
                            fragmentBuffer.reset()
                            fragmentBuffer.write(frame.payload)
                        }
                    }
                    OP_CONTINUATION -> {
                        if (fragmentOpcode == -1) continue
                        if (fragmentBuffer.size() + frame.payload.size > MAX_MESSAGE_BYTES) break
                        fragmentBuffer.write(frame.payload)
                        if (frame.fin) {
                            val payload = fragmentBuffer.toByteArray()
                            val opcode = fragmentOpcode
                            fragmentOpcode = -1
                            fragmentBuffer.reset()
                            dispatch(opcode, payload)
                        }
                    }
                }
            }
        }

        private fun dispatch(opcode: Int, payload: ByteArray) {
            if (opcode == OP_TEXT) {
                handleMessage(String(payload, Charsets.UTF_8))
            }
        }

        private fun readFrame(): WsFrame? {
            val first = input.read()
            if (first == -1) return null
            val second = input.read()
            if (second == -1) return null

            val fin = (first and 0x80) != 0
            val opcode = first and 0x0F
            val masked = (second and 0x80) != 0
            var length = (second and 0x7F).toLong()
            if (length == 126L) {
                length = readUnsigned(2)
            } else if (length == 127L) {
                length = readUnsigned(8)
            }
            if (length < 0 || length > MAX_MESSAGE_BYTES) {
                throw IOException("WebSocket frame too large: $length")
            }
            if (!masked) {
                throw IOException("Client WebSocket frame is not masked")
            }

            val mask = ByteArray(4)
            readFully(mask)

            val payload = ByteArray(length.toInt())
            readFully(payload)
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            return WsFrame(fin, opcode, payload)
        }

        private fun readUnsigned(bytes: Int): Long {
            var value = 0L
            repeat(bytes) {
                val b = input.read()
                if (b == -1) throw EOFException()
                value = (value shl 8) or b.toLong()
            }
            return value
        }

        private fun readFully(target: ByteArray) {
            var offset = 0
            while (offset < target.size) {
                val read = input.read(target, offset, target.size - offset)
                if (read == -1) throw EOFException()
                offset += read
            }
        }

        // ── messages ────────────────────────────────────────────────────

        private fun handleMessage(text: String) {
            val message = try {
                JSONObject(text)
            } catch (_: Exception) {
                return
            }
            when (message.optString("t")) {
                "hello" -> {
                    if (message.optBoolean("ack", false)) {
                        clientSupportsAck = true
                    }
                    applyCodecPreference(message.optString("codec", "jpeg"))
                    if (message.has("fps")) {
                        applyFps(message.opt("fps"))
                    }
                    forceNextFrame = true
                    sendState()
                }
                "codec" -> {
                    applyCodecPreference(message.optString("codec", "jpeg"))
                    forceNextFrame = true
                    sendState()
                }
                "keyframe" -> {
                    if (useH264) {
                        needsKeyFrame = true
                        requestH264KeyFrame()
                    }
                    forceNextFrame = true
                }
                "fps" -> {
                    val applied = applyFps(message.opt("fps"))
                    for (client in clients) client.sendFps(applied)
                }
                "control" -> setControl(message.optBoolean("enabled", false))
                "wake_takeover" -> handleWakeAndTakeover()
                "destroy_display" -> {
                    val error = bridge.destroyVirtualDisplay()
                    if (error != null) {
                        sendJson(JSONObject().put("t", "error").put("message", error))
                    } else {
                        for (client in clients) {
                            client.releaseControlIfActive()
                            client.sendDisplayDestroyed()
                            client.sendState()
                        }
                    }
                }
                "create_display" -> {
                    bridge.createVirtualDisplay()
                    forceNextFrame = true
                    sendState()
                }
                "touch" -> handleTouch(message)
                "ack" -> onFrameAck()
                "key" -> {
                    if (!control) return
                    val key = message.optString("key")
                    if (key.isNotEmpty()) {
                        scope.launch { bridge.injectKey(key) }
                    }
                }
                "text" -> {
                    if (!control) return
                    val value = message.optString("text")
                    if (value.isNotEmpty()) {
                        scope.launch { bridge.injectText(value) }
                    }
                }
                "show_ime" -> {
                    if (!control) return
                    scope.launch {
                        val (shown, statusMsg) = bridge.showSystemKeyboard()
                        sendJson(
                            JSONObject()
                                .put("t", "ime")
                                .put("shown", shown)
                                .put("message", statusMsg)
                        )
                    }
                }
                "list_apps" -> {
                    scope.launch {
                        val (topPkg, apps) = bridge.listLaunchableApps()
                        val arr = JSONArray()
                        for (app in apps) {
                            arr.put(
                                JSONObject()
                                    .put("pkg", app.packageName)
                                    .put("label", app.label)
                                    .put("top", app.isTop)
                                    .put("system", app.isSystem)
                            )
                        }
                        sendJson(
                            JSONObject()
                                .put("t", "apps")
                                .put("topPackage", topPkg ?: JSONObject.NULL)
                                .put("apps", arr)
                        )
                    }
                }
                "launch_app" -> {
                    val pkg = message.optString("pkg")
                    if (pkg.isNotEmpty()) {
                        scope.launch {
                            val (ok, msg) = bridge.launchAppOnDisplay(pkg)
                            if (ok) {
                                forceNextFrame = true
                                for (client in clients) client.sendState()
                            }
                            sendActionResult("launch_app", ok, msg)
                        }
                    }
                }
                "stop_app", "restart_app" -> {
                    val action = message.optString("t")
                    val restart = action == "restart_app"
                    scope.launch {
                        val (ok, msg) = bridge.stopOrRestartCurrentApp(restart)
                        if (ok) forceNextFrame = true
                        sendActionResult(action, ok, msg)
                    }
                }
                "get_clipboard" -> {
                    scope.launch {
                        val (ok, clipText) = bridge.getClipboardText()
                        sendJson(
                            JSONObject()
                                .put("t", "clipboard")
                                .put("ok", ok)
                                .put("text", clipText)
                        )
                    }
                }
                "set_clipboard" -> {
                    val clipText = message.optString("text", "")
                    val paste = message.optBoolean("paste", false)
                    scope.launch {
                        val (ok, msg) = bridge.setClipboardText(clipText, paste)
                        if (ok && paste) forceNextFrame = true
                        sendActionResult("set_clipboard", ok, msg)
                    }
                }
                "rotate_display" -> {
                    scope.launch {
                        val (ok, msg) = bridge.rotateVirtualDisplay()
                        if (ok) {
                            for (client in clients) {
                                if (client.useH264) client.needsKeyFrame = true
                                client.sendState()
                            }
                            requestH264KeyFrame()
                            forceNextFrame = true
                        }
                        sendActionResult("rotate_display", ok, msg)
                    }
                }
                "recreate_display" -> {
                    scope.launch {
                        val (ok, msg) = bridge.recreateVirtualDisplay()
                        if (ok) {
                            for (client in clients) {
                                if (client.useH264) client.needsKeyFrame = true
                                client.sendState()
                            }
                            requestH264KeyFrame()
                            forceNextFrame = true
                        }
                        sendActionResult("recreate_display", ok, msg)
                    }
                }
                "ping" -> sendJson(JSONObject().put("t", "pong"))
            }
        }

        private fun applyCodecPreference(raw: String) {
            val wantH264 = raw.startsWith("h264", ignoreCase = true)
            val enable = wantH264 && !h264Unavailable && bridge.supportsH264()
            if (enable != useH264) {
                useH264 = enable
                sentConfig = false
                needsKeyFrame = enable
                synchronized(queueLock) { frameQueue.clear() }
                inFlightFrames.set(0)
                synchronized(metricsLock) { sentTimestampsNs.clear() }
            }
            if (enable) {
                needsKeyFrame = true
                requestH264KeyFrame()
            }
        }

        private fun applyFps(raw: Any?): Int {
            val parsed = when (raw) {
                is Number -> raw.toInt()
                is String -> if (raw.equals("auto", ignoreCase = true)) 0 else raw.toIntOrNull() ?: 0
                else -> 0
            }
            val effective = effectiveFps(parsed, bridge.displayInfo().maxFps)
            requestedFps = effective
            return effective
        }

        private fun setControl(enabled: Boolean) {
            if (enabled == control) return
            control = enabled
            if (!enabled && pointerDown) {
                bridge.injectTouch(MotionEvent.ACTION_UP, lastX, lastY, downTime)
                pointerDown = false
            }
            bridge.setControlActive(enabled)
            sendJson(JSONObject().put("t", "control").put("enabled", enabled))
            sendState()
        }

        private fun handleWakeAndTakeover() {
            val info = bridge.displayInfo()
            val wasControl = control
            if (!control) {
                setControl(true)
            }
            var woke = false
            if (!info.screenOn) {
                woke = bridge.injectKey("power")
                forceNextFrame = true
            }
            sendJson(
                JSONObject()
                    .put("t", "wake_takeover")
                    .put("woke", woke)
                    .put("control", control)
                    .put("tookOver", !wasControl && control)
            )
            sendState()
        }

        private fun handleTouch(message: JSONObject) {
            if (!control) return
            val info = bridge.displayInfo()
            if (info.displayId < 0 || info.width <= 0 || info.height <= 0) return

            val nx = message.optDouble("x", 0.0).toFloat().coerceIn(0f, 1f)
            val ny = message.optDouble("y", 0.0).toFloat().coerceIn(0f, 1f)
            val x = nx * (info.width - 1)
            val y = ny * (info.height - 1)

            val action = when (message.optString("a")) {
                "down" -> {
                    downTime = SystemClock.uptimeMillis()
                    pointerDown = true
                    lastX = x
                    lastY = y
                    MotionEvent.ACTION_DOWN
                }
                "move" -> {
                    lastX = x
                    lastY = y
                    MotionEvent.ACTION_MOVE
                }
                "up" -> {
                    lastX = x
                    lastY = y
                    pointerDown = false
                    MotionEvent.ACTION_UP
                }
                "cancel" -> {
                    pointerDown = false
                    MotionEvent.ACTION_CANCEL
                }
                else -> return
            }
            bridge.injectTouch(action, x, y, downTime)
        }
    }

    private data class WsFrame(
        val fin: Boolean,
        val opcode: Int,
        val payload: ByteArray,
    )
}
