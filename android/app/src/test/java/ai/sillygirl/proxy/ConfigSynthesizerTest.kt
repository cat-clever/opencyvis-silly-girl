package ai.sillygirl.proxy

import ai.sillygirl.db.OpenVpnProfileEntity
import ai.sillygirl.db.ProxyProfileEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigSynthesizerTest {

    private val openVpn = OpenVpnProfileEntity(
        id = "ovpn-1",
        name = "Corp VPN [Special]",
        server = "vpn.corp.com",
        port = 1194,
        proto = "udp",
        cipher = "AES-256-GCM",
        auth = "SHA256",
        username = "alice",
        password = "secret",
        caCert = "-----BEGIN CERTIFICATE-----\nCA\n-----END CERTIFICATE-----",
        customDns = "10.0.0.53",
        createdAt = 1L,
        updatedAt = 1L,
    )

    private val proxy = ProxyProfileEntity(
        id = "proxy-1",
        name = "US Node #1",
        type = "vless",
        server = "vless.example.com",
        port = 443,
        yamlSnippet = """
            name: "US Node #1"
            type: vless
            server: "vless.example.com"
            port: 443
            uuid: "11111111-2222-3333-4444-555555555555"
            tls: true
            udp: true
        """.trimIndent(),
        createdAt = 1L,
        updatedAt = 1L,
    )

    @Test
    fun failWhenNeitherSelected() {
        val result = ConfigSynthesizer.synthesize(null, null, ActiveSelectionState())
        assertTrue(result.isFailure)
    }

    @Test
    fun parallelSplitModeUsesFixedAliasesAndRules() {
        val state = ActiveSelectionState(
            selectedOpenVpnId = openVpn.id,
            selectedProxyId = proxy.id,
            routingMode = RoutingMode.PARALLEL,
            internalCidrs = listOf("10.0.0.0/8", "172.16.0.0/12"),
            internalDomains = listOf("corp.internal"),
            bypassCn = true,
        )
        val yaml = ConfigSynthesizer.synthesize(openVpn, proxy, state).getOrThrow()

        assertTrue(yaml.contains("name: \"ACTIVE_PROXY\""))
        assertTrue(yaml.contains("name: \"ACTIVE_OPENVPN\""))
        assertFalse(yaml.contains("dialer-proxy:"))
        assertTrue(yaml.contains("IP-CIDR,10.0.0.0/8,ACTIVE_OPENVPN,no-resolve"))
        assertTrue(yaml.contains("DOMAIN-SUFFIX,corp.internal,ACTIVE_OPENVPN"))
        assertTrue(yaml.contains("GEOIP,CN,DIRECT,no-resolve"))
        assertTrue(yaml.contains("MATCH,ACTIVE_PROXY"))
        assertTrue(yaml.contains("\"+.corp.internal\": [10.0.0.53]"))
        assertTrue(yaml.contains("auto-route: false"))
    }

    @Test
    fun chainOvpnOverProxyInjectsDialerProxyIntoOpenVpn() {
        val state = ActiveSelectionState(
            selectedOpenVpnId = openVpn.id,
            selectedProxyId = proxy.id,
            routingMode = RoutingMode.CHAIN_OVPN_OVER_PROXY,
        )
        val yaml = ConfigSynthesizer.synthesize(openVpn, proxy, state).getOrThrow()

        assertTrue(yaml.contains("dialer-proxy: \"ACTIVE_PROXY\""))
        assertFalse(yaml.contains("dialer-proxy: \"ACTIVE_OPENVPN\""))
    }

    @Test
    fun chainProxyOverOvpnInjectsDialerProxyIntoProxy() {
        val state = ActiveSelectionState(
            selectedOpenVpnId = openVpn.id,
            selectedProxyId = proxy.id,
            routingMode = RoutingMode.CHAIN_PROXY_OVER_OVPN,
        )
        val yaml = ConfigSynthesizer.synthesize(openVpn, proxy, state).getOrThrow()

        assertTrue(yaml.contains("dialer-proxy: \"ACTIVE_OPENVPN\""))
        assertFalse(yaml.contains("dialer-proxy: \"ACTIVE_PROXY\""))
    }

    @Test
    fun soloOpenVpnSplitAndGlobalModes() {
        val splitYaml = ConfigSynthesizer.synthesize(
            openVpn,
            null,
            ActiveSelectionState(selectedOpenVpnId = openVpn.id, openVpnGlobalWhenSolo = false)
        ).getOrThrow()
        assertTrue(splitYaml.contains("name: \"ACTIVE_OPENVPN\""))
        assertFalse(splitYaml.contains("ACTIVE_PROXY"))
        assertTrue(splitYaml.contains("MATCH,DIRECT"))

        val globalYaml = ConfigSynthesizer.synthesize(
            openVpn,
            null,
            ActiveSelectionState(selectedOpenVpnId = openVpn.id, openVpnGlobalWhenSolo = true)
        ).getOrThrow()
        assertTrue(globalYaml.contains("MATCH,ACTIVE_OPENVPN"))
    }

    @Test
    fun soloProxyMode() {
        val yaml = ConfigSynthesizer.synthesize(
            null,
            proxy,
            ActiveSelectionState(selectedProxyId = proxy.id, bypassCn = true)
        ).getOrThrow()
        assertTrue(yaml.contains("name: \"ACTIVE_PROXY\""))
        assertFalse(yaml.contains("ACTIVE_OPENVPN"))
        assertTrue(yaml.contains("GEOIP,CN,DIRECT,no-resolve"))
        assertTrue(yaml.contains("MATCH,ACTIVE_PROXY"))
        assertTrue(yaml.contains("ipv6: true"))
        assertTrue(yaml.contains("  ipv6: true"))
        assertTrue(yaml.contains("fake-ip-range6: fc00::/18"))
        assertTrue(yaml.contains("2400:3200::1"))

        val v4OnlyYaml = ConfigSynthesizer.synthesize(
            null,
            proxy,
            ActiveSelectionState(selectedProxyId = proxy.id, bypassCn = true, ipv6Enabled = false)
        ).getOrThrow()
        assertTrue(v4OnlyYaml.contains("ipv6: false"))
        assertTrue(v4OnlyYaml.contains("  ipv6: false"))
        assertFalse(v4OnlyYaml.contains("fake-ip-range6"))
        assertFalse(v4OnlyYaml.contains("2400:3200::1"))
    }
}
