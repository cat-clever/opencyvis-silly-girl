package ai.sillygirl.remoteim

import android.util.Log
import ai.sillygirl.AgentService
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.db.ConversationEntity
import ai.sillygirl.engine.AgentState
import ai.sillygirl.engine.StepResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ImAgentBridge(
    private val manager: ImChannelManager,
    private val config: ConfigRepository,
    private val stringProvider: ImStringProvider
) {
    companion object {
        private const val TAG = "ImAgentBridge"
        private const val TYPING_INTERVAL_MS = 4000L // Telegram typing expires after ~5s

        /**
         * QQ allows only a handful of passive replies per inbound message (5 within 5 min).
         * Budget-saving mode:
         * - Short tasks (<12s) skip intermediate progress entirely and only send the final result.
         * - Longer tasks send at most 2 throttled progress updates (>=30s apart), keeping at least
         *   3 slots reserved for ask-user / handoff / completion / send_remote_im.
         * - Step screenshots are held and delivered once with the completion message.
         */
        private const val QQ_CHANNEL_ID = "qq"
        internal const val QQ_FIRST_PROGRESS_DELAY_MS = 12_000L
        internal const val QQ_MIN_PROGRESS_INTERVAL_MS = 30_000L
        internal const val QQ_MAX_PROGRESS_UPDATES_PER_WINDOW = 2
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var agentService: AgentService? = null

    private var activeChannelId: String? = null
    private var activeChatId: String? = null

    private val _state = MutableStateFlow<AgentState?>(null)
    val state: StateFlow<AgentState?> = _state.asStateFlow()

    private var typingJob: Job? = null
    private var previousState: AgentState? = null

    /** Latest progress pieces waiting for the next throttled update. */
    private var pendingProgressText: String? = null
    private var pendingProgressPhoto: ByteArray? = null
    private var progressFlushJob: Job? = null
    private var lastProgressSentAt = 0L

    /** QQ budget-saving state for the current inbound message window. */
    private var qqProgressSentInWindow = 0
    private var qqWindowStartedAt = 0L

    /** QQ: newest step frame, delivered once when the task completes. */
    private var lastScreenshot: ByteArray? = null

    private sealed interface Outbound {
        data class Text(val text: String, val priority: Boolean = false) : Outbound
        data class Photo(
            val bytes: ByteArray,
            val caption: String,
            val priority: Boolean = false
        ) : Outbound
    }

    /**
     * Messages are delivered one at a time so a thought always precedes the
     * screenshot of the same step, and a slow upload coalesces newer frames.
     */
    private val outbound = ArrayDeque<Outbound>()
    private var sendJob: Job? = null

    fun bind(agentService: AgentService) {
        this.agentService = agentService
        observeEngine(agentService)
    }

    fun unbind() {
        agentService = null
        stopTypingIndicator()
        clearOutbound()
        scope.launch { _state.value = null }
    }

    fun bindActiveSession(channelId: String, chatId: String) {
        activeChannelId = channelId
        activeChatId = chatId
        manager.setActiveChannel(channelId)
    }

    fun statusText(): String {
        val svc = agentService ?: return stringProvider.statusNoService()
        val st = _state.value

        val statusLine = when (st) {
            is AgentState.Idle -> stringProvider.statusIdle(st.resultMessage)
            is AgentState.Running -> stringProvider.statusRunning(st.step, st.thought)
            is AgentState.WaitingForUser -> stringProvider.statusWaitingUser(st.question)
            is AgentState.WaitingForHandoff -> stringProvider.statusWaitingHandoff(st.reason)
            is AgentState.Error -> stringProvider.statusError(st.message)
            is AgentState.Paused -> stringProvider.statusPaused()
            null -> stringProvider.statusIdle(null)
        }

        val deviceLine = stringProvider.statusDevice(
            android.os.Build.MANUFACTURER,
            android.os.Build.MODEL,
            android.os.Build.VERSION.RELEASE
        )
        val phoneLine = buildPhoneLine(svc)
        val llmLine = stringProvider.statusLlm(config.apiProvider, config.model)

        return listOfNotNull(statusLine, deviceLine, phoneLine, llmLine).joinToString("\n")
    }

    private fun buildPhoneLine(svc: AgentService): String? {
        val vdm = svc.getVirtualDisplayManager() ?: return null
        val tasks = vdm.getRunningTasks(limit = 5)
        val topTask = tasks.firstOrNull { it.displayId == vdm.displayId }
            ?: tasks.firstOrNull()
        val app = topTask?.topPackage ?: topTask?.basePackage ?: return null
        return stringProvider.statusPhone(app)
    }

    fun stop() {
        stopTypingIndicator()
        clearOutbound()
        agentService?.stopAgent()
    }

    /** True while an agent run is active (including paused / waiting states). */
    fun isBusy(): Boolean = agentService?.isBusy() == true

    /**
     * Detach from the previous conversation so the next task starts a new one.
     * No-op while a run is active.
     */
    fun resetConversation(channelId: String? = null) {
        val targetChannel = channelId ?: activeChannelId
        if (targetChannel != null) {
            config.setImChannelConversationId(targetChannel, null)
        }
        agentService?.resetConversation()
    }

    suspend fun answerAskUser(text: String): Boolean {
        // User replied on IM, opening a fresh passive-reply window on QQ.
        qqProgressSentInWindow = 0
        qqWindowStartedAt = System.currentTimeMillis()
        lastProgressSentAt = 0L
        return agentService?.let {
            it.submitUserResponse(text)
            true
        } ?: false
    }

    suspend fun startTask(instruction: String) {
        // Never reuse a frame from the previous run.
        lastScreenshot = null
        pendingProgressText = null
        pendingProgressPhoto = null
        progressFlushJob?.cancel()
        progressFlushJob = null
        // A new task should report its first step immediately on non-QQ channels;
        // on QQ, budget-saving mode defers the first progress update.
        lastProgressSentAt = 0L
        qqProgressSentInWindow = 0
        qqWindowStartedAt = System.currentTimeMillis()
        // "Follow global" is resolved here rather than in AgentService so an
        // IM run never inherits a temporary override left on the home composer.
        val channelId = activeChannelId
        val resumeConvId = if (
            config.imSessionMode == ConfigRepository.IM_SESSION_CONTINUE && channelId != null
        ) {
            config.getImChannelConversationId(channelId)
        } else {
            null
        }
        agentService?.startAgent(
            instruction = instruction,
            conversationId = resumeConvId,
            reasoningEffortOverride = config.imReasoningEffort ?: config.reasoningEffort,
            permissionModeOverride = config.imPermissionMode ?: config.permissionMode,
            source = ConversationEntity.normalizeSource(channelId),
            onConversationResolved = { convId ->
                if (channelId != null) {
                    config.setImChannelConversationId(channelId, convId)
                }
            },
        )
    }

    private fun observeEngine(svc: AgentService) {
        scope.launch {
            svc.engineFlow.collect { engine ->
                if (engine == null) {
                    _state.value = null
                    return@collect
                }
                val suppressImMirror =
                    svc.currentTaskSource == ConversationEntity.SOURCE_NOTIFICATION
                launch {
                    engine.state.collect { st ->
                        _state.value = st
                        if (!suppressImMirror) onStateChanged(st)
                    }
                }
                launch {
                    engine.stepResults.collect { result ->
                        if (!suppressImMirror) onStepResult(result)
                    }
                }
                launch {
                    engine.stepScreenshots.collect { shot ->
                        // The frame may also be emitted for the in-app chat.
                        if (!suppressImMirror && config.imSendStepScreenshots) {
                            onStepScreenshot(shot.bytes)
                        }
                    }
                }
            }
        }
    }

    internal suspend fun onStateChanged(state: AgentState) {
        val prev = previousState
        previousState = state

        when (state) {
            is AgentState.Running -> startTypingIndicator()
            is AgentState.WaitingForUser -> {
                stopTypingIndicator()
                prepareForPriorityNotice()
                sendForced(text = stringProvider.notifyAskUser(state.question))
            }
            is AgentState.WaitingForHandoff -> {
                stopTypingIndicator()
                prepareForPriorityNotice()
                sendForced(text = stringProvider.notifyHandoff(state.reason))
            }
            is AgentState.Paused -> stopTypingIndicator()
            is AgentState.Idle -> {
                stopTypingIndicator()
                // Only notify completion when transitioning from a running/waiting state,
                // not from the initial Idle when a new engine is created.
                if (prev is AgentState.Running || prev is AgentState.WaitingForUser
                    || prev is AgentState.WaitingForHandoff || prev is AgentState.Paused) {
                    finishTask(state.resultMessage)
                }
            }
            is AgentState.Error -> {
                stopTypingIndicator()
                prepareForPriorityNotice()
                sendForced(text = stringProvider.notifyError(state.message))
            }
        }
    }

    private suspend fun finishTask(resultMessage: String?) {
        prepareForPriorityNotice()
        val completionText = stringProvider.notifyTaskComplete(resultMessage)
        val frame = lastScreenshot
        lastScreenshot = null

        if (isQq() && frame != null) {
            // One message instead of two: QQ's passive-reply budget cannot
            // carry both a completion text and a final screenshot.
            enqueuePhoto(frame, completionText, priority = true)
        } else {
            sendForced(text = completionText)
        }
    }

    private fun startTypingIndicator() {
        if (typingJob?.isActive == true) return
        val ch = activeChannelId ?: return
        val chat = activeChatId ?: return
        typingJob = scope.launch {
            while (true) {
                try {
                    manager.sendTyping(ch, chat)
                } catch (e: Exception) {
                    Log.w(TAG, "typing indicator failed: ${e.message}")
                }
                delay(TYPING_INTERVAL_MS)
            }
        }
    }

    private fun stopTypingIndicator() {
        typingJob?.cancel()
        typingJob = null
    }

    fun onStepResult(result: StepResult) {
        // Skip final step — completion is handled by onStateChanged(Idle)
        if (result.completed) return

        val thought = result.thought
        if (thought.isBlank()) return

        if (isQq() && qqProgressSentInWindow >= QQ_MAX_PROGRESS_UPDATES_PER_WINDOW) {
            // Save remaining QQ passive-reply slots for ask-user / completion / error.
            return
        }

        pendingProgressText = thought
        scheduleProgressFlush()
    }

    internal fun onStepScreenshot(bytes: ByteArray) {
        if (isQq()) {
            // Hold the newest frame; QQ gets it with the completion message.
            lastScreenshot = bytes
            return
        }
        pendingProgressPhoto = bytes
        scheduleProgressFlush()
    }

    private fun isQq(): Boolean = activeChannelId == QQ_CHANNEL_ID

    /**
     * Telegram/Feishu updates are coalesced and rate-limited by the user's
     * configured interval (default 15s, minimum 1s): the first update goes out
     * immediately, later ones no faster than that interval.
     *
     * QQ uses budget-saving mode: the first update waits [QQ_FIRST_PROGRESS_DELAY_MS]
     * so quick tasks skip intermediate noise, and subsequent updates are throttled to
     * at least [QQ_MIN_PROGRESS_INTERVAL_MS] (capped at [QQ_MAX_PROGRESS_UPDATES_PER_WINDOW]).
     */
    private fun scheduleProgressFlush() {
        if (progressFlushJob?.isActive == true) return
        val now = System.currentTimeMillis()
        val waitMs = if (isQq()) {
            if (qqProgressSentInWindow == 0) {
                if (qqWindowStartedAt > 0L) {
                    (qqWindowStartedAt + QQ_FIRST_PROGRESS_DELAY_MS - now).coerceAtLeast(0L)
                } else {
                    QQ_FIRST_PROGRESS_DELAY_MS
                }
            } else {
                val qqIntervalMs = maxOf(progressIntervalMs(), QQ_MIN_PROGRESS_INTERVAL_MS)
                (lastProgressSentAt + qqIntervalMs - now).coerceAtLeast(0L)
            }
        } else {
            val intervalMs = progressIntervalMs()
            (lastProgressSentAt + intervalMs - now).coerceAtLeast(0L)
        }
        progressFlushJob = scope.launch {
            if (waitMs > 0) delay(waitMs)
            flushProgress()
        }
    }

    private fun progressIntervalMs(): Long =
        config.imProgressIntervalSeconds
            .coerceAtLeast(ConfigRepository.MIN_IM_PROGRESS_INTERVAL_SECONDS) * 1000L

    private fun flushProgress() {
        progressFlushJob?.cancel()
        progressFlushJob = null
        val text = pendingProgressText
        val photo = pendingProgressPhoto
        if (text == null && photo == null) return
        pendingProgressText = null
        pendingProgressPhoto = null
        if (isQq()) {
            if (qqProgressSentInWindow >= QQ_MAX_PROGRESS_UPDATES_PER_WINDOW) return
            if (text != null) {
                qqProgressSentInWindow++
                lastProgressSentAt = System.currentTimeMillis()
                enqueueText(text)
            }
            return
        }
        lastProgressSentAt = System.currentTimeMillis()
        if (text != null) enqueueText(text)
        if (photo != null) enqueuePhoto(photo, caption = "")
    }

    /**
     * Before sending a priority notice (ask-user / handoff / error / completion):
     * - On QQ, discard stale unsent progress so we don't waste a passive reply slot
     *   right before the real result arrives.
     * - On Telegram/Feishu, flush pending progress immediately.
     */
    private fun prepareForPriorityNotice() {
        if (isQq()) {
            progressFlushJob?.cancel()
            progressFlushJob = null
            pendingProgressText = null
            pendingProgressPhoto = null
            outbound.removeAll { item ->
                when (item) {
                    is Outbound.Text -> !item.priority
                    is Outbound.Photo -> !item.priority
                }
            }
        } else {
            flushProgress()
        }
    }

    private fun enqueueText(text: String, priority: Boolean = false) {
        if (text.isBlank()) return
        outbound.addLast(Outbound.Text(text, priority))
        pumpSends()
    }

    private fun enqueuePhoto(bytes: ByteArray, caption: String, priority: Boolean = false) {
        if (!priority) {
            // A newer step frame supersedes one still waiting; stale frames are
            // pointless and would spend the reply budget.
            outbound.removeAll { it is Outbound.Photo && !it.priority }
        }
        outbound.addLast(Outbound.Photo(bytes, caption, priority))
        pumpSends()
    }

    private fun pumpSends() {
        if (sendJob?.isActive == true) return
        sendJob = scope.launch {
            val self = coroutineContext[Job]
            try {
                while (true) {
                    val item = outbound.removeFirstOrNull() ?: break
                    when (item) {
                        is Outbound.Text -> sendTextSafe(item.text, item.priority)
                        is Outbound.Photo -> sendPhotoSafe(item.bytes, item.caption, item.priority)
                    }
                }
            } finally {
                // A cancelled worker may resume after a new one started.
                if (sendJob === self) sendJob = null
            }
        }
    }

    private fun clearOutbound() {
        progressFlushJob?.cancel()
        progressFlushJob = null
        sendJob?.cancel()
        sendJob = null
        outbound.clear()
        pendingProgressText = null
        pendingProgressPhoto = null
        lastScreenshot = null
    }

    private suspend fun sendForced(text: String) {
        val ch = activeChannelId ?: return
        val chat = activeChatId ?: return
        try {
            manager.sendText(ch, chat, text, priority = true)
        } catch (e: Exception) {
            Log.e(TAG, "sendForced failed, retrying once", e)
            try {
                delay(1000)
                manager.sendText(ch, chat, text, priority = true)
            } catch (e2: Exception) {
                Log.e(TAG, "sendForced retry failed", e2)
            }
        }
    }

    private suspend fun sendPhotoSafe(bytes: ByteArray, caption: String, priority: Boolean) {
        val ch = activeChannelId ?: return
        val chat = activeChatId ?: return
        try {
            manager.sendPhoto(ch, chat, bytes, caption, priority)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sendPhoto failed (priority=$priority): ${e.message}")
            if (priority && caption.isNotBlank()) {
                // Never lose a priority completion message if photo delivery threw.
                sendForced(caption)
            }
        }
    }

    private suspend fun sendTextSafe(text: String, priority: Boolean) {
        val ch = activeChannelId ?: return
        val chat = activeChatId ?: return
        try {
            manager.sendText(ch, chat, text, priority)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sendText skipped: ${e.message}")
        }
    }
}
