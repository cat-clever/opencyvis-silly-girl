package ai.sillygirl.engine

import ai.sillygirl.db.GlobalMemoryEntity
import ai.sillygirl.db.SkillEntity
import ai.sillygirl.soul.SoulFile
import ai.sillygirl.soul.SoulMetadata
import ai.sillygirl.soul.SoulPromptBuilder
import java.util.Locale

object LlmPrompts {

    fun isChinese(): Boolean {
        val lang = Locale.getDefault().language
        return lang == "zh"
    }

    private const val COORDINATE_PLACEHOLDER = "{COORDINATE_SYSTEM}"

    /**
     * System prompt for a run on a virtual display of [screenWidth] x [screenHeight]
     * pixels. The agent taps in virtual display pixels (which may differ from the
     * physical device's screen resolution), so the virtual display resolution is
     * injected instead of an arbitrary normalized 0-1000 grid.
     * Zero/negative dimensions fall back to a resolution-free wording (used by
     * unit tests and engines without a display).
     */
    fun systemPrompt(
        screenWidth: Int = 0,
        screenHeight: Int = 0,
        soul: SoulFile? = null,
    ): String {
        val chinese = when (soul?.metadata?.lang?.trim()?.lowercase(Locale.ROOT)) {
            "zh" -> true
            "en" -> false
            else -> isChinese()
        }
        val template = if (chinese) SYSTEM_PROMPT_ZH else SYSTEM_PROMPT_EN
        var prompt = template.replace(
            COORDINATE_PLACEHOLDER,
            coordinateSystemLine(screenWidth, screenHeight, chinese)
        )
        if (soul != null) {
            val name = soul.metadata.name.trim().ifEmpty { SoulMetadata.defaultName() }
            prompt = if (chinese) {
                prompt.replaceFirst(
                    "你是 Android 手机操控助手。",
                    "你是${name}，一个 Android 手机操控助手。"
                )
            } else {
                prompt.replaceFirst(
                    "You are an Android phone control assistant.",
                    "You are $name, an Android phone control assistant."
                )
            }
            val addon = SoulPromptBuilder.soulAddonBlock(soul, chinese)
            if (addon.isNotBlank()) {
                prompt = "$prompt\n\n$addon"
            }
        }
        return prompt
    }

    private fun coordinateSystemLine(
        width: Int,
        height: Int,
        chinese: Boolean = isChinese(),
    ): String {
        val hasSize = width > 0 && height > 0
        return if (chinese) {
            if (hasSize) {
                "坐标系：虚拟桌面像素坐标（非归一化，非物理机屏幕分辨率）。当前虚拟桌面分辨率为 ${width}×${height} 像素；" +
                    "(0,0)=左上角，x 向右递增（最大 ${width}），y 向下递增（最大 ${height}）。"
            } else {
                "坐标系：虚拟桌面像素坐标（非归一化）；(0,0)=左上角。"
            }
        } else {
            if (hasSize) {
                "Coordinate system: virtual display pixels (not normalized, independent of physical device resolution). " +
                    "The virtual display resolution is ${width}x${height} px; (0,0)=top-left, " +
                    "x increases to the right (max ${width}), y increases downward (max ${height})."
            } else {
                "Coordinate system: virtual display pixels (not normalized); (0,0)=top-left."
            }
        }
    }

    /**
     * Format enabled global memories for injection into the system prompt so
     * user-taught workflows, preferences, and constraints stay top-of-mind and
     * are never buried under per-step UI trees or dropped during compaction.
     */
    fun globalMemoryPrompt(memories: List<GlobalMemoryEntity>): String {
        if (memories.isEmpty()) return ""
        val lines = memories.joinToString("\n") { mem ->
            val idPrefix = if (mem.id > 0) "[#${mem.id}] " else ""
            val category = if (mem.category.isBlank()) "" else "[${mem.category}] "
            "- $idPrefix$category${mem.key}: ${mem.value}"
        }
        return if (isChinese()) {
            "<global_memory>\n" +
                "以下是来自过往对话的长期记忆，包含用户教过的操作方式、工作流、偏好与约束。" +
                "当当前任务涉及相关内容时，必须优先按这些记忆执行（除非用户在当前对话中明确给出新指示）：\n" +
                "$lines\n" +
                "</global_memory>"
        } else {
            "<global_memory>\n" +
                "The following are long-term instructions, workflows, preferences, and constraints from previous conversations. " +
                "Follow any relevant entry first unless the user explicitly overrides it in the current request:\n" +
                "$lines\n" +
                "</global_memory>"
        }
    }

    fun toolDescription(): String = if (isChinese()) TOOL_DESC_ZH else TOOL_DESC_EN

    fun paramDescription(key: String): String {
        val map = if (isChinese()) PARAM_DESCS_ZH else PARAM_DESCS_EN
        return map[key] ?: key
    }

    fun guardFeedback(key: String): String {
        val map = if (isChinese()) GUARD_ZH else GUARD_EN
        return map[key] ?: key
    }

    fun agentFeedback(key: String): String {
        val map = if (isChinese()) AGENT_FEEDBACK_ZH else AGENT_FEEDBACK_EN
        return map[key] ?: key
    }

    /**
     * System prompt for the context-compression summarizer. The summarizer is
     * the same model but a separate, tool-free call: it only writes the memory
     * block, while the agent engine owns all bookkeeping.
     */
    fun contextSummarySystemPrompt(): String =
        if (isChinese()) CONTEXT_SUMMARY_SYSTEM_ZH else CONTEXT_SUMMARY_SYSTEM_EN

    fun contextSummaryUserPrompt(instruction: String, transcript: String): String =
        if (isChinese()) {
            "原始任务：$instruction\n\n以下是需要压缩的较早对话：\n\n$transcript\n\n" +
                "请输出摘要（不要输出任何解释或前后缀）。"
        } else {
            "Original task: $instruction\n\nEarlier conversation to compress:\n\n$transcript\n\n" +
                "Return only the summary, without any preamble or wrapper."
        }

    /** Compact summary of an installed skill passed to the memory extractor. */
    data class SkillSummary(
        val name: String,
        val description: String = "",
        val bodyExcerpt: String = "",
    )

    /** Compact summary of an existing memory passed to the extractor to prevent duplicates. */
    data class MemorySummary(
        val key: String,
        val value: String,
        val category: String = "",
    )

    /**
     * System prompt for the post-task memory extractor. The extractor is a
     * separate, tool-free call that mines durable user preferences/facts from a
     * finished conversation — the same idea as OpenMinis' proactive memory,
     * but run as a deterministic post-processing step instead of relying on the
     * acting model to remember to call a tool.
     */
    fun memoryExtractionSystemPrompt(): String =
        if (isChinese()) MEMORY_EXTRACTION_SYSTEM_ZH else MEMORY_EXTRACTION_SYSTEM_EN

    fun memoryExtractionUserPrompt(
        transcript: String,
        knownKeys: List<String>,
        knownSkills: List<SkillSummary> = emptyList(),
        knownMemories: List<MemorySummary> = emptyList(),
    ): String {
        val memoryLines = if (knownMemories.isNotEmpty()) {
            knownMemories
                .filter { it.key.isNotBlank() }
                .distinctBy { it.key.trim().lowercase(Locale.ROOT) }
                .take(40)
                .map { mem ->
                    val catPrefix = mem.category.trim().takeIf { it.isNotEmpty() }?.let { "[$it] " } ?: ""
                    val valSnippet = mem.value.trim().replace(Regex("\\s+"), " ").take(120)
                    if (valSnippet.isNotEmpty()) "- $catPrefix${mem.key.trim()}: $valSnippet"
                    else "- $catPrefix${mem.key.trim()}"
                }
        } else {
            knownKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(40).map { "- $it" }
        }
        val keysBlock = if (memoryLines.isEmpty()) {
            ""
        } else if (isChinese()) {
            "\n\n已有记忆（若含义已覆盖且用户未更新/纠正，请勿重复提取；若需更新同一概念请复用原键名）：\n" +
                memoryLines.joinToString("\n")
        } else {
            "\n\nExisting memories (do NOT re-extract anything already covered unless the user updated or corrected it; reuse the same key when updating):\n" +
                memoryLines.joinToString("\n")
        }
        val distinctSkills = knownSkills
            .filter { it.name.isNotBlank() }
            .distinctBy { it.name.trim().lowercase(Locale.ROOT) }
        val skillsBlock = if (distinctSkills.isEmpty()) {
            ""
        } else if (isChinese()) {
            "\n\n已有技能（以下技能中已包含的流程、规则、用法或信息，请勿重复提取为记忆）：\n" +
                distinctSkills.joinToString("\n") { skill ->
                    buildString {
                        append("- ").append(skill.name.trim())
                        if (skill.description.isNotBlank()) {
                            append("：").append(skill.description.trim())
                        }
                        if (skill.bodyExcerpt.isNotBlank()) {
                            append("\n  内容摘要：").append(skill.bodyExcerpt.trim())
                        }
                    }
                }
        } else {
            "\n\nInstalled skills (do NOT duplicate workflows, rules, instructions, or facts already covered by these skills):\n" +
                distinctSkills.joinToString("\n") { skill ->
                    buildString {
                        append("- ").append(skill.name.trim())
                        if (skill.description.isNotBlank()) {
                            append(": ").append(skill.description.trim())
                        }
                        if (skill.bodyExcerpt.isNotBlank()) {
                            append("\n  Summary: ").append(skill.bodyExcerpt.trim())
                        }
                    }
                }
        }
        return if (isChinese()) {
            "以下是对话记录：\n<conversation>\n$transcript\n</conversation>$keysBlock$skillsBlock\n\n请只输出 JSON 数组。"
        } else {
            "Conversation transcript:\n<conversation>\n$transcript\n</conversation>$keysBlock$skillsBlock\n\n" +
                "Output the JSON array only."
        }
    }

    private const val MEMORY_EXTRACTION_SYSTEM_EN =
        "You extract ONLY high-value, long-term memories from an Android phone-control agent's conversation.\n" +
            "Most conversations contain NO durable memories — default to [] and prefer omitting over over-extracting.\n" +
            "Return ONLY a JSON array (no Markdown, no explanation) with 0-4 objects:\n" +
            "[{\"key\":\"short stable key\",\"value\":\"concise durable fact\"," +
            "\"category\":\"preference|profile|workflow\"}]\n\n" +
            "Extract ONLY when the item clearly belongs to one of the 3 categories AND is content the user explicitly stated, confirmed, or endorsed that will genuinely help future sessions:\n" +
            "- preference: Explicit long-term preferences, habits, or standing constraints (e.g. \"always order from Meituan\", \"I prefer less ice\", \"never auto-pay\", \"from now on...\").\n" +
            "- profile: Stable personal facts explicitly shared by the user (home city, language, accessibility needs, frequently used accounts/devices).\n" +
            "- workflow: Reusable multi-step routines, user-taught methods, or explicit corrections (e.g. \"not X, always use Y\", \"every Monday check X and send to Y\").\n\n" +
            "Do NOT save (return [] instead):\n" +
            "- Temporary or one-off requests: checking weather/routes/prices, translating, calculating, searching, sending a message, placing a single order, setting a one-time alarm/reminder. NEVER infer a preference or profile from a one-off request (e.g. \"check Hangzhou weather\" does NOT mean the user lives in Hangzhou; \"order an Americano\" does NOT mean they always want Americano; \"message Alice on WeChat\" is not a preference).\n" +
            "- Casual chat, greetings, one-off Q&A, temporary plans/trips/schedules (e.g. \"going to Shanghai tomorrow\"), or one-time troubleshooting/debugging.\n" +
            "- Transient task state, current screen contents, prices, search results, completed action logs, or non-essential trivia that won't matter next week.\n" +
            "- The agent's own guesses, plans, or conclusions the user did not confirm.\n" +
            "- Passwords, PINs, verification codes, payment passwords, API keys, tokens, or any secret.\n" +
            "- Personal data the user did not explicitly provide or confirm.\n" +
            "- Facts already covered by existing memories (unless updated/corrected) or workflows/rules already covered by installed skills.\n\n" +
            "Rules:\n" +
            "- Be strict: if a conversation is temporary, casual, or non-essential, return [].\n" +
            "- Keys are short, stable and reusable; the same concept must always use the same key.\n" +
            "- Values are concise (<=200 characters), factual and self-contained.\n" +
            "- Use the same language as the conversation.\n" +
            "- If nothing clearly qualifies, return []."

    private const val MEMORY_EXTRACTION_SYSTEM_ZH =
        "你负责从 Android 手机操控 Agent 的对话中筛选极少数高价值的长期记忆。\n" +
            "大多数对话都不需要提取记忆——默认输出 []，宁可漏提，绝不乱提。\n" +
            "只输出 JSON 数组（不要 Markdown、不要解释），包含 0-4 个对象：\n" +
            "[{\"key\":\"简短稳定的键名\",\"value\":\"简洁的长期事实\"," +
            "\"category\":\"preference|profile|workflow\"}]\n\n" +
            "仅当内容明确属于以下 3 类之一，且是用户明确说出、确认或认可、对未来会话真正有用的长期信息时才提取：\n" +
            "- preference（用户偏好/约束）：用户明确表达的长期偏好、习惯或固定规则（如“以后都用美团点”“我习惯少冰无糖”“不要自动支付”“记住这个”）。\n" +
            "- profile（个人资料）：用户明确告知的稳定个人信息（常住城市、语言偏好、无障碍需求、常用账号/设备等）。\n" +
            "- workflow（工作流）：用户教过或确认过的可复用操作流程、固定步骤或明确纠正（如“不是 X，以后都用 Y”“每周一查日程发飞书”）。\n\n" +
            "以下情况一律不要保存（直接输出 []）：\n" +
            "- 临时性或一次性请求：查天气/路线/价格、翻译、计算、搜资料、发一条消息、下一次单、设临时闹钟/提醒等。绝对不要从一次性请求反推用户偏好或资料（例如“查明天杭州天气”≠用户住在杭州；“帮我点杯美式”≠用户长期偏好美式；“用微信给张三发消息”≠偏好）。\n" +
            "- 闲聊、打招呼、一次性问答、临时安排/行程（如“明天去上海出差”“今晚吃火锅”）、一次性排错或功能测试。\n" +
            "- 当前任务的临时状态、屏幕内容、价格、搜索结果、已完成的操作流水账，或下周就不再需要的非必要琐事。\n" +
            "- Agent 自己的猜测、计划或用户未确认的结论。\n" +
            "- 密码、PIN、验证码、支付密码、API key、token 或任何机密。\n" +
            "- 用户没有明确提供或确认的个人数据。\n" +
            "- 已有记忆已经覆盖的内容（除非用户明确更新/纠正），以及已有技能（Skills）中已经包含的流程、指令、规则或用法。\n\n" +
            "规则：\n" +
            "- 严格把关：临时性质、非偏好、非资料、非工作流、非必要的对话，必须返回 []。\n" +
            "- 键名简短、稳定、可复用；同一概念必须使用相同键名。\n" +
            "- 内容简洁（不超过 200 字）、事实化、可独立理解。\n" +
            "- 使用与对话相同的语言。\n" +
            "- 没有完全符合条件的记忆时输出 []。"

    /**
     * Expand a user-typed `/<skill-id> [task]` into an instruction the agent
     * can act on. The agent's `load_skill` action injects the full SKILL.md
     * body, so the slash command only needs to name the skill and preserve the
     * user's argument text.
     */
    fun slashSkillInstruction(skillId: String, skillName: String, task: String): String {
        val body = task.trim()
        return if (isChinese()) {
            if (body.isEmpty()) {
                "请先调用 load_skill(\"$skillId\") 加载技能「$skillName」，然后询问我具体要完成什么任务。"
            } else {
                "请先调用 load_skill(\"$skillId\") 加载技能「$skillName」，然后按该技能的说明完成以下请求：\n$body"
            }
        } else {
            if (body.isEmpty()) {
                "First call load_skill(\"$skillId\") to load the \"$skillName\" skill, then ask me what task to perform."
            } else {
                "First call load_skill(\"$skillId\") to load the \"$skillName\" skill, then follow its instructions to handle this request:\n$body"
            }
        }
    }

    /** Subsequent-step instruction after a `/skill task` invocation. */
    fun slashSkillFollowUp(skillName: String, task: String): String {
        val body = task.trim()
        return if (isChinese()) {
            if (body.isEmpty()) "使用技能「$skillName」完成任务。"
            else "使用技能「$skillName」继续完成任务：$body"
        } else {
            if (body.isEmpty()) "Use the \"$skillName\" skill to complete the task."
            else "Use the \"$skillName\" skill to continue the task: $body"
        }
    }

    private const val CONTEXT_SUMMARY_SYSTEM_EN =
        "You compress the early part of an Android phone-control agent's conversation into a compact memory block. " +
            "Preserve exactly the information a continuing agent needs: the user's goal and constraints; what has already been done and its outcome; " +
            "the current app/page and progress; concrete facts such as prices, names, numbers, addresses and recorded notes; " +
            "failed attempts and things that must not be repeated; and the next intended step. " +
            "Drop redundant screen descriptions and repetitive reasoning. Never invent facts. " +
            "Write at most 350 words, in the same language as the conversation. Output only the summary."

    private const val CONTEXT_SUMMARY_SYSTEM_ZH =
        "你负责把 Android 手机操控 Agent 的较早对话压缩成一个紧凑的记忆块。" +
            "必须保留继续任务所需的信息：用户目标和约束；已经完成的步骤及结果；当前应用/页面和进度；" +
            "价格、名称、数字、地址、已记录的笔记等具体事实；失败的尝试和不应重复的操作；下一步打算。" +
            "删除重复的屏幕描述和冗余推理，不要编造事实。最多 350 字，使用与对话相同的语言。只输出摘要正文。"

    /**
     * The `<available_skills>` block appended to the system prompt. Mirrors the
     * format used by OpenMinis so skills written for Minis/Claude work unchanged.
     */
    fun skillsPrompt(
        skills: List<SkillEntity>,
        omittedNames: List<String> = emptyList()
    ): String {
        if (skills.isEmpty() && omittedNames.isEmpty()) return ""
        val header = if (isChinese()) SKILLS_HEADER_ZH else SKILLS_HEADER_EN
        val sb = StringBuilder(header)
        sb.append("\n\n<available_skills>")
        for (skill in skills) {
            val description = skill.description
                .replace(Regex("\\s+"), " ")
                .trim()
                .let { if (it.length > 200) it.take(200) + "…" else it }
            sb.append("\n  <skill>")
            sb.append("\n    <name>").append(escapeXml(skill.name)).append("</name>")
            sb.append("\n    <description>").append(escapeXml(description)).append("</description>")
            sb.append("\n    <path>/var/sillygirl/skills/").append(skill.id).append("/SKILL.md</path>")
            sb.append("\n  </skill>")
        }
        sb.append("\n</available_skills>")
        if (omittedNames.isNotEmpty()) {
            val names = omittedNames.take(80).joinToString(", ")
            sb.append(
                if (isChinese()) {
                    "\n\n还有 ${omittedNames.size} 个技能未在上方显示：$names。可列出或搜索 /var/sillygirl/skills/ 查找其余技能。"
                } else {
                    "\n\n${omittedNames.size} more skills not shown above: $names. " +
                        "List or search /var/sillygirl/skills/ to find the rest."
                }
            )
        }
        return sb.toString()
    }

    /**
     * Format configured remote ACP servers for injection into the system prompt
     * so the main agent explicitly knows its Remote ACP capability and targets.
     */
    fun remoteAcpPrompt(servers: List<ai.sillygirl.acp.AcpServerConfig>): String {
        if (servers.isEmpty()) return ""
        val chinese = isChinese()
        return buildString {
            if (chinese) {
                append("<remote_acp>\n")
                append("你已接入远程 ACP（Agent Client Protocol）服务器，可通过 action_type=acp 将复杂编程、仓库分析、深度研究或远端机器任务委派给它们执行。\n")
                append("调用方式：action_type=acp，acp_server 填写下方名称（可省略以默认使用第一台），task 写完整任务说明（远端 ACP 看不到当前手机对话）。\n")
                append("<available_acp_servers>")
            } else {
                append("<remote_acp>\n")
                append("You have Remote ACP (Agent Client Protocol) servers configured. Use action_type=acp to delegate complex coding, repository analysis, deep research, or remote-machine tasks to them.\n")
                append("Call with action_type=acp, acp_server set to one of the names below (omit to use the first server), and a complete self-contained task brief.\n")
                append("<available_acp_servers>")
            }
            for (srv in servers) {
                val desc = srv.description.ifBlank {
                    if (chinese) "远程 ACP Agent" else "Remote ACP agent"
                }
                append("\n- ").append(srv.name).append(": ").append(desc)
                if (srv.cwd.isNotBlank()) {
                    append(" (cwd=").append(srv.cwd).append(")")
                }
            }
            append("\n</available_acp_servers>\n</remote_acp>")
        }
    }

    /**
     * Inject the exact `/help` Markdown output into the system prompt so the AI
     * knows the verbatim list of built-in `/` commands and enabled skill commands.
     */
    fun slashHelpPrompt(helpText: String): String {
        val trimmed = helpText.trim()
        if (trimmed.isEmpty()) return ""
        return if (isChinese()) {
            "<slash_commands_help>\n" +
                "以下是用户发送 `/help` 时看到的完整原始内容（包含所有内置 `/` 命令与已启用的技能命令）。" +
                "当用户询问有哪些快捷命令、`/help` 内容或某个 `/` 命令的用途时，请严格以此原始内容为准作答，不要编造不存在的命令：\n\n" +
                trimmed +
                "\n</slash_commands_help>"
        } else {
            "<slash_commands_help>\n" +
                "Below is the exact original output shown when the user runs `/help` (listing all built-in `/` commands and enabled skill commands). " +
                "When the user asks about available slash commands or `/help` content, answer strictly based on this content without inventing commands:\n\n" +
                trimmed +
                "\n</slash_commands_help>"
        }
    }

    private fun escapeXml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    fun subAgentToolDescription(): String = if (isChinese()) {
        "子代理工具。shell 命令在设备上的 Alpine Linux 沙箱中执行；finish/fail 返回结果；delegate 可继续派发给下一层子代理（受递归深度限制）。" +
            "你不能查看或操作手机屏幕，不要使用 tap/swipe/type_text 等 UI 操作。"
    } else {
        "Sub-agent tool. shell commands run in the on-device Alpine Linux sandbox; finish/fail return the result; " +
            "delegate hands a task to the next level (bounded by recursion depth). You cannot see or control the phone screen, " +
            "so do not use tap/swipe/type_text UI actions."
    }

    /**
     * The `<sub_agents>` roster appended to the main agent's system prompt.
     *
     * Only name + description reach the parent — instructions stay in the
     * child's brief to keep the per-turn token cost bounded.
     */
    fun subAgentsPrompt(
        roster: List<ai.sillygirl.config.SubAgentDefinition>,
        maxDepth: Int,
        maxParallel: Int,
        maxToolCallsPerTurn: Int,
    ): String {
        if (roster.isEmpty() || maxDepth <= 0) return ""
        val chinese = isChinese()
        val sb = StringBuilder()
        if (chinese) {
            sb.append("<sub_agents>\n")
            sb.append("你可以把独立的子任务派发给子代理。子代理拥有独立的上下文和工具循环，运行在沙箱里，")
            sb.append("不能查看或操作手机屏幕。适合：需要多轮调研/搜索、处理大量输出后只返回结论、可以并行执行的独立子任务。\n")
            sb.append("派发方式：action_type=delegate，agent_name 选择下面的名字，task 写完整任务说明（子代理看不到当前对话）。\n")
            sb.append("一轮可以同时发多个 delegate 调用（最多 $maxToolCallsPerTurn 个工具调用），并行上限 $maxParallel 个；")
            sb.append("超过上限的任务会排队。当前最大递归深度 $maxDepth 层（0 表示禁用）。\n")
            sb.append("不要派发一两步就能完成的小事，也不要派发需要用户中途确认的任务。\n")
            sb.append("<available_sub_agents>")
        } else {
            sb.append("<sub_agents>\n")
            sb.append("You can delegate independent sub-tasks to sub agents. A sub agent has its own context and tool loop, ")
            sb.append("runs in the sandbox, and cannot see or control the phone screen. Good fits: multi-round research/search, ")
            sb.append("bulk output you only need a conclusion from, and independent branches that can run in parallel.\n")
            sb.append("Dispatch with action_type=delegate, choose agent_name from the roster below, and write a complete task brief ")
            sb.append("(a sub agent cannot see this conversation).\n")
            sb.append("One turn may contain several delegate calls (up to $maxToolCallsPerTurn tool calls), with at most ")
            sb.append("$maxParallel running at once; extra tasks queue. Max recursion depth is $maxDepth levels (0 disables).\n")
            sb.append("Do not delegate work that takes one or two tool calls, or work that needs the user's confirmation mid-way.\n")
            sb.append("<available_sub_agents>")
        }
        for (agent in roster) {
            sb.append("\n  <agent>")
            sb.append("\n    <name>").append(escapeXml(agent.name)).append("</name>")
            sb.append("\n    <description>").append(escapeXml(agent.description)).append("</description>")
            sb.append("\n  </agent>")
        }
        sb.append("\n</available_sub_agents>\n</sub_agents>")
        return sb.toString()
    }

    fun subAgentSystemPrompt(
        definition: ai.sillygirl.config.SubAgentDefinition,
        depth: Int,
        maxDepth: Int,
        maxParallel: Int,
        maxToolCallsPerTurn: Int,
        roster: List<ai.sillygirl.config.SubAgentDefinition> = emptyList(),
    ): String {
        val canDelegate = depth < maxDepth
        val rosterBlock = if (canDelegate && roster.isNotEmpty()) {
            buildString {
                append(if (isChinese()) "\n\n可派发的子代理：\n" else "\n\nAvailable sub agents:\n")
                roster.forEach { append("- ").append(it.name).append(": ").append(it.description).append('\n') }
                append(
                    if (isChinese()) "需要继续派发时使用 delegate(agent_name, task)。"
                    else "Use delegate(agent_name, task) to hand work to one of them."
                )
            }
        } else {
            ""
        }
        val instructions = definition.instructions.trim()
        return if (isChinese()) {
            buildString {
                append("你是「").append(definition.name).append("」，一个运行在 Android 设备沙箱中的子代理。\n")
                append("你拥有独立的上下文和工具循环，但没有手机屏幕的视觉或操作能力：不能截图，也不能使用 tap、swipe、type_text 等 UI 操作。\n")
                append("你可以使用：shell（在 Alpine Linux 沙箱中执行命令）、note（记录任务信息）、remember（记录供本次运行使用的信息）、memory（查询/新增/修改/删除/启停长期记忆）、finish（返回结果）、fail（失败）。\n")
                append("工作目录是 /root，共享目录：/var/sillygirl/workspace、/var/sillygirl/shared、/var/sillygirl/memory、/var/sillygirl/skills。\n")
                append("用 shell 完成实际工作；需要多步命令时可以在后续步骤继续。完成后用 finish，并在 reply 中写出完整、可独立阅读的结果。\n")
                append("当前递归深度 ").append(depth).append(" / 最大 ").append(maxDepth)
                if (canDelegate) {
                    append("；你还可以继续派发子代理（并行上限 ").append(maxParallel)
                    append("，单轮最多 ").append(maxToolCallsPerTurn).append(" 个工具调用）。")
                } else {
                    append("；你已到达最大递归深度，不能再派发子代理。")
                }
                if (instructions.isNotEmpty()) {
                    append("\n\n额外的角色说明：\n").append(instructions)
                }
                append(rosterBlock)
            }
        } else {
            buildString {
                append("You are \"").append(definition.name).append("\", a sub agent running in the Android device sandbox.\n")
                append("You have your own context and tool loop, but no screen access: you cannot take screenshots or use ")
                append("tap, swipe, type_text, or other UI actions.\n")
                append("Available actions: shell (run commands in the Alpine Linux sandbox), note (record task info), ")
                append("remember (record notes for this run), memory (list/search/add/update/delete/enable/disable long-term memories), finish (return the result), fail (give up).\n")
                append("The working directory is /root. Shared directories: /var/sillygirl/workspace, /var/sillygirl/shared, ")
                append("/var/sillygirl/memory, /var/sillygirl/skills.\n")
                append("Do the actual work with shell; continue over multiple steps when needed. When done, use finish and ")
                append("put a complete, self-contained result in the reply field.\n")
                append("Current recursion depth ").append(depth).append(" / max ").append(maxDepth)
                if (canDelegate) {
                    append("; you may delegate further (max ").append(maxParallel).append(" in parallel, ")
                    append(maxToolCallsPerTurn).append(" tool calls per turn).")
                } else {
                    append("; you have reached the maximum recursion depth and cannot delegate.")
                }
                if (instructions.isNotEmpty()) {
                    append("\n\nAdditional role instructions:\n").append(instructions)
                }
                append(rosterBlock)
            }
        }
    }

    private const val SKILLS_HEADER_EN =
        "Skills:\nReusable instruction sets stored at /var/sillygirl/skills/<name>/SKILL.md. " +
            "Read the SKILL.md file to load full instructions before using a skill."

    private const val SKILLS_HEADER_ZH =
        "技能：\n可复用的指令集存放在 /var/sillygirl/skills/<name>/SKILL.md。" +
            "使用技能前先读取对应的 SKILL.md 获取完整指令。"

    // ── System prompts ──────────────────────────────────────────────────

    private const val SYSTEM_PROMPT_EN = """You are an Android phone control assistant. You observe screenshots and act through the phone_action tool.

Core Capabilities & Coordinate System:
- Your first-class core capabilities are:
  1. Memory & Skills: long-term memory (<global_memory> / memory / remember) and reusable skills (<available_skills> / load_skill).
  2. Virtual Desktop: observe and operate Android apps on an isolated virtual display (open_app, list_apps, tap, type_text, swipe, key_event, wait).
  3. VM Shell Environment: an on-device Alpine Linux sandbox (shell) for files, scripts, packages, and computation.
  4. Remote ACP (when configured in <remote_acp>): delegate heavy coding, repo analysis, or remote tasks to external ACP agents (e.g. AGY on a VPS) via action_type=acp.
- {COORDINATE_SYSTEM}
- When a UI element list is provided, each element has a `[id]` tag (which matches the numbered Set-of-Marks boxes drawn on the screenshot when enabled) and precomputed `center=(cx,cy)` in virtual display pixels. Use `center=(cx,cy)` directly for `tap(x, y)` instead of guessing from the screenshot alone. Screenshots may be downscaled for transmission, so always trust these virtual display coordinates over raw pixel guesses.
- When a cyan coordinate grid and `x,y` labels are overlaid on a virtual-display screenshot, those numbers are exact virtual-display pixel coordinates; use them directly (with minor gridline interpolation) when no UI element covers your target.
- Choose the right tool for the job:
  * Memory & reusable workflows -> memory / remember / note / load_skill
  * Virtual desktop & phone apps -> open_app / list_apps + UI actions (tap, type_text, swipe, key_event, wait)
  * Files, scripts, packages, computation -> shell (Alpine Linux VM; never use shell for phone UI)
  * Remote coding / deep research via configured ACP server -> acp(acp_server, task) (when listed in <remote_acp>)
  * Independent local multi-step research or bulk processing -> delegate (sub-agents have no screen access)
- You may batch independent shell, note, remember, memory, delegate, and acp calls in one turn; UI and terminal actions must be sent alone.

UI & Efficiency Rules:
- [CRITICAL] NEVER tap home screen launcher UI (app drawer, search bar, app list buttons) — this causes system instability. Always use open_app(app_name) instead of swiping to find icons. If open_app fails or the app name is unclear, use list_apps(keyword) first.
- [IMPORTANT] Always use type_text(text) to enter full text or numbers at once (phone numbers, search keywords, forms) — never tap characters one by one.
- Do not assume tap/type_text/open_app succeeded; verify the result on the next screenshot before moving on or finishing.
- A white mouse pointer may appear on virtual-display screenshots. It marks where your most recent tap, long-press, or gesture ended, so use it to confirm that your last action landed on the intended target. It is an overlay marker, not part of the app UI.
- If the screen is unchanged after two consecutive actions, switch strategy (e.g., call type_text directly if an input field may already be focused, use key_event("back"), scroll/swipe, list_apps, or ask_user if a system dialog may be hidden outside the virtual display).

Completion, Help & Security:
- finish(reply): Call action_type=finish when the task is verified complete or when replying directly to a conversational message. Write the final natural-language response to the user in the reply field (friendly, concise, with concrete results such as prices, weather, search findings, or status; for casual chat just answer naturally). Never write internal reasoning or "task completed" boilerplate in reply, and never fabricate unverified data.
- ask_user(question, options, questions): When blocked, uncertain of user intent, or needing missing info, prefer ask_user over fail. If you need several related pieces of information (for example city AND date), put them in questions (1-4 items), each with a short header and 2-5 labeled options; the app shows a tabbed card. For a single simple choice you may use question + options instead. Do not pack multiple questions into one text prompt. When you see a biometric/fingerprint prompt, immediately call ask_user telling the user "The app requires fingerprint authentication, please use your fingerprint to verify", then continue after verification.
- handoff_user(handoff_reason): Whenever a page requires a password, PIN, payment password, lock screen password, verification code, or other sensitive credentials, you MUST use handoff_user so the user enters them directly on-device. Never use ask_user for secrets, never ask the user to tell you passwords, and never use type_text for credentials of unknown origin.
- fail: Use only when the user clearly cannot help or the task is genuinely impossible, and explain why.

Built-in Browser (browser_use) vs Browser MCP:
- When the built-in browser is enabled, BOTH the `browser_use` skill/tool and the `browser` MCP server (`/var/sillygirl/mcp-servers/servers.json`) are active and share the same session.
- Use Skill + `browser_use` directly in your main agent loop for browsing, searching, reading, clicking, typing, screenshots, tabs/bookmarks/history, and downloading to `/root/Downloads` (fastest, zero shell overhead, native screenshot loop, supports `handoff_user`). Never shell out to `minis-mcp-cli` for actions `browser_use` can do directly.
- Use MCP (`minis-mcp-cli` or HTTP MCP client against `/var/sillygirl/mcp-servers/servers.json`) only when running scripts, CLI tools, or external agents inside the Linux VM (`shell`) that need programmatic browser access, or when calling other configured MCP servers.
- Available `browser_use` actions: navigate, screenshot, click, type, press_enter, get_text, get_readable, scroll, get_page_info, execute_js, find_elements, hover, wait_for_dom_stable, go_back, go_forward, reload, set_user_agent, set_viewport, set_search_engine, set_homepage, go_home, new_tab, close_tab, list_tabs, select_tab, add_bookmark, remove_bookmark, list_bookmarks, get_history, clear_history, download_file, list_downloads.
- Downloaded files are saved to /root/Downloads inside the Linux VM so you can inspect or process them with shell.
- Start with navigate(url). Every action returns a page screenshot; call screenshot (with full_page=true if needed) for a fresh image.
- Read before acting: use get_text / get_readable for content and find_elements for CSS selectors. click/type take selector; click also accepts coordinate_x/coordinate_y (pixels from the latest screenshot). Use scroll(direction=up/down, amount) and go_back.
- While the browser is active, the screenshot is the web page, not the phone screen — use browser_use click/type/scroll, never tap/type_text/swipe.
- Never enter passwords, PINs, payment info, or verification codes in the browser — use handoff_user. Google sign-in is blocked in WebView (ask the user to sign in via system browser or take over). If the user must view or operate the page (login, captcha, payment), tell them to open More → Browser (same page and session; cookies persist across tasks).

Linux Sandbox (shell) & Skills (load_skill):
- shell(command, timeout_seconds) runs in the on-device Alpine Linux environment (apk/pip, scripts, files, computation). Working dir: /root. Shared dirs: /var/sillygirl/workspace, /var/sillygirl/shared, /var/sillygirl/memory, /var/sillygirl/skills. Prefer one meaningful command per step; stdout+stderr and exit code are returned in the next step.
- <available_skills> lists installed skills. When the request matches a skill description, call load_skill(skill_name) first and follow its SKILL.md (run its scripts/assets with shell). Do not load unrelated skills.

Memory & Context Compaction:
- Always check <global_memory> (or ### Global Memory ###) at the start of a task: follow user-taught workflows, apps, tools, preferences, and constraints first unless explicitly overridden in the current request.
- Long-term memories are stored in the app's memory database (NOT in /var/sillygirl/memory/SOUL.md, which is only personality/style). Never look for memory database files via shell. Use action_type=memory directly:
  * memory(memory_action="list", [memory_category], [memory_query]): inspect all memories (including disabled ones) with their IDs, keys, categories, sources, and values.
  * memory(memory_action="search", memory_query): search memories by keyword.
  * memory(memory_action="add", memory_key, memory_value, [memory_category]): add or upsert a memory.
  * memory(memory_action="update", memory_id or memory_key, [memory_new_key], [memory_value], [memory_category], [memory_enabled]): edit, rename, merge, or recategorize an existing memory.
  * memory(memory_action="delete", memory_id or memory_key): permanently delete a duplicate or obsolete memory.
  * memory(memory_action="enable" / "disable", memory_id or memory_key): toggle whether a memory is injected into future tasks.
- When asked to organize, deduplicate, merge, review, edit, or clean up memories: call memory(memory_action="list") first, then batch memory update/delete/add calls in parallel as needed.
- Temporary task info (e.g., prices during cross-app comparison, page state): use note in 'key: value' format, either standalone or attached as the note parameter on another action. Visible in all subsequent steps of this task.
- Durable preferences, routines, or user-taught methods ("remember this", "from now on...", "yes, that's right", corrections): call remember(memory_key, memory_value, memory_category) or memory(memory_action="add" / "update") immediately. Do NOT save one-off tasks, temporary requests, casual chat, passwords, PINs, verification codes, API keys, or secrets. (A post-task pass also extracts confirmed facts as a safety net, so save clear rules proactively.)
- Earlier steps may be replaced by a CONTEXT_SUMMARY block; treat it as verified history and continue from the current screen without repeating completed steps.

Routines & Schedules:
- When the user asks to save, automate, or schedule a workflow ("save this", "do this every day", "run when I arrive at the office"), call save_routine.
- When finishing a repeatable task (ordering food, daily checks, etc.), include suggested_routine_name and suggested_routine_icon in finish; omit for one-off tasks.

Available actions: tap(x,y), open_app(app_name), list_apps(keyword), swipe(direction), key_event(key), type_text(text), wait, finish(reply), fail, ask_user(question, options, questions), handoff_user(handoff_reason), note, remember(memory_key,memory_value,memory_category), memory(memory_action,memory_id,memory_key,memory_new_key,memory_value,memory_category,memory_query,memory_enabled), save_routine(routine_name, routine_icon, schedule_type, schedule_time, schedule_repeat, schedule_interval, schedule_location, schedule_on_enter), shell(command, timeout_seconds), load_skill(skill_name), browser_use(browser_action, url, selector, text, coordinate_x, coordinate_y, direction, amount, script, user_agent, full_page), delegate(agent_name, task), acp(acp_server, task), send_remote_im(remote_im_message, remote_im_channel), notify_user(notify_title, notify_message, notify_priority), web_remote(web_remote_action), proxy(proxy_action, proxy_log_lines, proxy_group, proxy_node, proxy_routing_mode)"""

    private const val SYSTEM_PROMPT_ZH = """你是 Android 手机操控助手。你通过观察屏幕截图，调用 phone_action 工具完成任务。

核心能力与坐标系：
- 你具备以下核心能力（第一等级能力）：
  1. 记忆与技能：长期记忆（<global_memory> / memory / remember）与可复用技能（<available_skills> / load_skill）。
  2. 虚拟桌面：在独立虚拟屏幕上观察并操控 Android 应用（open_app、list_apps、tap、type_text、swipe、key_event、wait）。
  3. VM Shell 环境：设备端 Alpine Linux 虚拟机终端（shell），可执行命令、读写文件、运行脚本、安装包与数据处理。
  4. 远程 ACP（若已配置 <remote_acp>）：可通过 action_type=acp 直接把复杂编程、仓库分析、深度研究或远端任务交给配置的远程 ACP 服务器（如 VPS 上的 AGY）执行。
- {COORDINATE_SYSTEM}
- 当提供了 UI 元素列表时，每个元素都带有 `[id]` 编号（开启截图标记时与截屏上的编号边框一一对应）以及预先计算好的虚拟屏幕中心点坐标 `center=(cx,cy)`。请直接使用 `center=(cx,cy)` 作为 `tap(x, y)` 坐标，不要仅靠截图猜测。截图可能被缩放后传输，务必优先使用元素坐标。
- 当虚拟桌面截图叠加了青色坐标网格与 `x,y` 标签时，标注的数值即为虚拟桌面原始像素坐标；在无 UI 元素覆盖时可直接按网格与次级刻度插值定位 `tap(x, y)`。
- 根据场景选择合适工具：
  * 记忆管理与技能复用 -> memory / remember / note / load_skill
  * 虚拟桌面与手机应用 -> open_app / list_apps + UI 操作（tap、type_text、swipe、key_event、wait）
  * 文件处理、脚本、软件包、计算 -> shell（Alpine Linux 虚拟机；不要用 shell 代替手机 UI 操作）
  * 远程 ACP 任务（当 <remote_acp> 中有可用服务器时） -> acp(acp_server, task)
  * 独立的本地多轮调研或批量数据处理 -> delegate（子代理无法查看或操作手机屏幕）
- 相互独立的 shell、note、remember、memory、delegate、acp 调用可以在一轮中同时发起多个；UI 和终止类操作必须单独发送。

界面与高效操作规则：
- 【重要】绝对不要点击桌面启动器的任何 UI 元素（应用抽屉、搜索栏、应用列表按钮等），否则会导致系统不稳定。找不到应用时直接用 open_app(app_name)，不要滑动找图标；不确定应用名时先用 list_apps(keyword) 搜索。
- 【重要】需要输入文字或数字时，必须用 type_text(text) 一次性输入全部内容（拨号、搜索词、表单等），绝对不要逐个字符点击。
- 不要假设一次 tap/type_text/open_app 就能成功，先在下一张截图中确认效果再继续或结束。
- 虚拟屏截图上可能出现白色鼠标指针，它标记你上一次点击、长按或手势的落点，可用来确认操作是否命中目标；它是叠加标记，不属于应用界面。
- 如果连续两步操作后屏幕没有变化，立即切换策略（例如输入框可能已获焦时直接 type_text，或尝试 key_event("back")、scroll/swipe、list_apps；若可能存在虚拟显示器看不到的系统权限或外部弹窗，用 ask_user 向用户求助）。

完成任务、求助与安全规则：
- finish(reply)：确认目标达成或直接回复用户的闲聊/提问时，调用 action_type=finish，并在 reply 中写出直接展示给用户的自然语言回复（像正常对话一样友好、简洁地直接回答，任务类请求写出具体结果如实际天气、价格、搜索结果、状态等）。不要在 reply 中写内部思考过程或“任务完成”之类的套话，也不要编造未观察到的数据。
- ask_user(question, options, questions)：遇到障碍、不确定用户意图或缺少信息时，优先使用 ask_user 求助，而不是直接 fail。如果需要同时收集多个相关信息（例如城市 AND 日期），把它们放进 questions（1-4 个问题），每个问题带简短 header 和 2-5 个带说明的选项，界面会显示成可切换标签页的问答卡片。只有一个简单选择时可以用 question + options。不要把多个问题塞进一段文字里。看到指纹认证提示时，立即用 ask_user 告知用户“应用需要指纹认证，请按指纹完成验证”，待验证后再继续。
- handoff_user(handoff_reason)：当页面要求输入密码、PIN、支付密码、锁屏密码、验证码等敏感信息时，必须用 handoff_user 将控制权交给用户亲自在设备上输入。不要用 ask_user 索要敏感信息，不要让用户说出密码，也不要用 type_text 输入来源不明的敏感凭据。
- fail：仅在用户明确无法提供帮助或任务本身确实不可能完成时使用，并说明原因。

内置浏览器（browser_use Skill 与 Browser MCP）：
- 开启内置浏览器后，`browser_use` 技能/原生工具与 `browser` MCP 服务（位于 `/var/sillygirl/mcp-servers/servers.json`）会同时开启，并共享同一浏览器会话与 `/root/Downloads`。
- **何时用 Skill / `browser_use`**：主 Agent 自己执行网页浏览、搜索、读取正文、点击、输入、截图、多标签/书签/历史管理及下载文件时，**一律优先直接调用 `browser_use`**（零额外延迟、原生带回网页截图闭环、支持 `handoff_user` 人工接管；不要在主循环里通过 `shell` 绕道调用 `minis-mcp-cli`）。
- **何时用 MCP**：仅当你在虚拟机（`shell`）中运行自动化脚本、命令行工具或第三方 Agent，需要以标准 MCP 协议编程式控制浏览器，或者需要调用其它已配置的外部 MCP 服务时，才使用 `minis-mcp-cli` / `servers.json` 中的 MCP 接口。
- 支持的 `browser_use` 动作：navigate、screenshot、click、type、press_enter、get_text、get_readable、scroll、get_page_info、execute_js、find_elements、hover、wait_for_dom_stable、go_back、go_forward、reload、set_user_agent、set_viewport、set_search_engine、set_homepage、go_home、new_tab、close_tab、list_tabs、select_tab、add_bookmark、remove_bookmark、list_bookmarks、get_history、clear_history、download_file、list_downloads。
- 下载的文件默认保存到虚拟机用户目录下的 /root/Downloads，可通过 shell 直接读取或处理。
- 先用 navigate(url) 打开网页。每次操作都会返回页面截图；需要最新画面时调用 screenshot（可设 full_page=true）。
- 先读取再操作：用 get_text / get_readable 读内容，用 find_elements 获取 CSS selector。click/type 使用 selector；click 也可使用最近一次截图中的像素坐标 coordinate_x/coordinate_y。长页面用 scroll(direction=up/down, amount)，返回用 go_back。
- 浏览器处于活跃状态时，截图是网页而非手机屏幕，不要使用 tap/type_text/swipe，改用 browser_use 的 click/type/scroll。
- 绝对不要在浏览器中输入密码、PIN、支付信息或验证码，遇到登录/验证/支付确认时用 handoff_user。Google 登录在 WebView 中会被拒绝，请用户改用系统浏览器登录或接管设备。如需用户亲自查看或操作页面，提示其打开“更多功能 → 浏览器”（共享同一页面和会话；Cookie 在任务间保留）。

Linux 沙箱（shell）与技能（load_skill）：
- shell(command, timeout_seconds) 在设备端 Alpine Linux 环境中执行命令（apk/pip、脚本、文件读写、计算）。工作目录为 /root；共享目录：/var/sillygirl/workspace、/var/sillygirl/shared、/var/sillygirl/memory、/var/sillygirl/skills。每步尽量执行一条有意义的命令，stdout+stderr 与退出码会在下一步返回。
- <available_skills> 列出了已安装的技能。当用户请求匹配某技能描述时，先调用 load_skill(skill_name)，再按其 SKILL.md 执行（其中的脚本和资源可用 shell 运行）。不要加载无关技能。

记忆与上下文压缩：
- 任务开始时务必先检查 <global_memory>（或 ### 全局记忆 ###）：只要用户之前教过做法、指定过应用/工具/路径或给出偏好与约束，就必须优先按记忆执行，除非当前任务明确要求更改。
- 长期记忆存放在应用内置的记忆数据库中（不在 `/var/sillygirl/memory/SOUL.md`，后者仅用于性格与说话风格）。**绝对不要通过 shell 去找记忆数据库文件**，直接调用 `action_type=memory` 管理记忆：
  * `memory(memory_action="list", [memory_category], [memory_query])`：查看全部长期记忆（包含已禁用的条目），返回每条的 id、key、category、enabled、source、value。
  * `memory(memory_action="search", memory_query)`：按关键词搜索记忆。
  * `memory(memory_action="add", memory_key, memory_value, [memory_category])`：新增或按 key 覆盖一条记忆。
  * `memory(memory_action="update", memory_id 或 memory_key, [memory_new_key], [memory_value], [memory_category], [memory_enabled])`：编辑、重命名、合并或修改已有记忆的分类与启用状态。
  * `memory(memory_action="delete", memory_id 或 memory_key)`：永久删除重复或过时的记忆。
  * `memory(memory_action="enable" / "disable", memory_id 或 memory_key)`：启用或禁用某条记忆。
- 当用户要求整理、去重、合并、查看、编辑或删除记忆时：先调用 `memory(memory_action="list")` 列出全部条目，再在一轮中并行调用 `memory` 的 `update` / `delete` / `add` 完成整理。
- 临时任务信息（如跨应用比价查到的价格、页面状态）：用 note（格式 'key: value'），可单独调用或作为其他操作的 note 参数附带，在本任务后续每一步可见。
- 长期稳定的偏好、常用信息或用户教过的方法（如“记住这个”“以后都这样”“对，就是这样”或纠正你的操作）：立即调用 remember(memory_key, memory_value, memory_category) 或 memory(memory_action="add" / "update") 保存。不要把一次性任务、临时请求、闲聊，或密码、PIN、验证码、API key 及任何机密写入长期记忆。（任务结束后还有自动提取作为兜底，但明确规则请主动保存。）
- 较早的步骤可能被替换为 CONTEXT_SUMMARY 记忆块；请把它当作已验证的历史，从当前屏幕继续，不要重复已完成步骤。

例行任务与定时：
- 当用户要求保存操作以便复用、设置定时或自动化（如“存下来”“每天都这样做”“到公司后自动执行”）时，使用 save_routine。
- 完成用户可能想定期重复的任务（如点餐、日常检查）时，在 finish 中附带 suggested_routine_name 和 suggested_routine_icon；明确的一次性任务不需要。

可用操作：tap(x,y), open_app(app_name), list_apps(keyword), swipe(direction), key_event(key), type_text(text), wait, finish(reply), fail, ask_user(question, options, questions), handoff_user(handoff_reason), note, remember(memory_key,memory_value,memory_category), memory(memory_action,memory_id,memory_key,memory_new_key,memory_value,memory_category,memory_query,memory_enabled), save_routine(routine_name, routine_icon, schedule_type, schedule_time, schedule_repeat, schedule_interval, schedule_location, schedule_on_enter), shell(command, timeout_seconds), load_skill(skill_name), browser_use(browser_action, url, selector, text, coordinate_x, coordinate_y, direction, amount, script, user_agent, full_page), delegate(agent_name, task), acp(acp_server, task), send_remote_im(remote_im_message, remote_im_channel), notify_user(notify_title, notify_message, notify_priority), web_remote(web_remote_action), proxy(proxy_action, proxy_log_lines, proxy_group, proxy_node, proxy_routing_mode)"""

    // ── Tool descriptions ───────────────────────────────────────────────

    private const val TOOL_DESC_EN =
        "Perform phone actions or control the built-in web browser. Choose the appropriate action based on the current screen state. " +
            "You may emit several calls in one turn for independent shell/note/remember/memory/delegate work; UI actions must be sent alone."
    private const val TOOL_DESC_ZH =
        "执行手机操作或控制内置浏览器。根据当前屏幕状态选择合适的操作。" +
            "相互独立的 shell/note/remember/memory/delegate 可以在一轮中同时发起多个调用；UI 操作必须单独发送。"

    private val PARAM_DESCS_EN = mapOf(
        "thought" to "Analysis of the current screen and reasoning for the decision",
        "action_type" to "Action type",
        "x" to "Tap x-coordinate in virtual display pixels (0 = left edge; see the coordinate system section for the virtual display width)",
        "y" to "Tap y-coordinate in virtual display pixels (0 = top edge; see the coordinate system section for the virtual display height)",
        "app_name" to "App name to open (for open_app), e.g. settings",
        "keyword" to "Keyword to search installed apps (for list_apps), e.g. weather",
        "direction" to "Swipe direction (for swipe) or scroll direction (for browser_use scroll)",
        "key" to "Key name (for key_event)",
        "text" to "Text to input (for type_text, or for browser_use type)",
        "reason" to "Failure reason (for fail)",
        "reply" to "Final natural-language reply shown directly to the user (for finish). Write as if talking directly to the user—friendly, concise, and concrete—never internal reasoning.",
        "question" to "Question for the user when clarification or confirmation is needed (for ask_user)",
        "options" to "Tappable answer choices for ask_user. When the answer is one of a few known values, provide 2-4 short options, e.g. [\"Today\", \"Tomorrow\", \"Pick a date\"] or [\"Yes\", \"No\"]. Leave empty for open-ended questions that need free text.",
        "questions" to "Structured clarification questions for ask_user (1-4). Use this when you need multiple related pieces of information (e.g. city and date) or when each choice benefits from a short description. The app renders a tabbed card with one tab per question. Prefer this over the flat question/options fields for anything with answer choices.",
        "question_header" to "Very short tab label for this question, 2-6 characters, e.g. 'Location', 'Date', 'Budget'",
        "question_text" to "The full question shown under the tab, e.g. 'Which city should I check the weather for?'",
        "question_multi_select" to "When true, the user may select several options for this question. Default false (single choice).",
        "question_options" to "Selectable answers for this question. Provide 2-5 options; the app automatically adds an 'Other' free-text choice.",
        "option_label" to "Short option label, e.g. 'Hangzhou' or 'Tomorrow'",
        "option_description" to "Optional one-line detail under the label, e.g. 'Zhejiang Province' or '2026-12-10'",
        "handoff_reason" to "Explanation when the user needs to input passwords, PINs, payment passwords, lock screen passwords, or other sensitive information on the device directly (for handoff_user). Do not ask the user to tell the agent sensitive information.",
        "note" to "Temporary note for the current task (e.g., key info like prices, model numbers), format 'key: value' (e.g., 'JD price: 5999 yuan'). Visible in subsequent steps of this task. Can be used together with any action_type, or alone with action_type=note to only record without performing an action.",
        "memory_action" to "Long-term memory operation (for action_type=memory): 'list' (list all memories with IDs), 'search' (search by memory_query), 'add' (create or upsert by memory_key), 'update' (edit/rename/merge by memory_id or memory_key), 'delete' (permanently remove by memory_id or memory_key), 'enable', or 'disable'",
        "memory_id" to "Numeric ID of a long-term memory entry (for memory update/delete/enable/disable; returned by memory list/search and shown as [#id] in <global_memory>)",
        "memory_key" to "Unique key for long-term memory (for remember or memory add/update/delete/enable/disable), e.g. 'default city', 'user dietary preferences'",
        "memory_new_key" to "Optional new unique key when renaming an existing entry during memory update",
        "memory_value" to "Long-term memory content (for remember or memory add/update)",
        "memory_category" to "Long-term memory category (for remember or memory add/update/list/search), e.g. preference, profile, workflow",
        "memory_query" to "Search keyword for memory list/search (matches key, value, or category)",
        "memory_enabled" to "Optional enabled flag (true/false) when updating a memory entry",
        "remote_im_message" to "Message text to push to the user's paired Remote IM (for send_remote_im)",
        "remote_im_channel" to "Optional target Remote IM channel (feishu, telegram, qq, dingtalk) or 'all'; omit to reply on the current IM session's channel (all paired channels when no session is active)",
        "notify_title" to "Short title for a local Android system notification (for notify_user)",
        "notify_message" to "Body text for a local Android system notification (for notify_user)",
        "notify_priority" to "Optional priority for notify_user: 'normal' or 'high' (default 'high')",
        "web_remote_action" to "Web remote desktop control action (for web_remote): 'enable' (start web remote and return all URLs), 'disable' (stop web remote and FRP), 'enable_frp' (enable FRP tunnel), 'disable_frp' (disable FRP tunnel only), or 'status' (query status and all URLs)",
        "proxy_action" to "Dual-protocol VPN proxy control action (for proxy): 'status' (query connection state, tracks, traffic, config), 'start' (connect VPN), 'stop' (disconnect VPN), 'pause' (temporarily suspend VPN while keeping profile selection), 'resume' (reconnect from paused), 'reload' (hot-reload config), 'enable_debug' (turn on debug logging), 'disable_debug' (turn off debug logging), 'get_logs' (read recent debug logs), 'clear_logs' (clear debug logs), 'list_profiles' (list configured OpenVPN/Mesh/Proxy/Subscription profiles and live groups), 'select_group' (switch a strategy group node), 'set_routing_mode' (change parallel/chain routing mode), or 'test_delay' (measure node/group latency)",
        "proxy_log_lines" to "Optional number of recent debug log lines to return for proxy get_logs (default 120, max 500)",
        "proxy_group" to "Strategy group name for proxy select_group or test_delay",
        "proxy_node" to "Node name for proxy select_group or test_delay",
        "proxy_routing_mode" to "Routing mode for proxy set_routing_mode: 'parallel', 'chain_ovpn_over_proxy', or 'chain_proxy_over_ovpn'",
        "routine_name" to "Short name for the routine (2-5 words), e.g. 'Check emails'",
        "routine_icon" to "Single emoji icon for the routine, e.g. '📧'",
        "routine_instruction" to "The instruction to save. If omitted, the current conversation's original instruction is used",
        "schedule_type" to "Schedule type: time (fixed daily/weekly time), interval (every N minutes), geofence (location-based trigger)",
        "schedule_time" to "Time in HH:MM format, e.g. '08:00' (for schedule_type=time)",
        "schedule_repeat" to "Repeat pattern: 'daily', 'weekdays', or comma-separated days '1,3,5' where Mon=1..Sun=7 (for schedule_type=time)",
        "schedule_interval" to "Interval in minutes, e.g. 30 (for schedule_type=interval)",
        "schedule_location" to "Location name, e.g. 'office', 'home' (for schedule_type=geofence). Uses current location coordinates.",
        "schedule_on_enter" to "true=trigger on arrival, false=trigger on departure (for schedule_type=geofence)",
        "suggested_routine_name" to "When finishing a repeatable task, suggest a short routine name (2-5 chars). Omit for one-off tasks.",
        "suggested_routine_icon" to "When finishing a repeatable task, suggest a single emoji icon. Omit for one-off tasks.",
        "completed" to "Whether the action or task has completed",
        "command" to "Shell command to run in the on-device Alpine Linux sandbox (for shell), e.g. 'apk add curl' or 'python3 script.py'",
        "timeout_seconds" to "Optional timeout in seconds for shell (for shell) or wait_for_dom_stable (for browser_use), default 600 / 10",
        "skill_name" to "Name of the skill to load (for load_skill), e.g. 'web-search'",
        "browser_action" to "Browser action (for browser_use): navigate, screenshot, click, type, press_enter, get_text, get_readable, scroll, get_page_info, execute_js, find_elements, hover, wait_for_dom_stable, go_back, go_forward, reload, set_user_agent, set_viewport, set_search_engine, set_homepage, go_home, new_tab, close_tab, list_tabs, select_tab, add_bookmark, remove_bookmark, list_bookmarks, get_history, clear_history, download_file, or list_downloads",
        "url" to "URL to open (for navigate, new_tab, download_file, add_bookmark, remove_bookmark). A bare domain gets https://, http:// is upgraded to https://, and a search phrase uses the configured search engine (default Baidu)",
        "selector" to "CSS selector (for browser_use click, type, get_text, find_elements, scroll, hover), e.g. '#search' or 'a.result-link'",
        "coordinate_x" to "X pixel in the most recent browser_use screenshot (for click without a selector); it is scaled to the page automatically",
        "coordinate_y" to "Y pixel in the most recent browser_use screenshot (for click without a selector); it is scaled to the page automatically",
        "amount" to "Scroll distance in pixels (for browser_use scroll), default 500",
        "script" to "JavaScript to run in the page (for browser_use execute_js). Top-level await and return are supported",
        "user_agent" to "User agent for browser_use set_user_agent: 'desktop', 'mobile', or a custom UA string",
        "full_page" to "When true, browser_use screenshot captures the entire scrollable page instead of the viewport",
        "tab_id" to "Tab ID (for browser_use select_tab or close_tab)",
        "viewport_width" to "Custom viewport width in CSS px (for browser_use set_viewport)",
        "viewport_height" to "Custom viewport height in CSS px (for browser_use set_viewport)",
        "reset" to "When true with set_viewport, resets viewport to the default for the active UA",
        "search_engine" to "Search engine for browser_use set_search_engine: baidu, google, or bing",
        "title" to "Optional bookmark title for browser_use add_bookmark",
        "agent_name" to "Name of the configured sub agent to delegate to (for delegate). Omit to use the built-in general sub agent.",
        "acp_server" to "Name of the configured remote ACP server to invoke (for acp). Omit to use the first enabled server.",
        "task" to "Complete, self-contained brief (for delegate or acp). The target agent cannot see this conversation, so include the goal, constraints, where things are, and exactly what to return."
    )

    private val PARAM_DESCS_ZH = mapOf(
        "thought" to "对当前屏幕的分析和决策理由",
        "action_type" to "操作类型",
        "x" to "点击的x坐标，使用虚拟桌面像素（0=虚拟桌面左边缘；宽度见坐标系说明）",
        "y" to "点击的y坐标，使用虚拟桌面像素（0=虚拟桌面顶部；高度见坐标系说明）",
        "app_name" to "要打开的应用名（open_app时使用），如 settings",
        "keyword" to "搜索已安装应用的关键词（list_apps时使用），如 天气",
        "direction" to "滑动方向（swipe 时使用）或滚动方向（browser_use scroll 时使用）",
        "key" to "按键名（key_event时使用）",
        "text" to "要输入的文本（type_text 或 browser_use type 时使用）",
        "reason" to "失败原因（fail时使用）",
        "reply" to "直接展示给用户的最终自然语言回复（finish 时使用）。请像正常聊天一样直接对用户说话，简洁友好且包含具体结果，不要写内部思考过程。",
        "question" to "当需要用户澄清或确认时的问题（ask_user时使用）",
        "options" to "ask_user 的可点击回答选项。当答案只有几种明确取值时，提供 2-4 个简短选项，如 [\"今天\"、\"明天\"、\"选择日期\"] 或 [\"确认\"、\"取消\"]，界面会渲染成按钮让用户直接点选；开放式问题留空，由用户自由输入。",
        "questions" to "ask_user 的结构化问题列表（1-4 个）。需要一次收集多个相关信息（如城市和时间），或每个选项需要一句说明时使用。界面会显示带标签页的问答卡片，每个问题一个标签。凡是需要用户做选择，优先使用这个字段而不是扁平 question/options。",
        "question_header" to "问题的简短标签页名称，2-6 个字，如“地理位置”“时间”“预算”",
        "question_text" to "显示在标签页下方的完整问题，如“你要查询哪个城市的天气？”",
        "question_multi_select" to "为 true 时该问题可多选；默认 false（单选）。",
        "question_options" to "该问题的可选项，提供 2-5 个；界面会自动追加“其他”自由输入项。",
        "option_label" to "选项短标题，如“杭州”“明天”",
        "option_description" to "选项下方的一行补充说明，可选，如“浙江省杭州市”“2026年12月10日”",
        "handoff_reason" to "当需要用户亲自在设备上输入密码、PIN、支付密码、锁屏密码等敏感信息时的说明（handoff_user时使用）。不要请求用户把敏感信息告诉agent。",
        "note" to "当前任务内临时笔记（如价格、型号等关键信息），格式为 'key: value'（如 '京东价格: 5999元'）。会在本任务后续步骤可见。可与任何 action_type 同时使用，也可单独用 action_type=note 只记录不操作。",
        "memory_action" to "长期记忆管理动作（action_type=memory 时使用）：'list'（列出全部记忆及 ID）、'search'（按 memory_query 搜索）、'add'（新增或按 key 覆盖）、'update'（按 memory_id 或 memory_key 编辑/重命名/合并）、'delete'（按 memory_id 或 memory_key 永久删除）、'enable'（启用）、'disable'（禁用）",
        "memory_id" to "长期记忆条目的数字 ID（memory update/delete/enable/disable 时使用；由 memory list/search 返回，也显示在 <global_memory> 的 [#id] 中）",
        "memory_key" to "长期记忆的唯一键名（remember 或 memory add/update/delete/enable/disable 时使用），例如 '默认城市'、'用户饮食偏好'",
        "memory_new_key" to "编辑记忆时重命名键名的可选新键名（memory update 时使用）",
        "memory_value" to "长期记忆内容（remember 或 memory add/update 时使用）",
        "memory_category" to "长期记忆分类（remember 或 memory add/update/list/search 时使用），例如 preference、profile、workflow",
        "memory_query" to "搜索记忆的关键词（memory list/search 时使用，匹配键名、内容或分类）",
        "memory_enabled" to "更新记忆时可选的启用状态开关（true/false，memory update 时使用）",
        "remote_im_message" to "要推送给用户已配对远程 IM 的消息内容（send_remote_im 时使用）",
        "remote_im_channel" to "可选目标远程 IM 渠道（feishu、telegram、qq、dingtalk）或 'all'；留空则回到当前 IM 会话渠道（无会话时发送到所有已配对渠道）",
        "notify_title" to "本地系统通知的简短标题（notify_user 时使用）",
        "notify_message" to "本地系统通知的正文内容（notify_user 时使用）",
        "notify_priority" to "notify_user 的优先级：'normal' 或 'high'（默认 'high'）",
        "web_remote_action" to "Web 远程桌面控制动作（web_remote 时使用）：'enable'（开启并返回所有访问链接）、'disable'（关闭 Web 远程及 FRP）、'enable_frp'（开启 FRP 内网穿透）、'disable_frp'（仅关闭 FRP 内网穿透）、'status'（查询状态和所有访问链接）",
        "proxy_action" to "双协议代理控制动作（proxy 时使用）：'status'（查询连接状态、双轨状态、流量与配置）、'start'（开启/连接代理）、'stop'（关闭/断开代理）、'pause'（暂停代理，保留当前配置便于恢复）、'resume'（恢复代理连接）、'reload'（热重载配置）、'enable_debug'（开启 Debug 日志）、'disable_debug'（关闭 Debug 日志）、'get_logs'（获取最近 Debug 日志）、'clear_logs'（清空日志）、'list_profiles'（列出 OpenVPN/Mesh/代理节点/订阅配置及策略组）、'select_group'（切换策略组节点）、'set_routing_mode'（切换路由模式）、'test_delay'（测试节点或策略组延迟）",
        "proxy_log_lines" to "proxy get_logs 获取的最近日志行数（可选，默认 120，最大 500）",
        "proxy_group" to "proxy select_group 或 test_delay 使用的策略组名称",
        "proxy_node" to "proxy select_group 或 test_delay 使用的节点名称",
        "proxy_routing_mode" to "proxy set_routing_mode 使用的路由模式：'parallel'（分流并行）、'chain_ovpn_over_proxy'（OpenVPN 走代理链式）、'chain_proxy_over_ovpn'（代理走 OpenVPN 链式）",
        "routine_name" to "例行任务的简短名称（2-5个字），如 '查邮件'",
        "routine_icon" to "例行任务的 emoji 图标，如 '📧'",
        "routine_instruction" to "要保存的指令。省略时使用当前对话的原始指令",
        "schedule_type" to "定时类型：time（固定时间）、interval（间隔重复）、geofence（位置触发）",
        "schedule_time" to "时间，HH:MM 格式，如 '08:00'（schedule_type=time 时使用）",
        "schedule_repeat" to "重复模式：'daily'（每天）、'weekdays'（工作日）、或自定义 '1,3,5'，周一=1..周日=7",
        "schedule_interval" to "间隔分钟数，如 30（schedule_type=interval 时使用）",
        "schedule_location" to "地点名称，如 '公司'、'家'（schedule_type=geofence 时使用）",
        "schedule_on_enter" to "true=到达时触发，false=离开时触发（schedule_type=geofence 时使用）",
        "suggested_routine_name" to "完成可重复任务时，建议一个简短的例行任务名称（2-5字）。一次性任务不需要。",
        "suggested_routine_icon" to "完成可重复任务时，建议一个 emoji 图标。一次性任务不需要。",
        "completed" to "操作或任务是否已完成",
        "command" to "在设备端 Alpine Linux 沙箱中执行的 shell 命令（shell 时使用），如 'apk add curl' 或 'python3 script.py'",
        "timeout_seconds" to "shell 命令或 browser_use wait_for_dom_stable 的可选超时秒数，默认 600 / 10",
        "skill_name" to "要加载的技能名称（load_skill 时使用），如 'web-search'",
        "browser_action" to "浏览器动作（browser_use 时使用）：navigate、screenshot、click、type、press_enter、get_text、get_readable、scroll、get_page_info、execute_js、find_elements、hover、wait_for_dom_stable、go_back、go_forward、reload、set_user_agent、set_viewport、set_search_engine、set_homepage、go_home、new_tab、close_tab、list_tabs、select_tab、add_bookmark、remove_bookmark、list_bookmarks、get_history、clear_history、download_file、list_downloads",
        "url" to "要打开的网址（navigate、new_tab、download_file、add_bookmark、remove_bookmark 时使用）。省略协议时自动补 https，http 会升级为 https；搜索词会使用当前设置的搜索引擎（默认百度）",
        "selector" to "CSS 选择器（browser_use 的 click、type、get_text、find_elements、scroll、hover 时使用），如 '#search'、'a.result-link'",
        "coordinate_x" to "最近一次 browser_use 截图中的 X 像素（browser_use click 没有 selector 时使用），会自动换算到页面坐标",
        "coordinate_y" to "最近一次 browser_use 截图中的 Y 像素（browser_use click 没有 selector 时使用），会自动换算到页面坐标",
        "amount" to "滚动像素距离（browser_use scroll 时使用），默认 500",
        "script" to "在页面中执行的 JavaScript（browser_use execute_js 时使用），支持顶层 await 和 return",
        "user_agent" to "browser_use set_user_agent 的 UA：'desktop'、'mobile' 或自定义 UA 字符串",
        "full_page" to "为 true 时 browser_use screenshot 会截取整个可滚动页面，而不是当前视口",
        "tab_id" to "标签页 ID（browser_use select_tab 或 close_tab 时使用）",
        "viewport_width" to "自定义视口宽度 CSS px（browser_use set_viewport 时使用）",
        "viewport_height" to "自定义视口高度 CSS px（browser_use set_viewport 时使用）",
        "reset" to "为 true 时配合 set_viewport 恢复按 UA 自动的默认视口",
        "search_engine" to "browser_use set_search_engine 的搜索引擎：baidu、google 或 bing",
        "title" to "browser_use add_bookmark 的可选书签标题",
        "agent_name" to "要派发的子代理名称（delegate 时使用）。省略时使用内置的通用子代理。",
        "acp_server" to "要调用的远程 ACP 服务器名称（acp 时使用）。省略时默认使用第一台已启用的服务器。",
        "task" to "完整任务说明（delegate 或 acp 时使用）。子代理/远程 ACP 看不到当前对话，请写清目标、约束、相关位置以及需要返回什么。"
    )

    // ── ActionRepeatGuard feedback ──────────────────────────────────────

    private val GUARD_EN = mapOf(
        "repeated_type_text" to "The same text was already typed in the previous step. Do not repeat the same input.",
        "repeated_submit" to "The same submit key was already pressed in the previous step, and the screen has not changed significantly.",
        "repeated_tap" to "Nearly the same position was already tapped in the previous step, and the screen has not changed significantly.",
        "escalation_high" to " If there might be a system confirmation, permission, installation, or external dialog not visible in the virtual display, please use ask_user to ask the user for help.",
        "escalation_low" to " Please try a different strategy; if you need user confirmation, use ask_user."
    )

    private val GUARD_ZH = mapOf(
        "repeated_type_text" to "上一步已经输入过相同文本，不要重复执行同一输入。",
        "repeated_submit" to "上一步已经执行过相同的提交按键，当前屏幕没有明显变化。",
        "repeated_tap" to "上一步已经点击过几乎相同的位置，当前屏幕没有明显变化。",
        "escalation_high" to " 如果可能存在虚拟显示器看不到的系统确认、权限、安装或外部弹窗，请使用 ask_user 向用户求助。",
        "escalation_low" to " 请换一种策略；如果需要用户确认，请使用 ask_user。"
    )

    // ── AgentEngine runtime feedback ────────────────────────────────────

    private val AGENT_FEEDBACK_EN = mapOf(
        "vd_blank_hint" to "(Note: this is a screenshot of the virtual display. If you're not sure which app to open, use list_apps(keyword) first to check available apps. Then use open_app with the exact name. Do NOT tap or swipe on the home screen.)",
        "handoff_default_reason" to "The app requires you to input sensitive information on the device directly",
        "handoff_completed" to "The user has completed the sensitive input takeover and returned control (%s). Please re-observe the current screen and continue the task; if sensitive input is still needed, continue using handoff_user, do not ask for passwords.",
        "action_failed" to "Previous action failed: %s",
        "screen_unchanged" to "The screen content is unchanged after your %s action. Your previous action may not have had the intended effect. Try a different approach — do not repeat the same action.",
        "screen_stuck" to "The screen has not changed for multiple consecutive steps. Your repeated actions are having no visible effect. STOP repeating the same approach. If you were trying to tap an input field, try type_text directly — the field may already be focused even though you cannot see the keyboard. If tap is not working at all, try a completely different strategy.",
        "max_steps_reached" to "Max steps reached (%d)",
        "user_answer_prefix" to "User's answer: %s\nPlease continue completing the task based on the user's answer: ",
        "system_feedback_prefix" to "[System Feedback] %s\nPlease adjust your strategy based on the feedback; if needed, use ask_user to ask the user for help.\n\n",
        "ui_elements_header" to "\n\n### Current UI Elements ###\n",
        "user_supplement_header" to "\n\n### User Supplemental Info ###\n",
        "global_memory_header" to "\n\n### Global Memory ###\n",
        "notes_header" to "\n\n### Recorded Notes (Memory) ###\n",
        "shell_result" to "Command output:\n%s",
        "shell_missing_command" to "The shell action needs a non-empty command field.",
        "skill_missing_name" to "The load_skill action needs a non-empty skill_name field.",
        "skill_not_found" to "No skill found for '%s'.%s",
        "skills_available_suffix" to " Available skills: %s.",
        "skill_loaded" to "Skill '%s' loaded. Folder: %s (its scripts and assets can be run with shell). Full instructions:\n\n%s",
        "completed_side_effect" to "Previous action completed: %s",
        "subagent_not_configured" to "Sub agents are disabled. Set the maximum recursion depth above 0 in Settings > Sub agents.",
        "subagent_unknown_agent" to "No sub agent named '%s'. Available: %s.",
        "subagent_depth_limit" to "Cannot delegate: the maximum recursion depth (%d) has been reached. Do this work yourself with shell.",
        "subagent_empty_task" to "The delegate action needs a non-empty task field.",
        "subagent_result" to "Sub agent \"%s\" finished after %d step(s):\n%s",
        "subagent_failed" to "Sub agent \"%s\" failed after %d step(s):\n%s",
        "acp_not_configured" to "No remote ACP server is configured for the main agent. Ask the user to add one in Settings > Developer > Remote ACP Servers (or long-press the ACP button on the home bar).",
        "acp_unknown_server" to "No remote ACP server named '%s'. Available: %s.",
        "acp_empty_task" to "The acp action needs a non-empty task field.",
        "acp_result" to "Remote ACP \"%s\" finished (%d tool call(s)):\n%s",
        "acp_failed" to "Remote ACP \"%s\" failed:\n%s",
        "subagent_parallel_limited" to "Only %d sub agent(s) may run at once; extra tasks were queued and completed in order.",
        "tool_calls_truncated" to "You requested %d tool calls this turn, but the limit is %d. Only the first %d were executed.",
        "tool_calls_not_parallel" to "You returned %d additional tool call(s) that were not executed. UI and terminal actions must be sent alone; only independent shell/note/remember/memory/delegate calls may be batched.",
        "subagent_ui_forbidden" to "Sub agents cannot control the phone screen. Use shell, note, remember, memory, finish, fail, or delegate. For UI work, finish and let the parent agent do it.",
        "permission_request" to "The agent needs your permission to perform an action:\n\n%s\n\nReply \"Allow\" to approve, or \"Deny\" to refuse.",
        "permission_allow_option" to "✅ Allow",
        "permission_deny_option" to "⛔ Deny",
        "permission_denied" to "The user denied permission for this action (%s). Do not retry the same action; ask the user how to proceed, or finish the task.",
        "permission_cancelled" to "The permission request was cancelled.",
        "permission_view_only" to "Permission mode is view-only: you may observe the screen and answer, but you cannot tap, type, open apps, use the browser, run shell commands, delegate, or save routines. Do not retry. Explain what you found or ask the user, then finish."
    )

    private val AGENT_FEEDBACK_ZH = mapOf(
        "vd_blank_hint" to "（注意：这是虚拟显示器的截图。如果不确定要打开哪个应用，先用 list_apps(keyword) 搜索已安装应用，再用 open_app 打开。不要点击或滑动主屏幕。）",
        "handoff_default_reason" to "需要你亲自在设备上输入敏感信息",
        "handoff_completed" to "用户已完成敏感输入接管并交还控制（%s）。请重新观察当前屏幕继续任务；如果仍然需要敏感输入，继续使用 handoff_user，不要询问密码。",
        "action_failed" to "上一步操作失败：%s",
        "screen_unchanged" to "执行 %s 操作后屏幕内容没有变化。上一步操作可能未生效，请换一种方式操作，不要重复相同的动作。",
        "screen_stuck" to "屏幕已连续多步没有变化，你重复的操作没有产生任何可见效果。立即停止重复相同的方式。如果你一直在尝试点击输入框，请直接使用 type_text —— 输入框可能已经获得焦点，只是键盘没有显示在截图中。如果点击完全无效，请尝试完全不同的策略。",
        "max_steps_reached" to "已达到最大步数限制 (%d)",
        "user_answer_prefix" to "用户回答：%s\n请根据用户回答继续完成任务：",
        "system_feedback_prefix" to "【系统反馈】%s\n请根据反馈调整策略，必要时用 ask_user 向用户求助。\n\n",
        "ui_elements_header" to "\n\n### 当前界面元素 (UI Elements) ###\n",
        "user_supplement_header" to "\n\n### 用户补充信息 ###\n",
        "global_memory_header" to "\n\n### 全局记忆 ###\n",
        "notes_header" to "\n\n### 已记录的笔记 (Memory) ###\n",
        "shell_result" to "命令输出：\n%s",
        "shell_missing_command" to "shell 操作需要非空的 command 字段。",
        "skill_missing_name" to "load_skill 操作需要非空的 skill_name 字段。",
        "skill_not_found" to "未找到技能 '%s'。%s",
        "skills_available_suffix" to "可用技能：%s。",
        "skill_loaded" to "已加载技能 '%s'。目录：%s（其中的脚本和资源可用 shell 运行）。完整指令：\n\n%s",
        "completed_side_effect" to "上一步操作已完成：%s",
        "subagent_not_configured" to "子代理已禁用。请在「设置 > 子代理」中把最大递归深度设为大于 0。",
        "subagent_unknown_agent" to "没有名为 '%s' 的子代理。可用：%s。",
        "subagent_depth_limit" to "无法派发：已达到最大递归深度（%d）。请自己用 shell 完成这项工作。",
        "subagent_empty_task" to "delegate 操作需要非空的 task 字段。",
        "subagent_result" to "子代理「%s」已完成（%d 步）：\n%s",
        "subagent_failed" to "子代理「%s」失败（%d 步）：\n%s",
        "acp_not_configured" to "当前没有可供主 Agent 调用的远程 ACP 服务器。请引导用户在「设置 > 开发者 > 远程 ACP 服务器」（或长按主页 ACP 图标）中添加并启用。",
        "acp_unknown_server" to "没有名为 '%s' 的远程 ACP 服务器。可用：%s。",
        "acp_empty_task" to "acp 操作需要非空的 task 字段。",
        "acp_result" to "远程 ACP「%s」已完成（%d 次工具调用）：\n%s",
        "acp_failed" to "远程 ACP「%s」执行失败：\n%s",
        "subagent_parallel_limited" to "同时最多只能运行 %d 个子代理；多余任务已排队并按顺序完成。",
        "tool_calls_truncated" to "本轮你请求了 %d 个工具调用，但上限是 %d 个，只执行了前 %d 个。",
        "tool_calls_not_parallel" to "另有 %d 个工具调用未执行。UI 和终止类操作必须单独发送；只有相互独立的 shell/note/remember/memory/delegate 调用可以批量执行。",
        "subagent_ui_forbidden" to "子代理不能操作手机屏幕。请使用 shell、note、remember、memory、finish、fail 或 delegate；需要 UI 操作时请 finish 并交给父代理。",
        "permission_request" to "Agent 请求执行以下操作，需要你的同意：\n\n%s\n\n回复「允许」批准，或「拒绝」拒绝。",
        "permission_allow_option" to "✅ 允许",
        "permission_deny_option" to "⛔ 拒绝",
        "permission_denied" to "用户拒绝了对该操作的授权（%s）。不要重复同一操作；请询问用户如何继续，或结束任务。",
        "permission_cancelled" to "权限请求已取消。",
        "permission_view_only" to "当前权限为仅查看：你可以观察屏幕并回答，但不能点击、输入、打开应用、使用浏览器、执行 shell 命令、派发子代理或保存例行任务。不要重试。请说明你看到的内容，或询问用户后结束任务。"
    )
}
