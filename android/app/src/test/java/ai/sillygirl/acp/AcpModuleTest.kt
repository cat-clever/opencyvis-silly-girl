package ai.sillygirl.acp

import ai.sillygirl.config.SubAgentConfig
import ai.sillygirl.engine.SubAgentResult
import ai.sillygirl.engine.SubAgentRunner
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpModuleTest {

    @Test
    fun `AcpServerConfig serializes, restores, and maps to delegation definition`() {
        val cfg = AcpServerConfig(
            id = "srv-1",
            name = "AGY VPS",
            description = "Remote coding",
            url = "wss://acp.example.com/acp",
            token = "tok-123",
            cwd = "/home/ubuntu/workspace",
            instructions = "Be concise",
            autoApprove = false,
            allowMainAgent = true,
            allowSelfSignedCert = true,
            enabled = true,
        )
        val restored = AcpServerConfig.fromJson(cfg.toJson())
        assertEquals(cfg, restored)
        assertTrue(restored.allowSelfSignedCert)
        assertEquals("acp.example.com", restored.displayHost())

        val legacyJson = cfg.toJson().apply { remove("allow_self_signed_cert") }
        assertFalse(AcpServerConfig.fromJson(legacyJson).allowSelfSignedCert)

        val delegation = restored.toDelegationDefinition(sortOrder = 2)
        assertTrue(AcpServerConfig.isAcpDelegationId(delegation.id))
        assertEquals("srv-1", AcpServerConfig.serverIdFromDelegationId(delegation.id))
        assertEquals("AGY VPS", delegation.name)
    }

    @Test
    fun `AcpProtocol extracts message, thought, and tool updates`() {
        val msgParams = JSONObject(
            """
            {"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Hi"}}}
            """.trimIndent()
        )
        assertEquals("Hi", AcpProtocol.extractMessageChunk(msgParams))
        assertNull(AcpProtocol.extractThoughtChunk(msgParams))

        val thoughtParams = JSONObject(
            """
            {"sessionId":"s1","update":{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Planning..."}}}
            """.trimIndent()
        )
        assertEquals("Planning...", AcpProtocol.extractThoughtChunk(thoughtParams))

        val toolParams = JSONObject(
            """
            {"sessionId":"s1","update":{"sessionUpdate":"tool_call","title":"Run tests","status":"in_progress"}}
            """.trimIndent()
        )
        assertEquals("Run tests (in_progress)", AcpProtocol.extractToolCallTitle(toolParams))
        assertTrue(AcpProtocol.isNewToolCall(toolParams))
    }

    @Test
    fun `AcpProtocol parses permission prompt and selects option by autoApprove`() {
        val params = JSONObject().apply {
            put("toolCall", JSONObject().put("title", "Execute bash"))
            put("options", JSONArray().apply {
                put(JSONObject().put("optionId", "rej").put("name", "Reject").put("kind", "reject_once"))
                put(JSONObject().put("optionId", "ok").put("name", "Allow once").put("kind", "allow_once"))
            })
        }
        val prompt = AcpProtocol.parsePermissionPrompt(7, params)
        assertEquals("Execute bash", prompt.title)
        assertEquals(2, prompt.options.size)

        val autoReply = JSONObject(AcpProtocol.buildPermissionResponse(7, params, autoApprove = true))
        assertEquals("ok", autoReply.getJSONObject("result").getJSONObject("outcome").getString("optionId"))

        val rejectReply = JSONObject(AcpProtocol.buildPermissionResponse(7, params, autoApprove = false))
        assertEquals("rej", rejectReply.getJSONObject("result").getJSONObject("outcome").getString("optionId"))
    }

    @Test
    fun `SubAgentRunner routes acp delegation definitions to acpRunner`() = runBlocking {
        val server = AcpServerConfig(
            id = "vps-1",
            name = "AGY VPS",
            description = "Remote agent",
            url = "wss://acp.example.com/acp",
        )
        val def = server.toDelegationDefinition(sortOrder = 1)
        var localCalled = false
        var delegatedTask = ""

        val runner = SubAgentRunner(
            limits = SubAgentConfig(roster = listOf(def)),
            llmClientFactory = {
                localCalled = true
                error("Should not call local LLM for ACP delegation")
            },
            parallelSemaphore = Semaphore(2),
            shellRunner = { _, _ -> "" },
            acpRunner = { d, task ->
                delegatedTask = task
                SubAgentResult(d.name, true, "Completed remotely", 1, 2)
            },
        )

        val result = runner.run(def, "Analyze repo", depth = 1)
        assertFalse(localCalled)
        assertEquals("Analyze repo", delegatedTask)
        assertTrue(result.success)
        assertEquals("Completed remotely", result.summary)
    }

    @Test
    fun `AcpClient derives health and HTTP endpoint URLs and classifies probe codes`() {
        assertEquals(
            "http://100.64.0.12:8765/health",
            AcpClient.healthCheckUrl("ws://100.64.0.12:8765/acp"),
        )
        assertEquals(
            "https://acp.example.com/health",
            AcpClient.healthCheckUrl("wss://acp.example.com/sub/acp?v=1"),
        )
        assertNull(AcpClient.healthCheckUrl("https://acp.example.com/acp"))
        assertNull(AcpClient.healthCheckUrl(""))

        assertEquals(
            "http://100.64.0.12:8765/acp",
            AcpClient.httpEndpointUrl("ws://100.64.0.12:8765/acp"),
        )
        assertEquals(
            "https://acp.example.com/sub/acp?v=1",
            AcpClient.httpEndpointUrl("wss://acp.example.com/sub/acp?v=1"),
        )
        assertNull(AcpClient.httpEndpointUrl("http://100.64.0.12:8765/acp"))

        assertTrue(AcpClient.isEndpointProbeOnlineCode(101))
        assertTrue(AcpClient.isEndpointProbeOnlineCode(200))
        assertTrue(AcpClient.isEndpointProbeOnlineCode(400))
        assertTrue(AcpClient.isEndpointProbeOnlineCode(426))
        assertFalse(AcpClient.isEndpointProbeOnlineCode(401))
        assertFalse(AcpClient.isEndpointProbeOnlineCode(404))
        assertFalse(AcpClient.isEndpointProbeOnlineCode(502))
        assertFalse(AcpClient.isEndpointProbeOnlineCode(503))
    }

    @Test
    fun `AcpClient shares per-server mutex and detects replaced-client errors`() {
        val m1 = AcpClient.mutexFor("ws://100.64.0.12:8765/acp")
        val m2 = AcpClient.mutexFor("  ws://100.64.0.12:8765/acp  ")
        val m3 = AcpClient.mutexFor("ws://100.64.0.13:8765/acp")
        assertTrue(m1 === m2)
        assertFalse(m1 === m3)

        assertTrue(
            AcpClient.isReplacedByNewerClientError(
                IllegalStateException("ACP connection closed: replaced by newer client")
            )
        )
        assertFalse(
            AcpClient.isReplacedByNewerClientError(
                IllegalStateException("ACP connection closed: closed (1006)")
            )
        )
    }

    @Test
    fun `AcpClient selects distinct OkHttpClient when allowSelfSignedCert is enabled`() {
        val strictServer = AcpServerConfig(
            id = "s-strict",
            name = "Strict",
            url = "wss://acp.example.com/acp",
            allowSelfSignedCert = false,
        )
        val selfSignedServer = strictServer.copy(allowSelfSignedCert = true)

        val strictClient = AcpClient.httpClientFor(strictServer)
        val selfSignedClient = AcpClient.httpClientFor(selfSignedServer)

        assertTrue(strictClient === AcpClient.defaultHttpClient())
        assertFalse(strictClient === selfSignedClient)
        assertTrue(selfSignedClient === AcpClient.httpClientFor(selfSignedServer))
    }

    @Test
    fun `AcpInteractiveSession connectSerialized waits for per-server mutex and resets state on cancel`() = runBlocking {
        val url = "ws://127.0.0.1:19999/acp-mutex-test"
        val server = AcpServerConfig(
            id = "srv-mutex",
            name = "Test",
            url = url,
        )
        val session = AcpInteractiveSession(server)
        val mutex = AcpClient.mutexFor(url)

        mutex.withLock {
            val connectJob = launch {
                session.connectSerialized()
            }
            // Wait briefly for connectSerialized to enter CONNECTING and suspend on the mutex
            var enteredConnecting = false
            for (i in 0 until 50) {
                if (session.state.value == AcpConnectionState.CONNECTING) {
                    enteredConnecting = true
                    break
                }
                delay(10)
            }
            assertTrue(enteredConnecting)
            // Must still be waiting on the mutex (not completed/failed)
            assertTrue(connectJob.isActive)

            // Cancelling while waiting on the mutex resets state back to DISCONNECTED
            connectJob.cancelAndJoin()
            assertEquals(AcpConnectionState.DISCONNECTED, session.state.value)
        }
    }

    @Test
    fun `AcpSessionStore matchesConfig stays true when session is disconnected`() {
        val server = AcpServerConfig(
            id = "srv-store",
            name = "Store Test",
            url = "ws://127.0.0.1:19998/acp",
        )
        try {
            val session = AcpInteractiveSession(server)
            AcpSessionStore.replace(server, session)
            assertTrue(AcpSessionStore.matchesConfig(server))
            assertFalse(AcpSessionStore.matches(server))

            val other = server.copy(url = "ws://127.0.0.1:19997/acp")
            assertFalse(AcpSessionStore.matchesConfig(other))
        } finally {
            AcpSessionStore.clear()
        }
    }
}
