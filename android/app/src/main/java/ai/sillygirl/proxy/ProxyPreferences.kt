package ai.sillygirl.proxy

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class ActiveSelectionState(
    val selectedOpenVpnId: String? = null,
    /** Selected mesh/internal tunnel stored in ProxyProfileEntity (easytier / tailscale / zerotier; mutually exclusive with selectedOpenVpnId). */
    val selectedMeshProfileId: String? = null,
    val selectedProxyId: String? = null,
    /** Selected full Clash/mihomo subscription profile (mutually exclusive with selectedProxyId). */
    val selectedSubscriptionId: String? = null,
    val routingMode: RoutingMode = RoutingMode.PARALLEL,
    val internalCidrs: List<String> = DEFAULT_INTERNAL_CIDRS,
    val internalDomains: List<String> = emptyList(),
    /** User-defined mihomo rules prepended before subscription / default rules. */
    val customRules: List<String> = emptyList(),
    /** Persisted node selection per subscription `select` proxy-group (groupName -> nodeName). */
    val groupSelections: Map<String, String> = emptyMap(),
    val debugLogEnabled: Boolean = false,
    val autoReconnect: Boolean = false,
    val keepCpuAwake: Boolean = false,
    val delayTestUrl: String = DEFAULT_DELAY_TEST_URL,
    val bypassCn: Boolean = true,
    val openVpnGlobalWhenSolo: Boolean = false,
    val ipv6Enabled: Boolean = true,
) {
    val hasAnyInternalTrack: Boolean
        get() = !selectedOpenVpnId.isNullOrBlank() || !selectedMeshProfileId.isNullOrBlank()

    val hasAnyProxyTrack: Boolean
        get() = !selectedProxyId.isNullOrBlank() || !selectedSubscriptionId.isNullOrBlank()

    companion object {
        const val DEFAULT_DELAY_TEST_URL = "https://www.gstatic.com/generate_204"

        val DEFAULT_INTERNAL_CIDRS = listOf(
            "10.0.0.0/8",
            "172.16.0.0/12",
            "192.168.0.0/16",
        )
    }
}

/**
 * Persists the active dual-protocol selection & routing configuration.
 * Stored as an atomic JSON file under `filesDir/mihomo/selection_state.json`
 * so both the main UI process and the `:core` VpnService process always read
 * consistent state without cross-process SharedPreferences staleness.
 */
class ProxyPreferences(context: Context) {

    private val appContext = context.applicationContext
    private val stateFile: File
        get() = File(File(appContext.filesDir, "mihomo").apply { mkdirs() }, "selection_state.json")

    private val _state = MutableStateFlow(readFromDisk())
    val state: StateFlow<ActiveSelectionState> = _state.asStateFlow()

    fun current(): ActiveSelectionState {
        val fresh = readFromDisk()
        _state.value = fresh
        return fresh
    }

    fun update(transform: (ActiveSelectionState) -> ActiveSelectionState): ActiveSelectionState {
        val next = transform(readFromDisk())
        writeToDisk(next)
        _state.value = next
        return next
    }

    fun setSelectedOpenVpnId(id: String?) = update {
        val clean = id?.takeIf { s -> s.isNotBlank() }
        it.copy(
            selectedOpenVpnId = clean,
            selectedMeshProfileId = if (clean != null) null else it.selectedMeshProfileId,
        )
    }

    /** Selecting a mesh tunnel (EasyTier / Tailscale / ZeroTier) clears any active OpenVPN profile. */
    fun setSelectedMeshProfileId(id: String?) = update {
        val clean = id?.takeIf { s -> s.isNotBlank() }
        it.copy(
            selectedMeshProfileId = clean,
            selectedOpenVpnId = if (clean != null) null else it.selectedOpenVpnId,
        )
    }

    fun clearInternalTrack() = update {
        it.copy(selectedOpenVpnId = null, selectedMeshProfileId = null)
    }

    /** Selecting a single proxy node clears any active subscription profile. */
    fun setSelectedProxyId(id: String?) = update {
        val clean = id?.takeIf { s -> s.isNotBlank() }
        it.copy(
            selectedProxyId = clean,
            selectedSubscriptionId = if (clean != null) null else it.selectedSubscriptionId,
        )
    }

    /** Selecting a full subscription profile clears any active single proxy node. */
    fun setSelectedSubscriptionId(id: String?) = update {
        val clean = id?.takeIf { s -> s.isNotBlank() }
        it.copy(
            selectedSubscriptionId = clean,
            selectedProxyId = if (clean != null) null else it.selectedProxyId,
        )
    }

    fun clearProxyTrack() = update {
        it.copy(selectedProxyId = null, selectedSubscriptionId = null)
    }

    fun setRoutingMode(mode: RoutingMode) = update { it.copy(routingMode = mode) }

    fun setBypassCn(enabled: Boolean) = update { it.copy(bypassCn = enabled) }

    fun setOpenVpnGlobalWhenSolo(enabled: Boolean) = update { it.copy(openVpnGlobalWhenSolo = enabled) }

    fun setIpv6Enabled(enabled: Boolean) = update { it.copy(ipv6Enabled = enabled) }

    fun setInternalRules(cidrs: List<String>, domains: List<String>) = update {
        it.copy(
            internalCidrs = cidrs.map { c -> c.trim() }.filter { c -> c.isNotEmpty() }.distinct(),
            internalDomains = domains.map { d -> d.trim().removePrefix(".") }.filter { d -> d.isNotEmpty() }.distinct(),
        )
    }

    fun setCustomRules(rules: List<String>) = update {
        it.copy(
            customRules = rules
                .map { r -> r.trim().removePrefix("- ").trim() }
                .filter { r -> r.isNotEmpty() && !r.startsWith("#") }
                .distinct(),
        )
    }

    fun setGroupSelection(groupName: String, nodeName: String) = update {
        val next = it.groupSelections.toMutableMap()
        next[groupName] = nodeName
        it.copy(groupSelections = next)
    }

    fun setDebugLogEnabled(enabled: Boolean) = update { it.copy(debugLogEnabled = enabled) }

    fun setAutoReconnect(enabled: Boolean) = update { it.copy(autoReconnect = enabled) }

    fun setKeepCpuAwake(enabled: Boolean) = update { it.copy(keepCpuAwake = enabled) }

    fun setDelayTestUrl(url: String) = update {
        val clean = url.trim().ifBlank { ActiveSelectionState.DEFAULT_DELAY_TEST_URL }
        it.copy(delayTestUrl = clean)
    }

    private fun readFromDisk(): ActiveSelectionState {
        val file = stateFile
        if (!file.exists()) return ActiveSelectionState()
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val cidrs = if (json.has("internalCidrs")) {
                val arr = json.getJSONArray("internalCidrs")
                List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
            } else {
                ActiveSelectionState.DEFAULT_INTERNAL_CIDRS
            }
            val domains = if (json.has("internalDomains")) {
                val arr = json.getJSONArray("internalDomains")
                List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
            } else {
                emptyList()
            }
            val customRules = if (json.has("customRules")) {
                val arr = json.getJSONArray("customRules")
                List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
            } else {
                emptyList()
            }
            val groupSelections = mutableMapOf<String, String>()
            json.optJSONObject("groupSelections")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k, "")
                    if (k.isNotBlank() && v.isNotBlank()) groupSelections[k] = v
                }
            }
            ActiveSelectionState(
                selectedOpenVpnId = json.optString("selectedOpenVpnId", "").ifBlank { null },
                selectedMeshProfileId = json.optString("selectedMeshProfileId", "").ifBlank { null },
                selectedProxyId = json.optString("selectedProxyId", "").ifBlank { null },
                selectedSubscriptionId = json.optString("selectedSubscriptionId", "").ifBlank { null },
                routingMode = RoutingMode.fromStorage(json.optString("routingMode", "")),
                internalCidrs = cidrs,
                internalDomains = domains,
                customRules = customRules,
                groupSelections = groupSelections,
                debugLogEnabled = json.optBoolean("debugLogEnabled", false),
                autoReconnect = json.optBoolean("autoReconnect", false),
                keepCpuAwake = json.optBoolean("keepCpuAwake", false),
                delayTestUrl = json.optString("delayTestUrl", ActiveSelectionState.DEFAULT_DELAY_TEST_URL)
                    .ifBlank { ActiveSelectionState.DEFAULT_DELAY_TEST_URL },
                bypassCn = json.optBoolean("bypassCn", true),
                openVpnGlobalWhenSolo = json.optBoolean("openVpnGlobalWhenSolo", false),
                ipv6Enabled = json.optBoolean("ipv6Enabled", true),
            )
        } catch (_: Exception) {
            ActiveSelectionState()
        }
    }

    private fun writeToDisk(value: ActiveSelectionState) {
        val json = JSONObject().apply {
            put("selectedOpenVpnId", value.selectedOpenVpnId ?: "")
            put("selectedMeshProfileId", value.selectedMeshProfileId ?: "")
            put("selectedProxyId", value.selectedProxyId ?: "")
            put("selectedSubscriptionId", value.selectedSubscriptionId ?: "")
            put("routingMode", value.routingMode.storageValue)
            put("internalCidrs", JSONArray(value.internalCidrs))
            put("internalDomains", JSONArray(value.internalDomains))
            put("customRules", JSONArray(value.customRules))
            put("groupSelections", JSONObject(value.groupSelections))
            put("debugLogEnabled", value.debugLogEnabled)
            put("autoReconnect", value.autoReconnect)
            put("keepCpuAwake", value.keepCpuAwake)
            put("delayTestUrl", value.delayTestUrl)
            put("bypassCn", value.bypassCn)
            put("openVpnGlobalWhenSolo", value.openVpnGlobalWhenSolo)
            put("ipv6Enabled", value.ipv6Enabled)
        }
        val target = stateFile
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(json.toString(2), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(json.toString(2), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
