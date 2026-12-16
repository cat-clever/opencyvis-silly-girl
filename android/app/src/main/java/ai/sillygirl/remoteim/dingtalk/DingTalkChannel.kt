package ai.sillygirl.remoteim.dingtalk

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
 * DingTalk (钉钉) enterprise internal robot IM channel using Stream Mode.
 *
 * Auth: Client ID (AppKey) + Client Secret (AppSecret) from DingTalk Open Platform
 * (https://open-dev.dingtalk.com/).
 *
 * Inbound messages arrive over DingTalk's Stream Mode WebSocket long connection,
 * so no public HTTPS callback server is required.
 *
 * Outbound messages use `/v1.0/robot/oToMessages/batchSend` for 1:1 chats (works
 * both for replies and proactive pushes such as scheduled tasks and notification
 * triage), with automatic fallback to the cached `sessionWebhook` if needed (and
 * direct `sessionWebhook` use for group chats, e.g. group rejection replies).
 */
class DingTalkChannel(
    private val config: ConfigRepository,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : ImChannel {

    companion object {
        private const val TAG = "DingTalkChannel"
        /** Safety margin before sessionWebhookExpiredTime. */
        private const val WEBHOOK_EXPIRY_MARGIN_MS = 10_000L
    }

    private data class ChatSession(
        val sessionWebhook: String?,
        val webhookExpiredAt: Long,
        val robotCode: String?,
        val isGroup: Boolean
    )

    override val channelId = "dingtalk"
    override val isConnected = MutableStateFlow(false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = ConcurrentHashMap<String, ChatSession>()

    private var api: DingTalkApiClient? = null
    private var wsClient: DingTalkWsClient? = null
    private var connectionMirrorJob: Job? = null
    private var messageHandler: (suspend (ImInboundMessage) -> Unit)? = null

    /** Internal hook for unit tests to inject a fake [DingTalkApiClient]. */
    internal fun attachApiForTest(client: DingTalkApiClient) {
        api = client
    }

    /** Internal hook for unit tests to record an inbound session. */
    internal fun recordSessionForTest(
        chatId: String,
        sessionWebhook: String?,
        webhookExpiredAt: Long = Long.MAX_VALUE,
        robotCode: String? = null,
        isGroup: Boolean = false
    ) {
        sessions[chatId] = ChatSession(sessionWebhook, webhookExpiredAt, robotCode, isGroup)
    }

    override suspend fun start() {
        val clientId = config.dingtalkClientId.trim()
        val clientSecret = config.dingtalkClientSecret.trim()
        if (clientId.isBlank() || clientSecret.isBlank()) {
            Log.w(TAG, "DingTalk credentials not configured")
            return
        }

        wsClient?.disconnect()
        wsClient = null
        connectionMirrorJob?.cancel()
        connectionMirrorJob = null
        isConnected.value = false

        val openApi = DingTalkOpenApi(clientId = clientId, clientSecret = clientSecret)
        api = openApi

        val ws = DingTalkWsClient(openApi) { inbound ->
            sessions[inbound.chatId] = ChatSession(
                sessionWebhook = inbound.sessionWebhook,
                webhookExpiredAt = inbound.sessionWebhookExpiredTime,
                robotCode = inbound.robotCode,
                isGroup = inbound.chatType != "private"
            )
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
        sessions.clear()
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
        val client = api ?: throw IllegalStateException("DingTalkChannel not started")
        val chunks = DingTalkProtocol.splitText(text)
        if (chunks.isEmpty()) return

        val session = sessions[chatId]
        val validWebhook = validWebhookFor(session)

        for (chunk in chunks) {
            val res = if (session?.isGroup == true) {
                if (validWebhook != null) {
                    client.sendSessionWebhookText(validWebhook, chunk)
                } else {
                    DingTalkSendResult(ok = false, errorMessage = "no active group sessionWebhook")
                }
            } else {
                val otoRes = client.sendOtoText(chatId, chunk, session?.robotCode)
                if (!otoRes.ok && validWebhook != null) {
                    Log.w(TAG, "oToMessages/batchSend failed (${otoRes.describe()}), falling back to sessionWebhook")
                    client.sendSessionWebhookText(validWebhook, chunk)
                } else {
                    otoRes
                }
            }

            if (!res.ok) {
                if (priority) {
                    throw IOException("DingTalk sendText failed for $chatId: ${res.describe()}")
                }
                Log.w(TAG, "Non-priority DingTalk sendText failed for $chatId: ${res.describe()}")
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
        val client = api ?: throw IllegalStateException("DingTalkChannel not started")
        val session = sessions[chatId]

        val mediaId = client.uploadImage(photoBytes)
        if (mediaId == null) {
            Log.w(TAG, "DingTalk image upload failed for $chatId; falling back to caption text")
            if (!caption.isNullOrBlank()) {
                sendText(chatId, caption, priority = priority)
                return
            }
            if (priority) {
                throw IOException("DingTalk image upload failed for $chatId")
            }
            return
        }

        val res = client.sendOtoImage(chatId, mediaId, session?.robotCode)
        if (!res.ok) {
            Log.w(TAG, "DingTalk sendOtoImage failed for $chatId (${res.describe()}); falling back to caption")
            if (!caption.isNullOrBlank()) {
                sendText(chatId, caption, priority = priority)
                return
            }
            if (priority) {
                throw IOException("DingTalk sendOtoImage failed for $chatId: ${res.describe()}")
            }
            return
        }

        if (!caption.isNullOrBlank()) {
            sendText(chatId, caption, priority = priority)
        }
    }

    override suspend fun sendTyping(chatId: String) {
        // DingTalk robot API does not provide a typing indicator endpoint.
    }

    override fun setMessageHandler(handler: suspend (ImInboundMessage) -> Unit) {
        messageHandler = handler
    }

    private fun validWebhookFor(session: ChatSession?): String? {
        val url = session?.sessionWebhook?.takeIf { it.isNotBlank() } ?: return null
        val exp = session.webhookExpiredAt
        if (exp > 0L && clock() + WEBHOOK_EXPIRY_MARGIN_MS >= exp) {
            return null
        }
        return url
    }
}
