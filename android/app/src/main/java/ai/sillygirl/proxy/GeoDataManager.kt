package ai.sillygirl.proxy

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Manages the mihomo GeoIP database (`geoip.metadb`):
 * 1. Extracts the bundled `assets/mihomo/geoip.metadb` into `filesDir/mihomo/geoip.metadb`
 *    on first use so connecting never blocks on downloading GeoIP data.
 * 2. Allows the user to manually download/update the latest `geoip.metadb` from
 *    official MetaCubeX mirrors.
 */
object GeoDataManager {
    private const val TAG = "GeoDataManager"
    private const val ASSET_GEOIP_PATH = "mihomo/geoip.metadb"
    private const val GEOIP_FILE_NAME = "geoip.metadb"
    private const val MIN_VALID_BYTES = 100_000L

    private val MIRROR_URLS = listOf(
        "https://testingcf.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/geoip.metadb",
        "https://fastly.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/geoip.metadb",
        "https://github.com/MetaCubeX/meta-rules-dat/releases/latest/download/geoip.metadb",
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    data class GeoIpInfo(
        val exists: Boolean,
        val sizeBytes: Long,
        val lastModified: Long,
    ) {
        fun formatDate(): String {
            if (lastModified <= 0L) return ""
            return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(lastModified))
        }
    }

    fun geoIpFile(context: Context): File =
        File(File(context.applicationContext.filesDir, "mihomo").apply { mkdirs() }, GEOIP_FILE_NAME)

    /**
     * Copies the bundled `geoip.metadb` from APK assets if not yet present in `filesDir/mihomo/`.
     * Safe to call repeatedly; returns true if a valid `geoip.metadb` is available on disk.
     */
    fun ensureBundledGeoIpExtracted(context: Context): Boolean {
        val target = geoIpFile(context)
        if (target.exists() && target.length() >= MIN_VALID_BYTES) {
            return true
        }
        return try {
            val tmp = File(target.parentFile, "$GEOIP_FILE_NAME.extract.tmp")
            context.applicationContext.assets.open(ASSET_GEOIP_PATH).use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (tmp.length() < MIN_VALID_BYTES) {
                tmp.delete()
                return false
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            Log.i(TAG, "Extracted bundled geoip.metadb (${target.length()} bytes)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "No bundled geoip.metadb asset available: ${e.message}")
            false
        }
    }

    fun getInfo(context: Context): GeoIpInfo {
        ensureBundledGeoIpExtracted(context)
        val file = geoIpFile(context)
        return if (file.exists() && file.length() > 0L) {
            GeoIpInfo(true, file.length(), file.lastModified())
        } else {
            GeoIpInfo(false, 0L, 0L)
        }
    }

    /**
     * Downloads the latest `geoip.metadb` from official MetaCubeX mirrors and
     * atomically replaces `filesDir/mihomo/geoip.metadb`.
     */
    fun updateFromNetwork(context: Context): Result<GeoIpInfo> {
        val target = geoIpFile(context)
        val tmp = File(target.parentFile, "$GEOIP_FILE_NAME.download.tmp")
        var lastError: Throwable? = null

        for (url in MIRROR_URLS) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "clash.meta/v1.19.29")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code} ($url)")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty body ($url)")
                    body.byteStream().use { input ->
                        tmp.outputStream().use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                }
                if (tmp.length() < MIN_VALID_BYTES) {
                    tmp.delete()
                    throw IllegalStateException("Downloaded geoip.metadb too small (${tmp.length()} bytes)")
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                target.setLastModified(System.currentTimeMillis())
                Log.i(TAG, "Updated geoip.metadb from $url (${target.length()} bytes)")
                return Result.success(GeoIpInfo(true, target.length(), target.lastModified()))
            } catch (e: Exception) {
                tmp.delete()
                lastError = e
                Log.w(TAG, "GeoIP mirror failed ($url): ${e.message}")
            }
        }
        return Result.failure(lastError ?: IllegalStateException("所有 GeoIP 镜像下载失败"))
    }
}
