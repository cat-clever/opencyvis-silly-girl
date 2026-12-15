package ai.sillygirl.remoteim.qq

import android.util.Log
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.remoteim.ImChannel
import ai.sillygirl.remoteim.ImInboundMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * QQ official-bot IM channel.
 *
 * Auth: App ID + Client Secret from https://q.qq.com/ (QQ 开放平台).
 * Inbound messages arrive over a WebSocket long connection, so no public
 * webhook URL is required.
 *
 * QQ Bot API v2 constraints handled here:
 * - Passive replies (`msg_id` + `msg_seq`): up to [QqProtocol.MAX_PASSIVE_REPLIES]
 *   replies within 5 minutes of the user's inbound message. Non-priority progress
 *   messages are capped with reserved slots so priority messages (ask-user /
 *   completion / error / send_remote_im) always have budget.
 * - Proactive messages (no `msg_id`): used ONLY as a fallback for `priority=true`
 *   messages when no active passive window exists (e.g. scheduled tasks,
 *   notification triage, or tasks running >5 minutes).
 * - URL filtering: if QQ rejects a message for containing URLs, automatically
 *   retries once with neutralized URLs.
 * - Image delivery: uploads first without spending reply budget; if upload or
 *   media send fails and a caption is present, automatically falls back to
 *   sending the caption as plain text so completion notices are never lost.
 */
class QqChannel(
    private val config: ConfigRepository,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : ImChannel {

    companion object {
        private const val TAG = "QqChannel"
        /** Reserve 2 passive slots for priority messages (e.g. ask-user + completion). */
        private const val RESERVED_PRIORITY_SLOTS = 2
        private const val MAX_CHUNKS_PER_MESSAGE = 3
    }

    override val channelId = "qq"
    override val isConnected = MutableStateFlow(false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val replyContexts = ConcurrentHashMap<String, ReplyContext>()

    private var api: QqApiClient? = null
    private var wsClient: QqWsClient? = null
    private var connectionMirrorJob: Job? = null
    private var messageHandler: (suspend (ImInboundMessage) -> Unit)? = null

    /** Internal hook for unit tests to inject a fake [QqApiClient]. */
    internal fun attachApiForTest(client: QqApiClient) {
        api = client
    }

    /** Internal hook for unit tests to record an inbound message window. */
    internal fun recordInboundForTest(chatId: String, messageId: String) {
        replyContexts[chatId] = ReplyContext(messageId, clock())
    }

    override suspend fun start() {
        val appId = config.qqAppId.trim()
        val appSecret = config.qqAppSecret.trim()
        if (appId.isBlank() || appSecret.isBlank()) {
            Log.w(TAG, "QQ credentials not configured")
            return
        }

        val sandbox = config.qqSandbox
        val client = QqOpenApi(
            appId = appId,
            clientSecret = appSecret,
            apiBase = if (sandbox) QqOpenApi.SANDBOX_API_BASE else QqOpenApi.DEFAULT_API_BASE,
            fallbackWsUrl = if (sandbox) QqOpenApi.SANDBOX_WS_URL else QqOpenApi.DEFAULT_WS_URL
        )
        api = client

        val ws = QqWsClient(client) { inbound ->
            // A new inbound message opens a fresh 5-minute passive-reply window.
            replyContexts[inbound.chatId] = ReplyContext(inbound.messageId, clock())
            messageHandler?.invoke(
                ImInboundMessage(
                    channel = channelId,
                    chatId = inbound.chatId,
                    senderId = inbound.senderId,
                    text = inbound.text,
                    chatType = inbound.chatType,
                    rawMessageId = inbound.messageId,
                    timestamp = inbound.timestamp
                )
            )
        }
        wsClient = ws

        connectionMirrorJob = scope.launch {
            ws.connected.collect { isConnected.value = it }
        }
        ws.connect()
    }

    override suspend fun stop() {
        wsClient?.disconnect()
        wsClient = null
        connectionMirrorJob?.cancel()
        connectionMirrorJob = null
        api = null
        isConnected.value = false
        replyContexts.clear()
    }

    override fun onNetworkChanged() {
        wsClient?.onNetworkChanged()
    }

    override suspend fun sendText(
        chatId: String,
        text: String,
        replyTo: String?,
        priority: Boolean
    ) {
        val client = api ?: throw IllegalStateException("QqChannel not started")
        if (text.isBlank()) return

        val ctx = activeReplyContext(chatId)
        val remaining = ctx?.remainingSlots(priority, clock()) ?: 0
        val hasExplicitReply = ctx == null && !replyTo.isNullOrBlank()

        if (remaining <= 0 && !hasExplicitReply && !priority) {
            Log.w(TAG, "Dropping non-priority text for $chatId (no passive reply budget)")
            return
        }

        // Conserve proactive quota to 1 message; passive replies may split up to remaining slots.
        val maxChunks = when {
            remaining > 0 -> remaining.coerceAtMost(MAX_CHUNKS_PER_MESSAGE)
            else -> 1
        }
        val chunks = QqProtocol.splitText(text, maxChunks = maxChunks)

        for (chunk in chunks) {
            val result = sendTextChunkWithFallbacks(
                client = client,
                chatId = chatId,
                chunk = chunk,
                explicitReplyTo = replyTo,
                priority = priority
            )
            if (!result.ok) {
                if (priority) {
                    throw IOException("QQ sendText failed for $chatId: ${result.describe()}")
                }
                Log.w(TAG, "Non-priority sendText failed for $chatId: ${result.describe()}")
                return
            }
        }
    }

    override suspend fun sendPhoto(
        chatId: String,
        photoBytes: ByteArray,
        caption: String?,
        priority: Boolean
    ) {
        val client = api ?: throw IllegalStateException("QqChannel not started")
        val ctx = activeReplyContext(chatId)
        val hasPassiveSlot = (ctx?.remainingSlots(priority, clock()) ?: 0) > 0

        if (!hasPassiveSlot && !priority) {
            Log.w(TAG, "Dropping non-priority photo for $chatId (no passive reply budget)")
            return
        }

        // Upload FIRST — uploading does NOT consume passive-reply budget.
        val fileInfo = client.uploadImage(chatId, photoBytes)
        if (fileInfo == null) {
            Log.w(TAG, "QQ image upload failed for $chatId; falling back to text if caption present")
            if (!caption.isNullOrBlank()) {
                sendText(chatId, caption, priority = priority)
                return
            }
            if (priority) {
                throw IOException("QQ image upload failed for $chatId")
            }
            return
        }

        val result = sendMediaWithFallbacks(
            client = client,
            chatId = chatId,
            fileInfo = fileInfo,
            caption = caption,
            priority = priority
        )
        if (!result.ok) {
            Log.w(TAG, "QQ sendMedia failed for $chatId (${result.describe()}); falling back to text")
            if (!caption.isNullOrBlank()) {
                sendText(chatId, caption, priority = priority)
                return
            }
            if (priority) {
                throw IOException("QQ sendMedia failed for $chatId: ${result.describe()}")
            }
        }
    }

    override suspend fun sendTyping(chatId: String) {
        // QQ typing state (msg_type=6) would consume a passive reply slot.
        // Keep the budget for real updates and final results.
    }

    override fun setMessageHandler(handler: suspend (ImInboundMessage) -> Unit) {
        messageHandler = handler
    }

    private fun activeReplyContext(chatId: String): ReplyContext? {
        val ctx = replyContexts[chatId] ?: return null
        if (ctx.isExpired(clock())) {
            replyContexts.remove(chatId, ctx)
            return null
        }
        return ctx
    }

    private suspend fun sendTextChunkWithFallbacks(
        client: QqApiClient,
        chatId: String,
        chunk: String,
        explicitReplyTo: String?,
        priority: Boolean
    ): QqSendResult {
        val ctx = activeReplyContext(chatId)
        val passiveSeq = ctx?.allocateSeq(priority, clock()) ?: -1

        val initialMessageId: String?
        val initialSeq: Int
        when {
            ctx != null && passiveSeq > 0 -> {
                initialMessageId = ctx.messageId
                initialSeq = passiveSeq
            }
            ctx == null && !explicitReplyTo.isNullOrBlank() -> {
                initialMessageId = explicitReplyTo
                initialSeq = 1
            }
            priority -> {
                initialMessageId = null
                initialSeq = 0
            }
            else -> return QqSendResult(ok = false, errorMessage = "passive reply budget exhausted")
        }

        var res = client.sendText(chatId, chunk, initialMessageId, initialSeq)
        if (res.ok) {
            if (ctx != null && initialMessageId == ctx.messageId) ctx.recordSuccess()
            return res
        }

        // Fallback 1: QQ blocked the text due to URLs -> retry once with neutralized URLs.
        if (res.isUrlBlocked) {
            val sanitized = QqProtocol.sanitizeUrlsForQq(chunk)
            if (sanitized != chunk) {
                Log.w(TAG, "QQ blocked URL in text for $chatId, retrying with sanitized URLs")
                val retrySeq = if (ctx != null && initialMessageId == ctx.messageId) {
                    ctx.allocateSeq(priority, clock())
                } else if (initialMessageId != null) {
                    initialSeq + 1
                } else {
                    0
                }
                val retryMsgId = if (retrySeq > 0) initialMessageId else null
                if (retryMsgId != null || priority) {
                    res = client.sendText(chatId, sanitized, retryMsgId, retrySeq.coerceAtLeast(0))
                    if (res.ok) {
                        if (ctx != null && retryMsgId == ctx.messageId) ctx.recordSuccess()
                        return res
                    }
                }
            }
        }

        // Fallback 2: passive msg_id expired or rejected -> invalidate and retry proactively for priority.
        if (res.isPassiveReplyInvalid && initialMessageId != null) {
            ctx?.invalidate()
            if (ctx != null) replyContexts.remove(chatId, ctx)
            if (priority) {
                Log.w(TAG, "QQ passive reply rejected for $chatId (${res.describe()}), falling back to proactive send")
                res = client.sendText(chatId, chunk, null, 0)
                if (res.ok) return res
                if (res.isUrlBlocked) {
                    val sanitized = QqProtocol.sanitizeUrlsForQq(chunk)
                    if (sanitized != chunk) {
                        res = client.sendText(chatId, sanitized, null, 0)
                        if (res.ok) return res
                    }
                }
            }
        }

        return res
    }

    private suspend fun sendMediaWithFallbacks(
        client: QqApiClient,
        chatId: String,
        fileInfo: String,
        caption: String?,
        priority: Boolean
    ): QqSendResult {
        val ctx = activeReplyContext(chatId)
        val passiveSeq = ctx?.allocateSeq(priority, clock()) ?: -1
        val initialMessageId = if (ctx != null && passiveSeq > 0) ctx.messageId else null
        val initialSeq = if (initialMessageId != null) passiveSeq else 0

        if (initialMessageId == null && !priority) {
            return QqSendResult(ok = false, errorMessage = "passive reply budget exhausted")
        }

        var res = client.sendMedia(chatId, fileInfo, caption, initialMessageId, initialSeq)
        if (res.ok) {
            if (ctx != null && initialMessageId == ctx.messageId) ctx.recordSuccess()
            return res
        }

        if (res.isUrlBlocked && !caption.isNullOrBlank()) {
            val sanitized = QqProtocol.sanitizeUrlsForQq(caption)
            if (sanitized != caption) {
                Log.w(TAG, "QQ blocked URL in media caption for $chatId, retrying with sanitized URLs")
                val retrySeq = if (ctx != null && initialMessageId == ctx.messageId) {
                    ctx.allocateSeq(priority, clock())
                } else {
                    0
                }
                val retryMsgId = if (retrySeq > 0) initialMessageId else null
                if (retryMsgId != null || priority) {
                    res = client.sendMedia(chatId, fileInfo, sanitized, retryMsgId, retrySeq.coerceAtLeast(0))
                    if (res.ok) {
                        if (ctx != null && retryMsgId == ctx.messageId) ctx.recordSuccess()
                        return res
                    }
                }
            }
        }

        if (res.isPassiveReplyInvalid && initialMessageId != null) {
            ctx?.invalidate()
            if (ctx != null) replyContexts.remove(chatId, ctx)
            if (priority) {
                Log.w(TAG, "QQ passive media rejected for $chatId (${res.describe()}), retrying proactively")
                res = client.sendMedia(chatId, fileInfo, caption, null, 0)
                if (res.ok) return res
                if (res.isUrlBlocked && !caption.isNullOrBlank()) {
                    val sanitized = QqProtocol.sanitizeUrlsForQq(caption)
                    if (sanitized != caption) {
                        res = client.sendMedia(chatId, fileInfo, sanitized, null, 0)
                        if (res.ok) return res
                    }
                }
            }
        }

        return res
    }

    /**
     * Tracks the passive-reply budget and 5-minute TTL for one inbound message.
     *
     * [sentCount] counts confirmed deliveries against [QqProtocol.MAX_PASSIVE_REPLIES];
     * [nextSeq] monotonically increments on every attempt so retries never collide
     * with QQ's `msg_seq` deduplication.
     */
    private class ReplyContext(
        val messageId: String,
        val createdAt: Long
    ) {
        private var sentCount = 0
        private var nextSeq = 0
        private var invalidated = false

        @Synchronized
        fun isExpired(now: Long): Boolean =
            invalidated || (now - createdAt >= QqProtocol.PASSIVE_REPLY_TTL_MS)

        @Synchronized
        fun invalidate() {
            invalidated = true
        }

        @Synchronized
        fun remainingSlots(priority: Boolean, now: Long): Int {
            if (isExpired(now)) return 0
            val limit = limitFor(priority)
            return (limit - sentCount).coerceAtLeast(0)
        }

        @Synchronized
        fun allocateSeq(priority: Boolean, now: Long): Int {
            if (isExpired(now)) return -1
            if (sentCount >= limitFor(priority)) return -1
            nextSeq++
            return nextSeq
        }

        @Synchronized
        fun recordSuccess() {
            sentCount++
        }

        private fun limitFor(priority: Boolean): Int = if (priority) {
            QqProtocol.MAX_PASSIVE_REPLIES
        } else {
            (QqProtocol.MAX_PASSIVE_REPLIES - RESERVED_PRIORITY_SLOTS).coerceAtLeast(1)
        }
    }
}
