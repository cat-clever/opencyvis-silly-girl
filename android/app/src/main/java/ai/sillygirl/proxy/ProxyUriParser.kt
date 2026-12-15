package ai.sillygirl.proxy

import ai.sillygirl.db.ProxyProfileEntity
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID

/**
 * Parses proxy share URIs (`vless://`, `trojan://`, `vmess://`, `ss://`,
 * `hysteria2://` / `hy2://`, including batch multi-line and Base64 subscription
 * blobs) as well as Clash/mihomo YAML `proxies:` lists.
 */
object ProxyUriParser {

    data class BatchParseResult(
        val profiles: List<ProxyProfileEntity>,
        val errors: List<String>,
    )

    private val SUPPORTED_SCHEMES = listOf("vless://", "trojan://", "vmess://", "ss://", "hysteria2://", "hy2://")

    /**
     * Parses raw text that may be one or more share URIs, a Base64-encoded
     * subscription payload, or a Clash/mihomo YAML snippet.
     */
    fun parseAuto(rawInput: String): BatchParseResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return BatchParseResult(emptyList(), listOf("输入内容为空"))
        }

        // 1. Check if it looks like Clash/mihomo YAML
        if (looksLikeYaml(trimmed)) {
            return parseMihomoYaml(trimmed)
        }

        // 2. Check if it's a single Base64 subscription blob (no scheme prefix)
        val expanded = if (SUPPORTED_SCHEMES.none { trimmed.contains(it, ignoreCase = true) }) {
            decodeBase64Relaxed(trimmed)?.takeIf { decoded ->
                SUPPORTED_SCHEMES.any { decoded.contains(it, ignoreCase = true) }
            } ?: trimmed
        } else {
            trimmed
        }

        val profiles = mutableListOf<ProxyProfileEntity>()
        val errors = mutableListOf<String>()
        val lines = expanded.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

        for ((idx, line) in lines.withIndex()) {
            val result = parseShareUri(line)
            result.onSuccess { profiles += it }
                .onFailure { errors += "第 ${idx + 1} 行: ${it.message ?: "解析失败"}" }
        }
        return BatchParseResult(profiles, errors)
    }

    fun parseShareUri(uriText: String): Result<ProxyProfileEntity> {
        val raw = uriText.trim()
        val lower = raw.lowercase()
        return when {
            lower.startsWith("vless://") -> parseVless(raw)
            lower.startsWith("trojan://") -> parseTrojan(raw)
            lower.startsWith("vmess://") -> parseVmess(raw)
            lower.startsWith("ss://") -> parseShadowsocks(raw)
            lower.startsWith("hysteria2://") || lower.startsWith("hy2://") -> parseHysteria2(raw)
            else -> Result.failure(IllegalArgumentException("不支持的协议链接（支持 vless / trojan / vmess / ss / hysteria2）"))
        }
    }

    private fun parseVless(raw: String): Result<ProxyProfileEntity> = runCatching {
        val uri = URI(raw)
        val uuid = uri.userInfo?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("VLESS 缺少 UUID")
        val host = uri.host?.let(::stripIpv6Brackets)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("VLESS 缺少服务器地址")
        val port = if (uri.port > 0) uri.port else 443
        val query = parseQuery(uri.rawQuery)
        val name = decodeFragment(uri.rawFragment).ifBlank { "$host:$port" }

        val network = query["type"]?.lowercase()?.ifBlank { "tcp" } ?: "tcp"
        val security = query["security"]?.lowercase().orEmpty()
        val tlsEnabled = security == "tls" || security == "reality"
        val sni = query["sni"] ?: query["servername"] ?: ""
        val fp = query["fp"] ?: ""
        val flow = query["flow"] ?: ""
        val pbk = query["pbk"] ?: ""
        val sid = query["sid"] ?: ""
        val alpn = query["alpn"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val allowInsecure = query["allowInsecure"] == "1" || query["insecure"] == "1" || query["allowInsecure"] == "true"

        val sb = StringBuilder()
        sb.appendLine("name: ${yamlQuote(name)}")
        sb.appendLine("type: vless")
        sb.appendLine("server: ${yamlQuote(host)}")
        sb.appendLine("port: $port")
        sb.appendLine("uuid: ${yamlQuote(uuid)}")
        sb.appendLine("network: $network")
        sb.appendLine("tls: $tlsEnabled")
        sb.appendLine("udp: true")
        if (flow.isNotBlank()) sb.appendLine("flow: $flow")
        if (sni.isNotBlank()) sb.appendLine("servername: ${yamlQuote(sni)}")
        if (fp.isNotBlank()) sb.appendLine("client-fingerprint: ${yamlQuote(fp)}")
        if (allowInsecure) sb.appendLine("skip-cert-verify: true")
        if (alpn.isNotEmpty()) {
            sb.appendLine("alpn: [${alpn.joinToString(", ") { yamlQuote(it) }}]")
        }
        if (security == "reality" && pbk.isNotBlank()) {
            sb.appendLine("reality-opts:")
            sb.appendLine("  public-key: ${yamlQuote(pbk)}")
            if (sid.isNotBlank()) {
                sb.appendLine("  short-id: ${yamlQuote(sid)}")
            }
        }
        appendTransportOpts(sb, network, query)

        val now = System.currentTimeMillis()
        ProxyProfileEntity(
            id = UUID.randomUUID().toString(),
            name = name,
            type = "vless",
            server = host,
            port = port,
            yamlSnippet = sb.toString().trimEnd(),
            rawShareUri = raw,
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun parseTrojan(raw: String): Result<ProxyProfileEntity> = runCatching {
        val uri = URI(raw)
        val password = uri.userInfo?.takeIf { it.isNotBlank() }?.let(::urlDecode)
            ?: throw IllegalArgumentException("Trojan 缺少密码")
        val host = uri.host?.let(::stripIpv6Brackets)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Trojan 缺少服务器地址")
        val port = if (uri.port > 0) uri.port else 443
        val query = parseQuery(uri.rawQuery)
        val name = decodeFragment(uri.rawFragment).ifBlank { "$host:$port" }

        val network = query["type"]?.lowercase()?.ifBlank { "tcp" } ?: "tcp"
        val sni = query["sni"] ?: query["peer"] ?: ""
        val fp = query["fp"] ?: ""
        val allowInsecure = query["allowInsecure"] == "1" || query["insecure"] == "1" || query["allowInsecure"] == "true"

        val sb = StringBuilder()
        sb.appendLine("name: ${yamlQuote(name)}")
        sb.appendLine("type: trojan")
        sb.appendLine("server: ${yamlQuote(host)}")
        sb.appendLine("port: $port")
        sb.appendLine("password: ${yamlQuote(password)}")
        sb.appendLine("udp: true")
        if (sni.isNotBlank()) sb.appendLine("sni: ${yamlQuote(sni)}")
        if (fp.isNotBlank()) sb.appendLine("client-fingerprint: ${yamlQuote(fp)}")
        if (allowInsecure) sb.appendLine("skip-cert-verify: true")
        if (network != "tcp") {
            sb.appendLine("network: $network")
            appendTransportOpts(sb, network, query)
        }

        val now = System.currentTimeMillis()
        ProxyProfileEntity(
            id = UUID.randomUUID().toString(),
            name = name,
            type = "trojan",
            server = host,
            port = port,
            yamlSnippet = sb.toString().trimEnd(),
            rawShareUri = raw,
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun parseVmess(raw: String): Result<ProxyProfileEntity> = runCatching {
        val payload = raw.substringAfter("://").trim()
        val decoded = decodeBase64Relaxed(payload)
            ?: throw IllegalArgumentException("VMess Base64 解码失败")
        val json = JSONObject(decoded)
        val host = stripIpv6Brackets(json.optString("add").trim())
        if (host.isEmpty()) throw IllegalArgumentException("VMess 缺少服务器地址")
        val port = json.optString("port").toIntOrNull() ?: json.optInt("port", 443)
        val uuid = json.optString("id").trim()
        if (uuid.isEmpty()) throw IllegalArgumentException("VMess 缺少 UUID")
        val aid = json.optString("aid").toIntOrNull() ?: json.optInt("aid", 0)
        val cipher = json.optString("scy").ifBlank { "auto" }
        val network = json.optString("net").lowercase().ifBlank { "tcp" }
        val tlsEnabled = json.optString("tls").equals("tls", ignoreCase = true)
        val sni = json.optString("sni").ifBlank { json.optString("host") }
        val fp = json.optString("fp")
        val name = json.optString("ps").trim().ifBlank { "$host:$port" }

        val sb = StringBuilder()
        sb.appendLine("name: ${yamlQuote(name)}")
        sb.appendLine("type: vmess")
        sb.appendLine("server: ${yamlQuote(host)}")
        sb.appendLine("port: $port")
        sb.appendLine("uuid: ${yamlQuote(uuid)}")
        sb.appendLine("alterId: $aid")
        sb.appendLine("cipher: $cipher")
        sb.appendLine("udp: true")
        if (tlsEnabled) {
            sb.appendLine("tls: true")
            if (sni.isNotBlank()) sb.appendLine("servername: ${yamlQuote(sni)}")
            if (fp.isNotBlank()) sb.appendLine("client-fingerprint: ${yamlQuote(fp)}")
        }
        if (network != "tcp") {
            sb.appendLine("network: $network")
            val fakeQuery = mapOf(
                "path" to json.optString("path"),
                "host" to json.optString("host"),
                "serviceName" to json.optString("path"),
            )
            appendTransportOpts(sb, network, fakeQuery)
        }

        val now = System.currentTimeMillis()
        ProxyProfileEntity(
            id = UUID.randomUUID().toString(),
            name = name,
            type = "vmess",
            server = host,
            port = port,
            yamlSnippet = sb.toString().trimEnd(),
            rawShareUri = raw,
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun parseShadowsocks(raw: String): Result<ProxyProfileEntity> = runCatching {
        val withoutScheme = raw.substringAfter("://")
        val fragmentPart = if ('#' in withoutScheme) withoutScheme.substringAfter('#') else ""
        val mainPart = withoutScheme.substringBefore('#').substringBefore('?')

        val method: String
        val password: String
        val host: String
        val port: Int

        if ('@' in mainPart) {
            val userPart = mainPart.substringBefore('@')
            val hostPort = mainPart.substringAfter('@')
            val decodedUser = if (':' in userPart) urlDecode(userPart)
            else decodeBase64Relaxed(userPart) ?: throw IllegalArgumentException("SS 用户信息解码失败")
            method = decodedUser.substringBefore(':')
            password = decodedUser.substringAfter(':')
            val (h, p) = splitHostPort(hostPort)
            host = h
            port = p
        } else {
            val decoded = decodeBase64Relaxed(mainPart)
                ?: throw IllegalArgumentException("SS Base64 解码失败")
            val userPart = decoded.substringBeforeLast('@')
            val hostPort = decoded.substringAfterLast('@')
            method = userPart.substringBefore(':')
            password = userPart.substringAfter(':')
            val (h, p) = splitHostPort(hostPort)
            host = h
            port = p
        }

        if (method.isBlank() || host.isBlank()) {
            throw IllegalArgumentException("SS 配置缺少加密方式或服务器地址")
        }
        val name = decodeFragment(fragmentPart).ifBlank { "$host:$port" }

        val sb = StringBuilder()
        sb.appendLine("name: ${yamlQuote(name)}")
        sb.appendLine("type: ss")
        sb.appendLine("server: ${yamlQuote(host)}")
        sb.appendLine("port: $port")
        sb.appendLine("cipher: ${yamlQuote(method)}")
        sb.appendLine("password: ${yamlQuote(password)}")
        sb.appendLine("udp: true")

        val now = System.currentTimeMillis()
        ProxyProfileEntity(
            id = UUID.randomUUID().toString(),
            name = name,
            type = "ss",
            server = host,
            port = port,
            yamlSnippet = sb.toString().trimEnd(),
            rawShareUri = raw,
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun parseHysteria2(raw: String): Result<ProxyProfileEntity> = runCatching {
        val normalized = if (raw.lowercase().startsWith("hy2://")) {
            "hysteria2://" + raw.substring(6)
        } else raw
        val uri = URI(normalized)
        val password = uri.userInfo?.takeIf { it.isNotBlank() }?.let(::urlDecode)
            ?: throw IllegalArgumentException("Hysteria2 缺少密码")
        val host = uri.host?.let(::stripIpv6Brackets)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Hysteria2 缺少服务器地址")
        val port = if (uri.port > 0) uri.port else 443
        val query = parseQuery(uri.rawQuery)
        val name = decodeFragment(uri.rawFragment).ifBlank { "$host:$port" }
        val sni = query["sni"] ?: ""
        val obfs = query["obfs"] ?: ""
        val obfsPass = query["obfs-password"] ?: ""
        val insecure = query["insecure"] == "1" || query["insecure"] == "true"

        val sb = StringBuilder()
        sb.appendLine("name: ${yamlQuote(name)}")
        sb.appendLine("type: hysteria2")
        sb.appendLine("server: ${yamlQuote(host)}")
        sb.appendLine("port: $port")
        sb.appendLine("password: ${yamlQuote(password)}")
        if (sni.isNotBlank()) sb.appendLine("sni: ${yamlQuote(sni)}")
        if (insecure) sb.appendLine("skip-cert-verify: true")
        if (obfs.isNotBlank()) {
            sb.appendLine("obfs: ${yamlQuote(obfs)}")
            if (obfsPass.isNotBlank()) sb.appendLine("obfs-password: ${yamlQuote(obfsPass)}")
        }

        val now = System.currentTimeMillis()
        ProxyProfileEntity(
            id = UUID.randomUUID().toString(),
            name = name,
            type = "hysteria2",
            server = host,
            port = port,
            yamlSnippet = sb.toString().trimEnd(),
            rawShareUri = raw,
            createdAt = now,
            updatedAt = now,
        )
    }

    /**
     * Extracts proxy entries from a Clash / mihomo YAML document (`proxies:` section
     * or a standalone list of proxy entries).
     */
    fun parseMihomoYaml(yamlText: String): BatchParseResult {
        val lines = yamlText.lines()
        val rawBlocks = mutableListOf<String>()

        var inProxiesSection = !lines.any { it.trimStart().startsWith("proxies:") && !it.startsWith(" ") }
        var proxiesIndent = -1
        var currentBlock = StringBuilder()

        fun flushBlock() {
            val content = currentBlock.toString().trim()
            if (content.isNotEmpty()) {
                rawBlocks += content
            }
            currentBlock = StringBuilder()
        }

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            val indent = rawLine.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)

            if (!inProxiesSection) {
                if (trimmed == "proxies:" || trimmed.startsWith("proxies:")) {
                    inProxiesSection = true
                    proxiesIndent = indent
                }
                continue
            }

            // Exit proxies section when a new top-level key starts
            if (proxiesIndent >= 0 && indent <= proxiesIndent && !trimmed.startsWith("-")) {
                flushBlock()
                break
            }

            if (trimmed.startsWith("- ")) {
                flushBlock()
                val afterDash = trimmed.removePrefix("- ").trim()
                if (afterDash.startsWith("{") && afterDash.endsWith("}")) {
                    rawBlocks += flowMapToBlockYaml(afterDash)
                } else {
                    currentBlock.appendLine(afterDash)
                }
            } else if (trimmed == "-") {
                flushBlock()
            } else if (currentBlock.isNotEmpty()) {
                // Normalize indentation relative to the proxy item
                val normalized = if (indent >= 4) rawLine.substring(4) else trimmed
                currentBlock.appendLine(normalized)
            }
        }
        flushBlock()

        val profiles = mutableListOf<ProxyProfileEntity>()
        val errors = mutableListOf<String>()
        val now = System.currentTimeMillis()

        for ((idx, block) in rawBlocks.withIndex()) {
            val map = extractTopLevelFields(block)
            val type = map["type"]?.lowercase().orEmpty()
            val server = map["server"].orEmpty()
            val port = map["port"]?.toIntOrNull()
            val name = map["name"]?.ifBlank { null } ?: "$server:${port ?: 0}"

            if (type.isBlank() || server.isBlank() || port == null || port !in 1..65535) {
                errors += "第 ${idx + 1} 个 YAML 节点缺少有效的 type/server/port"
                continue
            }
            if (type == "openvpn") {
                errors += "节点「$name」为 OpenVPN 类型，请在 OpenVPN 管理页导入"
                continue
            }

            profiles += ProxyProfileEntity(
                id = UUID.randomUUID().toString(),
                name = name,
                type = type,
                server = server,
                port = port,
                yamlSnippet = block.trim(),
                rawShareUri = null,
                createdAt = now,
                updatedAt = now,
            )
        }

        if (profiles.isEmpty() && errors.isEmpty()) {
            errors += "未在 YAML 中找到有效的 proxies 节点"
        }
        return BatchParseResult(profiles, errors)
    }

    private fun looksLikeYaml(text: String): Boolean {
        if (SUPPORTED_SCHEMES.any { text.startsWith(it, ignoreCase = true) }) return false
        return text.contains("proxies:") ||
            (text.contains("type:") && text.contains("server:") && text.contains("port:"))
    }

    private fun flowMapToBlockYaml(flow: String): String {
        val inner = flow.trim().removePrefix("{").removeSuffix("}")
        val pairs = splitFlowEntries(inner)
        val sb = StringBuilder()
        for (pair in pairs) {
            val colonIdx = pair.indexOf(':')
            if (colonIdx <= 0) continue
            val k = pair.substring(0, colonIdx).trim()
            val v = pair.substring(colonIdx + 1).trim()
            sb.appendLine("$k: $v")
        }
        return sb.toString().trimEnd()
    }

    private fun splitFlowEntries(inner: String): List<String> {
        val result = mutableListOf<String>()
        val cur = StringBuilder()
        var depth = 0
        var inSingle = false
        var inDouble = false
        for (c in inner) {
            when {
                c == '\'' && !inDouble -> { inSingle = !inSingle; cur.append(c) }
                c == '"' && !inSingle -> { inDouble = !inDouble; cur.append(c) }
                !inSingle && !inDouble && (c == '{' || c == '[') -> { depth++; cur.append(c) }
                !inSingle && !inDouble && (c == '}' || c == ']') -> { depth--; cur.append(c) }
                !inSingle && !inDouble && depth == 0 && c == ',' -> {
                    result += cur.toString().trim()
                    cur.setLength(0)
                }
                else -> cur.append(c)
            }
        }
        if (cur.isNotBlank()) result += cur.toString().trim()
        return result
    }

    private fun extractTopLevelFields(block: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (line in block.lines()) {
            if (line.startsWith(" ") || line.startsWith("\t")) continue
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim().trim('"', '\'')
            map[key] = value
        }
        return map
    }

    private fun appendTransportOpts(sb: StringBuilder, network: String, query: Map<String, String>) {
        when (network) {
            "ws" -> {
                val path = query["path"].orEmpty()
                val host = query["host"].orEmpty()
                if (path.isNotBlank() || host.isNotBlank()) {
                    sb.appendLine("ws-opts:")
                    if (path.isNotBlank()) sb.appendLine("  path: ${yamlQuote(path)}")
                    if (host.isNotBlank()) {
                        sb.appendLine("  headers:")
                        sb.appendLine("    Host: ${yamlQuote(host)}")
                    }
                }
            }
            "grpc" -> {
                val serviceName = query["serviceName"].orEmpty()
                if (serviceName.isNotBlank()) {
                    sb.appendLine("grpc-opts:")
                    sb.appendLine("  grpc-service-name: ${yamlQuote(serviceName)}")
                }
            }
        }
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = urlDecode(pair.substring(0, eq))
                val v = urlDecode(pair.substring(eq + 1))
                map[k] = v
            }
        }
        return map
    }

    private fun decodeFragment(rawFragment: String?): String =
        if (rawFragment.isNullOrBlank()) "" else urlDecode(rawFragment).trim()

    private fun urlDecode(value: String): String =
        try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Exception) {
            value
        }

    private fun splitHostPort(hostPort: String): Pair<String, Int> {
        val trimmed = hostPort.trim()
        if (trimmed.startsWith("[")) {
            val endBracket = trimmed.indexOf(']')
            val host = trimmed.substring(1, endBracket)
            val port = trimmed.substring(endBracket + 2).toInt()
            return host to port
        }
        val colon = trimmed.lastIndexOf(':')
        require(colon > 0) { "无效的服务器地址格式: $hostPort" }
        return trimmed.substring(0, colon) to trimmed.substring(colon + 1).toInt()
    }

    private fun decodeBase64Relaxed(input: String): String? {
        val cleaned = input.trim().replace("\n", "").replace("\r", "").replace(" ", "")
        val padded = when (cleaned.length % 4) {
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> cleaned
        }
        return try {
            String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
        } catch (_: Exception) {
            try {
                String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun stripIpv6Brackets(host: String): String =
        host.trim().removePrefix("[").removeSuffix("]")

    private fun yamlQuote(value: String): String = OvpnExporter.yamlQuote(value)
}
