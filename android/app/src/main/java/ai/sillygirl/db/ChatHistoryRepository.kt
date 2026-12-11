package ai.sillygirl.db

import android.content.Context
import ai.sillygirl.engine.metrics.ConversationMetrics
import ai.sillygirl.ui.MessageType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ChatHistoryRepository(context: Context) {
    private val appContext = context.applicationContext
    private val dao = AppDatabase.getInstance(context).chatDao()

    suspend fun startConversation(
        instruction: String,
        source: String = ConversationEntity.SOURCE_LOCAL,
    ): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        dao.insertConversation(
            ConversationEntity(
                title = instruction,
                status = "running",
                createdAt = now,
                updatedAt = now,
                source = ConversationEntity.normalizeSource(source),
            )
        )
    }

    suspend fun addMessage(
        conversationId: Long,
        type: MessageType,
        text: String,
        imagePath: String? = null,
        source: String = ConversationEntity.SOURCE_LOCAL,
    ) = withContext(Dispatchers.IO) {
        dao.insertMessage(
            ChatMessageEntity(
                conversationId = conversationId,
                type = type.name,
                text = text,
                timestamp = System.currentTimeMillis(),
                source = ConversationEntity.normalizeSource(source),
                imagePath = imagePath
            )
        )
    }

    suspend fun updateStatus(conversationId: Long, status: String) =
        withContext(Dispatchers.IO) {
            dao.updateStatus(conversationId, status, System.currentTimeMillis())
        }

    suspend fun setPinned(conversationId: Long, pinned: Boolean) =
        withContext(Dispatchers.IO) { dao.setPinned(conversationId, pinned) }

    suspend fun getAllConversations(): List<ConversationEntity> =
        withContext(Dispatchers.IO) { dao.getAllConversations() }

    suspend fun getRecentConversations(limit: Int = 3): List<ConversationEntity> =
        withContext(Dispatchers.IO) { dao.getRecentConversations(limit) }

    suspend fun conversationExists(conversationId: Long): Boolean =
        withContext(Dispatchers.IO) { dao.conversationExists(conversationId) }

    suspend fun getMessages(conversationId: Long): List<ChatMessageEntity> =
        withContext(Dispatchers.IO) { dao.getMessages(conversationId) }

    suspend fun getStepCount(conversationId: Long): Int =
        withContext(Dispatchers.IO) { dao.getStepCount(conversationId) }

    suspend fun deleteConversation(conversationId: Long) =
        withContext(Dispatchers.IO) {
            dao.deleteConversation(conversationId)
            ai.sillygirl.storage.ConversationMediaStore.deleteConversation(
                appContext, conversationId
            )
        }

    /** Clear every stored step screenshot, files and transcript rows together. */
    suspend fun clearStepScreenshots() = withContext(Dispatchers.IO) {
        ai.sillygirl.storage.ConversationMediaStore.clearAll(appContext)
        dao.deleteStepScreenshotMessages()
        dao.clearMessageImagePaths()
    }

    suspend fun saveMetrics(conversationId: Long, json: String) =
        withContext(Dispatchers.IO) { dao.updateMetrics(conversationId, json) }

    suspend fun getMetrics(conversationId: Long): ConversationMetrics? = withContext(Dispatchers.IO) {
        ConversationMetrics.fromJson(dao.getMetricsJson(conversationId))
    }

    suspend fun updateLastAgentStatus(conversationId: Long, text: String) =
        withContext(Dispatchers.IO) {
            dao.updateLastAgentStatus(conversationId, text, System.currentTimeMillis())
        }

    suspend fun appendInbound(
        conversationId: Long,
        text: String,
        source: String,
        remoteChatId: String
    ) = withContext(Dispatchers.IO) {
        dao.insertMessage(
            ChatMessageEntity(
                conversationId = conversationId,
                type = MessageType.USER_INPUT.name,
                text = text,
                timestamp = System.currentTimeMillis(),
                source = source,
                remoteChatId = remoteChatId
            )
        )
    }

    suspend fun updateLastAgentStatusToResult(conversationId: Long) =
        withContext(Dispatchers.IO) {
            dao.updateLastMessageType(
                conversationId,
                MessageType.AGENT_STATUS.name,
                MessageType.AGENT_RESULT.name,
                System.currentTimeMillis()
            )
        }

    suspend fun markStaleRunningAsStopped() = withContext(Dispatchers.IO) {
        dao.markStaleRunningAsStopped(System.currentTimeMillis())
    }
}
