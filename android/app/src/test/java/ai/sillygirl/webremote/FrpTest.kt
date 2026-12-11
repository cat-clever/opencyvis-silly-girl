package ai.sillygirl.webremote

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ConnectException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FrpTest {

    private fun sampleConfig(
        serverAddr: String = "frp.example.com",
        serverPort: Int = 7000,
        token: String = "secret123",
        remotePort: Int = 16080,
        localPort: Int = 6080,
        proxyName: String = "sillygirl-web",
        tlsEnabled: Boolean = false,
        wssEnabled: Boolean = false,
    ) = FrpConfig(
        serverAddr = serverAddr,
        serverPort = serverPort,
        token = token,
        remotePort = remotePort,
        localPort = localPort,
        proxyName = proxyName,
        tlsEnabled = tlsEnabled,
        wssEnabled = wssEnabled,
    )

    @Test
    fun `config validation catches empty address and out-of-range ports`() {
        assertEquals(
            FrpConfig.ValidationError.EMPTY_SERVER_ADDR,
            sampleConfig(serverAddr = "   ").validate(),
        )
        assertEquals(
            FrpConfig.ValidationError.INVALID_SERVER_PORT,
            sampleConfig(serverPort = 0).validate(),
        )
        assertEquals(
            FrpConfig.ValidationError.INVALID_REMOTE_PORT,
            sampleConfig(remotePort = 70000).validate(),
        )
        assertEquals(
            FrpConfig.ValidationError.INVALID_LOCAL_PORT,
            sampleConfig(localPort = -1).validate(),
        )
        assertNull(sampleConfig().validate())
        assertTrue(sampleConfig().isValid())
    }

    @Test
    fun `toToml renders auth tls and escapes special characters`() {
        val toml = sampleConfig(
            serverAddr = "frp.example.com",
            token = "p@ss\"\\word\n",
            tlsEnabled = true,
            wssEnabled = true,
        ).toToml(loginFailExit = true)

        assertTrue(toml.contains("serverAddr = \"frp.example.com\""))
        assertTrue(toml.contains("serverPort = 7000"))
        assertTrue(toml.contains("loginFailExit = true"))
        assertTrue(toml.contains("auth.method = \"token\""))
        assertTrue(toml.contains("auth.token = \"p@ss\\\"\\\\word \""))
        assertTrue(toml.contains("transport.protocol = \"wss\""))
        assertTrue(toml.contains("transport.tls.enable = true"))
        assertTrue(toml.contains("type = \"tcp\""))
        assertTrue(toml.contains("localPort = 6080"))
        assertTrue(toml.contains("remotePort = 16080"))
    }

    @Test
    fun `toToml omits auth when token is empty`() {
        val toml = sampleConfig(token = "").toToml(loginFailExit = false)
        assertFalse(toml.contains("auth.method"))
        assertFalse(toml.contains("auth.token"))
        assertFalse(toml.contains("transport.protocol"))
        assertFalse(toml.contains("transport.tls.enable"))
    }

    @Test
    fun `publicUrl formats hostname and ipv6`() {
        assertEquals(
            "http://frp.example.com:16080/?token=abc",
            sampleConfig().publicUrl("abc"),
        )
        assertEquals(
            "http://[2001:db8::1]:16080/?token=abc",
            sampleConfig(serverAddr = "2001:db8::1").publicUrl("abc"),
        )
        assertNull(sampleConfig().publicUrl(""))
    }

    @Test
    fun `client manager parses frpc log lines into state and errors`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val manager = FrpClientManager(context)

        manager.handleLogLine("2026/12/09 16:30:00 [I] [proxy_manager.go:173] [sillygirl-web] start proxy success")
        assertEquals(FrpClientManager.State.CONNECTED, manager.state)
        assertNull(manager.lastError)

        manager.handleLogLine("2026/12/09 16:30:05 [W] [service.go:130] login to server failed: token in login doesn't match")
        assertEquals(FrpClientManager.State.ERROR, manager.state)
        assertEquals("Authentication failed (invalid token/password)", manager.lastError)

        assertEquals(
            "Remote port is already in use on the server",
            FrpClientManager.extractErrorFromLog("[E] [control.go:170] [sillygirl-web] start error: port already used"),
        )
    }

    @Test
    fun `connectivity tester handles validation, tcp failure, already connected, and handshake`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        val invalidTester = FrpConnectivityTester(context)
        val invalidRes = invalidTester.test(sampleConfig(serverAddr = ""))
        assertFalse(invalidRes.success)
        assertEquals(FrpConfig.ValidationError.EMPTY_SERVER_ADDR, invalidRes.validationError)

        val tcpFailTester = FrpConnectivityTester(
            context = context,
            tcpProbe = { _, _, _ -> throw ConnectException("Connection refused") },
        )
        val tcpFailRes = tcpFailTester.test(sampleConfig())
        assertFalse(tcpFailRes.success)
        assertFalse(tcpFailRes.tcpReachable)
        assertEquals("Connection refused", tcpFailRes.errorMessage)

        val alreadyConnectedTester = FrpConnectivityTester(
            context = context,
            tcpProbe = { _, _, _ -> 18L },
        )
        val alreadyRes = alreadyConnectedTester.test(sampleConfig(), alreadyConnectedSameConfig = true)
        assertTrue(alreadyRes.success)
        assertTrue(alreadyRes.tcpReachable)
        assertEquals(18L, alreadyRes.tcpLatencyMs)
        assertTrue(alreadyRes.handshakeVerified)

        val handshakeFailTester = FrpConnectivityTester(
            context = context,
            tcpProbe = { _, _, _ -> 25L },
            frpHandshakeProbe = { _, _ ->
                FrpConnectivityTester.HandshakeResult(false, "Authentication failed (invalid token/password)")
            },
        )
        val failRes = handshakeFailTester.test(sampleConfig())
        assertFalse(failRes.success)
        assertTrue(failRes.tcpReachable)
        assertEquals(25L, failRes.tcpLatencyMs)
        assertFalse(failRes.handshakeVerified)
        assertEquals("Authentication failed (invalid token/password)", failRes.errorMessage)

        val handshakeOkTester = FrpConnectivityTester(
            context = context,
            tcpProbe = { _, _, _ -> 12L },
            frpHandshakeProbe = { _, _ -> FrpConnectivityTester.HandshakeResult(true) },
        )
        val okRes = handshakeOkTester.test(sampleConfig())
        assertTrue(okRes.success)
        assertTrue(okRes.tcpReachable)
        assertEquals(12L, okRes.tcpLatencyMs)
        assertTrue(okRes.handshakeVerified)
    }
}
