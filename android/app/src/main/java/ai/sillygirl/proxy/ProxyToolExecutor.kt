package ai.sillygirl.proxy

import android.content.Context
import android.net.VpnService
import kotlinx.coroutines.delay

/**
 * Result of executing one `action_type=proxy` tool call.
 */
data class ProxyToolResult(
    val ok: Boolean,
    val message: String,
)

/**
 * Lightweight profile summaries exposed to [ProxyToolExecutor].
 */
data class ProxyProfileInventory(
    val openVpnProfiles: List<ProfileEntry> = emptyList(),
    val meshProfiles: List<ProfileEntry> = emptyList(),
    val proxyProfiles: List<ProfileEntry> = emptyList(),
    val subscriptions: List<ProfileEntry> = emptyList(),
) {
    data class ProfileEntry(
        val id: String,
        val name: String,
        val detail: String,
    )
}

/**
 * Abstraction over Android VPN service, mihomo native bridge, preferences,
 * Room database, and log store so [ProxyToolExecutor] can be unit-tested on JVM.
 */
interface ProxyControlBackend {
    fun readStatus(): VpnRuntimeStatus
    fun readSelection(): ActiveSelectionState
    fun isCoreAvailable(): Boolean
    fun getCoreVersion(): String
    fun hasVpnPermission(): Boolean
    fun startVpn()
    fun stopVpn()
    fun pauseVpn()
    fun reloadVpn()
    fun markDisconnected()
    fun setDebugLogEnabled(enabled: Boolean)
    fun setLiveDebugLog(enabled: Boolean)
    fun appendLog(level: String, message: String)
    fun readLogs(maxLines: Int): String
    fun clearLogs()
    suspend fun listProfiles(): ProxyProfileInventory
    fun setGroupSelection(groupName: String, nodeName: String)
    fun selectLiveProxyGroup(groupName: String, nodeName: String)
    fun setRoutingMode(mode: RoutingMode)
    fun testGroupDelays(groupName: String, testUrl: String)
    fun testProxyDelay(proxyName: String, testUrl: String)
}

class AndroidProxyControlBackend(context: Context) : ProxyControlBackend {
    private val appContext = context.applicationContext
    private val repository = ProxyRepository(appContext)

    override fun readStatus(): VpnRuntimeStatus = VpnStatusStore.read(appContext)

    override fun readSelection(): ActiveSelectionState = repository.preferences.current()

    override fun isCoreAvailable(): Boolean = MihomoNative.isCoreAvailable()

    override fun getCoreVersion(): String = MihomoNative.getCoreVersion()

    override fun hasVpnPermission(): Boolean =
        runCatching { VpnService.prepare(appContext) == null }.getOrDefault(false)

    override fun startVpn() {
        DualProxyVpnService.start(appContext)
    }

    override fun stopVpn() {
        DualProxyVpnService.stop(appContext)
    }

    override fun pauseVpn() {
        DualProxyVpnService.pause(appContext)
    }

    override fun reloadVpn() {
        DualProxyVpnService.reload(appContext)
    }

    override fun markDisconnected() {
        VpnStatusStore.write(appContext, VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED))
    }

    override fun setDebugLogEnabled(enabled: Boolean) {
        repository.preferences.setDebugLogEnabled(enabled)
    }

    override fun setLiveDebugLog(enabled: Boolean) {
        DualProxyVpnService.setDebugLogEnabled(appContext, enabled)
    }

    override fun appendLog(level: String, message: String) {
        ProxyLogStore.appendAlways(appContext, level, message)
    }

    override fun readLogs(maxLines: Int): String = ProxyLogStore.readTail(appContext, maxLines)

    override fun clearLogs() {
        ProxyLogStore.clear(appContext)
    }

    override suspend fun listProfiles(): ProxyProfileInventory {
        val ovpns = repository.getAllOpenVpnProfiles().map {
            ProxyProfileInventory.ProfileEntry(
                id = it.id,
                name = it.name,
                detail = "${it.server}:${it.port} (${it.proto.uppercase()})",
            )
        }
        val allProxies = repository.getAllProxyProfiles()
        val meshes = allProxies.filter { it.type.lowercase() in ProxyRepository.MESH_TYPES }.map {
            ProxyProfileInventory.ProfileEntry(
                id = it.id,
                name = it.name,
                detail = "${it.type.uppercase()} ${it.server}:${it.port}",
            )
        }
        val singles = allProxies.filter { it.type.lowercase() !in ProxyRepository.MESH_TYPES }.map {
            ProxyProfileInventory.ProfileEntry(
                id = it.id,
                name = it.name,
                detail = "${it.type.uppercase()} ${it.server}:${it.port}",
            )
        }
        val subs = repository.getAllSubscriptions().map {
            ProxyProfileInventory.ProfileEntry(
                id = it.id,
                name = it.name,
                detail = "${it.nodeCount} nodes",
            )
        }
        return ProxyProfileInventory(
            openVpnProfiles = ovpns,
            meshProfiles = meshes,
            proxyProfiles = singles,
            subscriptions = subs,
        )
    }

    override fun setGroupSelection(groupName: String, nodeName: String) {
        repository.preferences.setGroupSelection(groupName, nodeName)
    }

    override fun selectLiveProxyGroup(groupName: String, nodeName: String) {
        DualProxyVpnService.selectProxyGroup(appContext, groupName, nodeName)
    }

    override fun setRoutingMode(mode: RoutingMode) {
        repository.preferences.setRoutingMode(mode)
    }

    override fun testGroupDelays(groupName: String, testUrl: String) {
        DualProxyVpnService.testGroupDelays(appContext, groupName, testUrl)
    }

    override fun testProxyDelay(proxyName: String, testUrl: String) {
        DualProxyVpnService.testProxyDelay(appContext, proxyName, testUrl)
    }
}

/**
 * Executes structured AI tool calls (`action_type=proxy`) against the
 * dual-protocol (OpenVPN/Mesh + Clash/mihomo) VPN proxy subsystem.
 */
class ProxyToolExecutor(
    private val backend: ProxyControlBackend,
    private val pollIntervalMs: Long = 250L,
) {
    companion object {
        const val DEFAULT_LOG_LINES = 120
        const val MAX_LOG_LINES = 500
    }

    suspend fun execute(action: Map<String, Any?>): ProxyToolResult {
        val rawOp = (action["proxy_action"] as? String)?.trim()?.lowercase().orEmpty()
        val op = when (rawOp) {
            "status", "state", "info", "get_status", "" -> "status"
            "start", "enable", "on", "connect", "open" -> "start"
            "stop", "disable", "off", "disconnect", "close" -> "stop"
            "pause", "suspend" -> "pause"
            "resume", "unpause", "continue" -> "resume"
            "reload", "restart", "refresh" -> "reload"
            "enable_debug", "start_debug", "debug_on", "open_debug" -> "enable_debug"
            "disable_debug", "stop_debug", "debug_off", "close_debug" -> "disable_debug"
            "get_logs", "logs", "debug_logs", "get_debug_logs", "read_logs" -> "get_logs"
            "clear_logs", "clear_debug_logs" -> "clear_logs"
            "list_profiles", "profiles", "list" -> "list_profiles"
            "select_group", "switch_node", "select_node" -> "select_group"
            "set_routing_mode", "routing_mode" -> "set_routing_mode"
            "test_delay", "delay", "ping" -> "test_delay"
            else -> return ProxyToolResult(
                ok = false,
                message = "Invalid proxy_action '$rawOp'. Use 'status', 'start', 'stop', 'pause', 'resume', 'reload', 'enable_debug', 'disable_debug', 'get_logs', 'clear_logs', 'list_profiles', 'select_group', 'set_routing_mode', or 'test_delay'.",
            )
        }

        return try {
            when (op) {
                "status" -> handleStatus()
                "start" -> handleStart(isResume = false)
                "resume" -> handleStart(isResume = true)
                "stop" -> handleStop()
                "pause" -> handlePause()
                "reload" -> handleReload()
                "enable_debug" -> handleSetDebug(enabled = true)
                "disable_debug" -> handleSetDebug(enabled = false)
                "get_logs" -> handleGetLogs(action)
                "clear_logs" -> handleClearLogs()
                "list_profiles" -> handleListProfiles()
                "select_group" -> handleSelectGroup(action)
                "set_routing_mode" -> handleSetRoutingMode(action)
                "test_delay" -> handleTestDelay(action)
                else -> ProxyToolResult(false, "Unsupported proxy_action '$op'.")
            }
        } catch (e: Exception) {
            ProxyToolResult(false, "Proxy operation '$op' failed: ${e.message ?: e::class.java.simpleName}")
        }
    }

    private fun handleStatus(): ProxyToolResult {
        val status = backend.readStatus()
        val selection = backend.readSelection()
        return ProxyToolResult(ok = true, message = formatStatus(status, selection))
    }

    private suspend fun handleStart(isResume: Boolean): ProxyToolResult {
        val current = backend.readStatus()
        if (current.state == VpnConnectionState.CONNECTED) {
            val selection = backend.readSelection()
            return ProxyToolResult(
                ok = true,
                message = "Dual-protocol proxy is already connected.\n${formatStatus(current, selection)}",
            )
        }
        if (!backend.isCoreAvailable()) {
            return ProxyToolResult(
                ok = false,
                message = "Cannot start dual-protocol proxy: mihomo native core library is not available on this device.",
            )
        }
        val selection = backend.readSelection()
        if (!selection.hasAnyInternalTrack && !selection.hasAnyProxyTrack) {
            return ProxyToolResult(
                ok = false,
                message = "Cannot start dual-protocol proxy: no OpenVPN, Mesh, Proxy node, or Subscription profile is currently selected. Ask the user to select a profile in Settings -> Dual-Protocol Proxy.",
            )
        }
        if (!backend.hasVpnPermission()) {
            return ProxyToolResult(
                ok = false,
                message = "Cannot start dual-protocol proxy: Android system VPN permission has not been granted yet. Please open Settings -> Dual-Protocol Proxy and tap Connect once to grant VPN permission.",
            )
        }

        backend.startVpn()
        val finalStatus = awaitState(maxSteps = 12) {
            it.state == VpnConnectionState.CONNECTED || it.state == VpnConnectionState.ERROR
        }
        val verb = if (isResume) "Resumed" else "Started"
        val ok = finalStatus.state != VpnConnectionState.ERROR
        val header = when (finalStatus.state) {
            VpnConnectionState.CONNECTED -> "$verb dual-protocol proxy successfully."
            VpnConnectionState.CONNECTING -> "$verb dual-protocol proxy (currently connecting)."
            VpnConnectionState.ERROR -> "Failed to ${verb.lowercase()} dual-protocol proxy: ${finalStatus.errorMessage ?: "unknown error"}."
            else -> "$verb dual-protocol proxy (current state: ${finalStatus.state.value})."
        }
        return ProxyToolResult(ok = ok, message = "$header\n${formatStatus(finalStatus, selection)}")
    }

    private suspend fun handleStop(): ProxyToolResult {
        val current = backend.readStatus()
        if (current.state == VpnConnectionState.DISCONNECTED) {
            return ProxyToolResult(ok = true, message = "Dual-protocol proxy is already stopped (disconnected).")
        }
        if (current.state == VpnConnectionState.PAUSED || current.state == VpnConnectionState.ERROR) {
            backend.markDisconnected()
            backend.stopVpn()
            return ProxyToolResult(ok = true, message = "Dual-protocol proxy stopped (state: disconnected).")
        }
        backend.stopVpn()
        val finalStatus = awaitState(maxSteps = 8) { it.state == VpnConnectionState.DISCONNECTED }
        return ProxyToolResult(
            ok = true,
            message = "Dual-protocol proxy stop requested (current state: ${finalStatus.state.value}).",
        )
    }

    private suspend fun handlePause(): ProxyToolResult {
        val current = backend.readStatus()
        when (current.state) {
            VpnConnectionState.PAUSED ->
                return ProxyToolResult(ok = true, message = "Dual-protocol proxy is already paused.")
            VpnConnectionState.DISCONNECTED, VpnConnectionState.ERROR ->
                return ProxyToolResult(
                    ok = false,
                    message = "Cannot pause dual-protocol proxy: it is not running (current state: ${current.state.value}).",
                )
            VpnConnectionState.CONNECTED, VpnConnectionState.CONNECTING -> Unit
        }
        backend.pauseVpn()
        val finalStatus = awaitState(maxSteps = 8) { it.state == VpnConnectionState.PAUSED }
        return ProxyToolResult(
            ok = true,
            message = "Dual-protocol proxy paused (current state: ${finalStatus.state.value}). Use proxy_action='resume' or 'start' to reconnect.",
        )
    }

    private suspend fun handleReload(): ProxyToolResult {
        val current = backend.readStatus()
        if (current.state != VpnConnectionState.CONNECTED) {
            return ProxyToolResult(
                ok = false,
                message = "Cannot reload config: dual-protocol proxy is not connected (current state: ${current.state.value}).",
            )
        }
        backend.reloadVpn()
        if (pollIntervalMs > 0L) delay(pollIntervalMs * 2)
        val after = backend.readStatus()
        val selection = backend.readSelection()
        val ok = after.errorMessage.isNullOrBlank()
        val header = if (ok) {
            "Hot-reloaded dual-protocol proxy configuration."
        } else {
            "Reload reported error: ${after.errorMessage}"
        }
        return ProxyToolResult(ok = ok, message = "$header\n${formatStatus(after, selection)}")
    }

    private fun handleSetDebug(enabled: Boolean): ProxyToolResult {
        backend.setDebugLogEnabled(enabled)
        val status = backend.readStatus()
        val liveApplied = status.state == VpnConnectionState.CONNECTED
        if (liveApplied) {
            backend.setLiveDebugLog(enabled)
        }
        if (enabled) {
            backend.appendLog("INFO", "Debug log enabled by AI agent (live=$liveApplied)")
        }
        val stateNote = if (liveApplied) "applied live to running VPN" else "saved (will apply when VPN connects)"
        return ProxyToolResult(
            ok = true,
            message = "Dual-protocol proxy debug logging ${if (enabled) "enabled" else "disabled"} ($stateNote).",
        )
    }

    private fun handleGetLogs(action: Map<String, Any?>): ProxyToolResult {
        val requestedLines = (action["proxy_log_lines"] as? Number)?.toInt() ?: DEFAULT_LOG_LINES
        val maxLines = requestedLines.coerceIn(1, MAX_LOG_LINES)
        val selection = backend.readSelection()
        val logs = backend.readLogs(maxLines).trim()
        val debugState = if (selection.debugLogEnabled) "enabled" else "disabled"
        if (logs.isEmpty()) {
            val hint = if (!selection.debugLogEnabled) {
                " Debug logging is currently disabled; call proxy(proxy_action='enable_debug') to start capturing verbose logs."
            } else {
                ""
            }
            return ProxyToolResult(
                ok = true,
                message = "Proxy debug log is empty (debug_log=$debugState).$hint",
            )
        }
        val lineCount = logs.lineSequence().count()
        return ProxyToolResult(
            ok = true,
            message = "Proxy debug logs (last $lineCount lines, debug_log=$debugState):\n$logs",
        )
    }

    private fun handleClearLogs(): ProxyToolResult {
        backend.clearLogs()
        return ProxyToolResult(ok = true, message = "Cleared dual-protocol proxy debug logs.")
    }

    private suspend fun handleListProfiles(): ProxyToolResult {
        val inv = backend.listProfiles()
        val sel = backend.readSelection()
        val status = backend.readStatus()
        val sb = StringBuilder()
        sb.appendLine("Dual-protocol proxy profiles:")

        sb.appendLine("OpenVPN profiles (${inv.openVpnProfiles.size}):")
        if (inv.openVpnProfiles.isEmpty()) {
            sb.appendLine("  (none)")
        } else {
            inv.openVpnProfiles.forEach { p ->
                val mark = if (p.id == sel.selectedOpenVpnId) " [ACTIVE]" else ""
                sb.appendLine("  - ${p.name} (${p.detail})$mark")
            }
        }

        sb.appendLine("Mesh tunnels (${inv.meshProfiles.size}):")
        if (inv.meshProfiles.isEmpty()) {
            sb.appendLine("  (none)")
        } else {
            inv.meshProfiles.forEach { p ->
                val mark = if (p.id == sel.selectedMeshProfileId) " [ACTIVE]" else ""
                sb.appendLine("  - ${p.name} (${p.detail})$mark")
            }
        }

        sb.appendLine("Single proxy nodes (${inv.proxyProfiles.size}):")
        if (inv.proxyProfiles.isEmpty()) {
            sb.appendLine("  (none)")
        } else {
            inv.proxyProfiles.forEach { p ->
                val mark = if (p.id == sel.selectedProxyId) " [ACTIVE]" else ""
                sb.appendLine("  - ${p.name} (${p.detail})$mark")
            }
        }

        sb.appendLine("Subscriptions (${inv.subscriptions.size}):")
        if (inv.subscriptions.isEmpty()) {
            sb.appendLine("  (none)")
        } else {
            inv.subscriptions.forEach { p ->
                val mark = if (p.id == sel.selectedSubscriptionId) " [ACTIVE]" else ""
                sb.appendLine("  - ${p.name} (${p.detail})$mark")
            }
        }

        val groups = if (status.state == VpnConnectionState.CONNECTED) status.parseProxyGroups() else emptyList()
        if (groups.isNotEmpty()) {
            sb.appendLine("Live proxy groups (${groups.size}):")
            groups.forEach { g ->
                val preview = g.all.take(12).joinToString(", ")
                val suffix = if (g.all.size > 12) ", ... (+${g.all.size - 12} more)" else ""
                sb.appendLine("  - ${g.name}: current=${g.now} | options=[$preview$suffix]")
            }
        }

        return ProxyToolResult(ok = true, message = sb.toString().trimEnd())
    }

    private suspend fun handleSelectGroup(action: Map<String, Any?>): ProxyToolResult {
        val group = (action["proxy_group"] as? String)?.trim().orEmpty()
        val node = (action["proxy_node"] as? String)?.trim().orEmpty()
        if (group.isEmpty() || node.isEmpty()) {
            return ProxyToolResult(
                ok = false,
                message = "proxy select_group requires non-empty proxy_group and proxy_node.",
            )
        }
        backend.setGroupSelection(group, node)
        val status = backend.readStatus()
        if (status.state == VpnConnectionState.CONNECTED) {
            backend.selectLiveProxyGroup(group, node)
            if (pollIntervalMs > 0L) delay(pollIntervalMs * 2)
            val after = backend.readStatus()
            if (!after.errorMessage.isNullOrBlank()) {
                return ProxyToolResult(
                    ok = false,
                    message = "Failed to switch group [$group] -> [$node]: ${after.errorMessage}",
                )
            }
            return ProxyToolResult(
                ok = true,
                message = "Switched proxy group [$group] -> [$node] (applied live).",
            )
        }
        return ProxyToolResult(
            ok = true,
            message = "Saved proxy group selection [$group] -> [$node] (will apply when VPN connects).",
        )
    }

    private fun handleSetRoutingMode(action: Map<String, Any?>): ProxyToolResult {
        val rawMode = (action["proxy_routing_mode"] as? String)?.trim()?.lowercase().orEmpty()
        val mode = RoutingMode.entries.firstOrNull { it.storageValue == rawMode }
            ?: return ProxyToolResult(
                ok = false,
                message = "Invalid proxy_routing_mode '$rawMode'. Use 'parallel', 'chain_ovpn_over_proxy', or 'chain_proxy_over_ovpn'.",
            )
        backend.setRoutingMode(mode)
        val status = backend.readStatus()
        val reloaded = status.state == VpnConnectionState.CONNECTED
        if (reloaded) {
            backend.reloadVpn()
        }
        val note = if (reloaded) "and triggered live hot-reload" else "saved for next connection"
        return ProxyToolResult(
            ok = true,
            message = "Set routing mode to '${mode.storageValue}' ($note).",
        )
    }

    private suspend fun handleTestDelay(action: Map<String, Any?>): ProxyToolResult {
        val status = backend.readStatus()
        if (status.state != VpnConnectionState.CONNECTED) {
            return ProxyToolResult(
                ok = false,
                message = "Cannot test delay: dual-protocol proxy is not connected (current state: ${status.state.value}).",
            )
        }
        val selection = backend.readSelection()
        val testUrl = selection.delayTestUrl
        val group = (action["proxy_group"] as? String)?.trim().orEmpty()
        val node = (action["proxy_node"] as? String)?.trim().orEmpty()
        val beforeUpdatedAt = status.delaysUpdatedAt

        val targetDesc = when {
            group.isNotEmpty() -> {
                backend.testGroupDelays(group, testUrl)
                "group [$group]"
            }
            node.isNotEmpty() -> {
                backend.testProxyDelay(node, testUrl)
                "node [$node]"
            }
            else -> {
                val tested = mutableListOf<String>()
                if (selection.hasAnyProxyTrack) {
                    backend.testProxyDelay(ConfigSynthesizer.ALIAS_PROXY, testUrl)
                    tested += ConfigSynthesizer.ALIAS_PROXY
                }
                if (selection.hasAnyInternalTrack) {
                    backend.testProxyDelay(ConfigSynthesizer.ALIAS_OPENVPN, testUrl)
                    tested += ConfigSynthesizer.ALIAS_OPENVPN
                }
                if (tested.isEmpty()) {
                    return ProxyToolResult(ok = false, message = "No active proxy or OpenVPN track to test.")
                }
                tested.joinToString(", ")
            }
        }

        val after = awaitState(maxSteps = 14) { it.delaysUpdatedAt != beforeUpdatedAt }
        val delays = after.parseNodeDelays()
        if (after.delaysUpdatedAt == beforeUpdatedAt && delays.isEmpty()) {
            return ProxyToolResult(
                ok = true,
                message = "Delay test triggered for $targetDesc via $testUrl; results are still pending. Query status again shortly.",
            )
        }
        val relevant = when {
            node.isNotEmpty() -> delays.filterKeys { it == node }
            else -> delays
        }
        val formatted = if (relevant.isEmpty()) {
            "(no delay entries recorded yet)"
        } else {
            relevant.entries.take(25).joinToString("\n") { (k, v) ->
                "  - $k: ${if (v > 0) "${v}ms" else "timeout"}"
            }
        }
        return ProxyToolResult(
            ok = true,
            message = "Delay test results ($targetDesc via $testUrl):\n$formatted",
        )
    }

    private suspend fun awaitState(
        maxSteps: Int,
        predicate: (VpnRuntimeStatus) -> Boolean,
    ): VpnRuntimeStatus {
        var latest = backend.readStatus()
        if (predicate(latest) || pollIntervalMs <= 0L) return latest
        repeat(maxSteps) {
            delay(pollIntervalMs)
            latest = backend.readStatus()
            if (predicate(latest)) return latest
        }
        return latest
    }

    private fun formatStatus(status: VpnRuntimeStatus, selection: ActiveSelectionState): String {
        val sb = StringBuilder()
        sb.appendLine("State: ${status.state.value}")
        if (!status.errorMessage.isNullOrBlank()) {
            sb.appendLine("Error: ${status.errorMessage}")
        }
        val coreVer = backend.getCoreVersion().ifBlank { "unknown" }
        sb.appendLine("Core: available=${backend.isCoreAvailable()} (version=$coreVer), vpn_permission=${backend.hasVpnPermission()}")

        val ovpnName = status.activeOpenVpnName ?: if (selection.hasAnyInternalTrack) "(configured)" else "none"
        val ovpnIpPart = status.activeOpenVpnIp?.let { ", ip=$it" }.orEmpty()
        val ovpnErrPart = status.openVpnError?.let { ", error=$it" }.orEmpty()
        sb.appendLine("Internal/OpenVPN track: $ovpnName (state=${status.openVpnState}$ovpnIpPart$ovpnErrPart)")

        val proxyName = status.activeProxyName ?: if (selection.hasAnyProxyTrack) "(configured)" else "none"
        sb.appendLine("Proxy/Clash track: $proxyName (state=${status.clashState})")

        if (status.state == VpnConnectionState.CONNECTED) {
            sb.appendLine(
                "Traffic: up=${VpnStatusStore.formatSpeed(status.uploadSpeedBytes)} (total ${VpnStatusStore.formatBytes(status.uploadTotalBytes)}), " +
                    "down=${VpnStatusStore.formatSpeed(status.downloadSpeedBytes)} (total ${VpnStatusStore.formatBytes(status.downloadTotalBytes)})"
            )
        }

        sb.appendLine(
            "Config: routing_mode=${selection.routingMode.storageValue}, debug_log=${selection.debugLogEnabled}, " +
                "bypass_cn=${selection.bypassCn}, auto_reconnect=${selection.autoReconnect}, keep_cpu_awake=${selection.keepCpuAwake}"
        )

        val groups = if (status.state == VpnConnectionState.CONNECTED) status.parseProxyGroups() else emptyList()
        if (groups.isNotEmpty()) {
            sb.appendLine("Proxy groups (${groups.size}):")
            groups.take(10).forEach { g ->
                sb.appendLine("  - ${g.name}: ${g.now} (${g.all.size} options)")
            }
        }
        return sb.toString().trimEnd()
    }
}
