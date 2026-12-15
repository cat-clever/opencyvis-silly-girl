package ai.sillygirl.remoteim

import android.util.Log
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.engine.AgentState
import ai.sillygirl.engine.SlashCommands
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ImSessionRouter(
    private val agent: ImAgentBridge,
    private val manager: ImChannelManager,
    private val config: ConfigRepository,
    private val pairingManager: ImPairingManager,
    private val stringProvider: ImStringProvider,
    private val acpRunner: (suspend (String) -> String)? = null,
    private val helpProvider: (suspend () -> String)? = null,
    private val acpChannelRunner: (suspend (channelId: String, chatId: String, prompt: String) -> String)? = null,
) {
    companion object {
        private const val TAG = "ImSessionRouter"
        private const val HINT_THROTTLE_MS = 60 * 60 * 1000L // 1 hour
    }

    private val mutex = Mutex()
    private val lastHintSent = mutableMapOf<String, Long>() // "channel:sender" → timestamp

    suspend fun onInbound(channel: ImChannel, msg: ImInboundMessage) = mutex.withLock {
        val cmd = normalizeCommand(msg.text)
        val isPrivate = msg.chatType == "private" || msg.chatType == "p2p"
        Log.d(TAG, "onInbound: ch=${channel.channelId} sender=${msg.senderId} private=$isPrivate cmd=$cmd")

        // --- Group message handling ---
        if (!isPrivate) {
            if (cmd.startsWith("/")) {
                manager.sendText(channel.channelId, msg.chatId, stringProvider.groupRejected())
            }
            return@withLock
        }

        // --- /pair: always available (no whitelist needed) ---
        if (cmd.startsWith("/pair")) {
            handlePair(channel, msg, cmd)
            return@withLock
        }

        // --- /start: show pairing hint if not paired ---
        if (cmd == "/start") {
            if (!isWhitelisted(channel.channelId, msg.senderId)) {
                sendHintOnce(channel, msg)
            }
            return@withLock
        }

        // --- Everything below requires whitelist ---
        if (!isWhitelisted(channel.channelId, msg.senderId)) {
            Log.w(TAG, "Not whitelisted: ${channel.channelId} sender=${msg.senderId}")
            // Only send hint for first message, throttled per sender
            sendHintOnce(channel, msg)
            return@withLock
        }

        // --- Paired user commands ---
        val slash = SlashCommands.parse(msg.text)
        when {
            cmd == "/help" -> {
                val reply = helpProvider?.invoke() ?: SlashCommands.formatHelp(
                    builtInTitle = "Built-in Commands",
                    builtInCommands = listOf(
                        SlashCommands.HelpEntry("/help", "List available / commands"),
                        SlashCommands.HelpEntry("/acp <prompt>", "Send directly to ACP"),
                        SlashCommands.HelpEntry("/status", "Show agent status"),
                        SlashCommands.HelpEntry("/stop", "Stop current task"),
                        SlashCommands.HelpEntry("/new", "Start a new session"),
                        SlashCommands.HelpEntry("/unpair", "Unpair this channel"),
                    ),
                    skillsTitle = "Skill Commands",
                    skillCommands = emptyList(),
                    noSkillsText = "No skills enabled.",
                )
                manager.sendText(channel.channelId, msg.chatId, reply)
            }

            slash != null && slash.token.equals("acp", ignoreCase = true) -> {
                val reply = when {
                    slash.rest.isBlank() -> stringProvider.acpUsage()
                    acpChannelRunner != null -> acpChannelRunner.invoke(channel.channelId, msg.chatId, slash.rest)
                    acpRunner != null -> acpRunner.invoke(slash.rest)
                    else -> stringProvider.acpNotConfigured()
                }
                manager.sendText(channel.channelId, msg.chatId, reply)
            }

            cmd == "/status" -> {
                manager.sendText(channel.channelId, msg.chatId, agent.statusText())
            }

            cmd == "/stop" -> {
                agent.stop()
                manager.sendText(channel.channelId, msg.chatId, stringProvider.stopped())
            }

            cmd == "/new" -> {
                if (agent.isBusy()) {
                    agent.stop()
                }
                agent.resetConversation(channel.channelId)
                manager.sendText(channel.channelId, msg.chatId, stringProvider.newSession())
            }

            cmd == "/unpair" -> {
                pairingManager.unpair(channel.channelId)
                manager.sendText(channel.channelId, msg.chatId, stringProvider.unpairSuccess())
                Log.i(TAG, "Unpaired: ${channel.channelId}")
            }

            agent.state.value is AgentState.WaitingForUser -> {
                agent.answerAskUser(msg.text.trim())
            }

            agent.state.value is AgentState.Running -> {
                manager.sendText(channel.channelId, msg.chatId, stringProvider.busy())
            }

            else -> {
                // Plain text, and unknown slash tokens such as
                // "/business-search <task>": the engine expands a matching
                // enabled skill through load_skill and passes anything else
                // through unchanged, matching the in-app send path.
                Log.i(TAG, "Starting task: ${msg.text.take(50)}")
                agent.bindActiveSession(channel.channelId, msg.chatId)
                agent.startTask(msg.text.trim())
                if (channel.channelId == "feishu") {
                    config.feishuLastProcessedMsgTime = System.currentTimeMillis()
                }
            }
        }
    }

    private suspend fun handlePair(channel: ImChannel, msg: ImInboundMessage, cmd: String) {
        if (pairingManager.isLockedOut(channel.channelId, msg.senderId)) {
            manager.sendText(channel.channelId, msg.chatId, stringProvider.pairLockedOut())
            return
        }

        if (pairingManager.isPaired(channel.channelId)) {
            manager.sendText(channel.channelId, msg.chatId, stringProvider.alreadyPaired())
            return
        }

        val code = cmd.removePrefix("/pair").trim()
        if (code.isEmpty()) {
            sendHintOnce(channel, msg)
            return
        }

        val result = pairingManager.attemptPairing(channel.channelId, msg.senderId, code)
        when (result) {
            PairingResult.SUCCESS -> {
                manager.sendText(channel.channelId, msg.chatId, stringProvider.pairSuccess())
                Log.i(TAG, "Paired: ${channel.channelId} sender=${msg.senderId}")
            }
            PairingResult.WRONG_CODE -> {
                manager.sendText(channel.channelId, msg.chatId, stringProvider.pairWrongCode())
            }
            PairingResult.EXPIRED -> {
                manager.sendText(channel.channelId, msg.chatId, stringProvider.pairExpired())
            }
            PairingResult.LOCKED_OUT -> {
                manager.sendText(channel.channelId, msg.chatId, stringProvider.pairLockedOut())
            }
        }
    }

    private suspend fun sendHintOnce(channel: ImChannel, msg: ImInboundMessage) {
        val key = "${channel.channelId}:${msg.senderId}"
        val now = System.currentTimeMillis()
        val last = lastHintSent[key] ?: 0
        if (now - last < HINT_THROTTLE_MS) return
        lastHintSent[key] = now
        manager.sendText(channel.channelId, msg.chatId, stringProvider.pairHint())
    }

    private fun isWhitelisted(channelId: String, senderId: String): Boolean {
        return when (channelId) {
            "telegram" -> {
                val allowed = config.telegramAllowedChatId
                allowed.isNotEmpty() && senderId == allowed
            }
            "feishu" -> {
                val allowed = config.feishuAllowedOpenId
                if (allowed.isNotEmpty()) {
                    senderId == allowed
                } else if (config.feishuAppId.isNotBlank() && config.feishuAppSecret.isNotBlank()) {
                    // Bot created via QR registration but no one paired yet — auto-pair first sender
                    config.feishuAllowedOpenId = senderId
                    Log.i(TAG, "Auto-paired feishu sender=$senderId (QR registration)")
                    true
                } else {
                    false
                }
            }
            "qq" -> {
                val allowed = config.qqAllowedOpenId
                allowed.isNotEmpty() && senderId == allowed
            }
            "dingtalk" -> {
                val allowed = config.dingtalkAllowedStaffId
                allowed.isNotEmpty() && senderId == allowed
            }
            else -> false
        }
    }

    private fun normalizeCommand(text: String): String {
        val trimmed = text.trim()
        val atIndex = trimmed.indexOf('@')
        return if (atIndex > 0 && trimmed.startsWith("/")) {
            trimmed.substring(0, atIndex)
        } else {
            trimmed
        }
    }
}
