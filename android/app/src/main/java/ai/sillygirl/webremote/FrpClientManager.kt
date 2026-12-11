package ai.sillygirl.webremote

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import kotlin.concurrent.thread

/**
 * Manages the lifecycle of the bundled `libfrpc.so` subprocess that exposes
 * the local [WebRemoteServer] over an FRP tunnel.
 */
class FrpClientManager(private val context: Context) {

    enum class State {
        STOPPED,
        CONNECTING,
        CONNECTED,
        ERROR,
    }

    companion object {
        private const val TAG = "FrpClientManager"
        private const val LIB_FRPC = "libfrpc.so"
        private const val CONFIG_FILE_NAME = "frpc-webremote.toml"

        fun resolveBinary(context: Context): File? {
            val dir = context.applicationInfo?.nativeLibraryDir ?: return null
            val file = File(dir, LIB_FRPC)
            return if (file.exists() && file.canExecute()) file else null
        }

        internal fun extractErrorFromLog(line: String): String? {
            val lower = line.lowercase()
            return when {
                "token in login doesn't match" in lower ||
                    "authorization failed" in lower ->
                    "Authentication failed (invalid token/password)"
                "port already used" in lower ->
                    "Remote port is already in use on the server"
                "port not allowed" in lower ->
                    "Remote port is not allowed by server configuration"
                "proxy name" in lower && "already exists" in lower ->
                    "Proxy name already exists on the server"
                "login to server failed" in lower ->
                    line.substringAfter("login to server failed:", line).trim()
                        .ifEmpty { "Login to FRP server failed" }
                "start error" in lower ->
                    line.substringAfter("start error:", line).trim()
                        .ifEmpty { "Proxy start error" }
                "[e]" in lower ->
                    line.substringAfter("[E]", line).trim()
                        .ifEmpty { line.trim() }
                else -> null
            }
        }
    }

    @Volatile
    var state: State = State.STOPPED
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var activeConfig: FrpConfig? = null
        private set

    private val lock = Any()
    private var process: Process? = null
    private var readerThread: Thread? = null

    @Volatile
    private var shouldRun = false

    val isRunning: Boolean
        get() = synchronized(lock) { process?.isAlive == true }

    fun start(config: FrpConfig): Boolean {
        synchronized(lock) {
            stopLocked()

            val validation = config.validate()
            if (validation != null) {
                state = State.ERROR
                lastError = validation.name
                return false
            }

            val binary = resolveBinary(context)
            if (binary == null) {
                state = State.ERROR
                lastError = "frpc binary not found"
                Log.e(TAG, "libfrpc.so not found in nativeLibraryDir")
                return false
            }

            val configFile = File(context.filesDir, CONFIG_FILE_NAME)
            try {
                configFile.writeText(config.toToml(loginFailExit = false), Charsets.UTF_8)
            } catch (e: Exception) {
                state = State.ERROR
                lastError = e.message ?: "Failed to write frpc config"
                Log.e(TAG, "Failed to write frpc config", e)
                return false
            }

            return try {
                val proc = ProcessBuilder(binary.absolutePath, "-c", configFile.absolutePath)
                    .redirectErrorStream(true)
                    .start()
                process = proc
                activeConfig = config
                shouldRun = true
                state = State.CONNECTING
                lastError = null
                readerThread = thread(name = "FrpcLogReader", isDaemon = true) {
                    monitorProcess(proc)
                }
                Log.i(
                    TAG,
                    "Started frpc -> ${config.serverAddr}:${config.serverPort} " +
                        "(remotePort=${config.remotePort}, localPort=${config.localPort}, wss=${config.wssEnabled})"
                )
                true
            } catch (e: Exception) {
                state = State.ERROR
                lastError = e.message ?: e.javaClass.simpleName
                Log.e(TAG, "Failed to start frpc", e)
                false
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        shouldRun = false
        val proc = process
        process = null
        activeConfig = null
        if (proc != null) {
            runCatching { proc.destroy() }
            if (proc.isAlive) {
                runCatching { proc.destroyForcibly() }
            }
        }
        readerThread?.interrupt()
        readerThread = null
        state = State.STOPPED
        lastError = null
    }

    private fun monitorProcess(proc: Process) {
        try {
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    Log.d(TAG, "[frpc] $line")
                    handleLogLine(line)
                }
            }
        } catch (_: Exception) {
            // Stream closed on stop
        }

        val exitCode = runCatching { proc.waitFor() }.getOrNull()
        synchronized(lock) {
            if (process === proc) {
                process = null
                if (shouldRun) {
                    shouldRun = false
                    state = State.ERROR
                    if (lastError.isNullOrBlank()) {
                        lastError = "frpc exited unexpectedly (code=${exitCode ?: "?"})"
                    }
                    Log.w(TAG, "frpc exited unexpectedly: code=$exitCode, error=$lastError")
                }
            }
        }
    }

    internal fun handleLogLine(line: String) {
        val lower = line.lowercase()
        if ("start proxy success" in lower) {
            state = State.CONNECTED
            lastError = null
            return
        }
        val err = extractErrorFromLog(line)
        if (err != null) {
            lastError = err
            if (state != State.STOPPED) {
                state = State.ERROR
            }
        }
    }
}
