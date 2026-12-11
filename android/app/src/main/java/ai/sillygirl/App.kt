package ai.sillygirl

import android.app.Application
import android.content.pm.ApplicationInfo
import android.util.Log
import ai.sillygirl.remoteim.ImChannelManager
import ai.sillygirl.remoteim.ImPairingManager
import ai.sillygirl.remoteim.RemoteImControlService
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.sandbox.Sandbox
import ai.sillygirl.schedule.ScheduleManager
import ai.sillygirl.soul.SoulStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class App : Application() {

    companion object {
        private const val TAG = "SillyGirlApp"

        @Volatile
        var appContext: android.content.Context? = null

        @Volatile
        var agentService: AgentService? = null

        @Volatile
        var imChannelManager: ImChannelManager? = null

        @Volatile
        var imPairingManager: ImPairingManager? = null
    }

    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        Sandbox.init(this)
        SoulStore.ensureExists(this)
        SoulStore.refreshCache(this)
        AppIconManager.sync(this)
        if (isDebuggableBuild()) {
            TestShellService.register()
        }

        // Start remote IM control if enabled
        val config = ConfigRepository(this)
        config.applyThemeMode()
        if (config.imRemoteEnabled) {
            try {
                RemoteImControlService.start(this)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start RemoteImControlService in App.onCreate: ${e.message}")
            }
        }

        // Ensure default system scheduled tasks exist and active alarms are registered
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                ScheduleManager.rescheduleAll(applicationContext)
            }.onFailure { e ->
                Log.w(TAG, "Failed to reschedule routines in App.onCreate: ${e.message}")
            }
        }

        // Auto-connect dual-protocol VPN on app launch if enabled & VPN permission already granted
        if (!isCoreVpnProcess()) {
            runCatching {
                val proxyPrefs = ai.sillygirl.proxy.ProxyPreferences(this).current()
                val hasProfile = proxyPrefs.selectedOpenVpnId != null || proxyPrefs.hasAnyProxyTrack
                if (proxyPrefs.autoReconnect && hasProfile && android.net.VpnService.prepare(this) == null) {
                    val status = ai.sillygirl.proxy.VpnStatusStore.read(this)
                    if (status.state != ai.sillygirl.proxy.VpnConnectionState.CONNECTED &&
                        status.state != ai.sillygirl.proxy.VpnConnectionState.CONNECTING
                    ) {
                        ai.sillygirl.proxy.ProxyLogStore.append(this, "INFO", "App launched with auto-reconnect enabled; starting VPN")
                        ai.sillygirl.proxy.DualProxyVpnService.start(this)
                    }
                }
            }.onFailure { e ->
                Log.w(TAG, "Failed to auto-start DualProxyVpnService in App.onCreate: ${e.message}")
            }
        }
    }

    private fun isCoreVpnProcess(): Boolean =
        runCatching { Application.getProcessName().endsWith(":core") }.getOrDefault(false)

    private fun isDebuggableBuild(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
}
