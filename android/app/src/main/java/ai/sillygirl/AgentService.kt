package ai.sillygirl

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.graphics.Bitmap
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import ai.sillygirl.action.ActionExecutor
import ai.sillygirl.action.AppLauncher
import ai.sillygirl.accessibility.VdAccessibilityService
import ai.sillygirl.backend.BackendDetector
import ai.sillygirl.backend.ConnectionState
import ai.sillygirl.backend.DetectionResult
import ai.sillygirl.backend.PrivilegeBackend
import ai.sillygirl.backend.RemoteBackend
import ai.sillygirl.backend.SetupStateDetector
import ai.sillygirl.backend.SystemBackend
import ai.sillygirl.browser.WebViewBrowser
import ai.sillygirl.mcp.BrowserMcpServer
import ai.sillygirl.mcp.McpServerStore
import ai.sillygirl.capture.ImageUtil
import ai.sillygirl.capture.ScreenCapture
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.soul.SoulStore
import ai.sillygirl.storage.ConversationMediaStore
import ai.sillygirl.storage.SavedStepScreenshot
import ai.sillygirl.config.PermissionMode
import ai.sillygirl.config.ReasoningEffort
import ai.sillygirl.db.AppDatabase
import ai.sillygirl.db.ChatHistoryRepository
import ai.sillygirl.db.ChatMessageEntity
import ai.sillygirl.db.ConversationEntity
import ai.sillygirl.db.GlobalMemoryRepository
import ai.sillygirl.db.SkillRepository
import ai.sillygirl.display.TaskDisplayGuard
import ai.sillygirl.display.TaskSnapshot
import ai.sillygirl.display.VirtualDisplayManager
import ai.sillygirl.display.VirtualDisplaySize
import ai.sillygirl.engine.ActionRepeatGuard
import ai.sillygirl.engine.AgentEngine
import ai.sillygirl.engine.AgentState
import ai.sillygirl.engine.AutoMemoryExtractor
import ai.sillygirl.engine.AutoRestartPolicy
import ai.sillygirl.engine.HandoffUiState
import ai.sillygirl.engine.HandoffVisualDetector
import ai.sillygirl.engine.ScreenFingerprint
import ai.sillygirl.engine.StepResult
import ai.sillygirl.engine.metrics.ConversationMetrics
import ai.sillygirl.engine.metrics.ConversationMetricsStore
import ai.sillygirl.input.InputInjector
import ai.sillygirl.llm.LLMClientFactory
import ai.sillygirl.llm.LLMClientInterface
import ai.sillygirl.llm.TextCompletionClient
import ai.sillygirl.overlay.OverlayStatePolicy
import ai.sillygirl.schedule.ScheduleManager
import ai.sillygirl.ui.MessageType
import ai.sillygirl.ui.ToolCallPayload
import ai.sillygirl.webremote.LanAddress
import ai.sillygirl.webremote.WebAppEntry
import ai.sillygirl.webremote.WebCapturedFrame
import ai.sillygirl.webremote.WebDisplayInfo
import ai.sillygirl.webremote.FrpClientManager
import ai.sillygirl.webremote.FrpConfig
import ai.sillygirl.webremote.H264StreamEncoder
import ai.sillygirl.webremote.WebRemoteBridge
import ai.sillygirl.webremote.WebRemoteServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Foreground service that hosts the AgentEngine.
 * Manages display state transitions (CHAT/VIEW/TAKEOVER) via task reparenting.
 */
class AgentService : Service() {

    companion object {
        private const val TAG = "AgentService"
        private const val CHANNEL_ID = "sillygirl_agent"
        private const val CHANNEL_ASK = "sillygirl_ask_user"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_ASK_ID = 1002
        private const val NOTIFICATION_COMPLETED_ID = 1003
        private const val NOTIFICATION_NOTIFY_USER_BASE_ID = 1100
        private const val HANDOFF_TIMEOUT_MS = 30_000L
        private const val HANDOFF_COUNTDOWN_SECONDS = 10
        private const val HANDOFF_SAMPLE_INTERVAL_MS = 1_000L
        /** Delay before an interrupted run is started again. */
        private const val AUTO_RESTART_DELAY_MS = 1_500L
        const val EXTRA_FOCUS_ASK = "focus_ask_user"
        const val EXTRA_SHOW_HANDOFF = "show_handoff"

        /** Start the browser-accessible virtual desktop without starting an agent. */
        const val ACTION_START_WEB_REMOTE = "ai.sillygirl.START_WEB_REMOTE"
        const val ACTION_STOP_WEB_REMOTE = "ai.sillygirl.STOP_WEB_REMOTE"
        const val ACTION_RESTART_WEB_REMOTE = "ai.sillygirl.RESTART_WEB_REMOTE"

        private const val INJECT_MODE_ASYNC = 0
        private const val INJECT_MODE_WAIT_FOR_FINISH = 2

        private val WEB_KEY_MAP = mapOf(
            "back" to KeyEvent.KEYCODE_BACK,
            "home" to KeyEvent.KEYCODE_HOME,
            "recent" to KeyEvent.KEYCODE_APP_SWITCH,
            "recents" to KeyEvent.KEYCODE_APP_SWITCH,
            "power" to KeyEvent.KEYCODE_POWER,
            "enter" to KeyEvent.KEYCODE_ENTER,
            "del" to KeyEvent.KEYCODE_DEL,
            "forward_del" to KeyEvent.KEYCODE_FORWARD_DEL,
            "tab" to KeyEvent.KEYCODE_TAB,
            "escape" to KeyEvent.KEYCODE_ESCAPE,
            "up" to KeyEvent.KEYCODE_DPAD_UP,
            "down" to KeyEvent.KEYCODE_DPAD_DOWN,
            "left" to KeyEvent.KEYCODE_DPAD_LEFT,
            "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "move_home" to KeyEvent.KEYCODE_MOVE_HOME,
            "move_end" to KeyEvent.KEYCODE_MOVE_END,
            "page_up" to KeyEvent.KEYCODE_PAGE_UP,
            "page_down" to KeyEvent.KEYCODE_PAGE_DOWN,
            "vol_up" to KeyEvent.KEYCODE_VOLUME_UP,
            "vol_down" to KeyEvent.KEYCODE_VOLUME_DOWN,
            "mute" to KeyEvent.KEYCODE_VOLUME_MUTE,
        )

        private val WEB_CTRL_KEY_MAP = mapOf(
            "a" to KeyEvent.KEYCODE_A,
            "c" to KeyEvent.KEYCODE_C,
            "x" to KeyEvent.KEYCODE_X,
            "v" to KeyEvent.KEYCODE_V,
            "z" to KeyEvent.KEYCODE_Z,
            "y" to KeyEvent.KEYCODE_Y,
        )
    }

    // ── Display state management ────────────────────────────────────────

    enum class DisplayState { CHAT, VIEW, TAKEOVER }

    var displayState = DisplayState.CHAT
        private set

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var engine: AgentEngine? = null

    /**
     * Multi-subscriber flow that emits whenever the active AgentEngine changes
     * (or is cleared). Replaces the previous single-listener `onEngineCreated`
     * var, which silently overwrote prior listeners when both
     * `OverlayService` and `ControlPanelActivity` registered against it.
     */
    private val _engineFlow = MutableStateFlow<AgentEngine?>(null)
    val engineFlow: StateFlow<AgentEngine?> = _engineFlow.asStateFlow()
    private val _handoffUiState = MutableStateFlow<HandoffUiState>(HandoffUiState.Idle)
    val handoffUiState: StateFlow<HandoffUiState> = _handoffUiState.asStateFlow()
    private val _stepScreenshotFlow = MutableSharedFlow<SavedStepScreenshot>(extraBufferCapacity = 8)
    /** Step screenshots persisted for the in-app transcript (live row insertion). */
    val stepScreenshotFlow: SharedFlow<SavedStepScreenshot> = _stepScreenshotFlow.asSharedFlow()
    @Volatile
    private var virtualDisplayManager: VirtualDisplayManager? = null
    private var taskDisplayGuard: TaskDisplayGuard? = null
    private var taskRescueInProgress = false
    private var agentWakeLock: PowerManager.WakeLock? = null
    private lateinit var config: ConfigRepository
    private lateinit var historyRepo: ChatHistoryRepository
    private lateinit var memoryRepo: GlobalMemoryRepository
    private lateinit var skillRepo: SkillRepository
    private lateinit var browserUseManager: WebViewBrowser
    private lateinit var mcpServerStore: McpServerStore
    private lateinit var browserMcpServer: BrowserMcpServer
    var currentConversationId: Long? = null
        private set
    @Volatile
    var currentTaskSource: String = ConversationEntity.SOURCE_LOCAL
        private set
    var currentInstruction: String = ""
        private set

    /**
     * Temporary per-conversation reasoning override chosen from the home
     * composer. Null follows [ConfigRepository.reasoningEffort]. Kept in the
     * service (not persisted) so it survives activity recreation but not a new
     * conversation.
     */
    @Volatile
    var conversationReasoningEffort: ReasoningEffort? = null
        private set

    /** Reasoning effort currently in force for agent model calls. */
    fun effectiveReasoningEffort(): ReasoningEffort =
        conversationReasoningEffort ?: config.reasoningEffort

    /** Null restores the global setting for the current conversation. */
    fun setConversationReasoningEffort(effort: ReasoningEffort?) {
        conversationReasoningEffort = effort
    }

    /**
     * Temporary per-conversation permission override chosen from the home
     * composer. Null follows [ConfigRepository.permissionMode]. Kept in the
     * service so it survives activity recreation but not a new conversation.
     */
    @Volatile
    var conversationPermissionMode: PermissionMode? = null
        private set

    /** Permission mode currently in force for agent actions. */
    fun effectivePermissionMode(): PermissionMode =
        conversationPermissionMode ?: config.permissionMode

    /** Null restores the global setting for the current conversation. */
    fun setConversationPermissionMode(mode: PermissionMode?) {
        conversationPermissionMode = mode
    }

    /**
     * Per-run overrides supplied by a non-UI caller (the IM remote bridge).
     * They apply to the engine created by [startAgent] without touching the
     * local composer's temporary conversation settings.
     */
    @Volatile
    private var runReasoningEffort: ReasoningEffort? = null
    @Volatile
    private var runPermissionMode: PermissionMode? = null

    /** Bumped for every user-initiated run so stale restart jobs can abort. */
    @Volatile
    private var runGeneration = 0
    /** How many automatic restarts the current task has already spent. */
    @Volatile
    private var autoRestartAttempts = 0
    private var autoRestartJob: Job? = null
    /** Re-attach the original attachment when the same run is restarted. */
    @Volatile
    private var currentImageBase64: String? = null

    private fun engineReasoningEffort(): ReasoningEffort =
        runReasoningEffort ?: effectiveReasoningEffort()

    private fun enginePermissionMode(): PermissionMode =
        runPermissionMode ?: effectivePermissionMode()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val backendDeferred = CompletableDeferred<PrivilegeBackend>()
    @Volatile
    private var backend: PrivilegeBackend? = null

    // ── Web remote desktop ──────────────────────────────────────────────

    private var webRemoteServer: WebRemoteServer? = null
    private val proxyToolExecutor by lazy {
        ai.sillygirl.proxy.ProxyToolExecutor(
            ai.sillygirl.proxy.AndroidProxyControlBackend(applicationContext)
        )
    }
    private val frpClientManager by lazy { FrpClientManager(applicationContext) }
    @Volatile
    private var webRemoteStartError: String? = null
    private val webControlLock = Any()
    private var webControlSessions = 0
    private var webPausedEngine: AgentEngine? = null
    @Volatile private var lastWebDownX = -1f
    @Volatile private var lastWebDownY = -1f
    @Volatile private var lastWebTapX = -1f
    @Volatile private var lastWebTapY = -1f
    @Volatile private var lastWebTapDisplayId = -1
    @Volatile private var isScreenInteractive = true
    private var screenStateReceiverRegistered = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> isScreenInteractive = true
                Intent.ACTION_SCREEN_OFF -> isScreenInteractive = false
            }
        }
    }

    private fun queryScreenInteractive(): Boolean {
        return runCatching {
            getSystemService(PowerManager::class.java)?.isInteractive
        }.getOrNull() ?: true
    }

    /**
     * True when the current virtual display was created on demand for the web
     * remote rather than for an agent run. Disabling the web remote tears it
     * down again so idle phones do not keep a background display alive.
     */
    @Volatile
    private var webCreatedDisplay = false
    @Volatile
    private var webDisplayOrientationSwapped = false
    private val webDisplayLock = Any()
    private var webDisplayJob: Job? = null

    /**
     * Bridge used by [WebRemoteServer]. Frames and input are read/injected on
     * the server's background threads, so all state accessed here is volatile
     * or copied into locals first.
     */
    private val webRemoteBridge = object : WebRemoteBridge {
        override fun displayInfo(): WebDisplayInfo {
            val vdm = virtualDisplayManager
            val displayId = vdm?.displayId ?: -1
            return WebDisplayInfo(
                displayId = displayId,
                width = vdm?.width ?: 0,
                height = vdm?.height ?: 0,
                agentState = agentStateName(),
                displayState = displayState.name,
                maxFps = resolveWebRemoteMaxFps(vdm, displayId),
                screenOn = isScreenInteractive,
            )
        }

        override fun currentFrameGeneration(): Long? {
            val vdm = virtualDisplayManager ?: return null
            return if (vdm.hasLocalDisplay && !vdm.isUsingExternalSurface) {
                vdm.currentFrameGeneration()
            } else {
                null
            }
        }

        override fun waitForNextFrame(lastGeneration: Long, timeoutMs: Long): Long? {
            val vdm = virtualDisplayManager ?: return null
            return if (vdm.hasLocalDisplay && !vdm.isUsingExternalSurface) {
                vdm.waitForNextFrame(lastGeneration, timeoutMs)
            } else {
                null
            }
        }

        override fun supportsH264(): Boolean {
            val vdm = virtualDisplayManager ?: return false
            return vdm.hasLocalDisplay && !vdm.isUsingExternalSurface
        }

        override fun renderLatestFrameForH264(encoder: H264StreamEncoder): Long? {
            val vdm = virtualDisplayManager ?: return null
            if (!vdm.hasLocalDisplay || vdm.isUsingExternalSurface) return null
            return vdm.renderLatestFrameTo { bitmap -> encoder.encodeBitmap(bitmap) }
        }

        override fun captureFrame(maxWidth: Int, quality: Int): WebCapturedFrame? {
            val vdm = virtualDisplayManager ?: return null
            val displayId = vdm.displayId
            if (displayId < 0) return null

            if (vdm.hasLocalDisplay && !vdm.isUsingExternalSurface) {
                val encoded = vdm.encodeLatestFrameJpeg(maxWidth, quality)
                if (encoded != null) {
                    return WebCapturedFrame(encoded.first, encoded.second)
                }
            }

            val bytes = backend?.captureScreen(displayId, maxWidth, quality) ?: return null
            return WebCapturedFrame(bytes, null)
        }

        override fun injectTouch(action: Int, x: Float, y: Float, downTime: Long): Boolean {
            val vdm = virtualDisplayManager ?: return false
            val b = backend ?: return false
            val displayId = vdm.displayId
            if (displayId < 0) return false
            val effectiveDownTime = if (downTime > 0L) downTime else SystemClock.uptimeMillis()
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    lastWebDownX = x
                    lastWebDownY = y
                }
                MotionEvent.ACTION_UP -> {
                    val dx = x - lastWebDownX
                    val dy = y - lastWebDownY
                    if (lastWebDownX >= 0f && lastWebDownY >= 0f && dx * dx + dy * dy <= 40f * 40f) {
                        lastWebTapX = x
                        lastWebTapY = y
                        lastWebTapDisplayId = displayId
                    }
                }
            }
            return try {
                val event = MotionEvent.obtain(
                    effectiveDownTime,
                    SystemClock.uptimeMillis(),
                    action,
                    x,
                    y,
                    0
                )
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                val injected = b.injectInputEvent(event, displayId, INJECT_MODE_ASYNC)
                event.recycle()
                injected
            } catch (e: Exception) {
                Log.w(TAG, "Web touch injection failed: ${e.message}")
                false
            }
        }

        override fun injectKey(name: String): Boolean {
            val b = backend ?: return false
            val vdm = virtualDisplayManager
            val displayId = vdm?.displayId ?: -1
            val normalized = name.lowercase()
            if (normalized == "home" && displayId >= 0 && launchConfiguredDefaultApp(displayId, b)) {
                return true
            }
            val isCtrlCombo = normalized.startsWith("ctrl+")
            val keyCode = if (isCtrlCombo) {
                WEB_CTRL_KEY_MAP[normalized.removePrefix("ctrl+")]
            } else {
                WEB_KEY_MAP[normalized]
            } ?: return false
            val metaState = if (isCtrlCombo) {
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
            } else {
                0
            }
            val targetDisplayId = when {
                displayId >= 0 -> displayId
                normalized == "power" -> Display.DEFAULT_DISPLAY
                else -> return false
            }
            return try {
                b.injectKeyEvent(
                    KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
                    targetDisplayId, INJECT_MODE_WAIT_FOR_FINISH
                )
                b.injectKeyEvent(
                    KeyEvent.ACTION_UP, keyCode, 0, metaState,
                    targetDisplayId, INJECT_MODE_WAIT_FOR_FINISH
                )
                true
            } catch (e: Exception) {
                Log.w(TAG, "Web key injection failed: ${e.message}")
                false
            }
        }

        override suspend fun injectText(text: String): Boolean {
            val vdm = virtualDisplayManager ?: return false
            val b = backend ?: return false
            val displayId = vdm.displayId
            if (displayId < 0) return false
            return try {
                InputInjector(
                    this@AgentService,
                    displayId,
                    Point(vdm.width, vdm.height),
                    b
                ).typeText(text)
            } catch (e: Exception) {
                Log.w(TAG, "Web text injection failed: ${e.message}")
                false
            }
        }

        override suspend fun showSystemKeyboard(): Pair<Boolean, String> {
            val vdm = virtualDisplayManager ?: return false to "虚拟桌面未创建"
            val b = backend ?: return false to "后端未就绪"
            val displayId = vdm.displayId
            if (displayId < 0) return false to "虚拟桌面未创建"

            // Ensure Android renders the IME inside the virtual display itself
            // (DISPLAY_IME_POLICY_LOCAL = 0) instead of on the physical screen.
            runCatching { b.setDisplayImePolicy(displayId, 0) }

            val a11y = VdAccessibilityService.instance
            if (a11y != null) {
                val target = VdAccessibilityService.prepareAndFindEditableTarget(
                    displayId = displayId,
                    displayWidth = vdm.width,
                    displayHeight = vdm.height,
                )
                if (target.imeAlreadyVisible) {
                    return true to "安卓系统键盘已显示"
                }
                if (target.targetX != null && target.targetY != null) {
                    val tapped = try {
                        InputInjector(
                            this@AgentService,
                            displayId,
                            Point(vdm.width, vdm.height),
                            b
                        ).tap(target.targetX, target.targetY)
                    } catch (e: Exception) {
                        Log.w(TAG, "Web showSystemKeyboard tap failed: ${e.message}")
                        false
                    }
                    return if (tapped) {
                        true to "已呼出安卓系统键盘"
                    } else {
                        false to "呼出安卓系统键盘失败"
                    }
                }
            }

            // Fallback when AccessibilityService is not enabled (or did not find an
            // editable node in a custom view / WebView): re-tap the last tapped point
            // on the virtual display after ensuring DISPLAY_IME_POLICY_LOCAL = 0.
            val tapX = lastWebTapX
            val tapY = lastWebTapY
            if (lastWebTapDisplayId == displayId && tapX >= 0f && tapY >= 0f) {
                delay(100)
                val tapped = try {
                    InputInjector(
                        this@AgentService,
                        displayId,
                        Point(vdm.width, vdm.height),
                        b
                    ).tap(tapX.toInt(), tapY.toInt())
                } catch (e: Exception) {
                    Log.w(TAG, "Web showSystemKeyboard fallback tap failed: ${e.message}")
                    false
                }
                return if (tapped) {
                    true to "已呼出安卓系统键盘"
                } else {
                    false to "呼出安卓系统键盘失败"
                }
            }

            return if (a11y != null) {
                false to "未检测到输入框，请先点击屏幕中的输入区域"
            } else {
                false to "请先点击屏幕中的输入框，再点调出安卓键盘"
            }
        }

        override fun setControlActive(active: Boolean) {
            var pauseAgent = false
            var resumeEngine: AgentEngine? = null
            synchronized(webControlLock) {
                if (active) {
                    webControlSessions++
                    val current = engine
                    if (webControlSessions == 1 && current?.state?.value is AgentState.Running) {
                        webPausedEngine = current
                        pauseAgent = true
                    }
                } else {
                    webControlSessions = (webControlSessions - 1).coerceAtLeast(0)
                    if (webControlSessions == 0 && webPausedEngine != null) {
                        resumeEngine = webPausedEngine
                        webPausedEngine = null
                    }
                }
            }
            if (active) {
                val displayId = virtualDisplayManager?.displayId ?: -1
                if (displayId >= 0) {
                    scope.launch(Dispatchers.IO) {
                        runCatching { backend?.setDisplayImePolicy(displayId, 0) }
                    }
                }
            }
            if (pauseAgent) {
                engine?.pause()
                updateNotification("Web takeover — agent paused")
                Log.i(TAG, "Web remote took control; agent paused")
            } else if (resumeEngine != null) {
                // Only resume the engine instance we paused; a new run started in
                // the meantime must not be un-paused by an old browser session.
                if (engine === resumeEngine) resumeEngine.resume()
                updateNotification("Agent resumed")
                Log.i(TAG, "Web remote released control; agent resumed")
            }
        }

        override fun onClientConnected() {
            ensureWebRemoteDisplay()
        }

        override fun destroyVirtualDisplay(): String? {
            if (isBusy()) {
                return getString(R.string.web_remote_destroy_vd_busy)
            }
            synchronized(webDisplayLock) {
                webDisplayJob?.cancel()
                webDisplayJob = null
                virtualDisplayManager?.destroy()
                virtualDisplayManager = null
                webCreatedDisplay = false
                webDisplayOrientationSwapped = false
            }
            Log.i(TAG, "Virtual display destroyed via web remote")
            return null
        }

        override suspend fun listLaunchableApps(): Pair<String?, List<WebAppEntry>> =
            withContext(Dispatchers.IO) {
                val vdm = virtualDisplayManager
                val topPkg = if (vdm != null && vdm.displayId >= 0) {
                    runCatching { vdm.getTopTaskPackageOnDisplay(vdm.displayId) }.getOrNull()
                } else {
                    null
                }
                val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = runCatching {
                    packageManager.queryIntentActivities(launcherIntent, 0)
                }.getOrDefault(emptyList())
                val seen = HashSet<String>()
                val entries = ArrayList<WebAppEntry>(resolved.size)
                for (ri in resolved) {
                    val pkg = ri.activityInfo?.packageName ?: continue
                    if (pkg == this@AgentService.packageName || !seen.add(pkg)) continue
                    val label = runCatching {
                        ri.loadLabel(packageManager)?.toString()?.trim()
                    }.getOrNull().orEmpty().ifBlank { pkg }
                    val isSystem = ((ri.activityInfo?.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
                    entries.add(
                        WebAppEntry(
                            packageName = pkg,
                            label = label,
                            isTop = pkg == topPkg,
                            isSystem = isSystem,
                        )
                    )
                }
                entries.sortWith(
                    compareByDescending<WebAppEntry> { it.isTop }
                        .thenBy { it.isSystem }
                        .thenBy { it.label.lowercase() }
                )
                topPkg to entries
            }

        override suspend fun launchAppOnDisplay(packageName: String): Pair<Boolean, String> =
            withContext(Dispatchers.IO) {
                val pkg = packageName.trim()
                if (pkg.isEmpty()) return@withContext false to "包名无效"
                val b = backend ?: runCatching { backendDeferred.await() }.getOrNull()
                    ?: return@withContext false to "后端未就绪"
                if (virtualDisplayManager?.isCreated != true) {
                    synchronized(webDisplayLock) {
                        createStandbyVirtualDisplay(b)
                    }
                }
                val displayId = virtualDisplayManager?.displayId ?: -1
                if (displayId < 0) return@withContext false to "虚拟桌面未创建"
                val result = AppLauncher(this@AgentService, displayId, b).launchPackage(pkg)
                if (result.packageName != null) {
                    true to "已打开 ${resolveAppLabel(pkg)}"
                } else {
                    false to "打开失败：${result.description}"
                }
            }

        override suspend fun stopOrRestartCurrentApp(restart: Boolean): Pair<Boolean, String> =
            withContext(Dispatchers.IO) {
                val b = backend ?: return@withContext false to "后端未就绪"
                val vdm = virtualDisplayManager ?: return@withContext false to "虚拟桌面未创建"
                val displayId = vdm.displayId
                if (displayId < 0) return@withContext false to "虚拟桌面未创建"
                val topPkg = runCatching { vdm.getTopTaskPackageOnDisplay(displayId) }.getOrNull()
                if (topPkg.isNullOrBlank() || isHomePackage(topPkg)) {
                    return@withContext false to "当前虚拟屏没有运行中的应用"
                }
                if (topPkg == this@AgentService.packageName) {
                    return@withContext false to "不能停止傻妞自身"
                }
                val label = resolveAppLabel(topPkg)
                val stopped = b.forceStopPackage(topPkg)
                if (!stopped) {
                    return@withContext false to "停止 $label 失败"
                }
                if (restart) {
                    delay(300)
                    val result = AppLauncher(this@AgentService, displayId, b).launchPackage(topPkg)
                    if (result.packageName != null) {
                        true to "已重启 $label"
                    } else {
                        false to "已停止 $label，但重新启动失败"
                    }
                } else {
                    true to "已强制停止 $label"
                }
            }

        override suspend fun getClipboardText(): Pair<Boolean, String> =
            withContext(Dispatchers.Main) {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        ?: return@withContext false to ""
                    val clip = cm.primaryClip
                    val text = if (clip != null && clip.itemCount > 0) {
                        clip.getItemAt(0)?.coerceToText(this@AgentService)?.toString().orEmpty()
                    } else {
                        ""
                    }
                    true to text
                } catch (e: Exception) {
                    Log.w(TAG, "Web getClipboardText failed: ${e.message}")
                    false to ""
                }
            }

        override suspend fun setClipboardText(text: String, paste: Boolean): Pair<Boolean, String> {
            val written = withContext(Dispatchers.Main) {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        ?: return@withContext false
                    cm.setPrimaryClip(ClipData.newPlainText("webremote", text))
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "Web setClipboardText failed: ${e.message}")
                    false
                }
            }
            if (!written) return false to "写入手机剪贴板失败"
            if (!paste) return true to "已写入手机剪贴板"
            delay(120)
            val pasted = withContext(Dispatchers.IO) { injectKey("ctrl+v") }
            return if (pasted) {
                true to "已写入剪贴板并粘贴"
            } else {
                true to "已写入剪贴板（粘贴未生效）"
            }
        }

        override suspend fun rotateVirtualDisplay(): Pair<Boolean, String> =
            withContext(Dispatchers.IO) {
                if (isBusy()) {
                    return@withContext false to getString(R.string.web_remote_destroy_vd_busy)
                }
                val b = backend ?: runCatching { backendDeferred.await() }.getOrNull()
                    ?: return@withContext false to "后端未就绪"
                val prevPkg = virtualDisplayManager?.let { vdm ->
                    val id = vdm.displayId
                    if (id >= 0) runCatching { vdm.getTopTaskPackageOnDisplay(id) }.getOrNull() else null
                }?.takeIf { it.isNotBlank() && !isHomePackage(it) && it != this@AgentService.packageName }

                val created = synchronized(webDisplayLock) {
                    webDisplayJob?.cancel()
                    webDisplayJob = null
                    virtualDisplayManager?.destroy()
                    virtualDisplayManager = null
                    webCreatedDisplay = false
                    webDisplayOrientationSwapped = !webDisplayOrientationSwapped
                    val ok = createStandbyVirtualDisplay(b)
                    if (!ok) {
                        webDisplayOrientationSwapped = !webDisplayOrientationSwapped
                        createStandbyVirtualDisplay(b)
                    }
                    ok
                }
                if (!created) return@withContext false to "切换横竖屏失败"

                val newVdm = virtualDisplayManager
                val newDisplayId = newVdm?.displayId ?: -1
                if (prevPkg != null && newDisplayId >= 0) {
                    runCatching {
                        AppLauncher(this@AgentService, newDisplayId, b).launchPackage(prevPkg)
                    }
                }
                val isLandscape = (newVdm?.width ?: 0) > (newVdm?.height ?: 0)
                true to if (isLandscape) "已切换为横屏" else "已切换为竖屏"
            }

        override suspend fun recreateVirtualDisplay(): Pair<Boolean, String> =
            withContext(Dispatchers.IO) {
                if (isBusy()) {
                    return@withContext false to getString(R.string.web_remote_destroy_vd_busy)
                }
                val b = backend ?: runCatching { backendDeferred.await() }.getOrNull()
                    ?: return@withContext false to "后端未就绪"
                val created = synchronized(webDisplayLock) {
                    webDisplayJob?.cancel()
                    webDisplayJob = null
                    virtualDisplayManager?.destroy()
                    virtualDisplayManager = null
                    webCreatedDisplay = false
                    webDisplayOrientationSwapped = false
                    createStandbyVirtualDisplay(b)
                }
                if (created) {
                    true to "已重置虚拟桌面"
                } else {
                    false to "重置虚拟桌面失败"
                }
            }

        override fun onTooManyFailedAuthAttempts(attempts: Int, remoteAddress: String?) {
            if (::config.isInitialized) {
                config.webRemoteEnabled = false
            }
            stopWebRemote()
            val errorMsg = getString(R.string.web_remote_auth_lockout_error, attempts)
            webRemoteStartError = errorMsg
            val body = if (!remoteAddress.isNullOrBlank()) {
                getString(R.string.web_remote_auth_lockout_body_with_ip, attempts, remoteAddress)
            } else {
                getString(R.string.web_remote_auth_lockout_body, attempts)
            }
            runCatching {
                postAgentUserNotification(
                    title = getString(R.string.web_remote_auth_lockout_title),
                    body = body,
                    highPriority = true,
                )
            }
        }
    }

    private fun resolveWebRemoteMaxFps(vdm: VirtualDisplayManager?, displayId: Int): Int {
        if (vdm != null && (!vdm.hasLocalDisplay || vdm.isUsingExternalSurface)) {
            return 60
        }
        val dm = getSystemService(DisplayManager::class.java) ?: return 60
        val display = (if (displayId >= 0) dm.getDisplay(displayId) else null)
            ?: dm.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return 60
        val maxHz = display.supportedModes?.maxOfOrNull { it.refreshRate } ?: display.refreshRate
        return if (maxHz >= 119f) 120 else 60
    }

    private fun agentStateName(): String = when (engine?.state?.value) {
        is AgentState.Running -> "running"
        is AgentState.Paused -> "paused"
        is AgentState.WaitingForUser -> "waiting"
        is AgentState.WaitingForHandoff -> "handoff"
        is AgentState.Error -> "error"
        else -> "idle"
    }

    /** The name of the currently active backend (e.g. "system", "shizuku", "adb-direct"), or null. */
    val activeBackendName: String?
        get() = backend?.capabilities?.name

    /** Disconnect the privilege backend. The user can reconnect later from the setup flow. */
    fun revokeBackend() {
        backend?.destroy()
        backend = null
        Log.i(TAG, "Backend revoked by user")
    }

    /** Update the backend after pairing/reconnection (called by AdbPairingService). */
    fun updateBackend(newBackend: PrivilegeBackend) {
        val previousBackend = backend
        backend = newBackend
        ScreenCapture.backend = newBackend
        observeConnectorState(newBackend)
        if (previousBackend !== newBackend) {
            previousBackend?.destroy()
        }
        Log.i(TAG, "Backend updated: ${newBackend.capabilities.name}")
    }
    private var stateObserverJob: Job? = null
    private var historyObserverJob: Job? = null
    private var metricsObserverJob: Job? = null
    private var autoMemoryJob: Job? = null

    /**
     * Set while a user-initiated stop is unwinding the run, so the completion
     * observer does not kick off a memory-extraction call for an aborted task.
     */
    @Volatile
    private var suppressAutoMemory = false

    /** True while the ADB/debug simulation engine is active. */
    @Volatile
    private var debugEngineActive = false

    private var lastHistoryStatus: String? = null
    private var handoffObserverJob: Job? = null
    private var handoffMonitorJob: Job? = null
    private var activeHandoffStep: Int? = null
    private var activeHandoffReason: String = ""
    private var disconnectTimestamp: Long? = null
    private var disconnectObserverJob: Job? = null

    inner class AgentBinder : Binder() {
        fun getService(): AgentService = this@AgentService
    }

    private val binder = AgentBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        App.agentService = this
        isScreenInteractive = queryScreenInteractive()
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenStateReceiverRegistered = true
        }.onFailure { e ->
            Log.w(TAG, "Failed to register screen state receiver: ${e.message}")
        }
        config = ConfigRepository(this)
        // Auto-apply active profile to ensure config values match saved profile
        val activeProfile = config.activeProfileName
        if (activeProfile.isNotEmpty()) {
            val profileRepo = ai.sillygirl.config.ProfileRepository(config, this)
            profileRepo.switchTo(activeProfile)
        }
        historyRepo = ChatHistoryRepository(this)
        memoryRepo = GlobalMemoryRepository(this)
        skillRepo = SkillRepository(this)
        browserUseManager = WebViewBrowser(this)
        mcpServerStore = McpServerStore(this)
        browserMcpServer = BrowserMcpServer(browserUseManager)
        val browserEnabled = config.builtinBrowserEnabled
        mcpServerStore.setEnabled(McpServerStore.BUILTIN_BROWSER_NAME, browserEnabled)
        if (browserEnabled && browserMcpServer.start()) {
            mcpServerStore.syncBuiltinBrowser(
                browserMcpServer.endpointUrl(),
                browserMcpServer.authToken,
                browserMcpServer.toolNames()
            )
        }
        scope.launch {
            runCatching {
                skillRepo.setEnabledById(ai.sillygirl.db.BundledSkills.BROWSER_USE_ID, browserEnabled)
            }
        }
        createNotificationChannel()
        ensureAccessibilityServiceEnabled()
        // Mark stale "running" conversations as stopped — agent can't survive process restart
        scope.launch {
            historyRepo.markStaleRunningAsStopped()
        }
        // Detect privilege backend (async for Shizuku, instant for system app)
        scope.launch {
            when (val result = BackendDetector.detect(this@AgentService)) {
                is DetectionResult.Ready -> {
                    backend = result.backend
                    ScreenCapture.backend = result.backend
                    backendDeferred.complete(result.backend)
                    observeConnectorState(result.backend)
                    Log.i(TAG, "Backend ready: ${result.backend.capabilities.name}")
                }
                is DetectionResult.SetupRequired -> {
                    // Don't fall back to SystemBackend on standard flavor — it won't work
                    backendDeferred.complete(SystemBackend()) // unblock startAgent (will fail gracefully)
                    Log.w(TAG, "Backend setup required — user needs to complete setup wizard")
                }
                is DetectionResult.NoneAvailable -> {
                    backendDeferred.complete(SystemBackend()) // unblock startAgent
                    Log.w(TAG, "No backend available — wireless debugging not enabled?")
                }
            }
        }

        // Browser-accessible virtual desktop (noVNC-style) if enabled in Settings.
        if (config.webRemoteEnabled) {
            startWebRemote()
        }
        Log.i(TAG, "AgentService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("Silly Girl agent ready"))

        when (intent?.action) {
            ACTION_START_WEB_REMOTE -> {
                startWebRemote()
                return START_STICKY
            }
            ACTION_STOP_WEB_REMOTE -> {
                stopWebRemote()
                return START_STICKY
            }
            ACTION_RESTART_WEB_REMOTE -> {
                restartWebRemote()
                return START_STICKY
            }
        }

        if (intent?.action == "ai.sillygirl.START_SCHEDULED" ||
            intent?.action == "ai.sillygirl.START_NOTIFICATION_AGENT"
        ) {
            val instruction = intent.getStringExtra("instruction") ?: return START_STICKY
            val source = if (intent.action == "ai.sillygirl.START_NOTIFICATION_AGENT") {
                ConversationEntity.SOURCE_NOTIFICATION
            } else {
                ConversationEntity.SOURCE_SCHEDULED
            }
            Log.i(TAG, "Background task triggered (${intent.action}): $instruction")
            startAgent(instruction, source = source)
            return START_STICKY
        }

        // Support starting agent via intent extra (e.g. from adb)
        val instruction = intent?.getStringExtra("instruction")
        if (!instruction.isNullOrBlank()) {
            Log.i(TAG, "Starting agent from intent: $instruction")
            startAgent(instruction)
        }

        return START_STICKY
    }

    override fun onDestroy() {
        App.agentService = null
        if (screenStateReceiverRegistered) {
            runCatching { unregisterReceiver(screenStateReceiver) }
            screenStateReceiverRegistered = false
        }
        stopWebRemote()
        if (::browserMcpServer.isInitialized) {
            runCatching { browserMcpServer.stop() }
        }
        taskDisplayGuard?.stop()
        taskDisplayGuard = null
        handoffObserverJob?.cancel()
        handoffMonitorJob?.cancel()
        disconnectObserverJob?.cancel()
        autoMemoryJob?.cancel()
        autoMemoryJob = null
        releaseAgentWakeLock()
        engine?.destroy()
        engine = null
        _engineFlow.value = null
        runCatching { browserUseManager.destroy() }
        virtualDisplayManager?.destroy()
        virtualDisplayManager = null
        backend?.destroy()
        backend = null
        Log.i(TAG, "AgentService destroyed")
        super.onDestroy()
    }

    private fun observeConnectorState(b: PrivilegeBackend) {
        disconnectObserverJob?.cancel()
        if (b !is RemoteBackend) return

        disconnectObserverJob = scope.launch {
            b.connector.state.collect { state ->
                when (state) {
                    is ConnectionState.Disconnected -> {
                        val isEngineRunning = engine?.state?.value is AgentState.Running
                        if (isEngineRunning) {
                            Log.w(TAG, "Backend disconnected during active task, pausing")
                            engine?.pause()
                            disconnectTimestamp = System.currentTimeMillis()
                            updateNotification("⏸ Paused — reconnecting...")
                        } else {
                            Log.w(TAG, "Backend disconnected while idle")
                        }

                        // Shizuku is independent of wireless debugging. Only the direct
                        // ADB connector should use adb_wifi_enabled as a retry condition.
                        val wirelessOn = SetupStateDetector.isWirelessDebuggingEnabled(this@AgentService)
                        val canRetry = b.connector.name == "shizuku" || wirelessOn
                        if (canRetry) {
                            Log.i(TAG, "Attempting ${b.connector.name} backend reconnect...")
                            var reconnected = false
                            for (attempt in 1..5) {
                                delay(3000L * attempt)
                                if (retryBackendDetection()) {
                                    Log.i(TAG, "Auto-reconnect succeeded on attempt $attempt")
                                    reconnected = true
                                    break
                                }
                            }
                            if (!reconnected) {
                                Log.w(TAG, "Auto-reconnect failed after 5 attempts")
                                backend = null
                                ScreenCapture.backend = SystemBackend()
                            }
                        } else {
                            Log.i(TAG, "Wireless debugging is off for ADB backend, clearing backend")
                            backend = null
                            ScreenCapture.backend = SystemBackend()
                        }
                    }
                    is ConnectionState.Connected -> {
                        val wasDisconnected = disconnectTimestamp != null
                        val isEnginePaused = engine?.state?.value is AgentState.Paused
                        if (wasDisconnected && isEnginePaused) {
                            val elapsed = System.currentTimeMillis() - disconnectTimestamp!!
                            disconnectTimestamp = null

                            if (elapsed > 10_000) {
                                Log.i(TAG, "Long disconnect (${elapsed}ms), resuming with fresh state")
                            }
                            engine?.resume()
                            updateNotification("Running: ${currentInstruction.take(30)}...")
                            Log.i(TAG, "Backend reconnected after ${elapsed}ms, resumed agent")
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    private fun ensureAccessibilityServiceEnabled() {
        try {
            val componentName = "${packageName}/${packageName}.accessibility.VdAccessibilityService"
            val existing = android.provider.Settings.Secure.getString(
                contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            if (componentName in existing) return

            val updated = if (existing.isBlank()) componentName else "$existing:$componentName"
            android.provider.Settings.Secure.putString(
                contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated
            )
            android.provider.Settings.Secure.putInt(
                contentResolver, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 1
            )
            Log.i(TAG, "Auto-enabled VdAccessibilityService")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to auto-enable accessibility service (requires system app)", e)
        }
    }

    // ── Agent lifecycle ─────────────────────────────────────────────────

    /**
     * Create and start the agent with the given instruction.
     *
     * @param conversationId when non-null, append this run to an existing
     * conversation and seed the engine with its persisted history so the user
     * can continue where they left off.
     * @param imageBase64 optional base64 JPEG the user attached to the instruction.
     * @param reasoningEffortOverride per-run reasoning level (IM remote); null
     *   follows the local conversation/global setting.
     * @param permissionModeOverride per-run permission mode (IM remote); null
     *   follows the local conversation/global setting.
     * @param autoRestart internal: the service is retrying an interrupted run.
     *   The instruction is already in the conversation, so it is not appended
     *   again, and the restart budget is preserved.
     */
    fun startAgent(
        instruction: String,
        conversationId: Long? = null,
        imageBase64: String? = null,
        reasoningEffortOverride: ReasoningEffort? = null,
        permissionModeOverride: PermissionMode? = null,
        autoRestart: Boolean = false,
        source: String = ConversationEntity.SOURCE_LOCAL,
        onConversationResolved: ((Long) -> Unit)? = null,
    ) {
        if (!autoRestart) {
            // A user-initiated run gets a fresh restart budget and invalidates
            // any restart that may still be waiting.
            runGeneration++
            autoRestartAttempts = 0
            autoRestartJob?.cancel()
            autoRestartJob = null
        }
        runReasoningEffort = reasoningEffortOverride
        runPermissionMode = permissionModeOverride
        currentTaskSource = ConversationEntity.normalizeSource(source)
        currentImageBase64 = imageBase64
        // If in VIEW/TAKEOVER, return to CHAT first
        if (displayState != DisplayState.CHAT) {
            returnToChat()
        }

        lastHistoryStatus = null
        suppressAutoMemory = false
        debugEngineActive = false
        cancelCompletionNotification()
        // Create or re-create engine with current config
        engine?.destroy()
        stateObserverJob?.cancel()
        handoffObserverJob?.cancel()
        handoffMonitorJob?.cancel()
        taskDisplayGuard?.stop()
        taskDisplayGuard = null
        taskRescueInProgress = false
        activeHandoffStep = null
        _handoffUiState.value = HandoffUiState.Idle
        releaseAgentWakeLock()

        Log.i(TAG, "startAgent config: provider=${config.apiProvider} model=${config.model} baseUrl=${config.baseUrl} key=${config.apiKey.take(10)}...")
        val llmClient: LLMClientInterface = createLlmClient()

        // Await backend detection, then create VDM + engine in coroutine
        scope.launch {
            val b = backend ?: backendDeferred.await()

            // Always use VirtualDisplay — reuse existing when the configured
            // resolution still matches, otherwise recreate it.
            val desiredSize = resolveVirtualDisplaySize()
            var vdm = virtualDisplayManager
            var displayId: Int
            var displaySize: Point?

            if (vdm != null && vdm.isCreated &&
                vdm.width == desiredSize.width && vdm.height == desiredSize.height
            ) {
                displayId = vdm.displayId
                displaySize = Point(vdm.width, vdm.height)
                Log.i(TAG, "Reusing existing virtual display $displayId")
            } else {
                vdm?.destroy()
                vdm = VirtualDisplayManager(this@AgentService, b)
                val id = vdm.create(
                    width = desiredSize.width,
                    height = desiredSize.height,
                    dpi = desiredSize.dpi
                )
                if (id != -1) {
                    displayId = id
                    displaySize = Point(vdm.width, vdm.height)
                    virtualDisplayManager = vdm
                    Log.i(TAG, "Virtual display created: $id (${vdm.width}x${vdm.height})")
                } else {
                    Log.e(TAG, "Failed to create virtual display")
                    vdm.destroy()
                    virtualDisplayManager = null
                    updateNotification("Error: failed to create virtual display")
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(
                            this@AgentService,
                            "创建虚拟屏幕失败，请尝试在设置中重新连接后台权限",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                    return@launch
                }
            }

            // The agent now owns this display; disabling web remote must not
            // tear it down underneath a running or paused task.
            webCreatedDisplay = false
            acquireAgentWakeLock()

            val effectiveConversationId = if (conversationId != null && historyRepo.conversationExists(conversationId)) {
                conversationId
            } else {
                null
            }
            val priorTurns = if (effectiveConversationId != null) {
                buildInitialTurns(historyRepo.getMessages(effectiveConversationId))
            } else {
                emptyList()
            }
            val priorMetrics = if (effectiveConversationId != null) {
                historyRepo.getMetrics(effectiveConversationId) ?: ConversationMetrics()
            } else {
                ConversationMetrics()
            }

            val actionExecutor = ActionExecutor(
                this@AgentService,
                displayId,
                displaySize,
                onOpenAppSuccess = { launchedPkg ->
                    taskDisplayGuard?.trackLaunch(launchedPkg)
                    mainHandler.postDelayed({ refreshControlledTasksFromVd("open_app_success") }, 250)
                },
                backend = b,
                blacklistedPackages = config.blacklistedPackages
            )

            val newEngine = AgentEngine(
                llmClient,
                actionExecutor,
                config.maxSteps,
                vdm,
                config.debugMode,
                memoryRepo,
                skillRepo,
                viewTreeProvider = { displayId, w, h ->
                    VdAccessibilityService.captureViewTree(displayId, w, h)
                },
                viewTreeSnapshotProvider = { displayId, w, h ->
                    VdAccessibilityService.captureViewTreeSnapshot(displayId, w, h)
                },
                somAnnotationsEnabled = { config.somAnnotationsEnabled },
                shouldForwardScreenshot = {
                    config.imSendStepScreenshots || config.chatStepScreenshotsEnabled
                },
                annotateChatScreenshots = { config.imAnnotateStepScreenshots },
                blacklistedPackages = config.blacklistedPackages,
                subAgentConfig = config.subAgentConfig(),
                // Each child run gets its own client: child loops can run in
                // parallel, and a streaming request is not safe to share.
                llmClientFactory = { createLlmClient() },
                soulProvider = { SoulStore.load(this@AgentService) },
                onSaveRoutine = { name, icon, instr, schedType, schedTime, schedRepeat,
                                  schedInterval, schedLocation, schedOnEnter ->
                    scope.launch(Dispatchers.IO) {
                        val dao = AppDatabase.getInstance(this@AgentService).routineDao()
                        // A geofence is registered with the coordinates captured
                        // here; without them GeofenceManager refuses the routine.
                        val geoLocation = if (schedType == "geofence") {
                            lastKnownLocationForGeofence()
                        } else {
                            null
                        }
                        val routine = ai.sillygirl.db.RoutineEntity(
                            name = name,
                            icon = icon,
                            instruction = instr,
                            description = null,
                            category = "custom",
                            isPinned = false,
                            useCount = 0,
                            lastUsedAt = null,
                            createdAt = System.currentTimeMillis(),
                            sortOrder = 100,
                            scheduleEnabled = schedType != null,
                            triggerType = schedType,
                            scheduleHour = schedTime?.split(":")?.getOrNull(0)?.toIntOrNull(),
                            scheduleMinute = schedTime?.split(":")?.getOrNull(1)?.toIntOrNull(),
                            scheduleRepeatDays = when (schedRepeat) {
                                "daily", null -> null
                                "weekdays" -> "1,2,3,4,5"
                                else -> schedRepeat
                            },
                            intervalMinutes = schedInterval,
                            geoLatitude = geoLocation?.latitude,
                            geoLongitude = geoLocation?.longitude,
                            geoRadiusMeters = if (schedType == "geofence") 500f else null,
                            geoLocationName = schedLocation,
                            geoTriggerOnEnter = schedOnEnter
                        )
                        val id = dao.insertRoutine(routine).toInt()
                        if (schedType != null) {
                            if (schedType == "geofence" && geoLocation == null) {
                                Log.w(
                                    TAG,
                                    "Saved geofence routine '$name' (id=$id) without coordinates — " +
                                        "location permission or a last known fix is required"
                                )
                            }
                            ScheduleManager.register(this@AgentService, routine.copy(id = id))
                        }
                        Log.i(TAG, "Saved routine '$name' (id=$id, schedule=$schedType)")
                    }
                },
                initialTurns = priorTurns,
                userImages = listOfNotNull(imageBase64),
                contextCompressionEnabled = config.contextCompressionEnabled,
                browser = browserUseManager,
                initialMetrics = priorMetrics,
                permissionModeProvider = { enginePermissionMode() },
                onSendRemoteIm = { message, channel ->
                    ai.sillygirl.notification.NotificationTriage.sendRemoteIm(
                        this@AgentService,
                        message,
                        channel,
                    )
                },
                onNotifyUser = { title, message, highPriority ->
                    postAgentUserNotification(title, message, highPriority)
                },
                onWebRemoteControl = { action ->
                    handleAiWebRemoteControl(action)
                },
                onProxyControl = { action ->
                    val res = proxyToolExecutor.execute(action)
                    res.ok to res.message
                },
            )
            engine = newEngine
            currentInstruction = instruction
            _engineFlow.value = newEngine
            observeConnectorState(b)
            newEngine.start(instruction)

            updateNotification("Running: ${instruction.take(30)}...")
            Log.i(TAG, "Agent started with instruction: $instruction")

            // Persist conversation to history DB
            val normalizedSource = ConversationEntity.normalizeSource(source)
            val convId = if (effectiveConversationId != null) {
                historyRepo.updateStatus(effectiveConversationId, "running")
                effectiveConversationId
            } else {
                historyRepo.startConversation(instruction, normalizedSource)
            }
            currentConversationId = convId
            onConversationResolved?.invoke(convId)
            if (effectiveConversationId == null) {
                browserUseManager.bindDraftSession(convId)
            } else {
                browserUseManager.switchSession(convId)
            }
            if (!autoRestart) {
                historyRepo.addMessage(convId, MessageType.USER_INPUT, instruction, source = normalizedSource)
            }

            observeHistoryWrites()
            observeMetrics(convId)
            observeStateForVdLifecycle()
            observeAskUserNotifications()
            observeHandoffRequests()
            startTaskDisplayGuard(vdm)
        }
    }

    /** Build a client for the currently configured provider. */
    private fun createLlmClient(): LLMClientInterface =
        LLMClientFactory.create(
            provider = config.apiProvider,
            apiKey = config.apiKey,
            model = config.model,
            baseUrl = config.baseUrl,
            // Read lazily so the home screen's temporary override applies to
            // the next model call even mid-task. A run-level override from the
            // IM bridge wins for that run.
            reasoningEffort = { engineReasoningEffort() },
        )

    /**
     * Post-task memory extraction (OpenMinis-style proactive memory).
     *
     * Builds a transcript from persisted user turns/questions/result, asks a
     * tool-free LLM call for durable memories, and stores them with
     * [GlobalMemoryRepository.upsertExtracted]. A dedicated client is used so
     * shutting down the acting engine cannot interrupt the extraction.
     */
    private fun triggerAutoMemoryExtraction(
        conversationId: Long?,
        finalResult: String?,
    ) {
        if (conversationId == null) return
        if (suppressAutoMemory || debugEngineActive || config.debugMode || !config.autoMemoryEnabled) return

        autoMemoryJob?.cancel()
        autoMemoryJob = scope.launch {
            var client: LLMClientInterface? = null
            try {
                val messages = historyRepo.getMessages(conversationId)
                val transcript = AutoMemoryExtractor.buildTranscript(messages, finalResult)
                if (!AutoMemoryExtractor.shouldExtract(transcript)) return@launch

                client = createLlmClient()
                val textClient = client as? TextCompletionClient ?: return@launch
                val saved = AutoMemoryExtractor(memoryRepo, textClient, skillRepo)
                    .extractAndStore(transcript)
                if (saved.isNotEmpty()) {
                    Log.i(TAG, "Auto memory: saved ${saved.size} item(s) from conversation $conversationId")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Auto memory extraction failed: ${e.message}")
            } finally {
                runCatching { client?.shutdown() }
            }
        }
    }

    /** Merge persisted chat rows into provider-neutral turns for a continued run. */
    private fun buildInitialTurns(messages: List<ChatMessageEntity>): List<Map<String, Any>> {
        val turns = mutableListOf<Pair<String, String>>()
        for (row in messages) {
            val role = when (row.type) {
                MessageType.USER_INPUT.name,
                MessageType.USER_ANSWER.name,
                MessageType.USER_SUPPLEMENT.name -> "user"
                MessageType.AGENT_QUESTION.name,
                MessageType.AGENT_RESULT.name,
                MessageType.AGENT_STATUS.name -> "assistant"
                // AGENT_TOOL / AGENT_SCREENSHOT are transcript-only rows:
                // seeding them would bloat the model context for no benefit.
                else -> continue
            }
            val text = row.text.trim()
            if (text.isEmpty()) continue
            val clipped = text.take(2_000)
            val last = turns.lastOrNull()
            if (last != null && last.first == role) {
                turns[turns.lastIndex] = role to (last.second + "\n\n" + clipped).take(4_000)
            } else {
                turns.add(role to clipped)
            }
        }

        // Keep the tail, then satisfy strict user/assistant alternation.
        var window = turns.takeLast(16)
        while (window.isNotEmpty() && window.first().first != "user") window = window.drop(1)
        while (window.isNotEmpty() && window.last().first != "assistant") window = window.dropLast(1)
        return window.map { mapOf("role" to it.first, "content" to it.second) }
    }

    /** True while an agent run is active (including paused / waiting states). */
    fun isBusy(): Boolean {
        val current = engine?.state?.value ?: return false
        return current is AgentState.Running ||
            current is AgentState.Paused ||
            current is AgentState.WaitingForUser ||
            current is AgentState.WaitingForHandoff
    }

    /** Detach from the previous conversation so the next send starts a new one. */
    fun resetConversation() {
        if (isBusy()) return
        runGeneration++
        autoRestartAttempts = 0
        autoRestartJob?.cancel()
        autoRestartJob = null
        currentConversationId = null
        currentInstruction = ""
        currentImageBase64 = null
        // A temporary permission level belongs to the conversation it was
        // chosen for; the next conversation follows the global default.
        conversationPermissionMode = null
        if (::browserUseManager.isInitialized) {
            browserUseManager.resetForNewConversation()
        }
    }

    /** Switch the built-in browser to the session belonging to [conversationId]. */
    fun switchBrowserSession(conversationId: Long) {
        if (::browserUseManager.isInitialized) {
            browserUseManager.switchSession(conversationId)
        }
    }

    private class DebugLLMClient : LLMClientInterface {
        override suspend fun chatWithTools(messages: List<Map<String, Any>>): Map<String, Any?> =
            mapOf(
                "action_type" to "wait",
                "thought" to "debug wait",
            )

        override fun shutdown() {}
    }

    internal fun debugStartRunningAgent() {
        if (displayState != DisplayState.CHAT) {
            returnToChat()
        }

        debugEngineActive = true
        engine?.destroy()
        stateObserverJob?.cancel()
        metricsObserverJob?.cancel()
        historyObserverJob?.cancel()
        askObserverJob?.cancel()
        handoffObserverJob?.cancel()
        handoffMonitorJob?.cancel()
        releaseAgentWakeLock()

        val b = backend ?: SystemBackend()
        val desiredSize = resolveVirtualDisplaySize()
        var vdm = virtualDisplayManager
        if (vdm != null && vdm.isCreated &&
            (vdm.width != desiredSize.width || vdm.height != desiredSize.height)
        ) {
            vdm.destroy()
            vdm = null
        }
        if (vdm == null || !vdm.isCreated) {
            vdm?.destroy()
            vdm = VirtualDisplayManager(this, b)
            val displayId = vdm.create(
                width = desiredSize.width,
                height = desiredSize.height,
                dpi = desiredSize.dpi
            )
            if (displayId == -1) {
                Log.e(TAG, "debugStartRunningAgent: failed to create VD")
                return
            }
            virtualDisplayManager = vdm
        }

        webCreatedDisplay = false
        acquireAgentWakeLock()

        val displaySize = Point(vdm.width, vdm.height)
        val newEngine = AgentEngine(
            DebugLLMClient(),
            ActionExecutor(
                this,
                vdm.displayId,
                displaySize,
                onOpenAppSuccess = { launchedPkg ->
                    taskDisplayGuard?.trackLaunch(launchedPkg)
                    mainHandler.postDelayed({ refreshControlledTasksFromVd("debug_open_app_success") }, 250)
                },
                backend = b,
                blacklistedPackages = config.blacklistedPackages
            ),
            config.maxSteps,
            vdm,
            debugMode = true,
            memoryRepository = memoryRepo,
            skillRepository = skillRepo,
            viewTreeProvider = { displayId, w, h ->
                VdAccessibilityService.captureViewTree(displayId, w, h)
            },
            viewTreeSnapshotProvider = { displayId, w, h ->
                VdAccessibilityService.captureViewTreeSnapshot(displayId, w, h)
            },
            somAnnotationsEnabled = { config.somAnnotationsEnabled },
            blacklistedPackages = config.blacklistedPackages,
            contextCompressionEnabled = false,
            browser = browserUseManager,
            soulProvider = { SoulStore.load(this@AgentService) },
            permissionModeProvider = { PermissionMode.AUTONOMOUS },
            onSendRemoteIm = { message, channel ->
                ai.sillygirl.notification.NotificationTriage.sendRemoteIm(
                    this@AgentService,
                    message,
                    channel,
                )
            },
            onNotifyUser = { title, message, highPriority ->
                postAgentUserNotification(title, message, highPriority)
            },
            onWebRemoteControl = { action ->
                handleAiWebRemoteControl(action)
            },
            onProxyControl = { action ->
                val res = proxyToolExecutor.execute(action)
                res.ok to res.message
            },
        )
        engine = newEngine
        currentInstruction = "debug takeover verification"
        currentConversationId = null
        displayState = DisplayState.CHAT
        _engineFlow.value = newEngine
        newEngine.debugSimulateRunning()
        updateNotification("Debug agent running")
        observeStateForVdLifecycle()
        observeHandoffRequests()
        startTaskDisplayGuard(vdm)
        Log.i(TAG, "Debug running agent ready on display ${vdm.displayId}")
    }

    internal fun debugRepeatGuardTypeText() {
        val guard = ActionRepeatGuard()
        val screen = ScreenFingerprint(0x0f0f0f0f0f0f0f0fL)
        guard.recordExecuted(ai.sillygirl.action.Action.TypeText("京东"), screen)
        when (val decision = guard.evaluate(ai.sillygirl.action.Action.TypeText("京东"), screen)) {
            is ActionRepeatGuard.Decision.Block ->
                Log.i(TAG, "TEST repeat_guard type_text decision=BLOCK feedback=${decision.feedback}")
            ActionRepeatGuard.Decision.Allow ->
                Log.i(TAG, "TEST repeat_guard type_text decision=ALLOW")
        }
    }

    internal fun debugRepeatGuardTapBlocked() {
        val guard = ActionRepeatGuard()
        val screen = ScreenFingerprint(0x1111111111111111L)
        guard.recordExecuted(ai.sillygirl.action.Action.Tap(500, 600), screen)
        when (val decision = guard.evaluate(ai.sillygirl.action.Action.Tap(520, 590), screen)) {
            is ActionRepeatGuard.Decision.Block ->
                Log.i(TAG, "TEST repeat_guard tap decision=BLOCK feedback=${decision.feedback}")
            ActionRepeatGuard.Decision.Allow ->
                Log.i(TAG, "TEST repeat_guard tap decision=ALLOW")
        }
    }

    internal fun debugRepeatGuardTapAllowed() {
        val guard = ActionRepeatGuard()
        val screen = ScreenFingerprint(0x1111111111111111L)
        guard.recordExecuted(ai.sillygirl.action.Action.Tap(500, 600), screen)
        when (val decision = guard.evaluate(ai.sillygirl.action.Action.Tap(520, 590), ScreenFingerprint(-1L))) {
            is ActionRepeatGuard.Decision.Block ->
                Log.i(TAG, "TEST repeat_guard tap_changed decision=BLOCK feedback=${decision.feedback}")
            ActionRepeatGuard.Decision.Allow ->
                Log.i(TAG, "TEST repeat_guard tap_changed decision=ALLOW")
        }
    }

    private var askObserverJob: Job? = null

    /**
     * Watch for WaitingForUser state and post a high-priority heads-up notification
     * so the user sees the prompt even when Silly Girl is in the background.
     */
    private fun observeAskUserNotifications() {
        askObserverJob?.cancel()
        val flow = engine?.state ?: return
        askObserverJob = scope.launch {
            var wasAsking = false
            flow.collect { state ->
                val asking = state is AgentState.WaitingForUser
                if (asking && !wasAsking) {
                    val q = (state as AgentState.WaitingForUser).question
                    postAskNotification(q)
                } else if (!asking && wasAsking) {
                    cancelAskNotification()
                }
                wasAsking = asking
            }
        }
    }

    private fun postAskNotification(question: String) {
        val cls = OverlayService.lastForegroundActivityClass
            ?: ai.sillygirl.ui.ControlPanelActivity::class.java
        val intent = Intent(this, cls).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            putExtra(EXTRA_FOCUS_ASK, true)
        }
        val pi = PendingIntent.getActivity(
            this, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(this, CHANNEL_ASK)
            .setContentTitle(getString(R.string.notif_needs_answer))
            .setContentText(question)
            .setStyle(Notification.BigTextStyle().bigText(question))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_CALL)
            .setPriority(Notification.PRIORITY_HIGH)
            .addAction(
                Notification.Action.Builder(
                    null, getString(R.string.notif_open_app), pi
                ).build()
            )
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ASK_ID, notif)
    }

    private fun cancelAskNotification() {
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ASK_ID)
    }

    private fun postCompletionNotification(title: String, body: String) {
        val cls = OverlayService.lastForegroundActivityClass
            ?: ai.sillygirl.ui.ControlPanelActivity::class.java
        val intent = Intent(this, cls).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        val pi = PendingIntent.getActivity(
            this, 2, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(this, CHANNEL_ASK)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_COMPLETED_ID, notif)
    }

    private fun cancelCompletionNotification() {
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_COMPLETED_ID)
    }

    private var nextNotifyUserOffset = 0

    private fun postAgentUserNotification(
        title: String,
        body: String,
        highPriority: Boolean,
    ): String {
        val cls = OverlayService.lastForegroundActivityClass
            ?: ai.sillygirl.ui.ControlPanelActivity::class.java
        val intent = Intent(this, cls).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        val notifId = NOTIFICATION_NOTIFY_USER_BASE_ID + (nextNotifyUserOffset++ % 20)
        val pi = PendingIntent.getActivity(
            this,
            notifId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val channelId = if (highPriority) CHANNEL_ASK else CHANNEL_ID
        val resolvedTitle = title.ifBlank { getString(R.string.app_name) }
        val notif = Notification.Builder(this, channelId)
            .setContentTitle(resolvedTitle)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(notifId, notif)
        return "Posted local notification: $resolvedTitle"
    }

    private fun observeHandoffRequests() {
        handoffObserverJob?.cancel()
        val flow = engine?.state ?: return
        handoffObserverJob = scope.launch {
            flow.collect { state ->
                if (state is AgentState.WaitingForHandoff) {
                    if (activeHandoffStep != state.step) {
                        activeHandoffStep = state.step
                        activeHandoffReason = state.reason
                        startUserHandoff(state.reason)
                    }
                } else if (activeHandoffStep != null && state !is AgentState.Paused) {
                    activeHandoffStep = null
                    activeHandoffReason = ""
                    handoffMonitorJob?.cancel()
                    _handoffUiState.value = HandoffUiState.Idle
                }
            }
        }
    }

    private fun startUserHandoff(reason: String) {
        Log.i(TAG, "Starting user handoff: $reason")
        _handoffUiState.value = HandoffUiState.Active(reason)
        enterViewMode(showHandoff = true)
        enterTakeoverMode()
        startHandoffVisualMonitor(reason)
        updateNotification("Waiting for sensitive input")
    }

    private fun startHandoffVisualMonitor(reason: String) {
        handoffMonitorJob?.cancel()
        val vdm = virtualDisplayManager ?: return
        val detector = HandoffVisualDetector()
        handoffMonitorJob = scope.launch {
            val startedAt = System.currentTimeMillis()
            var baseline: HandoffVisualDetector.Fingerprint? = null
            var stableTransitionCount = 0

            while (true) {
                val elapsed = System.currentTimeMillis() - startedAt
                _handoffUiState.value = HandoffUiState.Active(reason, elapsed)

                val fingerprint = withContext(Dispatchers.IO) {
                    val bitmap = vdm.captureViaImageReader(timeoutMs = 250)
                    try {
                        if (bitmap != null) detector.fingerprint(bitmap) else null
                    } finally {
                        bitmap?.recycle()
                    }
                }

                if (fingerprint != null) {
                    val base = baseline
                    if (base == null || base.width != fingerprint.width || base.height != fingerprint.height) {
                        baseline = fingerprint
                        stableTransitionCount = 0
                    } else if (detector.isHighConfidenceTransition(base, fingerprint)) {
                        stableTransitionCount++
                        if (stableTransitionCount >= 2) {
                            Log.i(TAG, "Handoff visual monitor detected high-confidence transition")
                            _handoffUiState.value = HandoffUiState.PendingReturn(
                                reason = getString(R.string.handoff_page_changed),
                                countdownSeconds = 0,
                                source = "visual_change_stable"
                            )
                            delay(900L)
                            completeUserHandoff("visual_change_stable")
                            return@launch
                        }
                    } else {
                        stableTransitionCount = 0
                    }
                }

                if (elapsed >= HANDOFF_TIMEOUT_MS) {
                    showPendingHandoffReturn(reason, "timeout")
                    return@launch
                }

                delay(HANDOFF_SAMPLE_INTERVAL_MS)
            }
        }
    }

    private fun showPendingHandoffReturn(reason: String, source: String) {
        handoffMonitorJob?.cancel()
        handoffMonitorJob = scope.launch {
            for (remaining in HANDOFF_COUNTDOWN_SECONDS downTo 1) {
                _handoffUiState.value = HandoffUiState.PendingReturn(reason, remaining, source)
                delay(1_000L)
            }
            completeUserHandoff("${source}_countdown_elapsed")
        }
    }

    fun completeUserHandoff(source: String = "manual_return_control") {
        Log.i(TAG, "Completing user handoff: $source")
        handoffMonitorJob?.cancel()
        handoffMonitorJob = null
        activeHandoffStep = null
        _handoffUiState.value = HandoffUiState.Idle
        if (displayState == DisplayState.TAKEOVER) {
            displayState = DisplayState.VIEW
        }
        engine?.completeUserHandoff(source)
        updateNotification("Agent running")
    }

    fun cancelPendingHandoffReturn() {
        val reason = activeHandoffReason.ifBlank { getString(R.string.handoff_reason_default) }
        Log.i(TAG, "Cancelling pending handoff return")
        startHandoffVisualMonitor(reason)
    }

    /**
     * Mirror the engine's accounting into the shared store (for the live
     * inspector) and the conversation row (so it survives a restart). Writes
     * are throttled while streaming; the finalized run always lands.
     */
    private fun observeMetrics(conversationId: Long) {
        metricsObserverJob?.cancel()
        val eng = engine ?: return
        metricsObserverJob = scope.launch {
            var lastSavedAt = 0L
            eng.metrics.collect { metrics ->
                ConversationMetricsStore.publish(conversationId, metrics)
                val now = System.currentTimeMillis()
                if (metrics.endedAt != null || now - lastSavedAt >= 750L) {
                    lastSavedAt = now
                    historyRepo.saveMetrics(conversationId, metrics.toJson(now))
                }
            }
        }
    }

    /**
     * Observe step results and state changes to persist chat history.
     */
    private fun observeHistoryWrites() {
        historyObserverJob?.cancel()
        val eng = engine ?: return

        // Observe step results
        historyObserverJob = scope.launch {
            eng.stepResults.collect { result ->
                if (result.success && !result.completed && shouldRefreshControlledTasks(result)) {
                    refreshControlledTasksFromVd("step_${result.step}_${result.actionType}")
                }

                val convId = currentConversationId ?: return@collect
                if (config.debugMode) {
                    val prefix = if (result.success) "" else "[FAIL] "
                    val msg = "[Step ${result.step}] ${prefix}${result.actionType}: ${result.detail}"
                    historyRepo.addMessage(convId, MessageType.AGENT_STATUS, msg)
                    if (!result.debugInfo.isNullOrBlank()) {
                        historyRepo.addMessage(convId, MessageType.AGENT_DEBUG, "[LLM]\n${result.debugInfo}")
                    }
                } else if (!result.completed) {
                    // Persist the tool call itself so reopening the conversation
                    // shows what the agent actually did, not just the final reply.
                    historyRepo.addMessage(
                        convId,
                        MessageType.AGENT_TOOL,
                        ToolCallPayload.encode(result)
                    )
                    val userMsg = result.thought.ifBlank { result.detail }
                    if (userMsg != lastHistoryStatus) {
                        if (lastHistoryStatus == null) {
                            historyRepo.addMessage(convId, MessageType.AGENT_STATUS, userMsg)
                        } else {
                            historyRepo.updateLastAgentStatus(convId, userMsg)
                        }
                        lastHistoryStatus = userMsg
                    }
                }

                if (result.completed) {
                    val summary = when (result.actionType) {
                        "finish" -> result.thought.trim().ifEmpty { "✅ ${getString(R.string.notif_task_completed)}" }
                        "fail" -> "❌ ${getString(R.string.task_failed, result.detail.removePrefix("Task failed: "))}"
                        "max_steps" -> "⚠️ ${getString(R.string.task_max_steps, result.step)}"
                        "error" -> "❌ ${getString(R.string.task_error, result.detail)}"
                        else -> "✅ ${getString(R.string.task_complete_step, result.step)}"
                    }
                    if (!config.debugMode && lastHistoryStatus != null) {
                        historyRepo.updateLastAgentStatus(convId, summary)
                        historyRepo.updateLastAgentStatusToResult(convId)
                    } else {
                        historyRepo.addMessage(convId, MessageType.AGENT_RESULT, summary)
                    }
                    lastHistoryStatus = null
                    val status = when (result.actionType) {
                        "finish" -> "completed"
                        "fail", "error" -> "failed"
                        else -> "completed"
                    }
                    historyRepo.updateStatus(convId, status)
                }
            }
        }

        // Persist the frames forwarded for chat display. Only the file path is
        // recorded, and buildInitialTurns() ignores AGENT_SCREENSHOT rows, so
        // transcript images never enter the LLM context.
        scope.launch {
            eng.stepScreenshots.collect { shot ->
                if (!config.chatStepScreenshotsEnabled) return@collect
                val convId = currentConversationId ?: return@collect
                // The frame captured at step N shows the result of step N-1.
                val resultStep = (shot.step - 1).coerceAtLeast(1)
                val path = ConversationMediaStore.saveStepScreenshot(
                    this@AgentService, convId, resultStep, shot.bytes,
                ) ?: return@collect
                historyRepo.addMessage(
                    convId, MessageType.AGENT_SCREENSHOT, "", imagePath = path,
                )
                _stepScreenshotFlow.emit(SavedStepScreenshot(convId, resultStep, path))
            }
        }

        // Observe ask_user state
        scope.launch {
            eng.state.collect { state ->
                val convId = currentConversationId ?: return@collect
                if (state is AgentState.WaitingForUser) {
                    if (!config.debugMode) {
                        lastHistoryStatus = null
                    }
                    historyRepo.addMessage(convId, MessageType.AGENT_QUESTION, state.question)
                } else if (state is AgentState.WaitingForHandoff) {
                    if (!config.debugMode) {
                        lastHistoryStatus = null
                    }
                    historyRepo.addMessage(
                        convId,
                        MessageType.AGENT_STATUS,
                        getString(R.string.handoff_sensitive_input, state.reason)
                    )
                }
            }
        }
    }

    /**
     * Watch for agent completion. Keep VD alive for user inspection.
     */
    private fun observeStateForVdLifecycle() {
        stateObserverJob?.cancel()
        val flow = engine?.state ?: return

        stateObserverJob = scope.launch {
            var wasRunning = false
            flow.collect { state ->
                if (state is AgentState.Running) {
                    wasRunning = true
                }
                // Error is always terminal: the engine may fail before it had a
                // chance to emit Running (e.g. an immediate auth/network error
                // on step 1), and that still needs the restart/failure path.
                if (state is AgentState.Error ||
                    (wasRunning && state is AgentState.Idle)
                ) {
                    // Transient interruptions are retried automatically before
                    // the completion/failure path runs. The restart job creates
                    // a fresh engine and observer, so stop here.
                    if (state is AgentState.Error && scheduleAutoRestart(state)) {
                        return@collect
                    }
                    Log.i(TAG, "Task completed, keeping virtual display for user inspection")
                    taskDisplayGuard?.stop()
                    taskDisplayGuard = null
                    releaseAgentWakeLock()

                    // Update foreground notification + post completion notification if in background
                    val isBackground = !androidx.lifecycle.ProcessLifecycleOwner.get()
                        .lifecycle.currentState.isAtLeast(
                            androidx.lifecycle.Lifecycle.State.STARTED)
                    when (state) {
                        is AgentState.Idle -> {
                            updateNotification(getString(R.string.notif_task_completed))
                            if (isBackground) {
                                val body = state.resultMessage ?: currentInstruction
                                postCompletionNotification(
                                    getString(R.string.notif_task_completed), body)
                            }
                        }
                        is AgentState.Error -> {
                            updateNotification(getString(R.string.notif_task_failed_title))
                            if (isBackground) {
                                postCompletionNotification(
                                    getString(R.string.notif_task_failed_title), state.message)
                            }
                        }
                        else -> {}
                    }

                    // Mine the finished conversation for durable memories.
                    // Runs in its own job so it never delays the completion UI.
                    // Error messages are not task results, so only a successful
                    // Idle result is appended to the transcript.
                    val finalResult = (state as? AgentState.Idle)?.resultMessage
                    triggerAutoMemoryExtraction(currentConversationId, finalResult)

                    stateObserverJob?.cancel()
                }
            }
        }
    }

    /**
     * Restart an interrupted run when the failure looks transient.
     *
     * Returns true when a restart was scheduled; the caller must not run the
     * normal completion path for this error. The retried run continues the
     * same conversation, so its persisted history seeds the new engine and
     * the original instruction is not duplicated in the chat.
     */
    private fun scheduleAutoRestart(state: AgentState.Error): Boolean {
        if (debugEngineActive || config.debugMode) return false
        val instruction = currentInstruction
        val conversationId = currentConversationId
        if (instruction.isBlank() || conversationId == null) return false
        if (!AutoRestartPolicy.shouldRestart(state, autoRestartAttempts)) {
            Log.w(
                TAG,
                "Not auto-restarting after ${autoRestartAttempts} attempt(s): ${state.message}"
            )
            return false
        }

        autoRestartAttempts++
        val attempt = autoRestartAttempts
        val generation = runGeneration
        val image = currentImageBase64
        val reasoning = runReasoningEffort
        val permission = runPermissionMode
        Log.w(
            TAG,
            "Task interrupted; auto-restart $attempt/${AutoRestartPolicy.MAX_ATTEMPTS} " +
                "in ${AUTO_RESTART_DELAY_MS}ms: ${state.message}"
        )
        updateNotification(
            getString(
                R.string.notif_task_retrying,
                attempt,
                AutoRestartPolicy.MAX_ATTEMPTS,
            )
        )

        autoRestartJob?.cancel()
        autoRestartJob = scope.launch {
            delay(AUTO_RESTART_DELAY_MS)
            // Abort if the user started another task or stopped this one while
            // the delay was running, or if the failed engine was replaced.
            if (generation != runGeneration) return@launch
            if (engine?.state?.value !is AgentState.Error) return@launch
            Log.w(TAG, "Auto-restarting task (attempt $attempt/${AutoRestartPolicy.MAX_ATTEMPTS})")
            startAgent(
                instruction = instruction,
                conversationId = conversationId,
                imageBase64 = image,
                reasoningEffortOverride = reasoning,
                permissionModeOverride = permission,
                autoRestart = true,
            )
        }
        return true
    }

    fun pauseAgent() {
        engine?.pause()
        updateNotification("Agent paused")
    }

    fun resumeAgent() {
        engine?.resume()
        updateNotification("Agent running")
    }

    suspend fun retryBackendDetection(): Boolean {
        val result = BackendDetector.detect(this@AgentService)
        if (result is DetectionResult.Ready) {
            backend = result.backend
            ScreenCapture.backend = result.backend
            observeConnectorState(result.backend)
            // New PrivilegedService won't have the old VD's ImageReader — destroy stale VDM
            virtualDisplayManager?.destroy()
            virtualDisplayManager = null
            Log.i(TAG, "Backend re-detected: ${result.backend.capabilities.name}")
            return true
        }
        Log.w(TAG, "Backend re-detection failed: $result")
        return false
    }

    fun stopAgent() {
        // Aborted tasks should not trigger post-task memory extraction, and a
        // queued automatic restart must not resurrect the stopped task.
        suppressAutoMemory = true
        runGeneration++
        autoRestartAttempts = 0
        autoRestartJob?.cancel()
        autoRestartJob = null
        taskDisplayGuard?.stop()
        taskDisplayGuard = null
        taskRescueInProgress = false
        handoffMonitorJob?.cancel()
        handoffMonitorJob = null
        handoffObserverJob?.cancel()
        activeHandoffStep = null
        activeHandoffReason = ""
        _handoffUiState.value = HandoffUiState.Idle
        releaseAgentWakeLock()

        // Resume agent if paused (for clean stop)
        if (displayState == DisplayState.TAKEOVER) {
            engine?.resume()
        }

        engine?.stop()
        // The engine finalizes its metrics in a finally block that may land
        // after the observer is cancelled; snapshot it here so a manual stop
        // still persists the run.
        currentConversationId?.let { convId ->
            engine?.metrics?.value?.let { metrics ->
                val finalized = metrics.finalized()
                ConversationMetricsStore.publish(convId, finalized)
                scope.launch { historyRepo.saveMetrics(convId, finalized.toJson()) }
            }
        }
        historyObserverJob?.cancel()
        metricsObserverJob?.cancel()
        askObserverJob?.cancel()
        cancelAskNotification()

        currentConversationId?.let { convId ->
            scope.launch { historyRepo.updateStatus(convId, "stopped") }
            currentConversationId = null
        }
        currentInstruction = ""
        currentImageBase64 = null

        // Capture task ID before destroying VD
        val vdm = virtualDisplayManager
        var rescueTaskId: Int? = null
        if (vdm != null && vdm.isCreated) {
            rescueTaskId = vdm.getTopTaskIdOnDisplay(vdm.displayId)
        }

        // Destroy VD first so it stops rendering
        virtualDisplayManager?.destroy()
        virtualDisplayManager = null
        webCreatedDisplay = false

        // Move task to Display 0 on next frame — deferred so the foreground
        // activity is fully composited and the controlled app won't flash.
        // Bring Silly Girl UI to front BEFORE the move to prevent z-order flicker.
        if (rescueTaskId != null) {
            Handler(Looper.getMainLooper()).post {
                bringSillyGirlUiToFront()
                vdm?.moveTaskToDisplay(rescueTaskId, 0)
                Log.i(TAG, "Deferred move of task $rescueTaskId to Display 0")
            }
        }

        // Keep the web remote usable after the task ends: give it a fresh
        // standby home screen instead of a blank/removed display.
        if (config.webRemoteEnabled && isWebRemoteRunning) {
            mainHandler.postDelayed({ ensureWebRemoteDisplay() }, 800)
        }

        displayState = DisplayState.CHAT
        updateNotification("Agent stopped")
        Log.i(TAG, "Agent stopped, app moved to Display 0")
    }

    @Suppress("DEPRECATION")
    private fun acquireAgentWakeLock() {
        val current = agentWakeLock
        if (current?.isHeld == true) return

        try {
            val powerManager = getSystemService(PowerManager::class.java)
            agentWakeLock = powerManager.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "$packageName:Agent"
            ).apply {
                setReferenceCounted(false)
                acquire(2 * 60 * 60 * 1000L)
            }
            Log.i(TAG, "Agent wake lock acquired")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire agent wake lock: ${e.message}")
            agentWakeLock = null
        }
    }

    private fun releaseAgentWakeLock() {
        val wakeLock = agentWakeLock ?: return
        try {
            if (wakeLock.isHeld) wakeLock.release()
            Log.i(TAG, "Agent wake lock released")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release agent wake lock: ${e.message}")
        } finally {
            agentWakeLock = null
        }
    }

    fun submitUserResponse(answer: String) {
        engine?.submitUserResponse(answer)
        updateNotification("Agent running")
        currentConversationId?.let { convId ->
            scope.launch { historyRepo.addMessage(convId, MessageType.USER_ANSWER, answer) }
        }
    }

    fun submitUserSupplement(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        Log.i(TAG, "submitUserSupplement(${trimmed.length} chars)")
        engine?.submitUserSupplement(trimmed)
        updateNotification("Agent running")
        currentConversationId?.let { convId ->
            scope.launch { historyRepo.addMessage(convId, MessageType.USER_SUPPLEMENT, trimmed) }
        }
    }

    // ── User takeover input ─────────────────────────────────────────────

    /**
     * Inject a touch forwarded from [ai.sillygirl.ui.ViewActivity] into the VD.
     *
     * TAKEOVER input must work in the standard build (Shizuku / wireless ADB),
     * where the app process has no INJECT_EVENTS permission. Routing through
     * the active [PrivilegeBackend] is what agent actions already do.
     *
     * The VD frame is scaled to the SurfaceView bounds, so [viewWidth] and
     * [viewHeight] are used to map the touch back into VD pixels first.
     */
    fun injectTouchToVd(
        event: MotionEvent,
        vdWidth: Int,
        vdHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
    ): Boolean {
        val vdm = virtualDisplayManager ?: return false
        val displayId = vdm.displayId
        if (displayId < 0 || vdWidth <= 0 || vdHeight <= 0) return false
        val b = backend ?: SystemBackend()
        return try {
            val pointerCount = event.pointerCount
            if (pointerCount <= 0) return false
            val scaleX = if (viewWidth > 0) vdWidth.toFloat() / viewWidth else 1f
            val scaleY = if (viewHeight > 0) vdHeight.toFloat() / viewHeight else 1f
            val maxX = (vdWidth - 1).coerceAtLeast(0).toFloat()
            val maxY = (vdHeight - 1).coerceAtLeast(0).toFloat()

            // Construct a clean synthetic MotionEvent in VD pixel space rather than
            // cloning Display 0's MotionEvent and calling transform(). On Android 12+,
            // transform() only mutates the window-local mTransform while InputDispatcher
            // reads raw coordinates (leaving them unscaled / out of VD bounds), and
            // reusing Display 0's active physical touchscreen deviceId or flags can cause
            // InputDispatcher to drop or misroute the injected touch.
            val pointerProperties = Array(pointerCount) { i ->
                MotionEvent.PointerProperties().also { props ->
                    event.getPointerProperties(i, props)
                    if (props.toolType == MotionEvent.TOOL_TYPE_UNKNOWN) {
                        props.toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                }
            }
            val pointerCoords = Array(pointerCount) { i ->
                MotionEvent.PointerCoords().apply {
                    x = (event.getX(i) * scaleX).coerceIn(0f, maxX)
                    y = (event.getY(i) * scaleY).coerceIn(0f, maxY)
                    pressure = event.getPressure(i).takeIf { it > 0f } ?: 1.0f
                    size = event.getSize(i).takeIf { it > 0f } ?: 1.0f
                }
            }
            val forwarded = MotionEvent.obtain(
                event.downTime,
                event.eventTime,
                event.action,
                pointerCount,
                pointerProperties,
                pointerCoords,
                event.metaState,
                event.buttonState,
                1.0f,
                1.0f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
            try {
                try {
                    forwarded.javaClass
                        .getMethod("setDisplayId", Int::class.javaPrimitiveType)
                        .invoke(forwarded, displayId)
                } catch (_: Exception) {
                    // Unprivileged processes on newer APIs cannot call hidden setDisplayId;
                    // RemoteBackend / InputOps sets displayId in the privileged process.
                }
                val injected = b.injectInputEvent(forwarded, displayId, INJECT_MODE_ASYNC)
                if (!injected) {
                    ai.sillygirl.engine.DebugLogBuffer.w(
                        TAG,
                        "Takeover touch rejected: displayId=$displayId action=${event.actionMasked}"
                    )
                }
                injected
            } finally {
                forwarded.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Takeover touch injection failed: ${e.message}")
            false
        }
    }

    /** Inject a key forwarded from ViewActivity's TAKEOVER mode via the backend. */
    fun injectKeyToVd(event: KeyEvent): Boolean {
        val vdm = virtualDisplayManager ?: return false
        val displayId = vdm.displayId
        if (displayId < 0) return false
        val b = backend ?: SystemBackend()
        return try {
            val clone = KeyEvent(event)
            try {
                clone.javaClass
                    .getMethod("setDisplayId", Int::class.javaPrimitiveType)
                    .invoke(clone, displayId)
            } catch (_: Exception) {
                // Unprivileged processes on newer APIs cannot call hidden setDisplayId;
                // RemoteBackend / InputOps sets displayId in the privileged process.
            }
            b.injectInputEvent(clone, displayId, INJECT_MODE_ASYNC)
        } catch (e: Exception) {
            Log.w(TAG, "Takeover key injection failed: ${e.message}")
            false
        }
    }

    /** Type text from ViewActivity's TAKEOVER keyboard proxy via the backend. */
    suspend fun typeTextToVd(text: String): Boolean {
        val vdm = virtualDisplayManager ?: return false
        val displayId = vdm.displayId
        if (displayId < 0) return false
        val b = backend ?: SystemBackend()
        return try {
            InputInjector(
                this,
                displayId,
                Point(vdm.width, vdm.height),
                b,
            ).typeText(text)
        } catch (e: Exception) {
            Log.w(TAG, "Takeover text injection failed: ${e.message}")
            false
        }
    }

    /**
     * Last known fix used when an agent saves a geofence routine. Returns null
     * when location permission is missing or no provider has a cached fix —
     * the caller then saves the routine without coordinates and logs it.
     */
    private fun lastKnownLocationForGeofence(): android.location.Location? {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Geofence routine: ACCESS_FINE_LOCATION is not granted")
            return null
        }
        return try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            @Suppress("MissingPermission")
            lm.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
                ?: lm.getLastKnownLocation(android.location.LocationManager.PASSIVE_PROVIDER)
        } catch (e: Exception) {
            Log.w(TAG, "Geofence routine: no last known location (${e.message})")
            null
        }
    }

    // ── Display state transitions (SurfaceView-based) ────────────────────

    /**
     * Enter VIEW mode: launch ViewActivity with SurfaceView rendering VD content.
     * Agent keeps running — user can watch the agent work in real-time.
     * App stays on VD (no task reparenting).
     */
    fun enterViewMode(showHandoff: Boolean = false): Boolean {
        val vdm = virtualDisplayManager
        if (vdm == null || !vdm.isCreated) {
            mainHandler.post {
                Toast.makeText(this, "No virtual display", Toast.LENGTH_SHORT).show()
            }
            return false
        }

        // Prevent infinite recursion: if VD shows our own app, move it off the VD.
        // Without this, SurfaceView → VD → Silly Girl UI → SurfaceView → ... (套娃)
        // Use backend (shell uid) for task queries — main process can't access hidden APIs.
        // getTopTaskIdOnDisplay returns -1 if only Silly Girl tasks are on VD.
        // In that case we just proceed — the VD will show whatever was last rendered.

        // Launch ViewActivity — SurfaceView will connect to VD via setSurface()
        val intent = Intent(this, ai.sillygirl.ui.ViewActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (showHandoff) {
                putExtra(EXTRA_SHOW_HANDOFF, true)
                putExtra(ai.sillygirl.ui.ViewActivity.EXTRA_SHOW_CONTROLS, true)
            }
        }
        startActivity(intent)

        displayState = DisplayState.VIEW
        updateNotification("Viewing agent operation")
        Log.i(TAG, "Entered VIEW mode (agent keeps running)")
        return true
    }

    /**
     * Configure IME policy on the virtual display.
     * - 0 (DISPLAY_IME_POLICY_LOCAL): render IME inside the VD.
     * - 2 (DISPLAY_IME_POLICY_HIDE): suppress VD IME so ViewActivity's Display-0
     *   keyboard proxy is never stolen or dismissed by an EditText inside the VD.
     */
    fun setVdImePolicy(policy: Int) {
        val displayId = virtualDisplayManager?.displayId ?: return
        if (displayId < 0) return
        val b = backend ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { b.setDisplayImePolicy(displayId, policy) }
        }
    }

    /**
     * Enter TAKEOVER mode: pause agent, let user interact via touch forwarding.
     * Called by ViewActivity when user taps "Takeover".
     */
    fun enterTakeoverMode() {
        if (displayState == DisplayState.TAKEOVER) return
        if (engine?.state?.value !is AgentState.WaitingForHandoff) {
            engine?.pause()
        }
        displayState = DisplayState.TAKEOVER
        setVdImePolicy(2)
        updateNotification("Takeover mode")
        Log.i(TAG, "Entered TAKEOVER mode (agent paused)")
    }

    /**
     * Exit TAKEOVER mode back to VIEW mode: resume agent.
     * Called by ViewActivity when user taps "Return Control".
     */
    fun exitTakeoverMode() {
        if (displayState != DisplayState.TAKEOVER) return
        if (engine?.state?.value !is AgentState.WaitingForHandoff) {
            engine?.resume()
        }
        displayState = DisplayState.VIEW
        setVdImePolicy(0)
        updateNotification("Viewing agent operation")
        Log.i(TAG, "Exited TAKEOVER → VIEW mode (agent resumed)")
    }

    /**
     * Return to CHAT mode: close ViewActivity, bring ControlPanelActivity to front.
     * Agent keeps running on VD.
     */
    fun returnToChat() {
        // Resume agent if it was paused for TAKEOVER
        if (displayState == DisplayState.TAKEOVER) {
            engine?.resume()
            setVdImePolicy(0)
        }

        // Bring ControlPanelActivity to front
        val intent = Intent(this, ai.sillygirl.ui.ControlPanelActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        startActivity(intent)

        displayState = DisplayState.CHAT
        updateNotification("Silly Girl agent running")
        Log.i(TAG, "Returned to CHAT mode")
    }

    // ── VD task escape guard ─────────────────────────────────────────────

    private fun startTaskDisplayGuard(vdm: VirtualDisplayManager) {
        taskDisplayGuard?.stop()
        taskDisplayGuard = TaskDisplayGuard(
            context = this,
            vdm = vdm,
            scope = scope,
            onEscape = { task -> handleControlledTaskEscape(task) }
        ).also { it.start() }
    }

    private fun refreshControlledTasksFromVd(reason: String) {
        val vdm = virtualDisplayManager ?: return
        if (!vdm.isCreated) return
        // Use backend (shell uid) for task queries — main process can't access hidden APIs on real devices
        val b = backend ?: return
        val taskId = b.getTopTaskIdOnDisplay(vdm.displayId, packageName)
        if (taskId <= 0) {
            Log.i(TAG, "No controlled VD task found while refreshing ($reason)")
            return
        }
        taskDisplayGuard?.addControlledTaskId(taskId)
        Log.d(TAG, "Refreshed controlled VD task ($reason): #$taskId")
    }

    private fun TaskSnapshot.isHomeTask(): Boolean {
        val packages = setOfNotNull(basePackage, topPackage)
        if (packages.isEmpty()) return false
        return packages.any { it in homePackages() }
    }

    private fun homePackages(): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return setOfNotNull(packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName)
    }

    private fun shouldRefreshControlledTasks(result: StepResult): Boolean {
        if (result.actionType == "open_app") return true
        return taskDisplayGuard?.controlledTaskIdsSnapshot()?.isNotEmpty() == true
    }

    private fun handleControlledTaskEscape(task: TaskSnapshot) {
        if (taskRescueInProgress) return
        val vdm = virtualDisplayManager ?: return
        if (!vdm.isCreated) return
        if (task.containsPackage(packageName)) return

        taskRescueInProgress = true
        try {
            // TaskDisplayGuard already did moveTaskToDisplay; just bring our UI back to front
            Log.i(TAG, "Escape callback for task ${task.taskId}, bringing UI to front on Display 0")
            bringSillyGirlUiToFront()
        } finally {
            taskRescueInProgress = false
        }
    }

    private fun bringSillyGirlUiToFrontAfterRescue() {
        bringSillyGirlUiToFront()
    }

    private fun bringSillyGirlUiToFront() {
        val cls = when (displayState) {
            DisplayState.VIEW, DisplayState.TAKEOVER -> ai.sillygirl.ui.ViewActivity::class.java
            DisplayState.CHAT -> ai.sillygirl.ui.ControlPanelActivity::class.java
        }
        Log.i(TAG, "bringSillyGirlUiToFront: ${cls.simpleName} on Display 0")
        val intent = Intent(this, cls).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            if (cls == ai.sillygirl.ui.ViewActivity::class.java) {
                putExtra(ai.sillygirl.ui.ViewActivity.EXTRA_SHOW_CONTROLS, true)
            }
        }
        val options = android.app.ActivityOptions.makeBasic()
        try {
            options.setLaunchDisplayId(0)
        } catch (_: Exception) {}
        startActivity(intent, options.toBundle())
    }

    // ── Public accessors ────────────────────────────────────────────────

    val stateFlow: StateFlow<AgentState>?
        get() = engine?.state

    /** Non-null StateFlow for ImAgentBridge subscription (null value = no engine) */
    val decisionFlow: StateFlow<AgentState?>
        get() = engine?.state ?: MutableStateFlow(null)

    val stepResultFlow: SharedFlow<StepResult>?
        get() = engine?.stepResults

    fun getEngine(): AgentEngine? = engine

    fun getVirtualDisplayManager(): VirtualDisplayManager? = virtualDisplayManager

    // ── Web remote desktop ──────────────────────────────────────────────

    val isWebRemoteRunning: Boolean
        get() = webRemoteServer?.isRunning == true

    val webRemoteError: String?
        get() = webRemoteStartError

    val frpState: FrpClientManager.State
        get() = frpClientManager.state

    val frpError: String?
        get() = frpClientManager.lastError

    val frpActiveConfig: FrpConfig?
        get() = frpClientManager.activeConfig

    fun currentFrpConfig(): FrpConfig = FrpConfig(
        serverAddr = config.webRemoteFrpServerAddr,
        serverPort = config.webRemoteFrpServerPort,
        token = config.webRemoteFrpToken,
        remotePort = config.webRemoteFrpRemotePort,
        localPort = config.webRemotePort,
        proxyName = config.webRemoteFrpProxyName,
        tlsEnabled = config.webRemoteFrpTlsEnabled,
        wssEnabled = config.webRemoteFrpWssEnabled,
    )

    fun syncWebRemoteFrp() {
        if (!::config.isInitialized || !isWebRemoteRunning || !config.webRemoteFrpEnabled) {
            frpClientManager.stop()
            return
        }
        val frpConfig = currentFrpConfig()
        if (frpConfig.isValid()) {
            frpClientManager.start(frpConfig)
        } else {
            frpClientManager.stop()
        }
    }

    /** Full browser URLs (with token), including FRP (if enabled) and all usable LAN/VPN IPv4 addresses. */
    fun webRemoteUrls(): List<String> {
        if (!::config.isInitialized) return emptyList()
        val token = config.webRemoteToken
        val port = config.webRemotePort
        val lanUrls = LanAddress.ipv4Addresses().map { ip ->
            "http://$ip:$port/?token=$token"
        }
        val frpUrl = if (config.webRemoteFrpEnabled) {
            currentFrpConfig().publicUrl(token)
        } else {
            null
        }
        return if (frpUrl != null) listOf(frpUrl) + lanUrls else lanUrls
    }

    fun webRemoteUrl(): String? = webRemoteUrls().firstOrNull()

    private fun handleAiWebRemoteControl(action: String): Pair<Boolean, String> {
        if (!::config.isInitialized) {
            return false to "Service configuration is not initialized."
        }
        return when (action) {
            "enable" -> {
                config.webRemoteEnabled = true
                if (!startWebRemote()) {
                    false to "Failed to start Web Remote: ${webRemoteError ?: "unknown error"}"
                } else {
                    true to formatWebRemoteStatus("Web Remote enabled.")
                }
            }
            "disable" -> {
                config.webRemoteEnabled = false
                stopWebRemote()
                true to "Web Remote disabled."
            }
            "enable_frp" -> {
                if (config.webRemoteFrpServerAddr.isBlank()) {
                    false to "FRP server address is not configured. Configure it in Settings -> Web Remote -> FRP Tunnel first."
                } else {
                    config.webRemoteFrpEnabled = true
                    if (!isWebRemoteRunning) {
                        config.webRemoteEnabled = true
                        if (!startWebRemote()) {
                            return false to "Failed to start Web Remote for FRP: ${webRemoteError ?: "unknown error"}"
                        }
                    } else {
                        syncWebRemoteFrp()
                    }
                    true to formatWebRemoteStatus("FRP tunnel enabled.")
                }
            }
            "disable_frp" -> {
                config.webRemoteFrpEnabled = false
                syncWebRemoteFrp()
                true to formatWebRemoteStatus("FRP tunnel disabled.")
            }
            else -> true to formatWebRemoteStatus(null)
        }
    }

    private fun formatWebRemoteStatus(header: String?): String {
        val port = config.webRemotePort
        val token = config.webRemoteToken
        val running = isWebRemoteRunning
        val frpEnabled = config.webRemoteFrpEnabled
        val frpConfig = currentFrpConfig()
        val frpUrl = if (frpEnabled) frpConfig.publicUrl(token) else null
        val lanEntries = LanAddress.ipv4Entries()

        return buildString {
            if (!header.isNullOrBlank()) {
                appendLine(header)
            }
            appendLine("Web Remote: ${if (running) "running (port $port)" else "stopped"}")
            if (frpEnabled) {
                val frpDesc = when (frpState) {
                    FrpClientManager.State.CONNECTED -> "connected"
                    FrpClientManager.State.CONNECTING -> "connecting"
                    FrpClientManager.State.ERROR -> "error (${frpError ?: "unknown"})"
                    FrpClientManager.State.STOPPED -> "stopped"
                }
                appendLine("FRP Tunnel: $frpDesc (${frpConfig.serverAddr}:${frpConfig.remotePort})")
            } else {
                appendLine("FRP Tunnel: disabled")
            }
            if (running) {
                appendLine("Access URLs:")
                if (frpUrl != null) {
                    appendLine("- FRP: $frpUrl")
                }
                if (lanEntries.isEmpty() && frpUrl == null) {
                    appendLine("- (No LAN/VPN IPv4 address available)")
                } else {
                    for (entry in lanEntries) {
                        val label = LanAddress.interfaceLabel(entry.interfaceName)
                        appendLine("- $label (${entry.address}): http://${entry.address}:$port/?token=$token")
                    }
                }
            } else if (frpUrl != null || lanEntries.isNotEmpty()) {
                appendLine("Configured URLs (server currently stopped):")
                if (frpUrl != null) {
                    appendLine("- FRP: $frpUrl")
                }
                for (entry in lanEntries) {
                    val label = LanAddress.interfaceLabel(entry.interfaceName)
                    appendLine("- $label (${entry.address}): http://${entry.address}:$port/?token=$token")
                }
            }
        }.trim()
    }

    /** Start (or reuse) the browser remote. Safe to call repeatedly. */
    fun startWebRemote(): Boolean {
        if (webRemoteServer?.isRunning == true) {
            syncWebRemoteFrp()
            return true
        }
        if (!::config.isInitialized) return false
        val port = config.webRemotePort
        val token = config.webRemoteToken
        val server = WebRemoteServer(applicationContext, port, token, webRemoteBridge)
        return if (server.start()) {
            webRemoteServer?.stop()
            webRemoteServer = server
            webRemoteStartError = null
            Log.i(TAG, "Web remote started on port $port")
            // Give the browser a real desktop immediately; do not wait for an
            // agent task to create the virtual display.
            ensureWebRemoteDisplay()
            syncWebRemoteFrp()
            true
        } else {
            webRemoteStartError = server.lastError ?: "Failed to bind port $port"
            Log.e(TAG, "Web remote failed to start: $webRemoteStartError")
            false
        }
    }

    fun stopWebRemote() {
        frpClientManager.stop()
        webRemoteServer?.stop()
        webRemoteServer = null
        synchronized(webDisplayLock) {
            webDisplayJob?.cancel()
            webDisplayJob = null
        }

        // Tear down an on-demand display that is not being used by an agent.
        if (webCreatedDisplay && !isBusy()) {
            synchronized(webDisplayLock) {
                if (webCreatedDisplay && !isBusy()) {
                    virtualDisplayManager?.destroy()
                    virtualDisplayManager = null
                    webCreatedDisplay = false
                    Log.i(TAG, "Web standby display released")
                }
            }
        }
    }

    fun restartWebRemote() {
        stopWebRemote()
        startWebRemote()
    }

    private fun resolveAppLabel(packageName: String): String {
        return runCatching {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info)?.toString()?.trim()
        }.getOrNull().orEmpty().ifBlank { packageName }
    }

    private fun resolveVirtualDisplaySize(): VirtualDisplaySize.Spec {
        val dm = resources.displayMetrics
        val base = VirtualDisplaySize.resolve(
            mode = config.vdResolution,
            customWidth = config.vdCustomWidth,
            customHeight = config.vdCustomHeight,
            physicalWidth = dm.widthPixels,
            physicalHeight = dm.heightPixels,
            physicalDpi = dm.densityDpi,
        )
        if (!webDisplayOrientationSwapped || base.width == base.height) return base
        return VirtualDisplaySize.resolve(
            mode = VirtualDisplaySize.MODE_CUSTOM,
            customWidth = base.height,
            customHeight = base.width,
            physicalWidth = dm.widthPixels,
            physicalHeight = dm.heightPixels,
            physicalDpi = dm.densityDpi,
        )
    }

    /**
     * Recreate the idle web standby display after a resolution change.
     * Returns false when the change will instead apply the next time a virtual
     * display is created (no web standby, or a task is currently using it).
     */
    fun applyVirtualDisplayResolutionChange(): Boolean {
        if (!isWebRemoteRunning || isBusy()) return false
        synchronized(webDisplayLock) {
            val hasActiveOrPending = virtualDisplayManager != null ||
                webCreatedDisplay ||
                webDisplayJob?.isActive == true
            if (!hasActiveOrPending) return false
            webDisplayJob?.cancel()
            webDisplayJob = null
            virtualDisplayManager?.destroy()
            virtualDisplayManager = null
            webCreatedDisplay = false
        }
        ensureWebRemoteDisplay()
        return true
    }

    /**
     * Create the virtual display + secondary home screen for the web remote if
     * the app is idle and no agent has created one yet. Idempotent and safe to
     * call from the server's connection threads.
     */
    fun ensureWebRemoteDisplay() {
        if (virtualDisplayManager?.isCreated == true) return
        synchronized(webDisplayLock) {
            if (webDisplayJob?.isActive == true) return
            webDisplayJob = scope.launch {
                try {
                    val b = backend ?: backendDeferred.await()
                    synchronized(webDisplayLock) {
                        if (!isWebRemoteRunning) return@synchronized
                        if (createStandbyVirtualDisplay(b)) {
                            Log.i(TAG, "On-demand virtual display for web remote: ${virtualDisplayManager?.displayId}")
                        } else {
                            Log.w(TAG, "Failed to create on-demand virtual display for web remote")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "ensureWebRemoteDisplay failed: ${e.message}")
                }
            }
        }
    }

    /**
     * Open the virtual desktop viewer ([ViewActivity]), creating a standby
     * virtual display at the configured resolution if none exists yet.
     */
    fun openVirtualDesktop() {
        val existingVdm = virtualDisplayManager
        if (existingVdm?.isCreated == true) {
            val defaultPkg = if (::config.isInitialized) config.vdDefaultApp else ""
            if (defaultPkg.isNotBlank() && !isBusy()) {
                scope.launch {
                    try {
                        val b = backend ?: backendDeferred.await()
                        val topPkg = existingVdm.getTopTaskPackageOnDisplay(existingVdm.displayId)
                        if (topPkg == null || isHomePackage(topPkg)) {
                            val result = AppLauncher(this@AgentService, existingVdm.displayId, b)
                                .launchPackage(defaultPkg)
                            if (result.packageName != null) {
                                Log.i(
                                    TAG,
                                    "Launched default app $defaultPkg on idle display ${existingVdm.displayId}"
                                )
                            } else {
                                Log.w(
                                    TAG,
                                    "Failed to launch default app $defaultPkg on display ${existingVdm.displayId}: ${result.description}"
                                )
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to launch default app on existing VD: ${e.message}")
                    } finally {
                        withContext(Dispatchers.Main) {
                            enterViewMode()
                        }
                    }
                }
                return
            }
            enterViewMode()
            return
        }
        scope.launch {
            try {
                val b = backend ?: backendDeferred.await()
                val created = synchronized(webDisplayLock) {
                    createStandbyVirtualDisplay(b)
                }
                withContext(Dispatchers.Main) {
                    if (created) {
                        enterViewMode()
                    } else {
                        Toast.makeText(
                            this@AgentService,
                            "创建虚拟桌面失败，请尝试在设置中重新连接后台权限",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "openVirtualDesktop failed: ${e.message}")
            }
        }
    }

    private fun createStandbyVirtualDisplay(b: PrivilegeBackend): Boolean {
        if (virtualDisplayManager?.isCreated == true) return true
        val vdm = VirtualDisplayManager(this@AgentService, b)
        val spec = resolveVirtualDisplaySize()
        val displayId = vdm.create(
            width = spec.width,
            height = spec.height,
            dpi = spec.dpi
        )
        return if (displayId != -1) {
            virtualDisplayManager = vdm
            webCreatedDisplay = true
            launchDefaultContentOnDisplay(displayId, b)
            true
        } else {
            vdm.destroy()
            false
        }
    }

    /**
     * Launch the user-configured default app on [displayId], falling back to the
     * secondary home launcher if none is configured or launching fails.
     */
    private fun launchDefaultContentOnDisplay(displayId: Int, b: PrivilegeBackend) {
        if (launchConfiguredDefaultApp(displayId, b)) return
        launchHomeOnDisplay(displayId)
    }

    /**
     * If a default virtual-display app is configured, attempt to launch it on [displayId].
     * Returns true if configured and launched successfully.
     */
    private fun launchConfiguredDefaultApp(displayId: Int, b: PrivilegeBackend): Boolean {
        val defaultPkg = if (::config.isInitialized) config.vdDefaultApp else ""
        if (defaultPkg.isBlank()) return false
        val result = AppLauncher(this, displayId, b).launchPackage(defaultPkg)
        if (result.packageName != null) {
            Log.i(TAG, "Launched default app $defaultPkg on display $displayId")
            return true
        }
        Log.w(
            TAG,
            "Failed to launch default app $defaultPkg on display $displayId (${result.description})"
        )
        return false
    }

    private fun isHomePackage(packageName: String): Boolean {
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val secondaryIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_SECONDARY_HOME)
            val homePackages = (
                packageManager.queryIntentActivities(homeIntent, 0) +
                packageManager.queryIntentActivities(secondaryIntent, 0)
            ).map { it.activityInfo.packageName }.toSet()
            packageName in homePackages
        } catch (_: Exception) {
            false
        }
    }

    /** Shared WebView used by browser_use and the visible browser viewer. */
    fun getBrowserManager(): WebViewBrowser? =
        if (::browserUseManager.isInitialized) browserUseManager else null

    fun getMcpServerStore(): McpServerStore? =
        if (::mcpServerStore.isInitialized) mcpServerStore else null

    fun getBrowserMcpServer(): BrowserMcpServer? =
        if (::browserMcpServer.isInitialized) browserMcpServer else null

    fun setBuiltinBrowserMcpEnabled(enabled: Boolean) {
        if (!::mcpServerStore.isInitialized || !::browserMcpServer.isInitialized) return
        mcpServerStore.setEnabled(McpServerStore.BUILTIN_BROWSER_NAME, enabled)
        if (enabled) {
            if (browserMcpServer.start()) {
                mcpServerStore.syncBuiltinBrowser(
                    browserMcpServer.endpointUrl(),
                    browserMcpServer.authToken,
                    browserMcpServer.toolNames()
                )
            }
        } else {
            browserMcpServer.stop()
        }
    }

    fun isOverlayActiveState(state: AgentState?): Boolean {
        return OverlayStatePolicy.isActive(state, displayState)
    }

    /**
     * Launch the secondary home/launcher on the given display so it's not blank.
     * Uses SECONDARY_HOME category — Android's designated launcher for non-default displays.
     */
    private fun launchHomeOnDisplay(displayId: Int) {
        try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_SECONDARY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val b = backend
            if (b is RemoteBackend) {
                val intentUri = homeIntent.toUri(Intent.URI_INTENT_SCHEME)
                b.startActivityOnDisplay(intentUri, displayId)
                Log.i(TAG, "Launched secondary home on display $displayId via backend")
            } else {
                val options = android.app.ActivityOptions.makeBasic()
                    .setLaunchDisplayId(displayId)
                startActivity(homeIntent, options.toBundle())
                Log.i(TAG, "Launched secondary home on display $displayId")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch home on display $displayId: ${e.message}")
            // Fallback: try regular home
            try {
                val fallbackIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                }
                val b = backend
                if (b is RemoteBackend) {
                    val intentUri = fallbackIntent.toUri(Intent.URI_INTENT_SCHEME)
                    b.startActivityOnDisplay(intentUri, displayId)
                    Log.i(TAG, "Launched home (fallback) on display $displayId via backend")
                } else {
                    val opts = android.app.ActivityOptions.makeBasic()
                        .setLaunchDisplayId(displayId)
                    startActivity(fallbackIntent, opts.toBundle())
                    Log.i(TAG, "Launched home (fallback) on display $displayId")
                }
            } catch (e2: Exception) {
                Log.w(TAG, "Failed to launch home fallback on display $displayId: ${e2.message}")
            }
        }
    }

    // ── Notification ────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Silly Girl Agent",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "AI phone control agent service" }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ASK,
                getString(R.string.notif_channel_ask),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.notif_channel_ask_desc)
                enableVibration(true)
            }
        )
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, ai.sillygirl.ui.ControlPanelActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Silly Girl")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
