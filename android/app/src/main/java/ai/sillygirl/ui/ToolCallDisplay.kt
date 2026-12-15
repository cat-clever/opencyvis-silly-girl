package ai.sillygirl.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import ai.sillygirl.R
import ai.sillygirl.engine.StepResult
import org.json.JSONObject
import java.util.Locale

/**
 * Persisted description of a single tool call.
 *
 * The chat database has a single `text` column for every message type, so a
 * tool call is stored as a small JSON object and decoded at render time. This
 * keeps the row language-independent (titles are resolved from resources when
 * the row is bound) and avoids a Room migration just to add columns.
 */
data class ToolCallPayload(
    val actionType: String,
    val detail: String,
    val success: Boolean,
    val durationMs: Long
) {
    companion object {
        fun from(result: StepResult) = ToolCallPayload(
            actionType = result.actionType,
            detail = result.detail,
            success = result.success,
            durationMs = result.durationMs
        )

        fun encode(result: StepResult): String = encode(
            result.actionType, result.detail, result.success, result.durationMs
        )

        fun encode(
            actionType: String,
            detail: String,
            success: Boolean,
            durationMs: Long
        ): String = JSONObject().apply {
            put("action", actionType)
            put("detail", detail)
            put("success", success)
            put("ms", durationMs)
        }.toString()

        fun decode(text: String): ToolCallPayload? = runCatching {
            val json = JSONObject(text)
            ToolCallPayload(
                actionType = json.optString("action"),
                detail = json.optString("detail"),
                success = json.optBoolean("success", true),
                durationMs = json.optLong("ms", 0L)
            )
        }.getOrNull()
    }
}

/** Presentation helpers for [ToolCallPayload] rows in the transcript. */
object ToolCallUi {

    @StringRes
    fun titleRes(actionType: String): Int = when (actionType) {
        "tap" -> R.string.tool_tap
        "long_press" -> R.string.tool_long_press
        "open_app" -> R.string.tool_open_app
        "swipe" -> R.string.tool_swipe
        "key_event" -> R.string.tool_key_event
        "type_text" -> R.string.tool_type_text
        "wait" -> R.string.tool_wait
        "list_apps" -> R.string.tool_list_apps
        "shell" -> R.string.tool_shell
        "load_skill" -> R.string.tool_load_skill
        "browser_use" -> R.string.tool_browser
        "delegate" -> R.string.tool_delegate
        "acp" -> R.string.tool_acp
        "note" -> R.string.tool_note
        "remember" -> R.string.tool_remember
        "memory" -> R.string.tool_memory
        "save_routine" -> R.string.tool_save_routine
        "ask_user" -> R.string.tool_ask_user
        "handoff_user" -> R.string.tool_handoff
        "parallel_tools" -> R.string.tool_parallel
        "web_remote" -> R.string.tool_web_remote
        "proxy" -> R.string.tool_proxy
        else -> R.string.tool_generic
    }

    @DrawableRes
    fun iconRes(actionType: String): Int = when (actionType) {
        "shell" -> R.drawable.ic_home_terminal
        "acp" -> R.drawable.ic_settings_code
        "browser_use" -> R.drawable.ic_globe
        "web_remote" -> R.drawable.ic_settings_link
        "proxy" -> R.drawable.ic_settings_shield
        "load_skill", "save_routine" -> R.drawable.ic_home_skills
        "remember", "memory", "note" -> R.drawable.ic_home_memory
        "open_app", "list_apps" -> R.drawable.ic_tool_apps
        "tap", "long_press", "swipe", "key_event", "type_text", "wait" ->
            R.drawable.ic_tool_touch
        "delegate", "ask_user", "handoff_user", "parallel_tools" ->
            R.drawable.ic_settings_person
        else -> R.drawable.ic_settings_tune
    }

    /** Drop implementation noise so the row reads as a one-line action summary. */
    fun detail(payload: ToolCallPayload): String {
        val firstLine = payload.detail.lineSequence()
            .firstOrNull()
            .orEmpty()
            .trim()
        val cleaned = when (payload.actionType) {
            "shell" -> firstLine.removePrefix("Shell:").trim()
            "type_text" -> firstLine.removePrefix("Typed:").trim()
            "open_app" -> firstLine
                .removePrefix("Opened ")
                .replace(DISPLAY_SUFFIX, "")
                .replace(PACKAGE_SUFFIX, "")
                .trim()
            "tap", "long_press" -> {
                val coords = COORDINATES.find(firstLine)
                if (coords != null) "(${coords.groupValues[1]}, ${coords.groupValues[2]})"
                else firstLine
            }
            else -> firstLine
        }
        return cleaned.take(MAX_DETAIL_CHARS)
    }

    fun duration(milliseconds: Long): String {
        val seconds = milliseconds.coerceAtLeast(0L) / 1000.0
        return when {
            seconds < 1.0 -> String.format(Locale.US, "%.1fs", seconds)
            seconds < 60.0 -> String.format(Locale.US, "%.0fs", seconds)
            else -> {
                val minutes = (seconds / 60).toInt()
                val rest = (seconds % 60).toInt()
                "${minutes}m ${rest}s"
            }
        }
    }

    private val COORDINATES = Regex("\\((\\d+),\\s*(\\d+)\\)")
    private val DISPLAY_SUFFIX = Regex("\\s+on display \\d+")
    private val PACKAGE_SUFFIX = Regex("\\s*\\([^)]+\\)")
    private const val MAX_DETAIL_CHARS = 140
}
