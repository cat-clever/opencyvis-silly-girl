package ai.sillygirl.remoteim

import ai.sillygirl.acp.AcpProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coalesced, rate-limited progress reporter for IM `/acp` invocations.
 *
 * - Keeps typing indicator alive on supported channels (e.g. Telegram).
 * - Reports tool calls, thought snippets, connection/queue status, and periodic
 *   heartbeats so the user knows ACP is actively working rather than hung.
 * - Respects QQ's passive-reply budget (same limits as [ImAgentBridge]).
 */
internal class ImAcpProgressReporter(
    private val serverName: String,
    private val channelId: String,
    private val intervalMs: Long,
    private val sendText: suspend (String) -> Unit,
    private val sendTyping: suspend () -> Unit = {},
    private val initialDelayMs: Long = INITIAL_NON_TOOL_DELAY_MS,
    private val firstToolCoalesceMs: Long = FIRST_TOOL_COALESCE_MS,
    private val typingIntervalMs: Long = TYPING_INTERVAL_MS,
    private val qqFirstDelayMs: Long = ImAgentBridge.QQ_FIRST_PROGRESS_DELAY_MS,
    private val qqMinIntervalMs: Long = ImAgentBridge.QQ_MIN_PROGRESS_INTERVAL_MS,
    private val qqMaxUpdates: Int = ImAgentBridge.QQ_MAX_PROGRESS_UPDATES_PER_WINDOW,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        internal const val INITIAL_NON_TOOL_DELAY_MS = 3_000L
        internal const val FIRST_TOOL_COALESCE_MS = 300L
        internal const val TYPING_INTERVAL_MS = 4_000L
        private const val MAX_TOOLS_PER_UPDATE = 6
        private const val MAX_THOUGHT_CHARS = 180
        private const val QQ_CHANNEL_ID = "qq"
    }

    private val lock = Any()
    private val startedAt: Long = clock()
    private val firstToolSignal = Channel<Unit>(Channel.CONFLATED)

    private var lastStatus: String = "Connecting to $serverName..."
    private var statusDirty: Boolean = true
    private var latestThought: String? = null
    private var thoughtDirty: Boolean = false
    private val pendingTools: ArrayDeque<String> = ArrayDeque()
    private var lastTool: String? = null
    private var outputChars: Int = 0
    private var lastFlushedOutputChars: Int = 0
    private var sentUpdates: Int = 0

    private var typingJob: Job? = null
    private var flushJob: Job? = null

    private fun isQq(): Boolean = channelId == QQ_CHANNEL_ID

    fun start(scope: CoroutineScope) {
        if (typingJob == null) {
            typingJob = scope.launch {
                while (isActive) {
                    try {
                        sendTyping()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Typing indicator is best-effort
                    }
                    delay(typingIntervalMs)
                }
            }
        }
        if (flushJob == null) {
            flushJob = scope.launch {
                runFlushLoop()
            }
        }
    }

    fun onProgress(event: AcpProgress) {
        var notifyFirstTool = false
        synchronized(lock) {
            if (event.outputChars > outputChars) {
                outputChars = event.outputChars
            }
            when (event.kind) {
                AcpProgress.Kind.STATUS -> {
                    val msg = event.message.trim()
                    if (msg.isNotEmpty() && msg != lastStatus) {
                        lastStatus = msg
                        statusDirty = true
                    }
                }
                AcpProgress.Kind.THOUGHT -> {
                    val snippet = compactThought(event.message)
                    if (snippet.isNotEmpty() && snippet != latestThought) {
                        latestThought = snippet
                        thoughtDirty = true
                    }
                }
                AcpProgress.Kind.TOOL -> {
                    val title = event.message.trim()
                    if (title.isNotEmpty()) {
                        addOrUpdateToolLocked(title)
                        lastTool = title
                        if (sentUpdates == 0 && !isQq()) {
                            notifyFirstTool = true
                        }
                    }
                }
                AcpProgress.Kind.OUTPUT -> Unit
            }
        }
        if (notifyFirstTool) {
            firstToolSignal.trySend(Unit)
        }
    }

    suspend fun stop() {
        val tj = typingJob
        val fj = flushJob
        typingJob = null
        flushJob = null
        tj?.cancelAndJoin()
        fj?.cancelAndJoin()
    }

    private suspend fun runFlushLoop() {
        if (isQq()) {
            delay(qqFirstDelayMs)
            while (sentUpdates < qqMaxUpdates) {
                flushOnce()
                if (sentUpdates >= qqMaxUpdates) break
                delay(qqMinIntervalMs)
            }
            return
        }

        val gotToolEarly = withTimeoutOrNull(initialDelayMs) {
            firstToolSignal.receive()
            true
        } ?: false
        if (gotToolEarly && firstToolCoalesceMs > 0L) {
            delay(firstToolCoalesceMs)
        }

        val stepIntervalMs = intervalMs.coerceAtLeast(1_000L)
        while (true) {
            flushOnce()
            delay(stepIntervalMs)
        }
    }

    private suspend fun flushOnce() {
        val text = buildUpdateText() ?: return
        try {
            sendText(text)
            synchronized(lock) {
                sentUpdates++
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Progress delivery is best-effort; never interrupt the ACP task itself
        }
    }

    internal fun buildUpdateText(): String? = synchronized(lock) {
        val elapsedSec = ((clock() - startedAt).coerceAtLeast(0L) / 1000L).coerceAtLeast(1L)
        val lines = mutableListOf<String>()

        val tools = mutableListOf<String>()
        while (pendingTools.isNotEmpty()) {
            tools.add(pendingTools.removeFirst())
        }

        val thought = if (thoughtDirty) {
            thoughtDirty = false
            latestThought
        } else {
            null
        }

        val status = if (statusDirty) {
            statusDirty = false
            lastStatus
        } else {
            null
        }

        val hasNewOutput = outputChars > lastFlushedOutputChars
        if (hasNewOutput) {
            lastFlushedOutputChars = outputChars
        }

        val header = if (tools.isEmpty() && thought == null && !hasNewOutput && status != null) {
            "⏳ [$serverName · ${elapsedSec}s] $status"
        } else {
            "⏳ [$serverName · ${elapsedSec}s]"
        }
        lines.add(header)

        if (thought != null) {
            lines.add("💭 $thought")
        }

        if (tools.isNotEmpty()) {
            for (t in tools) {
                lines.add("⚙ $t")
            }
        } else if (hasNewOutput) {
            lines.add("✍ Generating response (${outputChars} chars)...")
        } else if (thought == null && status == null) {
            // Heartbeat while a long tool call or thinking phase is still running
            val active = lastTool
            if (active != null) {
                lines.add("⚙ $active")
            } else if (lastStatus.isNotBlank()) {
                lines.add(lastStatus)
            }
        }

        lines.joinToString("\n")
    }

    private fun addOrUpdateToolLocked(title: String) {
        val base = toolBaseName(title)
        if (pendingTools.isNotEmpty()) {
            val prev = pendingTools.last()
            if (prev == title || (base.isNotEmpty() && toolBaseName(prev) == base)) {
                pendingTools.removeLast()
            }
        }
        pendingTools.addLast(title)
        while (pendingTools.size > MAX_TOOLS_PER_UPDATE) {
            pendingTools.removeFirst()
        }
    }

    private fun toolBaseName(title: String): String {
        val idx = title.lastIndexOf(" (")
        return if (idx > 0 && title.endsWith(")")) title.substring(0, idx).trim() else title
    }

    private fun compactThought(raw: String): String {
        val normalized = raw
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
            .takeLast(2)
            .joinToString(" ")
        return if (normalized.length > MAX_THOUGHT_CHARS) {
            "…" + normalized.takeLast(MAX_THOUGHT_CHARS - 1)
        } else {
            normalized
        }
    }
}
