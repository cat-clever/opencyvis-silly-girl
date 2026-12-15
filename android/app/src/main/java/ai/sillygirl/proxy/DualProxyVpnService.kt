package ai.sillygirl.proxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ai.sillygirl.R
import ai.sillygirl.config.ConfigRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Dedicated `:core` process [VpnService] hosting the mihomo dual-protocol
 * (Proxy + OpenVPN) engine inside a single Android TUN interface.
 */
class DualProxyVpnService : VpnService() {

    companion object {
        private const val TAG = "DualProxyVpnService"
        private const val CHANNEL_ID = "sillygirl_dual_proxy_vpn"
        private const val NOTIFICATION_ID = 46890

        const val ACTION_START = "ai.sillygirl.proxy.ACTION_START"
        const val ACTION_RELOAD = "ai.sillygirl.proxy.ACTION_RELOAD"
        const val ACTION_PAUSE = "ai.sillygirl.proxy.ACTION_PAUSE"
        const val ACTION_STOP = "ai.sillygirl.proxy.ACTION_STOP"
        const val ACTION_SELECT_GROUP = "ai.sillygirl.proxy.ACTION_SELECT_GROUP"
        const val ACTION_TEST_GROUP_DELAYS = "ai.sillygirl.proxy.ACTION_TEST_GROUP_DELAYS"
        const val ACTION_TEST_PROXY_DELAY = "ai.sillygirl.proxy.ACTION_TEST_PROXY_DELAY"
        const val ACTION_SET_DEBUG_LOG = "ai.sillygirl.proxy.ACTION_SET_DEBUG_LOG"
        const val ACTION_SET_KEEP_AWAKE = "ai.sillygirl.proxy.ACTION_SET_KEEP_AWAKE"
        const val EXTRA_GROUP_NAME = "group_name"
        const val EXTRA_PROXY_NAME = "proxy_name"
        const val EXTRA_TEST_URL = "test_url"
        const val EXTRA_DEBUG_ENABLED = "debug_enabled"
        const val EXTRA_KEEP_AWAKE_ENABLED = "keep_awake_enabled"

        fun start(context: Context) {
            val intent = Intent(context, DualProxyVpnService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun reload(context: Context) {
            val intent = Intent(context, DualProxyVpnService::class.java).setAction(ACTION_RELOAD)
            context.startService(intent)
        }

        fun selectProxyGroup(context: Context, groupName: String, proxyName: String) {
            val intent = Intent(context, DualProxyVpnService::class.java)
                .setAction(ACTION_SELECT_GROUP)
                .putExtra(EXTRA_GROUP_NAME, groupName)
                .putExtra(EXTRA_PROXY_NAME, proxyName)
            context.startService(intent)
        }

        fun testGroupDelays(context: Context, groupName: String, testUrl: String) {
            val intent = Intent(context, DualProxyVpnService::class.java)
                .setAction(ACTION_TEST_GROUP_DELAYS)
                .putExtra(EXTRA_GROUP_NAME, groupName)
                .putExtra(EXTRA_TEST_URL, testUrl)
            context.startService(intent)
        }

        fun testProxyDelay(context: Context, proxyName: String, testUrl: String) {
            val intent = Intent(context, DualProxyVpnService::class.java)
                .setAction(ACTION_TEST_PROXY_DELAY)
                .putExtra(EXTRA_PROXY_NAME, proxyName)
                .putExtra(EXTRA_TEST_URL, testUrl)
            context.startService(intent)
        }

        fun setDebugLogEnabled(context: Context, enabled: Boolean) {
            val intent = Intent(context, DualProxyVpnService::class.java)
                .setAction(ACTION_SET_DEBUG_LOG)
                .putExtra(EXTRA_DEBUG_ENABLED, enabled)
            context.startService(intent)
        }

        fun setKeepCpuAwake(context: Context, enabled: Boolean) {
            val intent = Intent(context, DualProxyVpnService::class.java)
                .setAction(ACTION_SET_KEEP_AWAKE)
                .putExtra(EXTRA_KEEP_AWAKE_ENABLED, enabled)
            runCatching { context.startService(intent) }
        }

        fun pause(context: Context) {
            val intent = Intent(context, DualProxyVpnService::class.java).setAction(ACTION_PAUSE)
            runCatching {
                context.startService(intent)
            }.onFailure {
                runCatching { ContextCompat.startForegroundService(context, intent) }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, DualProxyVpnService::class.java).setAction(ACTION_STOP)
            runCatching {
                context.startService(intent)
            }.onFailure {
                // Fallback for background/OEM restrictions where startService is rejected.
                runCatching { ContextCompat.startForegroundService(context, intent) }
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private var tunInterface: ParcelFileDescriptor? = null
    private var statsJob: Job? = null
    private var reconnectJob: Job? = null
    private var stopJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiPulseJob: Job? = null
    @Volatile
    private var currentWifiNetwork: Network? = null
    @Volatile
    private var lastActiveNetwork: Network? = null
    @Volatile
    private var networkWasLost = false
    @Volatile
    private var lastNetworkReloadAt = 0L

    @Volatile
    private var isConnected = false

    @Volatile
    private var activeTunIpv6Enabled = false

    @Volatile
    private var userInitiatedStop = false

    @Volatile
    private var reconnectAttempt = 0

    @Volatile
    private var currentOpenVpnName: String? = null

    @Volatile
    private var currentProxyName: String? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                userInitiatedStop = true
                reconnectJob?.cancel()
                reconnectJob = null
                ProxyLogStore.append(this, "INFO", "User/AI requested VPN pause")
                stopVpnAsync(clearError = true, paused = true)
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                userInitiatedStop = true
                reconnectJob?.cancel()
                reconnectJob = null
                ProxyLogStore.append(this, "INFO", "User requested VPN stop")
                stopVpnAsync(clearError = true)
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                if (isConnected) {
                    serviceScope.launch { reloadConfigInPlace() }
                }
                return stickyStartMode()
            }
            ACTION_SELECT_GROUP -> {
                val g = intent.getStringExtra(EXTRA_GROUP_NAME).orEmpty()
                val p = intent.getStringExtra(EXTRA_PROXY_NAME).orEmpty()
                if (isConnected && g.isNotBlank() && p.isNotBlank()) {
                    serviceScope.launch {
                        val err = MihomoNative.selectProxyGroup(g, p)
                        ProxyLogStore.append(
                            this@DualProxyVpnService,
                            if (err == null) "INFO" else "ERROR",
                            "Select group [$g] -> [$p]${if (err != null) " failed: $err" else ""}",
                        )
                        val groupsJson = MihomoNative.getProxyGroupsJson()
                        VpnStatusStore.write(
                            this@DualProxyVpnService,
                            VpnStatusStore.read(this@DualProxyVpnService).copy(
                                errorMessage = err,
                                proxyGroupsJson = groupsJson,
                            )
                        )
                    }
                }
                return stickyStartMode()
            }
            ACTION_TEST_GROUP_DELAYS -> {
                val g = intent.getStringExtra(EXTRA_GROUP_NAME).orEmpty()
                val u = intent.getStringExtra(EXTRA_TEST_URL)
                    ?: ProxyPreferences(this).current().delayTestUrl
                if (isConnected && g.isNotBlank()) {
                    serviceScope.launch {
                        ProxyLogStore.append(this@DualProxyVpnService, "INFO", "Testing group [$g] delays via $u")
                        val delays = MihomoNative.testGroupDelays(g, u, 5000)
                        ProxyLogStore.append(this@DualProxyVpnService, "INFO", "Group [$g] delay test done (${delays.size} nodes)")
                        mergeAndPublishDelays(delays)
                    }
                }
                return stickyStartMode()
            }
            ACTION_TEST_PROXY_DELAY -> {
                val p = intent.getStringExtra(EXTRA_PROXY_NAME).orEmpty()
                val u = intent.getStringExtra(EXTRA_TEST_URL)
                    ?: ProxyPreferences(this).current().delayTestUrl
                if (isConnected && p.isNotBlank()) {
                    serviceScope.launch {
                        ProxyLogStore.append(this@DualProxyVpnService, "INFO", "Testing proxy [$p] delay via $u")
                        val delay = MihomoNative.testProxyDelay(p, u, 5000)
                        ProxyLogStore.append(this@DualProxyVpnService, "INFO", "Proxy [$p] delay: ${if (delay > 0) "${delay}ms" else "timeout"}")
                        mergeAndPublishDelays(mapOf(p to delay))
                    }
                }
                return stickyStartMode()
            }
            ACTION_SET_DEBUG_LOG -> {
                val enabled = intent.getBooleanExtra(EXTRA_DEBUG_ENABLED, false)
                if (isConnected) {
                    MihomoNative.setDebugLogEnabled(enabled)
                    ProxyLogStore.append(
                        this,
                        "INFO",
                        "Debug log ${if (enabled) "enabled" else "disabled"} (live)",
                    )
                }
                return stickyStartMode()
            }
            ACTION_SET_KEEP_AWAKE -> {
                val enabled = intent.getBooleanExtra(EXTRA_KEEP_AWAKE_ENABLED, false)
                if (isConnected) {
                    if (enabled) acquireCpuWakeLock() else releaseCpuWakeLock()
                    ProxyLogStore.append(
                        this,
                        "INFO",
                        "Background CPU wake lock ${if (enabled) "enabled" else "disabled"} (live)",
                    )
                }
                return stickyStartMode()
            }
            ACTION_START -> {
                userInitiatedStop = false
                stopJob?.cancel()
                stopJob = null
                reconnectJob?.cancel()
                reconnectJob = null
                if (isConnected && VpnStatusStore.hasActiveSystemVpn(this)) {
                    promoteForeground(buildActiveSummary(currentOpenVpnName, currentProxyName))
                    return stickyStartMode()
                }
                promoteForeground(getString(R.string.proxy_notif_connecting))
                serviceScope.launch { startVpn() }
                return if (ProxyPreferences(this).current().autoReconnect) START_STICKY else START_NOT_STICKY
            }
            null -> {
                // System restarted the service after process kill: only auto-connect if user enabled autoReconnect.
                if (!ProxyPreferences(this).current().autoReconnect) {
                    VpnStatusStore.write(this, VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED))
                    stopSelf()
                    return START_NOT_STICKY
                }
                userInitiatedStop = false
                reconnectJob?.cancel()
                reconnectJob = null
                promoteForeground(getString(R.string.proxy_notif_connecting))
                serviceScope.launch { startVpn() }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.i(TAG, "VPN permission revoked by system")
        userInitiatedStop = true
        ProxyLogStore.append(this, "WARN", "VPN permission revoked by system")
        stopVpnAsync(clearError = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        val rawState = VpnStatusStore.readRaw(this).state
        val shouldMarkDisconnected = isConnected ||
            rawState == VpnConnectionState.CONNECTED ||
            rawState == VpnConnectionState.CONNECTING
        val alreadyStopping = userInitiatedStop && stopJob?.isActive == true
        userInitiatedStop = true
        isConnected = false
        statsJob?.cancel()
        statsJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        releaseWifiLock()
        releaseCpuWakeLock()
        unregisterNetworkCallback()
        if (shouldMarkDisconnected) {
            VpnStatusStore.write(this, VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED))
        }
        if (!alreadyStopping) {
            // Best-effort teardown off the main thread if service is torn down directly.
            Thread {
                runCatching { tearDownCoreAndTun() }
            }.apply { isDaemon = true }.start()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun startVpn() = lifecycleMutex.withLock {
        if (userInitiatedStop) return@withLock
        val myPid = android.os.Process.myPid()
        val repo = ProxyRepository(this)
        val selection = repo.preferences.current()
        val openVpn = repo.getSelectedOpenVpnDecrypted()
        val meshTunnel = repo.getSelectedMeshTunnel()
        val proxy = repo.getSelectedProxy()
        val subscription = repo.getSelectedSubscription()

        currentOpenVpnName = openVpn?.name ?: meshTunnel?.let { "[${it.type.uppercase()}] ${it.name}" }
        currentProxyName = subscription?.name ?: proxy?.name

        VpnStatusStore.write(
            this,
            VpnRuntimeStatus(
                state = VpnConnectionState.CONNECTING,
                activeOpenVpnName = currentOpenVpnName,
                openVpnState = if (currentOpenVpnName != null) "connecting" else "disabled",
                activeProxyName = currentProxyName,
                clashState = if (currentProxyName != null) "connecting" else "disabled",
                servicePid = myPid,
            )
        )

        val yamlResult = ConfigSynthesizer.synthesize(openVpn, proxy, selection, subscription, meshTunnel)
        val yaml = yamlResult.getOrElse { err ->
            failAndStop(err.message ?: getString(R.string.proxy_error_no_profile))
            return@withLock
        }

        val homeDir = File(filesDir, "mihomo").apply { mkdirs() }
        GeoDataManager.ensureBundledGeoDataExtracted(this)
        val configFile = File(homeDir, "runtime_config.yaml")
        runCatching { configFile.writeText(yaml, Charsets.UTF_8) }

        // Tear down any previous session cleanly before establishing a new TUN
        tearDownCoreAndTun()

        // Establish Android TUN matching mihomo's default 198.18.0.1/30 (and fdfe:dcba:9876::1/126 when IPv6 is enabled).
        // Do NOT call addDisallowedApplication(packageName): this app hosts Telegram IM,
        // LLM API clients, and the PRoot sandbox, all of which need to route through the VPN.
        // Loop prevention for mihomo's own outbound sockets in :core is handled by
        // dialer.DefaultSocketHook -> VpnService.protect(fd).
        val builder = Builder()
            .setSession(getString(R.string.proxy_vpn_session_name))
            .setMtu(9000)
            .addAddress("198.18.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("198.18.0.2")
        if (selection.ipv6Enabled) {
            builder
                .addAddress("fdfe:dcba:9876::1", 126)
                .addRoute("::", 0)
                .addDnsServer("fdfe:dcba:9876::2")
        }

        val pfd = try {
            builder.establish()
        } catch (e: Exception) {
            failAndStop(e.message ?: "无法创建系统 VPN 通道")
            return@withLock
        }

        if (pfd == null) {
            failAndStop("VPN 权限未授予或被系统拒绝")
            return@withLock
        }

        // Transfer fd ownership to mihomo (detachFd) so ParcelFileDescriptor never double-closes
        // the fd after mihomo's sing-tun closes it on Shutdown() (avoids Android fdsan SIGABRT).
        val detachedTunFd = pfd.detachFd()
        tunInterface = null
        MihomoNative.setDebugLogEnabled(selection.debugLogEnabled)
        val forwardPort = if (openVpn != null) ConfigRepository(this).webRemotePort else 0
        MihomoNative.setOpenVpnForwardPort(forwardPort)
        MihomoNative.setProtectHandler { fd -> protect(fd) }
        ProxyLogStore.append(
            this,
            "INFO",
            "Starting mihomo core (tunFd=$detachedTunFd, openVpn=${currentOpenVpnName ?: "none"}, openVpnForwardPort=$forwardPort, proxy=${currentProxyName ?: "none"}, mode=${selection.routingMode.storageValue})",
        )

        val startErr = MihomoNative.startCore(homeDir.absolutePath, yaml, detachedTunFd)
        if (startErr != null) {
            Log.e(TAG, "MihomoNative.startCore failed: $startErr")
            ProxyLogStore.appendAlways(this, "ERROR", "startCore failed: $startErr")
            tearDownCoreAndTun()
            failAndStop(startErr, allowAutoReconnect = selection.autoReconnect)
            return@withLock
        }

        if (userInitiatedStop) {
            Log.i(TAG, "User stopped VPN while startCore was in progress; tearing down")
            tearDownCoreAndTun()
            VpnStatusStore.write(this, VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED))
            return@withLock
        }

        // Apply persisted strategy group selections
        applySavedGroupSelections(selection.groupSelections)

        if (userInitiatedStop) {
            tearDownCoreAndTun()
            VpnStatusStore.write(this, VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED))
            return@withLock
        }

        isConnected = true
        activeTunIpv6Enabled = selection.ipv6Enabled
        reconnectAttempt = 0
        acquireWifiLock()
        registerNetworkCallback()
        if (selection.keepCpuAwake) acquireCpuWakeLock() else releaseCpuWakeLock()
        startStatsPolling()

        val subtitle = buildActiveSummary(currentOpenVpnName, currentProxyName)
        promoteForeground(subtitle)
        ProxyLogStore.append(this, "INFO", "VPN connected ($subtitle)")
        val initialStats = MihomoNative.getTrafficStats()
        VpnStatusStore.write(
            this,
            VpnRuntimeStatus(
                state = VpnConnectionState.CONNECTED,
                activeOpenVpnName = currentOpenVpnName,
                activeOpenVpnIp = initialStats.openVpnIp,
                openVpnState = resolveOpenVpnTrackState(initialStats),
                openVpnError = initialStats.openVpnError,
                activeProxyName = currentProxyName,
                clashState = if (currentProxyName != null) "connected" else "disabled",
                proxyGroupsJson = MihomoNative.getProxyGroupsJson(),
                servicePid = myPid,
            )
        )
        Log.i(TAG, "Dual-protocol VPN started ($subtitle)")
    }

    private suspend fun reloadConfigInPlace() {
        var needRebuildTun = false
        lifecycleMutex.withLock {
            if (!isConnected) return
            val repo = ProxyRepository(this)
            val selection = repo.preferences.current()
            if (selection.ipv6Enabled != activeTunIpv6Enabled) {
                needRebuildTun = true
                ProxyLogStore.append(
                    this,
                    "INFO",
                    "IPv6 setting changed ($activeTunIpv6Enabled -> ${selection.ipv6Enabled}); rebuilding VPN TUN",
                )
                return@withLock
            }
            val openVpn = repo.getSelectedOpenVpnDecrypted()
            val meshTunnel = repo.getSelectedMeshTunnel()
            val proxy = repo.getSelectedProxy()
            val subscription = repo.getSelectedSubscription()

            val yamlResult = ConfigSynthesizer.synthesize(openVpn, proxy, selection, subscription, meshTunnel)
            val yaml = yamlResult.getOrElse { err ->
                Log.w(TAG, "Reload skipped due to invalid config: ${err.message}")
                VpnStatusStore.write(
                    this,
                    VpnStatusStore.readRaw(this).copy(errorMessage = err.message)
                )
                return@withLock
            }

            val homeDir = File(filesDir, "mihomo").apply { mkdirs() }
            runCatching { File(homeDir, "runtime_config.yaml").writeText(yaml, Charsets.UTF_8) }

            MihomoNative.setDebugLogEnabled(selection.debugLogEnabled)
            val forwardPort = if (openVpn != null) ConfigRepository(this).webRemotePort else 0
            MihomoNative.setOpenVpnForwardPort(forwardPort)
            val reloadErr = MihomoNative.reloadConfig(yaml)
            if (reloadErr != null) {
                Log.e(TAG, "MihomoNative.reloadConfig failed: $reloadErr")
                ProxyLogStore.appendAlways(this, "ERROR", "reloadConfig failed: $reloadErr")
                VpnStatusStore.write(
                    this,
                    VpnStatusStore.readRaw(this).copy(errorMessage = reloadErr)
                )
                return@withLock
            }

            if (userInitiatedStop || !isConnected) {
                return@withLock
            }

            if (selection.keepCpuAwake) acquireCpuWakeLock() else releaseCpuWakeLock()
            applySavedGroupSelections(selection.groupSelections)
            ProxyLogStore.append(this, "INFO", "Hot-reloaded mihomo config")

            currentOpenVpnName = openVpn?.name ?: meshTunnel?.let { "[${it.type.uppercase()}] ${it.name}" }
            currentProxyName = subscription?.name ?: proxy?.name
            val subtitle = buildActiveSummary(currentOpenVpnName, currentProxyName)
            promoteForeground(subtitle)
            val reloadStats = MihomoNative.getTrafficStats()
            VpnStatusStore.write(
                this,
                VpnStatusStore.readRaw(this).copy(
                    state = VpnConnectionState.CONNECTED,
                    errorMessage = null,
                    activeOpenVpnName = currentOpenVpnName,
                    activeOpenVpnIp = reloadStats.openVpnIp,
                    openVpnState = resolveOpenVpnTrackState(reloadStats),
                    openVpnError = reloadStats.openVpnError,
                    activeProxyName = currentProxyName,
                    clashState = if (currentProxyName != null) "connected" else "disabled",
                    proxyGroupsJson = MihomoNative.getProxyGroupsJson(),
                    servicePid = android.os.Process.myPid(),
                )
            )
            Log.i(TAG, "Hot-reloaded mihomo config ($subtitle)")
        }
        if (needRebuildTun && !userInitiatedStop) {
            startVpn()
        }
    }

    private fun stopVpnAsync(clearError: Boolean, paused: Boolean = false) {
        isConnected = false
        statsJob?.cancel()
        statsJob = null
        releaseWifiLock()
        releaseCpuWakeLock()
        unregisterNetworkCallback()

        val targetStatus = if (paused) {
            VpnRuntimeStatus(
                state = VpnConnectionState.PAUSED,
                activeOpenVpnName = currentOpenVpnName,
                openVpnState = if (currentOpenVpnName != null) "paused" else "disabled",
                activeProxyName = currentProxyName,
                clashState = if (currentProxyName != null) "paused" else "disabled",
            )
        } else {
            VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED)
        }

        if (clearError) {
            VpnStatusStore.write(this, targetStatus)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)

        stopJob?.cancel()
        stopJob = serviceScope.launch {
            withTimeoutOrNull(4000L) {
                tearDownCoreAndTun()
            } ?: Log.w(TAG, "tearDownCoreAndTun timed out during stopVpnAsync")
            if (userInitiatedStop) {
                if (clearError) {
                    VpnStatusStore.write(this@DualProxyVpnService, targetStatus)
                }
                stopSelf()
            }
        }
    }

    private fun stopVpn(clearError: Boolean) {
        stopVpnAsync(clearError)
    }

    private fun failAndStop(message: String, allowAutoReconnect: Boolean = false) {
        isConnected = false
        statsJob?.cancel()
        statsJob = null
        releaseCpuWakeLock()

        if (allowAutoReconnect && !userInitiatedStop) {
            reconnectAttempt++
            val delaySec = minOf(15, 3 + reconnectAttempt * 3)
            ProxyLogStore.appendAlways(this, "WARN", "Connection failed ($message), auto-reconnecting in ${delaySec}s (#$reconnectAttempt)")
            VpnStatusStore.write(
                this,
                VpnRuntimeStatus(
                    state = VpnConnectionState.CONNECTING,
                    errorMessage = "$message（${delaySec}s 后自动重连）",
                    activeOpenVpnName = currentOpenVpnName,
                    openVpnState = if (currentOpenVpnName != null) "connecting" else "disabled",
                    activeProxyName = currentProxyName,
                    clashState = if (currentProxyName != null) "connecting" else "disabled",
                    servicePid = android.os.Process.myPid(),
                )
            )
            reconnectJob?.cancel()
            reconnectJob = serviceScope.launch {
                delay(delaySec * 1000L)
                if (!userInitiatedStop && ProxyPreferences(this@DualProxyVpnService).current().autoReconnect) {
                    startVpn()
                }
            }
            return
        }

        releaseWifiLock()
        unregisterNetworkCallback()
        VpnStatusStore.write(
            this,
            VpnRuntimeStatus(
                state = VpnConnectionState.ERROR,
                errorMessage = message,
                activeOpenVpnName = currentOpenVpnName,
                openVpnState = if (currentOpenVpnName != null) "error" else "disabled",
                activeProxyName = currentProxyName,
                clashState = if (currentProxyName != null) "error" else "disabled",
            )
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stickyStartMode(): Int =
        if (ProxyPreferences(this).current().autoReconnect) START_STICKY else START_NOT_STICKY

    private fun mergeAndPublishDelays(newDelays: Map<String, Int>) {
        val cur = VpnStatusStore.read(this)
        val merged = cur.parseNodeDelays().toMutableMap()
        merged.putAll(newDelays)
        val json = org.json.JSONObject()
        for ((k, v) in merged) {
            json.put(k, v)
        }
        VpnStatusStore.write(
            this,
            cur.copy(
                nodeDelaysJson = json.toString(),
                delaysUpdatedAt = System.currentTimeMillis(),
            ),
        )
    }

    private fun applySavedGroupSelections(selections: Map<String, String>) {
        for ((group, node) in selections) {
            val err = MihomoNative.selectProxyGroup(group, node)
            if (err == null) {
                ProxyLogStore.append(this, "INFO", "Applied saved group [$group] -> [$node]")
            }
        }
    }

    private fun tearDownCoreAndTun() {
        MihomoNative.stopCore()
        MihomoNative.setProtectHandler(null)
        tunInterface?.let { pfd ->
            runCatching { pfd.close() }
        }
        tunInterface = null
    }

    private fun startStatsPolling() {
        statsJob?.cancel()
        val myPid = android.os.Process.myPid()
        statsJob = serviceScope.launch {
            var missingSystemVpnTicks = 0
            while (isActive && isConnected) {
                delay(1500)
                if (!isConnected) break
                if (!VpnStatusStore.hasActiveSystemVpn(this@DualProxyVpnService)) {
                    missingSystemVpnTicks++
                    if (missingSystemVpnTicks >= 2) {
                        ProxyLogStore.appendAlways(
                            this@DualProxyVpnService,
                            "WARN",
                            "System VPN interface disappeared while service was marked connected",
                        )
                        if (!userInitiatedStop && ProxyPreferences(this@DualProxyVpnService).current().autoReconnect) {
                            ProxyLogStore.appendAlways(this@DualProxyVpnService, "INFO", "Re-establishing system VPN interface...")
                            isConnected = false
                            serviceScope.launch { startVpn() }
                        } else {
                            stopVpn(clearError = true)
                        }
                        break
                    }
                } else {
                    missingSystemVpnTicks = 0
                }
                val stats = MihomoNative.getTrafficStats()
                val groupsJson = MihomoNative.getProxyGroupsJson()
                if (!isConnected || userInitiatedStop) break
                val prev = VpnStatusStore.readRaw(this@DualProxyVpnService)
                if (stats.openVpnIp != prev.activeOpenVpnIp) {
                    val subtitle = buildActiveSummary(currentOpenVpnName, currentProxyName, stats.openVpnIp)
                    promoteForeground(subtitle)
                }
                VpnStatusStore.write(
                    this@DualProxyVpnService,
                    VpnRuntimeStatus(
                        state = VpnConnectionState.CONNECTED,
                        activeOpenVpnName = currentOpenVpnName,
                        activeOpenVpnIp = stats.openVpnIp,
                        openVpnState = resolveOpenVpnTrackState(stats),
                        openVpnError = stats.openVpnError,
                        activeProxyName = currentProxyName,
                        clashState = if (currentProxyName != null) "connected" else "disabled",
                        uploadSpeedBytes = stats.uploadSpeedBytes,
                        downloadSpeedBytes = stats.downloadSpeedBytes,
                        uploadTotalBytes = stats.uploadTotalBytes,
                        downloadTotalBytes = stats.downloadTotalBytes,
                        proxyGroupsJson = groupsJson,
                        nodeDelaysJson = prev.nodeDelaysJson,
                        delaysUpdatedAt = prev.delaysUpdatedAt,
                        servicePid = myPid,
                    )
                )
            }
        }
    }

    private fun registerNetworkCallback() {
        unregisterNetworkCallback()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    currentWifiNetwork = network
                }
                val prev = lastActiveNetwork
                val wasLost = networkWasLost
                lastActiveNetwork = network
                networkWasLost = false
                if ((prev != null && prev != network) || wasLost) {
                    if (isConnected) {
                        Log.i(TAG, "Underlying network changed/restored, flushing sockets")
                        ProxyLogStore.append(
                            this@DualProxyVpnService,
                            "INFO",
                            "Underlying network changed/restored; flushing stale sockets",
                        )
                        MihomoNative.notifyNetworkChanged()
                        if (currentOpenVpnName != null) {
                            val now = System.currentTimeMillis()
                            if (now - lastNetworkReloadAt > 3000L) {
                                lastNetworkReloadAt = now
                                ProxyLogStore.append(
                                    this@DualProxyVpnService,
                                    "INFO",
                                    "Rebuilding OpenVPN/tunnel outbound on new network",
                                )
                                serviceScope.launch { reloadConfigInPlace() }
                            }
                        }
                    } else if (!userInitiatedStop && ProxyPreferences(this@DualProxyVpnService).current().autoReconnect) {
                        ProxyLogStore.append(this@DualProxyVpnService, "INFO", "Network restored; triggering auto-reconnect")
                        serviceScope.launch { startVpn() }
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    currentWifiNetwork = network
                } else if (currentWifiNetwork == network) {
                    currentWifiNetwork = null
                }
            }

            override fun onLost(network: Network) {
                if (currentWifiNetwork == network) {
                    currentWifiNetwork = null
                }
                networkWasLost = true
                ProxyLogStore.append(this@DualProxyVpnService, "WARN", "Underlying network lost")
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(request, cb) }
            .onFailure { Log.w(TAG, "registerNetworkCallback failed: ${it.message}") }
    }

    private fun acquireWifiLock() {
        runCatching {
            val lock = wifiLock ?: run {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wm.createWifiLock(mode, "SillyGirl:DualProxyVpnLowLatency").apply {
                    setReferenceCounted(false)
                }.also { wifiLock = it }
            }
            if (!lock.isHeld) {
                lock.acquire()
            }
        }.onFailure { Log.w(TAG, "acquireWifiLock failed: ${it.message}") }
    }

    private fun releaseWifiLock() {
        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
        }.onFailure { Log.w(TAG, "releaseWifiLock failed: ${it.message}") }
        wifiLock = null
    }

    private fun acquireCpuWakeLock() {
        runCatching {
            val wakeLock = cpuWakeLock ?: run {
                val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SillyGirl:DualProxyVpnCpu").apply {
                    setReferenceCounted(false)
                }.also { cpuWakeLock = it }
            }
            if (!wakeLock.isHeld) {
                wakeLock.acquire()
            }
        }.onFailure { Log.w(TAG, "acquireCpuWakeLock failed: ${it.message}") }
        startWifiKeepAlivePulse()
    }

    private fun releaseCpuWakeLock() {
        stopWifiKeepAlivePulse()
        runCatching {
            cpuWakeLock?.let { if (it.isHeld) it.release() }
        }.onFailure { Log.w(TAG, "releaseCpuWakeLock failed: ${it.message}") }
        cpuWakeLock = null
    }

    /**
     * Android 10+ revokes WIFI_MODE_FULL_LOW_LATENCY whenever the screen turns off or the app
     * leaves the foreground, causing the Wi-Fi chip to re-enter 802.11 PSM (300-800ms DTIM sleep).
     * When the user explicitly opts into "Background Low-Latency Wake Lock", sending a 1-byte
     * protected UDP datagram to the local Wi-Fi gateway (port 9 Discard, LAN-only, zero Internet
     * or cellular traffic) every 150ms keeps Wi-Fi Dynamic PSM awake even when locked/backgrounded.
     */
    private fun startWifiKeepAlivePulse() {
        if (wifiPulseJob?.isActive == true) return
        wifiPulseJob = serviceScope.launch {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return@launch
            var sock: DatagramSocket? = null
            var boundNet: Network? = null
            var packet: DatagramPacket? = null
            fun closeSocket(ds: DatagramSocket?) {
                if (ds != null) runCatching { ds.close() }
            }
            try {
                while (isActive && isConnected) {
                    val wifiNet = currentWifiNetwork
                    if (wifiNet == null) {
                        closeSocket(sock)
                        sock = null
                        boundNet = null
                        packet = null
                        delay(1500)
                        continue
                    }
                    if (sock == null || sock.isClosed || boundNet != wifiNet || packet == null) {
                        closeSocket(sock)
                        sock = null
                        boundNet = null
                        packet = null

                        val gateway = resolveWifiGateway(cm, wifiNet)
                        if (gateway == null) {
                            delay(1500)
                            continue
                        }
                        val created = runCatching {
                            DatagramSocket().also { ds ->
                                protect(ds)
                                wifiNet.bindSocket(ds)
                            }
                        }.getOrNull()
                        if (created == null) {
                            delay(1500)
                            continue
                        }
                        sock = created
                        boundNet = wifiNet
                        packet = DatagramPacket(byteArrayOf(0), 1, gateway, 9)
                    }
                    val activeSock = sock
                    val activePacket = packet
                    val ok = runCatching { activeSock.send(activePacket) }.isSuccess
                    if (!ok) {
                        closeSocket(activeSock)
                        sock = null
                        boundNet = null
                        packet = null
                        delay(1000)
                    } else {
                        delay(150)
                    }
                }
            } finally {
                closeSocket(sock)
            }
        }
    }

    private fun stopWifiKeepAlivePulse() {
        wifiPulseJob?.cancel()
        wifiPulseJob = null
    }

    private fun resolveWifiGateway(cm: ConnectivityManager, network: Network): InetAddress? {
        val routes = runCatching { cm.getLinkProperties(network)?.routes }.getOrNull().orEmpty()
        return routes.firstOrNull { route ->
            val gw = route.gateway
            route.isDefaultRoute && gw is Inet4Address && !gw.isAnyLocalAddress
        }?.gateway ?: routes.firstOrNull { route ->
            val gw = route.gateway
            gw is Inet4Address && !gw.isAnyLocalAddress
        }?.gateway
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        lastActiveNetwork = null
        currentWifiNetwork = null
        networkWasLost = false
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun resolveOpenVpnTrackState(stats: MihomoNative.TrafficStats): String {
        if (currentOpenVpnName.isNullOrBlank()) return "disabled"
        if (!stats.openVpnIp.isNullOrBlank()) return "connected"
        return when (stats.openVpnState) {
            "connected", "connecting", "error" -> stats.openVpnState
            else -> "connected" // Non-OpenVPN mesh tunnel (EasyTier / Tailscale / ZeroTier)
        }
    }

    private fun buildActiveSummary(ovpnName: String?, proxyName: String?, ovpnIp: String? = null): String {
        val ovpnLabel = when {
            ovpnName.isNullOrBlank() -> null
            !ovpnIp.isNullOrBlank() -> "OpenVPN: $ovpnName ($ovpnIp)"
            else -> "OpenVPN: $ovpnName"
        }
        return when {
            ovpnLabel != null && !proxyName.isNullOrBlank() -> "$ovpnLabel · 代理: $proxyName"
            ovpnLabel != null -> ovpnLabel
            !proxyName.isNullOrBlank() -> "代理: $proxyName"
            else -> getString(R.string.proxy_notif_connected)
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.proxy_notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun promoteForeground(subtitle: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, ProxyDashboardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DualProxyVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_settings_shield)
            .setContentTitle(getString(R.string.proxy_dashboard_title))
            .setContentText(subtitle)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.proxy_action_disconnect), stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
