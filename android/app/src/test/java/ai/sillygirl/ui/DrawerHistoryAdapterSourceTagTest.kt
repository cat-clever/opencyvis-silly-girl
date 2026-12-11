package ai.sillygirl.ui

import android.content.Context
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import ai.sillygirl.R
import ai.sillygirl.db.ConversationEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DrawerHistoryAdapterSourceTagTest {

    private val context: Context = ContextThemeWrapper(
        ApplicationProvider.getApplicationContext(),
        R.style.Theme_SillyGirl,
    )

    private fun conversation(
        id: Long,
        title: String,
        source: String,
        updatedAt: Long = System.currentTimeMillis(),
    ) = ConversationEntity(
        id = id,
        title = title,
        status = "completed",
        createdAt = updatedAt,
        updatedAt = updatedAt,
        source = source,
    )

    @Test
    fun `drawer rows display distinct source tag badges`() {
        val now = System.currentTimeMillis()
        val adapter = DrawerHistoryAdapter(context, {}, {})
        adapter.submitList(
            listOf(
                conversation(1, "local chat", ConversationEntity.SOURCE_LOCAL, now),
                conversation(2, "tg chat", ConversationEntity.SOURCE_TELEGRAM, now - 1_000),
                conversation(3, "qq chat", ConversationEntity.SOURCE_QQ, now - 2_000),
                conversation(4, "[Notification Event] msg", ConversationEntity.SOURCE_NOTIFICATION, now - 3_000),
                conversation(5, "scheduled job", ConversationEntity.SOURCE_SCHEDULED, now - 4_000),
            )
        )

        // 1 Today header + 5 items
        assertEquals(6, adapter.itemCount)

        val parent = FrameLayout(context)
        val badges = (1..5).map { pos ->
            val holder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(pos))
            adapter.onBindViewHolder(holder, pos)
            holder.itemView.findViewById<TextView>(R.id.text_drawer_source_tag).text.toString()
        }

        assertEquals(
            listOf(
                context.getString(R.string.conversation_source_local),
                context.getString(R.string.conversation_source_telegram),
                context.getString(R.string.conversation_source_qq),
                context.getString(R.string.conversation_source_notification_short),
                context.getString(R.string.conversation_source_scheduled_short),
            ),
            badges
        )
    }

    @Test
    fun `source filter narrows drawer rows and composes with search query`() {
        val now = System.currentTimeMillis()
        val adapter = DrawerHistoryAdapter(context, {}, {})
        adapter.submitList(
            listOf(
                conversation(1, "weather local", ConversationEntity.SOURCE_LOCAL, now),
                conversation(2, "weather tg", ConversationEntity.SOURCE_TELEGRAM, now - 1_000),
                conversation(3, "coffee tg", ConversationEntity.SOURCE_TELEGRAM, now - 2_000),
                conversation(4, "weather qq", ConversationEntity.SOURCE_QQ, now - 3_000),
                conversation(5, "weather notify", ConversationEntity.SOURCE_NOTIFICATION, now - 4_000),
            )
        )

        adapter.setSourceFilter(ConversationEntity.SOURCE_TELEGRAM)
        assertEquals(2, adapter.visibleConversationCount())

        adapter.filter("weather")
        assertEquals(1, adapter.visibleConversationCount())

        adapter.setSourceFilter(ConversationEntity.SOURCE_NOTIFICATION)
        assertEquals(1, adapter.visibleConversationCount())

        adapter.setSourceFilter(null)
        assertEquals(4, adapter.visibleConversationCount())
    }

    @Test
    fun `conversation history adapter renders badge and filters by source`() {
        val now = System.currentTimeMillis()
        val adapter = ConversationHistoryAdapter(context, {}, {})
        adapter.submitList(
            listOf(
                conversation(1, "local task", ConversationEntity.SOURCE_LOCAL, now),
                conversation(2, "qq task", ConversationEntity.SOURCE_QQ, now - 1_000),
            )
        )

        adapter.setSourceFilter(ConversationEntity.SOURCE_QQ)
        // 1 date header + 1 item
        assertEquals(2, adapter.itemCount)

        val parent = FrameLayout(context)
        val holder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(1))
        adapter.onBindViewHolder(holder, 1)
        assertEquals(
            context.getString(R.string.conversation_source_qq),
            holder.itemView.findViewById<TextView>(R.id.text_source_tag).text.toString()
        )
    }

    @Test
    fun `filterOptionsFor always includes core tags and conditionally includes optional sources`() {
        val coreOnly = ConversationSourceTag.filterOptionsFor(emptyList(), null)
        assertEquals(
            listOf(
                null,
                ConversationEntity.SOURCE_LOCAL,
                ConversationEntity.SOURCE_TELEGRAM,
                ConversationEntity.SOURCE_QQ,
                ConversationEntity.SOURCE_NOTIFICATION,
                ConversationEntity.SOURCE_SCHEDULED,
            ),
            coreOnly
        )

        val withFeishu = ConversationSourceTag.filterOptionsFor(
            listOf(conversation(1, "feishu task", ConversationEntity.SOURCE_FEISHU)),
            null
        )
        assertEquals(
            listOf(
                null,
                ConversationEntity.SOURCE_LOCAL,
                ConversationEntity.SOURCE_TELEGRAM,
                ConversationEntity.SOURCE_QQ,
                ConversationEntity.SOURCE_NOTIFICATION,
                ConversationEntity.SOURCE_SCHEDULED,
                ConversationEntity.SOURCE_FEISHU,
            ),
            withFeishu
        )
    }
}
