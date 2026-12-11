package ai.sillygirl.proxy

import ai.sillygirl.db.OpenVpnProfileEntity
import ai.sillygirl.db.ProxyProfileEntity

/**
 * Dynamically synthesizes a mihomo `runtime_config.yaml` from the currently
 * selected [OpenVpnProfileEntity], [ProxyProfileEntity], and [ActiveSelectionState].
 *
 * Selected outbound nodes are normalized to fixed internal aliases
 * ([ALIAS_PROXY], [ALIAS_OPENVPN]) so routing rules and `dialer-proxy`
 * references never break on user-supplied special characters or duplicate names.
 */
object ConfigSynthesizer {

    const val ALIAS_PROXY = "ACTIVE_PROXY"
    const val ALIAS_OPENVPN = "ACTIVE_OPENVPN"

    fun synthesize(
        openVpn: OpenVpnProfileEntity?,
        proxy: ProxyProfileEntity?,
        state: ActiveSelectionState,
    ): Result<String> {
        if (openVpn == null && proxy == null) {
            return Result.failure(IllegalStateException("请至少选择一个 OpenVPN 或代理配置"))
        }

        if (openVpn != null) {
            val validationError = OvpnParser.validateForConnect(openVpn)
            if (validationError != null) {
                return Result.failure(IllegalArgumentException(validationError))
            }
        }

        val sb = StringBuilder()
        sb.appendLine("mixed-port: 7890")
        sb.appendLine("mode: rule")
        sb.appendLine("log-level: info")
        sb.appendLine()
        sb.appendLine("tun:")
        sb.appendLine("  enable: true")
        sb.appendLine("  stack: mixed")
        sb.appendLine("  dns-hijack:")
        sb.appendLine("    - any:53")
        sb.appendLine("  auto-route: false")
        sb.appendLine("  auto-detect-interface: false")
        sb.appendLine()
        sb.appendLine("dns:")
        sb.appendLine("  enable: true")
        sb.appendLine("  listen: 0.0.0.0:1053")
        sb.appendLine("  enhanced-mode: fake-ip")
        sb.appendLine("  nameserver:")
        sb.appendLine("    - 223.5.5.5")
        sb.appendLine("    - 119.29.29.29")

        // Route internal domain DNS queries to OpenVPN custom DNS when provided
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

        sb.appendLine()
        sb.appendLine("proxies:")

        val bothActive = openVpn != null && proxy != null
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
        }

        sb.appendLine("rules:")
        when {
            openVpn != null && proxy != null -> {
                appendInternalOpenVpnRules(sb, state)
                if (state.bypassCn) {
                    sb.appendLine("  - GEOIP,CN,DIRECT,no-resolve")
                }
                sb.appendLine("  - MATCH,$ALIAS_PROXY")
            }
            openVpn != null -> {
                if (state.openVpnGlobalWhenSolo) {
                    sb.appendLine("  - MATCH,$ALIAS_OPENVPN")
                } else {
                    appendInternalOpenVpnRules(sb, state)
                    sb.appendLine("  - MATCH,DIRECT")
                }
            }
            proxy != null -> {
                if (state.bypassCn) {
                    sb.appendLine("  - GEOIP,CN,DIRECT,no-resolve")
                }
                sb.appendLine("  - MATCH,$ALIAS_PROXY")
            }
        }

        return Result.success(sb.toString())
    }

    private fun appendInternalOpenVpnRules(sb: StringBuilder, state: ActiveSelectionState) {
        for (cidr in state.internalCidrs) {
            val clean = cidr.trim()
            if (clean.isNotEmpty()) {
                sb.appendLine("  - IP-CIDR,$clean,$ALIAS_OPENVPN,no-resolve")
            }
        }
        for (domain in state.internalDomains) {
            val clean = domain.trim().removePrefix(".")
            if (clean.isNotEmpty()) {
                sb.appendLine("  - DOMAIN-SUFFIX,$clean,$ALIAS_OPENVPN")
            }
        }
    }
}
