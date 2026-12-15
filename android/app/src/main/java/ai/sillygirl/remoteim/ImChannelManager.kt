package ai.sillygirl.remoteim

import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ImChannelManager {

    companion object {
        private const val TAG = "ImChannelManager"
        private const val RING_CAPACITY = 64
    }

    private val mutex = Mutex()
    private val channels = java.util.concurrent.ConcurrentHashMap<String, ImChannel>()
    private val outboundRing = ArrayDeque<ImOutboundRecord>(RING_CAPACITY)
    private var router: ImSessionRouter? = null

    /**
     * Channel of the most recent Remote IM conversation. Messages sent without
     * an explicit channel (e.g. `send_remote_im`) default here, so a task
     * started from Telegram never leaks its notifications into QQ.
     */
    @Volatile
    var activeChannelId: String? = null
        private set

    fun setActiveChannel(channelId: String) {
        activeChannelId = channelId
    }

    fun setRouter(router: ImSessionRouter) {
        this.router = router
    }

    suspend fun register(channel: ImChannel) = mutex.withLock {
        channel.setMessageHandler { msg -> router?.onInbound(channel, msg) }
        channels[channel.channelId] = channel
        Log.i(TAG, "Registered channel: ${channel.channelId}")
    }

    suspend fun unregister(channelId: String) = mutex.withLock {
        channels.remove(channelId)
    }

    /**
     * Stop and unregister a single channel without affecting other channels.
     *
     * @return true if a running channel was found and stopped.
     */
    suspend fun stopChannel(channelId: String): Boolean {
        val existing = mutex.withLock {
            channels.remove(channelId)
        } ?: return false
        return try {
            existing.stop()
            Log.i(TAG, "Stopped channel: $channelId")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to stop $channelId", e)
            true
        }
    }

    /**
     * Stop a single channel and replace it with a freshly created one, so it
     * re-reads config and reconnects without cycling the whole foreground
     * service (and the other IM channels with it).
     *
     * @return true when the new channel started successfully.
     */
    suspend fun restartChannel(channelId: String, factory: () -> ImChannel): Boolean {
        val fresh = mutex.withLock {
            channels.remove(channelId)?.let { existing ->
                try {
                    existing.stop()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to stop $channelId during restart", e)
                }
            }
            factory().also { channel ->
                channel.setMessageHandler { msg -> router?.onInbound(channel, msg) }
                channels[channelId] = channel
            }
        }

        // Evict stale pooled connections & refresh VPN proxy cache before starting fresh channel.
        ai.sillygirl.network.HttpClientProvider.resetConnections()

        return try {
            fresh.start()
            Log.i(TAG, "Restarted channel: $channelId")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restart $channelId", e)
            false
        }
    }

    suspend fun startAll() {
        channels.values.forEach { ch ->
            try {
                ch.start()
                Log.i(TAG, "Started channel: ${ch.channelId}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start ${ch.channelId}", e)
            }
        }
    }

    suspend fun stopAll() {
        channels.values.forEach { ch ->
            try {
                ch.stop()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop ${ch.channelId}", e)
            }
        }
    }

    /** Notify all running channels that the active network changed so they drop zombie sockets. */
    fun notifyNetworkChanged() {
        ai.sillygirl.network.HttpClientProvider.resetConnections()
        channels.values.forEach { ch ->
            try {
                ch.onNetworkChanged()
            } catch (e: Exception) {
                Log.w(TAG, "onNetworkChanged failed for ${ch.channelId}", e)
            }
        }
    }

    fun get(channelId: String): ImChannel? = channels[channelId]

    /**
     * Current connection state for a registered channel, or null when the
     * channel is not running (credentials missing or service stopped).
     */
    fun isConnected(channelId: String): Boolean? = channels[channelId]?.isConnected?.value

    /** Snapshot of every registered channel's connection state (debug/dumpsys). */
    fun connectionStates(): Map<String, Boolean> =
        channels.mapValues { (_, channel) -> channel.isConnected.value }

    suspend fun injectInbound(channelId: String, senderId: String, chatId: String, text: String) {
        val channel = channels[channelId] ?: run {
            Log.w(TAG, "injectInbound: channel $channelId not found")
            return
        }
        router?.onInbound(
            channel,
            ImInboundMessage(
                channel = channelId,
                chatId = chatId,
                senderId = senderId,
                text = text
            )
        )
    }

    fun recentOutbound(limit: Int = 32): List<ImOutboundRecord> = outboundRing.takeLast(limit)

    suspend fun sendText(
        channelId: String,
        chatId: String,
        text: String,
        priority: Boolean = false
    ) {
        val channel = channels[channelId] ?: throw IllegalStateException("Channel $channelId not found")
        channel.sendText(chatId, text, priority = priority)
        mutex.withLock {
            if (outboundRing.size >= RING_CAPACITY) outboundRing.removeFirst()
            outboundRing.addLast(
                ImOutboundRecord(
                    channel = channelId,
                    chatId = chatId,
                    kind = ImOutboundRecord.Kind.TEXT,
                    text = text
                )
            )
        }
    }

    suspend fun sendPhoto(
        channelId: String,
        chatId: String,
        bytes: ByteArray,
        caption: String?,
        priority: Boolean = false
    ) {
        val channel = channels[channelId] ?: throw IllegalStateException("Channel $channelId not found")
        channel.sendPhoto(chatId, bytes, caption, priority)
        mutex.withLock {
            if (outboundRing.size >= RING_CAPACITY) outboundRing.removeFirst()
            outboundRing.addLast(
                ImOutboundRecord(
                    channel = channelId,
                    chatId = chatId,
                    kind = ImOutboundRecord.Kind.PHOTO,
                    text = caption,
                    photoBytes = bytes.size
                )
            )
        }
    }

    suspend fun sendTyping(channelId: String, chatId: String) {
        val channel = channels[channelId] ?: return
        try {
            channel.sendTyping(chatId)
        } catch (e: Exception) {
            Log.w(TAG, "sendTyping failed for $channelId: ${e.message}")
        }
    }

    suspend fun replaceWithFake(channelId: String): FakeImChannel {
        val fake = FakeImChannel(channelId)
        register(fake)
        return fake
    }

    suspend fun restoreReal(channelId: String, real: ImChannel) {
        register(real)
    }
}
