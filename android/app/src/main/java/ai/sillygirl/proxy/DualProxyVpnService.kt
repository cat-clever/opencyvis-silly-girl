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
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ai.sillygirl.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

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
        const val ACTION_STOP = "ai.sillygirl.proxy.ACTION_STOP"
        const val ACTION_SELECT_GROUP = "ai.sillygirl.proxy.ACTION_SELECT_GROUP"
        const val ACTION_TEST_GROUP_DELAYS = "ai.sillygirl.proxy.ACTION_TEST_GROUP_DELAYS"
        const val ACTION_TEST_PROXY_DELAY = "ai.sillygirl.proxy.ACTION_TEST_PROXY_DELAY"
        const val ACTION_SET_DEBUG_LOG = "ai.sillygirl.proxy.ACTION_SET_DEBUG_LOG"
        const val EXTRA_GROUP_NAME = "group_name"
        const val EXTRA_PROXY_NAME = "proxy_name"
        const val EXTRA_TEST_URL = "test_url"
        const val EXTRA_DEBUG_ENABLED = "debug_enabled"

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

        fun stop(context: Context) {
            val intent = Intent(context, DualProxyVpnService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunInterface: ParcelFileDescriptor? = null
    private var statsJob: Job? = null
    private var reconnectJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastActiveNetwork: Network? = null
    @Volatile
    private var networkWasLost = false
    @Volatile
    private var lastNetworkReloadAt = 0L

    @Volatile
    private var isConnected = false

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
            ACTION_STOP -> {
                userInitiatedStop = true
                reconnectJob?.cancel()
                reconnectJob = null
                ProxyLogStore.append(this, "INFO", "User requested VPN stop")
                stopVpn(clearError = true)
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
            ACTION_START -> {
                userInitiatedStop = false
                reconnectJob?.cancel()
                reconnectJob = null
                promoteForeground(getString(R.string.proxy_notif_connecting))
                serviceScope.launch { startVpn() }
                return if (ProxyPreferences(this).current().autoReconnect) START_STICKY else START_NOT_STICKY
            }
            null -> {
                // System restarted the service after process kill: only auto-connect if user enabled autoReconnect.
                if (!ProxyPreferences(this).current().autoReconnect) {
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
        stopVpn(clearError = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpn(clearError = false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun startVpn() {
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
                activeProxyName = currentProxyName,
            )
        )

        val yamlResult = ConfigSynthesizer.synthesize(openVpn, proxy, selection, subscription, meshTunnel)
        val yaml = yamlResult.getOrElse { err ->
            failAndStop(err.message ?: getString(R.string.proxy_error_no_profile))
            return
        }

        val homeDir = File(filesDir, "mihomo").apply { mkdirs() }
        GeoDataManager.ensureBundledGeoDataExtracted(this)
        val configFile = File(homeDir, "runtime_config.yaml")
        runCatching { configFile.writeText(yaml, Charsets.UTF_8) }

        // Tear down any previous session cleanly before establishing a new TUN
        tearDownCoreAndTun()

        // Establish Android TUN matching mihomo's default 198.18.0.1/30 address & DNS
        val builder = Builder()
            .setSession(getString(R.string.proxy_vpn_session_name))
            .setMtu(9000)
            .addAddress("198.18.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("198.18.0.2")

        runCatching { builder.addDisallowedApplication(packageName) }
            .onFailure { Log.w(TAG, "addDisallowedApplication failed: ${it.message}") }

        val pfd = try {
            builder.establish()
        } catch (e: Exception) {
            failAndStop(e.message ?: "无法创建系统 VPN 通道")
            return
        }

        if (pfd == null) {
            failAndStop("VPN 权限未授予或被系统拒绝")
            return
        }

        // Transfer fd ownership to mihomo (detachFd) so ParcelFileDescriptor never double-closes
        // the fd after mihomo's sing-tun closes it on Shutdown() (avoids Android fdsan SIGABRT).
        val detachedTunFd = pfd.detachFd()
        tunInterface = null
        MihomoNative.setDebugLogEnabled(selection.debugLogEnabled)
        MihomoNative.setProtectHandler { fd -> protect(fd) }
        ProxyLogStore.append(
            this,
            "INFO",
            "Starting mihomo core (tunFd=$detachedTunFd, openVpn=${currentOpenVpnName ?: "none"}, proxy=${currentProxyName ?: "none"}, mode=${selection.routingMode.storageValue})",
        )

        val startErr = MihomoNative.startCore(homeDir.absolutePath, yaml, detachedTunFd)
        if (startErr != null) {
            Log.e(TAG, "MihomoNative.startCore failed: $startErr")
            ProxyLogStore.appendAlways(this, "ERROR", "startCore failed: $startErr")
            tearDownCoreAndTun()
            failAndStop(startErr, allowAutoReconnect = selection.autoReconnect)
            return
        }

        // Apply persisted strategy group selections
        applySavedGroupSelections(selection.groupSelections)

        isConnected = true
        reconnectAttempt = 0
        registerNetworkCallback()
        startStatsPolling()

        val subtitle = buildActiveSummary(currentOpenVpnName, currentProxyName)
        promoteForeground(subtitle)
        ProxyLogStore.append(this, "INFO", "VPN connected ($subtitle)")
        VpnStatusStore.write(
            this,
            VpnRuntimeStatus(
                state = VpnConnectionState.CONNECTED,
                activeOpenVpnName = currentOpenVpnName,
                activeProxyName = currentProxyName,
                proxyGroupsJson = MihomoNative.getProxyGroupsJson(),
            )
        )
        Log.i(TAG, "Dual-protocol VPN started ($subtitle)")
    }

    private suspend fun reloadConfigInPlace() {
        val repo = ProxyRepository(this)
        val selection = repo.preferences.current()
        val openVpn = repo.getSelectedOpenVpnDecrypted()
        val meshTunnel = repo.getSelectedMeshTunnel()
        val proxy = repo.getSelectedProxy()
        val subscription = repo.getSelectedSubscription()

        val yamlResult = ConfigSynthesizer.synthesize(openVpn, proxy, selection, subscription, meshTunnel)
        val yaml = yamlResult.getOrElse { err ->
            Log.w(TAG, "Reload skipped due to invalid config: ${err.message}")
            VpnStatusStore.write(
                this,
                VpnStatusStore.read(this).copy(errorMessage = err.message)
            )
            return
        }

        val homeDir = File(filesDir, "mihomo").apply { mkdirs() }
        runCatching { File(homeDir, "runtime_config.yaml").writeText(yaml, Charsets.UTF_8) }

        MihomoNative.setDebugLogEnabled(selection.debugLogEnabled)
        val reloadErr = MihomoNative.reloadConfig(yaml)
        if (reloadErr != null) {
            Log.e(TAG, "MihomoNative.reloadConfig failed: $reloadErr")
            ProxyLogStore.appendAlways(this, "ERROR", "reloadConfig failed: $reloadErr")
            VpnStatusStore.write(
                this,
                VpnStatusStore.read(this).copy(errorMessage = reloadErr)
            )
            return
        }

        applySavedGroupSelections(selection.groupSelections)
        ProxyLogStore.append(this, "INFO", "Hot-reloaded mihomo config")

        currentOpenVpnName = openVpn?.name ?: meshTunnel?.let { "[${it.type.uppercase()}] ${it.name}" }
        currentProxyName = subscription?.name ?: proxy?.name
        val subtitle = buildActiveSummary(currentOpenVpnName, currentProxyName)
        promoteForeground(subtitle)
        VpnStatusStore.write(
            this,
            VpnStatusStore.read(this).copy(
                state = VpnConnectionState.CONNECTED,
                errorMessage = null,
                activeOpenVpnName = currentOpenVpnName,
                activeProxyName = currentProxyName,
                proxyGroupsJson = MihomoNative.getProxyGroupsJson(),
            )
        )
        Log.i(TAG, "Hot-reloaded mihomo config ($subtitle)")
    }

    private fun stopVpn(clearError: Boolean) {
        isConnected = false
        statsJob?.cancel()
        statsJob = null
        unregisterNetworkCallback()
        tearDownCoreAndTun()

        if (clearError) {
            VpnStatusStore.write(
                this,
                VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED)
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun failAndStop(message: String, allowAutoReconnect: Boolean = false) {
        isConnected = false
        statsJob?.cancel()
        statsJob = null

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
                    activeProxyName = currentProxyName,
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

        unregisterNetworkCallback()
        VpnStatusStore.write(
            this,
            VpnRuntimeStatus(
                state = VpnConnectionState.ERROR,
                errorMessage = message,
                activeOpenVpnName = currentOpenVpnName,
                activeProxyName = currentProxyName,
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
        statsJob = serviceScope.launch {
            while (isActive && isConnected) {
                delay(1500)
                if (!isConnected) break
                val stats = MihomoNative.getTrafficStats()
                val groupsJson = MihomoNative.getProxyGroupsJson()
                val prev = VpnStatusStore.read(this@DualProxyVpnService)
                VpnStatusStore.write(
                    this@DualProxyVpnService,
                    VpnRuntimeStatus(
                        state = VpnConnectionState.CONNECTED,
                        activeOpenVpnName = currentOpenVpnName,
                        activeProxyName = currentProxyName,
                        uploadSpeedBytes = stats.uploadSpeedBytes,
                        downloadSpeedBytes = stats.downloadSpeedBytes,
                        uploadTotalBytes = stats.uploadTotalBytes,
                        downloadTotalBytes = stats.downloadTotalBytes,
                        proxyGroupsJson = groupsJson,
                        nodeDelaysJson = prev.nodeDelaysJson,
                        delaysUpdatedAt = prev.delaysUpdatedAt,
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

            override fun onLost(network: Network) {
                networkWasLost = true
                ProxyLogStore.append(this@DualProxyVpnService, "WARN", "Underlying network lost")
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(request, cb) }
            .onFailure { Log.w(TAG, "registerNetworkCallback failed: ${it.message}") }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        lastActiveNetwork = null
        networkWasLost = false
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun buildActiveSummary(ovpnName: String?, proxyName: String?): String = when {
        !ovpnName.isNullOrBlank() && !proxyName.isNullOrBlank() -> "OpenVPN: $ovpnName · 代理: $proxyName"
        !ovpnName.isNullOrBlank() -> "OpenVPN: $ovpnName"
        !proxyName.isNullOrBlank() -> "代理: $proxyName"
        else -> getString(R.string.proxy_notif_connected)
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
