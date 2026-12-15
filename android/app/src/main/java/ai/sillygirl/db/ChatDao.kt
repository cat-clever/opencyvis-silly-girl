package ai.sillygirl.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update

@Dao
interface ChatDao {
    @Query("SELECT * FROM conversations ORDER BY pinned DESC, updatedAt DESC")
    fun getAllConversations(): List<ConversationEntity>

    @Query("SELECT * FROM conversations ORDER BY pinned DESC, updatedAt DESC LIMIT :limit")
    fun getRecentConversations(limit: Int): List<ConversationEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM conversations WHERE id = :convId)")
    fun conversationExists(convId: Long): Boolean

    @Query("SELECT * FROM chat_messages WHERE conversationId = :convId ORDER BY timestamp ASC")
    fun getMessages(convId: Long): List<ChatMessageEntity>

    @Query("SELECT COUNT(*) FROM chat_messages WHERE conversationId = :convId AND type = 'AGENT_STATUS'")
    fun getStepCount(convId: Long): Int

    @Insert
    fun insertConversation(conv: ConversationEntity): Long

    @Update
    fun updateConversation(conv: ConversationEntity)

    @Insert
    fun insertMessage(msg: ChatMessageEntity)

    @Insert
    fun insertMessages(messages: List<ChatMessageEntity>)

    @Query("DELETE FROM chat_messages WHERE conversationId = :convId")
    fun deleteMessagesForConversation(convId: Long)

    @Query("UPDATE conversations SET status = :status, updatedAt = :updatedAt WHERE id = :convId")
    fun updateStatus(convId: Long, status: String, updatedAt: Long)

    /** Pin/unpin without touching [updatedAt] so the conversation stays in its date group. */
    @Query("UPDATE conversations SET pinned = :pinned WHERE id = :convId")
    fun setPinned(convId: Long, pinned: Boolean)

    @Query("UPDATE conversations SET metricsJson = :json WHERE id = :convId")
    fun updateMetrics(convId: Long, json: String?)

    @Query("SELECT metricsJson FROM conversations WHERE id = :convId")
    fun getMetricsJson(convId: Long): String?

    @Query("DELETE FROM conversations WHERE id = :convId")
    fun deleteConversation(convId: Long)

    /** Drop transcript rows that only exist to show a step screenshot. */
    @Query("DELETE FROM chat_messages WHERE type = 'AGENT_SCREENSHOT'")
    fun deleteStepScreenshotMessages()

    @Query("UPDATE chat_messages SET imagePath = NULL WHERE imagePath IS NOT NULL")
    fun clearMessageImagePaths()

    @Query("""
        UPDATE chat_messages SET text = :text, timestamp = :updatedAt
        WHERE id = (
            SELECT id FROM chat_messages
            WHERE conversationId = :convId AND type = 'AGENT_STATUS'
            ORDER BY timestamp DESC LIMIT 1
        )
    """)
    fun updateLastAgentStatus(convId: Long, text: String, updatedAt: Long)

    @Query("""
        UPDATE chat_messages SET type = :newType, timestamp = :updatedAt
        WHERE id = (
            SELECT id FROM chat_messages
            WHERE conversationId = :convId AND type = :oldType
            ORDER BY timestamp DESC LIMIT 1
        )
    """)
    fun updateLastMessageType(convId: Long, oldType: String, newType: String, updatedAt: Long)

    @Query("UPDATE conversations SET status = 'stopped', updatedAt = :updatedAt WHERE status = 'running'")
    fun markStaleRunningAsStopped(updatedAt: Long)
}
