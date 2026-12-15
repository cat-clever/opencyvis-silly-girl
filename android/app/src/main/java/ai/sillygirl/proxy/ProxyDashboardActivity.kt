package ai.sillygirl.proxy

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.switchmaterial.SwitchMaterial
import ai.sillygirl.BaseActivity
import ai.sillygirl.R
import ai.sillygirl.db.OpenVpnProfileEntity
import ai.sillygirl.db.ProxyProfileEntity
import ai.sillygirl.db.ProxySubscriptionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Standalone Dual-Protocol Proxy (Proxy + OpenVPN) dashboard opened from
 * Settings → Network & Proxy.
 */
class ProxyDashboardActivity : BaseActivity() {

    private lateinit var repository: ProxyRepository

    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var errorText: TextView
    private lateinit var heroOvpnDot: View
    private lateinit var heroOvpnStatusText: TextView
    private lateinit var heroClashDot: View
    private lateinit var heroClashStatusText: TextView
    private lateinit var ovpnTrackDot: View
    private lateinit var ovpnTrackStatusText: TextView
    private lateinit var clashTrackDot: View
    private lateinit var clashTrackStatusText: TextView
    private lateinit var connectBtn: TextView
    private lateinit var speedUpText: TextView
    private lateinit var speedDownText: TextView
    private lateinit var heroCoreVersionText: TextView
    private lateinit var testActiveDelayBtn: TextView
    private lateinit var coreStatusText: TextView
    private lateinit var geoIpStatusText: TextView
    private lateinit var delayTestUrlText: TextView

    private lateinit var selectedOpenVpnText: TextView
    private lateinit var selectedOpenVpnSub: TextView
    private lateinit var selectedProxyText: TextView
    private lateinit var selectedProxySub: TextView
    private lateinit var proxyGroupsCard: View
    private lateinit var proxyGroupsSummary: TextView

    private lateinit var routingModeText: TextView
    private lateinit var internalRulesSummary: TextView
    private lateinit var customRulesSummary: TextView
    private lateinit var bypassCnSwitch: SwitchMaterial
    private lateinit var ovpnGlobalSoloSwitch: SwitchMaterial
    private lateinit var ipv6EnabledSwitch: SwitchMaterial
    private lateinit var autoReconnectSwitch: SwitchMaterial
    private lateinit var keepCpuAwakeSwitch: SwitchMaterial
    private lateinit var debugLogSwitch: SwitchMaterial

    private var openVpnProfiles: List<OpenVpnProfileEntity> = emptyList()
    private var proxyProfiles: List<ProxyProfileEntity> = emptyList()
    private var subscriptions: List<ProxySubscriptionEntity> = emptyList()
    private var currentStatus: VpnRuntimeStatus = VpnRuntimeStatus()
    private var suppressingSwitchEvents = false
    private val testingDelayKeys = mutableSetOf<String>()
    private var lastObservedDelaysUpdatedAt: Long = 0L
    private val liveDialogRefreshers = mutableListOf<() -> Unit>()

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            DualProxyVpnService.start(this)
        } else {
            toast("VPN 权限被拒绝")
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshVpnStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_proxy_dashboard)

        repository = ProxyRepository(this)

        statusDot = findViewById(R.id.view_status_dot)
        statusText = findViewById(R.id.text_vpn_status)
        errorText = findViewById(R.id.text_vpn_error)
        heroOvpnDot = findViewById(R.id.view_hero_ovpn_dot)
        heroOvpnStatusText = findViewById(R.id.text_hero_ovpn_status)
        heroClashDot = findViewById(R.id.view_hero_clash_dot)
        heroClashStatusText = findViewById(R.id.text_hero_clash_status)
        ovpnTrackDot = findViewById(R.id.view_ovpn_track_dot)
        ovpnTrackStatusText = findViewById(R.id.text_ovpn_track_status)
        clashTrackDot = findViewById(R.id.view_clash_track_dot)
        clashTrackStatusText = findViewById(R.id.text_clash_track_status)
        connectBtn = findViewById(R.id.btn_connect_toggle)
        speedUpText = findViewById(R.id.text_speed_up)
        speedDownText = findViewById(R.id.text_speed_down)
        heroCoreVersionText = findViewById(R.id.text_hero_core_version)
        testActiveDelayBtn = findViewById(R.id.btn_test_active_delay)
        coreStatusText = findViewById(R.id.text_core_status)
        geoIpStatusText = findViewById(R.id.text_geoip_status)
        delayTestUrlText = findViewById(R.id.text_delay_test_url)

        selectedOpenVpnText = findViewById(R.id.text_selected_openvpn)
        selectedOpenVpnSub = findViewById(R.id.text_selected_openvpn_sub)
        selectedProxyText = findViewById(R.id.text_selected_proxy)
        selectedProxySub = findViewById(R.id.text_selected_proxy_sub)
        proxyGroupsCard = findViewById(R.id.card_proxy_groups)
        proxyGroupsSummary = findViewById(R.id.text_proxy_groups_summary)

        routingModeText = findViewById(R.id.text_routing_mode_value)
        internalRulesSummary = findViewById(R.id.text_internal_rules_summary)
        customRulesSummary = findViewById(R.id.text_custom_rules_summary)
        bypassCnSwitch = findViewById(R.id.switch_bypass_cn)
        ovpnGlobalSoloSwitch = findViewById(R.id.switch_ovpn_global_solo)
        ipv6EnabledSwitch = findViewById(R.id.switch_ipv6_enabled)
        autoReconnectSwitch = findViewById(R.id.switch_auto_reconnect)
        keepCpuAwakeSwitch = findViewById(R.id.switch_keep_cpu_awake)
        debugLogSwitch = findViewById(R.id.switch_debug_log)

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_preview_yaml).setOnClickListener { showSynthesizedYamlPreview() }
        connectBtn.setOnClickListener { onConnectToggleClicked() }

        findViewById<View>(R.id.card_openvpn_track).setOnClickListener { showOpenVpnQuickPicker() }
        findViewById<View>(R.id.btn_manage_openvpn).setOnClickListener {
            startActivity(Intent(this, OpenVpnManageActivity::class.java))
        }

        findViewById<View>(R.id.card_proxy_track).setOnClickListener { showProxyQuickPicker() }
        findViewById<View>(R.id.btn_manage_subscriptions).setOnClickListener {
            startActivity(Intent(this, SubscriptionManageActivity::class.java))
        }
        findViewById<View>(R.id.btn_manage_proxy).setOnClickListener {
            startActivity(Intent(this, ProxyManageActivity::class.java))
        }
        proxyGroupsCard.setOnClickListener { showLiveProxyGroupPicker() }
        findViewById<View>(R.id.btn_test_groups_delay).setOnClickListener { testPrimaryGroupDelays() }
        testActiveDelayBtn.setOnClickListener { testActiveNodeDelays() }

        findViewById<View>(R.id.row_routing_mode).setOnClickListener { showRoutingModePicker() }
        findViewById<View>(R.id.row_internal_rules).setOnClickListener { showInternalRulesEditor() }
        findViewById<View>(R.id.row_custom_rules).setOnClickListener { showCustomRulesEditor() }
        findViewById<View>(R.id.row_geoip_update).setOnClickListener { triggerGeoIpUpdate() }
        findViewById<View>(R.id.row_delay_test_url).setOnClickListener { showDelayTestUrlEditor() }
        findViewById<View>(R.id.row_view_proxy_logs).setOnClickListener { showProxyLogsDialog() }

        findViewById<View>(R.id.row_auto_reconnect).setOnClickListener { autoReconnectSwitch.toggle() }
        autoReconnectSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingSwitchEvents) return@setOnCheckedChangeListener
            repository.preferences.setAutoReconnect(isChecked)
        }

        findViewById<View>(R.id.row_keep_cpu_awake).setOnClickListener { keepCpuAwakeSwitch.toggle() }
        keepCpuAwakeSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingSwitchEvents) return@setOnCheckedChangeListener
            repository.preferences.setKeepCpuAwake(isChecked)
            if (currentStatus.state == VpnConnectionState.CONNECTED) {
                DualProxyVpnService.setKeepCpuAwake(this, isChecked)
            }
        }

        findViewById<View>(R.id.row_debug_log).setOnClickListener { debugLogSwitch.toggle() }
        debugLogSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingSwitchEvents) return@setOnCheckedChangeListener
            repository.preferences.setDebugLogEnabled(isChecked)
            if (currentStatus.state == VpnConnectionState.CONNECTED) {
                DualProxyVpnService.setDebugLogEnabled(this, isChecked)
            }
        }

        findViewById<View>(R.id.row_bypass_cn).setOnClickListener { bypassCnSwitch.toggle() }
        bypassCnSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingSwitchEvents) return@setOnCheckedChangeListener
            repository.preferences.setBypassCn(isChecked)
            triggerHotReloadIfConnected()
        }

        findViewById<View>(R.id.row_ovpn_global_solo).setOnClickListener { ovpnGlobalSoloSwitch.toggle() }
        ovpnGlobalSoloSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingSwitchEvents) return@setOnCheckedChangeListener
            repository.preferences.setOpenVpnGlobalWhenSolo(isChecked)
            triggerHotReloadIfConnected()
        }

        findViewById<View>(R.id.row_ipv6_enabled).setOnClickListener { ipv6EnabledSwitch.toggle() }
        ipv6EnabledSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingSwitchEvents) return@setOnCheckedChangeListener
            repository.preferences.setIpv6Enabled(isChecked)
            triggerHotReloadIfConnected()
        }

        refreshCoreStatus()
        refreshGeoIpStatus()
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter(VpnStatusStore.ACTION_STATUS_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStop() {
        runCatching { unregisterReceiver(statusReceiver) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    private fun refreshAll() {
        refreshVpnStatus()
        lifecycleScope.launch {
            val (ovpns, proxies, subs) = withContext(Dispatchers.IO) {
                Triple(
                    repository.getAllOpenVpnProfiles(),
                    repository.getAllProxyProfiles(),
                    repository.getAllSubscriptions(),
                )
            }
            openVpnProfiles = ovpns
            proxyProfiles = proxies
            subscriptions = subs
            bindSelectionAndRouting()
        }
    }

    private fun refreshCoreStatus() {
        lifecycleScope.launch {
            val (available, version) = withContext(Dispatchers.IO) {
                val ok = MihomoNative.isCoreAvailable()
                val rawVer = if (ok) MihomoNative.getCoreVersion().trim() else ""
                val ver = if (
                    rawVer.isBlank() ||
                    rawVer.equals("unknown version", ignoreCase = true) ||
                    rawVer.contains('/')
                ) {
                    "v1.19.34"
                } else {
                    rawVer
                }
                ok to ver
            }
            val text = if (available) {
                getString(R.string.proxy_core_ready, version)
            } else {
                getString(R.string.proxy_core_missing)
            }
            coreStatusText.text = text
            heroCoreVersionText.text = text
        }
    }

    private fun refreshGeoIpStatus() {
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) {
                GeoDataManager.getSummary(this@ProxyDashboardActivity)
            }
            geoIpStatusText.text = if (summary.readyCount > 0) {
                getString(
                    R.string.proxy_geoip_ready,
                    "${summary.readyCount}/${summary.totalCount} · ${VpnStatusStore.formatBytes(summary.totalSizeBytes)}",
                    summary.formatDate(),
                )
            } else {
                getString(R.string.proxy_geoip_missing)
            }
        }
    }

    private fun triggerGeoIpUpdate() {
        geoIpStatusText.text = getString(R.string.proxy_geoip_updating)
        toast(getString(R.string.proxy_geoip_updating))
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                GeoDataManager.updateAllFromNetwork(this@ProxyDashboardActivity)
            }
            result.onSuccess { summary ->
                geoIpStatusText.text = getString(
                    R.string.proxy_geoip_ready,
                    "${summary.readyCount}/${summary.totalCount} · ${VpnStatusStore.formatBytes(summary.totalSizeBytes)}",
                    summary.formatDate(),
                )
                toast(getString(R.string.proxy_geoip_updated, VpnStatusStore.formatBytes(summary.totalSizeBytes)))
                if (currentStatus.state == VpnConnectionState.CONNECTED) {
                    DualProxyVpnService.reload(this@ProxyDashboardActivity)
                }
            }.onFailure { err ->
                refreshGeoIpStatus()
                toast(getString(R.string.proxy_geoip_update_failed, err.message ?: "Unknown"))
            }
        }
    }

    private fun refreshVpnStatus() {
        val status = VpnStatusStore.read(this)
        currentStatus = status
        when (status.state) {
            VpnConnectionState.CONNECTED -> {
                statusDot.setBackgroundResource(R.drawable.bg_acp_status_dot_online)
                statusText.text = getString(R.string.proxy_status_connected)
                connectBtn.text = getString(R.string.proxy_action_disconnect)
                connectBtn.setBackgroundResource(R.drawable.bg_action_btn_danger)
                connectBtn.setTextColor(ContextCompat.getColor(this, R.color.color_danger))
            }
            VpnConnectionState.CONNECTING -> {
                statusDot.setBackgroundResource(R.drawable.bg_acp_status_dot_offline)
                statusText.text = getString(R.string.proxy_status_connecting)
                connectBtn.text = getString(R.string.proxy_action_disconnect)
                connectBtn.setBackgroundResource(R.drawable.bg_action_btn)
                connectBtn.setTextColor(ContextCompat.getColor(this, R.color.on_surface_medium))
            }
            VpnConnectionState.PAUSED -> {
                statusDot.setBackgroundResource(R.drawable.bg_proxy_status_dot_connecting)
                statusText.text = getString(R.string.proxy_status_paused)
                connectBtn.text = getString(R.string.proxy_action_resume)
                connectBtn.setBackgroundResource(R.drawable.bg_ai_primary_button)
                connectBtn.setTextColor(ContextCompat.getColor(this, R.color.settings_on_accent))
            }
            VpnConnectionState.ERROR -> {
                statusDot.setBackgroundResource(R.drawable.bg_acp_status_dot_offline)
                statusText.text = getString(R.string.proxy_status_error)
                connectBtn.text = getString(R.string.proxy_action_connect)
                connectBtn.setBackgroundResource(R.drawable.bg_ai_primary_button)
                connectBtn.setTextColor(ContextCompat.getColor(this, R.color.settings_on_accent))
            }
            VpnConnectionState.DISCONNECTED -> {
                statusDot.setBackgroundResource(R.drawable.bg_acp_status_dot_offline)
                statusText.text = getString(R.string.proxy_status_disconnected)
                connectBtn.text = getString(R.string.proxy_action_connect)
                connectBtn.setBackgroundResource(R.drawable.bg_ai_primary_button)
                connectBtn.setTextColor(ContextCompat.getColor(this, R.color.settings_on_accent))
            }
        }

        if (!status.errorMessage.isNullOrBlank()) {
            errorText.visibility = View.VISIBLE
            errorText.text = status.errorMessage
        } else {
            errorText.visibility = View.GONE
        }

        speedUpText.text = "↑ ${VpnStatusStore.formatSpeed(status.uploadSpeedBytes)} (${VpnStatusStore.formatBytes(status.uploadTotalBytes)})"
        speedDownText.text = "↓ ${VpnStatusStore.formatSpeed(status.downloadSpeedBytes)} (${VpnStatusStore.formatBytes(status.downloadTotalBytes)})"

        if (status.delaysUpdatedAt != lastObservedDelaysUpdatedAt) {
            lastObservedDelaysUpdatedAt = status.delaysUpdatedAt
            testingDelayKeys.clear()
        }

        val delays = status.parseNodeDelays()
        val activeProxyDelay = delays[ConfigSynthesizer.ALIAS_PROXY]
        val activeOvpnDelay = delays[ConfigSynthesizer.ALIAS_OPENVPN]
        testActiveDelayBtn.text = when {
            activeProxyDelay != null && activeProxyDelay > 0 -> "${activeProxyDelay} ms"
            activeOvpnDelay != null && activeOvpnDelay > 0 -> "OVPN ${activeOvpnDelay} ms"
            activeProxyDelay == -1 || activeOvpnDelay == -1 -> getString(R.string.proxy_delay_timeout)
            else -> getString(R.string.proxy_action_test_delay)
        }

        refreshProxyGroupsCard()
        refreshDualTrackStatuses(status, delays)
        if (openVpnProfiles.isNotEmpty()) {
            val sel = repository.preferences.current()
            val activeOvpn = openVpnProfiles.firstOrNull { it.id == sel.selectedOpenVpnId }
            if (activeOvpn != null) {
                selectedOpenVpnSub.text = when {
                    !status.activeOpenVpnIp.isNullOrBlank() && status.state == VpnConnectionState.CONNECTED ->
                        "${activeOvpn.server}:${activeOvpn.port} · IP: ${status.activeOpenVpnIp}"
                    !status.openVpnError.isNullOrBlank() && status.openVpnState == "error" ->
                        "${activeOvpn.server}:${activeOvpn.port} · 失败: ${status.openVpnError}"
                    else ->
                        "${activeOvpn.server}:${activeOvpn.port} · ${activeOvpn.proto.uppercase()} · ${activeOvpn.cipher}"
                }
            }
        }
        liveDialogRefreshers.toList().forEach { it.invoke() }
    }

    private fun refreshDualTrackStatuses(status: VpnRuntimeStatus, delays: Map<String, Int>) {
        val sel = repository.preferences.current()

        // 1. OpenVPN / Internal Tunnel track status
        val hasInternal = sel.hasAnyInternalTrack
        val effectiveOvpnState = when {
            !hasInternal -> "disabled"
            status.state == VpnConnectionState.DISCONNECTED -> "disconnected"
            status.state == VpnConnectionState.PAUSED -> "paused"
            status.state == VpnConnectionState.CONNECTING -> "connecting"
            status.state == VpnConnectionState.ERROR -> "error"
            !status.activeOpenVpnIp.isNullOrBlank() -> "connected"
            status.openVpnState in setOf("connected", "connecting", "error") -> status.openVpnState
            else -> "connected"
        }
        val ovpnDotRes = trackStateDotRes(effectiveOvpnState)
        val ovpnShortLabel = trackStateLabel(effectiveOvpnState)
        val ovpnHeroDetail = when {
            effectiveOvpnState == "connected" && !status.activeOpenVpnIp.isNullOrBlank() ->
                "OpenVPN: $ovpnShortLabel (${status.activeOpenVpnIp})"
            else -> "OpenVPN: $ovpnShortLabel"
        }
        heroOvpnDot.setBackgroundResource(ovpnDotRes)
        heroOvpnStatusText.text = ovpnHeroDetail
        ovpnTrackDot.setBackgroundResource(ovpnDotRes)
        ovpnTrackStatusText.text = ovpnShortLabel

        // 2. Clash (Proxy / Subscription) track status
        val hasProxy = sel.hasAnyProxyTrack
        val effectiveClashState = when {
            !hasProxy -> "disabled"
            status.state == VpnConnectionState.DISCONNECTED -> "disconnected"
            status.state == VpnConnectionState.PAUSED -> "paused"
            status.state == VpnConnectionState.CONNECTING -> "connecting"
            status.state == VpnConnectionState.ERROR -> "error"
            status.clashState in setOf("connected", "connecting", "error") -> status.clashState
            else -> "connected"
        }
        val clashDotRes = trackStateDotRes(effectiveClashState)
        val clashShortLabel = trackStateLabel(effectiveClashState)
        val activeGroupNow = resolveAvailableProxyGroups().firstOrNull()?.now
        val activeClashDelay = activeGroupNow?.let { delays[it] } ?: delays[ConfigSynthesizer.ALIAS_PROXY]
        val clashHeroDetail = when {
            effectiveClashState == "connected" && !activeGroupNow.isNullOrBlank() && activeClashDelay != null && activeClashDelay > 0 ->
                "Clash: $activeGroupNow (${activeClashDelay}ms)"
            effectiveClashState == "connected" && !activeGroupNow.isNullOrBlank() ->
                "Clash: $clashShortLabel ($activeGroupNow)"
            effectiveClashState == "connected" && activeClashDelay != null && activeClashDelay > 0 ->
                "Clash: $clashShortLabel (${activeClashDelay}ms)"
            else -> "Clash: $clashShortLabel"
        }
        heroClashDot.setBackgroundResource(clashDotRes)
        heroClashStatusText.text = clashHeroDetail
        clashTrackDot.setBackgroundResource(clashDotRes)
        clashTrackStatusText.text = clashShortLabel
    }

    private fun trackStateDotRes(state: String): Int = when (state) {
        "connected" -> R.drawable.bg_acp_status_dot_online
        "connecting", "paused" -> R.drawable.bg_proxy_status_dot_connecting
        "error" -> R.drawable.bg_proxy_status_dot_error
        else -> R.drawable.bg_acp_status_dot_offline
    }

    private fun trackStateLabel(state: String): String = when (state) {
        "connected" -> getString(R.string.proxy_status_connected)
        "connecting" -> getString(R.string.proxy_status_connecting)
        "paused" -> getString(R.string.proxy_status_paused)
        "error" -> getString(R.string.proxy_status_error)
        "disconnected" -> getString(R.string.proxy_status_disconnected)
        else -> getString(R.string.proxy_track_disabled)
    }

    private fun resolveAvailableProxyGroups(): List<ProxyGroupSnapshot> {
        val liveGroups = if (currentStatus.state == VpnConnectionState.CONNECTED) {
            currentStatus.parseProxyGroups()
        } else {
            emptyList()
        }
        if (liveGroups.isNotEmpty()) return liveGroups

        val sel = repository.preferences.current()
        val activeSub = subscriptions.firstOrNull { it.id == sel.selectedSubscriptionId } ?: return emptyList()
        return SubscriptionFetcher.parseSelectableGroups(activeSub.rawYaml, sel.groupSelections)
    }

    private fun refreshProxyGroupsCard() {
        val groups = resolveAvailableProxyGroups()
        if (groups.isNotEmpty()) {
            proxyGroupsCard.visibility = View.VISIBLE
            val delays = currentStatus.parseNodeDelays()
            val preview = groups.take(2).joinToString(" · ") { g ->
                val d = delays[g.now]
                val suffix = formatDelayTag(d)
                "${g.name} → ${g.now}$suffix"
            }
            proxyGroupsSummary.text = if (groups.size > 2) {
                "$preview（共 ${groups.size} 个策略组）"
            } else {
                preview
            }
        } else {
            proxyGroupsCard.visibility = View.GONE
        }
    }

    private fun formatDelayTag(nodeName: String, delayMs: Int?): String = when {
        nodeName in testingDelayKeys -> " [测试中...]"
        delayMs == null -> ""
        delayMs <= 0 -> " [超时]"
        else -> " [${delayMs}ms]"
    }

    private fun formatDelayTag(delayMs: Int?): String = when {
        delayMs == null -> ""
        delayMs <= 0 -> " [超时]"
        else -> " [${delayMs}ms]"
    }

    private fun testActiveNodeDelays() {
        if (currentStatus.state != VpnConnectionState.CONNECTED) {
            toast(getString(R.string.proxy_delay_need_connect))
            return
        }
        val sel = repository.preferences.current()
        val url = sel.delayTestUrl
        toast(getString(R.string.proxy_delay_testing))
        if (sel.selectedSubscriptionId != null) {
            val groups = resolveAvailableProxyGroups()
            val primary = groups.firstOrNull()
            if (primary != null) {
                DualProxyVpnService.testGroupDelays(this, primary.name, url)
            }
        } else if (sel.selectedProxyId != null) {
            DualProxyVpnService.testProxyDelay(this, ConfigSynthesizer.ALIAS_PROXY, url)
        }
        if (sel.hasAnyInternalTrack) {
            DualProxyVpnService.testProxyDelay(this, ConfigSynthesizer.ALIAS_OPENVPN, url)
        }
    }

    private fun testPrimaryGroupDelays() {
        if (currentStatus.state != VpnConnectionState.CONNECTED) {
            toast(getString(R.string.proxy_delay_need_connect))
            return
        }
        val groups = resolveAvailableProxyGroups()
        val url = repository.preferences.current().delayTestUrl
        if (groups.isEmpty()) return
        toast(getString(R.string.proxy_delay_testing))
        groups.forEach { g ->
            DualProxyVpnService.testGroupDelays(this, g.name, url)
        }
    }

    private fun showDelayTestUrlEditor() {
        val sel = repository.preferences.current()
        val pad = (16 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            hint = ActiveSelectionState.DEFAULT_DELAY_TEST_URL
            setSingleLine(true)
            setPadding(pad, pad, pad, pad)
            setText(sel.delayTestUrl)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_delay_url_title)
            .setView(input)
            .setPositiveButton(R.string.proxy_action_save) { _, _ ->
                repository.preferences.setDelayTestUrl(input.text.toString())
                bindSelectionAndRouting()
            }
            .setNeutralButton(R.string.proxy_delay_url_reset) { _, _ ->
                repository.preferences.setDelayTestUrl(ActiveSelectionState.DEFAULT_DELAY_TEST_URL)
                bindSelectionAndRouting()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun bindSelectionAndRouting() {
        val sel = repository.preferences.current()

        val activeOvpn = openVpnProfiles.firstOrNull { it.id == sel.selectedOpenVpnId }
        val activeMesh = proxyProfiles.firstOrNull { it.id == sel.selectedMeshProfileId }
        when {
            activeOvpn != null -> {
                selectedOpenVpnText.text = activeOvpn.name
                val ovpnIp = currentStatus.activeOpenVpnIp
                selectedOpenVpnSub.text = if (!ovpnIp.isNullOrBlank() && currentStatus.state == VpnConnectionState.CONNECTED) {
                    "${activeOvpn.server}:${activeOvpn.port} · IP: $ovpnIp"
                } else {
                    "${activeOvpn.server}:${activeOvpn.port} · ${activeOvpn.proto.uppercase()} · ${activeOvpn.cipher}"
                }
            }
            activeMesh != null -> {
                selectedOpenVpnText.text = "[${activeMesh.type.uppercase()}] ${activeMesh.name}"
                selectedOpenVpnSub.text = activeMesh.server.ifBlank { activeMesh.type.uppercase() }
            }
            else -> {
                selectedOpenVpnText.text = getString(R.string.proxy_track_disabled)
                selectedOpenVpnSub.text = "支持 OpenVPN / EasyTier / Tailscale / ZeroTier"
            }
        }

        val activeSub = subscriptions.firstOrNull { it.id == sel.selectedSubscriptionId }
        val activeProxy = proxyProfiles.firstOrNull { it.id == sel.selectedProxyId }
        when {
            activeSub != null -> {
                selectedProxyText.text = "[订阅] ${activeSub.name}"
                selectedProxySub.text = "${activeSub.nodeCount} 节点 · ${activeSub.groupCount} 策略组 · ${activeSub.ruleCount} 规则"
            }
            activeProxy != null -> {
                selectedProxyText.text = activeProxy.name
                selectedProxySub.text = "${activeProxy.type.uppercase()} · ${activeProxy.server}:${activeProxy.port}"
            }
            else -> {
                selectedProxyText.text = getString(R.string.proxy_track_disabled)
                selectedProxySub.text = getString(R.string.proxy_track_tap_to_switch)
            }
        }

        routingModeText.text = routingModeLabel(sel.routingMode)
        internalRulesSummary.text = getString(
            R.string.proxy_internal_rules_summary,
            sel.internalCidrs.size,
            sel.internalDomains.size,
        )
        customRulesSummary.text = getString(
            R.string.proxy_custom_rules_summary,
            sel.customRules.size,
        )
        delayTestUrlText.text = sel.delayTestUrl

        suppressingSwitchEvents = true
        bypassCnSwitch.isChecked = sel.bypassCn
        ovpnGlobalSoloSwitch.isChecked = sel.openVpnGlobalWhenSolo
        ipv6EnabledSwitch.isChecked = sel.ipv6Enabled
        autoReconnectSwitch.isChecked = sel.autoReconnect
        keepCpuAwakeSwitch.isChecked = sel.keepCpuAwake
        debugLogSwitch.isChecked = sel.debugLogEnabled
        suppressingSwitchEvents = false

        refreshProxyGroupsCard()
        refreshDualTrackStatuses(currentStatus, currentStatus.parseNodeDelays())
    }

    private fun onConnectToggleClicked() {
        if (currentStatus.state == VpnConnectionState.CONNECTED ||
            currentStatus.state == VpnConnectionState.CONNECTING
        ) {
            connectBtn.text = getString(R.string.proxy_status_disconnected)
            DualProxyVpnService.stop(this)
            return
        }

        lifecycleScope.launch {
            val validationError = withContext(Dispatchers.IO) {
                val sel = repository.preferences.current()
                val ovpn = repository.getSelectedOpenVpnDecrypted()
                val mesh = repository.getSelectedMeshTunnel()
                val proxy = repository.getSelectedProxy()
                val sub = repository.getSelectedSubscription()
                ConfigSynthesizer.synthesize(ovpn, proxy, sel, sub, mesh).exceptionOrNull()?.message
            }
            if (validationError != null) {
                toast(validationError)
                return@launch
            }

            val prepareIntent = VpnService.prepare(this@ProxyDashboardActivity)
            if (prepareIntent != null) {
                vpnPermissionLauncher.launch(prepareIntent)
            } else {
                DualProxyVpnService.start(this@ProxyDashboardActivity)
            }
        }
    }

    private fun showOpenVpnQuickPicker() {
        val items = mutableListOf(getString(R.string.proxy_select_disable))
        val actions = mutableListOf<() -> Unit>({ repository.preferences.clearInternalTrack() })
        val sel = repository.preferences.current()
        var checkedIdx = 0

        openVpnProfiles.forEach { p ->
            val idx = items.size
            items += "[OpenVPN] ${p.name} (${p.server}:${p.port})"
            actions += { repository.preferences.setSelectedOpenVpnId(p.id) }
            if (sel.selectedOpenVpnId == p.id) checkedIdx = idx
        }
        val meshProfiles = proxyProfiles.filter { it.type.lowercase() in ProxyRepository.MESH_TYPES }
        meshProfiles.forEach { m ->
            val idx = items.size
            items += "[${m.type.uppercase()}] ${m.name}"
            actions += { repository.preferences.setSelectedMeshProfileId(m.id) }
            if (sel.selectedMeshProfileId == m.id) checkedIdx = idx
        }

        AlertDialog.Builder(this)
            .setTitle("内网隧道（OpenVPN / EasyTier / Tailscale / ZeroTier）")
            .setSingleChoiceItems(items.toTypedArray(), checkedIdx) { dialog, which ->
                actions[which]()
                bindSelectionAndRouting()
                triggerHotReloadIfConnected()
                dialog.dismiss()
            }
            .setNeutralButton("新建组网") { _, _ ->
                showCreateMeshQuickMenu()
            }
            .setPositiveButton(R.string.proxy_action_manage) { _, _ ->
                startActivity(Intent(this, OpenVpnManageActivity::class.java))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showCreateMeshQuickMenu() {
        val types = arrayOf("EasyTier", "Tailscale", "ZeroTier")
        AlertDialog.Builder(this)
            .setTitle("选择要新建的组网协议")
            .setItems(types) { _, which ->
                val type = types[which].lowercase()
                startActivity(
                    Intent(this, OpenVpnManageActivity::class.java)
                        .putExtra(OpenVpnManageActivity.EXTRA_CREATE_MESH_TYPE, type)
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showProxyQuickPicker() {
        val items = mutableListOf(getString(R.string.proxy_select_disable))
        val actions = mutableListOf<() -> Unit>({ repository.preferences.clearProxyTrack() })

        val sel = repository.preferences.current()
        var checkedIdx = 0

        subscriptions.forEach { s ->
            val idx = items.size
            items += "[订阅] ${s.name} (${s.nodeCount} 节点 / ${s.ruleCount} 规则)"
            actions += { repository.preferences.setSelectedSubscriptionId(s.id) }
            if (sel.selectedSubscriptionId == s.id) checkedIdx = idx
        }
        proxyProfiles
            .filter { it.type.lowercase() !in ProxyRepository.MESH_TYPES }
            .forEach { p ->
                val idx = items.size
                items += "[${p.type.uppercase()}] ${p.name}"
                actions += { repository.preferences.setSelectedProxyId(p.id) }
                if (sel.selectedProxyId == p.id) checkedIdx = idx
            }

        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_track_proxy_title)
            .setSingleChoiceItems(items.toTypedArray(), checkedIdx) { dialog, which ->
                actions[which]()
                bindSelectionAndRouting()
                triggerHotReloadIfConnected()
                dialog.dismiss()
            }
            .setNeutralButton(R.string.proxy_sub_manage_title) { _, _ ->
                startActivity(Intent(this, SubscriptionManageActivity::class.java))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showLiveProxyGroupPicker() {
        var groups = resolveAvailableProxyGroups()
        if (groups.isEmpty()) return

        fun buildLabels(list: List<ProxyGroupSnapshot>): List<String> {
            val delays = currentStatus.parseNodeDelays()
            return list.map { g ->
                "${g.name}  →  ${g.now}${formatDelayTag(g.now, delays[g.now])}"
            }
        }

        val items = buildLabels(groups).toMutableList()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, items)
        val listView = ListView(this).apply {
            this.adapter = adapter
            dividerHeight = 1
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.proxy_groups_title)
            .setView(listView)
            .setNeutralButton(R.string.proxy_action_test_delay, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        val refresher: () -> Unit = {
            groups = resolveAvailableProxyGroups()
            items.clear()
            items.addAll(buildLabels(groups))
            adapter.notifyDataSetChanged()
        }

        listView.setOnItemClickListener { _, _, which, _ ->
            groups.getOrNull(which)?.let { showGroupNodePicker(it) }
        }

        dialog.setOnShowListener {
            liveDialogRefreshers += refresher
            // Override Neutral button click after show() so tapping "测试延迟" does NOT dismiss the dialog.
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                if (currentStatus.state != VpnConnectionState.CONNECTED) {
                    toast(getString(R.string.proxy_delay_need_connect))
                } else {
                    val url = repository.preferences.current().delayTestUrl
                    groups.forEach { g ->
                        g.all.filter { it != "DIRECT" && it != "REJECT" && it != "PASS" }
                            .forEach { testingDelayKeys += it }
                        DualProxyVpnService.testGroupDelays(this, g.name, url)
                    }
                    refresher()
                    toast(getString(R.string.proxy_delay_testing))
                }
            }
        }
        dialog.setOnDismissListener {
            liveDialogRefreshers -= refresher
        }
        dialog.show()
    }

    private fun showGroupNodePicker(initialGroup: ProxyGroupSnapshot) {
        val groupName = initialGroup.name

        fun currentGroup(): ProxyGroupSnapshot =
            resolveAvailableProxyGroups().firstOrNull { it.name == groupName } ?: initialGroup

        fun buildDisplayItems(g: ProxyGroupSnapshot): List<String> {
            val delays = currentStatus.parseNodeDelays()
            return g.all.map { n ->
                if (n == "DIRECT" || n == "REJECT" || n == "PASS") {
                    n
                } else {
                    "$n${formatDelayTag(n, delays[n])}"
                }
            }
        }

        var group = currentGroup()
        val items = buildDisplayItems(group).toMutableList()
        val adapter = ArrayAdapter(this, android.R.layout.select_dialog_singlechoice, items)
        val listView = ListView(this).apply {
            this.adapter = adapter
            choiceMode = ListView.CHOICE_MODE_SINGLE
            val curIdx = group.all.indexOf(group.now)
            if (curIdx >= 0) setItemChecked(curIdx, true)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(groupName)
            .setView(listView)
            .setNeutralButton(R.string.proxy_action_test_delay, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        val refresher: () -> Unit = {
            group = currentGroup()
            items.clear()
            items.addAll(buildDisplayItems(group))
            adapter.notifyDataSetChanged()
            val curIdx = group.all.indexOf(group.now)
            if (curIdx >= 0) listView.setItemChecked(curIdx, true)
        }

        listView.setOnItemClickListener { _, _, nodeIdx, _ ->
            val chosen = group.all.getOrNull(nodeIdx) ?: return@setOnItemClickListener
            repository.preferences.setGroupSelection(groupName, chosen)
            if (currentStatus.state == VpnConnectionState.CONNECTED) {
                DualProxyVpnService.selectProxyGroup(this, groupName, chosen)
            }
            refreshProxyGroupsCard()
            toast(getString(R.string.proxy_groups_switched, groupName, chosen))
            dialog.dismiss()
        }

        dialog.setOnShowListener {
            liveDialogRefreshers += refresher
            // Override Neutral button click after show() so tapping "测试延迟" keeps dialog open and refreshes live.
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                if (currentStatus.state != VpnConnectionState.CONNECTED) {
                    toast(getString(R.string.proxy_delay_need_connect))
                } else {
                    val url = repository.preferences.current().delayTestUrl
                    group.all.filter { it != "DIRECT" && it != "REJECT" && it != "PASS" }
                        .forEach { testingDelayKeys += it }
                    refresher()
                    DualProxyVpnService.testGroupDelays(this, groupName, url)
                    toast(getString(R.string.proxy_delay_testing))
                }
            }
        }
        dialog.setOnDismissListener {
            liveDialogRefreshers -= refresher
        }
        dialog.show()
    }

    private fun showProxyLogsDialog() {
        lifecycleScope.launch {
            val logs = withContext(Dispatchers.IO) {
                ProxyLogStore.readTail(this@ProxyDashboardActivity, maxLines = 400)
            }.ifBlank { getString(R.string.proxy_logs_empty) }

            val pad = (14 * resources.displayMetrics.density).toInt()
            val tv = TextView(this@ProxyDashboardActivity).apply {
                text = logs
                textSize = 11.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(pad, pad, pad, pad)
            }
            val scroll = ScrollView(this@ProxyDashboardActivity).apply { addView(tv) }
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }

            AlertDialog.Builder(this@ProxyDashboardActivity)
                .setTitle(R.string.proxy_view_logs_title)
                .setView(scroll)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.proxy_action_copy) { _, _ ->
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("proxy_debug.log", logs))
                    toast(getString(R.string.proxy_copied_toast))
                }
                .setNegativeButton(R.string.proxy_logs_clear) { _, _ ->
                    ProxyLogStore.clear(this@ProxyDashboardActivity)
                    toast(getString(R.string.proxy_logs_cleared))
                }
                .show()
        }
    }

    private fun showCustomRulesEditor() {
        val sel = repository.preferences.current()
        val pad = (16 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            hint = getString(R.string.proxy_custom_rules_hint)
            minLines = 6
            maxLines = 14
            setPadding(pad, pad, pad, pad)
            setText(sel.customRules.joinToString("\n"))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_custom_rules_edit_title)
            .setView(ScrollView(this).apply { addView(input) })
            .setPositiveButton(R.string.proxy_action_save) { _, _ ->
                val rules = input.text.toString().lines()
                repository.preferences.setCustomRules(rules)
                bindSelectionAndRouting()
                triggerHotReloadIfConnected()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showRoutingModePicker() {
        val modes = RoutingMode.entries
        val labels = modes.map { routingModeLabel(it) }.toTypedArray()
        val currentIdx = modes.indexOf(repository.preferences.current().routingMode).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_routing_mode_label)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                repository.preferences.setRoutingMode(modes[which])
                bindSelectionAndRouting()
                triggerHotReloadIfConnected()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showInternalRulesEditor() {
        val sel = repository.preferences.current()
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        val cidrInput = EditText(this).apply {
            hint = getString(R.string.proxy_internal_cidrs_hint)
            minLines = 3
            maxLines = 6
            setText(sel.internalCidrs.joinToString("\n"))
        }
        val domainInput = EditText(this).apply {
            hint = getString(R.string.proxy_internal_domains_hint)
            minLines = 3
            maxLines = 6
            setText(sel.internalDomains.joinToString("\n"))
        }

        container.addView(cidrInput)
        container.addView(domainInput)

        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_internal_rules_edit_title)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(R.string.proxy_action_save) { _, _ ->
                val cidrs = cidrInput.text.toString()
                    .split('\n', ',', ';')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val domains = domainInput.text.toString()
                    .split('\n', ',', ';')
                    .map { it.trim().removePrefix(".") }
                    .filter { it.isNotEmpty() }
                repository.preferences.setInternalRules(cidrs, domains)
                bindSelectionAndRouting()
                triggerHotReloadIfConnected()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSynthesizedYamlPreview() {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val sel = repository.preferences.current()
                val ovpn = repository.getSelectedOpenVpnDecrypted()
                val mesh = repository.getSelectedMeshTunnel()
                val proxy = repository.getSelectedProxy()
                val sub = repository.getSelectedSubscription()
                ConfigSynthesizer.synthesize(ovpn, proxy, sel, sub, mesh)
            }
            result.onFailure { err ->
                toast(err.message ?: getString(R.string.proxy_error_no_profile))
            }.onSuccess { yaml ->
                val pad = (16 * resources.displayMetrics.density).toInt()
                val tv = TextView(this@ProxyDashboardActivity).apply {
                    text = yaml
                    textSize = 12f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextIsSelectable(true)
                    setPadding(pad, pad, pad, pad)
                }
                AlertDialog.Builder(this@ProxyDashboardActivity)
                    .setTitle("runtime_config.yaml")
                    .setView(ScrollView(this@ProxyDashboardActivity).apply { addView(tv) })
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton(R.string.proxy_action_copy) { _, _ ->
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("runtime_config.yaml", yaml))
                        toast(getString(R.string.proxy_copied_toast))
                    }
                    .show()
            }
        }
    }

    private fun triggerHotReloadIfConnected() {
        if (currentStatus.state != VpnConnectionState.CONNECTED) return
        val sel = repository.preferences.current()
        if (!sel.hasAnyInternalTrack && !sel.hasAnyProxyTrack) {
            DualProxyVpnService.stop(this)
            return
        }
        DualProxyVpnService.reload(this)
        toast(getString(R.string.proxy_reloaded_toast))
    }

    private fun routingModeLabel(mode: RoutingMode): String = when (mode) {
        RoutingMode.PARALLEL -> getString(R.string.proxy_routing_parallel)
        RoutingMode.CHAIN_OVPN_OVER_PROXY -> getString(R.string.proxy_routing_chain_ovpn_over_proxy)
        RoutingMode.CHAIN_PROXY_OVER_OVPN -> getString(R.string.proxy_routing_chain_proxy_over_ovpn)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
