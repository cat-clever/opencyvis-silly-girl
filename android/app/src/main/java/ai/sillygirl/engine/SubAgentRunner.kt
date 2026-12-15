package ai.sillygirl.engine

import ai.sillygirl.acp.AcpServerConfig
import ai.sillygirl.config.SubAgentConfig
import ai.sillygirl.config.SubAgentDefinition
import ai.sillygirl.db.GlobalMemoryEntity
import ai.sillygirl.llm.LLMClientInterface
import ai.sillygirl.llm.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections

/** Outcome of one sub-agent run. */
data class SubAgentResult(
    val agentName: String,
    val success: Boolean,
    val summary: String,
    val steps: Int,
    val toolCalls: Int,
)

/**
 * Runs a headless sub agent: its own LLM loop, its own context, sandbox tools
 * only. No screenshots and no UI actions, so multiple runs can proceed in
 * parallel without fighting over the phone.
 *
 * [T-sub-agents] The runner is deliberately separate from [AgentEngine]. The
 * main loop owns exactly one engine instance, screen capture, state and the
 * control-panel UI; a child only needs messages, tool dispatch and a result.
 * Keeping them apart also makes the recursion rule explicit: every nested run
 * goes through this same class with `depth + 1`.
 */
class SubAgentRunner(
    private val limits: SubAgentConfig,
    private val llmClientFactory: () -> LLMClientInterface,
    /** Bounds the runs this parent starts at once. */
    private val parallelSemaphore: Semaphore,
    /** Runs one shell command and returns the formatted output. */
    private val shellRunner: suspend (command: String, timeoutMs: Long) -> String,
    /** Supplies enabled global memories for the sub-agent's system prompt. */
    private val memoryProvider: (suspend () -> List<GlobalMemoryEntity>)? = null,
    private val memoryActionRunner: (suspend (Map<String, Any?>) -> Pair<Boolean, String>)? = null,
    private val sendRemoteImRunner: (suspend (message: String, channel: String?) -> String)? = null,
    private val notifyUserRunner: (suspend (title: String, message: String, highPriority: Boolean) -> String)? = null,
    private val webRemoteRunner: (suspend (action: String) -> Pair<Boolean, String>)? = null,
    private val proxyRunner: (suspend (action: Map<String, Any?>) -> Pair<Boolean, String>)? = null,
    private val acpRunner: (suspend (definition: SubAgentDefinition, task: String) -> SubAgentResult)? = null,
) {

    companion object {
        private const val MAX_SHELL_TIMEOUT_MS = 3_600_000L
        /** Keep one child's result from dominating the parent's context. */
        private const val MAX_RESULT_CHARS = 8_000
    }

    /**
     * @param depth the depth of the run being started (1 = the main agent's
     *   direct child). A run may delegate only when `depth < limits.maxDepth`.
     */
    suspend fun run(
        definition: SubAgentDefinition,
        task: String,
        depth: Int,
    ): SubAgentResult {
        // Every sub-agent run occupies one of the parent's parallel slots for
        // its whole lifetime. The permit is held while nested runs work too, so
        // the cap is on live child loops, not just one model request.
        return parallelSemaphore.withPermit {
            runLoop(definition, task, depth)
        }
    }

    private suspend fun runLoop(
        definition: SubAgentDefinition,
        task: String,
        depth: Int,
    ): SubAgentResult {
        if (AcpServerConfig.isAcpDelegationId(definition.id)) {
            val runner = acpRunner ?: return SubAgentResult(
                definition.name,
                false,
                "Remote ACP runner is not configured.",
                0,
                0,
            )
            return runner(definition, task)
        }
        val client = try {
            llmClientFactory()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SubAgentResult(
                definition.name,
                false,
                "Could not create the sub agent LLM client: ${e.message ?: e.javaClass.simpleName}",
                0,
                0,
            )
        }
        val notes = Collections.synchronizedMap(mutableMapOf<String, String>())
        val memories = runCatching { memoryProvider?.invoke().orEmpty() }.getOrDefault(emptyList())
        val memoryBlock = LlmPrompts.globalMemoryPrompt(memories)
        val systemContent = buildString {
            append(
                LlmPrompts.subAgentSystemPrompt(
                    definition = definition,
                    depth = depth,
                    maxDepth = limits.maxDepth,
                    maxParallel = limits.maxParallel,
                    maxToolCallsPerTurn = limits.maxToolCallsPerTurn,
                    roster = limits.roster,
                )
            )
            if (memoryBlock.isNotBlank()) append("\n\n").append(memoryBlock)
        }
        val messages = mutableListOf<Map<String, Any>>(
            mapOf("role" to "system", "content" to systemContent),
            mapOf("role" to "user", "content" to "Task:\n$task"),
        )

        // [T-sub-agents] Each run gets its own budget for ITS children. Sharing
        // the parent's semaphore would deadlock (the parent already holds a
        // permit for its own lifetime), and per-parent is the rule the setting
        // describes: a child may run `maxParallel` grandchildren even while
        // its siblings run their own.
        val childRunner = SubAgentRunner(
            limits = limits,
            llmClientFactory = llmClientFactory,
            parallelSemaphore = Semaphore(limits.maxParallel.coerceAtLeast(1)),
            shellRunner = shellRunner,
            memoryProvider = memoryProvider,
            sendRemoteImRunner = sendRemoteImRunner,
            notifyUserRunner = notifyUserRunner,
            webRemoteRunner = webRemoteRunner,
            proxyRunner = proxyRunner,
            acpRunner = acpRunner,
        )

        var toolCalls = 0
        var lastOutput = ""

        try {
            for (step in 1..limits.maxStepsPerRun) {
                val actions = try {
                    client.chatWithToolsBatch(messages, ToolSchema.Mode.SUB_AGENT)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return SubAgentResult(
                        definition.name,
                        false,
                        "LLM error: ${e.message ?: e.javaClass.simpleName}",
                        step,
                        toolCalls,
                    )
                }

                if (actions.isEmpty()) {
                    return SubAgentResult(
                        definition.name,
                        false,
                        "The model returned no tool call at step $step.",
                        step,
                        toolCalls,
                    )
                }

                val capped = actions.take(limits.maxToolCallsPerTurn)
                val dropped = actions.size - capped.size
                toolCalls += capped.size

                messages.add(
                    mapOf(
                        "role" to "assistant",
                        "content" to JSONArray(capped.map { JSONObject(it) }).toString(),
                    )
                )

                // Terminal actions end the run before any sibling work is
                // dispatched: the model is done, there is nothing to wait for.
                capped.firstOrNull { it["action_type"] == "finish" }?.let { finish ->
                    val reply = (finish["reply"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                        ?: finish["thought"] as? String
                        ?: finish["reason"] as? String
                        ?: "Finished."
                    return SubAgentResult(definition.name, true, reply, step, toolCalls)
                }
                capped.firstOrNull { it["action_type"] == "fail" }?.let { fail ->
                    val reason = fail["reason"] as? String
                        ?: fail["thought"] as? String
                        ?: "Sub agent failed."
                    return SubAgentResult(definition.name, false, reason, step, toolCalls)
                }

                val feedback = coroutineScope {
                    capped.map { action ->
                        async { executeAction(action, depth, notes, childRunner) }
                    }.awaitAll()
                }

                val lines = feedback.filter { it.isNotBlank() }.toMutableList()
                if (dropped > 0) {
                    lines += "You requested ${actions.size} tool calls; the limit is " +
                        "${limits.maxToolCallsPerTurn}, so $dropped were not executed."
                }
                if (lines.isEmpty()) {
                    lines += "No action produced output. Use shell to do the work, or finish with your result."
                }
                lastOutput = lines.joinToString("\n").takeLast(12_000)
                messages.add(
                    mapOf(
                        "role" to "user",
                        "content" to "Tool results:\n$lastOutput\n\n" +
                            "Current notes:\n" + formatNotes(notes) +
                            "\n\nContinue. Use finish when the task is complete."
                    )
                )
            }

            return SubAgentResult(
                definition.name,
                false,
                "Reached the step limit (${limits.maxStepsPerRun}) without finishing." +
                    if (lastOutput.isBlank()) "" else "\nLast output:\n${lastOutput.take(2_000)}",
                limits.maxStepsPerRun,
                toolCalls,
            )
        } finally {
            client.shutdown()
        }
    }

    private suspend fun executeAction(
        action: Map<String, Any?>,
        depth: Int,
        notes: MutableMap<String, String>,
        childRunner: SubAgentRunner,
    ): String {
        val actionType = (action["action_type"] as? String)?.trim().orEmpty()
        return when (actionType) {
            "shell" -> {
                val command = (action["command"] as? String)?.trim().orEmpty()
                if (command.isEmpty()) {
                    LlmPrompts.agentFeedback("shell_missing_command")
                } else {
                    val timeoutSec = (action["timeout_seconds"] as? Number)?.toLong() ?: 300L
                    val timeoutMs = (timeoutSec * 1000L)
                        .coerceIn(1_000L, MAX_SHELL_TIMEOUT_MS)
                    try {
                        shellRunner(command, timeoutMs)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "Shell error: ${e.message}"
                    }
                }
            }

            "note" -> {
                val note = (action["note"] as? String)?.trim().orEmpty()
                if (note.isEmpty()) {
                    "The note action needs a non-empty note field."
                } else {
                    val (key, value) = splitNote(note)
                    val recorded = recordNote(notes, key, value)
                    "Note recorded: ${recorded.first} = ${recorded.second}"
                }
            }

            // Long-term memory is owned by the main agent. A child records it
            // locally and returns it in the result instead of writing global
            // state from several parallel runs.
            "remember" -> {
                val key = (action["memory_key"] as? String)?.trim().orEmpty()
                val value = (action["memory_value"] as? String)?.trim().orEmpty()
                if (key.isEmpty() || value.isEmpty()) {
                    "The remember action needs memory_key and memory_value."
                } else {
                    val recorded = recordNote(notes, key, value)
                    "Remembered for this run: ${recorded.first} = ${recorded.second}"
                }
            }

            "memory" -> memoryActionRunner?.invoke(action)?.second
                ?: "Long-term memory management is not configured."

            "delegate" -> delegate(action, depth, childRunner)

            "send_remote_im" -> {
                val message = ((action["remote_im_message"] as? String)
                    ?: (action["message"] as? String)
                    ?: (action["text"] as? String))?.trim().orEmpty()
                val channel = (action["remote_im_channel"] as? String)?.trim()?.ifBlank { null }
                when {
                    message.isEmpty() -> "send_remote_im requires a non-empty remote_im_message."
                    sendRemoteImRunner == null -> "Remote IM sender is not configured."
                    else -> sendRemoteImRunner.invoke(message, channel)
                }
            }

            "notify_user" -> {
                val title = ((action["notify_title"] as? String)
                    ?: (action["title"] as? String))?.trim().orEmpty()
                val message = ((action["notify_message"] as? String)
                    ?: (action["message"] as? String)
                    ?: (action["text"] as? String))?.trim().orEmpty()
                val priority = (action["notify_priority"] as? String)?.trim()?.lowercase()
                val highPriority = priority != "normal"
                when {
                    message.isEmpty() -> "notify_user requires a non-empty notify_message."
                    notifyUserRunner == null -> "Local notification sender is not configured."
                    else -> notifyUserRunner.invoke(title, message, highPriority)
                }
            }

            "web_remote" -> {
                val rawAction = (action["web_remote_action"] as? String)?.trim()?.lowercase().orEmpty()
                val normalized = when (rawAction) {
                    "enable", "on", "start", "open" -> "enable"
                    "disable", "off", "stop", "close" -> "disable"
                    "enable_frp", "frp_on", "start_frp" -> "enable_frp"
                    "disable_frp", "frp_off", "stop_frp" -> "disable_frp"
                    "status", "urls", "links", "get", "" -> "status"
                    else -> return "Invalid web_remote_action '$rawAction'. Use 'enable', 'disable', 'enable_frp', 'disable_frp', or 'status'."
                }
                webRemoteRunner?.invoke(normalized)?.second
                    ?: "Web remote control is not configured."
            }

            "proxy" -> {
                proxyRunner?.invoke(action)?.second
                    ?: "Dual-protocol proxy control is not configured."
            }

            "finish", "fail" -> "" // handled before dispatch

            else -> LlmPrompts.agentFeedback("subagent_ui_forbidden")
        }
    }

    private suspend fun delegate(
        action: Map<String, Any?>,
        depth: Int,
        childRunner: SubAgentRunner,
    ): String {
        if (depth >= limits.maxDepth) {
            return String.format(LlmPrompts.agentFeedback("subagent_depth_limit"), limits.maxDepth)
        }
        val targetName = (action["agent_name"] as? String)?.trim().orEmpty()
        val target = ai.sillygirl.config.SubAgentRoster.resolve(targetName, limits.roster)
            ?: return String.format(
                LlmPrompts.agentFeedback("subagent_unknown_agent"),
                targetName,
                limits.roster.joinToString(", ") { it.name },
            )
        val task = (action["task"] as? String)?.trim().orEmpty()
        if (task.isEmpty()) return LlmPrompts.agentFeedback("subagent_empty_task")

        val result = childRunner.run(target, task, depth + 1)
        val summary = result.summary.take(MAX_RESULT_CHARS)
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

    /**
     * Store a note with the same 10-entry budget the main loop uses, and cap
     * one entry so a runaway model cannot bloat every subsequent turn.
     */
    private fun recordNote(
        notes: MutableMap<String, String>,
        key: String,
        value: String,
    ): Pair<String, String> {
        val safeKey = key.take(80)
        val safeValue = value.take(1_000)
        synchronized(notes) {
            if (notes.size >= 10 && !notes.containsKey(safeKey)) {
                notes.remove(notes.keys.first())
            }
            notes[safeKey] = safeValue
        }
        return safeKey to safeValue
    }

    private fun splitNote(note: String): Pair<String, String> {
        val separator = note.indexOfFirst { it == ':' || it == '：' }
        if (separator <= 0 || separator == note.lastIndex) {
            return note.take(40) to note
        }
        return note.substring(0, separator).trim() to note.substring(separator + 1).trim()
    }

    private fun formatNotes(notes: Map<String, String>): String {
        if (notes.isEmpty()) return "(none)"
        return notes.entries.joinToString("\n") { "- ${it.key}: ${it.value}" }
    }
}
