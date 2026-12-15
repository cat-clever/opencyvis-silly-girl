package ai.sillygirl.remoteim

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.util.Log
import ai.sillygirl.AgentService
import ai.sillygirl.App
import ai.sillygirl.R
import ai.sillygirl.acp.AcpClient
import ai.sillygirl.acp.AcpServerRepository
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.db.ChatHistoryRepository
import ai.sillygirl.db.SkillRepository
import ai.sillygirl.engine.SlashCommands
import ai.sillygirl.remoteim.dingtalk.DingTalkChannel
import ai.sillygirl.remoteim.feishu.FeishuChannel
import ai.sillygirl.remoteim.qq.QqChannel
import ai.sillygirl.remoteim.telegram.TelegramChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RemoteImControlService : Service() {

    companion object {
        private const val TAG = "RemoteImControlService"
        private const val CHANNEL_ID = "sillygirl_remote_im"
        private const val NOTIFICATION_ID = 2001

        fun start(context: Context) {
            val intent = Intent(context, RemoteImControlService::class.java)
            context.startForegroundService(intent)
        }

        /** Restart the service to pick up new channel config (e.g. after QR scan). */
        fun restart(context: Context) {
            context.stopService(Intent(context, RemoteImControlService::class.java))
            // Small delay to allow cleanup, then restart
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                start(context)
            }, 500)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var channelManager: ImChannelManager
    private lateinit var agentBridge: ImAgentBridge
    private lateinit var router: ImSessionRouter
    private lateinit var config: ConfigRepository
    private lateinit var stringProvider: AndroidImStringProvider

    private var agentService: AgentService? = null
    private var agentBound = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var lastNetworkHandle: Long? = null
    private val agentConnection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName?, binder: IBinder?) {
            agentService = (binder as? AgentService.AgentBinder)?.getService()
            agentService?.let { svc ->
                agentBridge.bind(svc)
                Log.i(TAG, "Bound to AgentService")
            }
        }

        override fun onServiceDisconnected(name: android.content.ComponentName?) {
            agentBridge.unbind()
            agentService = null
        }
    }

    override fun onCreate() {
        super.onCreate()
        config = ConfigRepository(this)

        if (!config.imRemoteEnabled) {
            Log.i(TAG, "Remote IM disabled, stopping")
            stopSelf()
            return
        }

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        channelManager = ImChannelManager()
        stringProvider = AndroidImStringProvider(this)
        agentBridge = ImAgentBridge(channelManager, config, stringProvider)
        val pairingManager = App.imPairingManager ?: ImPairingManager(config).also {
            App.imPairingManager = it
        }
        Log.i(
            TAG,
            "Remote IM service using ImPairingManager instance=" +
                "${System.identityHashCode(pairingManager)}"
        )
        router = ImSessionRouter(
            agentBridge,
            channelManager,
            config,
            pairingManager,
            stringProvider,
            helpProvider = { buildImHelpText() },
            acpChannelRunner = { channelId, chatId, prompt -> runDirectAcp(channelId, chatId, prompt) },
        )
        channelManager.setRouter(router)
        App.imPairingManager = pairingManager

        // Register channels
        scope.launch {
            if (config.telegramBotToken.isNotBlank() && config.isImChannelEnabled("telegram")) {
                channelManager.register(TelegramChannel(config))
            }
            if (config.feishuAppId.isNotBlank() && config.feishuAppSecret.isNotBlank() &&
                config.isImChannelEnabled("feishu")
            ) {
                channelManager.register(FeishuChannel(config))
            }
            if (config.qqAppId.isNotBlank() && config.qqAppSecret.isNotBlank() &&
                config.isImChannelEnabled("qq")
            ) {
                channelManager.register(QqChannel(config))
            }
            if (config.dingtalkClientId.isNotBlank() && config.dingtalkClientSecret.isNotBlank() &&
                config.isImChannelEnabled("dingtalk")
            ) {
                channelManager.register(DingTalkChannel(config))
            }
            channelManager.startAll()
        }

        // Bind to AgentService
        agentBound = bindService(
            Intent(this, AgentService::class.java),
            agentConnection,
            Context.BIND_AUTO_CREATE
        )

        registerNetworkObserver()

        // Expose for TestShellService
        App.imChannelManager = channelManager
        App.imPairingManager = pairingManager
    }

    override fun onDestroy() {
        unregisterNetworkObserver()
        if (::channelManager.isInitialized) {
            val mgr = channelManager
            scope.launch {
                try {
                    mgr.stopAll()
                } finally {
                    scope.cancel()
                }
            }
        } else {
            scope.cancel()
        }
        if (agentBound) {
            agentBound = false
            runCatching { unbindService(agentConnection) }
        }
        if (::channelManager.isInitialized && App.imChannelManager === channelManager) {
            App.imChannelManager = null
        }
        // Keep App.imPairingManager alive: in-memory pairing codes must survive
        // foreground-service restarts (e.g. after credentials change), otherwise
        // the Settings UI and the router end up using different instances.
        super.onDestroy()
    }

    private fun registerNetworkObserver() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val handle = network.networkHandle
                val prev = lastNetworkHandle
                lastNetworkHandle = handle
                if (prev != null && prev != handle && ::channelManager.isInitialized) {
                    Log.i(TAG, "Default network switched ($prev -> $handle); refreshing IM channels")
                    channelManager.notifyNetworkChanged()
                }
            }

            override fun onLost(network: Network) {
                if (lastNetworkHandle == network.networkHandle) {
                    // Mark lost so the next onAvailable triggers a clean reconnect even if
                    // Android reuses or restores the same network type.
                    lastNetworkHandle = -1L
                }
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }.onFailure { e ->
            Log.w(TAG, "Failed to register default network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkObserver() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private suspend fun runDirectAcp(channelId: String, chatId: String, prompt: String): String {
        val server = AcpServerRepository(this).getActiveOrFirst()
            ?: return getString(R.string.acp_no_server_configured)
        val intervalMs = config.imProgressIntervalSeconds.coerceAtLeast(1) * 1000L
        val reporter = ImAcpProgressReporter(
            serverName = server.name,
            channelId = channelId,
            intervalMs = intervalMs,
            sendText = { text -> channelManager.sendText(channelId, chatId, text) },
            sendTyping = { channelManager.sendTyping(channelId, chatId) },
        )
        return withContext(Dispatchers.IO) {
            reporter.start(this)
            try {
                AcpClient().runTask(server, prompt) { progress ->
                    reporter.onProgress(progress)
                }.summary
            } finally {
                withContext(NonCancellable) {
                    reporter.stop()
                }
            }
        }
    }

    private suspend fun buildImHelpText(): String {
        val skills = runCatching {
            withContext(Dispatchers.IO) { SkillRepository(this@RemoteImControlService).getEnabled() }
        }.getOrDefault(emptyList())

        val builtIn = listOf(
            SlashCommands.HelpEntry("/help", getString(R.string.input_tool_help_desc)),
            SlashCommands.HelpEntry("/acp <prompt>", getString(R.string.input_tool_acp_desc)),
            SlashCommands.HelpEntry("/status", getString(R.string.input_tool_status_desc)),
            SlashCommands.HelpEntry("/stop", getString(R.string.input_tool_stop_desc)),
            SlashCommands.HelpEntry("/new", getString(R.string.input_tool_new_chat_desc)),
            SlashCommands.HelpEntry("/unpair", getString(R.string.im_cmd_unpair_desc)),
        )
        val skillEntries = skills.sortedBy { it.name.lowercase(java.util.Locale.ROOT) }.map { skill ->
            val desc = buildString {
                if (!skill.name.equals(skill.id, ignoreCase = true)) append(skill.name)
                if (skill.description.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(skill.description.trim())
                }
                if (isEmpty()) append(getString(R.string.input_tool_skill_fallback))
            }
            SlashCommands.HelpEntry("/${skill.id}", desc)
        }
        return SlashCommands.formatHelp(
            builtInTitle = getString(R.string.slash_help_builtin_title),
            builtInCommands = builtIn,
            skillsTitle = getString(R.string.slash_help_skills_title),
            skillCommands = skillEntries,
            noSkillsText = getString(R.string.slash_help_no_skills),
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Remote IM Control",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "IM remote control channel"
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AIPhone Remote Control")
            .setContentText("IM channel running")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
    }
}
