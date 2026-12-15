package ai.sillygirl.acp

/**
 * Process-wide cache keeping the active [AcpInteractiveSession] and chat
 * transcript alive across [AcpConsoleActivity] exits so reopening the console
 * attaches instantly without re-running WebSocket/ACP cold startup.
 */
object AcpSessionStore {

    data class ChatItem(
        val type: Type,
        var text: String,
    ) {
        enum class Type { USER, AGENT, THOUGHT, TOOL, SYSTEM }
    }

    @Volatile
    var activeServer: AcpServerConfig? = null
        private set

    @Volatile
    var session: AcpInteractiveSession? = null
        private set

    val messages: MutableList<ChatItem> = mutableListOf()

    fun matchesConfig(server: AcpServerConfig): Boolean {
        val current = activeServer ?: return false
        return current.id == server.id &&
            current.url == server.url &&
            current.token == server.token &&
            current.cwd == server.cwd &&
            current.allowSelfSignedCert == server.allowSelfSignedCert &&
            session != null
    }

    fun matches(server: AcpServerConfig): Boolean {
        return matchesConfig(server) &&
            session?.state?.value != AcpConnectionState.DISCONNECTED
    }

    fun replace(server: AcpServerConfig, newSession: AcpInteractiveSession) {
        session?.close()
        activeServer = server
        session = newSession
        messages.clear()
    }

    fun updateServerMeta(server: AcpServerConfig) {
        if (activeServer?.id == server.id) {
            activeServer = server
            session?.autoApprove = server.autoApprove
        }
    }

    fun clear() {
        session?.close()
        session = null
        activeServer = null
        messages.clear()
    }
}
