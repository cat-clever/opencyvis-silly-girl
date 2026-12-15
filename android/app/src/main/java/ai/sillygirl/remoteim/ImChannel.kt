package ai.sillygirl.remoteim

import kotlinx.coroutines.flow.StateFlow

interface ImChannel {
    val channelId: String
    val isConnected: StateFlow<Boolean>

    suspend fun start()
    suspend fun stop()

    suspend fun sendText(
        chatId: String,
        text: String,
        replyTo: String? = null,
        priority: Boolean = false
    )
    suspend fun sendPhoto(
        chatId: String,
        photoBytes: ByteArray,
        caption: String?,
        priority: Boolean = false
    )
    suspend fun sendTyping(chatId: String)

    fun setMessageHandler(handler: suspend (ImInboundMessage) -> Unit)

    /**
     * Optional hook called when the device's active network changes (e.g. Wi-Fi <-> cellular
     * or network restored after outage) so long-lived sockets can drop zombie connections
     * and reconnect immediately instead of waiting for backoff or heartbeat timeout.
     */
    fun onNetworkChanged() {}
}

data class ImInboundMessage(
    val channel: String,
    val chatId: String,
    val senderId: String,
    val text: String,
    val chatType: String = "private",
    val rawMessageId: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

data class ImOutboundRecord(
    val channel: String,
    val chatId: String,
    val kind: Kind,
    val text: String?,
    val photoBytes: Int = 0,
    val timestamp: Long = System.currentTimeMillis()
) {
    enum class Kind { TEXT, PHOTO }
}
