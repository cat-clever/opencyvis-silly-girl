package ai.sillygirl.proxy

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * Manages all mihomo Geo databases (`geoip.metadb`, `GeoSite.dat`, `GeoIP.dat`, `ASN.mmdb`):
 * 1. Extracts all bundled files from `assets/mihomo/` into `filesDir/mihomo/` on first use
 *    so connecting never blocks or fails trying to download Geo files from GitHub.
 * 2. Allows the user to manually update all Geo databases from official MetaCubeX mirrors.
 */
object GeoDataManager {
    private const val TAG = "GeoDataManager"
    private const val ASSET_DIR = "mihomo"

    data class GeoAssetSpec(
        val localFileName: String,
        val remoteFileName: String,
        val minValidBytes: Long,
    )

    val ALL_SPECS = listOf(
        GeoAssetSpec("geoip.metadb", "geoip.metadb", 100_000L),
        GeoAssetSpec("GeoSite.dat", "geosite.dat", 100_000L),
        GeoAssetSpec("GeoIP.dat", "geoip.dat", 100_000L),
        GeoAssetSpec("ASN.mmdb", "GeoLite2-ASN.mmdb", 100_000L),
    )

    private fun mirrorUrls(remoteFileName: String): List<String> = listOf(
        "https://testingcf.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/$remoteFileName",
        "https://fastly.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/$remoteFileName",
        "https://github.com/MetaCubeX/meta-rules-dat/releases/latest/download/$remoteFileName",
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    data class GeoDataSummary(
        val readyCount: Int,
        val totalCount: Int,
        val totalSizeBytes: Long,
        val lastModified: Long,
    ) {
        val allReady: Boolean get() = readyCount == totalCount && totalCount > 0

        fun formatDate(): String {
            if (lastModified <= 0L) return ""
            return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(lastModified))
        }
    }

    private fun mihomoDir(context: Context): File =
        File(context.applicationContext.filesDir, "mihomo").apply { mkdirs() }

    /**
     * Copies all bundled Geo database files from APK `assets/mihomo/` into
     * `filesDir/mihomo/` if missing or invalid. Safe to call repeatedly.
     */
    fun ensureBundledGeoDataExtracted(context: Context): Int {
        val dir = mihomoDir(context)
        val assets = context.applicationContext.assets
        var ready = 0

        for (spec in ALL_SPECS) {
            val target = File(dir, spec.localFileName)
            if (target.exists() && target.length() >= spec.minValidBytes) {
                ready++
                continue
            }
            val tmp = File(dir, "${spec.localFileName}.extract.tmp")
            val ok = try {
                openBundledAssetStream(assets, spec.localFileName).use { input ->
                    tmp.outputStream().use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                if (tmp.length() >= spec.minValidBytes) {
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                    Log.i(TAG, "Extracted bundled ${spec.localFileName} (${target.length()} bytes)")
                    true
                } else {
                    tmp.delete()
                    false
                }
            } catch (e: Exception) {
                tmp.delete()
                Log.w(TAG, "Bundled asset ${spec.localFileName} not available: ${e.message}")
                false
            }
            if (ok) ready++
        }
        return ready
    }

    private fun openBundledAssetStream(
        assets: android.content.res.AssetManager,
        localFileName: String,
    ): InputStream {
        return try {
            GZIPInputStream(assets.open("$ASSET_DIR/$localFileName.gz"), 64 * 1024)
        } catch (_: Exception) {
            assets.open("$ASSET_DIR/$localFileName")
        }
    }

    fun getSummary(context: Context): GeoDataSummary {
        ensureBundledGeoDataExtracted(context)
        val dir = mihomoDir(context)
        var readyCount = 0
        var totalSize = 0L
        var latestMod = 0L
        for (spec in ALL_SPECS) {
            val f = File(dir, spec.localFileName)
            if (f.exists() && f.length() >= spec.minValidBytes) {
                readyCount++
                totalSize += f.length()
                if (f.lastModified() > latestMod) latestMod = f.lastModified()
            }
        }
        return GeoDataSummary(
            readyCount = readyCount,
            totalCount = ALL_SPECS.size,
            totalSizeBytes = totalSize,
            lastModified = latestMod,
        )
    }

    /**
     * Downloads the latest Geo databases (`geoip.metadb`, `GeoSite.dat`, `GeoIP.dat`, `ASN.mmdb`)
     * from official MetaCubeX mirrors and atomically replaces local files.
     */
    fun updateAllFromNetwork(context: Context): Result<GeoDataSummary> {
        val dir = mihomoDir(context)
        val errors = mutableListOf<String>()

        for (spec in ALL_SPECS) {
            val res = downloadSingleFile(dir, spec)
            res.onFailure { err ->
                errors += "${spec.localFileName}: ${err.message}"
            }
        }

        val summary = getSummary(context)
        return if (errors.isEmpty()) {
            Result.success(summary)
        } else {
            Result.failure(IllegalStateException(errors.joinToString("\n")))
        }
    }

    private fun downloadSingleFile(dir: File, spec: GeoAssetSpec): Result<File> {
        val target = File(dir, spec.localFileName)
        val tmp = File(dir, "${spec.localFileName}.download.tmp")
        var lastError: Throwable? = null

        for (url in mirrorUrls(spec.remoteFileName)) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "clash.meta/v1.19.29")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty body")
                    body.byteStream().use { input ->
                        tmp.outputStream().use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                }
                if (tmp.length() < spec.minValidBytes) {
                    tmp.delete()
                    throw IllegalStateException("File too small (${tmp.length()} bytes)")
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                target.setLastModified(System.currentTimeMillis())
                Log.i(TAG, "Updated ${spec.localFileName} from $url (${target.length()} bytes)")
                return Result.success(target)
            } catch (e: Exception) {
                tmp.delete()
                lastError = e
                Log.w(TAG, "Mirror failed for ${spec.localFileName} ($url): ${e.message}")
            }
        }
        return Result.failure(lastError ?: IllegalStateException("下载失败"))
    }
}
