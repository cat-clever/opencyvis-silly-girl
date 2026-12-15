package ai.sillygirl.proxy

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.File
import java.util.Locale

enum class VpnConnectionState(val value: String) {
    DISCONNECTED("disconnected"),
    CONNECTING("connecting"),
    CONNECTED("connected"),
    PAUSED("paused"),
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
    val activeOpenVpnIp: String? = null,
    val openVpnState: String = "disabled",
    val openVpnError: String? = null,
    val activeProxyName: String? = null,
    val clashState: String = "disabled",
    val uploadSpeedBytes: Long = 0L,
    val downloadSpeedBytes: Long = 0L,
    val uploadTotalBytes: Long = 0L,
    val downloadTotalBytes: Long = 0L,
    val proxyGroupsJson: String = "[]",
    val nodeDelaysJson: String = "{}",
    val delaysUpdatedAt: Long = 0L,
    val servicePid: Int = 0,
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
        writeQuietly(context, status)
        val intent = Intent(ACTION_STATUS_CHANGED).setPackage(context.packageName)
        context.sendBroadcast(intent)
    }

    private fun writeQuietly(context: Context, status: VpnRuntimeStatus) {
        val json = JSONObject().apply {
            put("state", status.state.value)
            put("errorMessage", status.errorMessage ?: "")
            put("activeOpenVpnName", status.activeOpenVpnName ?: "")
            put("activeOpenVpnIp", status.activeOpenVpnIp ?: "")
            put("openVpnState", status.openVpnState)
            put("openVpnError", status.openVpnError ?: "")
            put("activeProxyName", status.activeProxyName ?: "")
            put("clashState", status.clashState)
            put("uploadSpeedBytes", status.uploadSpeedBytes)
            put("downloadSpeedBytes", status.downloadSpeedBytes)
            put("uploadTotalBytes", status.uploadTotalBytes)
            put("downloadTotalBytes", status.downloadTotalBytes)
            put("proxyGroupsJson", status.proxyGroupsJson)
            put("nodeDelaysJson", status.nodeDelaysJson)
            put("delaysUpdatedAt", status.delaysUpdatedAt)
            put("servicePid", status.servicePid)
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
    }

    fun readRaw(context: Context): VpnRuntimeStatus {
        val file = statusFile(context)
        if (!file.exists()) return VpnRuntimeStatus()
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            VpnRuntimeStatus(
                state = VpnConnectionState.fromValue(json.optString("state")),
                errorMessage = json.optString("errorMessage", "").ifBlank { null },
                activeOpenVpnName = json.optString("activeOpenVpnName", "").ifBlank { null },
                activeOpenVpnIp = json.optString("activeOpenVpnIp", "").ifBlank { null },
                openVpnState = json.optString("openVpnState", "disabled").ifBlank { "disabled" },
                openVpnError = json.optString("openVpnError", "").ifBlank { null },
                activeProxyName = json.optString("activeProxyName", "").ifBlank { null },
                clashState = json.optString("clashState", "disabled").ifBlank { "disabled" },
                uploadSpeedBytes = json.optLong("uploadSpeedBytes", 0L),
                downloadSpeedBytes = json.optLong("downloadSpeedBytes", 0L),
                uploadTotalBytes = json.optLong("uploadTotalBytes", 0L),
                downloadTotalBytes = json.optLong("downloadTotalBytes", 0L),
                proxyGroupsJson = json.optString("proxyGroupsJson", "[]").ifBlank { "[]" },
                nodeDelaysJson = json.optString("nodeDelaysJson", "{}").ifBlank { "{}" },
                delaysUpdatedAt = json.optLong("delaysUpdatedAt", 0L),
                servicePid = json.optInt("servicePid", 0),
                updatedAt = json.optLong("updatedAt", 0L),
            )
        } catch (_: Exception) {
            VpnRuntimeStatus()
        }
    }

    fun hasActiveSystemVpn(context: Context): Boolean = runCatching {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            ?: return false
        @Suppress("DEPRECATION")
        cm.allNetworks.any { network ->
            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }.getOrDefault(false)

    fun isCoreProcessAlive(context: Context, expectedPid: Int = 0): Boolean = runCatching {
        val am = context.applicationContext.getSystemService(ActivityManager::class.java)
            ?: return true
        val procs = am.runningAppProcesses
        if (procs.isNullOrEmpty()) return true
        val coreName = "${context.packageName}:core"
        procs.any { p ->
            p.processName == coreName && (expectedPid <= 0 || p.pid == expectedPid)
        }
    }.getOrDefault(true)

    fun read(context: Context): VpnRuntimeStatus {
        val raw = readRaw(context)
        if (raw.state != VpnConnectionState.CONNECTED && raw.state != VpnConnectionState.CONNECTING) {
            return raw
        }
        val myPid = android.os.Process.myPid()
        val isCoreProc = runCatching { Application.getProcessName().endsWith(":core") }.getOrDefault(false)
        if (isCoreProc && raw.servicePid == myPid) {
            return raw
        }
        // If the :core VpnService process is no longer alive (e.g. app was swiped away or killed),
        // treat any persisted CONNECTED/CONNECTING status as stale so UI and auto-reconnect recover cleanly.
        if (!isCoreProcessAlive(context, raw.servicePid)) {
            val cleaned = VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED)
            writeQuietly(context, cleaned)
            return cleaned
        }
        val ageMs = if (raw.updatedAt > 0L) System.currentTimeMillis() - raw.updatedAt else 0L
        if (raw.state == VpnConnectionState.CONNECTED && ageMs > 3500L && !hasActiveSystemVpn(context)) {
            val cleaned = VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED)
            writeQuietly(context, cleaned)
            return cleaned
        }
        return raw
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
