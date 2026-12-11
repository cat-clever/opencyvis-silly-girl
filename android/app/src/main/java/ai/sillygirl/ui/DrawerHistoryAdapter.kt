package ai.sillygirl.ui

import android.content.Context
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import ai.sillygirl.R
import ai.sillygirl.db.ConversationEntity
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * History list shown inside the home drawer. Conversations are grouped by
 * day (Today / Yesterday / date) and can be filtered by title.
 */
class DrawerHistoryAdapter(
    private val context: Context,
    private val onClick: (ConversationEntity) -> Unit,
    private val onLongClick: (ConversationEntity) -> Unit,
    private val onSelectionChanged: (selectedCount: Int, totalVisibleCount: Int) -> Unit = { _, _ -> },
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ITEM = 1
    }

    private sealed class Row {
        data class Header(val label: String) : Row()
        data class Item(val conversation: ConversationEntity) : Row()
    }

    private var conversations: List<ConversationEntity> = emptyList()
    private var query: String = ""
    private var sourceFilter: String? = null
    private var rows: List<Row> = emptyList()
    private var selectionMode: Boolean = false
    private val selectedIds = LinkedHashSet<Long>()

    fun submitList(list: List<ConversationEntity>) {
        conversations = list
        val validIds = list.mapTo(HashSet()) { it.id }
        selectedIds.retainAll(validIds)
        rebuild()
    }

    fun isSelectionMode(): Boolean = selectionMode

    fun setSelectionMode(enabled: Boolean) {
        if (selectionMode == enabled && selectedIds.isEmpty()) return
        selectionMode = enabled
        selectedIds.clear()
        notifyDataSetChanged()
        notifySelectionChanged()
    }

    fun toggleSelectAll() {
        val visibleIds = visibleConversationIds()
        if (visibleIds.isEmpty()) return
        if (visibleIds.all { it in selectedIds }) {
            selectedIds.removeAll(visibleIds.toSet())
        } else {
            selectedIds.addAll(visibleIds)
        }
        notifyDataSetChanged()
        notifySelectionChanged()
    }

    fun getSelectedConversations(): List<ConversationEntity> =
        conversations.filter { it.id in selectedIds }

    fun getSelectedCount(): Int = selectedIds.size

    fun visibleConversationCount(): Int = rows.count { it is Row.Item }

    fun areAllVisibleSelected(): Boolean {
        val visibleIds = visibleConversationIds()
        return visibleIds.isNotEmpty() && visibleIds.all { it in selectedIds }
    }

    private fun visibleConversationIds(): List<Long> =
        rows.mapNotNull { (it as? Row.Item)?.conversation?.id }

    private fun toggleSelection(conversationId: Long) {
        if (!selectedIds.add(conversationId)) {
            selectedIds.remove(conversationId)
        }
        notifySelectionChanged()
    }

    private fun notifySelectionChanged() {
        onSelectionChanged(selectedIds.size, visibleConversationCount())
    }

    fun filter(text: String) {
        val next = text.trim()
        if (next == query) return
        query = next
        rebuild()
    }

    fun setSourceFilter(source: String?) {
        val next = source?.let { ConversationEntity.normalizeSource(it) }
        if (next == sourceFilter) return
        sourceFilter = next
        rebuild()
    }

    fun getSourceFilter(): String? = sourceFilter

    private fun rebuild() {
        val visible = conversations.filter { conv ->
            val matchesSource = sourceFilter == null ||
                ConversationEntity.normalizeSource(conv.source) == sourceFilter
            val matchesQuery = query.isEmpty() ||
                conv.title.contains(query, ignoreCase = true)
            matchesSource && matchesQuery
        }

        // Pinned conversations form their own group above the date groups.
        val pinned = visible.filter { it.pinned }.sortedByDescending { it.updatedAt }
        val rest = visible.filterNot { it.pinned }

        // Conversations arrive ordered by updatedAt DESC; LinkedHashMap keeps
        // the day groups in that same order.
        val grouped = LinkedHashMap<String, MutableList<ConversationEntity>>()
        rest.forEach { conversation ->
            grouped.getOrPut(dateLabel(conversation.updatedAt)) { mutableListOf() }
                .add(conversation)
        }

        rows = buildList {
            if (pinned.isNotEmpty()) {
                add(Row.Header(context.getString(R.string.conversation_pinned_section)))
                pinned.forEach { add(Row.Item(it)) }
            }
            grouped.forEach { (label, items) ->
                add(Row.Header(label))
                items.forEach { add(Row.Item(it)) }
            }
        }
        notifyDataSetChanged()
        if (selectionMode) {
            notifySelectionChanged()
        }
    }

    override fun getItemCount() = rows.size

    override fun getItemViewType(position: Int) = when (rows[position]) {
        is Row.Header -> TYPE_HEADER
        is Row.Item -> TYPE_ITEM
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderViewHolder(inflater.inflate(R.layout.item_drawer_history_header, parent, false))
        } else {
            ItemViewHolder(inflater.inflate(R.layout.item_drawer_history, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Header -> (holder as HeaderViewHolder).bind(row.label)
            is Row.Item -> (holder as ItemViewHolder).bind(row.conversation)
        }
    }

    private class HeaderViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val text: TextView = itemView.findViewById(R.id.text_drawer_header)
        fun bind(label: String) {
            text.text = label
        }
    }

    private inner class ItemViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val checkbox: CheckBox = itemView.findViewById(R.id.checkbox_drawer_select)
        private val sourceTag: TextView = itemView.findViewById(R.id.text_drawer_source_tag)
        private val title: TextView = itemView.findViewById(R.id.text_drawer_title)
        private val time: TextView = itemView.findViewById(R.id.text_drawer_time)
        private val pin: ImageView = itemView.findViewById(R.id.image_pin)

        fun bind(conversation: ConversationEntity) {
            ConversationSourceTag.bindBadge(sourceTag, conversation.source)
            title.text = conversation.title
            pin.visibility = if (conversation.pinned) View.VISIBLE else View.GONE
            time.text = DateUtils.getRelativeTimeSpanString(
                conversation.updatedAt,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS
            )
            checkbox.visibility = if (selectionMode) View.VISIBLE else View.GONE
            checkbox.isChecked = conversation.id in selectedIds
            itemView.setOnClickListener {
                if (selectionMode) {
                    toggleSelection(conversation.id)
                    checkbox.isChecked = conversation.id in selectedIds
                } else {
                    onClick(conversation)
                }
            }
            itemView.setOnLongClickListener {
                if (selectionMode) {
                    toggleSelection(conversation.id)
                    checkbox.isChecked = conversation.id in selectedIds
                } else {
                    onLongClick(conversation)
                }
                true
            }
        }
    }

    private fun dateLabel(timestamp: Long): String {
        val date = Calendar.getInstance().apply { timeInMillis = timestamp }
        val today = Calendar.getInstance()
        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }

        return when {
            isSameDay(date, today) -> context.getString(R.string.drawer_history_today)
            isSameDay(date, yesterday) -> context.getString(R.string.drawer_history_yesterday)
            else -> SimpleDateFormat(
                context.getString(R.string.drawer_history_date_format),
                Locale.getDefault()
            ).format(date.time)
        }
    }

    private fun isSameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
}
