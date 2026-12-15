package ai.sillygirl.engine

import ai.sillygirl.db.ChatMessageEntity
import ai.sillygirl.ui.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoMemoryExtractorTest {

    private fun message(
        type: MessageType,
        text: String,
        id: Long = 0,
    ) = ChatMessageEntity(
        id = id,
        conversationId = 1L,
        type = type.name,
        text = text,
        timestamp = id,
    )

    // ── parseCandidates ─────────────────────────────────────────────────────

    @Test
    fun `parses a plain JSON array`() {
        val raw = """
            [
              {"key":"默认城市","value":"用户住在杭州","category":"profile"},
              {"key":"点餐偏好","value":"用户喜欢用美团点外卖","category":"preference"}
            ]
        """.trimIndent()

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(2, result.size)
        assertEquals("默认城市", result[0].key)
        assertEquals("用户住在杭州", result[0].value)
        assertEquals("profile", result[0].category)
        assertEquals("点餐偏好", result[1].key)
    }

    @Test
    fun `tolerates markdown fences and surrounding prose`() {
        val raw = """
            Here are the memories:
            ```json
            [{"key":"语言","value":"用户偏好中文交流","category":"preference"}]
            ```
            Done.
        """.trimIndent()

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(1, result.size)
        assertEquals("语言", result[0].key)
    }

    @Test
    fun `accepts an object wrapper`() {
        val raw = """{"memories":[{"key":"工作流","value":"每周一查看天气","category":"workflow"}]}"""

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(1, result.size)
        assertEquals("每周一查看天气", result[0].value)
    }

    @Test
    fun `accepts a single memory object`() {
        val raw = """{"key":"默认城市","value":"杭州","category":"profile"}"""

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(1, result.size)
        assertEquals("杭州", result[0].value)
    }

    @Test
    fun `accepts alternate field names`() {
        val raw = """[{"memory_key":"常用应用","memory_value":"美团","memory_category":"preference"}]"""

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(1, result.size)
        assertEquals("常用应用", result[0].key)
        assertEquals("美团", result[0].value)
    }

    @Test
    fun `rejects credentials and secrets`() {
        val raw = """
            [
              {"key":"登录密码","value":"密码: hunter2"},
              {"key":"API key","value":"sk-abcdefghijklmnopqrstuvwxyz"},
              {"key":"默认城市","value":"杭州"}
            ]
        """.trimIndent()

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(1, result.size)
        assertEquals("默认城市", result[0].key)
    }

    @Test
    fun `detects sensitive strings directly`() {
        assertTrue(AutoMemoryExtractor.isSensitive("支付密码：123456"))
        assertTrue(AutoMemoryExtractor.isSensitive("api_key=sk-abcdefghijklmnopqrstuvwxyz"))
        assertFalse(AutoMemoryExtractor.isSensitive("用户喜欢用密码管理器"))
        assertFalse(AutoMemoryExtractor.isSensitive("用户住在杭州"))
    }

    @Test
    fun `deduplicates identical keys and values and caps the result`() {
        val raw = (1..10).joinToString(prefix = "[", postfix = "]") { i ->
            if (i == 1) {
                """{"key":"默认城市","value":"杭州"}"""
            } else {
                """{"key":"key$i","value":"value$i"}"""
            }
        } + ""

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(AutoMemoryExtractor.MAX_CANDIDATES, result.size)
    }

    @Test
    fun `duplicate key keeps only the first occurrence`() {
        val raw = """
            [
              {"key":"默认城市","value":"杭州"},
              {"key":"默认城市","value":"上海"},
              {"key":"另一个","value":"杭州"}
            ]
        """.trimIndent()

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(1, result.size)
        assertEquals("杭州", result[0].value)
    }

    @Test
    fun `returns empty list for invalid JSON`() {
        assertTrue(AutoMemoryExtractor.parseCandidates("not json at all").isEmpty())
        assertTrue(AutoMemoryExtractor.parseCandidates("").isEmpty())
        assertTrue(AutoMemoryExtractor.parseCandidates("[]").isEmpty())
    }

    @Test
    fun `skips entries with blank or tiny fields`() {
        val raw = """
            [
              {"key":"","value":"杭州"},
              {"key":"a","value":"x"},
              {"key":"正常","value":"有效的内容"}
            ]
        """.trimIndent()

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(1, result.size)
    }

    // ── buildTranscript ─────────────────────────────────────────────────────

    @Test
    fun `keeps user turns, questions and results but drops agent noise`() {
        val messages = listOf(
            message(MessageType.USER_INPUT, "帮我查一下明天杭州的天气", 1),
            message(MessageType.AGENT_STATUS, "正在打开天气应用", 2),
            message(MessageType.AGENT_QUESTION, "你要看哪个应用？", 3),
            message(MessageType.USER_ANSWER, "天气，记住以后都用这个应用", 4),
            message(MessageType.USER_SUPPLEMENT, "我喜欢摄氏度", 5),
            message(MessageType.AGENT_DEBUG, "debug payload", 6),
            message(MessageType.AGENT_RESULT, "明天杭州 22°C", 7),
        )

        val transcript = AutoMemoryExtractor.buildTranscript(messages)

        assertTrue(transcript.contains("User: 帮我查一下明天杭州的天气"))
        assertTrue(transcript.contains("Assistant question: 你要看哪个应用？"))
        assertTrue(transcript.contains("User: 天气，记住以后都用这个应用"))
        assertTrue(transcript.contains("User: 我喜欢摄氏度"))
        assertTrue(transcript.contains("Task result: 明天杭州 22°C"))
        assertFalse(transcript.contains("正在打开天气应用"))
        assertFalse(transcript.contains("debug payload"))
    }

    @Test
    fun `appends the final result when history does not have one yet`() {
        val messages = listOf(
            message(MessageType.USER_INPUT, "帮我点一杯咖啡", 1),
        )

        val transcript = AutoMemoryExtractor.buildTranscript(
            messages,
            finalResult = "已下单：美式咖啡",
        )

        assertTrue(transcript.contains("User: 帮我点一杯咖啡"))
        assertTrue(transcript.contains("Task result: 已下单：美式咖啡"))
    }

    @Test
    fun `does not duplicate the final result when already persisted`() {
        val messages = listOf(
            message(MessageType.USER_INPUT, "帮我点一杯咖啡", 1),
            message(MessageType.AGENT_RESULT, "已下单：美式咖啡", 2),
        )

        val transcript = AutoMemoryExtractor.buildTranscript(
            messages,
            finalResult = "已下单：美式咖啡",
        )

        assertEquals(1, Regex("Task result:").findAll(transcript).count())
    }

    @Test
    fun `collapses whitespace and duplicate consecutive lines`() {
        val messages = listOf(
            message(MessageType.USER_INPUT, "  你好\n  世界  ", 1),
            message(MessageType.USER_INPUT, "你好 世界", 2),
        )

        val transcript = AutoMemoryExtractor.buildTranscript(messages)

        assertEquals("User: 你好 世界", transcript)
    }

    @Test
    fun `truncates very long transcripts`() {
        // Each message is capped at 1.5k chars, so use enough messages to push
        // the joined transcript past the 8k global cap.
        val messages = buildList {
            add(message(MessageType.USER_INPUT, "开头", 1))
            repeat(10) { i ->
                add(message(MessageType.USER_INPUT, "第${i}段" + "a".repeat(1_000), i + 2L))
            }
        }

        val transcript = AutoMemoryExtractor.buildTranscript(messages)

        assertTrue(transcript.length <= AutoMemoryExtractor.MAX_TRANSCRIPT_CHARS + 4)
        assertTrue(transcript.startsWith("User: 开头"))
        assertTrue(transcript.contains("\n…\n"))
    }

    // ── isCoveredBySkill ────────────────────────────────────────────────────

    @Test
    fun `detects candidates already covered by skill description or body`() {
        val skillTexts = listOf(
            "点咖啡\n使用瑞幸小程序下单\n- **始终使用瑞幸小程序下单，选择少冰美式**。",
        )

        assertTrue(
            AutoMemoryExtractor.isCoveredBySkill(
                ExtractedMemory("点咖啡方式", "始终使用瑞幸小程序下单，选择少冰美式", "workflow"),
                skillTexts,
            )
        )
        assertFalse(
            AutoMemoryExtractor.isCoveredBySkill(
                ExtractedMemory("默认城市", "用户住在杭州", "profile"),
                skillTexts,
            )
        )
        assertFalse(
            AutoMemoryExtractor.isCoveredBySkill(
                ExtractedMemory("短值", "瑞幸小程序", "preference"),
                skillTexts,
            )
        )
    }

    // ── shouldExtract ───────────────────────────────────────────────────────

    @Test
    fun `shouldExtract skips empty, user-less, and trivial single-turn transcripts`() {
        assertFalse(AutoMemoryExtractor.shouldExtract(""))
        assertFalse(AutoMemoryExtractor.shouldExtract("Task result: 已完成操作"))
        assertFalse(AutoMemoryExtractor.shouldExtract("User: 嗯"))
        assertFalse(AutoMemoryExtractor.shouldExtract("User: 你好！\nTask result: 你好，有什么可以帮你？"))
        assertFalse(AutoMemoryExtractor.shouldExtract("User: thank you!\nTask result: You're welcome."))
        assertFalse(AutoMemoryExtractor.shouldExtract("User: 现在几点？\nTask result: 14:30"))
        assertFalse(AutoMemoryExtractor.shouldExtract("User: what time is it?\nTask result: 2:30 PM"))
        assertFalse(AutoMemoryExtractor.shouldExtract("User: 算了"))
    }

    @Test
    fun `shouldExtract allows durable single-turn statements and multi-turn Q&A`() {
        assertTrue(AutoMemoryExtractor.shouldExtract("User: 我住在杭州"))
        assertTrue(AutoMemoryExtractor.shouldExtract("User: 以后点外卖都用美团"))
        assertTrue(
            AutoMemoryExtractor.shouldExtract(
                "Assistant question: 以后默认用摄氏度吗？\nUser: 好的"
            )
        )
    }

    // ── category & transient log filtering ──────────────────────────────────

    @Test
    fun `rejects non-durable categories and normalizes valid categories`() {
        val raw = """
            [
              {"key":"临时聊天","value":"用户今天问了天气","category":"other"},
              {"key":"临时任务","value":"帮用户查了路线","category":"temporary"},
              {"key":"中文杂项","value":"随口聊了一句","category":"其他"},
              {"key":"外卖偏好","value":"用户习惯用美团点外卖","category":"PREFERENCE"}
            ]
        """.trimIndent()

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(1, result.size)
        assertEquals("外卖偏好", result[0].key)
        assertEquals("preference", result[0].category)
    }

    @Test
    fun `rejects transient task log values`() {
        val raw = """
            [
              {"key":"咖啡订单","value":"已下单：美式咖啡","category":"workflow"},
              {"key":"天气查询","value":"查询结果：明天杭州22度","category":"profile"},
              {"key":"点咖啡方式","value":"始终用瑞幸小程序点少冰美式","category":"workflow"}
            ]
        """.trimIndent()

        val result = AutoMemoryExtractor.parseCandidates(raw)

        assertEquals(1, result.size)
        assertEquals("点咖啡方式", result[0].key)
    }

    // ── isDuplicateOfExisting ───────────────────────────────────────────────

    @Test
    fun `detects normalized duplicates against existing memories`() {
        val existing = listOf("始终使用美团点外卖。", "用户住在杭州")

        assertTrue(
            AutoMemoryExtractor.isDuplicateOfExisting(
                ExtractedMemory("外卖软件", "始终使用美团点外卖", "preference"),
                existing,
            )
        )
        assertFalse(
            AutoMemoryExtractor.isDuplicateOfExisting(
                ExtractedMemory("点咖啡偏好", "喜欢少冰美式", "preference"),
                existing,
            )
        )
    }
}
