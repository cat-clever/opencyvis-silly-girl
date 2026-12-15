package ai.sillygirl.engine

import android.util.Log
import ai.sillygirl.db.ChatMessageEntity
import ai.sillygirl.db.GlobalMemoryRepository
import ai.sillygirl.db.SkillEntity
import ai.sillygirl.db.SkillRepository
import ai.sillygirl.llm.TextCompletionClient
import ai.sillygirl.ui.MessageType
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** A durable memory candidate produced by the post-task extraction pass. */
data class ExtractedMemory(
    val key: String,
    val value: String,
    val category: String = "",
)

/**
 * Mines a finished conversation for long-term memories.
 *
 * The acting model may already call `remember` while it works; this pass is a
 * complementary safety net inspired by OpenMinis' memory system. It is a
 * tool-free LLM call whose only job is to identify stable, reusable facts —
 * especially things the user explicitly stated, confirmed, or corrected — and
 * persist them through [GlobalMemoryRepository.upsertExtracted], which never
 * overwrites user-authored memories.
 */
class AutoMemoryExtractor(
    private val memoryRepository: GlobalMemoryRepository,
    private val textClient: TextCompletionClient,
    private val skillRepository: SkillRepository? = null,
) {

    companion object {
        private const val TAG = "AutoMemoryExtractor"

        /** Hard cap on the transcript handed to the extractor. */
        const val MAX_TRANSCRIPT_CHARS = 8_000

        /** Maximum memories accepted from one extraction call. */
        const val MAX_CANDIDATES = 4

        private const val MAX_MESSAGE_CHARS = 1_500
        private const val MAX_KEY_LENGTH = 80
        private const val MAX_VALUE_LENGTH = 400
        private const val MAX_CATEGORY_LENGTH = 40
        private const val MIN_TRANSCRIPT_CHARS = 8
        private const val MIN_USER_MEANINGFUL_CHARS = 2
        private const val MAX_SKILLS_CONTEXT = 20
        private const val MAX_SKILL_DESCRIPTION_CHARS = 200
        private const val MAX_SKILL_BODY_EXCERPT_CHARS = 400
        private const val MAX_TOTAL_SKILLS_CHARS = 4_000
        private const val MIN_SKILL_OVERLAP_CHARS = 10

        /**
         * Categories explicitly rejected when emitted by the model. The prompt
         * restricts output to `preference | profile | workflow`, so any catch-all
         * or transient label indicates low-value / temporary content.
         */
        private val REJECTED_CATEGORIES = setOf(
            "other", "misc", "general", "temporary", "transient", "ephemeral",
            "task", "event", "chat", "history", "log", "note", "trivia",
            "其他", "其它", "临时", "任务", "闲聊", "日志",
        )

        /**
         * Single-turn utterances that carry zero durable memory value (greetings,
         * acknowledgements, cancellations, smoke tests, or pure time/date checks).
         */
        private val TRIVIAL_SINGLE_TURN_PATTERN = Regex(
            "(?i)^(" +
                "你好|您好|嗨|哈喽|在吗|在不在|早|早安|早上好|上午好|中午好|下午好|晚上好|晚安|" +
                "谢谢|多谢|感谢|辛苦了|好的|好哒|好呀|好吧|行|可以|收到|明白|了解|知道了|没问题|没事|不用了|" +
                "算了|取消|停止|暂停|退出|拜拜|再见|测试|测试一下|试一下|试试|" +
                "现在几点|几点了|今天几号|今天星期几|今天周几|今天是几号|" +
                "hi|hello|hey|yo|ping|test|testing|ok|okay|k|yes|no|yep|nope|sure|got it|" +
                "thanks|thank you|thx|ty|bye|goodbye|cancel|stop|never ?mind|nvm|" +
                "what time is it|what date is it|what day is it" +
                ")$"
        )

        /**
         * Unambiguous transient task-log phrases that should never be stored as
         * long-term memory.
         */
        private val TRANSIENT_TASK_LOG_PATTERN = Regex(
            "(?i)(^(已下单|已发送|已完成|已查询|已搜索|查询结果|搜索结果|本次任务|当前页面|当前屏幕)[：:\\s]|" +
                "^(ordered|sent|completed|search result|current screen|this task)[:\\s])"
        )

        /**
         * Secondary defence against secrets leaking into memory. The prompt
         * already forbids them; this catches obvious `password: ...` shapes and
         * common API-token prefixes if a model ignores the instruction.
         */
        private val SENSITIVE_PATTERN = Regex(
            "(?i)(password|passwd|passcode|payment password|api[_ -]?key|secret|token|" +
                "credential|private key|密码|支付密码|口令|验证码|私钥|密钥|凭据)" +
                "\\s*[:：=]\\s*\\S{3,}"
        )
        private val API_TOKEN_PATTERN = Regex(
            "(?i)\\b(sk|pk|ghp|github_pat|xox[baprs])[-_][A-Za-z0-9_-]{12,}"
        )

        /**
         * Build a compact, human-readable transcript from persisted chat rows.
         *
         * Only user-authoritative turns, agent questions and the final task
         * result are included. Intermediate screen observations and agent
         * reasoning ([MessageType.AGENT_STATUS]/[MessageType.AGENT_DEBUG]) are
         * deliberately excluded: they are noisy and usually not memory-worthy.
         */
        fun buildTranscript(
            messages: List<ChatMessageEntity>,
            finalResult: String? = null,
        ): String {
            val lines = mutableListOf<String>()
            var lastLine: String? = null
            var sawResult = false

            for (message in messages) {
                val label = when (message.type) {
                    MessageType.USER_INPUT.name,
                    MessageType.USER_SUPPLEMENT.name,
                    MessageType.USER_ANSWER.name -> "User"
                    MessageType.AGENT_QUESTION.name -> "Assistant question"
                    MessageType.AGENT_RESULT.name -> {
                        sawResult = true
                        "Task result"
                    }
                    else -> continue
                }

                val text = message.text.trim().replace(Regex("\\s+"), " ")
                if (text.isEmpty()) continue
                val clipped = if (text.length > MAX_MESSAGE_CHARS) {
                    text.take(MAX_MESSAGE_CHARS) + "…"
                } else {
                    text
                }
                val line = "$label: $clipped"
                if (line == lastLine) continue
                lines.add(line)
                lastLine = line
            }

            val result = finalResult?.trim()
            if (!sawResult && !result.isNullOrEmpty()) {
                val clipped = if (result.length > MAX_MESSAGE_CHARS) {
                    result.take(MAX_MESSAGE_CHARS) + "…"
                } else {
                    result
                }
                lines.add("Task result: $clipped")
            }

            val joined = lines.joinToString("\n")
            if (joined.length <= MAX_TRANSCRIPT_CHARS) return joined

            // Keep both ends: the opening instruction and the most recent
            // user confirmation / result usually carry the signal.
            val headLength = MAX_TRANSCRIPT_CHARS * 2 / 3
            val tailLength = MAX_TRANSCRIPT_CHARS - headLength
            return joined.take(headLength) + "\n…\n" + joined.takeLast(tailLength)
        }

        /**
         * Parse the model's JSON output into sanitized, de-duplicated
         * candidates. Tolerates Markdown fences, prose around the array, an
         * object wrapper, or a single object. Invalid output yields an empty
         * list — extraction must never break the task flow.
         */
        fun parseCandidates(
            raw: String,
            limit: Int = MAX_CANDIDATES,
        ): List<ExtractedMemory> {
            if (raw.isBlank() || limit <= 0) return emptyList()
            val cleaned = raw.trim()
                .removePrefix("```json")
                .removePrefix("```JSON")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val array = extractJsonArray(cleaned) ?: return emptyList()

            val results = mutableListOf<ExtractedMemory>()
            val seenKeys = mutableSetOf<String>()
            val seenValues = mutableSetOf<String>()

            for (i in 0 until array.length()) {
                if (results.size >= limit) break
                val obj = array.optJSONObject(i) ?: continue

                val key = firstNonBlank(obj, "key", "memory_key", "name", "title")
                    ?.trim()
                    ?.trim('"', '`', '\'', ' ')
                    ?.take(MAX_KEY_LENGTH)
                    ?: continue
                val value = firstNonBlank(obj, "value", "memory_value", "content", "text")
                    ?.trim()
                    ?.take(MAX_VALUE_LENGTH)
                    ?: continue
                val category = firstNonBlank(obj, "category", "memory_category")
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
                    ?.take(MAX_CATEGORY_LENGTH)
                    .orEmpty()

                if (key.length < 2 || value.length < 2) continue
                if (category in REJECTED_CATEGORIES) continue
                if (isSensitive(key) || isSensitive(value)) continue
                if (isTransientTaskLog(value)) continue

                val normalizedKey = normalize(key)
                val normalizedValue = normalize(value)
                if (normalizedKey.isEmpty() || normalizedValue.isEmpty()) continue
                if (normalizedKey in seenKeys || normalizedValue in seenValues) continue

                seenKeys.add(normalizedKey)
                seenValues.add(normalizedValue)
                results.add(ExtractedMemory(key, value, category))
            }
            return results
        }

        private fun extractJsonArray(text: String): JSONArray? {
            // 1. A plain array.
            runCatching { JSONArray(text) }.getOrNull()?.let { return it }

            // 2. An object wrapper such as {"memories":[...]}.
            runCatching {
                val obj = JSONObject(text)
                obj.optJSONArray("memories")
                    ?: obj.optJSONArray("items")
                    ?: obj.optJSONArray("data")
            }.getOrNull()?.let { return it }

            // 3. A single memory object.
            runCatching { JSONObject(text) }.getOrNull()?.let { obj ->
                if (obj.has("key") || obj.has("memory_key")) {
                    return JSONArray().put(obj)
                }
            }

            // 4. Prose/fences around the array.
            val start = text.indexOf('[')
            val end = text.lastIndexOf(']')
            if (start >= 0 && end > start) {
                runCatching { JSONArray(text.substring(start, end + 1)) }
                    .getOrNull()?.let { return it }
            }
            return null
        }

        private fun firstNonBlank(obj: JSONObject, vararg keys: String): String? {
            for (key in keys) {
                val value = obj.optString(key, "").trim()
                if (value.isNotEmpty()) return value
            }
            return null
        }

        private fun normalize(value: String): String =
            value.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()

        private fun normalizeForSkillMatch(value: String): String =
            value.lowercase(Locale.ROOT)
                .replace(Regex("[\\s`*#_\\-\\[\\]():：,，.。!！?？]+"), "")

        /**
         * True when [candidate]'s value is already substantively contained in
         * an installed skill's description or body.
         */
        fun isCoveredBySkill(
            candidate: ExtractedMemory,
            skillTexts: List<String>,
        ): Boolean {
            if (skillTexts.isEmpty()) return false
            val normalizedValue = normalizeForSkillMatch(candidate.value)
            if (normalizedValue.length < MIN_SKILL_OVERLAP_CHARS) return false
            return skillTexts.any { normalizeForSkillMatch(it).contains(normalizedValue) }
        }

        /** True when the text looks like it contains a credential or secret. */
        fun isSensitive(text: String): Boolean =
            SENSITIVE_PATTERN.containsMatchIn(text) || API_TOKEN_PATTERN.containsMatchIn(text)

        /** True when the candidate value looks like a transient task log rather than a durable fact. */
        fun isTransientTaskLog(text: String): Boolean =
            TRANSIENT_TASK_LOG_PATTERN.containsMatchIn(text.trim())

        /**
         * Fast pre-extraction gate to avoid calling the LLM on empty,
         * user-less, or trivially temporary conversations (e.g. greetings,
         * acknowledgements, cancellations, pure time/date checks).
         */
        fun shouldExtract(transcript: String): Boolean {
            val trimmed = transcript.trim()
            if (trimmed.length < MIN_TRANSCRIPT_CHARS) return false

            val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val userTurns = lines.mapNotNull { line ->
                if (line.startsWith("User:")) line.removePrefix("User:").trim().takeIf { it.isNotEmpty() }
                else null
            }
            if (userTurns.isEmpty()) return false

            val meaningfulUserChars = userTurns.sumOf { stripPunctuationAndWhitespace(it).length }
            if (meaningfulUserChars < MIN_USER_MEANINGFUL_CHARS) return false

            val hasAssistantQuestion = lines.any { it.startsWith("Assistant question:") }
            if (userTurns.size == 1 && !hasAssistantQuestion) {
                val cleaned = normalizeForTrivialMatch(userTurns.first())
                if (TRIVIAL_SINGLE_TURN_PATTERN.matches(cleaned)) return false
            }
            return true
        }

        private fun stripPunctuationAndWhitespace(text: String): String =
            text.replace(Regex("[\\s\\p{P}\\p{S}]+"), "")

        private fun normalizeForTrivialMatch(text: String): String =
            text.replace(Regex("[\\p{P}\\p{S}]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()

        /**
         * True when [candidate] duplicates an existing memory's value after
         * normalizing whitespace and punctuation (under a different key, or
         * unchanged under the same key).
         */
        fun isDuplicateOfExisting(
            candidate: ExtractedMemory,
            existingValues: List<String>,
        ): Boolean {
            if (existingValues.isEmpty()) return false
            val normalizedCandidate = normalizeForSkillMatch(candidate.value)
            if (normalizedCandidate.isEmpty()) return false
            return existingValues.any { normalizeForSkillMatch(it) == normalizedCandidate }
        }
    }

    /**
     * Run extraction and persist the surviving candidates. Returns the
     * candidates actually written (including updates), which makes the pass
     * easy to observe and test.
     */
    suspend fun extractAndStore(transcript: String): List<ExtractedMemory> {
        val trimmed = transcript.trim()
        if (!shouldExtract(trimmed)) return emptyList()

        val existing = runCatching { memoryRepository.getEnabled() }.getOrDefault(emptyList())
        val skillContexts = loadSkillContexts(trimmed)
        val raw = textClient.completeText(
            systemPrompt = LlmPrompts.memoryExtractionSystemPrompt(),
            userPrompt = LlmPrompts.memoryExtractionUserPrompt(
                transcript = trimmed,
                knownKeys = existing.map { it.key },
                knownSkills = skillContexts.map { it.summary },
                knownMemories = existing.map {
                    LlmPrompts.MemorySummary(
                        key = it.key,
                        value = it.value,
                        category = it.category,
                    )
                },
            ),
            maxTokens = 700,
        )
        val candidates = parseCandidates(raw)
        if (candidates.isEmpty()) return emptyList()

        val existingValues = existing.map { it.value }
        val skillTexts = skillContexts.map { it.fullText }
        val saved = mutableListOf<ExtractedMemory>()
        for (candidate in candidates) {
            if (isDuplicateOfExisting(candidate, existingValues)) {
                Log.d(TAG, "Skipping memory duplicating existing entry: ${candidate.key}")
                continue
            }
            if (isCoveredBySkill(candidate, skillTexts)) {
                Log.d(TAG, "Skipping memory covered by skill: ${candidate.key}")
                continue
            }
            val written = runCatching {
                memoryRepository.upsertExtracted(
                    key = candidate.key,
                    value = candidate.value,
                    category = candidate.category,
                )
            }.getOrDefault(false)
            if (written) saved.add(candidate)
        }

        if (saved.isNotEmpty()) {
            Log.i(TAG, "Auto-extracted ${saved.size} memories: ${saved.joinToString { it.key }}")
        }
        return saved
    }

    private data class SkillContext(
        val summary: LlmPrompts.SkillSummary,
        val fullText: String,
    )

    private suspend fun loadSkillContexts(transcript: String): List<SkillContext> {
        val repo = skillRepository ?: return emptyList()
        val enabled = runCatching { repo.getEnabled() }.getOrDefault(emptyList())
        if (enabled.isEmpty()) return emptyList()

        val prioritized = enabled.sortedWith(
            compareByDescending<SkillEntity> { skill ->
                transcript.contains(skill.id, ignoreCase = true) ||
                    transcript.contains(skill.name, ignoreCase = true)
            }.thenByDescending { skill ->
                skill.source != SkillEntity.SOURCE_BUNDLED
            }
        ).take(MAX_SKILLS_CONTEXT)

        val contexts = mutableListOf<SkillContext>()
        var totalPromptChars = 0

        for (skill in prioritized) {
            val description = skill.description.trim()
                .replace(Regex("\\s+"), " ")
                .take(MAX_SKILL_DESCRIPTION_CHARS)
            val body = runCatching { repo.readSkillBody(skill) }.getOrNull().orEmpty()
            val isMentioned = transcript.contains(skill.id, ignoreCase = true) ||
                transcript.contains(skill.name, ignoreCase = true)
            val includeExcerpt = skill.source != SkillEntity.SOURCE_BUNDLED || isMentioned
            val bodyExcerpt = if (includeExcerpt && body.isNotBlank()) {
                body.trim().replace(Regex("\\s+"), " ").take(MAX_SKILL_BODY_EXCERPT_CHARS)
            } else {
                ""
            }

            val entryChars = skill.name.length + description.length + bodyExcerpt.length
            val summary = if (totalPromptChars + entryChars <= MAX_TOTAL_SKILLS_CHARS) {
                totalPromptChars += entryChars
                LlmPrompts.SkillSummary(
                    name = skill.name,
                    description = description,
                    bodyExcerpt = bodyExcerpt,
                )
            } else {
                LlmPrompts.SkillSummary(
                    name = skill.name,
                    description = description,
                )
            }

            val fullText = buildString {
                append(skill.name)
                if (skill.description.isNotBlank()) {
                    append('\n').append(skill.description)
                }
                if (body.isNotBlank()) {
                    append('\n').append(body)
                }
            }
            contexts.add(SkillContext(summary = summary, fullText = fullText))
        }
        return contexts
    }
}
