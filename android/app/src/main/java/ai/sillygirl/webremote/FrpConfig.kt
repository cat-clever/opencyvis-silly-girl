package ai.sillygirl.webremote

/**
 * Configuration for the FRP (Fast Reverse Proxy) tunnel that exposes the local
 * [WebRemoteServer] through a public `frps` server.
 */
data class FrpConfig(
    val serverAddr: String,
    val serverPort: Int,
    val token: String,
    val remotePort: Int,
    val localPort: Int,
    val proxyName: String,
    val tlsEnabled: Boolean,
    val wssEnabled: Boolean = false,
) {
    enum class ValidationError {
        EMPTY_SERVER_ADDR,
        INVALID_SERVER_PORT,
        INVALID_REMOTE_PORT,
        INVALID_LOCAL_PORT,
    }

    fun validate(): ValidationError? = when {
        serverAddr.isBlank() -> ValidationError.EMPTY_SERVER_ADDR
        serverPort !in 1..65535 -> ValidationError.INVALID_SERVER_PORT
        remotePort !in 1..65535 -> ValidationError.INVALID_REMOTE_PORT
        localPort !in 1..65535 -> ValidationError.INVALID_LOCAL_PORT
        else -> null
    }

    fun isValid(): Boolean = validate() == null

    fun publicUrl(webRemoteToken: String): String? {
        if (!isValid() || webRemoteToken.isBlank()) return null
        val host = formatHostForUrl(serverAddr.trim())
        return "http://$host:$remotePort/?token=$webRemoteToken"
    }

    /**
     * Render an `frpc` v0.52+ / v0.61+ TOML configuration.
     *
     * When [loginFailExit] is `false`, `frpc` keeps retrying if the initial
     * connection fails (suitable for background service operation). When `true`,
     * `frpc` exits immediately on login/proxy error (suitable for connectivity tests).
     */
    fun toToml(loginFailExit: Boolean = false): String {
        val safeName = proxyName.trim().ifEmpty { "sillygirl-web" }
        return buildString {
            append("serverAddr = ").append(tomlString(serverAddr.trim())).append('\n')
            append("serverPort = ").append(serverPort).append('\n')
            append("loginFailExit = ").append(loginFailExit).append('\n')
            if (token.isNotEmpty()) {
                append("auth.method = \"token\"\n")
                append("auth.token = ").append(tomlString(token)).append('\n')
            }
            if (wssEnabled) {
                append("transport.protocol = \"wss\"\n")
            }
            if (tlsEnabled) {
                append("transport.tls.enable = true\n")
            }
            append('\n')
            append("log.to = \"console\"\n")
            append("log.level = \"info\"\n")
            append("log.disablePrintColor = true\n")
            append('\n')
            append("[[proxies]]\n")
            append("name = ").append(tomlString(safeName)).append('\n')
            append("type = \"tcp\"\n")
            append("localIP = \"127.0.0.1\"\n")
            append("localPort = ").append(localPort).append('\n')
            append("remotePort = ").append(remotePort).append('\n')
        }
    }

    companion object {
        internal fun tomlString(value: String): String {
            val escaped = buildString(value.length + 4) {
                for (ch in value) {
                    when (ch) {
                        '\\' -> append("\\\\")
                        '"' -> append("\\\"")
                        '\n', '\r', '\t' -> append(' ')
                        else -> if (ch.code >= 0x20) append(ch)
                    }
                }
            }
            return "\"$escaped\""
        }

        internal fun formatHostForUrl(host: String): String {
            return if (host.contains(':') && !host.startsWith("[")) {
                "[$host]"
            } else {
                host
            }
        }
    }
}
