package ai.sillygirl.proxy

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyToolExecutorTest {

    private class FakeProxyBackend : ProxyControlBackend {
        var status = VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED)
        var selection = ActiveSelectionState(selectedProxyId = "proxy-1")
        var coreAvailable = true
        var coreVersionValue = "1.19.0"
        var vpnPermissionGranted = true
        var logs = mutableListOf<String>()
        var inventory = ProxyProfileInventory(
            openVpnProfiles = listOf(ProxyProfileInventory.ProfileEntry("ovpn-1", "Corp VPN", "1.2.3.4:1194 (UDP)")),
            proxyProfiles = listOf(ProxyProfileInventory.ProfileEntry("proxy-1", "HK Node", "VLESS hk.example.com:443")),
        )

        var startCount = 0
        var stopCount = 0
        var pauseCount = 0
        var reloadCount = 0
        var liveDebugCalls = mutableListOf<Boolean>()
        var selectedLiveGroups = mutableListOf<Pair<String, String>>()
        var delayTests = mutableListOf<String>()

        override fun readStatus(): VpnRuntimeStatus = status
        override fun readSelection(): ActiveSelectionState = selection
        override fun isCoreAvailable(): Boolean = coreAvailable
        override fun getCoreVersion(): String = coreVersionValue
        override fun hasVpnPermission(): Boolean = vpnPermissionGranted

        override fun startVpn() {
            startCount++
            status = status.copy(
                state = VpnConnectionState.CONNECTED,
                errorMessage = null,
                activeProxyName = "HK Node",
                clashState = "connected",
            )
        }

        override fun stopVpn() {
            stopCount++
            status = VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED)
        }

        override fun pauseVpn() {
            pauseCount++
            status = status.copy(
                state = VpnConnectionState.PAUSED,
                clashState = "paused",
            )
        }

        override fun reloadVpn() {
            reloadCount++
        }

        override fun markDisconnected() {
            status = VpnRuntimeStatus(state = VpnConnectionState.DISCONNECTED)
        }

        override fun setDebugLogEnabled(enabled: Boolean) {
            selection = selection.copy(debugLogEnabled = enabled)
        }

        override fun setLiveDebugLog(enabled: Boolean) {
            liveDebugCalls += enabled
        }

        override fun appendLog(level: String, message: String) {
            logs += "[$level] $message"
        }

        override fun readLogs(maxLines: Int): String = logs.takeLast(maxLines).joinToString("\n")

        override fun clearLogs() {
            logs.clear()
        }

        override suspend fun listProfiles(): ProxyProfileInventory = inventory

        override fun setGroupSelection(groupName: String, nodeName: String) {
            selection = selection.copy(groupSelections = selection.groupSelections + (groupName to nodeName))
        }

        override fun selectLiveProxyGroup(groupName: String, nodeName: String) {
            selectedLiveGroups += groupName to nodeName
        }

        override fun setRoutingMode(mode: RoutingMode) {
            selection = selection.copy(routingMode = mode)
        }

        override fun testGroupDelays(groupName: String, testUrl: String) {
            delayTests += "group:$groupName"
            status = status.copy(
                nodeDelaysJson = """{"HK-1":42,"US-1":-1}""",
                delaysUpdatedAt = status.delaysUpdatedAt + 1,
            )
        }

        override fun testProxyDelay(proxyName: String, testUrl: String) {
            delayTests += "node:$proxyName"
            status = status.copy(
                nodeDelaysJson = """{"$proxyName":55}""",
                delaysUpdatedAt = status.delaysUpdatedAt + 1,
            )
        }
    }

    @Test
    fun `start pause resume stop lifecycle works`() = runBlocking {
        val backend = FakeProxyBackend()
        val executor = ProxyToolExecutor(backend, pollIntervalMs = 0L)

        // Start
        val startRes = executor.execute(mapOf("proxy_action" to "start"))
        assertTrue(startRes.ok)
        assertEquals(1, backend.startCount)
        assertEquals(VpnConnectionState.CONNECTED, backend.status.state)

        // Pause
        val pauseRes = executor.execute(mapOf("proxy_action" to "pause"))
        assertTrue(pauseRes.ok)
        assertEquals(1, backend.pauseCount)
        assertEquals(VpnConnectionState.PAUSED, backend.status.state)

        // Resume
        val resumeRes = executor.execute(mapOf("proxy_action" to "resume"))
        assertTrue(resumeRes.ok)
        assertEquals(2, backend.startCount)
        assertEquals(VpnConnectionState.CONNECTED, backend.status.state)

        // Stop
        val stopRes = executor.execute(mapOf("proxy_action" to "stop"))
        assertTrue(stopRes.ok)
        assertEquals(1, backend.stopCount)
        assertEquals(VpnConnectionState.DISCONNECTED, backend.status.state)
    }

    @Test
    fun `start fails clearly when vpn permission or profile is missing`() = runBlocking {
        val backend = FakeProxyBackend()
        val executor = ProxyToolExecutor(backend, pollIntervalMs = 0L)

        backend.selection = ActiveSelectionState()
        val noProfile = executor.execute(mapOf("proxy_action" to "start"))
        assertFalse(noProfile.ok)
        assertTrue(noProfile.message.contains("no OpenVPN"))

        backend.selection = ActiveSelectionState(selectedProxyId = "proxy-1")
        backend.vpnPermissionGranted = false
        val noPerm = executor.execute(mapOf("proxy_action" to "start"))
        assertFalse(noPerm.ok)
        assertTrue(noPerm.message.contains("VPN permission"))
    }

    @Test
    fun `pause fails when disconnected`() = runBlocking {
        val backend = FakeProxyBackend()
        val executor = ProxyToolExecutor(backend, pollIntervalMs = 0L)

        val res = executor.execute(mapOf("proxy_action" to "pause"))
        assertFalse(res.ok)
        assertEquals(0, backend.pauseCount)
    }

    @Test
    fun `debug log enable get clear disable flow works`() = runBlocking {
        val backend = FakeProxyBackend()
        backend.status = VpnRuntimeStatus(state = VpnConnectionState.CONNECTED)
        val executor = ProxyToolExecutor(backend, pollIntervalMs = 0L)

        val enableRes = executor.execute(mapOf("proxy_action" to "enable_debug"))
        assertTrue(enableRes.ok)
        assertTrue(backend.selection.debugLogEnabled)
        assertEquals(listOf(true), backend.liveDebugCalls)

        backend.logs += "[DEBUG] dial tcp 1.1.1.1:443 ok"
        val logsRes = executor.execute(mapOf("proxy_action" to "get_logs", "proxy_log_lines" to 50))
        assertTrue(logsRes.ok)
        assertTrue(logsRes.message.contains("dial tcp 1.1.1.1:443 ok"))

        val clearRes = executor.execute(mapOf("proxy_action" to "clear_logs"))
        assertTrue(clearRes.ok)
        assertTrue(backend.logs.isEmpty())

        val disableRes = executor.execute(mapOf("proxy_action" to "disable_debug"))
        assertTrue(disableRes.ok)
        assertFalse(backend.selection.debugLogEnabled)
        assertEquals(listOf(true, false), backend.liveDebugCalls)
    }

    @Test
    fun `list profiles select group routing mode and test delay work`() = runBlocking {
        val backend = FakeProxyBackend()
        backend.status = VpnRuntimeStatus(state = VpnConnectionState.CONNECTED)
        val executor = ProxyToolExecutor(backend, pollIntervalMs = 0L)

        val listRes = executor.execute(mapOf("proxy_action" to "list_profiles"))
        assertTrue(listRes.ok)
        assertTrue(listRes.message.contains("HK Node"))
        assertTrue(listRes.message.contains("[ACTIVE]"))

        val selectRes = executor.execute(
            mapOf("proxy_action" to "select_group", "proxy_group" to "Proxy", "proxy_node" to "HK-1")
        )
        assertTrue(selectRes.ok)
        assertEquals("HK-1", backend.selection.groupSelections["Proxy"])
        assertEquals(listOf("Proxy" to "HK-1"), backend.selectedLiveGroups)

        val modeRes = executor.execute(
            mapOf("proxy_action" to "set_routing_mode", "proxy_routing_mode" to "chain_ovpn_over_proxy")
        )
        assertTrue(modeRes.ok)
        assertEquals(RoutingMode.CHAIN_OVPN_OVER_PROXY, backend.selection.routingMode)
        assertEquals(1, backend.reloadCount)

        val delayRes = executor.execute(mapOf("proxy_action" to "test_delay", "proxy_group" to "Proxy"))
        assertTrue(delayRes.ok)
        assertTrue(delayRes.message.contains("HK-1: 42ms"))
        assertTrue(delayRes.message.contains("US-1: timeout"))
    }

    @Test
    fun `invalid proxy_action returns clear error`() = runBlocking {
        val backend = FakeProxyBackend()
        val executor = ProxyToolExecutor(backend, pollIntervalMs = 0L)

        val res = executor.execute(mapOf("proxy_action" to "unknown_op"))
        assertFalse(res.ok)
        assertTrue(res.message.contains("Invalid proxy_action"))
    }
}
