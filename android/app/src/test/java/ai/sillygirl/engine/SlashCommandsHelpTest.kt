package ai.sillygirl.engine

import org.junit.Assert.assertTrue
import org.junit.Test

class SlashCommandsHelpTest {

    @Test
    fun `formatHelp includes built-in and skill commands`() {
        val text = SlashCommands.formatHelp(
            builtInTitle = "内置命令",
            builtInCommands = listOf(
                SlashCommands.HelpEntry("/help", "查看命令"),
                SlashCommands.HelpEntry("/acp <prompt>", "直连 ACP"),
            ),
            skillsTitle = "技能命令",
            skillCommands = listOf(
                SlashCommands.HelpEntry("/weather", "天气查询"),
                SlashCommands.HelpEntry("/translate", "翻译文本"),
            ),
            noSkillsText = "暂无已启用的技能。",
        )

        assertTrue(text.contains("### 内置命令"))
        assertTrue(text.contains("- `/help` — 查看命令"))
        assertTrue(text.contains("- `/acp <prompt>` — 直连 ACP"))
        assertTrue(text.contains("### 技能命令"))
        assertTrue(text.contains("- `/weather` — 天气查询"))
        assertTrue(text.contains("- `/translate` — 翻译文本"))
    }

    @Test
    fun `formatHelp shows fallback text when no skills are enabled`() {
        val text = SlashCommands.formatHelp(
            builtInTitle = "Built-in Commands",
            builtInCommands = listOf(SlashCommands.HelpEntry("/help", "Show help")),
            skillsTitle = "Skill Commands",
            skillCommands = emptyList(),
            noSkillsText = "No skills enabled.",
        )

        assertTrue(text.contains("### Skill Commands\nNo skills enabled."))
    }

    @Test
    fun `slashHelpPrompt wraps original help text for system prompt`() {
        val raw = "### 内置命令\n- `/help` — 查看命令"
        val block = LlmPrompts.slashHelpPrompt(raw)
        assertTrue(block.startsWith("<slash_commands_help>"))
        assertTrue(block.contains(raw))
        assertTrue(block.endsWith("</slash_commands_help>"))
        assertTrue(LlmPrompts.slashHelpPrompt("   ").isEmpty())
    }
}
