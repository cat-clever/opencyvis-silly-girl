package ai.sillygirl.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val status: String,   // "running", "completed", "failed", "stopped"
    val createdAt: Long,
    val updatedAt: Long,
    /** Pinned conversations sort above the date groups in the history list. */
    @ColumnInfo(defaultValue = "0")
    val pinned: Boolean = false,
    /** Token/timing accounting as JSON, written by the context inspector. */
    val metricsJson: String? = null,
    /** Origin of this conversation: local, telegram, qq, feishu, dingtalk, notification, scheduled. */
    @ColumnInfo(defaultValue = "local")
    val source: String = SOURCE_LOCAL
) {
    companion object {
        const val SOURCE_LOCAL = "local"
        const val SOURCE_TELEGRAM = "telegram"
        const val SOURCE_QQ = "qq"
        const val SOURCE_FEISHU = "feishu"
        const val SOURCE_DINGTALK = "dingtalk"
        const val SOURCE_NOTIFICATION = "notification"
        const val SOURCE_SCHEDULED = "scheduled"

        fun normalizeSource(raw: String?): String = when (raw?.trim()?.lowercase()) {
            "telegram", "tg" -> SOURCE_TELEGRAM
            "qq" -> SOURCE_QQ
            "feishu", "lark" -> SOURCE_FEISHU
            "dingtalk" -> SOURCE_DINGTALK
            "notification", "notify", "forward" -> SOURCE_NOTIFICATION
            "scheduled", "schedule" -> SOURCE_SCHEDULED
            else -> SOURCE_LOCAL
        }
    }
}
