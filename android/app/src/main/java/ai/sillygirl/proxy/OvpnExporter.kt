package ai.sillygirl.proxy

import ai.sillygirl.db.OpenVpnProfileEntity

/**
 * Exports [OpenVpnProfileEntity] to standard self-contained `.ovpn` files
 * (with inline certificates/keys) or standalone mihomo YAML proxy snippets.
 */
object OvpnExporter {

    /**
     * Generates a standard `.ovpn` configuration readable by official OpenVPN clients.
     *
     * @param includeCredentials When false (default), omits plaintext username/password
     *   and emits `auth-user-pass` only when credentials exist on the profile.
     */
    fun exportToOvpn(
        profile: OpenVpnProfileEntity,
        includeCredentials: Boolean = false,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("# Exported by Silly Girl Dual-Protocol Proxy")
        sb.appendLine("client")
        sb.appendLine("dev tun")
        sb.appendLine("proto ${profile.proto}")
        sb.appendLine("remote ${profile.server} ${profile.port}")
        sb.appendLine("resolv-retry infinite")
        sb.appendLine("nobind")
        sb.appendLine("persist-key")
        sb.appendLine("persist-tun")
        sb.appendLine("remote-cert-tls server")
        sb.appendLine("cipher ${profile.cipher}")
        if (!profile.dataCiphers.isNullOrBlank()) {
            val formatted = profile.dataCiphers.split(',').joinToString(":") { it.trim() }
            sb.appendLine("data-ciphers $formatted")
        }
        sb.appendLine("auth ${profile.auth}")
        if (!profile.compLzo.isNullOrBlank() && !profile.compLzo.equals("off", ignoreCase = true)) {
            sb.appendLine("comp-lzo")
        }

        if (!profile.username.isNullOrBlank() || !profile.password.isNullOrBlank()) {
            if (includeCredentials) {
                sb.appendLine("<auth-user-pass>")
                sb.appendLine(profile.username.orEmpty())
                sb.appendLine(profile.password.orEmpty())
                sb.appendLine("</auth-user-pass>")
            } else {
                sb.appendLine("auth-user-pass")
            }
        }

        profile.customDns
            ?.split(',', ';', ' ')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.forEach { dns ->
                sb.appendLine("dhcp-option DNS $dns")
            }

        if (!profile.tlsAuth.isNullOrBlank() && !profile.keyDirection.isNullOrBlank()) {
            sb.appendLine("key-direction ${profile.keyDirection}")
        }

        sb.appendLine("<ca>")
        sb.appendLine(profile.caCert.trim())
        sb.appendLine("</ca>")

        if (!profile.clientCert.isNullOrBlank()) {
            sb.appendLine("<cert>")
            sb.appendLine(profile.clientCert.trim())
            sb.appendLine("</cert>")
        }

        if (!profile.clientKey.isNullOrBlank()) {
            val normalizedKey = OvpnParser.normalizeClientKeyPem(profile.clientKey, profile.clientCert)
            sb.appendLine("<key>")
            sb.appendLine(normalizedKey)
            sb.appendLine("</key>")
        }

        if (!profile.tlsAuth.isNullOrBlank()) {
            sb.appendLine("<tls-auth>")
            sb.appendLine(profile.tlsAuth.trim())
            sb.appendLine("</tls-auth>")
        }

        if (!profile.tlsCrypt.isNullOrBlank()) {
            sb.appendLine("<tls-crypt>")
            sb.appendLine(profile.tlsCrypt.trim())
            sb.appendLine("</tls-crypt>")
        }

        if (!profile.tlsCryptV2.isNullOrBlank()) {
            sb.appendLine("<tls-crypt-v2>")
            sb.appendLine(profile.tlsCryptV2.trim())
            sb.appendLine("</tls-crypt-v2>")
        }

        return sb.toString()
    }

    /**
     * Serializes an [OpenVpnProfileEntity] as a mihomo YAML proxy list item
     * (indented with 2 spaces so it drops cleanly under `proxies:`).
     */
    fun exportToMihomoProxyEntry(
        profile: OpenVpnProfileEntity,
        nodeNameOverride: String? = null,
        dialerProxy: String? = null,
    ): String {
        val name = nodeNameOverride ?: profile.name
        val sb = StringBuilder()
        sb.appendLine("  - name: ${yamlQuote(name)}")
        sb.appendLine("    type: openvpn")
        sb.appendLine("    server: ${yamlQuote(profile.server)}")
        sb.appendLine("    port: ${profile.port}")
        sb.appendLine("    proto: ${profile.proto}")
        sb.appendLine("    dev: tun")
        sb.appendLine("    udp: true")
        if (!profile.username.isNullOrBlank()) {
            sb.appendLine("    username: ${yamlQuote(profile.username)}")
        }
        if (!profile.password.isNullOrBlank()) {
            sb.appendLine("    password: ${yamlQuote(profile.password)}")
        }
        sb.appendLine("    cipher: ${profile.cipher}")
        if (!profile.dataCiphers.isNullOrBlank()) {
            val ciphers = profile.dataCiphers.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (ciphers.isNotEmpty()) {
                sb.appendLine("    data-ciphers: [${ciphers.joinToString(", ") { yamlQuote(it) }}]")
            }
        }
        sb.appendLine("    auth: ${profile.auth}")
        if (!profile.compLzo.isNullOrBlank() && !profile.compLzo.equals("off", ignoreCase = true)) {
            sb.appendLine("    comp-lzo: yes")
        }
        if (!profile.keyDirection.isNullOrBlank()) {
            sb.appendLine("    key-direction: ${yamlQuote(profile.keyDirection)}")
        }
        sb.appendLine("    ping: 10")
        sb.appendLine("    ping-restart: 40")
        sb.appendLine("    handshake-timeout: 15")
        sb.appendLine("    tran-window: 3600")
        sb.appendLine("    remote-dns-resolve: true")
        if (!dialerProxy.isNullOrBlank()) {
            sb.appendLine("    dialer-proxy: ${yamlQuote(dialerProxy)}")
        }

        appendPemBlock(sb, "ca", profile.caCert)
        if (!profile.clientCert.isNullOrBlank()) {
            appendPemBlock(sb, "cert", profile.clientCert)
        }
        if (!profile.clientKey.isNullOrBlank()) {
            val normalizedKey = OvpnParser.normalizeClientKeyPem(profile.clientKey, profile.clientCert)
            appendPemBlock(sb, "key", normalizedKey)
        }
        if (!profile.tlsAuth.isNullOrBlank()) {
            appendPemBlock(sb, "tls-auth", profile.tlsAuth)
        }
        if (!profile.tlsCrypt.isNullOrBlank()) {
            appendPemBlock(sb, "tls-crypt", profile.tlsCrypt)
        }
        if (!profile.tlsCryptV2.isNullOrBlank()) {
            appendPemBlock(sb, "tls-crypt-v2", profile.tlsCryptV2)
        }
        return sb.toString().trimEnd()
    }

    fun exportStandaloneYaml(profile: OpenVpnProfileEntity): String =
        "proxies:\n${exportToMihomoProxyEntry(profile)}\n"

    private fun appendPemBlock(sb: StringBuilder, key: String, pem: String) {
        sb.appendLine("    $key: |")
        for (line in pem.trim().lines()) {
            sb.appendLine("      ${line.trimEnd()}")
        }
    }

    internal fun yamlQuote(value: String): String {
        val escaped = value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
        return "\"$escaped\""
    }
}
