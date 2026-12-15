package ai.sillygirl.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import ai.sillygirl.App
import ai.sillygirl.R
import ai.sillygirl.action.Action
import ai.sillygirl.action.ActionExecutor
import ai.sillygirl.action.AskUserQuestion
import ai.sillygirl.accessibility.VdAccessibilityService
import ai.sillygirl.accessibility.ViewTreeSnapshot
import ai.sillygirl.notification.NotificationTriage
import ai.sillygirl.browser.BrowserActionInput
import ai.sillygirl.browser.BrowserResult
import ai.sillygirl.browser.WebViewBrowser
import ai.sillygirl.capture.CoordinateGridAnnotator
import ai.sillygirl.capture.ImageUtil
import ai.sillygirl.capture.ScreenCapture
import ai.sillygirl.capture.SomAnnotator
import ai.sillygirl.config.PermissionMode
import ai.sillygirl.config.SubAgentConfig
import ai.sillygirl.config.SubAgentDefinition
import ai.sillygirl.config.SubAgentRoster
import ai.sillygirl.db.BundledSkills
import ai.sillygirl.db.GlobalMemoryEntity
import ai.sillygirl.db.GlobalMemoryRepository
import ai.sillygirl.db.SkillEntity
import ai.sillygirl.db.SkillRepository
import ai.sillygirl.display.VirtualDisplayManager
import ai.sillygirl.input.VirtualMouseCursor
import ai.sillygirl.engine.context.ContextCompressionPlanner
import ai.sillygirl.engine.context.ContextCompressionPolicy
import ai.sillygirl.engine.context.ContextCompressionStore
import ai.sillygirl.engine.context.ContextCompressor
import ai.sillygirl.engine.context.ContextSummarizer
import ai.sillygirl.engine.context.ContextTokenEstimator
import ai.sillygirl.engine.context.CONTEXT_SUMMARY_PREFIX
import ai.sillygirl.engine.metrics.ConversationMetrics
import ai.sillygirl.engine.metrics.PromptSectionDetails
import ai.sillygirl.engine.metrics.TokenBreakdown
import ai.sillygirl.engine.metrics.ToolStat
import ai.sillygirl.engine.metrics.estimateMessage
import ai.sillygirl.engine.metrics.estimateOutputTokens
import ai.sillygirl.engine.metrics.estimateText
import ai.sillygirl.llm.LLMClientInterface
import ai.sillygirl.llm.LLMException
import ai.sillygirl.llm.LlmCallUsage
import ai.sillygirl.llm.TextCompletionClient
import ai.sillygirl.llm.ToolSchema
import ai.sillygirl.sandbox.ExecutionCoordinator
import ai.sillygirl.sandbox.Sandbox
import ai.sillygirl.soul.SoulFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Core agent engine: observe-think-act loop.
 * Ported from cli_demo.py run_instruction() and run_auto().
 */
class AgentEngine(
    private val llmClient: LLMClientInterface,
    private val actionExecutor: ActionExecutor,
    private val maxSteps: Int = 100,
    private val virtualDisplayManager: VirtualDisplayManager? = null,
    private val debugMode: Boolean = false,
    private val memoryRepository: GlobalMemoryRepository? = null,
    /** Installed skills; when present their catalog is injected into the system prompt. */
    private val skillRepository: SkillRepository? = null,
    private val viewTreeProvider: ((Int, Int, Int) -> String?)? = null,
    private val viewTreeSnapshotProvider: ((Int, Int, Int) -> ViewTreeSnapshot?)? = null,
    private val somAnnotationsEnabled: (() -> Boolean)? = null,
    private val shouldForwardScreenshot: (() -> Boolean)? = null,
    /**
     * Draw Set-of-Marks on virtual-display screenshots forwarded to chat (IM),
     * independent of [somAnnotationsEnabled] which only controls the model frame.
     */
    private val annotateChatScreenshots: (() -> Boolean)? = null,
    private val blacklistedPackages: Set<String> = emptySet(),
    private val onSaveRoutine: ((
        name: String, icon: String, instruction: String,
        scheduleType: String?, scheduleTime: String?, scheduleRepeat: String?,
        scheduleInterval: Int?, scheduleLocation: String?, scheduleOnEnter: Boolean?
    ) -> Unit)? = null,
    /** Prior user/assistant turns for continuing an existing conversation. */
    private val initialTurns: List<Map<String, Any>> = emptyList(),
    /** Base64 JPEG images attached by the user to the opening instruction. */
    private val userImages: List<String> = emptyList(),
    /** Fold older steps into summary blocks under context pressure (default on). */
    private val contextCompressionEnabled: Boolean = true,
    /**
     * Sub-agent roster and limits. [SubAgentConfig.disabled] keeps the app's
     * pre-existing single-agent behaviour: no delegate action, and the
     * per-turn tool-call cap still applies to the main agent.
     */
    private val subAgentConfig: SubAgentConfig = SubAgentConfig.disabled(),
    /**
     * Creates a fresh client for each child run. Child loops can run in
     * parallel, so they must not share the main request's streaming client.
     * Null disables delegation even when the roster has entries.
     */
    private val llmClientFactory: (() -> LLMClientInterface)? = null,
    /** 0 = the main agent; children are 1, grandchildren 2, … */
    private val agentDepth: Int = 0,
    /**
     * App-owned headless WebView used by `action_type=browser_use`. Null in
     * child/test engines, where the browser action is unavailable.
     */
    private val browser: WebViewBrowser? = null,
    /**
     * Metrics already accumulated for this conversation (when continuing a
     * saved conversation). The new run adds to these totals.
     */
    private val initialMetrics: ConversationMetrics = ConversationMetrics(),
    /** Optional Soul provider for persistent persona / voice / language injection. */
    private val soulProvider: (() -> SoulFile?)? = null,
    /**
     * Autonomy level for this run, read lazily for every gated action so the
     * composer toggle takes effect mid-conversation. Defaults to autonomous
     * for engines created outside the service (tests, debug helpers).
     */
    private val permissionModeProvider: () -> PermissionMode = { PermissionMode.AUTONOMOUS },
    /** Sends a message via paired Remote IM channels (Feishu / Telegram / QQ / DingTalk). */
    private val onSendRemoteIm: (suspend (message: String, channel: String?) -> String)? = null,
    /** Posts a local Android system notification for the user. */
    private val onNotifyUser: (suspend (title: String, message: String, highPriority: Boolean) -> String)? = null,
    /** Controls the Web Remote Desktop server (enable/disable/status) and returns (ok, detail). */
    private val onWebRemoteControl: (suspend (action: String) -> Pair<Boolean, String>)? = null,
    /** Controls the Dual-Protocol Proxy VPN (start/stop/pause/debug/logs/etc.) and returns (ok, detail). */
    private val onProxyControl: (suspend (action: Map<String, Any?>) -> Pair<Boolean, String>)? = null,
) {

    companion object {
        private const val TAG = "AgentEngine"
        val SIDE_EFFECT_ACTIONS = setOf("tap", "swipe", "type_text", "key_event", "open_app", "long_press")

        /**
         * Actions that need approval in [PermissionMode.ASK] and are refused
         * entirely in [PermissionMode.VIEW_ONLY]. Read-only actions
         * (list_apps, load_skill, note, remember, ask_user, handoff_user) stay
         * available in every mode.
         */
        private val PERMISSION_GATED_ACTIONS = SIDE_EFFECT_ACTIONS + setOf(
            "shell", "browser_use", "save_routine", "delegate", "acp"
        )
        private const val MAX_HISTORY_MESSAGES = 100
        private const val MAX_HISTORY_MESSAGES_COMPRESSED = 300
        /** Room kept for the model's reply on top of the prompt budget. */
        private const val RESPONSE_TOKEN_RESERVE = 4_096
        /** Never shrink the working window below this, even with huge tool schemas. */
        private const val MIN_CONTEXT_LIMIT_TOKENS = 24_000
        /** How many compact-and-retry passes a single step may spend on overflow. */
        private const val MAX_CONTEXT_OVERFLOW_RECOVERIES = 2
        private const val VD_CAPTURE_MAX_ATTEMPTS = 8

        /**
         * Build the exact `/help` Markdown output shown in the app UI and
         * injected into the main agent's system prompt.
         */
        fun buildAppSlashHelp(context: Context, skills: List<SkillEntity>): String {
            val builtIn = listOf(
                SlashCommands.HelpEntry("/help", context.getString(R.string.input_tool_help_desc)),
                SlashCommands.HelpEntry("/acp <prompt>", context.getString(R.string.input_tool_acp_desc)),
                SlashCommands.HelpEntry("/clear, /new", context.getString(R.string.input_tool_new_chat_desc)),
                SlashCommands.HelpEntry("/compact", context.getString(R.string.input_tool_compact_desc)),
                SlashCommands.HelpEntry("/memory", context.getString(R.string.input_tool_memory_desc)),
                SlashCommands.HelpEntry("/context", context.getString(R.string.input_tool_context_desc)),
                SlashCommands.HelpEntry("/status", context.getString(R.string.input_tool_status_desc)),
                SlashCommands.HelpEntry("/view", context.getString(R.string.input_tool_view_desc)),
                SlashCommands.HelpEntry("/stop", context.getString(R.string.input_tool_stop_desc)),
                SlashCommands.HelpEntry("/history", context.getString(R.string.input_tool_history_desc)),
            )
            val skillEntries = skills.sortedBy { it.name.lowercase(java.util.Locale.ROOT) }.map { skill ->
                val description = skill.description.trim()
                val subtitle = buildString {
                    if (!skill.name.equals(skill.id, ignoreCase = true)) append(skill.name)
                    if (description.isNotEmpty()) {
                        if (isNotEmpty()) append(" · ")
                        append(description)
                    }
                    if (isEmpty()) append(context.getString(R.string.input_tool_skill_fallback))
                }
                SlashCommands.HelpEntry("/${skill.id}", subtitle)
            }
            return SlashCommands.formatHelp(
                builtInTitle = context.getString(R.string.slash_help_builtin_title),
                builtInCommands = builtIn,
                skillsTitle = context.getString(R.string.slash_help_skills_title),
                skillCommands = skillEntries,
                noSkillsText = context.getString(R.string.slash_help_no_skills),
            )
        }
        private const val VD_CAPTURE_RETRY_DELAY_MS = 300L
        private const val VD_IMAGE_READER_TIMEOUT_MS = 600L
        private const val VD_CAPTURE_RECOVERY_THRESHOLD = 3  // Launch home on VD after this many failures
        private const val BLANK_TOLERANCE = 10  // Max per-channel delta for a "blank" (uniform) frame

        // Per-section caps for the context inspector's raw-content view. The
        // caps keep the persisted metrics JSON small while still exposing the
        // full system prompt, tool schema and a few steps of observations.
        private const val MAX_SYSTEM_DETAIL_CHARS = 16_000
        private const val MAX_SKILL_DETAIL_CHARS = 12_000
        private const val MAX_TOOL_DETAIL_CHARS = 16_000
        private const val MAX_USER_DETAIL_CHARS = 12_000
        private const val MAX_INJECTED_DETAIL_CHARS = 24_000
        private const val MAX_ASSISTANT_DETAIL_CHARS = 16_000
        private const val MAX_TOOL_RESULT_DETAIL_CHARS = 16_000
        private const val MAX_OUTPUT_DETAIL_CHARS = 12_000
    }

    /**
     * System prompt for the display this engine operates on. The virtual
     * display is created before the engine starts, so its real pixel size is
     * available here and replaces the old normalized 0-1000 coordinate grid.
     */
    private val systemPrompt: String
        get() = LlmPrompts.systemPrompt(
            screenWidth = virtualDisplayManager?.width ?: 0,
            screenHeight = virtualDisplayManager?.height ?: 0,
            soul = soulProvider?.invoke(),
        )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var agentJob: Job? = null
    private val actionRepeatGuard = ActionRepeatGuard()

    /**
     * Parallel tool calls can finish concurrently, so approval prompts are
     * serialized: only one [AgentState.WaitingForUser] request owns
     * [userResponseDeferred] at a time.
     */
    private val permissionPromptLock = Mutex()

    /**
     * [T-sub-agents] One semaphore per main agent (children share it through
     * the runner), so `maxParallelSubAgents` bounds live child loops across the
     * whole delegation tree rather than only the first level.
     */
    private val subAgentSemaphore = Semaphore(subAgentConfig.maxParallel.coerceAtLeast(1))

    private val subAgentRunner: SubAgentRunner? = llmClientFactory?.let { factory ->
        SubAgentRunner(
            limits = subAgentConfig,
            llmClientFactory = factory,
            parallelSemaphore = subAgentSemaphore,
            shellRunner = { command, timeoutMs ->
                val result = withContext(Dispatchers.IO) {
                    Sandbox.runShell(command, timeoutMs)
                }
                Sandbox.formatResult(result)
            },
            memoryProvider = memoryRepository?.let { repo -> { repo.getEnabled() } },
            memoryActionRunner = { action ->
                val result = executeMemoryAction(action)
                result.ok to result.message
            },
            sendRemoteImRunner = onSendRemoteIm,
            notifyUserRunner = onNotifyUser,
            webRemoteRunner = onWebRemoteControl,
            proxyRunner = onProxyControl,
            acpRunner = { definition, task ->
                val serverId = ai.sillygirl.acp.AcpServerConfig.serverIdFromDelegationId(definition.id)
                val ctx = App.appContext ?: App.agentService
                val server = ctx?.let { ai.sillygirl.acp.AcpServerRepository(it).findById(serverId) }
                if (server == null) {
                    SubAgentResult(
                        definition.name,
                        false,
                        "ACP server '${definition.name}' was not found.",
                        0,
                        0,
                    )
                } else {
                    withContext(Dispatchers.IO) {
                        ai.sillygirl.acp.AcpClient().runTask(server, task)
                    }
                }
            },
        )
    }

    private val _state = MutableStateFlow<AgentState>(AgentState.Idle())
    val state: StateFlow<AgentState> = _state.asStateFlow()

    private val _metrics = MutableStateFlow(initialMetrics)
    /** Per-turn token/timing accounting for the context inspector. */
    val metrics: StateFlow<ConversationMetrics> = _metrics.asStateFlow()

    /**
     * Prompt-bucket estimate prepared immediately before the next model call;
     * the client's usage callback is attributed to it. Model calls in the
     * agent loop are sequential, so one slot is sufficient.
     */
    @Volatile
    private var pendingPromptSections: TokenBreakdown = TokenBreakdown()

    /** Exact text behind [pendingPromptSections], shown by the inspector. */
    @Volatile
    private var pendingPromptDetails: PromptSectionDetails = PromptSectionDetails()

    /** Static prompt pieces, captured once per run for the details view. */
    private var systemPromptContent = ""
    private var skillCatalogContent = ""
    private var subAgentRosterContent = ""
    private var globalMemoryContent = ""
    private var toolDefinitionContent = ""

    private var systemBaseTokens = 0L
    private var skillCatalogTokens = 0L
    private var subAgentRosterTokens = 0L
    private var globalMemoryTokens = 0L
    private var toolDefinitionTokens = 0L

    /** Set when `remember` writes a memory so `messages[0]` is refreshed before the next LLM call. */
    @Volatile
    private var memoryDirty = false

    private val _stepResults = MutableSharedFlow<StepResult>(replay = 0, extraBufferCapacity = 20)
    val stepResults: SharedFlow<StepResult> = _stepResults.asSharedFlow()

    private val _stepScreenshots = MutableSharedFlow<StepScreenshot>(replay = 0, extraBufferCapacity = 5)
    val stepScreenshots: SharedFlow<StepScreenshot> = _stepScreenshots.asSharedFlow()

    @Volatile
    private var paused = false

    /** Set by the `/compact` command; consumed at the next loop iteration. */
    @Volatile
    private var contextCompressionRequested = false

    private var consecutiveBlackFrames = 0
    private var lastNonBlackStep = 0

    /**
     * True once the virtual display produced a frame with real content during
     * this run. A VD that never renders (unsupported emulator, failed VD
     * creation) is blank from the start; later blank frames are more likely
     * FLAG_SECURE or a splash screen and must not be replaced by a physical
     * screenshot.
     */
    private var sawNonBlankVdFrame = false

    @Volatile
    private var userResponseDeferred: CompletableDeferred<String?>? = null

    @Volatile
    private var userHandoffDeferred: CompletableDeferred<String?>? = null

    private val pendingUserSupplements = mutableListOf<String>()

    /**
     * A browser screenshot produced by the previous browser_use action. It
     * replaces the next virtual-display frame so the model sees the page it is
     * operating, not the phone's unrelated background app.
     */
    private var pendingBrowserScreenshot: String? = null
    private var lastBrowserScreenshot: String? = null
    /** True while the task is operating the built-in browser, not the phone UI. */
    private var browserContextActive = false

    /**
     * Test-only: jump the engine straight into WaitingForUser state without running the LLM loop.
     * Used by ADB test broadcasts to verify ask_user UI / overlay / heads-up plumbing.
     */
    fun debugSimulateAskUser(question: String, options: List<String> = emptyList()) {
        Log.i(TAG, "debugSimulateAskUser: $question options=$options")
        _state.value = AgentState.WaitingForUser(question, 1, options)
    }

    fun debugSimulateHandoff(reason: String) {
        Log.i(TAG, "debugSimulateHandoff: $reason")
        _state.value = AgentState.WaitingForHandoff(reason, 1)
    }

    fun debugSimulateRunning(step: Int = 1, thought: String = "debug running") {
        Log.i(TAG, "debugSimulateRunning: step=$step thought=$thought")
        paused = false
        _state.value = AgentState.Running(step, thought)
    }

    /**
     * Start the agent with the given instruction.
     */
    fun start(instruction: String) {
        if (agentJob?.isActive == true) {
            Log.w(TAG, "Agent already running")
            return
        }
        paused = false
        contextCompressionRequested = false
        agentJob = scope.launch {
            runAgentLoop(instruction)
        }
    }

    /**
     * Pause the agent loop.
     */
    fun pause() {
        paused = true
        _state.value = AgentState.Paused
    }

    /**
     * Resume the agent loop.
     */
    fun resume() {
        paused = false
        // State will be updated in the loop
    }

    /**
     * Ask the running loop to fold the oldest safe range at its next step.
     * Returns false when no run is active (the caller can fall back to the
     * context viewer).
     */
    fun requestContextCompression(): Boolean {
        if (agentJob?.isActive != true) return false
        contextCompressionRequested = true
        return true
    }

    /**
     * Submit user response when engine is in WaitingForUser state.
     */
    fun submitUserResponse(response: String) {
        userResponseDeferred?.complete(response)
    }

    fun completeUserHandoff(source: String = "user_returned_control") {
        userHandoffDeferred?.complete(source)
    }

    fun submitUserSupplement(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        synchronized(pendingUserSupplements) {
            pendingUserSupplements.add(trimmed)
        }
        Log.i(TAG, "submitUserSupplement queued (${trimmed.length} chars)")
    }

    /**
     * Stop the agent.
     */
    fun stop() {
        paused = false
        contextCompressionRequested = false
        VirtualMouseCursor.reset()
        userResponseDeferred?.complete(null)
        userResponseDeferred = null
        userHandoffDeferred?.complete(null)
        userHandoffDeferred = null
        Sandbox.stopCurrentCommand()
        agentJob?.cancel()
        agentJob = null
        _state.value = AgentState.Idle()
    }

    /**
     * Clean up resources.
     */
    fun destroy() {
        stop()
        llmClient.shutdown()
    }

    // ── Permission gate ─────────────────────────────────────────────────

    private sealed interface PermissionOutcome {
        data object Allowed : PermissionOutcome
        data class Denied(val feedback: String) : PermissionOutcome
        data object Cancelled : PermissionOutcome
    }

    /**
     * Decide whether [actionType] may run under the current permission mode.
     * In ask-first mode this suspends and surfaces a yes/no question through
     * the normal [AgentState.WaitingForUser] UI, so the same question card and
     * notification plumbing is reused.
     */
    private suspend fun authorizeAction(
        actionType: String,
        description: String,
        step: Int,
    ): PermissionOutcome {
        if (actionType !in PERMISSION_GATED_ACTIONS) return PermissionOutcome.Allowed
        when (permissionModeProvider()) {
            PermissionMode.AUTONOMOUS -> return PermissionOutcome.Allowed
            PermissionMode.VIEW_ONLY -> return PermissionOutcome.Denied(
                LlmPrompts.agentFeedback("permission_view_only")
            )
            PermissionMode.ASK -> Unit
        }
        return permissionPromptLock.withLock {
            // The mode may have changed while another parallel prompt held the
            // lock, so re-check instead of showing a stale prompt.
            when (permissionModeProvider()) {
                PermissionMode.AUTONOMOUS -> PermissionOutcome.Allowed
                PermissionMode.VIEW_ONLY -> PermissionOutcome.Denied(
                    LlmPrompts.agentFeedback("permission_view_only")
                )
                PermissionMode.ASK -> awaitUserPermission(description, step)
            }
        }
    }

    private suspend fun awaitUserPermission(
        description: String,
        step: Int,
    ): PermissionOutcome {
        val allow = LlmPrompts.agentFeedback("permission_allow_option")
        val deny = LlmPrompts.agentFeedback("permission_deny_option")
        val question = String.format(
            LlmPrompts.agentFeedback("permission_request"),
            description.take(300)
        )
        Log.i(TAG, "WaitingForPermission(step=$step): ${description.take(160)}")
        // Bounce through Running first: StateFlow drops equal values, and two
        // identical parallel prompts in one step must still each surface.
        _state.value = AgentState.Running(step, "Waiting for permission...")
        _state.value = AgentState.WaitingForUser(question, step, listOf(allow, deny))

        val deferred = CompletableDeferred<String?>()
        userResponseDeferred = deferred
        val waitStartedAt = System.currentTimeMillis()
        val answer = try {
            deferred.await()
        } finally {
            userResponseDeferred = null
            recordUserWait(waitStartedAt)
        }

        return when {
            answer == null -> PermissionOutcome.Cancelled
            isPermissionApproved(answer, allow) -> PermissionOutcome.Allowed
            else -> PermissionOutcome.Denied(
                String.format(
                    LlmPrompts.agentFeedback("permission_denied"),
                    answer.trim().take(120)
                )
            )
        }
    }

    /** Option chips are the primary path; typed yes/no answers also count. */
    private fun isPermissionApproved(answer: String, allowLabel: String): Boolean {
        val normalized = answer.trim().lowercase(Locale.getDefault())
        if (normalized == allowLabel.trim().lowercase(Locale.getDefault())) return true
        if (normalized.startsWith("✅")) return true
        return normalized in setOf(
            "allow", "approve", "approved", "yes", "y", "ok", "okay",
            "允许", "同意", "确认", "确定", "可以", "好", "是",
        )
    }

    /** Human-readable action summary shown in the approval question. */
    private fun describeAction(action: Action): String = when (action) {
        is Action.Tap -> "tap (${action.x}, ${action.y})"
        is Action.LongPress -> "long press (${action.x}, ${action.y})"
        is Action.OpenApp -> "open app \"${action.appName}\""
        is Action.Swipe -> "swipe ${action.direction}"
        is Action.KeyEvent -> "key event \"${action.key}\""
        is Action.TypeText -> "type text \"${action.text.take(120)}\""
        else -> action.typeName
    }

    private suspend fun emitPermissionDenied(
        step: Int,
        actionType: String,
        thought: String,
        feedback: String,
        debugInfo: String?,
        stepStartTime: Long,
    ) {
        recordToolInvocation(actionType, false, 0L)
        Log.w(TAG, "Step $step $actionType blocked by permission mode")
        _stepResults.emit(
            StepResult(
                step = step,
                actionType = actionType,
                thought = thought,
                success = false,
                detail = feedback,
                durationMs = System.currentTimeMillis() - stepStartTime,
                completed = false,
                debugInfo = debugInfo,
            )
        )
    }

    /**
     * Main observe-think-act loop. Ported from cli_demo.py run_instruction().
     */
    private suspend fun runAgentLoop(instruction: String) {
        VirtualMouseCursor.reset()
        consecutiveBlackFrames = 0
        lastNonBlackStep = 0
        sawNonBlankVdFrame = false

        val skillRepoForPrompt = skillRepository
        val enabledSkillsForPrompt = if (skillRepoForPrompt != null) {
            runCatching { skillRepoForPrompt.getEnabled() }.getOrDefault(emptyList())
        } else emptyList()
        val skillsBlock = if (enabledSkillsForPrompt.isNotEmpty()) {
            LlmPrompts.skillsPrompt(
                skills = enabledSkillsForPrompt.take(20),
                omittedNames = enabledSkillsForPrompt.drop(20).map { it.name }
            )
        } else ""
        val slashHelpBlock = runCatching {
            val ctx = App.appContext ?: App.agentService
            ctx?.let { LlmPrompts.slashHelpPrompt(buildAppSlashHelp(it, enabledSkillsForPrompt)) }.orEmpty()
        }.getOrDefault("")
        val rosterBlock = if (subAgentConfig.delegationEnabled && subAgentRunner != null) {
            LlmPrompts.subAgentsPrompt(
                roster = subAgentConfig.roster,
                maxDepth = subAgentConfig.maxDepth,
                maxParallel = subAgentConfig.maxParallel,
                maxToolCallsPerTurn = subAgentConfig.maxToolCallsPerTurn,
            )
        } else ""
        val initialMemories = runCatching { memoryRepository?.getEnabled().orEmpty() }.getOrDefault(emptyList())
        fun buildSystemContent(memories: List<GlobalMemoryEntity>): String {
            val memoryBlock = LlmPrompts.globalMemoryPrompt(memories)
            val acpBlock = runCatching {
                val ctx = App.appContext ?: App.agentService
                val servers = ctx?.let { ai.sillygirl.acp.AcpServerRepository(it).loadForMainAgent() }.orEmpty()
                LlmPrompts.remoteAcpPrompt(servers)
            }.getOrDefault("")
            globalMemoryTokens = estimateText(memoryBlock)
            globalMemoryContent = memoryBlock
            return buildString {
                append(systemPrompt)
                if (memoryBlock.isNotBlank()) append("\n\n").append(memoryBlock)
                if (skillsBlock.isNotBlank()) append("\n\n").append(skillsBlock)
                if (slashHelpBlock.isNotBlank()) append("\n\n").append(slashHelpBlock)
                if (acpBlock.isNotBlank()) append("\n\n").append(acpBlock)
                if (rosterBlock.isNotBlank()) append("\n\n").append(rosterBlock)
            }
        }
        val systemContent = buildSystemContent(initialMemories)
        memoryDirty = false

        systemBaseTokens = estimateText(systemPrompt)
        skillCatalogTokens = estimateText(skillsBlock)
        subAgentRosterTokens = estimateText(rosterBlock)
        val toolDefsJson = ToolSchema.toolsArray(ToolSchema.Mode.MAIN).toString()
        toolDefinitionTokens = estimateText(toolDefsJson)

        // Keep the actual text too; the context inspector can show exactly what
        // was sent for each token bucket instead of only the counts.
        systemPromptContent = systemPrompt
        skillCatalogContent = skillsBlock
        subAgentRosterContent = rosterBlock
        toolDefinitionContent = toolDefsJson

        // Claude-style "/<skill> task" input: load the skill before working.
        val resolvedInstruction = resolveSlashSkillInstruction(instruction)

        val messages = mutableListOf<Map<String, Any>>(
            mapOf("role" to "system", "content" to systemContent)
        )
        if (initialTurns.isNotEmpty()) {
            Log.i(TAG, "Continuing conversation with ${initialTurns.size} prior turns")
            messages.addAll(initialTurns)
        }

        // Tool definitions and the response budget travel outside the message
        // list but still count toward the provider's context window. Reserve
        // room for them so the fold starts before the provider rejects the
        // request with a context-overflow error.
        val reservedContextTokens =
            (toolDefinitionTokens + RESPONSE_TOKEN_RESERVE).toInt()
        val compressionPolicy = ContextCompressionPolicy(
            enabled = contextCompressionEnabled,
            contextLimitTokens = (ContextCompressionPolicy.DEFAULT_CONTEXT_LIMIT_TOKENS -
                reservedContextTokens).coerceAtLeast(MIN_CONTEXT_LIMIT_TOKENS),
        )
        val contextCompressor = ContextCompressor(
            policy = compressionPolicy,
            summarizer = object : ContextSummarizer {
                override suspend fun summarize(transcript: String, instruction: String): String? {
                    val textClient = llmClient as? TextCompletionClient ?: return null
                    return try {
                        textClient.completeText(
                            systemPrompt = LlmPrompts.contextSummarySystemPrompt(),
                            userPrompt = LlmPrompts.contextSummaryUserPrompt(instruction, transcript),
                            maxTokens = compressionPolicy.summaryMaxTokens,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Context summary call failed: ${e.message}")
                        null
                    }
                }
            }
        )
        ContextCompressionStore.publish(contextCompressor.snapshot(messages, running = true))
        Log.i(
            TAG,
            "Context compression ${if (contextCompressionEnabled) "enabled" else "disabled"} " +
                "(limit=${compressionPolicy.contextLimitTokens}, trigger=${compressionPolicy.triggerTokens})"
        )

        // Begin a metrics run. Totals from an earlier run of the same
        // conversation stay in the base value; the new run adds to them.
        val runStartedAt = System.currentTimeMillis()
        _metrics.update {
            it.copy(
                compressionEnabled = contextCompressionEnabled,
                contextLimitTokens = compressionPolicy.contextLimitTokens,
                triggerTokens = compressionPolicy.triggerTokens,
                runStartedAt = runStartedAt,
                endedAt = null,
                running = true,
            )
        }
        llmClient.setCallObserver { usage -> recordLlmUsage(usage) }
        // Parallel note/remember actions mutate this map from several
        // coroutines, so access goes through recordNote's synchronized block.
        val notes = mutableMapOf<String, String>()
        var pendingUserAnswer: String? = null
        var pendingActionFeedback: String? = null
        var prevViewTree: String? = null
        var prevActionType: String? = null
        var prevScreenFingerprint: ScreenFingerprint? = null
        var consecutiveUnchangedScreens = 0
        var forwardNextStepScreenshot = false
        pendingBrowserScreenshot = null
        lastBrowserScreenshot = null
        browserContextActive = false

        try {
            // Wait for VD to stabilize after creation. Android may briefly route
            // the calling app's activity to a new VD; the keyguard dismiss thread
            // in PrivilegedService also needs ~600ms. The mirror cache drain
            // (800ms after creation) clears stale frames.
            if (virtualDisplayManager != null) {
                delay(1200)
            }

            for (step in 1..maxSteps) {
                // Check for pause
                while (paused) {
                    delay(200)
                    if (!scope.isActive) return
                }

                // === BLACKLIST GATE ===
                // The phone's foreground app is irrelevant while the task is
                // operating the in-app browser.
                if (!browserContextActive && blacklistedPackages.isNotEmpty()) {
                    val displayId = virtualDisplayManager?.displayId ?: 0
                    val topPkg = VdAccessibilityService.getTopPackageOnDisplay(displayId)
                        ?: virtualDisplayManager?.getTopTaskPackageOnDisplay(displayId)
                    if (topPkg != null && topPkg in blacklistedPackages) {
                        Log.i(TAG, "Blacklist gate: protected app $topPkg active at step $step")
                        val reason = "Protected app ($topPkg) is active. Returning control to user."
                        _state.value = AgentState.WaitingForHandoff(reason, step)
                        _stepResults.emit(
                            StepResult(step, "blacklist_handoff", "Protected app detected",
                                true, reason, 0, false)
                        )
                        val deferred = CompletableDeferred<String?>()
                        userHandoffDeferred = deferred
                        val waitStartedAt = System.currentTimeMillis()
                        val handoffSource = deferred.await()
                        recordUserWait(waitStartedAt)
                        userHandoffDeferred = null
                        if (handoffSource == null) {
                            _state.value = AgentState.Idle()
                            return
                        }
                        pendingActionFeedback = "User returned control after protected app."
                        continue
                    }
                }

                val stepStartTime = System.currentTimeMillis()
                _state.value = AgentState.Running(step, "Capturing screenshot...")

                // === OBSERVE ===
                val t0 = System.currentTimeMillis()
                val vdm = virtualDisplayManager
                // After a browser action, the page — not the phone's virtual
                // display — is what the model needs to see. The context stays
                // on the browser across intervening shell/skill steps and only
                // ends when a phone action runs.
                val browserFrame = if (browserContextActive) {
                    pendingBrowserScreenshot ?: lastBrowserScreenshot
                } else {
                    null
                }
                pendingBrowserScreenshot = null
                val usingBrowserFrame = browserFrame != null
                val captured: CapturedScreen? = if (browserFrame != null) {
                    CapturedScreen(base64 = browserFrame)
                } else if (vdm != null) {
                    captureVirtualDisplay(vdm, step)
                } else {
                    Log.w(TAG, "No VirtualDisplayManager — capturing physical screen")
                    capturePhysicalScreen()
                }
                val screenshotBase64: String? = captured?.base64
                val captureMs = System.currentTimeMillis() - t0

                // Debug: save screenshot to file for inspection. Use the app's
                // private cache dir — /sdcard root is not writable under scoped
                // storage, so the old path silently failed with EPERM.
                if (debugMode && screenshotBase64 != null) {
                    try {
                        val bytes = captured.jpegBytes
                            ?: android.util.Base64.decode(screenshotBase64, android.util.Base64.DEFAULT)
                        val dir = File(System.getProperty("java.io.tmpdir") ?: "/data/local/tmp")
                        val file = File(dir, "sillygirl_step_${step}.jpg")
                        file.writeBytes(bytes)
                        Log.i(TAG, "Debug screenshot saved to ${file.absolutePath} (${bytes.size} bytes)")
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to save debug screenshot", e)
                    }
                }

                // Step N's frame is the screen state *after* step N-1's action.
                // Only forward it to chat/IM when step N-1 actually operated the
                // virtual screen (or produced a fresh browser screenshot). Non-UI
                // steps such as memory consolidation, notes, skills, shell, or
                // list_apps never touch the virtual display, so forwarding them
                // would spam idle desktop screenshots.
                // The emission itself happens below, after the optional SoM
                // annotation, so chat images can carry element marks too.
                val prevStepOperatedScreen = forwardNextStepScreenshot
                forwardNextStepScreenshot = false
                val forwardStepScreenshot =
                    step > 1 && prevStepOperatedScreen && shouldForwardScreenshot?.invoke() == true

                if (screenshotBase64 == null) {
                    _state.value = AgentState.Error("Failed to capture screenshot")
                    _stepResults.emit(
                        StepResult(step, "error", "Screenshot failed", false,
                            "Failed to capture screenshot", 0, true)
                    )
                    return
                }
                val screenFingerprint = if (usingBrowserFrame) {
                    null
                } else {
                    captured.fingerprint ?: captured.jpegBytes?.let {
                        ScreenFingerprint.fromJpegBytes(it)
                    } ?: ScreenFingerprint.fromBase64(screenshotBase64)
                }

                // FLAG_SECURE detection: consecutive strictly-black frames indicate a
                // privacy-protected screen. Use strict check (all sampled pixels == 0x000000)
                // to avoid false positives from app transition animations which have
                // status bar / navigation bar colors. Browser captures are never
                // phone privacy frames, so they are excluded.
                if (!usingBrowserFrame) {
                    val strictlyBlack = captured.isStrictlyBlack ?: isBitmapStrictlyBlack(screenshotBase64)
                    if (strictlyBlack) {
                        consecutiveBlackFrames++
                        Log.d(TAG, "Strictly black frame detected ($consecutiveBlackFrames consecutive, lastNonBlack=$lastNonBlackStep)")
                    } else {
                        consecutiveBlackFrames = 0
                        lastNonBlackStep = step
                    }
                } else {
                    consecutiveBlackFrames = 0
                }

                // Trigger handoff if:
                // - 3+ consecutive strictly-black frames (rules out transition animations)
                // - Had a non-black frame before (not screen-off from start)
                // - Not already on step 1 (rules out initial state issues)
                if (consecutiveBlackFrames >= 3 && lastNonBlackStep > 0) {
                    Log.i(TAG, "FLAG_SECURE handoff triggered at step $step")
                    consecutiveBlackFrames = 0  // reset to prevent re-trigger if user resumes

                    val reason = "I may not be able to see this screen — it appears to be privacy-protected. Please take over to handle this part."
                    _state.value = AgentState.WaitingForHandoff(reason, step)
                    _stepResults.emit(
                        StepResult(step, "flag_secure_handoff", "Privacy-protected screen detected",
                            true, reason, System.currentTimeMillis() - stepStartTime, false)
                    )

                    val deferred = CompletableDeferred<String?>()
                    userHandoffDeferred = deferred
                    val waitStartedAt = System.currentTimeMillis()
                    val handoffSource = deferred.await()
                    recordUserWait(waitStartedAt)
                    userHandoffDeferred = null

                    if (handoffSource == null) {
                        _state.value = AgentState.Idle()
                        return
                    }

                    // After user returns control, check if still black
                    pendingActionFeedback = "User returned control after privacy-protected screen."
                    continue  // take fresh screenshot
                }

                // === VIEW TREE & SET-OF-MARKS ===
                val viewTreeSnapshot: ViewTreeSnapshot? = if (!usingBrowserFrame && vdm != null) {
                    try {
                        viewTreeSnapshotProvider?.invoke(vdm.displayId, vdm.width, vdm.height)
                            ?: viewTreeProvider?.invoke(vdm.displayId, vdm.width, vdm.height)?.let {
                                ViewTreeSnapshot(it, emptyList())
                            }
                    } catch (e: Exception) {
                        Log.w(TAG, "ViewTree capture failed", e)
                        null
                    }
                } else null
                val viewTree: String? = viewTreeSnapshot?.text
                if (viewTree != null) {
                    Log.i(TAG, "Step $step ViewTree: ${viewTree.length} chars, ${viewTree.lines().size} nodes")
                }

                // Draw coordinate grid, virtual mouse cursor, and Set-of-Marks
                // in a single Bitmap decode/encode pass instead of re-encoding
                // full-resolution JPEG/Base64 up to three times per step.
                val coordGridEnabled = !usingBrowserFrame &&
                    captured?.isVdFrame == true &&
                    vdm != null &&
                    runCatching {
                        skillRepository?.findSkill(BundledSkills.VD_COORDINATES_ID)?.enabled == true
                    }.getOrDefault(false)
                val annotateChatFrame =
                    forwardStepScreenshot && annotateChatScreenshots?.invoke() == true
                val modelSomEnabled = somAnnotationsEnabled?.invoke() != false
                val wantSom = !usingBrowserFrame &&
                    captured?.isVdFrame == true &&
                    vdm != null &&
                    viewTreeSnapshot != null &&
                    viewTreeSnapshot.elements.isNotEmpty() &&
                    (modelSomEnabled || annotateChatFrame)
                val annotated = if (!usingBrowserFrame && captured?.isVdFrame == true && vdm != null) {
                    annotateVdScreenshot(
                        rawBase64 = screenshotBase64,
                        rawJpegBytes = captured.jpegBytes,
                        displayId = vdm.displayId,
                        displayWidth = vdm.width,
                        displayHeight = vdm.height,
                        drawGrid = coordGridEnabled,
                        somElements = if (wantSom) viewTreeSnapshot?.elements.orEmpty() else emptyList(),
                        needPreSomCopy = wantSom && !modelSomEnabled && annotateChatFrame,
                    )
                } else {
                    AnnotatedFrames(modelBase64 = screenshotBase64, somBase64 = null)
                }
                val cursorScreenshotBase64: String = annotated.preSomBase64 ?: annotated.modelBase64
                val somAnnotatedScreenshot: String? = annotated.somBase64
                val modelScreenshotBase64: String = if (modelSomEnabled) {
                    somAnnotatedScreenshot ?: cursorScreenshotBase64
                } else {
                    cursorScreenshotBase64
                }

                // Forward this step's frame to chat (IM). With chat marks on,
                // the recipient gets the SoM frame instead of the raw capture.
                if (forwardStepScreenshot) {
                    val forwarded = if (
                        annotateChatFrame &&
                        !usingBrowserFrame &&
                        captured?.isVdFrame == true
                    ) {
                        somAnnotatedScreenshot ?: cursorScreenshotBase64
                    } else {
                        screenshotBase64
                    }
                    val bytes = if (forwarded === screenshotBase64 && captured?.jpegBytes != null) {
                        captured.jpegBytes
                    } else {
                        android.util.Base64.decode(forwarded, android.util.Base64.DEFAULT)
                    }
                    _stepScreenshots.tryEmit(StepScreenshot(step, bytes))
                }

                // Detect unchanged screen after side-effect action (viewTree-based)
                if (step > 1 && prevActionType in SIDE_EFFECT_ACTIONS &&
                    prevViewTree != null && viewTree != null &&
                    prevViewTree == viewTree && pendingActionFeedback == null) {
                    pendingActionFeedback = String.format(
                        LlmPrompts.agentFeedback("screen_unchanged"), prevActionType
                    )
                    Log.w(TAG, "Step $step: screen unchanged after $prevActionType action (viewTree)")
                }

                // Detect unchanged screen via ScreenFingerprint (works without accessibility service)
                if (step > 1 && prevActionType in SIDE_EFFECT_ACTIONS && screenFingerprint != null) {
                    val prev = prevScreenFingerprint
                    if (prev != null && screenFingerprint.isSimilarTo(prev)) {
                        consecutiveUnchangedScreens++
                    } else {
                        consecutiveUnchangedScreens = 0
                    }
                    if (consecutiveUnchangedScreens >= 3 && consecutiveUnchangedScreens % 3 == 0
                        && pendingActionFeedback == null) {
                        pendingActionFeedback = LlmPrompts.agentFeedback("screen_stuck")
                        Log.w(TAG, "Step $step: screen stuck for $consecutiveUnchangedScreens steps (fingerprint)")
                    }
                }
                prevScreenFingerprint = screenFingerprint

                // Build user message — on step 1, hint that the VD may be blank
                val t1 = System.currentTimeMillis()
                val stepInstruction = if (step == 1) {
                    resolvedInstruction.firstStep
                } else {
                    resolvedInstruction.followUp
                }
                val effectiveInstruction = if (step == 1 && vdm != null) {
                    "$stepInstruction\n${LlmPrompts.agentFeedback("vd_blank_hint")}"
                } else {
                    stepInstruction
                }
                val userSupplements = drainUserSupplements()
                if (memoryDirty) {
                    memoryDirty = false
                    val refreshed = runCatching { memoryRepository?.getEnabled().orEmpty() }.getOrDefault(emptyList())
                    messages[0] = mapOf("role" to "system", "content" to buildSystemContent(refreshed))
                }
                val userMsg = buildUserMessage(
                    screenshotBase64 = modelScreenshotBase64,
                    instruction = effectiveInstruction,
                    notes = notes,
                    userAnswer = pendingUserAnswer,
                    actionFeedback = pendingActionFeedback,
                    userSupplements = userSupplements,
                    viewTree = viewTree,
                    userImages = if (step == 1) userImages else emptyList()
                )
                pendingUserAnswer = null
                pendingActionFeedback = null
                messages.add(userMsg)

                // Strip images from older messages
                stripImagesFromHistory(messages)

                // === CONTEXT COMPRESSION ===
                // Fold the oldest already-consumed steps into a summary block
                // before the next model call. The raw recent tail is preserved.
                val forceCompression = contextCompressionRequested
                if (forceCompression) contextCompressionRequested = false
                if (forceCompression || contextCompressor.needsCompression(messages)) {
                    _state.value = AgentState.Running(step, "Compressing context...")
                }
                val compressionResult = try {
                    if (forceCompression) {
                        contextCompressor.forceCompress(messages, resolvedInstruction.followUp)
                    } else {
                        contextCompressor.maybeCompress(messages, resolvedInstruction.followUp)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Context compression failed at step $step", e)
                    null
                }
                if (compressionResult != null) {
                    Log.i(
                        TAG,
                        "Step $step context compressed: block #${compressionResult.block.index}, " +
                            "${compressionResult.plan.rangeMessageCount} messages, " +
                            "${compressionResult.plan.rangeTokens} -> ${compressionResult.block.summaryTokens} tokens" +
                            if (compressionResult.block.usedFallback) " (fallback)" else ""
                    )
                    val record = ConversationMetrics.fromBlock(compressionResult.block)
                    _metrics.update { it.copy(compressions = it.compressions + record) }
                }
                ContextCompressionStore.publish(
                    contextCompressor.snapshot(messages, running = true)
                )
                val encodeMs = System.currentTimeMillis() - t1

                // === THINK ===
                _state.value = AgentState.Running(step, "Thinking...")
                val t2 = System.currentTimeMillis()

                // Prompt buckets are estimated from the exact payload that is
                // about to be sent; provider usage rescales them afterwards.
                val promptEstimate = estimatePromptBreakdown(messages, prevActionType)
                pendingPromptSections = promptEstimate.tokens
                pendingPromptDetails = promptEstimate.details
                val observeMs = (t1 - t0).coerceAtLeast(0L)
                _metrics.update {
                    it.copy(
                        lastContextTokens = ContextTokenEstimator.estimate(messages),
                        timing = it.timing.copy(
                            observeMs = it.timing.observeMs + observeMs,
                            encodeMs = it.timing.encodeMs + encodeMs.coerceAtLeast(0L),
                        ),
                    )
                }

                var actionResults: List<Map<String, Any?>> = emptyList()
                var overflowRecoveries = 0
                while (true) {
                    try {
                        actionResults = llmClient.chatWithToolsBatch(messages)
                        break
                    } catch (e: LLMException) {
                        // A provider context-overflow rejection is recoverable:
                        // fold/drop the oldest history and retry the same step
                        // instead of ending the whole run.
                        if (e.isContextOverflow &&
                            overflowRecoveries < MAX_CONTEXT_OVERFLOW_RECOVERIES
                        ) {
                            overflowRecoveries++
                            Log.w(
                                TAG,
                                "Step $step context overflow (${e.message}); " +
                                    "compacting and retrying " +
                                    "($overflowRecoveries/$MAX_CONTEXT_OVERFLOW_RECOVERIES)"
                            )
                            _state.value = AgentState.Running(step, "Compacting context...")
                            val compacted = try {
                                contextCompressor.emergencyCompress(
                                    messages, resolvedInstruction.followUp
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (ce: Exception) {
                                Log.w(TAG, "Emergency context compaction failed", ce)
                                false
                            }
                            ContextCompressionStore.publish(
                                contextCompressor.snapshot(messages, running = true)
                            )
                            if (compacted) {
                                // The retried payload is smaller: refresh the
                                // inspector buckets before sending it.
                                val retryEstimate = estimatePromptBreakdown(messages, prevActionType)
                                pendingPromptSections = retryEstimate.tokens
                                pendingPromptDetails = retryEstimate.details
                                _metrics.update {
                                    it.copy(
                                        lastContextTokens = ContextTokenEstimator.estimate(messages)
                                    )
                                }
                                continue
                            }
                            Log.w(TAG, "Step $step context overflow but nothing left to compact")
                        }
                        val llmMs = System.currentTimeMillis() - t2
                        val detail = if (e.isContextOverflow) {
                            "The model's context window is full and the history could not " +
                                "be compacted further. Start a new conversation or disable " +
                                "the largest attachments.\n${e.message}"
                        } else {
                            e.message ?: "LLM error"
                        }
                        Log.w(TAG, "Step $step TIMING: capture=${captureMs}ms encode=${encodeMs}ms llm=${llmMs}ms (ERROR)")
                        _state.value = AgentState.Error("LLM error: $detail")
                        _stepResults.emit(
                            StepResult(step, "error", detail, false,
                                "LLM API error: $detail", llmMs, true)
                        )
                        return
                    }
                }
                val llmMs = System.currentTimeMillis() - t2
                if (actionResults.isEmpty()) {
                    _state.value = AgentState.Error("LLM returned no tool call")
                    _stepResults.emit(
                        StepResult(step, "error", "Empty LLM response", false,
                            "The model returned no tool call", llmMs, true)
                    )
                    return
                }

                // The completion-token bucket's content is the model's own
                // output for this call; keep it alongside the prompt details.
                val outputDetail = actionResults.joinToString("\n") {
                    JSONObject(it).toString()
                }
                _metrics.update {
                    it.copy(
                        promptDetails = it.promptDetails.copy(
                            output = outputDetail.take(MAX_OUTPUT_DETAIL_CHARS)
                        )
                    )
                }

                // [T-sub-agents] One turn may carry several tool calls. Cap the
                // batch at the configured per-turn limit, then execute the
                // parallel-safe ones together. UI and terminal actions stay on
                // the single-action path because they depend on the current
                // screen and on strict ordering.
                val toolCallCap = subAgentConfig.maxToolCallsPerTurn.coerceAtLeast(1)
                val cappedActions = actionResults.take(toolCallCap)
                val droppedActionCount = actionResults.size - cappedActions.size

                if (cappedActions.size > 1 && cappedActions.all { isParallelSafeAction(it) }) {
                    val batchJson = JSONArray(cappedActions.map { JSONObject(it) }).toString()
                    messages.add(mapOf("role" to "assistant", "content" to batchJson))
                    _state.value = AgentState.Running(step, "Running ${cappedActions.size} tool calls...")
                    val batchStartedAt = System.currentTimeMillis()
                    val feedbacks = executeParallelBatchActions(cappedActions, step, notes)
                    val batchMs = System.currentTimeMillis() - batchStartedAt
                    val perToolMs = if (cappedActions.isEmpty()) 0L else batchMs / cappedActions.size
                    cappedActions.forEach { action ->
                        recordToolInvocation(
                            action["action_type"] as? String ?: "unknown",
                            true,
                            perToolMs,
                        )
                    }
                    val feedbackText = buildString {
                        append(feedbacks.filter { it.isNotBlank() }.joinToString("\n"))
                        if (droppedActionCount > 0) {
                            if (isNotEmpty()) append("\n")
                            append(
                                String.format(
                                    LlmPrompts.agentFeedback("tool_calls_truncated"),
                                    actionResults.size,
                                    toolCallCap,
                                    cappedActions.size,
                                )
                            )
                        }
                    }.ifBlank { "Parallel tool calls completed." }
                    pendingActionFeedback = feedbackText
                    _stepResults.emit(
                        StepResult(
                            step = step,
                            actionType = "parallel_tools",
                            thought = "Parallel tool calls",
                            success = true,
                            detail = feedbackText.take(800),
                            durationMs = System.currentTimeMillis() - stepStartTime,
                            completed = false,
                        )
                    )
                    Log.i(TAG, "Step $step ran ${cappedActions.size} parallel tool call(s)")
                    delay(200)
                    continue
                }

                val resultData: Map<String, Any?> = cappedActions.first()
                val unexecutedCount = actionResults.size - 1
                if (unexecutedCount > 0) {
                    pendingActionFeedback = buildString {
                        append(
                            String.format(
                                LlmPrompts.agentFeedback("tool_calls_not_parallel"),
                                unexecutedCount,
                            )
                        )
                        if (droppedActionCount > 0) {
                            append(' ')
                            append(
                                String.format(
                                    LlmPrompts.agentFeedback("tool_calls_truncated"),
                                    actionResults.size,
                                    toolCallCap,
                                    1,
                                )
                            )
                        }
                    }
                }

                Log.i(TAG, "Step $step LLM response: thought=${resultData["thought"]}, action_type=${resultData["action_type"]}, reason=${resultData["reason"]}, question=${resultData["question"]}")
                val debugInfo = if (debugMode) formatDebugInfo(resultData) else null

                val thought = resultData["thought"] as? String ?: ""
                // Infer action_type when the model omits it but includes action-specific fields
                val rawActionType = resultData["action_type"] as? String
                val actionType = when {
                    !rawActionType.isNullOrBlank() -> rawActionType
                    (resultData["question"] as? String).isNullOrBlank().not() -> "ask_user"
                    (resultData["handoff_reason"] as? String).isNullOrBlank().not() -> "handoff_user"
                    (resultData["skill_name"] as? String).isNullOrBlank().not() -> "load_skill"
                    (resultData["browser_action"] as? String).isNullOrBlank().not() -> "browser_use"
                    (resultData["command"] as? String).isNullOrBlank().not() -> "shell"
                    (resultData["reason"] as? String).isNullOrBlank().not() -> "fail"
                    else -> "unknown"
                }
                if (rawActionType.isNullOrBlank()) {
                    Log.w(TAG, "Step $step: action_type missing, inferred '$actionType'. resultData=$resultData")
                } else if (actionType == "unknown") {
                    Log.w(TAG, "Step $step: LLM returned unrecognized action_type. resultData=$resultData")
                }

                _state.value = AgentState.Running(step, thought)

                // Append assistant response to history
                val resultJson = JSONObject(resultData.mapValues { it.value }).toString()
                messages.add(mapOf("role" to "assistant", "content" to resultJson))

                // Check for terminal actions
                if (actionType == "finish" || actionType == "fail") {
                    val finishReply = (resultData["reply"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: thought
                    val detail = if (actionType == "finish") {
                        "Task finished: $finishReply"
                    } else {
                        "Task failed: ${resultData["reason"] ?: thought}"
                    }
                    val totalMs = System.currentTimeMillis() - stepStartTime
                    Log.i(TAG, "Step $step TIMING: capture=${captureMs}ms encode=${encodeMs}ms llm=${llmMs}ms action=0ms total=${totalMs}ms [$actionType]")
                    Log.i(TAG, "Task completed at step $step [$actionType]: ${detail.take(100)}")
                    val sugName = resultData["suggested_routine_name"] as? String
                    val sugIcon = resultData["suggested_routine_icon"] as? String
                    _stepResults.emit(
                        StepResult(step, actionType,
                            if (actionType == "finish") finishReply else thought,
                            actionType == "finish",
                            detail, totalMs, true, debugInfo,
                            suggestedRoutineName = sugName,
                            suggestedRoutineIcon = sugIcon)
                    )
                    _state.value = if (actionType == "finish") {
                        AgentState.Idle(resultMessage = finishReply)
                    } else {
                        // A model-declared failure is a deliberate result, not
                        // a transient interruption; do not auto-restart it.
                        AgentState.Error(
                            resultData["reason"] as? String ?: thought,
                            retryable = false,
                        )
                    }
                    return
                }

                // Handle ask_user: suspend until user answers
                if (actionType == "ask_user") {
                    val structuredQuestions = AskUserQuestion.parse(resultData["questions"])
                    val flatOptions = when (val raw = resultData["options"]) {
                        is List<*> -> raw
                        is org.json.JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                        else -> emptyList<Any?>()
                    }.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
                        .distinct()
                        .take(5)

                    val question = (resultData["question"] as? String)
                        ?.takeIf { it.isNotBlank() }
                        ?: structuredQuestions.joinToString("\n") { "${it.header}：${it.question}" }
                            .ifBlank { thought }
                    // Structured questions render as a tabbed card; do not also
                    // attach the flat option chips to the same turn.
                    val options = if (structuredQuestions.isEmpty()) flatOptions else emptyList()
                    val totalMsAsk = System.currentTimeMillis() - stepStartTime
                    Log.i(
                        TAG,
                        "WaitingForUser(question=$question, options=$options, " +
                            "structured=${structuredQuestions.size}, step=$step)"
                    )
                    _state.value = AgentState.WaitingForUser(
                        question,
                        step,
                        options,
                        structuredQuestions
                    )
                    _stepResults.emit(StepResult(step, "ask_user", thought, true, "Asking: $question", totalMsAsk, false))
                    recordToolInvocation("ask_user", true, 0L)

                    val deferred = CompletableDeferred<String?>()
                    userResponseDeferred = deferred
                    val waitStartedAt = System.currentTimeMillis()
                    val userAnswer = deferred.await()
                    recordUserWait(waitStartedAt)
                    userResponseDeferred = null

                    if (userAnswer == null) {
                        _state.value = AgentState.Idle()
                        return
                    }

                    // Store answer to be merged into the next user message (with screenshot).
                    // Avoids two consecutive user messages which confuses the LLM.
                    pendingUserAnswer = userAnswer
                    continue  // go to next loop iteration to take screenshot
                }

                // Handle handoff_user: suspend while user enters sensitive data directly on device.
                if (actionType == "handoff_user") {
                    val reason = resultData["handoff_reason"] as? String
                        ?: resultData["reason"] as? String
                        ?: thought.ifBlank { LlmPrompts.agentFeedback("handoff_default_reason") }
                    val totalMsHandoff = System.currentTimeMillis() - stepStartTime
                    Log.i(TAG, "WaitingForHandoff(reason=$reason, step=$step)")
                    _state.value = AgentState.WaitingForHandoff(reason, step)
                    _stepResults.emit(
                        StepResult(
                            step,
                            "handoff_user",
                            thought,
                            true,
                            "Handing off to user: $reason",
                            totalMsHandoff,
                            false,
                            debugInfo
                        )
                    )

                    val deferred = CompletableDeferred<String?>()
                    userHandoffDeferred = deferred
                    recordToolInvocation("handoff_user", true, 0L)
                    val waitStartedAt = System.currentTimeMillis()
                    val handoffSource = deferred.await()
                    recordUserWait(waitStartedAt)
                    userHandoffDeferred = null

                    if (handoffSource == null) {
                        _state.value = AgentState.Idle()
                        return
                    }

                    pendingActionFeedback = String.format(LlmPrompts.agentFeedback("handoff_completed"), handoffSource)
                    continue
                }

                // === NOTE (side-effect) ===
                // Any action can carry an optional "note" field to record information
                val noteValue = resultData["note"] as? String
                if (!noteValue.isNullOrBlank()) {
                    val (noteKey, noteVal) = recordNote(notes, noteValue)
                    Log.i(TAG, "Step $step note recorded: $noteKey = $noteVal (total: ${notes.size})")
                }

                val memoryKey = resultData["memory_key"] as? String
                val memoryValue = resultData["memory_value"] as? String
                if (actionType != "memory" && !memoryKey.isNullOrBlank() && !memoryValue.isNullOrBlank()) {
                    val memoryCategory = resultData["memory_category"] as? String ?: ""
                    memoryRepository?.upsert(
                        key = memoryKey,
                        value = memoryValue,
                        category = memoryCategory,
                        source = GlobalMemoryEntity.SOURCE_AI
                    )
                    memoryDirty = true
                    Log.i(TAG, "Step $step global memory recorded: $memoryKey (${memoryCategory.ifBlank { "uncategorized" }})")
                }

                // Handle standalone note action: record and continue to next observe cycle
                if (actionType == "note") {
                    val totalMsNote = System.currentTimeMillis() - stepStartTime
                    recordToolInvocation("note", true, 0L)
                    Log.i(TAG, "Step $step TIMING: capture=${captureMs}ms encode=${encodeMs}ms llm=${llmMs}ms [note]")
                    _stepResults.emit(StepResult(step, "note", thought, true,
                        "Note: ${noteValue ?: thought}", totalMsNote, false, debugInfo))
                    delay(200) // brief delay before next observe
                    continue
                }

                if (actionType == "remember") {
                    val totalMsRemember = System.currentTimeMillis() - stepStartTime
                    recordToolInvocation("remember", true, 0L)
                    _stepResults.emit(
                        StepResult(
                            step,
                            "remember",
                            thought,
                            true,
                            "Remembered: ${memoryKey ?: thought}",
                            totalMsRemember,
                            false,
                            debugInfo
                        )
                    )
                    delay(200)
                    continue
                }

                if (actionType == "memory") {
                    val execStart = System.currentTimeMillis()
                    val memResult = executeMemoryAction(resultData)
                    val execMs = System.currentTimeMillis() - execStart
                    val totalMsMem = System.currentTimeMillis() - stepStartTime
                    recordToolInvocation("memory", memResult.ok, execMs)
                    pendingActionFeedback = memResult.message
                    _stepResults.emit(
                        StepResult(
                            step,
                            "memory",
                            thought,
                            memResult.ok,
                            memResult.message,
                            totalMsMem,
                            false,
                            debugInfo,
                        )
                    )
                    delay(200)
                    continue
                }

                if (actionType == "send_remote_im") {
                    val execStart = System.currentTimeMillis()
                    val statusMsg = executeSendRemoteIm(resultData)
                    val execMs = System.currentTimeMillis() - execStart
                    val totalMsSend = System.currentTimeMillis() - stepStartTime
                    val ok = statusMsg.startsWith("Sent via Remote IM")
                    recordToolInvocation("send_remote_im", ok, execMs)
                    pendingActionFeedback = statusMsg
                    _stepResults.emit(
                        StepResult(
                            step,
                            "send_remote_im",
                            thought,
                            ok,
                            statusMsg,
                            totalMsSend,
                            false,
                            debugInfo,
                        )
                    )
                    delay(200)
                    continue
                }

                if (actionType == "notify_user") {
                    val execStart = System.currentTimeMillis()
                    val statusMsg = executeNotifyUser(resultData)
                    val execMs = System.currentTimeMillis() - execStart
                    val totalMsNotify = System.currentTimeMillis() - stepStartTime
                    val ok = statusMsg.startsWith("Posted local notification")
                    recordToolInvocation("notify_user", ok, execMs)
                    pendingActionFeedback = statusMsg
                    _stepResults.emit(
                        StepResult(
                            step,
                            "notify_user",
                            thought,
                            ok,
                            statusMsg,
                            totalMsNotify,
                            false,
                            debugInfo,
                        )
                    )
                    delay(200)
                    continue
                }

                if (actionType == "web_remote") {
                    val execStart = System.currentTimeMillis()
                    val (ok, statusMsg) = executeWebRemote(resultData)
                    val execMs = System.currentTimeMillis() - execStart
                    val totalMsWeb = System.currentTimeMillis() - stepStartTime
                    recordToolInvocation("web_remote", ok, execMs)
                    pendingActionFeedback = statusMsg
                    _stepResults.emit(
                        StepResult(
                            step,
                            "web_remote",
                            thought,
                            ok,
                            statusMsg,
                            totalMsWeb,
                            false,
                            debugInfo,
                        )
                    )
                    delay(200)
                    continue
                }

                if (actionType == "proxy") {
                    val execStart = System.currentTimeMillis()
                    val (ok, statusMsg) = executeProxy(resultData)
                    val execMs = System.currentTimeMillis() - execStart
                    val totalMsProxy = System.currentTimeMillis() - stepStartTime
                    recordToolInvocation("proxy", ok, execMs)
                    pendingActionFeedback = statusMsg
                    _stepResults.emit(
                        StepResult(
                            step,
                            "proxy",
                            thought,
                            ok,
                            statusMsg,
                            totalMsProxy,
                            false,
                            debugInfo,
                        )
                    )
                    delay(200)
                    continue
                }

                // === SUB-AGENT DELEGATION ===
                // A single delegate action still goes through the same runner
                // as a parallel batch; the child cannot touch the screen.
                if (actionType == "delegate") {
                    val delegateAgent = (resultData["agent_name"] as? String)
                        ?.trim()?.ifBlank { null } ?: "sub agent"
                    val delegateTask = (resultData["task"] as? String)?.trim().orEmpty().take(200)
                    when (val permission = authorizeAction(
                        "delegate",
                        "delegate to \"$delegateAgent\": $delegateTask",
                        step,
                    )) {
                        PermissionOutcome.Allowed -> Unit
                        PermissionOutcome.Cancelled -> {
                            _state.value = AgentState.Idle()
                            return
                        }
                        is PermissionOutcome.Denied -> {
                            pendingActionFeedback = permission.feedback
                            emitPermissionDenied(
                                step, "delegate", thought, permission.feedback,
                                debugInfo, stepStartTime,
                            )
                            delay(200)
                            continue
                        }
                    }
                    val totalMsDelegate = System.currentTimeMillis() - stepStartTime
                    _state.value = AgentState.Running(step, "Delegating to sub agent...")
                    val delegateStartedAt = System.currentTimeMillis()
                    val feedback = runSubAgentAction(resultData, step)
                    recordToolInvocation("delegate", true, System.currentTimeMillis() - delegateStartedAt)
                    pendingActionFeedback = feedback
                    _stepResults.emit(
                        StepResult(
                            step = step,
                            actionType = "delegate",
                            thought = thought,
                            success = true,
                            detail = feedback.take(800),
                            durationMs = totalMsDelegate,
                            completed = false,
                            debugInfo = debugInfo,
                        )
                    )
                    delay(200)
                    continue
                }

                if (actionType == "acp") {
                    val serverName = (resultData["acp_server"] as? String)
                        ?.trim()?.ifBlank { null } ?: "default ACP"
                    val acpTask = (resultData["task"] as? String)?.trim().orEmpty().take(200)
                    when (val permission = authorizeAction(
                        "acp",
                        "acp ($serverName): $acpTask",
                        step,
                    )) {
                        PermissionOutcome.Allowed -> Unit
                        PermissionOutcome.Cancelled -> {
                            _state.value = AgentState.Idle()
                            return
                        }
                        is PermissionOutcome.Denied -> {
                            pendingActionFeedback = permission.feedback
                            emitPermissionDenied(
                                step, "acp", thought, permission.feedback,
                                debugInfo, stepStartTime,
                            )
                            delay(200)
                            continue
                        }
                    }
                    _state.value = AgentState.Running(step, "Running remote ACP ($serverName)...")
                    val acpStartedAt = System.currentTimeMillis()
                    val (acpOk, feedback) = runRemoteAcpAction(resultData, step)
                    val acpMs = System.currentTimeMillis() - acpStartedAt
                    val totalMsAcp = System.currentTimeMillis() - stepStartTime
                    recordToolInvocation("acp", acpOk, acpMs)
                    val timingLine = "Step $step TIMING: capture=${captureMs}ms encode=${encodeMs}ms llm=${llmMs}ms action=${acpMs}ms total=${totalMsAcp}ms [acp]"
                    Log.i(TAG, timingLine)
                    DebugLogBuffer.i(TAG, timingLine)
                    pendingActionFeedback = feedback
                    _stepResults.emit(
                        StepResult(
                            step = step,
                            actionType = "acp",
                            thought = thought,
                            success = acpOk,
                            detail = feedback.take(800),
                            durationMs = acpMs,
                            completed = false,
                            debugInfo = appendTimingToDebugInfo(debugInfo, captureMs, encodeMs, llmMs, acpMs, totalMsAcp),
                        )
                    )
                    delay(200)
                    continue
                }

                if (actionType == "save_routine") {
                    val routineName = (resultData["routine_name"] as? String) ?: ""
                    val routineIcon = (resultData["routine_icon"] as? String) ?: "⚡"
                    val routineInstruction = (resultData["routine_instruction"] as? String) ?: resolvedInstruction.followUp
                    val scheduleType = resultData["schedule_type"] as? String
                    val scheduleTime = resultData["schedule_time"] as? String
                    val scheduleRepeat = resultData["schedule_repeat"] as? String
                    val scheduleInterval = (resultData["schedule_interval"] as? Number)?.toInt()
                    val scheduleLocation = resultData["schedule_location"] as? String
                    val scheduleOnEnter = resultData["schedule_on_enter"] as? Boolean

                    val permissionDescription = buildString {
                        append("save routine \"").append(routineName).append('"')
                        if (!scheduleType.isNullOrBlank()) {
                            append(" (").append(scheduleType).append(')')
                        }
                    }
                    when (val permission = authorizeAction(
                        "save_routine", permissionDescription, step,
                    )) {
                        PermissionOutcome.Allowed -> Unit
                        PermissionOutcome.Cancelled -> {
                            _state.value = AgentState.Idle()
                            return
                        }
                        is PermissionOutcome.Denied -> {
                            pendingActionFeedback = permission.feedback
                            emitPermissionDenied(
                                step, "save_routine", thought, permission.feedback,
                                debugInfo, stepStartTime,
                            )
                            delay(200)
                            continue
                        }
                    }

                    onSaveRoutine?.invoke(
                        routineName, routineIcon, routineInstruction,
                        scheduleType, scheduleTime, scheduleRepeat,
                        scheduleInterval, scheduleLocation, scheduleOnEnter
                    )

                    val totalMs = System.currentTimeMillis() - stepStartTime
                    recordToolInvocation("save_routine", true, 0L)
                    val scheduleDesc = when (scheduleType) {
                        "time" -> "@ $scheduleTime ${scheduleRepeat ?: "daily"}"
                        "interval" -> "every ${scheduleInterval}min"
                        "geofence" -> "${if (scheduleOnEnter != false) "arrive" else "leave"} $scheduleLocation"
                        else -> ""
                    }
                    val desc = if (scheduleDesc.isNotEmpty()) "$routineName ($scheduleDesc)" else routineName
                    Log.i(TAG, "Step $step: save_routine: $desc")
                    _stepResults.emit(
                        StepResult(step, actionType, thought, true,
                            "Routine created: $desc", totalMs, true, debugInfo)
                    )

                    _state.value = AgentState.Idle(resultMessage = "Routine created: $desc")
                    return
                }

                // === LINUX SANDBOX COMMAND ===
                // The Alpine Linux sandbox is a separate capability from phone
                // UI control, so it is handled here instead of ActionExecutor:
                // its output is fed back to the model on the next step.
                if (actionType == "shell") {
                    val command = (resultData["command"] as? String)?.trim().orEmpty()
                    if (command.isEmpty()) {
                        pendingActionFeedback = LlmPrompts.agentFeedback("shell_missing_command")
                        _stepResults.emit(
                            StepResult(step, "shell", thought, false,
                                LlmPrompts.agentFeedback("shell_missing_command"),
                                System.currentTimeMillis() - stepStartTime, false, debugInfo)
                        )
                        delay(200)
                        continue
                    }
                    val timeoutSec = (resultData["timeout_seconds"] as? Number)?.toLong() ?: 600L
                    val timeoutMs = (timeoutSec.coerceIn(1L, 3600L)) * 1000L
                    when (val permission = authorizeAction(
                        "shell", "shell: ${command.take(200)}", step,
                    )) {
                        PermissionOutcome.Allowed -> Unit
                        PermissionOutcome.Cancelled -> {
                            _state.value = AgentState.Idle()
                            return
                        }
                        is PermissionOutcome.Denied -> {
                            pendingActionFeedback = permission.feedback
                            emitPermissionDenied(
                                step, "shell", thought, permission.feedback,
                                debugInfo, stepStartTime,
                            )
                            delay(200)
                            continue
                        }
                    }
                    _state.value = AgentState.Running(step, "Running: ${command.take(80)}")
                    Log.i(TAG, "Step $step shell: ${command.take(200)}")
                    val shellStartedAt = System.currentTimeMillis()
                    val result = try {
                        withContext(Dispatchers.IO) {
                            Sandbox.runShell(command, timeoutMs)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Shell command failed", e)
                        ExecutionCoordinator.CommandResult(
                            output = "Shell error: ${e.message}",
                            exitCode = -1,
                            durationMs = System.currentTimeMillis() - stepStartTime,
                        )
                    }
                    val shellMs = System.currentTimeMillis() - shellStartedAt
                    val totalMsShell = System.currentTimeMillis() - stepStartTime
                    val shellTiming = "Step $step TIMING: capture=${captureMs}ms encode=${encodeMs}ms llm=${llmMs}ms action=${shellMs}ms total=${totalMsShell}ms [shell]"
                    Log.i(TAG, shellTiming)
                    DebugLogBuffer.i(TAG, shellTiming)
                    recordToolInvocation(
                        "shell",
                        result.exitCode == 0,
                        shellMs,
                    )
                    val formatted = Sandbox.formatResult(result)
                    pendingActionFeedback = String.format(
                        LlmPrompts.agentFeedback("shell_result"), formatted
                    )
                    val preview = formatted.lineSequence().take(12).joinToString("\n").take(800)
                    val shellDebugInfo = appendTimingToDebugInfo(debugInfo, captureMs, encodeMs, llmMs, shellMs, totalMsShell)
                    _stepResults.emit(
                        StepResult(
                            step = step,
                            actionType = "shell",
                            thought = thought,
                            success = result.exitCode == 0,
                            detail = "Shell: ${command.take(80)}\n$preview",
                            durationMs = shellMs,
                            completed = false,
                            debugInfo = shellDebugInfo,
                        )
                    )
                    prevActionType = "shell"
                    delay(200)
                    continue
                }

                // === SKILL LOAD ===
                // The system-prompt catalog advertises skill metadata only. The
                // full SKILL.md body is pulled in on demand so unrelated skills
                // never consume context.
                if (actionType == "load_skill") {
                    val skillName = (resultData["skill_name"] as? String)?.trim().orEmpty()
                    val repo = skillRepository
                    if (skillName.isEmpty()) {
                        val message = LlmPrompts.agentFeedback("skill_missing_name")
                        pendingActionFeedback = message
                        recordToolInvocation("load_skill", false, 0L)
                        _stepResults.emit(
                            StepResult(
                                step = step,
                                actionType = "load_skill",
                                thought = thought,
                                success = false,
                                detail = message,
                                durationMs = System.currentTimeMillis() - stepStartTime,
                                completed = false,
                                debugInfo = debugInfo
                            )
                        )
                        delay(200)
                        continue
                    }
                    val skill = repo?.findSkill(skillName)?.takeIf { it.enabled }
                    val body = if (skill != null) repo?.readSkillBody(skill) else null
                    if (repo == null || skill == null || body.isNullOrBlank()) {
                        val names = runCatching {
                            repo?.getEnabled()?.joinToString(", ") { it.name }.orEmpty()
                        }.getOrDefault("")
                        val suffix = if (names.isBlank()) "" else String.format(
                            LlmPrompts.agentFeedback("skills_available_suffix"),
                            names
                        )
                        val message = String.format(
                            LlmPrompts.agentFeedback("skill_not_found"),
                            skillName,
                            suffix
                        )
                        pendingActionFeedback = message
                        Log.w(TAG, "Step $step load_skill failed: $message")
                        recordToolInvocation("load_skill", false, 0L)
                        _stepResults.emit(
                            StepResult(
                                step = step,
                                actionType = "load_skill",
                                thought = thought,
                                success = false,
                                detail = message,
                                durationMs = System.currentTimeMillis() - stepStartTime,
                                completed = false,
                                debugInfo = debugInfo
                            )
                        )
                        delay(200)
                        continue
                    }
                    repo.recordUse(skill)
                    recordToolInvocation("load_skill", true, 0L)
                    pendingActionFeedback = String.format(
                        LlmPrompts.agentFeedback("skill_loaded"),
                        skill.name,
                        repo.guestDir(skill),
                        body
                    )
                    Log.i(TAG, "Step $step loaded skill '${skill.name}' (${body.length} chars)")
                    _stepResults.emit(
                        StepResult(
                            step = step,
                            actionType = "load_skill",
                            thought = thought,
                            success = true,
                            detail = "Loaded skill: ${skill.name}",
                            durationMs = System.currentTimeMillis() - stepStartTime,
                            completed = false,
                            debugInfo = debugInfo
                        )
                    )
                    delay(200)
                    continue
                }

                // === BUILT-IN BROWSER ===
                // browser_use drives an app-owned WebView, not the phone's
                // virtual display. Its result carries a page screenshot which
                // becomes the next observation frame.
                if (actionType == "browser_use") {
                    val input = BrowserActionInput.fromMap(resultData)
                    val browserTool = browser
                    if (input == null) {
                        val message = "Invalid browser_use input: missing or unknown 'browser_action'."
                        pendingActionFeedback = message
                        recordToolInvocation("browser_use", false, 0L)
                        _stepResults.emit(
                            StepResult(
                                step = step,
                                actionType = "browser_use",
                                thought = thought,
                                success = false,
                                detail = message,
                                durationMs = System.currentTimeMillis() - stepStartTime,
                                completed = false,
                                debugInfo = debugInfo
                            )
                        )
                        delay(200)
                        continue
                    }
                    if (browserTool == null) {
                        val message = "The built-in browser is unavailable in this session."
                        pendingActionFeedback = message
                        recordToolInvocation("browser_use", false, 0L)
                        _stepResults.emit(
                            StepResult(
                                step = step,
                                actionType = "browser_use",
                                thought = thought,
                                success = false,
                                detail = message,
                                durationMs = System.currentTimeMillis() - stepStartTime,
                                completed = false,
                                debugInfo = debugInfo
                            )
                        )
                        delay(200)
                        continue
                    }

                    when (val permission = authorizeAction(
                        "browser_use",
                        "browser: ${input.action.value}",
                        step,
                    )) {
                        PermissionOutcome.Allowed -> Unit
                        PermissionOutcome.Cancelled -> {
                            _state.value = AgentState.Idle()
                            return
                        }
                        is PermissionOutcome.Denied -> {
                            pendingActionFeedback = permission.feedback
                            emitPermissionDenied(
                                step, "browser_use", thought, permission.feedback,
                                debugInfo, stepStartTime,
                            )
                            delay(200)
                            continue
                        }
                    }

                    _state.value = AgentState.Running(
                        step,
                        "Browser: ${input.action.value}"
                    )
                    Log.i(TAG, "Step $step browser_use: ${input.action.value}")
                    val browserStartedAt = System.currentTimeMillis()
                    val result = try {
                        browserTool.execute(input)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "browser_use failed", e)
                        BrowserResult.error(e.message ?: "Browser action failed")
                    }
                    val browserMs = System.currentTimeMillis() - browserStartedAt
                    val totalMsBrowser = System.currentTimeMillis() - stepStartTime
                    val browserTiming = "Step $step TIMING: capture=${captureMs}ms encode=${encodeMs}ms llm=${llmMs}ms action=${browserMs}ms total=${totalMsBrowser}ms [browser_use]"
                    Log.i(TAG, browserTiming)
                    DebugLogBuffer.i(TAG, browserTiming)
                    recordToolInvocation(
                        "browser_use",
                        result.success,
                        browserMs,
                    )

                    pendingActionFeedback = result.text
                    result.screenshotBase64?.let {
                        pendingBrowserScreenshot = it
                        lastBrowserScreenshot = it
                        forwardNextStepScreenshot = true
                    }

                    val browserDebugInfo = appendTimingToDebugInfo(debugInfo, captureMs, encodeMs, llmMs, browserMs, totalMsBrowser)
                    _stepResults.emit(
                        StepResult(
                            step = step,
                            actionType = "browser_use",
                            thought = thought,
                            success = result.success,
                            detail = result.text,
                            durationMs = browserMs,
                            completed = false,
                            debugInfo = browserDebugInfo
                        )
                    )
                    prevActionType = "browser_use"
                    prevViewTree = null
                    browserContextActive = true
                    delay(150)
                    continue
                }

                // === ACT ===
                val t3 = System.currentTimeMillis()
                val action = Action.fromMap(resultData)
                when (val permission = authorizeAction(
                    action.typeName, describeAction(action), step,
                )) {
                    PermissionOutcome.Allowed -> Unit
                    PermissionOutcome.Cancelled -> {
                        _state.value = AgentState.Idle()
                        return
                    }
                    is PermissionOutcome.Denied -> {
                        pendingActionFeedback = permission.feedback
                        emitPermissionDenied(
                            step, action.typeName, thought, permission.feedback,
                            debugInfo, stepStartTime,
                        )
                        delay(200)
                        continue
                    }
                }
                _state.value = AgentState.Running(
                    step,
                    if (action is Action.Wait) "Waiting..." else "Executing: $actionType"
                )

                when (val repeatDecision = actionRepeatGuard.evaluate(action, screenFingerprint)) {
                    is ActionRepeatGuard.Decision.Block -> {
                        val totalMs = System.currentTimeMillis() - stepStartTime
                        pendingActionFeedback = repeatDecision.feedback
                        recordToolInvocation(action.typeName, false, 0L)
                        Log.w(TAG, "Step $step action blocked by repeat guard: ${repeatDecision.feedback}")
                        _stepResults.emit(
                            StepResult(
                                step = step,
                                actionType = action.typeName,
                                thought = thought,
                                success = false,
                                detail = repeatDecision.feedback,
                                durationMs = totalMs,
                                completed = false,
                                debugInfo = debugInfo
                            )
                        )
                        _state.value = AgentState.Running(step, "Waiting...")
                        delay(300)
                        recordSettleWait(300L)
                        continue
                    }
                    ActionRepeatGuard.Decision.Allow -> Unit
                }

                val frameGenBeforeAction = if (vdm != null && vdm.hasLocalDisplay) {
                    vdm.currentFrameGeneration()
                } else {
                    -1L
                }
                val stepResult = actionExecutor.execute(action, step)
                // A phone action means the task is back on the device UI; the
                // next observation must come from the virtual display again.
                browserContextActive = false
                if (stepResult.success) {
                    actionRepeatGuard.recordExecuted(action, screenFingerprint)
                    if (actionType in SIDE_EFFECT_ACTIONS ||
                        (action is Action.Wait && prevStepOperatedScreen && !usingBrowserFrame)
                    ) {
                        forwardNextStepScreenshot = true
                    }
                }

                // Feed action failure back to LLM in the next iteration
                if (!stepResult.success) {
                    pendingActionFeedback = String.format(LlmPrompts.agentFeedback("action_failed"), stepResult.detail)
                    val failMsg = "Step $step action failed ($actionType): ${stepResult.detail}"
                    Log.w(TAG, failMsg)
                    DebugLogBuffer.w(TAG, failMsg)
                } else if (actionType == "list_apps") {
                    pendingActionFeedback = stepResult.detail
                    Log.i(TAG, "Step $step list_apps result: ${stepResult.detail.take(200)}")
                }

                val actionMs = System.currentTimeMillis() - t3
                recordToolInvocation(actionType, stepResult.success, actionMs)

                val totalMs = System.currentTimeMillis() - stepStartTime
                val timingLine = "Step $step TIMING: capture=${captureMs}ms encode=${encodeMs}ms llm=${llmMs}ms action=${actionMs}ms total=${totalMs}ms [$actionType]"
                Log.i(TAG, timingLine)
                DebugLogBuffer.i(TAG, timingLine)

                val stepDebugInfo = appendTimingToDebugInfo(debugInfo, captureMs, encodeMs, llmMs, actionMs, totalMs)
                val finalResult = stepResult.copy(
                    completed = false,
                    durationMs = actionMs,
                    debugInfo = stepDebugInfo
                )
                _stepResults.emit(finalResult)

                // Wait for screen update before next step
                prevViewTree = viewTree
                prevActionType = actionType
                _state.value = AgentState.Running(step, "Waiting...")
                val settledMs = waitForScreenSettle(vdm, actionType, frameGenBeforeAction)
                recordSettleWait(settledMs)

                // Trim conversation history. With compression enabled the
                // token-based fold keeps the list small, so only a generous
                // hard safety cap applies; without it, keep the legacy cap.
                if (!contextCompressionEnabled && messages.size > MAX_HISTORY_MESSAGES) {
                    val systemMsg = messages[0]
                    val recent = messages.takeLast(MAX_HISTORY_MESSAGES - 1)
                    messages.clear()
                    messages.add(systemMsg)
                    messages.addAll(recent)
                } else if (contextCompressionEnabled && messages.size > MAX_HISTORY_MESSAGES_COMPRESSED) {
                    val headEnd = ContextCompressionPlanner.firstRawMessageIndex(messages)
                    val head = messages.take(headEnd)
                    var tail = messages.drop(headEnd).takeLast(MAX_HISTORY_MESSAGES_COMPRESSED - head.size)
                    val hasSummary = head.any {
                        ai.sillygirl.engine.context.ContextSummaryMessage.isSummaryMessage(it)
                    }
                    val requiredFirstRole = if (hasSummary) "assistant" else "user"
                    while (tail.isNotEmpty() && tail.first()["role"] != requiredFirstRole) {
                        tail = tail.drop(1)
                    }
                    messages.clear()
                    messages.addAll(head)
                    messages.addAll(tail)
                }
            }

            // Max steps reached
            Log.w(TAG, "max_steps reached at step $maxSteps, stopping agent")
            _state.value = AgentState.Idle(resultMessage = String.format(LlmPrompts.agentFeedback("max_steps_reached"), maxSteps))
            _stepResults.emit(
                StepResult(maxSteps, "max_steps", "Reached max steps ($maxSteps)",
                    false, "Max steps reached", 0, true)
            )

        } catch (e: CancellationException) {
            Log.i(TAG, "Agent loop cancelled")
            _state.value = AgentState.Idle()
        } catch (e: Exception) {
            Log.e(TAG, "Agent loop error", e)
            _state.value = AgentState.Error(e.message ?: "Unknown error")
        } finally {
            VirtualMouseCursor.reset()
            // Keep the final snapshot available for the settings viewer.
            ContextCompressionStore.publish(
                contextCompressor.snapshot(messages, running = false)
            )
            llmClient.setCallObserver(null)
            _metrics.update { it.finalized() }
        }
    }

    /**
     * Expand a leading `/<skill-name> [task]`. [firstStep] asks the model to
     * load the skill; [followUp] is the shorter instruction used on later
     * steps so the load directive is not repeated every turn. Unknown tokens
     * (built-in commands or plain text starting with "/") pass through
     * unchanged.
     */
    private data class ResolvedInstruction(val firstStep: String, val followUp: String)

    private suspend fun resolveSlashSkillInstruction(instruction: String): ResolvedInstruction {
        val passthrough = ResolvedInstruction(instruction, instruction)
        val invocation = SlashCommands.parse(instruction) ?: return passthrough
        val repo = skillRepository ?: return passthrough
        val enabled = runCatching { repo.getEnabled() }.getOrNull().orEmpty()
        val skill = enabled.firstOrNull {
            it.id.equals(invocation.token, ignoreCase = true) ||
                it.name.equals(invocation.token, ignoreCase = true)
        } ?: return passthrough
        Log.i(
            TAG,
            "Slash skill invocation: ${skill.name} (${skill.id}), " +
                "args=${invocation.rest.length} chars"
        )
        return ResolvedInstruction(
            firstStep = LlmPrompts.slashSkillInstruction(
                skill.id, skill.name, invocation.rest
            ),
            followUp = LlmPrompts.slashSkillFollowUp(skill.name, invocation.rest),
        )
    }

    /**
     * Capture a frame from the virtual display.
     *
     * Strategy:
     * 1. ScreenCapture API (SurfaceFlinger, API 36+) — fast, works for most windows
     * 2. If ScreenCapture returns null (API <36) or all-black (FLAG_SECURE),
     *    fall back to ImageReader capture which reads directly from the VD's
     *    own surface and works on all API levels.
     *
     * Recovery: After 3 consecutive failures, launches home on the VD to ensure
     * an Activity is rendered (fixes empty VD state after failed app launch).
     */
    private class AnnotatedFrames(
        val modelBase64: String,
        val somBase64: String?,
        val preSomBase64: String? = null,
    )

    /**
     * Draw coordinate grid, virtual mouse cursor, and Set-of-Marks onto the VD
     * screenshot in a single decode/encode pass.
     */
    private fun annotateVdScreenshot(
        rawBase64: String,
        rawJpegBytes: ByteArray?,
        displayId: Int,
        displayWidth: Int,
        displayHeight: Int,
        drawGrid: Boolean,
        somElements: List<ai.sillygirl.accessibility.UiElement>,
        needPreSomCopy: Boolean,
    ): AnnotatedFrames {
        val cursorState = VirtualMouseCursor.state.value
        val drawCursor = cursorState.visible && cursorState.displayId == displayId
        val markableSom = if (somElements.isNotEmpty()) {
            SomAnnotator.selectMarkableElements(somElements, displayWidth, displayHeight)
        } else {
            emptyList()
        }
        val drawSom = markableSom.isNotEmpty()
        if (!drawGrid && !drawCursor && !drawSom) {
            return AnnotatedFrames(modelBase64 = rawBase64, somBase64 = null)
        }

        val bytes = rawJpegBytes ?: try {
            android.util.Base64.decode(rawBase64, android.util.Base64.DEFAULT)
        } catch (_: Exception) {
            return AnnotatedFrames(modelBase64 = rawBase64, somBase64 = null)
        }
        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        } ?: return AnnotatedFrames(modelBase64 = rawBase64, somBase64 = null)

        val bitmap = if (decoded.isMutable) {
            decoded
        } else {
            val copy = decoded.copy(Bitmap.Config.ARGB_8888, true)
            decoded.recycle()
            copy ?: return AnnotatedFrames(modelBase64 = rawBase64, somBase64 = null)
        }

        return try {
            if (drawGrid) {
                CoordinateGridAnnotator.drawOnBitmap(bitmap, displayWidth, displayHeight)
            }
            if (drawCursor) {
                VirtualMouseCursor.drawOnBitmap(bitmap, displayId)
            }
            val preSomBase64 = if (needPreSomCopy) {
                if (drawGrid || drawCursor) encodeAnnotatedBitmap(bitmap) else rawBase64
            } else {
                null
            }
            val somBase64 = if (drawSom) {
                SomAnnotator.drawOnBitmap(bitmap, markableSom, displayWidth, displayHeight)
                encodeAnnotatedBitmap(bitmap)
            } else {
                null
            }
            val finalBase64 = somBase64 ?: encodeAnnotatedBitmap(bitmap)
            AnnotatedFrames(
                modelBase64 = finalBase64,
                somBase64 = somBase64,
                preSomBase64 = preSomBase64,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to annotate VD screenshot", e)
            AnnotatedFrames(modelBase64 = rawBase64, somBase64 = null)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun encodeAnnotatedBitmap(bitmap: Bitmap): String {
        val rgb = ImageUtil.convertToRgb(bitmap)
        return try {
            ImageUtil.toJpegBase64(rgb, 85)
        } finally {
            if (rgb !== bitmap) rgb.recycle()
        }
    }

    private fun appendTimingToDebugInfo(
        debugInfo: String?,
        captureMs: Long,
        encodeMs: Long,
        llmMs: Long,
        actionMs: Long,
        totalMs: Long,
    ): String? {
        if (!debugMode) return debugInfo
        val line = "timing: capture=${captureMs}ms encode=${encodeMs}ms llm=${llmMs}ms action=${actionMs}ms total=${totalMs}ms"
        return if (debugInfo.isNullOrBlank()) line else "$debugInfo\n$line"
    }

    /**
     * Wait for the UI to settle after an action.
     *
     * When a local VirtualDisplay ImageReader is available, polls the frame
     * generation so fast UI updates proceed after a brief 150ms stabilization
     * window instead of always sleeping a full 1000-2000ms.
     */
    private suspend fun waitForScreenSettle(
        vdm: VirtualDisplayManager?,
        actionType: String,
        frameGenBefore: Long,
    ): Long {
        if (actionType == "wait" || actionType == "list_apps") return 0L
        val startedAt = System.currentTimeMillis()
        if (vdm != null && vdm.hasLocalDisplay && frameGenBefore >= 0L) {
            val minWaitMs = if (actionType == "open_app") 450L else 200L
            val maxWaitMs = if (actionType == "open_app") 1500L else 800L
            delay(minWaitMs)
            while (System.currentTimeMillis() - startedAt < maxWaitMs) {
                if (vdm.currentFrameGeneration() > frameGenBefore) {
                    delay(150L)
                    break
                }
                delay(100L)
            }
            return (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        }
        val fixedMs = if (actionType == "open_app") 1200L else 500L
        delay(fixedMs)
        return fixedMs
    }

    private class CapturedScreen(
        val base64: String,
        val jpegBytes: ByteArray? = null,
        val fingerprint: ScreenFingerprint? = null,
        val isStrictlyBlack: Boolean? = null,
        /** True when this frame came from the virtual display itself. */
        val isVdFrame: Boolean = false,
    )

    private fun analyzeBase64(base64: String): CapturedScreen {
        val bytes: ByteArray? = try {
            android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
        } catch (_: Exception) {
            null
        }
        if (bytes == null) return CapturedScreen(base64 = base64)
        val sampled = ai.sillygirl.capture.ImageUtil.decodeSampledBitmap(bytes, maxDimension = 256)
            ?: return CapturedScreen(base64 = base64, jpegBytes = bytes)
        return try {
            CapturedScreen(
                base64 = base64,
                jpegBytes = bytes,
                fingerprint = ScreenFingerprint.fromBitmap(sampled),
                isStrictlyBlack = isBitmapStrictlyBlack(sampled),
            )
        } finally {
            sampled.recycle()
        }
    }

    private suspend fun capturePhysicalScreen(): CapturedScreen? = withContext(Dispatchers.IO) {
        val base64 = ScreenCapture.captureBase64() ?: return@withContext null
        analyzeBase64(base64)
    }

    /**
     * Capture a frame from the virtual display.
     *
     * Strategy:
     * 1. ScreenCapture API (SurfaceFlinger, API 36+) — fast, works for most windows
     * 2. If ScreenCapture returns null (API <36) or all-black (FLAG_SECURE),
     *    fall back to ImageReader capture which reads directly from the VD's
     *    own surface and works on all API levels.
     *
     * Recovery: After 3 consecutive failures, launches home on the VD to ensure
     * an Activity is rendered (fixes empty VD state after failed app launch).
     */
    private suspend fun captureVirtualDisplay(vdm: VirtualDisplayManager, step: Int): CapturedScreen? {
        for (attempt in 1..VD_CAPTURE_MAX_ATTEMPTS) {
            if (vdm.hasLocalDisplay) {
                val irBitmap = withContext(Dispatchers.IO) {
                    vdm.captureViaImageReader(timeoutMs = VD_IMAGE_READER_TIMEOUT_MS)
                }
                if (irBitmap != null) {
                    Log.d(TAG, "Step $step: captured via local ImageReader (${irBitmap.width}x${irBitmap.height})")
                    if (isBitmapBlack(irBitmap)) {
                        Log.w(TAG, "ImageReader returned black frame (FLAG_SECURE?) — returning for handoff detection")
                    }
                    if (shouldUsePhysicalFallback(vdm, isBitmapBlank(irBitmap))) {
                        Log.w(TAG, "Step $step: VD frame is blank — trying physical/shell capture")
                        val physical = capturePhysicalFallback(step)
                        if (physical != null) {
                            irBitmap.recycle()
                            return physical
                        }
                    }
                    val fingerprint = ScreenFingerprint.fromBitmap(irBitmap)
                    val strictlyBlack = isBitmapStrictlyBlack(irBitmap)
                    val jpegBytes = ScreenCapture.captureJpegBytes(
                        virtualDisplayBitmap = irBitmap,
                        maxWidth = 0
                    )
                        ?: return null
                    val base64 = android.util.Base64.encodeToString(jpegBytes, android.util.Base64.NO_WRAP)
                    return CapturedScreen(
                        base64, jpegBytes, fingerprint, strictlyBlack,
                        isVdFrame = true,
                    )
                }
            } else {
                Log.d(TAG, "Step $step: remote VD, skipping local ImageReader")
            }

            // Fallback 1: backend capture via Binder
            val backendBase64 = withContext(Dispatchers.IO) {
                Log.d(TAG, "Step $step: trying backend capture (displayId=${vdm.displayId}, backend=${ScreenCapture.backend.javaClass.simpleName})")
                ScreenCapture.captureBase64(displayId = vdm.displayId, maxWidth = 0)
            }
            if (backendBase64 != null) {
                Log.d(TAG, "Step $step: captured via backend (${backendBase64.length} chars)")
                val backendBytes: ByteArray? = try {
                    android.util.Base64.decode(backendBase64, android.util.Base64.DEFAULT)
                } catch (_: Exception) {
                    null
                }
                val sampled = backendBytes?.let {
                    ai.sillygirl.capture.ImageUtil.decodeSampledBitmap(it, maxDimension = 256)
                }
                val fingerprint: ScreenFingerprint?
                val strictlyBlack: Boolean?
                val likelyBlack: Boolean
                val isBlank: Boolean
                if (sampled != null) {
                    try {
                        fingerprint = ScreenFingerprint.fromBitmap(sampled)
                        strictlyBlack = isBitmapStrictlyBlack(sampled)
                        likelyBlack = isBitmapLikelyBlack(sampled)
                        isBlank = isBitmapBlank(sampled)
                    } finally {
                        sampled.recycle()
                    }
                } else {
                    fingerprint = null
                    strictlyBlack = null
                    likelyBlack = false
                    isBlank = false
                }
                if (likelyBlack) {
                    Log.w(TAG, "Backend capture returned black frame (FLAG_SECURE?) — returning for handoff detection")
                }
                if (shouldUsePhysicalFallback(vdm, isBlank)) {
                    Log.w(TAG, "Step $step: VD frame is blank — trying physical/shell capture")
                    val physical = capturePhysicalFallback(step)
                    if (physical != null) return physical
                }
                return CapturedScreen(
                    backendBase64, backendBytes, fingerprint, strictlyBlack,
                    isVdFrame = true,
                )
            }
            Log.w(TAG, "Step $step: backend capture returned null")

            // Recovery: after 3 failed attempts, launch home on VD to ensure content renders
            if (attempt == VD_CAPTURE_RECOVERY_THRESHOLD) {
                val topTask = vdm.getTopTaskIdOnDisplay(vdm.displayId)
                if (topTask == null || topTask <= 0) {
                    Log.w(TAG, "VD empty after $attempt capture failures, launching home")
                    withContext(Dispatchers.IO) {
                        ScreenCapture.backend.ensureVdHasContent(vdm.displayId)
                    }
                    delay(1000)  // Wait for home to render a frame
                } else {
                    Log.w(TAG, "VD has task $topTask but no new frame — using cached frame")
                }
            } else if (attempt < VD_CAPTURE_MAX_ATTEMPTS) {
                Log.d(TAG, "VD capture failed at step $step (attempt $attempt/$VD_CAPTURE_MAX_ATTEMPTS), waiting ${VD_CAPTURE_RETRY_DELAY_MS}ms...")
                delay(VD_CAPTURE_RETRY_DELAY_MS)
            }
        }
        Log.w(TAG, "VD capture failed at step $step after $VD_CAPTURE_MAX_ATTEMPTS attempts")
        return null
    }

    /**
     * Decide whether a blank VD frame should be replaced by a physical/shell
     * screenshot. Only do this while the VD has never produced real content in
     * this run (e.g. an emulator whose virtual display cannot host tasks).
     * Blank frames after real content are FLAG_SECURE/splash screens and are
     * left alone so the handoff logic still sees them.
     */
    private fun shouldUsePhysicalFallback(vdm: VirtualDisplayManager, blank: Boolean): Boolean {
        if (vdm.displayId == 0) return false
        if (!blank) {
            sawNonBlankVdFrame = true
            return false
        }
        return !sawNonBlankVdFrame
    }

    /**
     * Capture the physical display through the same shell-backed path used for
     * display 0 (ScreenCapture API -> SurfaceControl -> `screencap`). Returns
     * null when the physical screen is blank too.
     */
    private suspend fun capturePhysicalFallback(step: Int): CapturedScreen? = withContext(Dispatchers.IO) {
        val base64 = try {
            ScreenCapture.captureBase64()
        } catch (e: Exception) {
            Log.w(TAG, "Step $step: physical fallback capture failed", e)
            null
        } ?: return@withContext null

        val bytes: ByteArray? = try {
            android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
        } catch (_: Exception) {
            null
        }
        val sampled = bytes?.let {
            ai.sillygirl.capture.ImageUtil.decodeSampledBitmap(it, maxDimension = 256)
        }
        if (sampled != null) {
            val isBlank = try { isBitmapBlank(sampled) } finally { sampled.recycle() }
            if (isBlank) {
                Log.w(TAG, "Step $step: physical fallback is blank too")
                return@withContext null
            }
        }
        Log.i(TAG, "Step $step: using physical/shell screenshot (${base64.length} chars)")
        analyzeBase64(base64)
    }

    /**
     * True when every sampled pixel is within [BLANK_TOLERANCE] of the center
     * pixel — i.e. an empty white/black/transparent frame. Used to detect a
     * virtual display that never rendered anything.
     */
    private fun isBitmapBlank(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w == 0 || h == 0) return true
        val reference = bitmap.getPixel(w / 2, h / 2)
        val refR = (reference shr 16) and 0xFF
        val refG = (reference shr 8) and 0xFF
        val refB = reference and 0xFF
        val samples = 24
        for (i in 1..samples) {
            for (j in 1..samples) {
                val pixel = bitmap.getPixel(w * i / (samples + 1), h * j / (samples + 1))
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                if (kotlin.math.abs(r - refR) > BLANK_TOLERANCE ||
                    kotlin.math.abs(g - refG) > BLANK_TOLERANCE ||
                    kotlin.math.abs(b - refB) > BLANK_TOLERANCE
                ) {
                    return false
                }
            }
        }
        return true
    }

    private fun isBlankCapture(base64Jpeg: String): Boolean {
        return try {
            val bytes = android.util.Base64.decode(base64Jpeg, android.util.Base64.DEFAULT)
            val bitmap = ai.sillygirl.capture.ImageUtil.decodeSampledBitmap(bytes, maxDimension = 256)
                ?: return false
            try {
                isBitmapBlank(bitmap)
            } finally {
                bitmap.recycle()
            }
        } catch (_: Exception) {
            false
        }
    }

    // ── Sub-agent dispatch ──────────────────────────────────────────────

    /**
     * Actions that can run concurrently without touching the phone UI.
     *
     * `delegate` is only safe when delegation is actually configured; if it is
     * not, the action falls through to the single path, where the runner
     * returns a precise refusal instead of silently dropping it.
     */
    private fun isParallelSafeAction(action: Map<String, Any?>): Boolean {
        return when (action["action_type"] as? String) {
            "shell", "note", "remember", "memory", "send_remote_im", "notify_user", "web_remote", "proxy", "acp" -> true
            "delegate" -> subAgentRunner != null &&
                subAgentConfig.delegationEnabled &&
                agentDepth < subAgentConfig.maxDepth
            else -> false
        }
    }

    private suspend fun executeParallelBatchActions(
        actions: List<Map<String, Any?>>,
        step: Int,
        notes: MutableMap<String, String>,
    ): List<String> = coroutineScope {
        actions.map { action ->
            async { executeParallelAction(action, step, notes) }
        }.awaitAll()
    }

    private suspend fun executeParallelAction(
        action: Map<String, Any?>,
        step: Int,
        notes: MutableMap<String, String>,
    ): String {
        return when (action["action_type"] as? String) {
            "shell" -> {
                val command = (action["command"] as? String)?.trim().orEmpty()
                val denial = authorizeParallelAction(
                    "shell", "shell: ${command.take(200)}", step,
                )
                denial ?: runShellAction(action, step)
            }
            "note" -> {
                val note = (action["note"] as? String)?.trim().orEmpty()
                if (note.isEmpty()) {
                    "The note action needs a non-empty note field."
                } else {
                    val (key, value) = recordNote(notes, note)
                    "Note recorded: $key = $value"
                }
            }
            "remember" -> {
                val key = (action["memory_key"] as? String)?.trim().orEmpty()
                val value = (action["memory_value"] as? String)?.trim().orEmpty()
                if (key.isEmpty() || value.isEmpty()) {
                    "The remember action needs memory_key and memory_value."
                } else {
                    memoryRepository?.upsert(
                        key = key,
                        value = value,
                        category = (action["memory_category"] as? String).orEmpty(),
                        source = GlobalMemoryEntity.SOURCE_AI,
                    )
                    memoryDirty = true
                    "Remembered: $key"
                }
            }
            "memory" -> executeMemoryAction(action).message
            "delegate" -> {
                val agentName = (action["agent_name"] as? String)
                    ?.trim()?.ifBlank { null } ?: "sub agent"
                val task = (action["task"] as? String)?.trim().orEmpty().take(200)
                val denial = authorizeParallelAction(
                    "delegate", "delegate to \"$agentName\": $task", step,
                )
                denial ?: runSubAgentAction(action, step)
            }
            "acp" -> {
                val serverName = (action["acp_server"] as? String)
                    ?.trim()?.ifBlank { null } ?: "default ACP"
                val task = (action["task"] as? String)?.trim().orEmpty().take(200)
                val denial = authorizeParallelAction(
                    "acp", "acp ($serverName): $task", step,
                )
                denial ?: runRemoteAcpAction(action, step).second
            }
            "send_remote_im" -> executeSendRemoteIm(action)
            "notify_user" -> executeNotifyUser(action)
            "web_remote" -> executeWebRemote(action).second
            "proxy" -> executeProxy(action).second
            else -> ""
        }
    }

    private suspend fun runRemoteAcpAction(
        action: Map<String, Any?>,
        step: Int,
    ): Pair<Boolean, String> {
        val ctx = App.appContext ?: App.agentService
        val servers = ctx?.let { ai.sillygirl.acp.AcpServerRepository(it).loadForMainAgent() }.orEmpty()
        if (servers.isEmpty()) {
            return false to LlmPrompts.agentFeedback("acp_not_configured")
        }
        val task = ((action["task"] as? String) ?: (action["text"] as? String))?.trim().orEmpty()
        if (task.isEmpty()) {
            return false to LlmPrompts.agentFeedback("acp_empty_task")
        }
        val requestedName = (action["acp_server"] as? String)?.trim().orEmpty()
        val target = if (requestedName.isBlank()) {
            servers.first()
        } else {
            servers.firstOrNull { it.name.equals(requestedName, ignoreCase = true) }
                ?: servers.firstOrNull { it.name.contains(requestedName, ignoreCase = true) }
        }
        if (target == null) {
            return false to String.format(
                LlmPrompts.agentFeedback("acp_unknown_server"),
                requestedName,
                servers.joinToString(", ") { it.name },
            )
        }
        Log.i(TAG, "Step $step acp -> ${target.name}: ${task.take(200)}")
        val result = withContext(Dispatchers.IO) {
            ai.sillygirl.acp.AcpClient().runTask(target, task)
        }
        val formatted = if (result.success) {
            String.format(
                LlmPrompts.agentFeedback("acp_result"),
                target.name,
                result.toolCalls,
                result.summary,
            )
        } else {
            String.format(
                LlmPrompts.agentFeedback("acp_failed"),
                target.name,
                result.summary,
            )
        }
        return result.success to formatted
    }

    private suspend fun executeSendRemoteIm(action: Map<String, Any?>): String {
        val message = ((action["remote_im_message"] as? String)
            ?: (action["message"] as? String)
            ?: (action["text"] as? String))?.trim().orEmpty()
        if (message.isEmpty()) {
            return "send_remote_im requires a non-empty remote_im_message."
        }
        val channel = (action["remote_im_channel"] as? String)?.trim()?.ifBlank { null }
        val sender = onSendRemoteIm ?: return "Remote IM sender is not configured."
        return try {
            sender(message, channel)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "send_remote_im failed", e)
            "Failed to send Remote IM: ${e.message}"
        }
    }

    private suspend fun executeNotifyUser(action: Map<String, Any?>): String {
        val title = ((action["notify_title"] as? String)
            ?: (action["title"] as? String))?.trim().orEmpty()
        val message = ((action["notify_message"] as? String)
            ?: (action["message"] as? String)
            ?: (action["text"] as? String))?.trim().orEmpty()
        if (message.isEmpty()) {
            return "notify_user requires a non-empty notify_message."
        }
        val priority = (action["notify_priority"] as? String)?.trim()?.lowercase()
        val highPriority = priority != "normal"
        val notifier = onNotifyUser ?: return "Local notification sender is not configured."
        return try {
            notifier(title, message, highPriority)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "notify_user failed", e)
            "Failed to post local notification: ${e.message}"
        }
    }

    private suspend fun executeMemoryAction(action: Map<String, Any?>): MemoryToolResult {
        val repo = memoryRepository
            ?: return MemoryToolResult(false, "Long-term memory repository is not configured.")
        val result = MemoryToolExecutor(repo).execute(action)
        if (result.mutated) {
            memoryDirty = true
        }
        return result
    }

    private suspend fun executeWebRemote(action: Map<String, Any?>): Pair<Boolean, String> {
        val rawAction = (action["web_remote_action"] as? String)?.trim()?.lowercase().orEmpty()
        val normalized = when (rawAction) {
            "enable", "on", "start", "open" -> "enable"
            "disable", "off", "stop", "close" -> "disable"
            "enable_frp", "frp_on", "start_frp" -> "enable_frp"
            "disable_frp", "frp_off", "stop_frp" -> "disable_frp"
            "status", "urls", "links", "get", "" -> "status"
            else -> return false to "Invalid web_remote_action '$rawAction'. Use 'enable', 'disable', 'enable_frp', 'disable_frp', or 'status'."
        }
        val controller = onWebRemoteControl
            ?: return false to "Web remote control is not configured."
        return try {
            controller(normalized)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "web_remote failed", e)
            false to "Failed to control web remote: ${e.message}"
        }
    }

    private suspend fun executeProxy(action: Map<String, Any?>): Pair<Boolean, String> {
        val controller = onProxyControl
            ?: return false to "Dual-protocol proxy control is not configured."
        return try {
            controller(action)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "proxy failed", e)
            false to "Failed to control dual-protocol proxy: ${e.message}"
        }
    }

    /** Returns an LLM-readable refusal, or null when the action may run. */
    private suspend fun authorizeParallelAction(
        actionType: String,
        description: String,
        step: Int,
    ): String? = when (val permission = authorizeAction(actionType, description, step)) {
        PermissionOutcome.Allowed -> null
        PermissionOutcome.Cancelled -> LlmPrompts.agentFeedback("permission_cancelled")
        is PermissionOutcome.Denied -> permission.feedback
    }

    private suspend fun runShellAction(action: Map<String, Any?>, step: Int): String {
        val command = (action["command"] as? String)?.trim().orEmpty()
        if (command.isEmpty()) return LlmPrompts.agentFeedback("shell_missing_command")
        val timeoutSec = (action["timeout_seconds"] as? Number)?.toLong() ?: 600L
        val timeoutMs = timeoutSec.coerceIn(1L, 3600L) * 1000L
        Log.i(TAG, "Step $step parallel shell: ${command.take(200)}")
        val result = try {
            withContext(Dispatchers.IO) { Sandbox.runShell(command, timeoutMs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Parallel shell command failed", e)
            ExecutionCoordinator.CommandResult(
                output = "Shell error: ${e.message}",
                exitCode = -1,
                durationMs = 0,
            )
        }
        val formatted = Sandbox.formatResult(result)
        _stepResults.emit(
            StepResult(
                step = step,
                actionType = "shell",
                thought = "Shell: ${command.take(80)}",
                success = result.exitCode == 0,
                detail = formatted.take(800),
                durationMs = 0,
                completed = false,
            )
        )
        return String.format(LlmPrompts.agentFeedback("shell_result"), formatted)
    }

    /**
     * Validate and run one delegation. Depth is checked here rather than only
     * in the runner so the main agent gets a model-readable refusal and does
     * not spend a full child LLM call on it.
     */
    private suspend fun runSubAgentAction(
        action: Map<String, Any?>,
        step: Int,
    ): String {
        val runner = subAgentRunner
        if (runner == null || !subAgentConfig.delegationEnabled) {
            return LlmPrompts.agentFeedback("subagent_not_configured")
        }
        if (agentDepth >= subAgentConfig.maxDepth) {
            return String.format(
                LlmPrompts.agentFeedback("subagent_depth_limit"),
                subAgentConfig.maxDepth,
            )
        }
        val targetName = (action["agent_name"] as? String)?.trim().orEmpty()
        val definition: SubAgentDefinition? = SubAgentRoster.resolve(
            targetName,
            subAgentConfig.roster,
        )
        if (definition == null) {
            return String.format(
                LlmPrompts.agentFeedback("subagent_unknown_agent"),
                targetName,
                subAgentConfig.roster.joinToString(", ") { it.name },
            )
        }
        val task = (action["task"] as? String)?.trim().orEmpty()
        if (task.isEmpty()) return LlmPrompts.agentFeedback("subagent_empty_task")

        Log.i(TAG, "Step $step delegating to '${definition.name}' (depth ${agentDepth + 1}): ${task.take(160)}")
        val result = runner.run(definition, task, agentDepth + 1)
        val summary = result.summary.take(8_000)
        return if (result.success) {
            String.format(
                LlmPrompts.agentFeedback("subagent_result"),
                result.agentName,
                result.steps,
                summary,
            )
        } else {
            String.format(
                LlmPrompts.agentFeedback("subagent_failed"),
                result.agentName,
                result.steps,
                summary,
            )
        }
    }

    private fun formatDebugInfo(resultData: Map<String, Any?>): String {

        return try {
            JSONObject(resultData).toString(2).take(2000)
        } catch (_: Exception) {
            resultData.toString().take(2000)
        }
    }

    /**
     * Quick check if a bitmap is all-black (or nearly so).
     * Samples a grid of pixels rather than checking every pixel.
     */
    private fun isBitmapBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w == 0 || h == 0) return true
        val sampleCount = 20
        for (i in 0 until sampleCount) {
            val x = (w * (i + 1)) / (sampleCount + 1)
            val y = (h * (i + 1)) / (sampleCount + 1)
            val pixel = bitmap.getPixel(x, y)
            // Check if pixel has any non-black color (ignore alpha)
            if ((pixel and 0x00FFFFFF) != 0) return false
        }
        return true
    }

    /**
     * Strict black check: ALL sampled pixels must be near-black (< 5 per channel).
     * FLAG_SECURE returns pure black; transition animations have status/nav bar colors.
     * Small threshold accounts for JPEG compression artifacts on pure black input.
     */
    private fun isBitmapStrictlyBlack(base64Jpeg: String): Boolean {
        return try {
            val bytes = android.util.Base64.decode(base64Jpeg, android.util.Base64.DEFAULT)
            val bitmap = ai.sillygirl.capture.ImageUtil.decodeSampledBitmap(bytes, maxDimension = 256) ?: return false
            try {
                isBitmapStrictlyBlack(bitmap)
            } finally {
                bitmap.recycle()
            }
        } catch (_: Exception) { false }
    }

    private fun isBitmapStrictlyBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w == 0 || h == 0) return true
        val sampleCount = 20
        for (i in 0 until sampleCount) {
            val x = (w * (i + 1)) / (sampleCount + 1)
            val y = (h * (i + 1)) / (sampleCount + 1)
            val pixel = bitmap.getPixel(x, y)
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            if (r >= 5 || g >= 5 || b >= 5) return false
        }
        return true
    }

    /**
     * Decode a base64 JPEG and check if the image is mostly black (90%+ dark pixels).
     * Used to detect FLAG_SECURE screens where screenshots return black frames.
     */
    private fun isBitmapLikelyBlack(base64Jpeg: String): Boolean {
        return try {
            val bytes = android.util.Base64.decode(base64Jpeg, android.util.Base64.DEFAULT)
            val bitmap = ai.sillygirl.capture.ImageUtil.decodeSampledBitmap(bytes, maxDimension = 256) ?: return false
            try {
                isBitmapLikelyBlack(bitmap)
            } finally {
                bitmap.recycle()
            }
        } catch (_: Exception) { false }
    }

    private fun isBitmapLikelyBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w == 0 || h == 0) return true
        var darkPixels = 0
        val sampleCount = 20
        for (i in 0 until sampleCount) {
            val x = (w * (i + 1)) / (sampleCount + 1)
            val y = (h * (i + 1)) / (sampleCount + 1)
            val pixel = bitmap.getPixel(x, y)
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            if (r < 15 && g < 15 && b < 15) darkPixels++
        }
        return darkPixels >= sampleCount * 0.9  // 90%+ dark pixels = likely black
    }

    /**
     * Build user message with screenshot in vision-LLM format.
     * If userAnswer is provided, it is prepended to the instruction text so the LLM
     * sees the user's reply and the current screenshot in a single message — avoiding
     * two consecutive user messages which can confuse the model.
     */
    /**
     * Parse a note string into key-value pair.
     * Format: "key: value" → Pair(key, value). If no colon, uses the full string as both.
     */
    private fun parseNote(note: String): Pair<String, String> {
        val colonIndex = note.indexOf(':')
        return if (colonIndex > 0) {
            val key = note.substring(0, colonIndex).trim()
            val value = note.substring(colonIndex + 1).trim()
            key to value
        } else {
            note.trim() to note.trim()
        }
    }

    /**
     * Record a note, keeping at most 10 entries.
     *
     * The eviction check and the insert are one atomic step: parallel `note`
     * actions in the same turn call this from different coroutines.
     */
    private fun recordNote(notes: MutableMap<String, String>, note: String): Pair<String, String> {
        val (key, value) = parseNote(note)
        synchronized(notes) {
            if (notes.size >= 10 && !notes.containsKey(key)) {
                notes.remove(notes.keys.first())
            }
            notes[key] = value
        }
        return key to value
    }

    private fun drainUserSupplements(): List<String> {
        synchronized(pendingUserSupplements) {
            if (pendingUserSupplements.isEmpty()) return emptyList()
            val drained = pendingUserSupplements.toList()
            pendingUserSupplements.clear()
            return drained
        }
    }

    private fun buildUserMessage(
        screenshotBase64: String,
        instruction: String,
        notes: Map<String, String> = emptyMap(),
        userAnswer: String? = null,
        actionFeedback: String? = null,
        userSupplements: List<String> = emptyList(),
        globalMemories: List<GlobalMemoryEntity> = emptyList(),
        viewTree: String? = null,
        userImages: List<String> = emptyList()
    ): Map<String, Any> {
        var text = instruction
        if (userAnswer != null) {
            text = String.format(LlmPrompts.agentFeedback("user_answer_prefix"), userAnswer) + text
        }
        if (actionFeedback != null) {
            text = String.format(LlmPrompts.agentFeedback("system_feedback_prefix"), actionFeedback) + text
        }
        if (!viewTree.isNullOrBlank()) {
            text = "$text${LlmPrompts.agentFeedback("ui_elements_header")}$viewTree"
        }
        if (userSupplements.isNotEmpty()) {
            val supplementBlock = userSupplements.joinToString("\n") { "- $it" }
            text = "$text${LlmPrompts.agentFeedback("user_supplement_header")}$supplementBlock"
        }
        if (globalMemories.isNotEmpty()) {
            val memoryBlock = globalMemories.joinToString("\n") {
                val category = if (it.category.isBlank()) "" else "[${it.category}] "
                "- $category${it.key}: ${it.value}"
            }
            text = "$text${LlmPrompts.agentFeedback("global_memory_header")}$memoryBlock"
        }
        if (notes.isNotEmpty()) {
            val notesBlock = notes.entries.joinToString("\n") { "- ${it.key}: ${it.value}" }
            text = "$text${LlmPrompts.agentFeedback("notes_header")}$notesBlock"
        }
        val content = mutableListOf<Map<String, Any>>()
        for (image in userImages) {
            content.add(
                mapOf(
                    "type" to "image_url",
                    "image_url" to mapOf("url" to "data:image/jpeg;base64,$image")
                )
            )
        }
        content.add(
            mapOf(
                "type" to "image_url",
                "image_url" to mapOf("url" to "data:image/jpeg;base64,$screenshotBase64")
            )
        )
        content.add(
            mapOf(
                "type" to "text",
                "text" to text
            )
        )
        return mapOf("role" to "user", "content" to content)
    }

    /**
     * Remove base64 images from older messages to reduce token usage.
     * Only keeps the image in the very last user message.
     * Ported from cli_demo.py _strip_images_from_history().
     */
    private fun stripImagesFromHistory(messages: MutableList<Map<String, Any>>) {
        if (messages.size < 2) return

        for (i in 0 until messages.size - 1) {
            val msg = messages[i]
            val content = msg["content"]
            if (content is List<*>) {
                @Suppress("UNCHECKED_CAST")
                val contentList = content as List<Map<String, Any>>
                val filtered = contentList.filter { it["type"] != "image_url" }

                val newMsg = msg.toMutableMap()
                if (filtered.size == 1 && filtered[0]["type"] == "text") {
                    // Simplify to plain string
                    newMsg["content"] = filtered[0]["text"] as? String ?: ""
                } else {
                    newMsg["content"] = filtered
                }
                messages[i] = newMsg
            }
        }
    }

    // ── Context metrics ─────────────────────────────────────────────────

    /**
     * Attribute one successful model call to the prompt buckets estimated just
     * before it. Providers report only a single prompt total, so the local
     * breakdown is scaled to that authoritative number.
     */
    private fun recordLlmUsage(usage: LlmCallUsage) {
        val raw = pendingPromptSections
        val prompt = usage.promptTokens?.toLong()
            ?: raw.promptTotal
        val completion = usage.completionTokens?.toLong()
            ?: estimateOutputTokens(usage.outputChars)
        val tokens = raw.scaledToPrompt(prompt).copy(output = completion)

        // The local estimator can undershoot the provider's tokenizer. When
        // the authoritative prompt usage is already near the working window,
        // fold earlier than the estimate would, before the next call spills
        // over the model's real limit.
        val limit = _metrics.value.contextLimitTokens
        if (contextCompressionEnabled && prompt > 0 && limit > 0 &&
            prompt >= (limit * 0.85).toLong()
        ) {
            contextCompressionRequested = true
        }

        _metrics.update { current ->
            current.copy(
                llmCalls = current.llmCalls + 1,
                promptTokens = current.promptTokens + prompt,
                completionTokens = current.completionTokens + completion,
                reasoningTokens = current.reasoningTokens + (usage.reasoningTokens?.toLong() ?: 0L),
                cachedTokens = current.cachedTokens + (usage.cachedTokens?.toLong() ?: 0L),
                tokens = current.tokens + tokens,
                promptDetails = pendingPromptDetails.copy(
                    capturedAt = System.currentTimeMillis()
                ),
                timing = current.timing.copy(
                    modelWaitMs = current.timing.modelWaitMs + usage.waitMs,
                    modelThinkingMs = current.timing.modelThinkingMs + usage.thinkingMs,
                    modelReplyMs = current.timing.modelReplyMs + usage.replyMs,
                    toolArgsMs = current.timing.toolArgsMs + usage.toolArgsMs,
                ),
            )
        }
    }

    private fun recordToolInvocation(actionType: String, success: Boolean, durationMs: Long) {
        if (actionType.isBlank()) return
        _metrics.update { current ->
            val tools = current.tools.toMutableList()
            val index = tools.indexOfFirst { it.name == actionType }
            if (index >= 0) {
                val existing = tools[index]
                tools[index] = existing.copy(
                    count = existing.count + 1,
                    failures = existing.failures + if (success) 0 else 1,
                    totalMs = existing.totalMs + durationMs,
                )
            } else {
                tools.add(
                    ToolStat(
                        name = actionType,
                        count = 1,
                        failures = if (success) 0 else 1,
                        totalMs = durationMs,
                    )
                )
            }
            current.copy(
                tools = tools,
                timing = current.timing.copy(
                    toolExecutionMs = current.timing.toolExecutionMs + durationMs
                ),
            )
        }
    }

    private fun recordUserWait(startedAt: Long) {
        val waited = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        _metrics.update {
            it.copy(timing = it.timing.copy(userWaitMs = it.timing.userWaitMs + waited))
        }
    }

    private fun recordSettleWait(durationMs: Long) {
        if (durationMs <= 0L) return
        _metrics.update {
            it.copy(timing = it.timing.copy(settleWaitMs = it.timing.settleWaitMs + durationMs))
        }
    }

    /**
     * Walk the outgoing message list and split its text into the buckets the
     * inspector displays. "Tool results" are the `[System Feedback]` blocks
     * the loop embeds into the next user turn; "injected" covers the view
     * tree, memory and notes that are appended at observe time.
     *
     * The exact text is collected alongside the counts so the inspector can
     * show what each bucket actually contained for the latest request.
     */
    private fun estimatePromptBreakdown(
        messages: List<Map<String, Any>>,
        feedbackActionType: String?,
    ): PromptEstimate {
        var system = systemBaseTokens + subAgentRosterTokens + globalMemoryTokens
        var skills = skillCatalogTokens
        var toolsDef = toolDefinitionTokens
        var user = 0L
        var injected = 0L
        var assistant = 0L
        var toolResults = 0L

        val systemDetails = StringBuilder().apply {
            appendDetail(systemPromptContent, MAX_SYSTEM_DETAIL_CHARS)
            appendDetail(globalMemoryContent, MAX_SYSTEM_DETAIL_CHARS)
            appendDetail(subAgentRosterContent, MAX_SYSTEM_DETAIL_CHARS)
        }
        val skillDetails = StringBuilder().apply {
            appendDetail(skillCatalogContent, MAX_SKILL_DETAIL_CHARS)
        }
        val toolDetails = StringBuilder().apply {
            appendDetail(toolDefinitionContent, MAX_TOOL_DETAIL_CHARS)
        }
        val userDetails = StringBuilder()
        val injectedDetails = StringBuilder()
        val assistantDetails = StringBuilder()
        val toolResultDetails = StringBuilder()

        val feedbackTemplate = LlmPrompts.agentFeedback("system_feedback_prefix")
        val feedbackMarker = feedbackTemplate.substringBefore("%s", "")
        val feedbackSuffix = feedbackTemplate.substringAfter("%s", "")

        fun addInjectedText(text: String) {
            injected += estimateText(text)
            injectedDetails.appendDetail(text, MAX_INJECTED_DETAIL_CHARS)
        }

        fun addUserText(original: String) {
            var text = original
            if (text.startsWith(CONTEXT_SUMMARY_PREFIX)) {
                addInjectedText(text)
                return
            }

            if (feedbackMarker.isNotEmpty() && text.startsWith(feedbackMarker) &&
                feedbackSuffix.isNotEmpty()
            ) {
                val split = text.indexOf(feedbackSuffix, feedbackMarker.length)
                if (split >= 0) {
                    val feedback = text.substring(0, split + feedbackSuffix.length)
                    if (feedbackActionType == "load_skill") {
                        skills += estimateText(feedback)
                        skillDetails.appendDetail(feedback, MAX_SKILL_DETAIL_CHARS)
                    } else {
                        toolResults += estimateText(feedback)
                        toolResultDetails.appendDetail(
                            feedback, MAX_TOOL_RESULT_DETAIL_CHARS
                        )
                    }
                    text = text.substring(split + feedbackSuffix.length)
                }
            }

            val markers = listOf(
                LlmPrompts.agentFeedback("ui_elements_header") to false,
                LlmPrompts.agentFeedback("user_supplement_header") to true,
                LlmPrompts.agentFeedback("global_memory_header") to false,
                LlmPrompts.agentFeedback("notes_header") to false,
            )
            val found = markers.mapNotNull { (marker, isUser) ->
                val index = if (marker.isEmpty()) -1 else text.indexOf(marker)
                if (index >= 0) Triple(index, marker, isUser) else null
            }.sortedBy { it.first }

            if (found.isEmpty()) {
                user += estimateText(text)
                userDetails.appendDetail(text, MAX_USER_DETAIL_CHARS)
                return
            }
            val leading = text.substring(0, found.first().first)
            user += estimateText(leading)
            userDetails.appendDetail(leading, MAX_USER_DETAIL_CHARS)
            for (i in found.indices) {
                val start = found[i].first
                val end = if (i + 1 < found.size) found[i + 1].first else text.length
                val segment = text.substring(start, end)
                if (found[i].third) {
                    user += estimateText(segment)
                    userDetails.appendDetail(segment, MAX_USER_DETAIL_CHARS)
                } else {
                    injected += estimateText(segment)
                    injectedDetails.appendDetail(segment, MAX_INJECTED_DETAIL_CHARS)
                }
            }
        }

        for (message in messages) {
            when (message["role"]) {
                "assistant" -> {
                    assistant += estimateMessage(message)
                    assistantDetails.appendDetail(
                        message["content"]?.toString().orEmpty(),
                        MAX_ASSISTANT_DETAIL_CHARS
                    )
                }
                "user" -> when (val content = message["content"]) {
                    is String -> addUserText(content)
                    is List<*> -> {
                        val imageCount = content.count {
                            it is Map<*, *> && it["type"] == "image_url"
                        }
                        var imageIndex = 0
                        for (block in content) {
                            if (block !is Map<*, *>) continue
                            when (block["type"]) {
                                "image_url" -> {
                                    injected += ContextTokenEstimator.TOKENS_PER_IMAGE
                                    val label = if (imageIndex == imageCount - 1) {
                                        "screenshot"
                                    } else {
                                        "user image"
                                    }
                                    val base64Length = ((block["image_url"] as? Map<*, *>)
                                        ?.get("url") as? String)?.length ?: 0
                                    injectedDetails.appendDetail(
                                        "[$label · base64 ${base64Length.coerceAtLeast(0)} chars]",
                                        MAX_INJECTED_DETAIL_CHARS
                                    )
                                    imageIndex++
                                }
                                "text" -> addUserText(block["text"] as? String ?: "")
                            }
                        }
                    }
                }
            }
        }

        val tokens = TokenBreakdown(
            systemPrompt = system,
            skillInjection = skills,
            toolDefinitions = toolsDef,
            userMessages = user,
            injected = injected,
            assistantMessages = assistant,
            toolResults = toolResults,
        )
        val details = PromptSectionDetails(
            systemPrompt = systemDetails.toString(),
            skillInjection = skillDetails.toString(),
            toolDefinitions = toolDetails.toString(),
            userMessages = userDetails.toString(),
            injected = injectedDetails.toString(),
            assistantMessages = assistantDetails.toString(),
            toolResults = toolResultDetails.toString(),
            capturedAt = System.currentTimeMillis(),
        )
        return PromptEstimate(tokens, details)
    }

    /** Append [text] as a labelled block, stopping at [limit] characters. */
    private fun StringBuilder.appendDetail(text: String, limit: Int) {
        if (text.isBlank() || length >= limit) return
        if (isNotEmpty()) append("\n\n")
        val remaining = limit - length
        if (text.length <= remaining) {
            append(text)
        } else {
            append(text, 0, remaining.coerceAtLeast(0))
            append("\n… (truncated)")
        }
    }

    private data class PromptEstimate(
        val tokens: TokenBreakdown,
        val details: PromptSectionDetails,
    )
}
