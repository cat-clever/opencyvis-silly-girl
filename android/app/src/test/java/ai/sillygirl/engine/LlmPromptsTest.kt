package ai.sillygirl.engine

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class LlmPromptsTest {

    @Test
    fun `systemPrompt returns non-empty string`() {
        val prompt = LlmPrompts.systemPrompt()
        assertTrue(prompt.isNotBlank())
        assertTrue(prompt.contains("phone_action") || prompt.contains("tap") || prompt.contains("open_app"))
    }

    @Test
    fun `toolDescription returns non-empty string`() {
        val desc = LlmPrompts.toolDescription()
        assertTrue(desc.isNotBlank())
    }

    @Test
    fun `paramDescription returns value for all known keys`() {
        val keys = listOf(
            "thought", "action_type", "x", "y", "app_name", "direction",
            "key", "text", "reason", "question", "handoff_reason",
            "note", "memory_key", "memory_value", "memory_category", "completed",
            "browser_action", "url", "selector", "coordinate_x", "coordinate_y",
            "amount", "script", "user_agent", "full_page"
        )
        for (key in keys) {
            val desc = LlmPrompts.paramDescription(key)
            assertTrue("paramDescription('$key') should not be empty", desc.isNotBlank())
            assertNotEquals("paramDescription('$key') should not return raw key", key, desc)
        }
    }

    @Test
    fun `guardFeedback returns value for all known keys`() {
        val keys = listOf(
            "repeated_type_text", "repeated_submit", "repeated_tap",
            "escalation_high", "escalation_low"
        )
        for (key in keys) {
            val fb = LlmPrompts.guardFeedback(key)
            assertTrue("guardFeedback('$key') should not be empty", fb.isNotBlank())
        }
    }

    @Test
    fun `agentFeedback returns value for all known keys`() {
        val keys = listOf(
            "vd_blank_hint", "handoff_default_reason", "handoff_completed",
            "action_failed", "completed_side_effect", "max_steps_reached",
            "user_answer_prefix", "system_feedback_prefix",
            "ui_elements_header", "user_supplement_header",
            "global_memory_header", "notes_header"
        )
        for (key in keys) {
            val fb = LlmPrompts.agentFeedback(key)
            assertTrue("agentFeedback('$key') should not be empty", fb.isNotBlank())
        }
    }

    @Test
    fun `locale switch produces different system prompts`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val enPrompt = LlmPrompts.systemPrompt()

            Locale.setDefault(Locale.CHINESE)
            val zhPrompt = LlmPrompts.systemPrompt()

            assertNotEquals("EN and ZH system prompts should differ", enPrompt, zhPrompt)
            assertTrue("EN prompt should contain English text", enPrompt.contains("Android phone control assistant"))
            assertTrue("ZH prompt should contain Chinese text", zhPrompt.contains("手机操控助手"))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `memory extraction prompt prioritizes user-confirmed facts and forbids secrets`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val enPrompt = LlmPrompts.memoryExtractionSystemPrompt()
            assertTrue(enPrompt.contains("user explicitly stated, confirmed, or endorsed"))
            assertTrue(enPrompt.contains("Passwords"))
            assertTrue(enPrompt.contains("JSON array"))
            assertTrue(enPrompt.contains("installed skills"))
            assertTrue(enPrompt.contains("default to []"))
            assertFalse(enPrompt.contains("workflow|other"))

            Locale.setDefault(Locale.CHINESE)
            val zhPrompt = LlmPrompts.memoryExtractionSystemPrompt()
            assertTrue(zhPrompt.contains("用户明确说出、确认或认可"))
            assertTrue(zhPrompt.contains("密码"))
            assertTrue(zhPrompt.contains("JSON 数组"))
            assertTrue(zhPrompt.contains("已有技能"))
            assertTrue(zhPrompt.contains("默认输出 []"))
            assertFalse(zhPrompt.contains("workflow|other"))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `globalMemoryPrompt formats memories and systemPrompt instructs following them`() {
        val originalLocale = Locale.getDefault()
        try {
            assertEquals("", LlmPrompts.globalMemoryPrompt(emptyList()))
            val memories = listOf(
                ai.sillygirl.db.GlobalMemoryEntity(
                    id = 1L,
                    key = "点咖啡方式",
                    value = "始终使用瑞幸小程序下单，选择少冰美式",
                    category = "workflow",
                    source = ai.sillygirl.db.GlobalMemoryEntity.SOURCE_USER,
                    createdAt = 1L,
                    updatedAt = 1L,
                )
            )
            Locale.setDefault(Locale.ENGLISH)
            val enBlock = LlmPrompts.globalMemoryPrompt(memories)
            assertTrue(enBlock.contains("<global_memory>"))
            assertTrue(enBlock.contains("[workflow] 点咖啡方式: 始终使用瑞幸小程序下单，选择少冰美式"))
            assertTrue(LlmPrompts.systemPrompt().contains("Always check <global_memory>"))

            Locale.setDefault(Locale.CHINESE)
            val zhBlock = LlmPrompts.globalMemoryPrompt(memories)
            assertTrue(zhBlock.contains("<global_memory>"))
            assertTrue(zhBlock.contains("优先按这些记忆执行"))
            assertTrue(LlmPrompts.systemPrompt().contains("任务开始时务必先检查 <global_memory>"))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `memory extraction user prompt embeds transcript and known keys`() {
        val prompt = LlmPrompts.memoryExtractionUserPrompt(
            transcript = "User: 我住在杭州",
            knownKeys = listOf("默认城市"),
        )
        assertTrue(prompt.contains("User: 我住在杭州"))
        assertTrue(prompt.contains("- 默认城市"))
    }

    @Test
    fun `memory extraction user prompt embeds known memories with values`() {
        val prompt = LlmPrompts.memoryExtractionUserPrompt(
            transcript = "User: 帮我查天气",
            knownKeys = listOf("默认城市"),
            knownMemories = listOf(
                LlmPrompts.MemorySummary(
                    key = "默认城市",
                    value = "用户住在杭州",
                    category = "profile",
                )
            ),
        )
        assertTrue(prompt.contains("- [profile] 默认城市: 用户住在杭州"))
    }

    @Test
    fun `memory extraction user prompt embeds known skills without duplicating`() {
        val originalLocale = Locale.getDefault()
        try {
            val skills = listOf(
                LlmPrompts.SkillSummary(
                    name = "点咖啡",
                    description = "使用瑞幸小程序下单",
                    bodyExcerpt = "始终选择少冰美式",
                )
            )
            Locale.setDefault(Locale.CHINESE)
            val zhPrompt = LlmPrompts.memoryExtractionUserPrompt(
                transcript = "User: 帮我点一杯咖啡",
                knownKeys = emptyList(),
                knownSkills = skills,
            )
            assertTrue(zhPrompt.contains("已有技能"))
            assertTrue(zhPrompt.contains("- 点咖啡：使用瑞幸小程序下单"))
            assertTrue(zhPrompt.contains("内容摘要：始终选择少冰美式"))

            Locale.setDefault(Locale.ENGLISH)
            val enPrompt = LlmPrompts.memoryExtractionUserPrompt(
                transcript = "User: Order a coffee",
                knownKeys = emptyList(),
                knownSkills = skills,
            )
            assertTrue(enPrompt.contains("Installed skills"))
            assertTrue(enPrompt.contains("- 点咖啡: 使用瑞幸小程序下单"))
            assertTrue(enPrompt.contains("Summary: 始终选择少冰美式"))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `locale switch produces different tool descriptions`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val enDesc = LlmPrompts.toolDescription()

            Locale.setDefault(Locale.CHINESE)
            val zhDesc = LlmPrompts.toolDescription()

            assertNotEquals("EN and ZH tool descriptions should differ", enDesc, zhDesc)
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `locale switch produces different guard feedback`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val enFb = LlmPrompts.guardFeedback("repeated_type_text")

            Locale.setDefault(Locale.CHINESE)
            val zhFb = LlmPrompts.guardFeedback("repeated_type_text")

            assertNotEquals("EN and ZH guard feedback should differ", enFb, zhFb)
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `unknown key returns key itself as fallback`() {
        assertEquals("nonexistent_key", LlmPrompts.paramDescription("nonexistent_key"))
        assertEquals("nonexistent_key", LlmPrompts.guardFeedback("nonexistent_key"))
        assertEquals("nonexistent_key", LlmPrompts.agentFeedback("nonexistent_key"))
    }

    @Test
    fun `agentFeedback format strings have correct placeholders`() {
        val handoff = LlmPrompts.agentFeedback("handoff_completed")
        assertTrue("handoff_completed should have %s placeholder", handoff.contains("%s"))

        val actionFailed = LlmPrompts.agentFeedback("action_failed")
        assertTrue("action_failed should have %s placeholder", actionFailed.contains("%s"))

        val maxSteps = LlmPrompts.agentFeedback("max_steps_reached")
        assertTrue("max_steps_reached should have %d placeholder", maxSteps.contains("%d"))

        val sideEffect = LlmPrompts.agentFeedback("completed_side_effect")
        assertTrue("completed_side_effect should have %s placeholder", sideEffect.contains("%s"))
    }

    @Test
    fun `escalation feedback mentions ask_user in both locales`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            assertTrue(LlmPrompts.guardFeedback("escalation_low").contains("ask_user"))
            assertTrue(LlmPrompts.guardFeedback("escalation_high").contains("ask_user"))

            Locale.setDefault(Locale.CHINESE)
            assertTrue(LlmPrompts.guardFeedback("escalation_low").contains("ask_user"))
            assertTrue(LlmPrompts.guardFeedback("escalation_high").contains("ask_user"))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `systemPrompt injects virtual display resolution in both locales`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            val enPrompt = LlmPrompts.systemPrompt(720, 1280)
            assertTrue(enPrompt.contains("virtual display pixels"))
            assertTrue(enPrompt.contains("720x1280 px"))
            assertTrue(LlmPrompts.paramDescription("x").contains("virtual display pixels"))

            Locale.setDefault(Locale.CHINESE)
            val zhPrompt = LlmPrompts.systemPrompt(720, 1280)
            assertTrue(zhPrompt.contains("虚拟桌面像素"))
            assertTrue(zhPrompt.contains("720×1280 像素"))
            assertTrue(LlmPrompts.paramDescription("x").contains("虚拟桌面像素"))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }
}
