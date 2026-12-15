package ai.sillygirl.notification

import android.content.Context
import android.content.Intent
import android.util.Log
import ai.sillygirl.AgentService
import ai.sillygirl.App
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.llm.LLMClientFactory
import ai.sillygirl.llm.TextCompletionClient
import ai.sillygirl.remoteim.ImChannelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class NotificationEvent(
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val subText: String = "",
    val postTime: Long = System.currentTimeMillis(),
)

data class TriageDecision(
    val shouldNotify: Boolean,
    val summary: String,
)

/**
 * Evaluates incoming Android notifications with a lightweight text-only LLM call
 * and forwards important ones to paired Remote IM channels.
 */
object NotificationTriage {

    private const val TAG = "NotificationTriage"
    private const val MAX_BODY_CHARS = 600

    fun shouldMonitorPackage(
        packageName: String,
        ownPackageName: String,
        scope: String,
        selectedPackages: Set<String>,
    ): Boolean {
        if (packageName.isBlank() || packageName == ownPackageName) return false
        return when (scope) {
            ConfigRepository.NOTIFICATION_SCOPE_SELECTED -> packageName in selectedPackages
            else -> true
        }
    }

    fun buildPrompts(event: NotificationEvent, customRule: String): Pair<String, String> {
        val ruleSection = if (customRule.isNotBlank()) {
            "\nUser's custom filtering rule (follow strictly):\n$customRule\n"
        } else {
            ""
        }

        val systemPrompt = """
            You are a mobile notification triage assistant.
            Given an incoming Android notification, decide whether it is important enough to forward to the user via remote IM, and if so, write a concise summary.
            $ruleSection
            Default guidelines (when no custom rule overrides):
            - Notify (true): personal or direct messages, missed calls, security/verification codes, urgent alerts, financial/payment alerts, delivery/order/ride updates, calendar/meeting reminders.
            - Ignore (false): marketing/promotions, news spam, routine background status, media playback controls, download progress, generic low-value prompts.

            Reply with ONLY a single JSON object and no extra text:
            {"notify": true, "summary": "[AppName] concise summary"}
            or
            {"notify": false, "summary": ""}

            Write "summary" in the same language as the notification content.
        """.trimIndent()

        val body = event.text.take(MAX_BODY_CHARS)
        val userPrompt = buildString {
            appendLine("App: ${event.appName} (${event.packageName})")
            if (event.title.isNotBlank()) appendLine("Title: ${event.title}")
            if (event.subText.isNotBlank()) appendLine("SubText: ${event.subText}")
            if (body.isNotBlank()) appendLine("Content: $body")
        }.trim()

        return systemPrompt to userPrompt
    }

    fun parseDecision(rawResponse: String): TriageDecision? {
        val trimmed = rawResponse.trim()
        if (trimmed.isEmpty()) return null

        val unwrapped = trimmed
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val start = unwrapped.indexOf('{')
        val end = unwrapped.lastIndexOf('}')
        if (start < 0 || end <= start) return null

        return try {
            val json = JSONObject(unwrapped.substring(start, end + 1))
            val shouldNotify = json.optBoolean("notify", false)
            val summary = json.optString("summary", "").trim()
            TriageDecision(shouldNotify = shouldNotify, summary = summary)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse triage JSON: ${e.message}")
            null
        }
    }

    fun resolvePairedTargets(
        config: ConfigRepository,
        manager: ImChannelManager,
    ): List<Pair<String, String>> {
        val targets = mutableListOf<Pair<String, String>>()
        if (manager.get("telegram") != null && config.telegramAllowedChatId.isNotBlank()) {
            targets.add("telegram" to config.telegramAllowedChatId)
        }
        if (manager.get("feishu") != null && config.feishuAllowedOpenId.isNotBlank()) {
            targets.add("feishu" to config.feishuAllowedOpenId)
        }
        if (manager.get("qq") != null && config.qqAllowedOpenId.isNotBlank()) {
            targets.add("qq" to config.qqAllowedOpenId)
        }
        if (manager.get("dingtalk") != null && config.dingtalkAllowedStaffId.isNotBlank()) {
            targets.add("dingtalk" to config.dingtalkAllowedStaffId)
        }
        return targets
    }

    /**
     * Resolve where a message should go.
     *
     * An explicit [channelFilter] wins; `"all"` means every paired channel.
     * With no filter, the message goes to the channel of the current Remote IM
     * conversation, so a Telegram task never also pushes into QQ. When no
     * conversation is active, every paired channel is used.
     */
    fun resolveSendTargets(
        config: ConfigRepository,
        manager: ImChannelManager,
        channelFilter: String?,
    ): List<Pair<String, String>> {
        val paired = resolvePairedTargets(config, manager)
        return when (val filter = channelFilter?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }) {
            null -> paired.firstOrNull { (ch, _) -> ch == manager.activeChannelId }
                ?.let { listOf(it) }
                ?: paired
            "all" -> paired
            else -> paired.filter { (ch, _) -> ch == filter }
        }
    }

    /**
     * Converts the persisted Quick Forward IM channel setting into a [channelFilter]
     * for [resolveSendTargets] / [sendRemoteIm].
     *
     * `"auto"` (or blank) returns `null` (active conversation channel, or all paired
     * channels when idle); `"all"` targets every paired channel; any specific channel
     * id (`"telegram"`, `"feishu"`, `"qq"`, `"dingtalk"`) targets only that channel.
     */
    fun resolveQuickPushChannelFilter(configuredChannel: String?): String? {
        val normalized = configuredChannel?.trim()?.lowercase().orEmpty()
        return when (normalized) {
            "", ConfigRepository.NOTIFICATION_IM_CHANNEL_AUTO -> null
            else -> normalized
        }
    }

    fun buildAgentInstruction(
        event: NotificationEvent,
        decision: TriageDecision,
        customRule: String,
    ): String {
        val body = event.text.take(MAX_BODY_CHARS)
        return buildString {
            appendLine("[Notification Event] A new notification requires notifying the user.")
            appendLine("App: ${event.appName} (${event.packageName})")
            if (event.title.isNotBlank()) appendLine("Title: ${event.title}")
            if (event.subText.isNotBlank()) appendLine("SubText: ${event.subText}")
            if (body.isNotBlank()) appendLine("Content: $body")
            if (decision.summary.isNotBlank()) appendLine("Summary: ${decision.summary}")
            if (customRule.isNotBlank()) {
                appendLine()
                appendLine("User's notification rule:")
                appendLine(customRule.trim())
            }
            appendLine()
            appendLine("How to notify the user (follow in priority order; do NOT send duplicate notifications across channels unless the user's rule explicitly requests multiple channels):")
            appendLine("1. Check your installed Skills first (use load_skill for any matching notification, webhook, email, or social skill, or load_skill(\"user-notify\") for channel guidance). If a matching Skill executes and notifies the user successfully, STOP immediately and call finish — do NOT also call send_remote_im.")
            appendLine("2. ONLY if no matching Skill is installed or the Skill fails to send, and Remote IM (Feishu / Telegram / QQ / DingTalk) is paired, push directly via send_remote_im(remote_im_message=..., remote_im_channel=...).")
            appendLine("3. If requested by the user's rule or if both Skills and Remote IM are unavailable, use social tools on the device (open_app / list_apps / type_text for WeChat, QQ, Feishu, DingTalk, Telegram, SMS, etc., or browser_use for web tools) or shell scripts/webhooks.")
            appendLine("4. You can also post a local Android heads-up alert via notify_user(notify_title=..., notify_message=..., notify_priority=\"high\") if needed.")
            appendLine("5. Once the user has been notified, call finish with a brief confirmation.")
        }.trim()
    }

    suspend fun evaluateAndNotify(context: Context, event: NotificationEvent) =
        withContext(Dispatchers.IO) {
            val config = ConfigRepository(context)
            if (!config.notificationListenerEnabled) return@withContext

            val isAgentMode = config.notificationListenerMode == ConfigRepository.NOTIFICATION_MODE_AGENT
            val quickChannelFilter = if (isAgentMode) {
                null
            } else {
                resolveQuickPushChannelFilter(config.notificationListenerImChannel)
            }
            if (!isAgentMode) {
                if (!config.imRemoteEnabled) {
                    Log.d(TAG, "Skipping notification triage (${event.packageName}): Remote IM disabled")
                    NotificationLogStore.append(
                        context, event, NotificationLogStatus.SKIPPED,
                        "Remote IM is disabled"
                    )
                    return@withContext
                }
                val manager = App.imChannelManager ?: run {
                    Log.d(TAG, "Skipping notification triage (${event.packageName}): ImChannelManager not active")
                    NotificationLogStore.append(
                        context, event, NotificationLogStatus.SKIPPED,
                        "Remote IM service is not running"
                    )
                    return@withContext
                }
                if (resolveSendTargets(config, manager, quickChannelFilter).isEmpty()) {
                    val reason = if (
                        quickChannelFilter != null &&
                        quickChannelFilter != ConfigRepository.NOTIFICATION_IM_CHANNEL_ALL
                    ) {
                        "No paired/active Remote IM channel for '$quickChannelFilter'"
                    } else {
                        "No paired Remote IM channel"
                    }
                    Log.d(TAG, "Skipping notification triage (${event.packageName}): $reason")
                    NotificationLogStore.append(
                        context, event, NotificationLogStatus.SKIPPED,
                        reason
                    )
                    return@withContext
                }
            }

            if (config.apiKey.isBlank() && config.apiProvider != ConfigRepository.PROVIDER_OLLAMA) {
                Log.w(TAG, "Skipping notification triage (${event.packageName}): API key not configured")
                NotificationLogStore.append(
                    context, event, NotificationLogStatus.SKIPPED,
                    "API key not configured"
                )
                return@withContext
            }

            val (systemPrompt, userPrompt) = buildPrompts(event, config.notificationListenerRule)
            val client = LLMClientFactory.create(
                provider = config.apiProvider,
                apiKey = config.apiKey,
                model = config.model,
                baseUrl = config.baseUrl,
            )
            var llmError: String? = null
            val decision = try {
                val textClient = client as? TextCompletionClient ?: return@withContext
                val raw = textClient.completeText(systemPrompt, userPrompt, maxTokens = 256)
                parseDecision(raw)
            } catch (e: Exception) {
                Log.e(TAG, "Notification triage LLM call failed: ${e.message}", e)
                llmError = e.message ?: "LLM call failed"
                null
            } finally {
                runCatching { client.shutdown() }
            }

            if (llmError != null) {
                NotificationLogStore.append(
                    context, event, NotificationLogStatus.FAILED,
                    "Triage failed: $llmError"
                )
                return@withContext
            }

            if (decision == null || !decision.shouldNotify || decision.summary.isBlank()) {
                Log.i(TAG, "Ignored notification from ${event.packageName} (${event.title})")
                NotificationLogStore.append(
                    context, event, NotificationLogStatus.IGNORED,
                    if (decision == null) "Unparseable triage response" else "Filtered out by rule"
                )
                return@withContext
            }

            val message = if (decision.summary.startsWith("🔔")) {
                decision.summary
            } else {
                "🔔 ${decision.summary}"
            }

            if (isAgentMode) {
                val isAgentBusy = App.agentService?.isBusy() == true
                if (!isAgentBusy) {
                    val instruction = buildAgentInstruction(
                        event = event,
                        decision = decision,
                        customRule = config.notificationListenerRule,
                    )
                    val intent = Intent(context, AgentService::class.java).apply {
                        action = "ai.sillygirl.START_NOTIFICATION_AGENT"
                        putExtra("instruction", instruction)
                    }
                    context.startForegroundService(intent)
                    Log.i(TAG, "Triggered AgentService for notification from ${event.packageName}")
                    NotificationLogStore.append(
                        context, event, NotificationLogStatus.AGENT_TRIGGERED,
                        decision.summary
                    )
                    return@withContext
                }
                Log.w(TAG, "AgentService is busy; falling back to direct Remote IM")
            }

            val result = sendRemoteIm(context, message, channelFilter = quickChannelFilter)
            Log.i(TAG, "Notification forward result (${event.packageName}): $result")
            val forwardStatus = if (result.startsWith("Sent via Remote IM:")) {
                NotificationLogStatus.FORWARDED
            } else {
                NotificationLogStatus.FAILED
            }
            NotificationLogStore.append(
                context, event, forwardStatus,
                "${decision.summary}\n$result"
            )
        }

    /**
     * Sends [message] to paired and active Remote IM channels. An explicit
     * [channelFilter] (e.g. "feishu", "telegram", "qq", "dingtalk", or "all") wins;
     * otherwise the current conversation's channel is used. Returns a
     * human-readable status string suitable for tool output.
     */
    suspend fun sendRemoteIm(
        context: Context,
        message: String,
        channelFilter: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val config = ConfigRepository(context)
        if (!config.imRemoteEnabled) {
            return@withContext "Remote IM is disabled in settings."
        }
        val manager = App.imChannelManager
            ?: return@withContext "Remote IM service is not running."

        val filter = channelFilter?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val targets = resolveSendTargets(config, manager, channelFilter)
        if (targets.isEmpty()) {
            return@withContext if (filter != null && filter != "all") {
                "No paired/active Remote IM target for channel '$filter'."
            } else {
                "No paired/active Remote IM channel available."
            }
        }

        val sent = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for ((channelId, chatId) in targets) {
            try {
                manager.sendText(channelId, chatId, message, priority = true)
                sent.add(channelId)
            } catch (e: Exception) {
                Log.e(TAG, "sendRemoteIm failed for $channelId: ${e.message}", e)
                failed.add("$channelId (${e.message})")
            }
        }
        buildString {
            if (sent.isNotEmpty()) append("Sent via Remote IM: ${sent.joinToString(", ")}.")
            if (failed.isNotEmpty()) {
                if (isNotEmpty()) append(" ")
                append("Failed: ${failed.joinToString(", ")}.")
            }
        }
    }
}
