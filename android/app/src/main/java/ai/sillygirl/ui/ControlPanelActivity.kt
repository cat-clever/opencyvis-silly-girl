package ai.sillygirl.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.text.format.DateUtils
import ai.sillygirl.db.ConversationEntity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import ai.sillygirl.BaseActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ai.sillygirl.AgentService
import ai.sillygirl.R
import ai.sillygirl.backend.SetupActivity
import ai.sillygirl.capture.ImageUtil
import ai.sillygirl.SettingsActivity
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.config.PermissionMode
import ai.sillygirl.config.ReasoningEffort
import ai.sillygirl.db.AppDatabase
import ai.sillygirl.db.ChatHistoryRepository
import ai.sillygirl.storage.ChatFileAttachmentManager
import ai.sillygirl.db.RoutineEntity
import ai.sillygirl.db.RoutineDao
import ai.sillygirl.db.SkillEntity
import ai.sillygirl.db.SkillRepository
import ai.sillygirl.db.BundledSkills
import ai.sillygirl.engine.AgentState
import ai.sillygirl.engine.ConversationMemoryExtraction
import ai.sillygirl.engine.SlashCommands
import ai.sillygirl.engine.context.ContextCompressionStore
import ai.sillygirl.llm.DeepSeekBalanceClient
import ai.sillygirl.sandbox.SandboxSettingsActivity
import ai.sillygirl.acp.AcpClient
import ai.sillygirl.acp.AcpConnectionState
import ai.sillygirl.acp.AcpConsoleActivity
import ai.sillygirl.acp.AcpServerRepository
import ai.sillygirl.acp.AcpSessionStore
import ai.sillygirl.acp.AcpSettingsActivity
import ai.sillygirl.terminal.TerminalActivity
import ai.sillygirl.voice.SherpaOnnxSpeechInputEngine
import ai.sillygirl.voice.VoiceInputController
import ai.sillygirl.voice.VoiceInputTestBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Main control panel activity — chat-style interface for instructions and agent status.
 * "View" button launches ViewActivity with SurfaceView rendering VD content.
 */
class ControlPanelActivity : BaseActivity() {

    companion object {
        private const val TAG = "ControlPanel"
        private const val REQUEST_RECORD_AUDIO = 2001
        private const val REQUEST_NOTIFICATIONS = 2002
        private const val REQUEST_LOCATION = 2003
        private const val REQUEST_SETUP = 1001

        const val EXTRA_OPEN_CONVERSATION_ID = "open_conversation_id"
        const val EXTRA_OPEN_CONVERSATION_TITLE = "open_conversation_title"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            uri?.let { loadPickedImage(it) }
        }
    private val pickFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (!uris.isNullOrEmpty()) {
                loadPickedFiles(uris)
            }
        }
    private var agentService: AgentService? = null
    private var bound = false
    private var setupLaunched = false
    private var stateCollectionJob: Job? = null
    private var stepResultCollectionJob: Job? = null
    private var stepScreenshotJob: Job? = null
    private var engineSubscriptionJob: Job? = null
    private lateinit var historyRepo: ChatHistoryRepository
    private lateinit var config: ConfigRepository
    private lateinit var skillRepository: SkillRepository

    // Views
    private lateinit var statusSubtitle: TextView
    private lateinit var statusDot: View
    private lateinit var acpEntryContainer: View
    private lateinit var acpStatusDot: View
    private var statusPulse: ObjectAnimator? = null
    private var apiStatusJob: Job? = null
    private var acpStatusJob: Job? = null
    private var acpCommandJob: Job? = null
    /** " · 余额 ¥12.34" appended after the header name for official DeepSeek. */
    private var balanceSuffix: String = ""
    private var balanceJob: Job? = null
    private lateinit var chatRecycler: RecyclerView
    private lateinit var chatAdapter: ChatAdapter
    private lateinit var conversationProgressRail: ConversationProgressRail
    private lateinit var inputBar: LinearLayout
    private lateinit var actionButtons: LinearLayout
    private lateinit var editInput: EditText
    private lateinit var btnSend: ImageButton
    private lateinit var btnVoiceInput: ImageButton
    private lateinit var btnPickFile: ImageButton
    private lateinit var btnPickImage: ImageButton
    private lateinit var imagePreviewContainer: LinearLayout
    private lateinit var imagePreview: ImageView
    private lateinit var filePreviewScroll: HorizontalScrollView
    private lateinit var filePreviewContainer: LinearLayout
    private lateinit var seekReasoningEffort: SeekBar
    private lateinit var textReasoningEffort: TextView
    private lateinit var textPermissionMode: TextView
    /** Temporary effort override; null follows the global setting. */
    private var reasoningOverride: ReasoningEffort? = null
    /** Temporary permission override; null follows the global setting. */
    private var permissionOverride: PermissionMode? = null
    /**
     * True once this screen has explicitly chosen follow/override. Lets the
     * service-connect callback push that choice instead of adopting a stale
     * override left by the previous conversation.
     */
    private var reasoningOverrideTouched = false
    /** Mirrors [reasoningOverrideTouched] for the permission chip. */
    private var permissionOverrideTouched = false
    /** Base64 JPEG of the image attached to the next message, if any. */
    private var pendingImageBase64: String? = null
    /** Files copied to `/var/sillygirl/shared/uploads` waiting to be sent with the next message. */
    private val pendingFiles = mutableListOf<ChatFileAttachmentManager.AttachedFile>()
    private lateinit var btnViewOp: Button
    private lateinit var btnStop: Button
    private lateinit var btnNewChat: ImageButton
    private lateinit var routinesContainer: ScrollView
    private lateinit var textGreeting: TextView
    private lateinit var labelRecent: TextView
    private lateinit var containerRecentRoutines: LinearLayout
    private lateinit var containerHomePixelPets: View
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var drawerPanel: View
    private lateinit var drawerSearch: EditText
    private lateinit var drawerSourceFilters: LinearLayout
    private lateinit var drawerEmpty: TextView
    private var drawerConversations: List<ConversationEntity> = emptyList()
    private lateinit var drawerFooterNormal: View
    private lateinit var drawerFooterManage: View
    private lateinit var btnDrawerSelectAll: TextView
    private lateinit var btnDrawerExtractMemory: TextView
    private lateinit var btnDrawerDeleteSelected: TextView
    private lateinit var drawerHistoryAdapter: DrawerHistoryAdapter
    private var isBatchExtractingMemory = false
    private lateinit var voiceInputController: VoiceInputController
    private lateinit var routineDao: RoutineDao
    private var voiceTestReceiverRegistered = false
    private var demoReceiverRegistered = false
    private var scrollPending = false
    private var lastInstruction: String? = null

    /** Conversation currently opened from the recent list; new turns append here. */
    private var continuingConversationId: Long? = null
    private var inConversationMode: Boolean = false
    /** Conversation requested before AgentService finished binding. */
    private var pendingOpenConversationId: Long? = null
    private var pendingOpenConversationTitle: String? = null

    private enum class ApiLink { CHECKING, ONLINE, OFFLINE }

    /** Reachability probe for the configured LLM base URL. */
    private val apiProbeClient by lazy {
        ai.sillygirl.network.HttpClientProvider.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** iOS-style category tints for routine / conversation avatars. */
    private val avatarTintRes = intArrayOf(
        R.color.home_tint_orange,
        R.color.home_tint_blue,
        R.color.home_tint_teal,
        R.color.home_tint_indigo,
        R.color.home_tint_pink,
        R.color.home_tint_green,
        R.color.home_tint_purple,
        R.color.home_tint_cyan,
        R.color.home_tint_red,
        R.color.home_tint_mint,
        R.color.home_tint_yellow,
        R.color.home_tint_brown,
        R.color.home_tint_gray,
    )

    private val demoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Switch active profile via broadcast
            val profileName = intent.getStringExtra("switch_profile")
            if (profileName != null) {
                val profileRepo = ai.sillygirl.config.ProfileRepository(context)
                val success = profileRepo.switchTo(profileName)
                Log.i(TAG, "switch_profile '$profileName' → $success")
                refreshIdleHeader()
                refreshBalanceHeader(force = true)
                return
            }
            // Set config directly via broadcast
            val setModel = intent.getStringExtra("set_model")
            if (setModel != null) {
                val cfg = ai.sillygirl.config.ConfigRepository(context)
                val key = intent.getStringExtra("set_key") ?: cfg.apiKey
                val url = intent.getStringExtra("set_url") ?: cfg.baseUrl
                val provider = intent.getStringExtra("set_provider") ?: cfg.apiProvider
                cfg.applyProfile(provider, key, setModel, url, "$provider/$setModel")
                Log.i(TAG, "set_config: provider=$provider model=$setModel url=$url key=${key.take(10)}…")
                refreshIdleHeader()
                refreshBalanceHeader(force = true)
                return
            }
            // Run VD POC test
            if (intent.hasExtra("run_vd_poc")) {
                Log.i(TAG, "Running LocalVdPoc test...")
                Thread {
                    val result = ai.sillygirl.backend.LocalVdPoc.test(context)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(context, result.takeLast(100), android.widget.Toast.LENGTH_LONG).show()
                    }
                }.start()
                return
            }
            // Start pairing service
            if (intent.hasExtra("start_pairing")) {
                Log.i(TAG, "Starting AdbPairingService from foreground")
                try {
                    context.startForegroundService(
                        ai.sillygirl.backend.AdbPairingService.startIntent(context))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start pairing service", e)
                }
                return
            }
            // Handle pairing code for wireless ADB testing
            val pairCode = intent.getStringExtra("pair_code")
            if (pairCode != null) {
                Log.i(TAG, "Received pairing code via broadcast: $pairCode")
                val connector = ai.sillygirl.backend.DirectConnector.lastInstance
                    ?: ai.sillygirl.backend.DirectConnector(context).also {
                        ai.sillygirl.backend.DirectConnector.lastInstance = it
                    }
                connector.submitPairingCode(pairCode)
                return
            }
            val text = intent.getStringExtra("demo") ?: return
            val delay = intent.getLongExtra("char_delay", 50L)
            Log.i(TAG, "Demo broadcast: typing '$text' then sending")
            editInput.text.clear()
            editInput.requestFocus()
            var index = 0
            val handler = editInput.handler ?: return
            val typeRunnable = object : Runnable {
                override fun run() {
                    if (index < text.length) {
                        editInput.append(text[index].toString())
                        index++
                        handler.postDelayed(this, delay)
                    } else {
                        handler.postDelayed({ btnSend.performClick() }, 500L)
                    }
                }
            }
            handler.postDelayed(typeRunnable, 300L)
        }
    }

    private val voiceTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val target = intent.getStringExtra(VoiceInputTestBridge.EXTRA_TARGET)
            if (target != VoiceInputTestBridge.TARGET_COMMAND &&
                target != VoiceInputTestBridge.TARGET_CONTROL_ANSWER
            ) return
            val result = intent.getStringExtra(VoiceInputTestBridge.EXTRA_RESULT) ?: return
            voiceInputController.injectFinalResult(result)
            Log.i(TAG, "Voice input injected target=$target text=$result")
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as? AgentService.AgentBinder)?.getService()
            agentService = service
            bound = true
            Log.i(TAG, "Bound to AgentService")
            // A choice made before the bind wins; otherwise pick up the
            // service's in-memory per-conversation override (e.g. after
            // configuration change).
            if (reasoningOverrideTouched) {
                service?.setConversationReasoningEffort(reasoningOverride)
            } else {
                reasoningOverride = service?.conversationReasoningEffort
            }
            refreshReasoningEffortControl()
            if (permissionOverrideTouched) {
                service?.setConversationPermissionMode(permissionOverride)
            } else {
                permissionOverride = service?.conversationPermissionMode
            }
            refreshPermissionModeControl()
            subscribeToEngineFlow()
            // Auto-launch setup if no backend available (standard flavor first launch)
            checkBackendAndPromptSetup(service)

            pendingOpenConversationId?.let { id ->
                val title = pendingOpenConversationTitle.orEmpty()
                pendingOpenConversationId = null
                pendingOpenConversationTitle = null
                openConversation(id, title)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            agentService = null
            bound = false
            engineSubscriptionJob?.cancel()
            stateCollectionJob?.cancel()
            stepResultCollectionJob?.cancel()
            stepScreenshotJob?.cancel()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_control_panel)

        // Keep the system bars in step with the warm home surface on pre-edge-to-edge
        // devices (Android 11–14); no-ops once the platform enforces edge-to-edge.
        @Suppress("DEPRECATION")
        window.statusBarColor = ContextCompat.getColor(this, R.color.home_background)
        @Suppress("DEPRECATION")
        window.navigationBarColor = ContextCompat.getColor(this, R.color.home_background)

        historyRepo = ChatHistoryRepository(this)
        config = ConfigRepository(this)
        skillRepository = SkillRepository(this)
        refreshEnabledSkills()

        // A history-detail "Continue" tap may cold-start this activity.
        intent.getLongExtra(EXTRA_OPEN_CONVERSATION_ID, -1L)
            .takeIf { it > 0 }
            ?.let { id ->
                pendingOpenConversationId = id
                pendingOpenConversationTitle = intent.getStringExtra(EXTRA_OPEN_CONVERSATION_TITLE)
            }

        // Bind views
        statusSubtitle = findViewById(R.id.text_status_subtitle)
        statusDot = findViewById(R.id.status_dot)
        findViewById<TextView>(R.id.text_status).apply {
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.soul_cd_switch)
            val ripple = TypedValue()
            if (theme.resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless, ripple, true
                )
            ) {
                foreground = ContextCompat.getDrawable(this@ControlPanelActivity, ripple.resourceId)
            }
            setOnClickListener {
                if (inConversationMode) {
                    openContextInspector()
                } else {
                    showSoulSwitcher()
                }
            }
        }
        statusSubtitle.apply {
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.metrics_cd_open)
            setOnClickListener { openContextInspector() }
        }
        refreshIdleHeader()
        chatRecycler = findViewById(R.id.recycler_chat)
        inputBar = findViewById(R.id.input_bar)
        actionButtons = findViewById(R.id.action_buttons)
        editInput = findViewById(R.id.edit_input)
        btnSend = findViewById(R.id.btn_send)
        btnVoiceInput = findViewById(R.id.btn_voice_input)
        btnViewOp = findViewById(R.id.btn_view_operation)
        btnStop = findViewById(R.id.btn_stop)
        btnNewChat = findViewById(R.id.btn_new_chat)
        btnPickFile = findViewById(R.id.btn_pick_file)
        btnPickImage = findViewById(R.id.btn_pick_image)
        imagePreviewContainer = findViewById(R.id.image_preview_container)
        imagePreview = findViewById(R.id.image_preview)
        filePreviewScroll = findViewById(R.id.file_preview_scroll)
        filePreviewContainer = findViewById(R.id.file_preview_container)
        seekReasoningEffort = findViewById(R.id.seek_reasoning_effort)
        textReasoningEffort = findViewById(R.id.text_reasoning_effort)
        textPermissionMode = findViewById(R.id.btn_permission_mode)
        textPermissionMode.setOnClickListener { cyclePermissionMode() }
        seekReasoningEffort.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val effort = reasoningEffortForIndex(progress)
                    // Dragging back to the global level drops the temporary
                    // override instead of pinning an identical value.
                    applyReasoningOverride(
                        if (effort == config.reasoningEffort) null else effort
                    )
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            }
        )
        refreshReasoningEffortControl()
        refreshPermissionModeControl()

        findViewById<ImageButton>(R.id.btn_input_tools).setOnClickListener {
            showAddMenu()
        }
        findViewById<TextView>(R.id.btn_slash_commands).setOnClickListener {
            toggleSlashMenu()
        }
        editInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                onComposerTextChanged(s?.toString().orEmpty())
            }
        })
        btnPickFile.setOnClickListener { pickFileLauncher.launch(arrayOf("*/*")) }
        btnPickImage.setOnClickListener { pickImageLauncher.launch("image/*") }
        findViewById<ImageButton>(R.id.btn_remove_image).setOnClickListener {
            clearPendingImage()
        }

        voiceInputController = VoiceInputController(
            SherpaOnnxSpeechInputEngine(this, downloadProgressListener = ::onAsrDownloadProgress),
            editTextTarget(editInput),
            object : VoiceInputController.Listener {
                override fun onListeningChanged(isListening: Boolean) {
                    btnVoiceInput.setImageResource(
                        if (isListening) R.drawable.ic_stop_rounded else R.drawable.ic_mic
                    )
                    btnVoiceInput.contentDescription = getString(
                        if (isListening) R.string.home_cd_stop_listening else R.string.home_cd_voice_input
                    )
                    btnVoiceInput.imageTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(
                            this@ControlPanelActivity,
                            if (isListening) R.color.home_status_error else R.color.home_on_surface_variant
                        )
                    )
                    btnVoiceInput.backgroundTintList = if (isListening) {
                        ColorStateList.valueOf(
                            ColorUtils.setAlphaComponent(
                                ContextCompat.getColor(this@ControlPanelActivity, R.color.home_status_error),
                                38
                            )
                        )
                    } else {
                        null
                    }
                    btnVoiceInput.isSelected = isListening
                }

                override fun onError(message: String) {
                    dismissAsrDownloadDialog()
                    Toast.makeText(this@ControlPanelActivity, message, Toast.LENGTH_SHORT).show()
                }
            }
        )
        registerVoiceTestReceiver()

        // Chat setup
        chatAdapter = ChatAdapter(
            onMessageLongClick = { message, view ->
                val popup = android.widget.PopupMenu(this, view)
                popup.menu.add(0, 1, 0, R.string.routine_longpress_copy)
                popup.menu.add(0, 2, 0, R.string.routine_longpress_save)
                popup.menu.add(0, 3, 0, R.string.routine_longpress_rerun)
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> {
                            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("instruction", message.text))
                            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                        }
                        2 -> showSaveRoutineDialog(message)
                        3 -> {
                            val service = agentService ?: return@setOnMenuItemClickListener true
                            val instruction = message.text.ifEmpty {
                                getString(R.string.home_image_only_instruction)
                            }
                            chatAdapter.addMessage(
                                ChatMessage(MessageType.USER_INPUT, message.text, imageBase64 = message.imageBase64)
                            )
                            showThinkingCycle()
                            ensureServiceStarted()
                            service.startAgent(instruction, imageBase64 = message.imageBase64)
                        }
                    }
                    true
                }
                popup.show()
            },
            onOptionSelected = { option -> submitQuestionOption(option) }
        )
        chatRecycler.layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        chatRecycler.adapter = chatAdapter
        conversationProgressRail = findViewById(R.id.conversation_progress_rail)
        conversationProgressRail.attach(chatRecycler) {
            chatAdapter.turnMarkers().map { marker ->
                ConversationProgressRail.Marker(marker.position, marker.preview)
            }
        }

        // Send button — start agent or submit answer
        btnSend.setOnClickListener {
            dismissFloatingMenu()
            val text = editInput.text.toString().trim()
            val imageBase64 = pendingImageBase64
            val attachedFiles = pendingFiles.toList()
            if (text.isEmpty() && imageBase64 == null && attachedFiles.isEmpty()) return@setOnClickListener

            // Claude-style built-in commands can also be typed and sent.
            if (imageBase64 == null && attachedFiles.isEmpty() && text.isNotEmpty() && handleTypedCommand(text)) {
                scrollChatToBottom()
                return@setOnClickListener
            }

            val service = agentService
            if (service == null) {
                Toast.makeText(this, "Service not connected", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val composedText = if (attachedFiles.isNotEmpty()) {
                ChatFileAttachmentManager.buildMessageWithAttachments(
                    userText = text,
                    files = attachedFiles,
                    headerLabel = getString(R.string.home_file_header),
                    filesOnlyInstruction = getString(R.string.home_file_only_instruction),
                )
            } else {
                text
            }

            val currentState = service.stateFlow?.value
            when (currentState) {
                is AgentState.WaitingForUser -> {
                    if (imageBase64 != null) {
                        Toast.makeText(this, R.string.home_image_start_only, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    chatAdapter.markAllQuestionsAnswered()
                    chatAdapter.addMessage(ChatMessage(MessageType.USER_ANSWER, composedText))
                    service.submitUserResponse(composedText)
                    editInput.text.clear()
                    clearPendingFiles(deleteFiles = false)
                    editInput.hint = getString(R.string.supplement_hint)
                }
                is AgentState.Running, is AgentState.Paused, is AgentState.WaitingForHandoff -> {
                    if (imageBase64 != null) {
                        Toast.makeText(this, R.string.home_image_start_only, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    chatAdapter.addMessage(ChatMessage(MessageType.USER_SUPPLEMENT, getString(R.string.supplement_prefix, composedText)))
                    service.submitUserSupplement(composedText)
                    editInput.text.clear()
                    clearPendingFiles(deleteFiles = false)
                    editInput.hint = getString(R.string.supplement_hint)
                }
                else -> {
                    // Check if backend is available before starting agent
                    val backendName = service.activeBackendName
                    if (backendName == null || backendName == "none") {
                        // No backend connected — launch setup wizard
                        setupLaunched = true
                        @Suppress("DEPRECATION")
                        startActivityForResult(
                            Intent(this, SetupActivity::class.java),
                            REQUEST_SETUP
                        )
                        return@setOnClickListener
                    }
                    // Check overlay permission before starting agent task
                    if (!android.provider.Settings.canDrawOverlays(this)) {
                        androidx.appcompat.app.AlertDialog.Builder(this)
                            .setTitle(R.string.overlay_permission_title)
                            .setMessage(R.string.overlay_permission_message)
                            .setPositiveButton(R.string.overlay_permission_grant) { _, _ ->
                                startActivity(
                                    Intent(
                                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        android.net.Uri.parse("package:$packageName")
                                    )
                                )
                            }
                            .setNegativeButton(R.string.routine_ai_dismiss_btn, null)
                            .show()
                    }
                    val instruction = composedText.ifEmpty { getString(R.string.home_image_only_instruction) }
                    val displayText = if (attachedFiles.isNotEmpty()) composedText else text
                    chatAdapter.addMessage(
                        ChatMessage(MessageType.USER_INPUT, displayText, imageBase64 = imageBase64)
                    )
                    ensureServiceStarted()
                    lastInstruction = instruction
                    val conversationId = continuingConversationId ?: service.currentConversationId
                    service.startAgent(instruction, conversationId, imageBase64)
                    editInput.text.clear()
                    clearPendingImage()
                    clearPendingFiles(deleteFiles = false)
                    btnViewOp.visibility = View.GONE
                    btnStop.visibility = View.VISIBLE
                    actionButtons.visibility = View.VISIBLE
                    hideRoutines()
                    showThinkingCycle()
                }
            }
            scrollChatToBottom()
        }

        editInput.setOnEditorActionListener { _, actionId, event ->
            val enterPressed = event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
                event.action == android.view.KeyEvent.ACTION_DOWN
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND || enterPressed) {
                btnSend.performClick()
                true
            } else {
                false
            }
        }
        btnVoiceInput.setOnClickListener {
            if (voiceInputController.isListening) {
                voiceInputController.stop()
            } else if (ensureRecordAudioPermission()) {
                voiceInputController.start()
            }
        }

        findViewById<ImageButton>(R.id.btn_schedule).setOnClickListener {
            startActivity(Intent(this, ScheduleListActivity::class.java))
        }

        findViewById<ImageButton>(R.id.btn_agent).setOnClickListener {
            startActivity(Intent(this, AgentHubActivity::class.java))
        }

        findViewById<ImageButton>(R.id.btn_virtual_display).setOnClickListener {
            val service = agentService
            if (service != null) {
                service.openVirtualDesktop()
            } else {
                ensureServiceStarted()
            }
        }

        findViewById<ImageButton>(R.id.btn_browser).setOnClickListener {
            startActivity(Intent(this, BrowserActivity::class.java))
        }

        findViewById<ImageButton>(R.id.btn_sandbox).apply {
            setOnClickListener {
                startActivity(Intent(this@ControlPanelActivity, TerminalActivity::class.java))
            }
            setOnLongClickListener {
                startActivity(Intent(this@ControlPanelActivity, SandboxSettingsActivity::class.java))
                true
            }
        }

        acpEntryContainer = findViewById(R.id.acp_entry_container)
        acpStatusDot = findViewById(R.id.acp_status_dot)
        findViewById<ImageButton>(R.id.btn_acp).apply {
            setOnClickListener {
                startActivity(Intent(this@ControlPanelActivity, AcpConsoleActivity::class.java))
            }
            setOnLongClickListener {
                startActivity(Intent(this@ControlPanelActivity, AcpSettingsActivity::class.java))
                true
            }
        }
        updateAcpEntryVisibility()

        setupDrawer()

        btnNewChat.setOnClickListener { startNewChat() }

        // Routines (idle state)
        routinesContainer = findViewById(R.id.routines_container)
        textGreeting = findViewById(R.id.text_greeting)
        labelRecent = findViewById(R.id.label_recent)
        containerRecentRoutines = findViewById(R.id.container_recent_routines)
        containerHomePixelPets = findViewById(R.id.container_home_pixel_pets)

        routineDao = AppDatabase.getInstance(this).routineDao()
        scope.launch {
            withContext(Dispatchers.IO) {
                if (routineDao.getCount() == 0) {
                    AppDatabase.ensureBuiltinRoutines(this@ControlPanelActivity)
                }
            }
        }

        // View/Resume button — context-dependent
        btnViewOp.setOnClickListener {
            val service = agentService ?: return@setOnClickListener
            val currentState = service.stateFlow?.value
            if (currentState is AgentState.Paused) {
                // Resume the paused agent
                service.resumeAgent()
            } else {
                // View operation — launch ViewActivity with SurfaceView
                service.enterViewMode()
            }
        }

        // Stop agent
        btnStop.setOnClickListener { stopAgent() }

        // Start and bind AgentService
        ensureServiceStarted()

        // Show routines on idle
        if (pendingOpenConversationId == null) {
            scope.launch {
                val recent = historyRepo.getRecentConversations(1)
                if (recent.isEmpty()) {
                    chatAdapter.addMessage(ChatMessage(MessageType.SYSTEM, "Ready. Enter an instruction to start."))
                }
                showHomepage()
            }
        }

        // Start OverlayService so the floating pill is available when the user
        // backgrounds Silly Girl with an active agent.
        startService(Intent(this, ai.sillygirl.OverlayService::class.java))

        // Request notification permission on Android 13+
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS
            )
        }

        // Handle ask_user notification tap from cold start.
        if (intent.getBooleanExtra(AgentService.EXTRA_FOCUS_ASK, false)) {
            chatRecycler.post { scrollChatToBottom() }
        }
    }

    override fun onDestroy() {
        engineSubscriptionJob?.cancel()
        stateCollectionJob?.cancel()
        stepResultCollectionJob?.cancel()
        stepScreenshotJob?.cancel()
        apiStatusJob?.cancel()
        acpStatusJob?.cancel()
        acpCommandJob?.cancel()
        balanceJob?.cancel()
        stopStatusPulse()
        voiceInputController.destroy()
        if (voiceTestReceiverRegistered) {
            unregisterReceiver(voiceTestReceiver)
            voiceTestReceiverRegistered = false
        }
        if (demoReceiverRegistered) {
            unregisterReceiver(demoReceiver)
            demoReceiverRegistered = false
        }
        if (bound) {
            unbindService(connection)
            bound = false
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun checkBackendAndPromptSetup(service: AgentService?) {
        // Delay check to allow backend detection to complete
        scope.launch {
            kotlinx.coroutines.delay(3000)
            val backendName = service?.activeBackendName
            if (backendName == null || backendName == "none") {
                // No backend — launch setup wizard on first run
                val prefs = getSharedPreferences("sillygirl_config", MODE_PRIVATE)
                val setupDismissed = prefs.getBoolean("setup_dismissed", false)
                if (!setupDismissed && !setupLaunched) {
                    Log.i(TAG, "No backend detected, launching SetupActivity")
                    setupLaunched = true
                    withContext(Dispatchers.Main) {
                        @Suppress("DEPRECATION")
                        startActivityForResult(
                            Intent(this@ControlPanelActivity, SetupActivity::class.java),
                            REQUEST_SETUP
                        )
                    }
                }
            }
        }
    }

    private fun ensureRecordAudioPermission(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            return true
        }
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_RECORD_AUDIO)
        Toast.makeText(this, "Microphone permission is required", Toast.LENGTH_SHORT).show()
        return false
    }

    private fun registerVoiceTestReceiver() {
        val filter = IntentFilter(VoiceInputTestBridge.ACTION)
        val demoFilter = IntentFilter("ai.sillygirl.TEST")
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(voiceTestReceiver, filter, RECEIVER_NOT_EXPORTED)
            registerReceiver(demoReceiver, demoFilter, RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(voiceTestReceiver, filter)
            registerReceiver(demoReceiver, demoFilter)
        }
        voiceTestReceiverRegistered = true
        demoReceiverRegistered = true
    }

    private fun editTextTarget(editText: EditText): VoiceInputController.TextTarget =
        object : VoiceInputController.TextTarget {
            override fun getText(): String = editText.text.toString()
            override fun setText(text: String) {
                editText.setText(text)
                editText.setSelection(editText.text.length)
            }
        }

    // ── ASR model download progress ─────────────────────────────────────

    private var asrDownloadDialog: android.app.AlertDialog? = null
    private var asrDownloadProgressBar: android.widget.ProgressBar? = null

    private fun onAsrDownloadProgress(bytesRead: Long, totalBytes: Long) {
        if (asrDownloadDialog == null) {
            val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                isIndeterminate = totalBytes <= 0
                max = 100
                setPadding(48, 32, 48, 16)
            }
            asrDownloadProgressBar = bar
            asrDownloadDialog = android.app.AlertDialog.Builder(this)
                .setTitle("Downloading speech model…")
                .setMessage("~30 MB")
                .setView(bar)
                .setCancelable(false)
                .show()
        }
        if (totalBytes > 0) {
            asrDownloadProgressBar?.isIndeterminate = false
            asrDownloadProgressBar?.progress = ((bytesRead * 100) / totalBytes).toInt()
        }
        if (totalBytes > 0 && bytesRead >= totalBytes) {
            dismissAsrDownloadDialog()
        }
    }

    private fun dismissAsrDownloadDialog() {
        asrDownloadDialog?.dismiss()
        asrDownloadDialog = null
        asrDownloadProgressBar = null
    }

    private fun ensureServiceStarted() {
        val intent = Intent(this, AgentService::class.java)
        startForegroundService(intent)
        if (!bound) {
            bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }
    }

    private fun stopAgent() {
        agentService?.stopAgent()
        actionButtons.visibility = View.GONE
        chatAdapter.addMessage(ChatMessage(MessageType.SYSTEM, "Agent stopped"))
        scrollChatToBottom()
    }

    // ── State collection ───────────────────────────────────────────────

    /**
     * Subscribe to AgentService.engineFlow and re-bind state collectors
     * each time a new AgentEngine is created. Multi-subscriber StateFlow
     * means we no longer fight OverlayService for the same callback slot.
     */
    private fun subscribeToEngineFlow() {
        engineSubscriptionJob?.cancel()
        val service = agentService ?: return
        engineSubscriptionJob = scope.launch {
            service.engineFlow.collect { engine ->
                if (engine != null) {
                    collectStateUpdates()
                    loadActiveConversationIfNeeded(service)
                } else {
                    stateCollectionJob?.cancel()
                    stepResultCollectionJob?.cancel()
                    stepScreenshotJob?.cancel()
                }
            }
        }
    }

    private fun collectStateUpdates() {
        stateCollectionJob?.cancel()
        stepResultCollectionJob?.cancel()
        stepScreenshotJob?.cancel()

        stateCollectionJob = agentService?.stateFlow?.let { flow ->
            scope.launch {
                flow.collect { state ->
                    withContext(Dispatchers.Main) { onStateChanged(state) }
                }
            }
        }

        stepResultCollectionJob = agentService?.stepResultFlow?.let { flow ->
            scope.launch {
                flow.collect { result ->
                    withContext(Dispatchers.Main) {
                    if (config.debugMode) {
                        val prefix = if (result.success) "" else "[FAIL] "
                        val msg = "[Step ${result.step}] ${prefix}${result.actionType}: ${result.detail}"
                        chatAdapter.addMessage(ChatMessage(MessageType.AGENT_STATUS, msg))
                        if (!result.debugInfo.isNullOrBlank()) {
                            chatAdapter.addMessage(
                                ChatMessage(
                                    MessageType.AGENT_DEBUG,
                                    "[LLM]\n${result.debugInfo}"
                                )
                            )
                        }
                    } else if (!result.completed) {
                        // Show each tool call in the transcript as it happens,
                        // so the turn is not just an empty gap until the final
                        // result. The cycle row stays pinned below these rows.
                        chatAdapter.addToolCall(
                            ChatMessage(
                                MessageType.AGENT_TOOL,
                                ToolCallPayload.encode(result)
                            )
                        )
                        val userMsg = formatCycleStatus("Executing: ${result.actionType}")
                        if (!chatAdapter.hasCycle()) {
                            chatAdapter.startCycle()
                        }
                        chatAdapter.updateCycleText(userMsg)
                    }

                    if (result.completed) {
                        val summary = when (result.actionType) {
                            "finish" -> result.thought.trim().ifEmpty { "✅ ${getString(R.string.notif_task_completed)}" }
                            "fail" -> "❌ ${getString(R.string.task_failed, result.detail.removePrefix("Task failed: "))}"
                            "max_steps" -> "⚠️ ${getString(R.string.task_max_steps, result.step)}"
                            "error" -> "❌ ${getString(R.string.task_error, result.detail)}"
                            else -> "✅ ${getString(R.string.task_complete_step, result.step)}"
                        }
                        if (config.debugMode) {
                            chatAdapter.addMessage(ChatMessage(MessageType.AGENT_RESULT, summary))
                        } else {
                            chatAdapter.convertCycleToResult(summary)
                        }
                        if (result.actionType == "finish" &&
                            result.suggestedRoutineName != null &&
                            result.suggestedRoutineIcon != null) {
                            showRoutineSuggestionCard(
                                result.suggestedRoutineName,
                                result.suggestedRoutineIcon,
                                lastInstruction ?: ""
                            )
                        }
                    }
                    scrollChatToBottom()
                    }
                }
            }
        }
        stepScreenshotJob = agentService?.stepScreenshotFlow?.let { flow ->
            scope.launch {
                flow.collect { saved ->
                    withContext(Dispatchers.Main) {
                        if (saved.conversationId == agentService?.currentConversationId) {
                            chatAdapter.addInlineMessage(
                                ChatMessage(
                                    MessageType.AGENT_SCREENSHOT,
                                    "",
                                    imagePath = saved.path
                                )
                            )
                            scrollChatToBottom()
                        }
                    }
                }
            }
        }
    }

    private fun onStateChanged(state: AgentState) {
        when (state) {
            is AgentState.Idle -> {
                stopCycleAnimation()
                refreshIdleHeader()
                // Virtual display already has a dedicated top-bar entry, so hide the
                // bottom action bar completely once the task is idle.
                actionButtons.visibility = View.GONE
                btnViewOp.visibility = View.GONE
                btnStop.visibility = View.GONE
                editInput.hint = getString(R.string.home_input_hint)
                editInput.isEnabled = true
                // Show routines if no active conversation and nothing was sent.
                // A just-sent user message must keep the transcript visible: the
                // new engine emits Idle before it persists currentConversationId,
                // and flipping back to the homepage here made the user wait for
                // the first Running state (~1.2s VD settle) to see the chat again.
                if (agentService?.currentConversationId == null &&
                    !chatAdapter.hasUserMessage()) {
                    showHomepage()
                }
            }
            is AgentState.Running -> {
                hideRoutines()
                setHeaderText(
                    if (config.debugMode) {
                        getString(R.string.home_status_running_steps, state.step, config.maxSteps)
                    } else {
                        getString(R.string.home_status_running)
                    }
                )
                if (config.debugMode) {
                    chatAdapter.updateLastAgentStatus(state.thought)
                } else {
                    showThinkingCycle(formatCycleStatus(state.thought))
                }
                scrollChatToBottom()
                actionButtons.visibility = View.VISIBLE
                btnViewOp.visibility = View.GONE
                btnStop.visibility = View.VISIBLE
                editInput.hint = getString(R.string.supplement_hint)
                editInput.isEnabled = true
            }
            is AgentState.Paused -> {
                setHeaderText(getString(R.string.home_status_paused))
                actionButtons.visibility = View.VISIBLE
                btnViewOp.visibility = View.VISIBLE
                btnViewOp.text = getString(R.string.home_action_resume)
                btnViewOp.isEnabled = true
                btnStop.visibility = View.VISIBLE
                editInput.hint = getString(R.string.supplement_hint)
                editInput.isEnabled = true
            }
            is AgentState.Error -> {
                stopCycleAnimation()
                setHeaderText(getString(R.string.home_status_error))
                chatAdapter.addMessage(ChatMessage(MessageType.AGENT_RESULT, "Error: ${state.message}"))
                actionButtons.visibility = View.GONE
                btnViewOp.visibility = View.GONE
                btnStop.visibility = View.GONE
                editInput.isEnabled = true
                scrollChatToBottom()
            }
            is AgentState.WaitingForUser -> {
                stopCycleAnimation()
                setHeaderText(getString(R.string.home_status_waiting_answer))
                chatAdapter.addMessage(
                    ChatMessage(
                        MessageType.AGENT_QUESTION,
                        state.question,
                        options = state.options,
                        questions = state.questions
                    )
                )
                editInput.hint = getString(R.string.vd_hint_answer)
                editInput.isEnabled = true
                actionButtons.visibility = View.VISIBLE
                btnViewOp.visibility = View.GONE
                btnStop.visibility = View.VISIBLE
                scrollChatToBottom()
            }
            is AgentState.WaitingForHandoff -> {
                stopCycleAnimation()
                setHeaderText(getString(R.string.home_status_waiting_handoff))
                chatAdapter.addMessage(
                    ChatMessage(
                        MessageType.AGENT_STATUS,
                        getString(R.string.handoff_sensitive_input, state.reason)
                    )
                )
                editInput.hint = getString(R.string.handoff_waiting_hint)
                editInput.isEnabled = true
                actionButtons.visibility = View.VISIBLE
                btnViewOp.visibility = View.GONE
                btnStop.visibility = View.VISIBLE
                scrollChatToBottom()
            }
        }
    }

    private fun submitQuestionOption(option: String) {
        val service = agentService ?: return
        if (service.stateFlow?.value !is AgentState.WaitingForUser) return
        chatAdapter.markAllQuestionsAnswered()
        chatAdapter.addMessage(ChatMessage(MessageType.USER_ANSWER, option))
        service.submitUserResponse(option)
        editInput.text.clear()
        editInput.hint = getString(R.string.supplement_hint)
        scrollChatToBottom()
    }

    private fun formatCycleStatus(thought: String): String {
        val raw = thought.trim()
        if (raw.isEmpty()) return getString(R.string.home_status_running)
        return when {
            raw == "Thinking..." -> getString(R.string.cycle_status_thinking)
            raw == "Waiting..." -> getString(R.string.cycle_status_waiting)
            raw == "Capturing screenshot..." -> getString(R.string.cycle_status_capturing)
            raw == "Waiting for permission..." -> getString(R.string.cycle_status_waiting_permission)
            raw == "Compressing context..." || raw == "Compacting context..." ->
                getString(R.string.cycle_status_compacting)
            raw == "Delegating to sub agent..." -> getString(R.string.cycle_status_subagent)
            raw.startsWith("Running: ") -> {
                val cmd = raw.removePrefix("Running: ").trim()
                getString(R.string.cycle_status_command, cmd.ifEmpty { "shell" })
            }
            raw.startsWith("Running ") && raw.endsWith("tool calls...") ->
                getString(R.string.cycle_status_tools)
            raw.startsWith("Executing: ") -> {
                val actionName = raw.removePrefix("Executing: ").trim()
                val label = getString(ToolCallUi.titleRes(actionName))
                getString(R.string.cycle_status_tool, label)
            }
            raw.startsWith("Browser: ") -> {
                val label = getString(ToolCallUi.titleRes("browser_use"))
                getString(R.string.cycle_status_tool, label)
            }
            else -> raw
        }
    }

    private fun showThinkingCycle(text: String = getString(R.string.home_status_running)) {
        if (config.debugMode) return
        if (!chatAdapter.hasCycle()) {
            chatAdapter.startCycle()
        }
        chatAdapter.updateCycleText(text)
        scrollChatToBottom()
    }

    private fun stopCycleAnimation() {
        chatAdapter.removeCycle()
    }

    /** Updates only the status text; the short bar tracks API reachability. */
    private fun setHeaderText(text: String) {
        statusSubtitle.text = text
    }

    /** Idle: show the current model only (no "Ready" label). */
    private fun refreshIdleHeader() {
        refreshSoulHeader()
        if (continuingConversationId != null) return
        statusSubtitle.text = config.model.trim()
    }

    private fun refreshSoulHeader() {
        ai.sillygirl.soul.SoulStore.refreshCache(this)
        val name = ai.sillygirl.soul.SoulStore.cachedMetadata.value.name
            .ifBlank { getString(R.string.app_name) }
        val title = if (inConversationMode) name else "$name ▾"
        findViewById<TextView>(R.id.text_status)?.apply {
            text = if (balanceSuffix.isEmpty()) title else "$title · $balanceSuffix"
            contentDescription = getString(
                if (inConversationMode) R.string.metrics_cd_open else R.string.soul_cd_switch
            )
        }
    }

    private fun showSoulSwitcher() {
        scope.launch(Dispatchers.Main) {
            val (souls, activeId) = withContext(Dispatchers.IO) {
                ai.sillygirl.soul.SoulStore.ensureExists(this@ControlPanelActivity)
                ai.sillygirl.soul.SoulStore.listSouls(this@ControlPanelActivity) to
                    ai.sillygirl.soul.SoulStore.activeSoulId(this@ControlPanelActivity)
            }
            if (isFinishing || isDestroyed) return@launch
            if (souls.isEmpty()) {
                startActivity(Intent(this@ControlPanelActivity, SoulSettingsActivity::class.java))
                return@launch
            }
            val labels = souls.map { entry ->
                val rawIcon = entry.file.metadata.icon
                val emoji = if (rawIcon.isEmpty() || ai.sillygirl.soul.SoulIcon.isDataUri(rawIcon)) {
                    ai.sillygirl.soul.SoulMetadata.DISPLAY_EMOJI
                } else {
                    rawIcon
                }
                val displayName = entry.file.metadata.name.ifBlank { entry.id }
                "$emoji  $displayName"
            }.toTypedArray()
            val checkedIndex = souls.indexOfFirst { it.id == activeId }.coerceAtLeast(0)

            androidx.appcompat.app.AlertDialog.Builder(this@ControlPanelActivity)
                .setTitle(R.string.soul_switch_title)
                .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                    val chosen = souls.getOrNull(which) ?: return@setSingleChoiceItems
                    dialog.dismiss()
                    if (chosen.id == activeId) return@setSingleChoiceItems
                    scope.launch(Dispatchers.Main) {
                        withContext(Dispatchers.IO) {
                            ai.sillygirl.soul.SoulStore.selectSoul(this@ControlPanelActivity, chosen.id)
                        }
                        if (isFinishing || isDestroyed) return@launch
                        refreshSoulHeader()
                        Toast.makeText(
                            this@ControlPanelActivity,
                            getString(R.string.soul_switched, chosen.file.metadata.name.ifBlank { chosen.id }),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                .setNeutralButton(R.string.soul_manage_all) { _, _ ->
                    startActivity(Intent(this@ControlPanelActivity, SoulSettingsActivity::class.java))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /**
     * Appends the DeepSeek account balance after the header name when the
     * active endpoint is DeepSeek's official API. Silently does nothing for
     * other providers, proxies, or an unset API key.
     */
    private fun refreshBalanceHeader(force: Boolean = false) {
        balanceJob?.cancel()
        val baseUrl = config.baseUrl
        val apiKey = config.apiKey
        if (!DeepSeekBalanceClient.isOfficialEndpoint(baseUrl) || apiKey.isBlank()) {
            if (balanceSuffix.isNotEmpty()) {
                balanceSuffix = ""
                refreshSoulHeader()
            }
            return
        }
        balanceJob = scope.launch {
            val balance = DeepSeekBalanceClient.fetch(apiKey, baseUrl, force)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val suffix = balance?.let {
                    getString(R.string.account_balance_suffix, it.display())
                }.orEmpty()
                if (balanceSuffix != suffix) {
                    balanceSuffix = suffix
                    refreshSoulHeader()
                }
            }
        }
    }

    private fun renderApiLink(state: ApiLink) {
        val colorRes = when (state) {
            ApiLink.ONLINE -> R.color.home_status_running
            ApiLink.OFFLINE -> R.color.home_status_error
            ApiLink.CHECKING -> R.color.home_on_surface_muted
        }
        statusDot.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, colorRes)
        )
        when (state) {
            ApiLink.ONLINE -> startStatusPulse()
            ApiLink.OFFLINE -> {
                stopStatusPulse()
                statusDot.alpha = 1f
            }
            ApiLink.CHECKING -> {
                stopStatusPulse()
                statusDot.alpha = 0.45f
            }
        }
    }

    private fun startStatusPulse() {
        if (statusPulse?.isRunning == true) return
        statusDot.alpha = 1f
        statusPulse = ObjectAnimator.ofFloat(statusDot, View.ALPHA, 1f, 0.3f).apply {
            duration = 750L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopStatusPulse() {
        statusPulse?.cancel()
        statusPulse = null
        statusDot.alpha = 1f
    }

    /** Polls the configured LLM base URL while the screen is resumed. */
    private fun startApiStatusMonitor() {
        apiStatusJob?.cancel()
        apiStatusJob = scope.launch {
            var firstCheck = true
            while (isActive) {
                if (firstCheck) {
                    withContext(Dispatchers.Main) { renderApiLink(ApiLink.CHECKING) }
                    firstCheck = false
                }
                val online = probeApiBaseUrl()
                withContext(Dispatchers.Main) {
                    renderApiLink(if (online) ApiLink.ONLINE else ApiLink.OFFLINE)
                }
                delay(20_000L)
            }
        }
    }

    /** Any HTTP response counts as reachable; connection/timeout errors do not. */
    private suspend fun probeApiBaseUrl(): Boolean = withContext(Dispatchers.IO) {
        val raw = config.baseUrl.trim()
        if (raw.isEmpty()) return@withContext false
        try {
            val request = Request.Builder().url(raw).head().build()
            apiProbeClient.newCall(request).execute().use { true }
        } catch (_: Exception) {
            false
        }
    }

    private fun updateAcpEntryVisibility(
        hasServer: Boolean = AcpServerRepository(this).getActiveOrFirst() != null,
    ) {
        if (isFinishing || isDestroyed) return
        acpEntryContainer.visibility = if (hasServer) View.VISIBLE else View.GONE
    }

    /** Polls the configured ACP server (e.g. `agy acp` bridge) while the screen is resumed. */
    private fun startAcpStatusMonitor() {
        acpStatusJob?.cancel()
        val repo = AcpServerRepository(this)
        val initialServer = repo.getActiveOrFirst()
        updateAcpEntryVisibility(initialServer != null)
        if (initialServer == null) {
            renderAcpOnline(false)
            return
        }
        acpStatusJob = scope.launch {
            while (isActive) {
                val server = repo.getActiveOrFirst()
                if (server == null) {
                    withContext(Dispatchers.Main) {
                        updateAcpEntryVisibility(false)
                        renderAcpOnline(false)
                    }
                    break
                } else {
                    withContext(Dispatchers.Main) { updateAcpEntryVisibility(true) }
                    if (AcpSessionStore.matches(server)) {
                        val sessionState = AcpSessionStore.session?.state?.value
                        if (sessionState == AcpConnectionState.CONNECTED ||
                            sessionState == AcpConnectionState.BUSY
                        ) {
                            withContext(Dispatchers.Main) { renderAcpOnline(true) }
                        }
                    }
                    val online = AcpClient.checkOnline(server, apiProbeClient)
                    withContext(Dispatchers.Main) { renderAcpOnline(online) }
                }
                delay(20_000L)
            }
        }
    }

    private fun renderAcpOnline(online: Boolean) {
        acpStatusDot.setBackgroundResource(
            if (online) R.drawable.bg_acp_status_dot_online
            else R.drawable.bg_acp_status_dot_offline
        )
    }

    /** Stable colourful avatar tint for a conversation, iOS system colours. */
    private fun avatarTintFor(key: String): Int {
        var hash = 0
        for (ch in key) hash = 31 * hash + ch.code
        val res = avatarTintRes[(hash and Int.MAX_VALUE) % avatarTintRes.size]
        return ContextCompat.getColor(this, res)
    }

    private fun applyAvatarTint(view: View, color: Int) {
        // 46 / 255 ≈ 18%, matching the category circles in the reference design.
        view.backgroundTintList = ColorStateList.valueOf(
            ColorUtils.setAlphaComponent(color, 46)
        )
        if (view is ImageView) {
            view.imageTintList = ColorStateList.valueOf(color)
        }
    }

    /** Load messages from DB if an active conversation exists but chat is empty (e.g. IM-started task). */
    private fun loadActiveConversationIfNeeded(service: AgentService) {
        val convId = service.currentConversationId ?: return
        if (chatAdapter.itemCount > 1) return // already loaded
        scope.launch {
            val messages = historyRepo.getMessages(convId)
            if (messages.isEmpty()) return@launch
            withContext(Dispatchers.Main) {
                messages.forEach { entity ->
                    val type = try { MessageType.valueOf(entity.type) } catch (_: Exception) { MessageType.SYSTEM }
                    chatAdapter.addMessage(
                        ChatMessage(
                            type,
                            entity.text,
                            entity.timestamp,
                            imagePath = entity.imagePath
                        )
                    )
                }
                hideRoutines()
                scrollChatToBottom()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val openId = intent.getLongExtra(EXTRA_OPEN_CONVERSATION_ID, -1L)
        if (openId > 0) {
            val title = intent.getStringExtra(EXTRA_OPEN_CONVERSATION_TITLE).orEmpty()
            if (agentService != null) {
                openConversation(openId, title)
            } else {
                pendingOpenConversationId = openId
                pendingOpenConversationTitle = title
            }
        }
        if (intent.getBooleanExtra(AgentService.EXTRA_FOCUS_ASK, false)) {
            scrollChatToBottom()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SETUP) {
            setupLaunched = false
            if (resultCode == SetupActivity.RESULT_BACKEND_READY) {
                Toast.makeText(this, "Backend ready!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_LOCATION) {
            val routine = pendingGeofenceRoutine ?: return
            pendingGeofenceRoutine = null
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                showGeofenceLocationDialog(routine)
            } else {
                Toast.makeText(this, R.string.schedule_perm_location_denied, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()

        // Skills can be installed/toggled from Settings while we are away.
        skillsChecked = false
        refreshEnabledSkills()
        // The global reasoning setting may have changed in Settings.
        refreshReasoningEffortControl()
        // The global default permission may have changed in Settings.
        refreshPermissionModeControl()
        // Soul name may have changed in Settings -> Soul.
        refreshSoulHeader()
        // Provider/profile may have changed while we were in Settings.
        refreshBalanceHeader()
        // Homepage recent conversation count may have changed in Settings.
        if (routinesContainer.visibility == View.VISIBLE) {
            showHomepage()
        }

        // Re-check backend on resume — handles case where user enabled wireless debugging
        // while we were in the background (SetupActivity may have been destroyed)
        val service = agentService
        if (service != null) {
            val backendName = service.activeBackendName
            if (backendName == null || backendName == "none") {
                val shizukuPresent =
                    ai.sillygirl.backend.ShizukuConnector.status() !=
                        ai.sillygirl.backend.ShizukuStatus.UNAVAILABLE
                if (shizukuPresent || ai.sillygirl.backend.SetupStateDetector.isWirelessDebuggingEnabled(this)) {
                    scope.launch {
                        Log.i(TAG, "A privilege backend is available, retrying detection...")
                        val success = service.retryBackendDetection()
                        if (success) {
                            Log.i(TAG, "Backend reconnected on resume")
                            setupLaunched = false
                        } else if (!setupLaunched) {
                            Log.i(TAG, "Retry failed, launching SetupActivity")
                            setupLaunched = true
                            @Suppress("DEPRECATION")
                            startActivityForResult(
                                Intent(this@ControlPanelActivity, SetupActivity::class.java),
                                REQUEST_SETUP
                            )
                        }
                    }
                }
            }
        }

        // Refresh routines if idle
        val state = agentService?.stateFlow?.value
        if (state is AgentState.Idle || state == null) {
            refreshIdleHeader()
            if (agentService?.currentConversationId == null && !chatAdapter.hasUserMessage()) {
                showHomepage()
            }
        }

        startApiStatusMonitor()
        startAcpStatusMonitor()
    }

    override fun onPause() {
        super.onPause()
        dismissFloatingMenu()
        apiStatusJob?.cancel()
        apiStatusJob = null
        acpStatusJob?.cancel()
        acpStatusJob = null
        stopStatusPulse()
    }

    private fun getGreeting(): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when {
            hour < 12 -> getString(R.string.greeting_morning)
            hour < 14 -> getString(R.string.greeting_noon)
            hour < 18 -> getString(R.string.greeting_afternoon)
            else -> getString(R.string.greeting_evening)
        }
    }

    /** Sets up the DeepSeek-style left drawer: history on top, settings at the bottom. */
    private fun setupDrawer() {
        drawerLayout = findViewById(R.id.drawer_layout)
        drawerPanel = findViewById(R.id.drawer_panel)
        drawerSearch = findViewById(R.id.edit_drawer_search)
        drawerSourceFilters = findViewById(R.id.container_drawer_source_filters)
        drawerEmpty = findViewById(R.id.text_drawer_empty)
        drawerFooterNormal = findViewById(R.id.drawer_footer_normal)
        drawerFooterManage = findViewById(R.id.drawer_footer_manage)
        btnDrawerSelectAll = findViewById(R.id.btn_drawer_select_all)
        btnDrawerExtractMemory = findViewById(R.id.btn_drawer_extract_memory)
        btnDrawerDeleteSelected = findViewById(R.id.btn_drawer_delete_selected)

        // The drawer covers 4/5 of the screen; the home stays visible on the right.
        val screenWidth = windowManager.currentWindowMetrics.bounds.width()
        drawerPanel.layoutParams = drawerPanel.layoutParams.apply {
            width = (screenWidth * 0.8f).toInt()
        }
        drawerLayout.setScrimColor(android.graphics.Color.TRANSPARENT)
        drawerLayout.setDrawerElevation(0f)

        drawerHistoryAdapter = DrawerHistoryAdapter(
            this,
            onClick = { conversation ->
                drawerLayout.closeDrawer(drawerPanel, false)
                openConversation(conversation)
            },
            onLongClick = { conversation -> showConversationMenu(conversation) },
            onSelectionChanged = { _, _ -> updateDrawerManageActions() }
        )
        findViewById<RecyclerView>(R.id.recycler_drawer_history).apply {
            layoutManager = LinearLayoutManager(this@ControlPanelActivity)
            adapter = drawerHistoryAdapter
        }

        findViewById<ImageButton>(R.id.btn_menu).setOnClickListener {
            drawerLayout.openDrawer(drawerPanel)
        }
        findViewById<ImageButton>(R.id.btn_drawer_close).setOnClickListener {
            drawerLayout.closeDrawer(drawerPanel)
        }
        findViewById<View>(R.id.btn_drawer_settings).setOnClickListener {
            drawerLayout.closeDrawer(drawerPanel, false)
            openSettings()
        }
        findViewById<View>(R.id.btn_drawer_manage).setOnClickListener {
            if (drawerHistoryAdapter.visibleConversationCount() == 0) {
                Toast.makeText(this, R.string.drawer_empty_history, Toast.LENGTH_SHORT).show()
            } else {
                setDrawerManageMode(true)
            }
        }
        btnDrawerSelectAll.setOnClickListener {
            drawerHistoryAdapter.toggleSelectAll()
        }
        btnDrawerExtractMemory.setOnClickListener {
            extractSelectedConversationsMemories()
        }
        btnDrawerDeleteSelected.setOnClickListener {
            confirmDeleteSelectedConversations()
        }
        findViewById<View>(R.id.btn_drawer_manage_done).setOnClickListener {
            setDrawerManageMode(false)
        }

        drawerSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                drawerHistoryAdapter.filter(s?.toString().orEmpty())
                updateDrawerEmpty()
            }
        })

        drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                loadDrawerHistory()
            }

            override fun onDrawerClosed(drawerView: View) {
                setDrawerManageMode(false)
                drawerSearch.clearFocus()
                if (drawerSearch.text.isNotEmpty()) {
                    drawerSearch.setText("")
                }
                (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(drawerView.windowToken, 0)
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (drawerLayout.isDrawerOpen(drawerPanel)) {
                    if (drawerHistoryAdapter.isSelectionMode()) {
                        setDrawerManageMode(false)
                    } else {
                        drawerLayout.closeDrawer(drawerPanel)
                    }
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        renderDrawerSourceFilters()
        loadDrawerHistory()
    }

    private fun renderDrawerSourceFilters() {
        ConversationSourceTag.renderFilterPills(
            context = this,
            container = drawerSourceFilters,
            conversations = drawerConversations,
            selectedSource = drawerHistoryAdapter.getSourceFilter(),
            onSelect = { selected ->
                drawerHistoryAdapter.setSourceFilter(selected)
                renderDrawerSourceFilters()
                updateDrawerEmpty()
            },
        )
    }

    private fun loadDrawerHistory() {
        scope.launch {
            val conversations = historyRepo.getAllConversations()
            withContext(Dispatchers.Main) {
                drawerConversations = conversations
                drawerHistoryAdapter.submitList(conversations)
                renderDrawerSourceFilters()
                updateDrawerEmpty()
            }
        }
    }

    private fun updateDrawerEmpty() {
        drawerEmpty.visibility =
            if (drawerHistoryAdapter.itemCount == 0) View.VISIBLE else View.GONE
    }

    private fun setDrawerManageMode(enabled: Boolean) {
        drawerHistoryAdapter.setSelectionMode(enabled)
        drawerFooterNormal.visibility = if (enabled) View.GONE else View.VISIBLE
        drawerFooterManage.visibility = if (enabled) View.VISIBLE else View.GONE
        if (enabled) {
            updateDrawerManageActions()
        }
    }

    private fun updateDrawerManageActions() {
        val selectedCount = drawerHistoryAdapter.getSelectedCount()
        val hasSelection = selectedCount > 0
        btnDrawerSelectAll.setText(
            if (drawerHistoryAdapter.areAllVisibleSelected()) R.string.drawer_manage_deselect_all
            else R.string.drawer_manage_select_all
        )
        btnDrawerExtractMemory.isEnabled = hasSelection && !isBatchExtractingMemory
        btnDrawerExtractMemory.alpha = if (btnDrawerExtractMemory.isEnabled) 1f else 0.4f
        btnDrawerDeleteSelected.isEnabled = hasSelection && !isBatchExtractingMemory
        btnDrawerDeleteSelected.alpha = if (btnDrawerDeleteSelected.isEnabled) 1f else 0.4f
        btnDrawerDeleteSelected.text = if (hasSelection) {
            getString(R.string.drawer_manage_delete_count, selectedCount)
        } else {
            getString(R.string.drawer_manage_delete)
        }
    }

    private fun confirmDeleteSelectedConversations() {
        val selected = drawerHistoryAdapter.getSelectedConversations()
        if (selected.isEmpty()) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.drawer_manage_delete_title)
            .setMessage(getString(R.string.drawer_manage_delete_message, selected.size))
            .setPositiveButton(R.string.routine_manage_delete) { _, _ ->
                val ids = selected.map { it.id }.toSet()
                scope.launch {
                    for (id in ids) {
                        historyRepo.deleteConversation(id)
                    }
                    withContext(Dispatchers.Main) {
                        if (continuingConversationId != null && continuingConversationId in ids) {
                            startNewChat()
                        } else if (agentService?.currentConversationId == null && !chatAdapter.hasUserMessage()) {
                            showHomepage()
                        }
                        setDrawerManageMode(false)
                        loadDrawerHistory()
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun extractSelectedConversationsMemories() {
        if (isBatchExtractingMemory) return
        val selected = drawerHistoryAdapter.getSelectedConversations()
        if (selected.isEmpty()) return
        isBatchExtractingMemory = true
        updateDrawerManageActions()
        Toast.makeText(
            this,
            getString(R.string.drawer_manage_extracting_batch, selected.size),
            Toast.LENGTH_SHORT
        ).show()
        scope.launch {
            var totalExtracted = 0
            var failedCount = 0
            for (conv in selected) {
                try {
                    val extracted = ConversationMemoryExtraction.extract(
                        this@ControlPanelActivity,
                        conv.id
                    )
                    totalExtracted += extracted.size
                } catch (_: Exception) {
                    failedCount++
                }
            }
            val message = when {
                failedCount > 0 -> getString(
                    R.string.drawer_manage_extracted_partial,
                    totalExtracted,
                    failedCount
                )
                totalExtracted == 0 -> getString(R.string.conversation_memory_none)
                else -> getString(
                    R.string.drawer_manage_extracted_batch,
                    totalExtracted,
                    selected.size
                )
            }
            withContext(Dispatchers.Main) {
                isBatchExtractingMemory = false
                if (!isFinishing && !isDestroyed) {
                    setDrawerManageMode(false)
                    Toast.makeText(this@ControlPanelActivity, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Long-press menu for a history row: extract memories, pin/unpin, delete. */
    private fun showConversationMenu(conversation: ConversationEntity) {
        val actions = arrayOf(
            getString(R.string.conversation_menu_extract_memory),
            getString(
                if (conversation.pinned) R.string.conversation_menu_unpin
                else R.string.conversation_menu_pin
            ),
            getString(R.string.routine_manage_delete)
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(conversation.title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> extractConversationMemories(conversation)
                    1 -> toggleConversationPinned(conversation)
                    2 -> confirmDeleteConversation(conversation)
                }
            }
            .show()
    }

    private fun toggleConversationPinned(conversation: ConversationEntity) {
        scope.launch {
            historyRepo.setPinned(conversation.id, !conversation.pinned)
            loadDrawerHistory()
        }
    }

    private fun extractConversationMemories(conversation: ConversationEntity) {
        Toast.makeText(this, R.string.conversation_memory_extracting, Toast.LENGTH_SHORT).show()
        scope.launch {
            val message = try {
                val extracted = ConversationMemoryExtraction.extract(
                    this@ControlPanelActivity,
                    conversation.id
                )
                if (extracted.isEmpty()) {
                    getString(R.string.conversation_memory_none)
                } else {
                    getString(R.string.conversation_memory_extracted, extracted.size)
                }
            } catch (e: Exception) {
                getString(R.string.conversation_memory_failed, e.message ?: e.javaClass.simpleName)
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(this@ControlPanelActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmDeleteConversation(conversation: ConversationEntity) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.home_delete_conversation_title)
            .setMessage(getString(R.string.home_delete_conversation_message, conversation.title))
            .setPositiveButton(R.string.routine_manage_delete) { _, _ ->
                scope.launch {
                    historyRepo.deleteConversation(conversation.id)
                    loadDrawerHistory()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** Opens Settings with a slide-in from the left, matching its left-side entry point. */
    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
        // targetSdk 34+ ignores overridePendingTransition on Android 14+;
        // SettingsActivity sets the transition via overrideActivityTransition instead.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.slide_in_left, R.anim.stay)
        }
    }

    private fun showHomepage() {
        // Never replace a transcript the user explicitly opened.
        if (continuingConversationId != null || pendingOpenConversationId != null) return
        scope.launch(Dispatchers.Main) {
            // Update greeting
            textGreeting.text = getGreeting()

            val recentLimit = config.homeRecentConversationsCount
            if (recentLimit <= 0) {
                labelRecent.visibility = View.GONE
                containerRecentRoutines.visibility = View.GONE
                containerRecentRoutines.removeAllViews()
                containerHomePixelPets.visibility = View.VISIBLE
            } else {
                containerHomePixelPets.visibility = View.GONE

                // Load data from DB on IO thread
                val recent: List<ConversationEntity>
                withContext(Dispatchers.IO) {
                    recent = historyRepo.getRecentConversations(recentLimit)
                }

                if (recent.isNotEmpty()) {
                    labelRecent.visibility = View.VISIBLE
                    containerRecentRoutines.visibility = View.VISIBLE
                    containerRecentRoutines.removeAllViews()
                    recent.forEach { conv ->
                        val itemView = layoutInflater.inflate(R.layout.item_routine_recent, containerRecentRoutines, false)
                        bindRecentItem(itemView, conv)
                        itemView.setOnClickListener { openConversation(conv) }
                        containerRecentRoutines.addView(itemView)
                    }
                } else {
                    labelRecent.visibility = View.GONE
                    containerRecentRoutines.visibility = View.GONE
                }
            }

            // Show routines container, hide chat
            inConversationMode = false
            routinesContainer.visibility = View.VISIBLE
            chatRecycler.visibility = View.GONE
            actionButtons.visibility = View.GONE
            refreshSoulHeader()
        }
    }

    /** Load an existing conversation into the home chat so the user can continue it. */
    private fun openConversation(conv: ConversationEntity) {
        openConversation(conv.id, conv.title)
    }

    private fun openConversation(conversationId: Long, title: String) {
        val service = agentService
        if (service == null) {
            Toast.makeText(this, "Service not connected", Toast.LENGTH_SHORT).show()
            return
        }
        if (service.isBusy() && service.currentConversationId != conversationId) {
            Toast.makeText(this, R.string.home_busy_other_task, Toast.LENGTH_SHORT).show()
            return
        }

        continuingConversationId = conversationId
        service.switchBrowserSession(conversationId)
        // A temporary effort belongs to the conversation it was chosen for.
        resetReasoningOverride()
        resetPermissionOverride()
        scope.launch {
            val messages = historyRepo.getMessages(conversationId)
            withContext(Dispatchers.Main) {
                chatAdapter.clear()
                messages.forEach { entity ->
                    val type = try {
                        MessageType.valueOf(entity.type)
                    } catch (_: Exception) {
                        MessageType.SYSTEM
                    }
                    chatAdapter.addMessage(
                        ChatMessage(
                            type,
                            entity.text,
                            entity.timestamp,
                            imagePath = entity.imagePath
                        )
                    )
                }
                if (messages.isEmpty()) {
                    chatAdapter.addMessage(
                        ChatMessage(MessageType.SYSTEM, getString(R.string.home_no_messages))
                    )
                }
                hideRoutines()
                val busy = service.isBusy()
                val paused = service.stateFlow?.value is AgentState.Paused
                btnViewOp.visibility = if (paused) View.VISIBLE else View.GONE
                btnStop.visibility = if (busy) View.VISIBLE else View.GONE
                actionButtons.visibility = if (busy) View.VISIBLE else View.GONE
                editInput.hint = getString(R.string.home_continue_hint)
                setHeaderText(
                    if (title.isBlank()) {
                        config.model.trim()
                    } else {
                        getString(R.string.home_status_continuing, title)
                    }
                )
                scrollChatToBottom()
            }
        }
    }

    /** Stop any active run, clear the transcript, and return to the greeting / recent list. */
    private fun startNewChat() {
        val service = agentService
        if (acpCommandJob?.isActive == true) {
            acpCommandJob?.cancel()
            acpCommandJob = null
        }
        if (service?.isBusy() == true) {
            service.stopAgent()
        }
        continuingConversationId = null
        inConversationMode = false
        service?.resetConversation()
        resetReasoningOverride()
        resetPermissionOverride()
        chatAdapter.clear()
        editInput.text.clear()
        clearPendingImage()
        clearPendingFiles(deleteFiles = true)
        editInput.hint = getString(R.string.home_input_hint)
        actionButtons.visibility = View.GONE
        refreshIdleHeader()
        showHomepage()
    }

    // ── Temporary per-conversation reasoning effort ─────────────────────

    private fun reasoningEffortLabel(effort: ReasoningEffort): String = getString(
        when (effort) {
            ReasoningEffort.OFF -> R.string.reasoning_level_off
            ReasoningEffort.LOW -> R.string.reasoning_level_low
            ReasoningEffort.MEDIUM -> R.string.reasoning_level_medium
            ReasoningEffort.HIGH -> R.string.reasoning_level_high
        }
    )

    private fun reasoningEffortForIndex(index: Int): ReasoningEffort =
        ReasoningEffort.entries.getOrElse(index) { ReasoningEffort.OFF }

    private fun indexForReasoningEffort(effort: ReasoningEffort): Int =
        ReasoningEffort.entries.indexOf(effort).coerceAtLeast(0)

    private fun refreshReasoningEffortControl() {
        if (!::textReasoningEffort.isInitialized) return
        // An override that matches the global level is no longer temporary
        // (the global setting may have been changed while we were away).
        if (reasoningOverride != null && reasoningOverride == config.reasoningEffort) {
            reasoningOverride = null
            reasoningOverrideTouched = true
            agentService?.setConversationReasoningEffort(null)
        }
        val effective = reasoningOverride ?: config.reasoningEffort
        val label = reasoningEffortLabel(effective)
        val index = indexForReasoningEffort(effective)
        if (seekReasoningEffort.progress != index) {
            seekReasoningEffort.progress = index
        }
        textReasoningEffort.text = if (reasoningOverride != null) {
            getString(R.string.home_reasoning_value_temporary, label)
        } else {
            label
        }
        seekReasoningEffort.contentDescription = getString(
            R.string.home_cd_reasoning_effort_state,
            label,
        )
    }

    /** Null clears the temporary override and follows the global setting. */
    private fun applyReasoningOverride(effort: ReasoningEffort?) {
        reasoningOverride = effort
        reasoningOverrideTouched = true
        agentService?.setConversationReasoningEffort(effort)
        refreshReasoningEffortControl()
    }

    private fun resetReasoningOverride() {
        applyReasoningOverride(null)
    }

    // ── Temporary per-conversation permission mode ─────────────────────

    private fun permissionModeLabel(mode: PermissionMode): String = getString(
        when (mode) {
            PermissionMode.VIEW_ONLY -> R.string.permission_chip_view_only
            PermissionMode.ASK -> R.string.permission_chip_ask
            PermissionMode.AUTONOMOUS -> R.string.permission_chip_autonomous
        }
    )

    private fun effectivePermissionMode(): PermissionMode =
        permissionOverride ?: config.permissionMode

    private fun refreshPermissionModeControl() {
        if (!::textPermissionMode.isInitialized) return
        if (permissionOverride != null && permissionOverride == config.permissionMode) {
            permissionOverride = null
            permissionOverrideTouched = true
            agentService?.setConversationPermissionMode(null)
        }
        val effective = effectivePermissionMode()
        val label = permissionModeLabel(effective)
        textPermissionMode.text = if (permissionOverride != null) {
            getString(R.string.home_permission_value_temporary, label)
        } else {
            label
        }
        textPermissionMode.contentDescription = getString(
            R.string.home_cd_permission_mode,
            label,
        )
    }

    /** Null clears the temporary override and follows the global setting. */
    private fun applyPermissionOverride(mode: PermissionMode?) {
        permissionOverride = mode
        permissionOverrideTouched = true
        agentService?.setConversationPermissionMode(mode)
        refreshPermissionModeControl()
    }

    private fun resetPermissionOverride() {
        applyPermissionOverride(null)
    }

    /** Cycles view-only → ask-first → autonomous, like a three-state switch. */
    private fun cyclePermissionMode() {
        val next = when (effectivePermissionMode()) {
            PermissionMode.VIEW_ONLY -> PermissionMode.ASK
            PermissionMode.ASK -> PermissionMode.AUTONOMOUS
            PermissionMode.AUTONOMOUS -> PermissionMode.VIEW_ONLY
        }
        applyPermissionOverride(if (next == config.permissionMode) null else next)
        Toast.makeText(
            this,
            getString(R.string.home_permission_toast, permissionModeLabel(next)),
            Toast.LENGTH_SHORT,
        ).show()
    }

    // ── OpenMinis-style composer: "/" command popup + "+" add popup ─────

    private data class InputMenuItem(
        val token: String,
        val subtitle: String,
        val iconRes: Int,
        val checked: Boolean = false,
        val skill: SkillEntity? = null,
        val action: (() -> Unit)? = null,
    )

    private data class FloatingRow(
        val token: String,
        val subtitle: String,
        val iconRes: Int,
        val checked: Boolean = false,
        val onClick: () -> Unit,
    )

    private var floatingPopup: PopupWindow? = null
    private var slashMenuOpen = false
    private var slashMenuWanted = false
    private var slashMenuQuery: String? = null
    private var slashMenuOverInput = false
    private var slashMenuGeneration = 0
    private var skillsRefreshedForMenu = false

    /** Cached enabled skills for the slash menu; refreshed in the background. */
    private var enabledSkills: List<SkillEntity> = emptyList()
    private var skillsLoadJob: Job? = null
    private var skillsChecked = false

    private fun refreshEnabledSkills(andThen: (() -> Unit)? = null) {
        skillsLoadJob?.cancel()
        skillsLoadJob = scope.launch {
            val loaded = try {
                skillRepository.getEnabled()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load skills", e)
                null
            }
            withContext(Dispatchers.Main) {
                if (loaded != null) {
                    enabledSkills = loaded
                    updateBrowserEntryVisibility(
                        loaded.any { it.id == BundledSkills.BROWSER_USE_ID }
                    )
                    Log.i(TAG, "Loaded ${loaded.size} enabled skills")
                } else {
                    // A temporary read failure should not remove a working entry.
                    updateBrowserEntryVisibility(true)
                }
                skillsChecked = true
                andThen?.invoke()
            }
        }
    }

    /**
     * The home browser shortcut mirrors the built-in browser skill's switch:
     * disabling that skill removes the entry (and the matching "+" menu row)
     * instead of leaving a dead shortcut behind.
     */
    private fun updateBrowserEntryVisibility(enabled: Boolean) {
        if (isFinishing || isDestroyed) return
        findViewById<ImageButton>(R.id.btn_browser)?.visibility =
            if (enabled) View.VISIBLE else View.GONE
    }

    private fun isBrowserSkillEnabled(): Boolean =
        config.builtinBrowserEnabled &&
            (!skillsChecked || enabledSkills.any { it.id == BundledSkills.BROWSER_USE_ID })

    /** Built-in slash commands followed by every enabled skill. */
    private fun slashItems(): List<InputMenuItem> {
        val service = agentService
        val commands = listOf(
            InputMenuItem(
                token = "/help",
                subtitle = getString(R.string.input_tool_help_desc),
                iconRes = R.drawable.ic_settings_info,
            ) { showSlashHelpMessage() },
            InputMenuItem(
                token = "/acp",
                subtitle = getString(R.string.input_tool_acp_desc),
                iconRes = R.drawable.ic_home_acp,
            ) {
                editInput.setText("/acp ")
                editInput.setSelection(editInput.text.length)
                editInput.requestFocus()
            },
            InputMenuItem(
                token = "/clear",
                subtitle = getString(R.string.input_tool_new_chat_desc),
                iconRes = R.drawable.ic_close,
            ) { startNewChat() },
            InputMenuItem(
                token = "/compact",
                subtitle = getString(R.string.input_tool_compact_desc),
                iconRes = R.drawable.ic_settings_sparkles,
            ) { requestCompaction() },
            InputMenuItem(
                token = "/memory",
                subtitle = getString(R.string.input_tool_memory_desc),
                iconRes = R.drawable.ic_home_memory,
                checked = true,
            ) { startActivity(Intent(this, MemoryActivity::class.java)) },
            InputMenuItem(
                token = "/context",
                subtitle = getString(R.string.input_tool_context_desc),
                iconRes = R.drawable.ic_settings_tune,
            ) { showContextCompressionDialog() },
            InputMenuItem(
                token = "/status",
                subtitle = getString(R.string.input_tool_status_desc),
                iconRes = R.drawable.ic_settings_info,
            ) { showAgentStatusDialog() },
            InputMenuItem(
                token = "/view",
                subtitle = getString(R.string.input_tool_view_desc),
                iconRes = R.drawable.ic_chat_outline,
            ) {
                if (service?.enterViewMode() != true) {
                    Toast.makeText(this, R.string.input_tools_view_unavailable, Toast.LENGTH_SHORT)
                        .show()
                }
            },
            InputMenuItem(
                token = "/stop",
                subtitle = getString(R.string.input_tool_stop_desc),
                iconRes = R.drawable.ic_stop_rounded,
            ) {
                if (service?.isBusy() == true) {
                    service.stopAgent()
                } else {
                    Toast.makeText(this, R.string.input_tools_not_running, Toast.LENGTH_SHORT).show()
                }
            },
            InputMenuItem(
                token = "/history",
                subtitle = getString(R.string.input_tool_history_desc),
                iconRes = R.drawable.ic_home_history,
            ) { drawerLayout.openDrawer(drawerPanel) },
        )

        val skillItems = enabledSkills.sortedBy { it.name.lowercase() }.map { skill ->
            InputMenuItem(
                token = "/${skill.id}",
                subtitle = buildSkillSubtitle(skill),
                iconRes = R.drawable.ic_settings_sparkles,
                skill = skill,
            )
        }
        return commands + skillItems
    }

    private fun buildSkillSubtitle(skill: SkillEntity): String {
        val description = skill.description.trim()
        return buildString {
            if (!skill.name.equals(skill.id, ignoreCase = true)) append(skill.name)
            if (description.isNotEmpty()) {
                if (isNotEmpty()) append(" · ")
                append(description)
            }
            if (isEmpty()) append(getString(R.string.input_tool_skill_fallback))
        }
    }

    /** "/" button: toggle the command popup, using the composer as the anchor. */
    private fun toggleSlashMenu() {
        if (slashMenuOpen) {
            slashMenuGeneration++
            dismissFloatingMenu()
            if (editInput.text.toString().trim() == "/") {
                editInput.text.clear()
            }
            return
        }

        val existing = editInput.text.toString()
        slashMenuWanted = true
        skillsRefreshedForMenu = false
        slashMenuOverInput = existing.isNotBlank() &&
            !existing.startsWith("/") && !existing.startsWith("／")
        if (existing.isBlank()) {
            editInput.setText("/")
            editInput.setSelection(1)
        }
        editInput.requestFocus()
        editInput.post {
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showSoftInput(editInput, InputMethodManager.SHOW_IMPLICIT)
        }

        // Re-show once the skill list (or the keyboard layout) settles.
        val generation = ++slashMenuGeneration
        refreshEnabledSkills {
            if (slashMenuWanted && !isFinishing && !isDestroyed) {
                showSlashMenu(slashQueryFromInput(), slashMenuOverInput, force = true)
            }
        }
        editInput.postDelayed({
            if (generation != slashMenuGeneration || isFinishing || isDestroyed) {
                return@postDelayed
            }
            val text = editInput.text.toString()
            val afterSlash = if (text.startsWith("/") || text.startsWith("／")) {
                text.substring(1)
            } else {
                ""
            }
            if (slashMenuOverInput || afterSlash.none { it.isWhitespace() }) {
                showSlashMenu(slashQueryFromInput(), slashMenuOverInput)
            }
        }, 280)
    }

    private fun slashQueryFromInput(): String {
        val trimmed = editInput.text.toString().trim()
        if (!trimmed.startsWith("/") && !trimmed.startsWith("／")) return ""
        val after = trimmed.substring(1)
        val end = after.indexOfFirst { it.isWhitespace() }
        return if (end < 0) after else after.substring(0, end)
    }

    /** True while the composer holds a bare slash query (no task body yet). */
    private fun slashQueryActive(): Boolean {
        val text = editInput.text.toString()
        if (!text.startsWith("/") && !text.startsWith("／")) return false
        return text.substring(1).none { it.isWhitespace() }
    }

    /** Typing "/" opens a filtered menu; a space closes it and starts the task body. */
    private fun onComposerTextChanged(text: String) {
        if (text.startsWith("/") || text.startsWith("／")) {
            val after = text.substring(1)
            if (after.any { it.isWhitespace() }) {
                dismissFloatingMenu()
            } else {
                if (floatingPopup == null && !slashMenuOpen) {
                    skillsRefreshedForMenu = false
                }
                showSlashMenu(after, overInput = false)
            }
        } else if (slashMenuOpen && slashMenuOverInput && text.isNotBlank()) {
            // Keep a menu opened over existing text while that text is edited.
        } else {
            dismissFloatingMenu()
        }
    }

    private fun showSlashMenu(
        query: String,
        overInput: Boolean,
        force: Boolean = false,
    ) {
        if (isFinishing || isDestroyed) return
        if (!force && slashMenuOpen && query == slashMenuQuery && overInput == slashMenuOverInput) {
            return
        }

        // Load skills on demand if the cached list is missing/empty, then
        // re-show this menu once they arrive. Only once per menu session.
        if (!skillsRefreshedForMenu && (!skillsChecked || enabledSkills.isEmpty())) {
            skillsRefreshedForMenu = true
            refreshEnabledSkills {
                if (slashMenuWanted && !isFinishing && !isDestroyed) {
                    showSlashMenu(slashQueryFromInput(), slashMenuOverInput, force = true)
                }
            }
        }

        val q = query.trim().lowercase(java.util.Locale.ROOT)
        val all = slashItems()
        val items = if (q.isEmpty()) {
            all
        } else {
            all.filter {
                it.token.removePrefix("/").lowercase(java.util.Locale.ROOT).contains(q) ||
                    it.subtitle.lowercase(java.util.Locale.ROOT).contains(q)
            }
        }

        dismissFloatingMenu()
        slashMenuWanted = overInput || slashQueryActive()
        if (items.isEmpty()) return

        val shown = showFloatingRows(items.map { item ->
            FloatingRow(
                token = item.token,
                subtitle = item.subtitle,
                iconRes = item.iconRes,
                checked = item.checked,
                onClick = { onSlashItemSelected(item) },
            )
        })
        if (shown) {
            slashMenuOpen = true
            slashMenuQuery = query
            slashMenuOverInput = overInput
        }
    }

    private fun onSlashItemSelected(item: InputMenuItem) {
        val text = editInput.text.toString()
        val typedQuery = text.startsWith("/") || text.startsWith("／")
        dismissFloatingMenu()
        if (item.skill != null) {
            fillSkillCommand(item.skill)
            return
        }
        if (typedQuery) editInput.text.clear()
        item.action?.invoke()
    }

    /** "+" button: image / voice attachment popup. */
    private fun showAddMenu() {
        dismissFloatingMenu()
        val rows = mutableListOf(
            FloatingRow(
                token = getString(R.string.input_tool_image),
                subtitle = getString(R.string.input_tool_image_desc),
                iconRes = R.drawable.ic_image,
            ) { pickImageLauncher.launch("image/*") },
            FloatingRow(
                token = getString(R.string.input_tool_file),
                subtitle = getString(R.string.input_tool_file_desc),
                iconRes = R.drawable.ic_attach_file,
            ) { pickFileLauncher.launch(arrayOf("*/*")) },
        )
        if (isBrowserSkillEnabled()) {
            rows += FloatingRow(
                token = getString(R.string.input_tool_browser),
                subtitle = getString(R.string.input_tool_browser_desc),
                iconRes = R.drawable.ic_globe,
            ) { startActivity(android.content.Intent(this@ControlPanelActivity, BrowserActivity::class.java)) }
        }
        rows += FloatingRow(
            token = getString(R.string.input_tool_voice),
            subtitle = getString(R.string.input_tool_voice_desc),
            iconRes = R.drawable.ic_mic,
        ) { btnVoiceInput.performClick() }
        showFloatingRows(rows)
    }

    /** Selecting a skill fills `/<skill-id> ` and leaves the caret after it. */
    private fun fillSkillCommand(skill: SkillEntity) {
        val existing = editInput.text.toString().trim()
        val remainder = if (existing.startsWith("/") || existing.startsWith("／")) {
            existing.substringAfter(' ', "").trim()
        } else {
            existing
        }
        val command = "/${skill.id} "
        val text = if (remainder.isEmpty()) command else "$command$remainder"
        editInput.setText(text)
        editInput.setSelection(command.length)
        editInput.requestFocus()
        editInput.post {
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showSoftInput(editInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /**
     * Draw a popup directly above the composer card, matching OpenMinis's
     * floating command menu (no scrim, chat stays visible).
     */
    private fun showFloatingRows(rows: List<FloatingRow>): Boolean {
        val anchor = findViewById<View>(R.id.input_card) ?: return false
        if (anchor.width <= 0 || rows.isEmpty()) return false

        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rows.forEachIndexed { index, item ->
            content.addView(buildFloatingRow(item))
            if (index != rows.lastIndex) content.addView(buildFloatingDivider())
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(
                    ContextCompat.getColor(this@ControlPanelActivity, R.color.home_surface)
                )
                setStroke(
                    dp(1),
                    ContextCompat.getColor(this@ControlPanelActivity, R.color.home_outline)
                )
            }
            addView(content)
        }

        val width = anchor.width
        val maxHeight = dp(300)
        scroll.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
        )
        val height = scroll.measuredHeight.coerceAtMost(maxHeight)

        val popup = PopupWindow(scroll, width, height, false).apply {
            isOutsideTouchable = true
            isFocusable = false
            elevation = dp(10).toFloat()
            setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        }
        popup.setOnDismissListener {
            if (floatingPopup === popup) {
                floatingPopup = null
                slashMenuOpen = false
                slashMenuWanted = false
                slashMenuQuery = null
                slashMenuOverInput = false
            }
        }
        popup.showAsDropDown(anchor, 0, -(anchor.height + height + dp(8)))
        floatingPopup = popup
        return true
    }

    private fun buildFloatingRow(item: FloatingRow): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(9), dp(16), dp(9))
            minimumHeight = dp(56)
            isClickable = true
            isFocusable = true
            foreground = selectableItemBackground()
        }

        row.addView(ImageView(this).apply {
            setImageResource(item.iconRes)
            imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this@ControlPanelActivity, R.color.home_on_surface_variant)
            )
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(14) }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        column.addView(TextView(this).apply {
            text = item.token
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(ContextCompat.getColor(this@ControlPanelActivity, R.color.home_on_surface))
            includeFontPadding = false
        })
        column.addView(TextView(this).apply {
            text = item.subtitle
            textSize = 12f
            setTextColor(
                ContextCompat.getColor(this@ControlPanelActivity, R.color.home_on_surface_variant)
            )
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
            includeFontPadding = false
        })
        row.addView(column)

        if (item.checked) {
            row.addView(TextView(this).apply {
                text = "✓"
                gravity = Gravity.CENTER
                textSize = 11f
                setTextColor(android.graphics.Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(
                        ContextCompat.getColor(
                            this@ControlPanelActivity, R.color.home_status_running
                        )
                    )
                }
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                    marginStart = dp(8)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }

        row.setOnClickListener {
            floatingPopup?.dismiss()
            item.onClick()
        }
        return row
    }

    private fun buildFloatingDivider(): View = View(this).apply {
        setBackgroundColor(ContextCompat.getColor(this@ControlPanelActivity, R.color.home_outline))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            marginStart = dp(52)
            marginEnd = dp(16)
        }
    }

    /** `/compact`: fold now when a run is active, otherwise show the viewer. */
    private fun requestCompaction() {
        if (!config.contextCompressionEnabled) {
            Toast.makeText(this, R.string.input_tool_compact_disabled, Toast.LENGTH_SHORT).show()
            return
        }
        val engine = agentService?.getEngine()
        if (engine?.requestContextCompression() == true) {
            Toast.makeText(this, R.string.input_tool_compact_requested, Toast.LENGTH_SHORT).show()
        } else {
            showContextCompressionDialog()
        }
    }

    private fun dismissFloatingMenu() {
        slashMenuGeneration++
        floatingPopup?.dismiss()
        floatingPopup = null
        slashMenuOpen = false
        slashMenuWanted = false
        slashMenuQuery = null
        slashMenuOverInput = false
    }

    /**
     * Execute a typed built-in slash command. Returns false when the token is
     * unknown or carries arguments — `/<skill> task` falls through to the
     * agent, which expands it via load_skill.
     */
    private fun handleTypedCommand(text: String): Boolean {
        val invocation = SlashCommands.parse(text) ?: return false
        val token = invocation.token.lowercase(java.util.Locale.ROOT)
        if (token == "acp") {
            editInput.text.clear()
            if (invocation.rest.isBlank()) {
                startActivity(Intent(this, AcpConsoleActivity::class.java))
            } else {
                runDirectAcpCommand(text, invocation.rest)
            }
            return true
        }
        if (invocation.rest.isNotEmpty()) return false
        val service = agentService

        return when (token) {
            "help" -> {
                editInput.text.clear()
                showSlashHelpMessage()
                true
            }
            "new", "clear" -> {
                startNewChat()
                true
            }
            "compact" -> {
                editInput.text.clear()
                requestCompaction()
                true
            }
            "stop" -> {
                if (acpCommandJob?.isActive == true) {
                    acpCommandJob?.cancel()
                    acpCommandJob = null
                } else if (service?.isBusy() == true) {
                    service.stopAgent()
                } else {
                    Toast.makeText(this, R.string.input_tools_not_running, Toast.LENGTH_SHORT).show()
                }
                editInput.text.clear()
                true
            }
            "view" -> {
                if (service?.enterViewMode() != true) {
                    Toast.makeText(this, R.string.input_tools_view_unavailable, Toast.LENGTH_SHORT)
                        .show()
                }
                editInput.text.clear()
                true
            }
            "status" -> {
                showAgentStatusDialog()
                editInput.text.clear()
                true
            }
            "context" -> {
                showContextCompressionDialog()
                editInput.text.clear()
                true
            }
            "history" -> {
                drawerLayout.openDrawer(drawerPanel)
                editInput.text.clear()
                true
            }
            "memory" -> {
                startActivity(Intent(this, MemoryActivity::class.java))
                editInput.text.clear()
                true
            }
            else -> false
        }
    }

    /**
     * `/help`: display all built-in `/` commands and enabled skill commands
     * directly in the chat without invoking the local AI.
     */
    private fun showSlashHelpMessage() {
        chatAdapter.addMessage(ChatMessage(MessageType.USER_INPUT, "/help"))
        hideRoutines()
        scrollChatToBottom()

        scope.launch(Dispatchers.Main) {
            val skills = try {
                withContext(Dispatchers.IO) { skillRepository.getEnabled() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                enabledSkills
            }
            enabledSkills = skills

            val helpText = ai.sillygirl.engine.AgentEngine.buildAppSlashHelp(this@ControlPanelActivity, skills)
            chatAdapter.addMessage(ChatMessage(MessageType.AGENT_RESULT, helpText))
            scrollChatToBottom()
        }
    }

    /**
     * `/acp <prompt>`: send directly to the active remote ACP server without
     * invoking the local AI, and display the raw ACP response directly.
     */
    private fun runDirectAcpCommand(rawInput: String, prompt: String) {
        val server = AcpServerRepository(this).getActiveOrFirst()
        if (server == null) {
            Toast.makeText(this, R.string.acp_no_server_configured, Toast.LENGTH_SHORT).show()
            startActivity(Intent(this, AcpSettingsActivity::class.java))
            return
        }
        val previousJob = acpCommandJob
        previousJob?.cancel()
        chatAdapter.addMessage(ChatMessage(MessageType.USER_INPUT, rawInput))
        hideRoutines()
        chatAdapter.startCycle()
        chatAdapter.updateCycleText(getString(R.string.acp_cmd_running, server.name))
        scrollChatToBottom()

        lateinit var currentJob: Job
        currentJob = scope.launch(Dispatchers.Main) {
            try {
                // Wait for any cancelled previous /acp run to close its WebSocket before opening a new one.
                previousJob?.join()
                val result = withContext(Dispatchers.IO) {
                    AcpClient().runTask(server, prompt)
                }
                chatAdapter.convertCycleToResult(result.summary)
                scrollChatToBottom()
            } catch (_: kotlinx.coroutines.CancellationException) {
                if (acpCommandJob === currentJob) {
                    chatAdapter.removeCycle()
                    chatAdapter.addMessage(
                        ChatMessage(MessageType.SYSTEM, getString(R.string.acp_turn_cancelled))
                    )
                    scrollChatToBottom()
                }
            } catch (e: Exception) {
                val err = getString(R.string.acp_error_prefix, e.message ?: e.javaClass.simpleName)
                chatAdapter.convertCycleToResult(err)
                scrollChatToBottom()
            }
        }
        acpCommandJob = currentJob
    }

    private fun showAgentStatusDialog() {
        val service = agentService
        val stateText = when (val state = service?.stateFlow?.value) {
            is AgentState.Running ->
                getString(R.string.home_status_running_steps, state.step, config.maxSteps)
            is AgentState.Paused -> getString(R.string.home_status_paused)
            is AgentState.WaitingForUser -> getString(R.string.home_status_waiting_answer)
            is AgentState.WaitingForHandoff -> getString(R.string.home_status_waiting_handoff)
            is AgentState.Error -> getString(R.string.home_status_error)
            else -> getString(R.string.home_status_ready)
        }
        val backend = service?.activeBackendName ?: getString(R.string.pref_backend_not_connected)

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.input_tools_status_title)
            .setMessage(getString(R.string.input_tools_status_body, stateText, backend))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun openContextInspector() {
        val conversationId = agentService?.currentConversationId
            ?: continuingConversationId
            ?: pendingOpenConversationId
            ?: -1L
        startActivity(
            Intent(this, ContextInspectorActivity::class.java).apply {
                putExtra(ContextInspectorActivity.EXTRA_CONVERSATION_ID, conversationId)
                putExtra(ContextInspectorActivity.EXTRA_MODEL, config.model)
            }
        )
    }

    private fun showContextCompressionDialog() {
        val snapshot = ContextCompressionStore.latest()
        val body = StringBuilder()
        if (snapshot == null) {
            body.append(
                getString(
                    if (config.contextCompressionEnabled) R.string.context_status_enabled
                    else R.string.context_status_disabled
                )
            )
            body.append("\n\n").append(getString(R.string.context_status_none))
            body.append("\n\n").append(getString(R.string.context_no_blocks))
        } else {
            body.append(
                getString(
                    if (snapshot.enabled) R.string.context_status_enabled
                    else R.string.context_status_disabled
                )
            )
            if (snapshot.running) {
                body.append(" · ").append(getString(R.string.context_status_running))
            }
            body.append("\n\n").append(
                getString(
                    R.string.context_usage,
                    formatTokenCount(snapshot.estimatedTokens),
                    formatTokenCount(snapshot.contextLimitTokens),
                    snapshot.usagePercent
                )
            )
            body.append("\n").append(
                getString(R.string.context_compressions, snapshot.blocks.size)
            )
            if (snapshot.blocks.isEmpty()) {
                body.append("\n\n").append(getString(R.string.context_no_blocks))
            } else {
                for (block in snapshot.blocks.takeLast(5)) {
                    body.append("\n\n").append(
                        getString(
                            R.string.context_block_header,
                            block.index,
                            block.sourceMessageCount,
                            formatTokenCount(block.sourceTokens),
                            formatTokenCount(block.summaryTokens)
                        )
                    )
                    body.append("\n").append(block.summary.take(500))
                }
            }
        }

        val textView = TextView(this).apply {
            text = body.toString()
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.pref_context_view_title)
            .setView(ScrollView(this).apply { addView(textView) })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun formatTokenCount(tokens: Int): String =
        if (tokens >= 1_000) String.format(java.util.Locale.getDefault(), "%.1fk", tokens / 1000.0)
        else tokens.toString()

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** Resolve `?attr/selectableItemBackground`; the attr id itself is not a drawable. */
    private fun selectableItemBackground(): android.graphics.drawable.Drawable? {
        val value = TypedValue()
        return if (theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)) {
            ContextCompat.getDrawable(this, value.resourceId)
        } else {
            null
        }
    }

    private fun bindRecentItem(itemView: View, conv: ConversationEntity) {
        val iconView = itemView.findViewById<ImageView>(R.id.recent_icon)
        val nameText = itemView.findViewById<TextView>(R.id.recent_name)
        val descText = itemView.findViewById<TextView>(R.id.recent_desc)

        iconView.setImageResource(R.drawable.ic_chat_outline)
        applyAvatarTint(iconView, avatarTintFor(conv.title))
        nameText.text = conv.title

        val relativeTime = DateUtils.getRelativeTimeSpanString(
            conv.updatedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS
        )
        descText.text = relativeTime
        descText.visibility = View.VISIBLE
    }

    private fun executeRoutine(routine: RoutineEntity) {
        // Handle action: prefixed instructions (debug routines that launch activities)
        if (routine.instruction.startsWith("action:")) {
            when (routine.instruction.removePrefix("action:")) {
                "open_settings" -> openSettings()
            }
            scope.launch {
                withContext(Dispatchers.IO) {
                    routineDao.incrementUseCount(routine.id, System.currentTimeMillis())
                }
            }
            return
        }

        val service = agentService
        if (service == null) {
            Toast.makeText(this, "Service not connected", Toast.LENGTH_SHORT).show()
            return
        }

        // Increment use count
        scope.launch {
            withContext(Dispatchers.IO) {
                routineDao.incrementUseCount(routine.id, System.currentTimeMillis())
            }
        }

        // Clear focus and dismiss IME before starting agent to prevent
        // focus-change cascade when hideRoutines() makes EditText visible
        editInput.clearFocus()
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(editInput.windowToken, 0)

        // Resolve instruction from string resource (builtin routines store resource keys)
        val instrResId = resources.getIdentifier(routine.instruction, "string", packageName)
        val instruction = if (instrResId != 0) getString(instrResId) else routine.instruction

        // Check if backend is available before starting agent
        val backendName = service.activeBackendName
        if (backendName == null || backendName == "none") {
            setupLaunched = true
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(this, SetupActivity::class.java),
                REQUEST_SETUP
            )
            return
        }

        // Send instruction to agent
        chatAdapter.addMessage(ChatMessage(MessageType.USER_INPUT, instruction))
        ensureServiceStarted()
        lastInstruction = instruction
        service.startAgent(instruction)
        editInput.text.clear()
        btnViewOp.visibility = View.GONE
        btnStop.visibility = View.VISIBLE
        actionButtons.visibility = View.VISIBLE
        hideRoutines()
        showThinkingCycle()
    }

    /**
     * Decode the picked image, downscale it to a vision-model friendly JPEG and
     * keep the base64 around until the next message is sent.
     */
    private fun loadPickedImage(uri: Uri) {
        scope.launch {
            val base64 = withContext(Dispatchers.IO) {
                runCatching {
                    val bitmap = decodeSampledBitmap(uri) ?: return@runCatching null
                    val encoded = ImageUtil.processScreenshot(bitmap)
                    bitmap.recycle()
                    encoded
                }.getOrNull()
            }
            withContext(Dispatchers.Main) {
                if (base64 == null) {
                    Toast.makeText(
                        this@ControlPanelActivity,
                        R.string.home_image_load_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                    return@withContext
                }
                pendingImageBase64 = base64
                val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                imagePreview.setImageBitmap(
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                )
                imagePreviewContainer.visibility = View.VISIBLE
            }
        }
    }

    /** Decode a content URI with subsampling so large photos do not blow up memory. */
    private fun decodeSampledBitmap(uri: Uri): android.graphics.Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= 1024 ||
            bounds.outHeight / (sampleSize * 2) >= 1024
        ) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
    }

    private fun clearPendingImage() {
        pendingImageBase64 = null
        imagePreview.setImageDrawable(null)
        imagePreviewContainer.visibility = View.GONE
    }

    private fun loadPickedFiles(uris: List<Uri>) {
        scope.launch {
            val loaded = mutableListOf<ChatFileAttachmentManager.AttachedFile>()
            var firstError: Throwable? = null
            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    val res = ChatFileAttachmentManager.importFromUri(this@ControlPanelActivity, uri)
                    res.onSuccess { loaded += it }
                        .onFailure { if (firstError == null) firstError = it }
                }
            }
            withContext(Dispatchers.Main) {
                if (loaded.isNotEmpty()) {
                    pendingFiles.addAll(loaded)
                    renderPendingFileChips()
                }
                firstError?.let { err ->
                    val msg = if (err is ChatFileAttachmentManager.FileTooLargeException) {
                        getString(R.string.home_file_too_large)
                    } else {
                        getString(R.string.home_file_load_failed, err.message ?: err.javaClass.simpleName)
                    }
                    Toast.makeText(this@ControlPanelActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun renderPendingFileChips() {
        filePreviewContainer.removeAllViews()
        if (pendingFiles.isEmpty()) {
            filePreviewScroll.visibility = View.GONE
            return
        }
        val onSurface = ContextCompat.getColor(this, R.color.home_on_surface)
        val onVariant = ContextCompat.getColor(this, R.color.home_on_surface_variant)

        pendingFiles.forEachIndexed { index, file ->
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_home_reasoning_chip)
                setPadding(dp(10), dp(6), dp(6), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index > 0) marginStart = dp(8)
                }
            }

            val icon = ImageView(this).apply {
                setImageResource(R.drawable.ic_attach_file)
                imageTintList = ColorStateList.valueOf(onVariant)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
            }

            val label = TextView(this).apply {
                text = "${file.displayName} · ${ChatFileAttachmentManager.formatSize(file.sizeBytes)}"
                setTextColor(onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                maxWidth = dp(200)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(6)
                    marginEnd = dp(4)
                }
            }

            val removeBtn = ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(onVariant)
                setBackgroundResource(R.drawable.bg_home_icon_circle)
                contentDescription = getString(R.string.home_cd_remove_file)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(4), dp(4), dp(4), dp(4))
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
                setOnClickListener {
                    pendingFiles.remove(file)
                    ChatFileAttachmentManager.deleteStagedFile(file)
                    renderPendingFileChips()
                }
            }

            chip.addView(icon)
            chip.addView(label)
            chip.addView(removeBtn)
            filePreviewContainer.addView(chip)
        }
        filePreviewScroll.visibility = View.VISIBLE
    }

    private fun clearPendingFiles(deleteFiles: Boolean) {
        if (deleteFiles) {
            for (file in pendingFiles) {
                ChatFileAttachmentManager.deleteStagedFile(file)
            }
        }
        pendingFiles.clear()
        filePreviewContainer.removeAllViews()
        filePreviewScroll.visibility = View.GONE
    }

    private fun hideRoutines() {
        inConversationMode = true
        routinesContainer.visibility = View.GONE
        chatRecycler.visibility = View.VISIBLE
        refreshSoulHeader()
    }

    private fun showSaveRoutineDialog(message: ChatMessage) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_save_routine, null)
        val editName = dialogView.findViewById<EditText>(R.id.edit_routine_name)
        val editIcon = dialogView.findViewById<EditText>(R.id.edit_routine_icon)
        val editInstruction = dialogView.findViewById<EditText>(R.id.edit_routine_instruction)

        // Hide instruction field — pre-filled from message
        editInstruction.visibility = View.GONE

        editName.setText("")
        editIcon.setText("⚡")

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.routine_save_title)
            .setView(dialogView)
            .setPositiveButton(R.string.memory_dialog_save) { _, _ ->
                val name = editName.text.toString().trim()
                val icon = editIcon.text.toString().trim()
                if (name.isNotBlank()) {
                    saveRoutine(name, icon.ifBlank { "⚡" }, message.text)
                }
            }
            .setNegativeButton(R.string.memory_dialog_cancel, null)
            .show()
    }

    private fun showRoutineSuggestionCard(name: String, icon: String, instruction: String) {
        if (instruction.isBlank()) return
        val dialogView = layoutInflater.inflate(R.layout.dialog_save_routine, null)
        val editName = dialogView.findViewById<EditText>(R.id.edit_routine_name)
        val editIcon = dialogView.findViewById<EditText>(R.id.edit_routine_icon)
        val editInstruction = dialogView.findViewById<EditText>(R.id.edit_routine_instruction)

        editName.setText(name)
        editIcon.setText(icon)
        editInstruction.setText(instruction)
        editInstruction.visibility = View.GONE

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.routine_ai_save_btn)
            .setView(dialogView)
            .setPositiveButton(R.string.memory_dialog_save) { _, _ ->
                val n = editName.text.toString().trim()
                val ic = editIcon.text.toString().trim()
                if (n.isNotBlank()) {
                    saveRoutine(n, ic.ifBlank { icon }, instruction)
                }
            }
            .setNegativeButton(R.string.routine_ai_dismiss_btn, null)
            .show()
    }

    private fun saveRoutine(name: String, icon: String, instruction: String) {
        scope.launch {
            val routine = RoutineEntity(
                name = name,
                icon = icon,
                instruction = instruction,
                description = null,
                category = "custom",
                isPinned = false,
                useCount = 0,
                lastUsedAt = null,
                createdAt = System.currentTimeMillis(),
                sortOrder = 100 // custom routines at the end
            )
            withContext(Dispatchers.IO) {
                routineDao.insertRoutine(routine)
            }
            Toast.makeText(this@ControlPanelActivity, R.string.routine_save_success, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showRoutineManageDialog(routine: RoutineEntity) {
        if (routine.isSystemTask) return
        val items = arrayOf(
            getString(R.string.routine_manage_edit),
            getString(R.string.routine_manage_delete),
            if (routine.isPinned) getString(R.string.routine_manage_unpin)
            else getString(R.string.routine_manage_pin),
            getString(R.string.routine_manage_schedule)
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.routine_manage_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showEditRoutineDialog(routine)
                    1 -> confirmDeleteRoutine(routine)
                    2 -> togglePin(routine)
                    3 -> showEditScheduleDialog(routine)
                }
            }
            .show()
    }

    private fun showEditRoutineDialog(routine: RoutineEntity) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_save_routine, null)
        val editName = dialogView.findViewById<EditText>(R.id.edit_routine_name)
        val editIcon = dialogView.findViewById<EditText>(R.id.edit_routine_icon)
        val editInstruction = dialogView.findViewById<EditText>(R.id.edit_routine_instruction)

        val nameResId = resources.getIdentifier(routine.name, "string", packageName)
        editName.setText(if (nameResId != 0) getString(nameResId) else routine.name)
        editIcon.setText(routine.icon)
        val instrResId = resources.getIdentifier(routine.instruction, "string", packageName)
        editInstruction.setText(if (instrResId != 0) getString(instrResId) else routine.instruction)

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.routine_edit_title)
            .setView(dialogView)
            .setPositiveButton(R.string.memory_dialog_save) { _, _ ->
                val name = editName.text.toString().trim()
                val icon = editIcon.text.toString().trim()
                val instruction = editInstruction.text.toString().trim()
                if (name.isNotBlank() && instruction.isNotBlank()) {
                    updateRoutine(routine.copy(
                        name = name,
                        icon = icon.ifBlank { routine.icon },
                        instruction = instruction
                    ))
                }
            }
            .setNegativeButton(R.string.memory_dialog_cancel, null)
            .show()
    }

    private fun confirmDeleteRoutine(routine: RoutineEntity) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.routine_delete_title)
            .setMessage(getString(R.string.routine_delete_message, routine.name))
            .setPositiveButton(R.string.routine_delete_confirm) { _, _ ->
                deleteRoutine(routine)
            }
            .setNegativeButton(R.string.memory_dialog_cancel, null)
            .show()
    }

    private fun updateRoutine(routine: RoutineEntity) {
        if (routine.isSystemTask) return
        scope.launch {
            withContext(Dispatchers.IO) {
                routineDao.updateRoutine(routine)
            }
            showHomepage()
        }
    }

    private fun deleteRoutine(routine: RoutineEntity) {
        if (routine.isSystemTask) return
        scope.launch {
            withContext(Dispatchers.IO) {
                routineDao.deleteRoutine(routine)
            }
            showHomepage()
        }
    }

    private fun togglePin(routine: RoutineEntity) {
        scope.launch {
            withContext(Dispatchers.IO) {
                routineDao.setPinned(routine.id, !routine.isPinned)
            }
            showHomepage()
        }
    }

    private fun showEditScheduleDialog(routine: RoutineEntity) {
        val types = arrayOf(
            getString(R.string.schedule_daily) + " (⏰)",
            getString(R.string.schedule_weekdays) + " (⏰)",
            getString(R.string.schedule_every_n_min, 30).toString() + " (🔄)",
            getString(R.string.schedule_geo_enter_label) + " (📍)"
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.routine_manage_schedule)
            .setItems(types) { _, which ->
                when (which) {
                    0, 1, 2 -> {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                val updated = when (which) {
                                    0 -> routine.copy(
                                        scheduleEnabled = true, triggerType = "time",
                                        scheduleHour = 8, scheduleMinute = 0, scheduleRepeatDays = null
                                    )
                                    1 -> routine.copy(
                                        scheduleEnabled = true, triggerType = "time",
                                        scheduleHour = 8, scheduleMinute = 0, scheduleRepeatDays = "1,2,3,4,5"
                                    )
                                    else -> routine.copy(
                                        scheduleEnabled = true, triggerType = "interval",
                                        intervalMinutes = 30
                                    )
                                }
                                routineDao.updateRoutine(updated)
                                ai.sillygirl.schedule.ScheduleManager.register(this@ControlPanelActivity, updated)
                            }
                            Toast.makeText(this@ControlPanelActivity, R.string.schedule_created, Toast.LENGTH_SHORT).show()
                        }
                    }
                    3 -> showGeofenceSetup(routine)
                }
            }
            .setNegativeButton(R.string.memory_dialog_cancel, null)
            .show()
    }

    private var pendingGeofenceRoutine: RoutineEntity? = null

    private fun showGeofenceSetup(routine: RoutineEntity) {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            pendingGeofenceRoutine = routine
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQUEST_LOCATION
            )
            return
        }
        showGeofenceLocationDialog(routine)
    }

    private fun showGeofenceLocationDialog(routine: RoutineEntity) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_save_routine, null)
        val editName = dialogView.findViewById<EditText>(R.id.edit_routine_name)
        val editIcon = dialogView.findViewById<EditText>(R.id.edit_routine_icon)
        val editInstruction = dialogView.findViewById<EditText>(R.id.edit_routine_instruction)

        editName.hint = getString(R.string.schedule_geo_location_hint)
        editName.setText("")
        editIcon.visibility = View.GONE
        editInstruction.visibility = View.GONE

        val enterLeaveItems = arrayOf(
            getString(R.string.schedule_geo_enter_label),
            getString(R.string.schedule_geo_leave_label)
        )
        var triggerOnEnter = true

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.schedule_geo_pick_title)
            .setView(dialogView)
            .setSingleChoiceItems(enterLeaveItems, 0) { _, which ->
                triggerOnEnter = which == 0
            }
            .setPositiveButton(R.string.memory_dialog_save) { _, _ ->
                val locationName = editName.text.toString().trim()
                if (locationName.isBlank()) {
                    Toast.makeText(this, R.string.schedule_geo_name_required, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                saveGeofenceRoutine(routine, locationName, triggerOnEnter)
            }
            .setNegativeButton(R.string.memory_dialog_cancel, null)
            .show()
    }

    private fun saveGeofenceRoutine(routine: RoutineEntity, locationName: String, triggerOnEnter: Boolean) {
        scope.launch {
            withContext(Dispatchers.IO) {
                // Use current location if available
                val lm = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
                val loc = try {
                    @Suppress("MissingPermission")
                    lm.getLastKnownLocation(android.location.LocationManager.FUSED_PROVIDER)
                        ?: lm.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                        ?: lm.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
                } catch (_: Exception) { null }

                val updated = routine.copy(
                    scheduleEnabled = true,
                    triggerType = "geofence",
                    geoLatitude = loc?.latitude,
                    geoLongitude = loc?.longitude,
                    geoRadiusMeters = 500f,
                    geoTriggerOnEnter = triggerOnEnter,
                    geoLocationName = locationName
                )
                routineDao.updateRoutine(updated)

                if (loc != null) {
                    ai.sillygirl.schedule.ScheduleManager.register(this@ControlPanelActivity, updated)
                }
            }
            Toast.makeText(this@ControlPanelActivity, R.string.schedule_created, Toast.LENGTH_SHORT).show()
        }
    }

    private fun scrollChatToBottom() {
        if (scrollPending) return
        scrollPending = true
        chatRecycler.post {
            scrollPending = false
            val count = chatAdapter.itemCount
            if (count > 0) chatRecycler.smoothScrollToPosition(count - 1)
        }
    }
}
