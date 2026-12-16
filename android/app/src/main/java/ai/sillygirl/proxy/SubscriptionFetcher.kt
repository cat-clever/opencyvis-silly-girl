package ai.sillygirl.proxy

import ai.sillygirl.db.ProxySubscriptionEntity
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Downloads and parses Clash/mihomo subscription URLs and local full YAML
 * configuration files (preserving `proxies`, `proxy-groups`, `proxy-providers`,
 * `rule-providers`, and `rules`).
 */
object SubscriptionFetcher {

    private const val CLASH_META_UA = "clash.meta/v1.19.34"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    data class SubscriptionMeta(
        val nodeCount: Int,
        val groupCount: Int,
        val ruleCount: Int,
        val primaryGroupName: String?,
    )

    data class UserInfo(
        val uploadBytes: Long? = null,
        val downloadBytes: Long? = null,
        val totalBytes: Long? = null,
        val expireTimestamp: Long? = null,
    )

    /**
     * Fetches a remote subscription URL with Clash Meta User-Agent.
     * Supports both full Clash/mihomo YAML responses and Base64 URI lists
     * (automatically wrapping URI lists into a valid mihomo YAML profile).
     */
    fun fetchFromUrl(
        url: String,
        nameOverride: String? = null,
        existingId: String? = null,
        existingCreatedAt: Long? = null,
    ): Result<ProxySubscriptionEntity> = runCatching {
        val trimmedUrl = url.trim()
        require(trimmedUrl.startsWith("http://", true) || trimmedUrl.startsWith("https://", true)) {
            "订阅链接必须以 http:// 或 https:// 开头"
        }

        val request = Request.Builder()
            .url(trimmedUrl)
            .header("User-Agent", CLASH_META_UA)
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("订阅拉取失败: HTTP ${response.code}")
            }
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) {
                throw IllegalStateException("订阅返回内容为空")
            }

            val userInfo = parseUserInfoHeader(response.header("Subscription-Userinfo"))
            val dispositionName = parseContentDispositionName(response.header("Content-Disposition"))
            val hostFallback = runCatching { URI(trimmedUrl).host }.getOrNull().orEmpty().ifBlank { "订阅配置" }
            val resolvedName = nameOverride?.trim()?.ifEmpty { null }
                ?: dispositionName?.ifBlank { null }
                ?: hostFallback

            buildEntity(
                rawBody = body,
                name = resolvedName,
                url = trimmedUrl,
                userInfo = userInfo,
                existingId = existingId,
                existingCreatedAt = existingCreatedAt,
            ).getOrThrow()
        }
    }

    /**
     * Imports a local full Clash/mihomo YAML file or pasted YAML/subscription text.
     */
    fun parseLocalContent(
        rawContent: String,
        name: String = "本地配置",
        existingId: String? = null,
        existingCreatedAt: Long? = null,
    ): Result<ProxySubscriptionEntity> = buildEntity(
        rawBody = rawContent,
        name = name.removeSuffix(".yaml").removeSuffix(".yml").trim().ifEmpty { "本地配置" },
        url = null,
        userInfo = UserInfo(),
        existingId = existingId,
        existingCreatedAt = existingCreatedAt,
    )

    internal fun buildEntity(
        rawBody: String,
        name: String,
        url: String?,
        userInfo: UserInfo = UserInfo(),
        existingId: String? = null,
        existingCreatedAt: Long? = null,
    ): Result<ProxySubscriptionEntity> = runCatching {
        val trimmed = rawBody.trim()
        require(trimmed.isNotEmpty()) { "配置内容为空" }

        val normalizedYaml = if (isFullMihomoYaml(trimmed)) {
            trimmed
        } else {
            // Try parsing as share URI list / Base64 subscription and wrap into full YAML
            val parsed = ProxyUriParser.parseAuto(trimmed)
            if (parsed.profiles.isEmpty()) {
                throw IllegalArgumentException("无法识别为 mihomo/Clash YAML 配置文件或节点订阅")
            }
            wrapNodesAsFullYaml(parsed.profiles)
        }

        val meta = analyzeYaml(normalizedYaml)
        val now = System.currentTimeMillis()
        ProxySubscriptionEntity(
            id = existingId ?: UUID.randomUUID().toString(),
            name = name,
            url = url,
            rawYaml = normalizedYaml,
            nodeCount = meta.nodeCount,
            groupCount = meta.groupCount,
            ruleCount = meta.ruleCount,
            primaryGroupName = meta.primaryGroupName,
            uploadBytes = userInfo.uploadBytes,
            downloadBytes = userInfo.downloadBytes,
            totalBytes = userInfo.totalBytes,
            expireTimestamp = userInfo.expireTimestamp,
            lastUpdatedAt = now,
            createdAt = existingCreatedAt ?: now,
        )
    }

    internal fun isFullMihomoYaml(text: String): Boolean {
        val topKeys = listOf("proxies:", "proxy-groups:", "proxy-providers:", "rules:", "rule-providers:")
        return text.lines().any { line ->
            !line.startsWith(" ") && !line.startsWith("\t") &&
                topKeys.any { k -> line.trimStart().startsWith(k) }
        }
    }

    internal fun analyzeYaml(yaml: String): SubscriptionMeta {
        var section = ""
        var sectionItemIndent = -1
        var nodeCount = 0
        var groupCount = 0
        var ruleCount = 0
        var firstSelectGroup: String? = null
        var firstGroupName: String? = null
        var firstProxyName: String? = null

        var currentGroupName: String? = null
        var currentGroupType: String? = null

        fun commitGroup() {
            val gName = currentGroupName
            if (gName != null) {
                if (firstGroupName == null) firstGroupName = gName
                if (firstSelectGroup == null && currentGroupType.equals("select", ignoreCase = true)) {
                    firstSelectGroup = gName
                }
            }
            currentGroupName = null
            currentGroupType = null
        }

        for (rawLine in yaml.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            val indent = rawLine.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            if (indent == 0 && !trimmed.startsWith("-")) {
                commitGroup()
                section = trimmed.substringBefore(':').trim().lowercase()
                sectionItemIndent = -1
                continue
            }

            when (section) {
                "proxies" -> {
                    if (trimmed.startsWith("- ")) {
                        if (sectionItemIndent < 0) sectionItemIndent = indent
                        if (indent == sectionItemIndent) {
                            nodeCount++
                            if (firstProxyName == null) {
                                firstProxyName = extractInlineName(trimmed)
                            }
                        }
                    } else if (firstProxyName == null && trimmed.startsWith("name:")) {
                        firstProxyName = trimmed.substringAfter(':').trim().trim('"', '\'')
                    }
                }
                "proxy-groups" -> {
                    if (trimmed.startsWith("- ")) {
                        if (sectionItemIndent < 0) sectionItemIndent = indent
                        if (indent == sectionItemIndent) {
                            commitGroup()
                            groupCount++
                            currentGroupName = extractInlineName(trimmed)
                            currentGroupType = extractInlineField(trimmed, "type")
                        }
                    } else if (trimmed.startsWith("name:") && currentGroupName == null) {
                        currentGroupName = trimmed.substringAfter(':').trim().trim('"', '\'')
                    } else if (trimmed.startsWith("type:") && currentGroupType == null) {
                        currentGroupType = trimmed.substringAfter(':').trim().trim('"', '\'')
                    }
                }
                "rules" -> {
                    if (trimmed.startsWith("- ")) {
                        if (sectionItemIndent < 0) sectionItemIndent = indent
                        if (indent == sectionItemIndent) {
                            ruleCount++
                        }
                    }
                }
            }
        }
        commitGroup()

        return SubscriptionMeta(
            nodeCount = nodeCount,
            groupCount = groupCount,
            ruleCount = ruleCount,
            primaryGroupName = firstSelectGroup ?: firstGroupName ?: firstProxyName,
        )
    }

    internal fun parseUserInfoHeader(header: String?): UserInfo {
        if (header.isNullOrBlank()) return UserInfo()
        val map = mutableMapOf<String, Long>()
        for (part in header.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                val k = part.substring(0, eq).trim().lowercase()
                val v = part.substring(eq + 1).trim().toLongOrNull()
                if (v != null) map[k] = v
            }
        }
        return UserInfo(
            uploadBytes = map["upload"],
            downloadBytes = map["download"],
            totalBytes = map["total"],
            expireTimestamp = map["expire"],
        )
    }

    private fun parseContentDispositionName(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val utf8Match = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(header)
        if (utf8Match != null) {
            return runCatching {
                java.net.URLDecoder.decode(utf8Match.groupValues[1].trim(), "UTF-8")
            }.getOrNull()?.removeSuffix(".yaml")?.removeSuffix(".yml")
        }
        val plainMatch = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(header)
        return plainMatch?.groupValues?.get(1)?.trim()?.removeSuffix(".yaml")?.removeSuffix(".yml")
    }

    private fun wrapNodesAsFullYaml(profiles: List<ai.sillygirl.db.ProxyProfileEntity>): String {
        val sb = StringBuilder()
        sb.appendLine("proxies:")
        val uniqueNames = mutableListOf<String>()
        profiles.forEachIndexed { idx, p ->
            val safeName = if (p.name in uniqueNames) "${p.name}_${idx + 1}" else p.name
            uniqueNames += safeName
            sb.appendLine(ProxyExporter.formatProxySnippetAsListItem(p.yamlSnippet, nodeNameOverride = safeName))
        }
        sb.appendLine()
        sb.appendLine("proxy-groups:")
        sb.appendLine("  - name: \"PROXY\"")
        sb.appendLine("    type: select")
        sb.appendLine("    proxies:")
        for (n in uniqueNames) {
            sb.appendLine("      - ${OvpnExporter.yamlQuote(n)}")
        }
        sb.appendLine("      - DIRECT")
        sb.appendLine()
        sb.appendLine("rules:")
        sb.appendLine("  - GEOIP,CN,DIRECT,no-resolve")
        sb.appendLine("  - MATCH,PROXY")
        return sb.toString()
    }

    internal fun extractInlineName(dashLine: String): String? = extractInlineField(dashLine, "name")

    /**
     * Statically parses all `select` strategy groups and their candidate nodes from
     * a subscription YAML so the user can configure which node each rule/group uses
     * even before connecting.
     */
    fun parseSelectableGroups(
        yaml: String,
        savedSelections: Map<String, String> = emptyMap(),
    ): List<ProxyGroupSnapshot> {
        val groups = mutableListOf<ProxyGroupSnapshot>()
        var inGroups = false
        var currentName: String? = null
        var currentType: String? = null
        var inProxiesList = false
        val currentProxies = mutableListOf<String>()

        fun commit() {
            val name = currentName
            if (name != null && currentType.equals("select", ignoreCase = true) && currentProxies.isNotEmpty()) {
                val saved = savedSelections[name]?.takeIf { it in currentProxies }
                groups += ProxyGroupSnapshot(
                    name = name,
                    now = saved ?: currentProxies.first(),
                    all = currentProxies.toList(),
                )
            }
            currentName = null
            currentType = null
            inProxiesList = false
            currentProxies.clear()
        }

        for (rawLine in yaml.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = rawLine.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)

            if (indent == 0 && !trimmed.startsWith("-")) {
                commit()
                inGroups = trimmed.substringBefore(':').trim().equals("proxy-groups", ignoreCase = true)
                continue
            }
            if (!inGroups) continue

            if (indent <= 2 && trimmed.startsWith("- ")) {
                commit()
                currentName = extractInlineName(trimmed)
                currentType = extractInlineField(trimmed, "type")
                // Handle inline flow array `proxies: [A, B]`
                val inlineArr = Regex("""proxies\s*:\s*\[([^\]]*)]""").find(trimmed)
                if (inlineArr != null) {
                    inlineArr.groupValues[1].split(',')
                        .map { it.trim().trim('"', '\'') }
                        .filter { it.isNotEmpty() }
                        .forEach { currentProxies += it }
                }
            } else if (trimmed.startsWith("name:") && currentName == null) {
                currentName = trimmed.substringAfter(':').trim().trim('"', '\'')
                inProxiesList = false
            } else if (trimmed.startsWith("type:") && currentType == null) {
                currentType = trimmed.substringAfter(':').trim().trim('"', '\'')
                inProxiesList = false
            } else if (trimmed.startsWith("proxies:")) {
                val rest = trimmed.substringAfter(':').trim()
                if (rest.startsWith("[") && rest.endsWith("]")) {
                    rest.removePrefix("[").removeSuffix("]").split(',')
                        .map { it.trim().trim('"', '\'') }
                        .filter { it.isNotEmpty() }
                        .forEach { currentProxies += it }
                    inProxiesList = false
                } else {
                    inProxiesList = true
                }
            } else if (inProxiesList && trimmed.startsWith("- ")) {
                val item = trimmed.removePrefix("- ").trim().trim('"', '\'')
                if (item.isNotEmpty()) currentProxies += item
            } else if (!trimmed.startsWith("-")) {
                inProxiesList = false
            }
        }
        commit()
        return groups
    }

    private fun extractInlineField(dashLine: String, field: String): String? {
        val afterDash = dashLine.removePrefix("- ").trim()
        if (afterDash.startsWith("$field:")) {
            return afterDash.substringAfter(':').trim().trim('"', '\'')
        }
        if (afterDash.startsWith("{")) {
            val regex = Regex("""\b$field\s*:\s*("([^"]*)"|'([^']*)'|([^,}]+))""")
            val m = regex.find(afterDash) ?: return null
            return (m.groupValues[2].ifEmpty { m.groupValues[3] }.ifEmpty { m.groupValues[4] }).trim()
        }
        return null
    }
}
