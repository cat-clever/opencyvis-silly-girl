package ai.sillygirl.proxy

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Cross-process debug log store (`filesDir/mihomo/proxy_debug.log`) shared
 * between the `:core` VpnService / mihomo Go kernel and the main UI process.
 */
object ProxyLogStore {
    private const val LOG_FILE_NAME = "proxy_debug.log"
    private const val MAX_LOG_BYTES = 256 * 1024L
    private const val TRIM_KEEP_BYTES = 160 * 1024

    private val lock = Any()

    fun logFile(context: Context): File =
        File(File(context.applicationContext.filesDir, "mihomo").apply { mkdirs() }, LOG_FILE_NAME)

    fun append(context: Context, level: String, message: String) {
        val prefs = ProxyPreferences(context).current()
        if (!prefs.debugLogEnabled && level != "ERROR") return
        appendAlways(context, level, message)
    }

    fun appendAlways(context: Context, level: String, message: String) {
        synchronized(lock) {
            runCatching {
                val file = logFile(context)
                if (file.exists() && file.length() > MAX_LOG_BYTES) {
                    val bytes = file.readBytes()
                    val start = (bytes.size - TRIM_KEEP_BYTES).coerceAtLeast(0)
                    file.writeBytes(bytes.copyOfRange(start, bytes.size))
                }
                val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
                file.appendText("[$ts][$level] $message\n", Charsets.UTF_8)
            }
        }
    }

    fun readTail(context: Context, maxLines: Int = 300): String {
        synchronized(lock) {
            val file = logFile(context)
            if (!file.exists()) return ""
            return runCatching {
                val lines = file.readLines(Charsets.UTF_8)
                if (lines.size <= maxLines) lines.joinToString("\n")
                else lines.takeLast(maxLines).joinToString("\n")
            }.getOrDefault("")
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            runCatching {
                val file = logFile(context)
                if (file.exists()) file.writeText("", Charsets.UTF_8)
            }
        }
    }
}
