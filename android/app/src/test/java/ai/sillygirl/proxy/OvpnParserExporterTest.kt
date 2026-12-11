package ai.sillygirl.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OvpnParserExporterTest {

    private val sampleCa = """
        -----BEGIN CERTIFICATE-----
        MIIDTESTCA
        -----END CERTIFICATE-----
    """.trimIndent()

    private val sampleCert = """
        -----BEGIN CERTIFICATE-----
        MIIDTESTCERT
        -----END CERTIFICATE-----
    """.trimIndent()

    private val sampleKey = """
        -----BEGIN PRIVATE KEY-----
        MIIETESTKEY
        -----END PRIVATE KEY-----
    """.trimIndent()

    private val sampleTlsAuth = """
        -----BEGIN OpenVPN Static key V1-----
        0123456789abcdef
        -----END OpenVPN Static key V1-----
    """.trimIndent()

    @Test
    fun parseValidInlineOvpnAndRoundTripExport() {
        val raw = """
            client
            dev tun
            proto udp4
            remote vpn.corp.com 1194
            cipher AES-CBC
            auth SHA256
            auth-user-pass
            key-direction 1
            dhcp-option DNS 10.0.0.53
            <ca>
            $sampleCa
            </ca>
            <tls-auth>
            $sampleTlsAuth
            </tls-auth>
        """.trimIndent()

        val result = OvpnParser.parse(raw, "corp.ovpn", usernameOverride = "alice", passwordOverride = "s3cr3t")
        assertTrue(result is OvpnParser.ParseResult.Success)
        val success = result as OvpnParser.ParseResult.Success
        val p = success.profile

        assertEquals("corp", p.name)
        assertEquals("vpn.corp.com", p.server)
        assertEquals(1194, p.port)
        assertEquals("udp", p.proto)
        assertEquals("AES-128-CBC", p.cipher)
        assertEquals("SHA256", p.auth)
        assertEquals("1", p.keyDirection)
        assertEquals("10.0.0.53", p.customDns)
        assertTrue(success.requiresAuthUserPass)

        // Default export must NOT leak plaintext credentials
        val exportedSafe = OvpnExporter.exportToOvpn(p, includeCredentials = false)
        assertTrue(exportedSafe.contains("auth-user-pass"))
        assertFalse(exportedSafe.contains("s3cr3t"))
        assertTrue(exportedSafe.contains("<ca>"))
        assertTrue(exportedSafe.contains("<tls-auth>"))

        // Export with credentials includes them explicitly
        val exportedWithCreds = OvpnExporter.exportToOvpn(p, includeCredentials = true)
        assertTrue(exportedWithCreds.contains("<auth-user-pass>"))
        assertTrue(exportedWithCreds.contains("s3cr3t"))

        // Re-parsing exported .ovpn succeeds cleanly
        val reParsed = OvpnParser.parse(exportedSafe, "reimport")
        assertTrue(reParsed is OvpnParser.ParseResult.Success)
    }

    @Test
    fun rejectDevTap() {
        val raw = """
            client
            dev tap
            remote vpn.example.com 1194
            <ca>
            $sampleCa
            </ca>
        """.trimIndent()

        val result = OvpnParser.parse(raw)
        assertTrue(result is OvpnParser.ParseResult.Error)
        assertTrue((result as OvpnParser.ParseResult.Error).message.contains("tap"))
    }

    @Test
    fun rejectMissingCa() {
        val raw = """
            client
            dev tun
            remote vpn.example.com
        """.trimIndent()

        val result = OvpnParser.parse(raw)
        assertTrue(result is OvpnParser.ParseResult.Error)
        assertTrue((result as OvpnParser.ParseResult.Error).message.contains("<ca>"))
    }

    @Test
    fun rejectConflictingTlsAuthAndTlsCrypt() {
        val raw = """
            client
            dev tun
            remote vpn.example.com 1194
            <ca>
            $sampleCa
            </ca>
            <tls-auth>
            $sampleTlsAuth
            </tls-auth>
            <tls-crypt>
            $sampleTlsAuth
            </tls-crypt>
        """.trimIndent()

        val result = OvpnParser.parse(raw)
        assertTrue(result is OvpnParser.ParseResult.Error)
        assertTrue((result as OvpnParser.ParseResult.Error).message.contains("互斥"))
    }

    @Test
    fun detectExternalCaFileAndAcceptWhenInlined() {
        val raw = """
            client
            dev tun
            proto tcp-client
            remote vpn.example.com
            ca ca.crt
            <cert>
            $sampleCert
            </cert>
            <key>
            $sampleKey
            </key>
        """.trimIndent()

        val first = OvpnParser.parse(raw)
        assertTrue(first is OvpnParser.ParseResult.MissingExternalFiles)
        val missing = (first as OvpnParser.ParseResult.MissingExternalFiles).missingRefs
        assertEquals(1, missing.size)
        assertEquals("ca", missing[0].directive)
        assertEquals("ca.crt", missing[0].fileName)

        val second = OvpnParser.parse(raw, externalFiles = mapOf("ca" to sampleCa))
        assertTrue(second is OvpnParser.ParseResult.Success)
        val profile = (second as OvpnParser.ParseResult.Success).profile
        assertEquals("tcp", profile.proto)
        assertEquals(1194, profile.port)
        assertNull(OvpnParser.validateForConnect(profile))
    }
}
