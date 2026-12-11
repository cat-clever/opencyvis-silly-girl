package ai.sillygirl.proxy

import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.io.File
import java.util.Locale

enum class VpnConnectionState(val value: String) {
    DISCONNECTED("disconnected"),
    CONNECTING("connecting"),
    CONNECTED("connected"),
    ERROR("error");

    companion object {
        fun fromValue(v: String?): VpnConnectionState =
            entries.firstOrNull { it.value == v } ?: DISCONNECTED
    }
}

data class ProxyGroupSnapshot(
    val name: String,
    val now: String,
    val all: List<String>,
)

data class VpnRuntimeStatus(
    val state: VpnConnectionState = VpnConnectionState.DISCONNECTED,
    val errorMessage: String? = null,
    val activeOpenVpnName: String? = null,
    val activeProxyName: String? = null,
    val uploadSpeedBytes: Long = 0L,
    val downloadSpeedBytes: Long = 0L,
    val uploadTotalBytes: Long = 0L,
    val downloadTotalBytes: Long = 0L,
    val proxyGroupsJson: String = "[]",
    val nodeDelaysJson: String = "{}",
    val delaysUpdatedAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    fun parseNodeDelays(): Map<String, Int> = try {
        val obj = JSONObject(nodeDelaysJson)
        val map = linkedMapOf<String, Int>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            map[k] = obj.optInt(k, -1)
        }
        map
    } catch (_: Exception) {
        emptyMap()
    }
    fun parseProxyGroups(): List<ProxyGroupSnapshot> = try {
        val arr = org.json.JSONArray(proxyGroupsJson)
        List(arr.length()) { idx ->
            val obj = arr.getJSONObject(idx)
            val allArr = obj.optJSONArray("all")
            val all = if (allArr != null) {
                List(allArr.length()) { j -> allArr.optString(j) }.filter { it.isNotBlank() }
            } else {
                emptyList()
            }
            ProxyGroupSnapshot(
                name = obj.optString("name"),
                now = obj.optString("now"),
                all = all,
            )
        }.filter { it.name.isNotBlank() }
    } catch (_: Exception) {
        emptyList()
    }
}

/**
 * Cross-process status bridge between the `:core` VpnService process and the main UI process.
 */
object VpnStatusStore {
    const val ACTION_STATUS_CHANGED = "ai.sillygirl.proxy.ACTION_VPN_STATUS_CHANGED"

    private fun statusFile(context: Context): File =
        File(File(context.applicationContext.filesDir, "mihomo").apply { mkdirs() }, "vpn_status.json")

    fun write(context: Context, status: VpnRuntimeStatus) {
        val json = JSONObject().apply {
            put("state", status.state.value)
            put("errorMessage", status.errorMessage ?: "")
            put("activeOpenVpnName", status.activeOpenVpnName ?: "")
            put("activeProxyName", status.activeProxyName ?: "")
            put("uploadSpeedBytes", status.uploadSpeedBytes)
            put("downloadSpeedBytes", status.downloadSpeedBytes)
            put("uploadTotalBytes", status.uploadTotalBytes)
            put("downloadTotalBytes", status.downloadTotalBytes)
            put("proxyGroupsJson", status.proxyGroupsJson)
            put("nodeDelaysJson", status.nodeDelaysJson)
            put("delaysUpdatedAt", status.delaysUpdatedAt)
            put("updatedAt", System.currentTimeMillis())
        }
        val target = statusFile(context)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        runCatching {
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(json.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
        val intent = Intent(ACTION_STATUS_CHANGED).setPackage(context.packageName)
        context.sendBroadcast(intent)
    }

    fun read(context: Context): VpnRuntimeStatus {
        val file = statusFile(context)
        if (!file.exists()) return VpnRuntimeStatus()
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            VpnRuntimeStatus(
                state = VpnConnectionState.fromValue(json.optString("state")),
                errorMessage = json.optString("errorMessage", "").ifBlank { null },
                activeOpenVpnName = json.optString("activeOpenVpnName", "").ifBlank { null },
                activeProxyName = json.optString("activeProxyName", "").ifBlank { null },
                uploadSpeedBytes = json.optLong("uploadSpeedBytes", 0L),
                downloadSpeedBytes = json.optLong("downloadSpeedBytes", 0L),
                uploadTotalBytes = json.optLong("uploadTotalBytes", 0L),
                downloadTotalBytes = json.optLong("downloadTotalBytes", 0L),
                proxyGroupsJson = json.optString("proxyGroupsJson", "[]").ifBlank { "[]" },
                nodeDelaysJson = json.optString("nodeDelaysJson", "{}").ifBlank { "{}" },
                delaysUpdatedAt = json.optLong("delaysUpdatedAt", 0L),
                updatedAt = json.optLong("updatedAt", 0L),
            )
        } catch (_: Exception) {
            VpnRuntimeStatus()
        }
    }

    fun formatSpeed(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/s"

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }
}
