package ai.sillygirl.ui

import android.content.Context
import android.content.res.ColorStateList
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import ai.sillygirl.R
import ai.sillygirl.db.ConversationEntity

/**
 * Shared presentation & filtering helpers for conversation origin tags
 * (Local, TG, QQ, Auto-Forward, plus optional Feishu / DingTalk / Scheduled).
 */
object ConversationSourceTag {

    /** Core filter tags always displayed in the conversation list filter bar. */
    private val CORE_FILTERS = listOf(
        null, // All
        ConversationEntity.SOURCE_LOCAL,
        ConversationEntity.SOURCE_TELEGRAM,
        ConversationEntity.SOURCE_QQ,
        ConversationEntity.SOURCE_NOTIFICATION,
        ConversationEntity.SOURCE_SCHEDULED,
    )

    /** Extra sources shown in the filter bar only when present in the conversation list. */
    private val OPTIONAL_FILTERS = listOf(
        ConversationEntity.SOURCE_FEISHU,
        ConversationEntity.SOURCE_DINGTALK,
    )

    fun badgeLabel(context: Context, source: String?): String = when (ConversationEntity.normalizeSource(source)) {
        ConversationEntity.SOURCE_TELEGRAM -> context.getString(R.string.conversation_source_telegram)
        ConversationEntity.SOURCE_QQ -> context.getString(R.string.conversation_source_qq)
        ConversationEntity.SOURCE_FEISHU -> context.getString(R.string.conversation_source_feishu)
        ConversationEntity.SOURCE_DINGTALK -> context.getString(R.string.conversation_source_dingtalk)
        ConversationEntity.SOURCE_NOTIFICATION -> context.getString(R.string.conversation_source_notification_short)
        ConversationEntity.SOURCE_SCHEDULED -> context.getString(R.string.conversation_source_scheduled_short)
        else -> context.getString(R.string.conversation_source_local)
    }

    fun filterLabel(context: Context, source: String?): String = when (source) {
        null -> context.getString(R.string.conversation_source_filter_all)
        ConversationEntity.SOURCE_TELEGRAM -> context.getString(R.string.conversation_source_telegram)
        ConversationEntity.SOURCE_QQ -> context.getString(R.string.conversation_source_qq)
        ConversationEntity.SOURCE_FEISHU -> context.getString(R.string.conversation_source_feishu)
        ConversationEntity.SOURCE_DINGTALK -> context.getString(R.string.conversation_source_dingtalk)
        ConversationEntity.SOURCE_NOTIFICATION -> context.getString(R.string.conversation_source_notification)
        ConversationEntity.SOURCE_SCHEDULED -> context.getString(R.string.conversation_source_scheduled)
        else -> context.getString(R.string.conversation_source_local)
    }

    @ColorRes
    fun accentColorRes(source: String?): Int = when (ConversationEntity.normalizeSource(source)) {
        ConversationEntity.SOURCE_TELEGRAM -> R.color.home_tint_cyan
        ConversationEntity.SOURCE_QQ -> R.color.home_tint_blue
        ConversationEntity.SOURCE_FEISHU -> R.color.home_tint_teal
        ConversationEntity.SOURCE_DINGTALK -> R.color.home_tint_indigo
        ConversationEntity.SOURCE_NOTIFICATION -> R.color.home_tint_orange
        ConversationEntity.SOURCE_SCHEDULED -> R.color.home_tint_purple
        else -> R.color.home_tint_gray
    }

    fun bindBadge(badgeView: TextView, source: String?) {
        val ctx = badgeView.context
        val normalized = ConversationEntity.normalizeSource(source)
        val accent = ContextCompat.getColor(ctx, accentColorRes(normalized))
        badgeView.text = badgeLabel(ctx, normalized)
        badgeView.setTextColor(accent)
        badgeView.setBackgroundResource(R.drawable.bg_memory_pill)
        badgeView.backgroundTintList = ColorStateList.valueOf(
            ColorUtils.setAlphaComponent(accent, 28)
        )
    }

    fun filterOptionsFor(conversations: List<ConversationEntity>, selectedSource: String?): List<String?> {
        val present = conversations.mapTo(HashSet()) { ConversationEntity.normalizeSource(it.source) }
        return buildList {
            addAll(CORE_FILTERS)
            OPTIONAL_FILTERS.forEach { extra ->
                if (extra in present || extra == selectedSource) {
                    add(extra)
                }
            }
        }
    }

    fun renderFilterPills(
        context: Context,
        container: LinearLayout,
        conversations: List<ConversationEntity>,
        selectedSource: String?,
        onSelect: (String?) -> Unit,
    ) {
        container.removeAllViews()
        val dp = context.resources.displayMetrics.density
        val options = filterOptionsFor(conversations, selectedSource)
        options.forEach { option ->
            val isSelected = option == selectedSource
            val pill = TextView(context).apply {
                text = filterLabel(context, option)
                textSize = 12f
                includeFontPadding = false
                setPadding(
                    (11 * dp).toInt(),
                    (5 * dp).toInt(),
                    (11 * dp).toInt(),
                    (5 * dp).toInt(),
                )
                setBackgroundResource(R.drawable.bg_memory_pill)
                if (isSelected) {
                    val activeBg = if (option == null) {
                        ContextCompat.getColor(context, R.color.home_primary)
                    } else {
                        ContextCompat.getColor(context, accentColorRes(option))
                    }
                    backgroundTintList = ColorStateList.valueOf(activeBg)
                    setTextColor(ContextCompat.getColor(context, R.color.home_on_primary))
                } else {
                    backgroundTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(context, R.color.home_surface_variant)
                    )
                    setTextColor(ContextCompat.getColor(context, R.color.home_on_surface_variant))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = (6 * dp).toInt()
                }
                setOnClickListener {
                    if (!isSelected) {
                        onSelect(option)
                    }
                }
            }
            container.addView(pill)
        }
    }
}
