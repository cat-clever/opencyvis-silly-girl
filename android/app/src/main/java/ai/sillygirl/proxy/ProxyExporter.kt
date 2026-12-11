package ai.sillygirl.proxy

import ai.sillygirl.db.ProxyProfileEntity

/**
 * Exports single or multiple [ProxyProfileEntity] records to share URIs
 * or standalone Clash/mihomo YAML files.
 */
object ProxyExporter {

    fun exportShareUris(profiles: List<ProxyProfileEntity>): String =
        profiles.mapNotNull { it.rawShareUri?.takeIf { u -> u.isNotBlank() } }
            .joinToString("\n")

    fun exportToMihomoYaml(profiles: List<ProxyProfileEntity>): String {
        val sb = StringBuilder()
        sb.appendLine("proxies:")
        for (profile in profiles) {
            sb.appendLine(formatProxySnippetAsListItem(profile.yamlSnippet))
        }
        return sb.toString()
    }

    /**
     * Converts a stored `yamlSnippet` into an indented `proxies:` list item,
     * optionally overriding `name` and injecting `dialer-proxy`.
     */
    fun formatProxySnippetAsListItem(
        yamlSnippet: String,
        nodeNameOverride: String? = null,
        dialerProxy: String? = null,
    ): String {
        val lines = yamlSnippet.trim().lines().filter { it.isNotBlank() }
        val filtered = mutableListOf<String>()
        var hasName = false

        for (line in lines) {
            val isTopLevel = !line.startsWith(" ") && !line.startsWith("\t")
            val trimmed = line.trimStart()
            if (isTopLevel && trimmed.startsWith("dialer-proxy:")) {
                // Strip any stale dialer-proxy before injecting our dynamic one
                continue
            }
            if (isTopLevel && trimmed.startsWith("name:") && nodeNameOverride != null) {
                filtered += "name: ${OvpnExporter.yamlQuote(nodeNameOverride)}"
                hasName = true
            } else {
                filtered += line
            }
        }

        if (!hasName && nodeNameOverride != null) {
            filtered.add(0, "name: ${OvpnExporter.yamlQuote(nodeNameOverride)}")
        }
        if (!dialerProxy.isNullOrBlank()) {
            filtered += "dialer-proxy: ${OvpnExporter.yamlQuote(dialerProxy)}"
        }

        val sb = StringBuilder()
        filtered.forEachIndexed { index, line ->
            if (index == 0) {
                sb.appendLine("  - $line")
            } else {
                sb.appendLine("    $line")
            }
        }
        return sb.toString().trimEnd()
    }
}
