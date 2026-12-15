package ai.sillygirl.proxy

import ai.sillygirl.db.OpenVpnProfileEntity
import ai.sillygirl.db.ProxyProfileEntity
import ai.sillygirl.db.ProxySubscriptionEntity

/**
 * Dynamically synthesizes a mihomo `runtime_config.yaml` from:
 * - Optional [OpenVpnProfileEntity] (OpenVPN track)
 * - Optional [ProxyProfileEntity] (single proxy node) OR [ProxySubscriptionEntity]
 *   (full Clash/mihomo YAML profile with `proxies`, `proxy-groups`, `proxy-providers`,
 *   `rule-providers`, and `rules`)
 * - [ActiveSelectionState] (routing mode, internal CIDRs/domains, custom rules)
 */
object ConfigSynthesizer {

    const val ALIAS_PROXY = "ACTIVE_PROXY"
    const val ALIAS_OPENVPN = "ACTIVE_OPENVPN"

    fun synthesize(
        openVpn: OpenVpnProfileEntity?,
        proxy: ProxyProfileEntity?,
        state: ActiveSelectionState,
        subscription: ProxySubscriptionEntity? = null,
        meshTunnel: ProxyProfileEntity? = null,
    ): Result<String> {
        if (openVpn == null && meshTunnel == null && proxy == null && subscription == null) {
            return Result.failure(IllegalStateException("请至少选择一个内网隧道（OpenVPN/EasyTier/Tailscale/ZeroTier）、代理节点或订阅配置"))
        }

        if (openVpn != null) {
            val validationError = OvpnParser.validateForConnect(openVpn)
            if (validationError != null) {
                return Result.failure(IllegalArgumentException(validationError))
            }
        }

        if (subscription != null) {
            return Result.success(synthesizeWithSubscription(openVpn, meshTunnel, subscription, state))
        }

        return Result.success(synthesizeSimple(openVpn, meshTunnel, proxy, state))
    }

    private fun synthesizeSimple(
        openVpn: OpenVpnProfileEntity?,
        meshTunnel: ProxyProfileEntity?,
        proxy: ProxyProfileEntity?,
        state: ActiveSelectionState,
    ): String {
        val logLevel = if (state.debugLogEnabled) "debug" else "info"
        val sb = StringBuilder()
        sb.appendLine("mixed-port: 7890")
        sb.appendLine("mode: rule")
        sb.appendLine("ipv6: ${state.ipv6Enabled}")
        sb.appendLine("find-process-mode: off")
        sb.appendLine("log-level: $logLevel")
        sb.appendLine()
        appendAndroidTunBlock(sb)
        sb.appendLine()
        appendDefaultDnsBlock(sb, openVpn, state)
        sb.appendLine()
        sb.appendLine("proxies:")

        val hasInternal = openVpn != null || meshTunnel != null
        val bothActive = hasInternal && proxy != null
        val proxyDialer = if (bothActive && state.routingMode == RoutingMode.CHAIN_PROXY_OVER_OVPN) {
            ALIAS_OPENVPN
        } else {
            null
        }
        val openVpnDialer = if (bothActive && state.routingMode == RoutingMode.CHAIN_OVPN_OVER_PROXY) {
            ALIAS_PROXY
        } else {
            null
        }

        if (proxy != null) {
            sb.appendLine(
                ProxyExporter.formatProxySnippetAsListItem(
                    yamlSnippet = proxy.yamlSnippet,
                    nodeNameOverride = ALIAS_PROXY,
                    dialerProxy = proxyDialer,
                )
            )
            sb.appendLine()
        }

        if (openVpn != null) {
            sb.appendLine(
                OvpnExporter.exportToMihomoProxyEntry(
                    profile = openVpn,
                    nodeNameOverride = ALIAS_OPENVPN,
                    dialerProxy = openVpnDialer,
                )
            )
            sb.appendLine()
        } else if (meshTunnel != null) {
            sb.appendLine(
                ProxyExporter.formatProxySnippetAsListItem(
                    yamlSnippet = meshTunnel.yamlSnippet,
                    nodeNameOverride = ALIAS_OPENVPN,
                    dialerProxy = openVpnDialer,
                )
            )
            sb.appendLine()
        }

        sb.appendLine("rules:")
        when {
            hasInternal && proxy != null -> {
                appendInternalOpenVpnRules(sb, state, meshTunnel)
                appendCustomRules(sb, state)
                if (state.bypassCn) {
                    sb.appendLine("  - GEOIP,CN,DIRECT,no-resolve")
                }
                sb.appendLine("  - MATCH,$ALIAS_PROXY")
            }
            hasInternal -> {
                if (state.openVpnGlobalWhenSolo) {
                    appendCustomRules(sb, state)
                    sb.appendLine("  - MATCH,$ALIAS_OPENVPN")
                } else {
                    appendInternalOpenVpnRules(sb, state, meshTunnel)
                    appendCustomRules(sb, state)
                    sb.appendLine("  - MATCH,DIRECT")
                }
            }
            proxy != null -> {
                appendCustomRules(sb, state)
                if (state.bypassCn) {
                    sb.appendLine("  - GEOIP,CN,DIRECT,no-resolve")
                }
                sb.appendLine("  - MATCH,$ALIAS_PROXY")
            }
        }

        return sb.toString()
    }

    /**
     * Merges a full Clash/mihomo subscription YAML (`proxies`, `proxy-groups`,
     * `proxy-providers`, `rule-providers`, `rules`, `dns`, etc.) with Android
     * VpnService TUN settings, custom rules, and optional OpenVPN/Mesh dual-tunnel.
     */
    private fun synthesizeWithSubscription(
        openVpn: OpenVpnProfileEntity?,
        meshTunnel: ProxyProfileEntity?,
        subscription: ProxySubscriptionEntity,
        state: ActiveSelectionState,
    ): String {
        val sections = splitTopLevelSections(subscription.rawYaml)
        val sb = StringBuilder()

        val logLevel = if (state.debugLogEnabled) "debug" else "info"
        // Always enforce fixed local mixed-port: 7890 so in-app HTTP clients (e.g. Telegram IM)
        // can reliably route through mihomo regardless of subscription port overrides.
        sb.appendLine("mixed-port: 7890")
        if (!sections.containsKey("mode")) {
            sb.appendLine("mode: rule")
        }
        sb.appendLine("ipv6: ${state.ipv6Enabled}")
        sb.appendLine("find-process-mode: off")
        sb.appendLine("log-level: $logLevel")

        // Always enforce Android-safe TUN configuration
        appendAndroidTunBlock(sb)
        sb.appendLine()

        // Ensure DNS block exists
        if (!sections.containsKey("dns")) {
            appendDefaultDnsBlock(sb, openVpn, state)
            sb.appendLine()
        }

        var emittedProxies = false
        var emittedRules = false

        val hasInternal = openVpn != null || meshTunnel != null
        val openVpnDialer = if (hasInternal && state.routingMode == RoutingMode.CHAIN_OVPN_OVER_PROXY) {
            subscription.primaryGroupName
        } else {
            null
        }
        val chainProxiesOverOvpn = hasInternal && state.routingMode == RoutingMode.CHAIN_PROXY_OVER_OVPN

        for ((key, rawBlock) in sections) {
            when (key) {
                "tun", "external-controller", "external-ui", "log-level", "find-process-mode",
                "mixed-port", "port", "socks-port", "ipv6" -> {
                    // Replaced by Android-managed TUN / JNI control / fixed local mixed-port: 7890 / IPv6 enabled
                    continue
                }
                "dns" -> {
                    sb.appendLine(sanitizeSubscriptionDnsBlock(rawBlock, openVpn, state))
                    sb.appendLine()
                }
                "proxies" -> {
                    emittedProxies = true
                    val body = if (chainProxiesOverOvpn) {
                        injectDialerProxyIntoProxiesSection(rawBlock, ALIAS_OPENVPN)
                    } else {
                        rawBlock.trimEnd()
                    }
                    sb.appendLine(body)
                    if (openVpn != null) {
                        sb.appendLine(
                            OvpnExporter.exportToMihomoProxyEntry(
                                profile = openVpn,
                                nodeNameOverride = ALIAS_OPENVPN,
                                dialerProxy = openVpnDialer,
                            )
                        )
                    } else if (meshTunnel != null) {
                        sb.appendLine(
                            ProxyExporter.formatProxySnippetAsListItem(
                                yamlSnippet = meshTunnel.yamlSnippet,
                                nodeNameOverride = ALIAS_OPENVPN,
                                dialerProxy = openVpnDialer,
                            )
                        )
                    }
                    sb.appendLine()
                }
                "rules" -> {
                    emittedRules = true
                    sb.appendLine("rules:")
                    if (hasInternal) {
                        appendInternalOpenVpnRules(sb, state, meshTunnel)
                    }
                    appendCustomRules(sb, state)
                    // Append original subscription rules verbatim (skip the leading "rules:" line)
                    for (line in rawBlock.lines().drop(1)) {
                        if (line.isNotBlank()) {
                            sb.appendLine(line)
                        }
                    }
                    sb.appendLine()
                }
                else -> {
                    sb.appendLine(rawBlock.trimEnd())
                    sb.appendLine()
                }
            }
        }

        // If subscription only used proxy-providers without a top-level proxies: key
        if (!emittedProxies && hasInternal) {
            sb.appendLine("proxies:")
            if (openVpn != null) {
                sb.appendLine(
                    OvpnExporter.exportToMihomoProxyEntry(
                        profile = openVpn,
                        nodeNameOverride = ALIAS_OPENVPN,
                        dialerProxy = openVpnDialer,
                    )
                )
            } else if (meshTunnel != null) {
                sb.appendLine(
                    ProxyExporter.formatProxySnippetAsListItem(
                        yamlSnippet = meshTunnel.yamlSnippet,
                        nodeNameOverride = ALIAS_OPENVPN,
                        dialerProxy = openVpnDialer,
                    )
                )
            }
            sb.appendLine()
        }

        // If subscription had no rules: section at all, provide sensible defaults
        if (!emittedRules) {
            sb.appendLine("rules:")
            if (hasInternal) {
                appendInternalOpenVpnRules(sb, state, meshTunnel)
            }
            appendCustomRules(sb, state)
            if (state.bypassCn) {
                sb.appendLine("  - GEOIP,CN,DIRECT,no-resolve")
            }
            val fallbackTarget = subscription.primaryGroupName ?: "DIRECT"
            sb.appendLine("  - MATCH,$fallbackTarget")
            sb.appendLine()
        }

        return sb.toString()
    }

    /**
     * Splits a YAML document into an ordered map of top-level key -> verbatim block text.
     */
    internal fun splitTopLevelSections(yaml: String): LinkedHashMap<String, String> {
        val sections = LinkedHashMap<String, String>()
        var currentKey: String? = null
        val currentBuf = StringBuilder()

        fun flush() {
            val k = currentKey ?: return
            sections[k] = currentBuf.toString().trimEnd()
            currentBuf.setLength(0)
        }

        for (rawLine in yaml.lines()) {
            val trimmed = rawLine.trim()
            val isTopLevel = rawLine.isNotEmpty() &&
                !rawLine.startsWith(" ") &&
                !rawLine.startsWith("\t") &&
                !trimmed.startsWith("#") &&
                !trimmed.startsWith("-") &&
                trimmed.contains(':')

            if (isTopLevel) {
                flush()
                currentKey = trimmed.substringBefore(':').trim().lowercase()
                currentBuf.appendLine(rawLine)
            } else if (currentKey != null) {
                currentBuf.appendLine(rawLine)
            }
        }
        flush()
        return sections
    }

    /**
     * Injects `dialer-proxy` into each proxy item in a `proxies:` section
     * (supports both flow `{ name: ..., type: ... }` and block YAML items).
     */
    private fun injectDialerProxyIntoProxiesSection(rawBlock: String, dialerProxy: String): String {
        val sb = StringBuilder()
        val lines = rawBlock.lines()
        val quoted = OvpnExporter.yamlQuote(dialerProxy)

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("- {") && trimmed.endsWith("}")) {
                val withoutClose = line.trimEnd().removeSuffix("}")
                sb.appendLine("$withoutClose, dialer-proxy: $quoted}")
            } else if (trimmed.startsWith("- ")) {
                sb.appendLine(line)
                val dashIndent = line.indexOf('-')
                val fieldIndent = " ".repeat((dashIndent + 2).coerceAtLeast(4))
                sb.appendLine("${fieldIndent}dialer-proxy: $quoted")
            } else if (!trimmed.startsWith("dialer-proxy:")) {
                sb.appendLine(line)
            }
        }
        return sb.toString().trimEnd()
    }

    private fun appendAndroidTunBlock(sb: StringBuilder) {
        sb.appendLine("tun:")
        sb.appendLine("  enable: true")
        sb.appendLine("  stack: gvisor")
        sb.appendLine("  mtu: 9000")
        sb.appendLine("  dns-hijack:")
        sb.appendLine("    - any:53")
        sb.appendLine("    - tcp://any:53")
        sb.appendLine("  auto-route: false")
        sb.appendLine("  auto-redirect: false")
        sb.appendLine("  auto-detect-interface: false")
    }

    private fun sanitizeSubscriptionDnsBlock(
        rawBlock: String,
        openVpn: OpenVpnProfileEntity?,
        state: ActiveSelectionState,
    ): String {
        val out = mutableListOf<String>()
        var hasEnable = false
        var hasIpv6 = false
        var hasListen = false
        var hasEnhancedMode = false
        var hasFakeIpRange = false
        var hasFakeIpRange6 = false

        val lines = rawBlock.lines()
        for ((idx, line) in lines.withIndex()) {
            if (idx == 0) {
                out += "dns:"
                continue
            }
            val trimmed = line.trim()
            val indent = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            if (indent in 1..4 && !trimmed.startsWith("-") && !trimmed.startsWith("#")) {
                val key = trimmed.substringBefore(':').trim().lowercase()
                when (key) {
                    "enable" -> {
                        hasEnable = true
                        out += "  enable: true"
                        continue
                    }
                    "ipv6" -> {
                        hasIpv6 = true
                        // Respect user IPv6 switch; when enabled, Android TUN also routes ::/0 into mihomo.
                        out += "  ipv6: ${state.ipv6Enabled}"
                        continue
                    }
                    "listen" -> {
                        hasListen = true
                        // Android non-root cannot bind privileged port 53; use 1053 (TUN dns-hijack handles :53)
                        out += "  listen: 0.0.0.0:1053"
                        continue
                    }
                    "enhanced-mode" -> {
                        hasEnhancedMode = true
                        // Force fake-ip so TUN routes blocked domains (e.g. google.com) without local GFW DNS failure
                        out += "  enhanced-mode: fake-ip"
                        continue
                    }
                    "fake-ip-range" -> {
                        hasFakeIpRange = true
                        out += "  fake-ip-range: 198.18.0.1/16"
                        continue
                    }
                    "fake-ip-range6" -> {
                        hasFakeIpRange6 = true
                        if (state.ipv6Enabled) {
                            out += line
                        }
                        continue
                    }
                }
            }
            out += line
        }

        // Insert missing Android-required DNS directives right after "dns:"
        val inserts = mutableListOf<String>()
        if (!hasEnable) inserts += "  enable: true"
        if (!hasIpv6) inserts += "  ipv6: ${state.ipv6Enabled}"
        if (!hasListen) inserts += "  listen: 0.0.0.0:1053"
        if (!hasEnhancedMode) inserts += "  enhanced-mode: fake-ip"
        if (!hasFakeIpRange) inserts += "  fake-ip-range: 198.18.0.1/16"
        if (state.ipv6Enabled && !hasFakeIpRange6) inserts += "  fake-ip-range6: fc00::/18"
        if (inserts.isNotEmpty() && out.isNotEmpty()) {
            out.addAll(1, inserts)
        }

        // Append OpenVPN internal domain DNS policy if not already present
        val customDnsList = openVpn?.customDns
            ?.split(',', ';', ' ')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        if (openVpn != null && customDnsList.isNotEmpty() && state.internalDomains.isNotEmpty()) {
            val dnsInline = "[${customDnsList.joinToString(", ")}]"
            val policyIdx = out.indexOfFirst { it.trim().startsWith("nameserver-policy:") }
            val entries = state.internalDomains
                .map { it.trim().removePrefix(".") }
                .filter { it.isNotEmpty() }
                .map { "    \"+.$it\": $dnsInline" }
            if (policyIdx >= 0) {
                out.addAll(policyIdx + 1, entries)
            } else {
                out += "  nameserver-policy:"
                out.addAll(entries)
            }
        }

        return out.joinToString("\n").trimEnd()
    }

    private fun appendDefaultDnsBlock(
        sb: StringBuilder,
        openVpn: OpenVpnProfileEntity?,
        state: ActiveSelectionState,
    ) {
        sb.appendLine("dns:")
        sb.appendLine("  enable: true")
        sb.appendLine("  ipv6: ${state.ipv6Enabled}")
        sb.appendLine("  listen: 0.0.0.0:1053")
        sb.appendLine("  enhanced-mode: fake-ip")
        sb.appendLine("  fake-ip-range: 198.18.0.1/16")
        if (state.ipv6Enabled) {
            sb.appendLine("  fake-ip-range6: fc00::/18")
            sb.appendLine("  default-nameserver:")
            sb.appendLine("    - 223.5.5.5")
            sb.appendLine("    - 119.29.29.29")
            sb.appendLine("    - 2400:3200::1")
            sb.appendLine("    - 2402:4e00::")
        }
        sb.appendLine("  nameserver:")
        sb.appendLine("    - 223.5.5.5")
        sb.appendLine("    - 119.29.29.29")
        if (state.ipv6Enabled) {
            sb.appendLine("    - 2400:3200::1")
            sb.appendLine("    - 2402:4e00::")
        }

        val customDnsList = openVpn?.customDns
            ?.split(',', ';', ' ')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        if (openVpn != null && customDnsList.isNotEmpty() && state.internalDomains.isNotEmpty()) {
            sb.appendLine("  nameserver-policy:")
            val dnsInline = "[${customDnsList.joinToString(", ")}]"
            for (domain in state.internalDomains) {
                val clean = domain.trim().removePrefix(".")
                if (clean.isNotEmpty()) {
                    sb.appendLine("    \"+.$clean\": $dnsInline")
                }
            }
        }
    }

    private fun appendInternalOpenVpnRules(
        sb: StringBuilder,
        state: ActiveSelectionState,
        meshTunnel: ProxyProfileEntity? = null,
    ) {
        val cidrs = state.internalCidrs.map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (meshTunnel?.type.equals("tailscale", ignoreCase = true) && "100.64.0.0/10" !in cidrs) {
            cidrs.add(0, "100.64.0.0/10")
        }
        for (cidr in cidrs) {
            sb.appendLine("  - IP-CIDR,$cidr,$ALIAS_OPENVPN,no-resolve")
        }
        for (domain in state.internalDomains) {
            val clean = domain.trim().removePrefix(".")
            if (clean.isNotEmpty()) {
                sb.appendLine("  - DOMAIN-SUFFIX,$clean,$ALIAS_OPENVPN")
            }
        }
    }

    private fun appendCustomRules(sb: StringBuilder, state: ActiveSelectionState) {
        for (rule in state.customRules) {
            val clean = rule.trim().removePrefix("- ").trim()
            if (clean.isNotEmpty() && !clean.startsWith("#")) {
                sb.appendLine("  - $clean")
            }
        }
    }
}
