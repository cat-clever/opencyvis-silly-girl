package ai.sillygirl.proxy

import ai.sillygirl.db.OpenVpnProfileEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionSynthesizerTest {

    private val sampleSubscriptionYaml = """
        port: 7890
        mode: rule
        proxies:
          - name: "HK-01"
            type: vless
            server: hk.example.com
            port: 443
            uuid: "11111111-2222-3333-4444-555555555555"
            tls: true
          - { name: "JP-01", type: trojan, server: jp.example.com, port: 443, password: "pw" }

        proxy-groups:
          - name: "🚀 节点选择"
            type: select
            proxies:
              - "HK-01"
              - "JP-01"
              - DIRECT

        rule-providers:
          reject:
            type: http
            behavior: domain
            url: "https://example.com/reject.yaml"
            path: ./ruleset/reject.yaml
            interval: 86400

        rules:
          - RULE-SET,reject,REJECT
          - GEOIP,CN,DIRECT,no-resolve
          - MATCH,🚀 节点选择
    """.trimIndent()

    private val sampleOpenVpn = OpenVpnProfileEntity(
        id = "ovpn-1",
        name = "CorpVPN",
        server = "vpn.corp.com",
        port = 1194,
        proto = "udp",
        cipher = "AES-256-GCM",
        auth = "SHA256",
        username = "alice",
        password = "secret",
        caCert = "-----BEGIN CERTIFICATE-----\nCA\n-----END CERTIFICATE-----",
        createdAt = 1L,
        updatedAt = 1L,
    )

    @Test
    fun parseSubscriptionMetadataAndMergeWithOpenVpnAndCustomRules() {
        val sub = SubscriptionFetcher.parseLocalContent(sampleSubscriptionYaml, "MyAirport").getOrThrow()
        assertEquals(2, sub.nodeCount)
        assertEquals(1, sub.groupCount)
        assertEquals(3, sub.ruleCount)
        assertEquals("🚀 节点选择", sub.primaryGroupName)

        val state = ActiveSelectionState(
            selectedOpenVpnId = sampleOpenVpn.id,
            selectedSubscriptionId = sub.id,
            routingMode = RoutingMode.PARALLEL,
            internalCidrs = listOf("10.0.0.0/8"),
            internalDomains = listOf("corp.internal"),
            customRules = listOf("DOMAIN-SUFFIX,openai.com,🚀 节点选择"),
        )

        val yaml = ConfigSynthesizer.synthesize(sampleOpenVpn, null, state, sub).getOrThrow()
        assertTrue(yaml.contains("auto-route: false"))
        assertTrue(yaml.contains("proxy-groups:"))
        assertTrue(yaml.contains("rule-providers:"))
        assertTrue(yaml.contains("RULE-SET,reject,REJECT"))
        assertTrue(yaml.contains("name: \"ACTIVE_OPENVPN\""))

        // OpenVPN internal rules and custom rules must precede subscription rules
        val ovpnRuleIdx = yaml.indexOf("IP-CIDR,10.0.0.0/8,ACTIVE_OPENVPN,no-resolve")
        val customRuleIdx = yaml.indexOf("DOMAIN-SUFFIX,openai.com,🚀 节点选择")
        val subRuleIdx = yaml.indexOf("RULE-SET,reject,REJECT")
        assertTrue(ovpnRuleIdx in 0 until customRuleIdx)
        assertTrue(customRuleIdx < subRuleIdx)
    }

    @Test
    fun chainOvpnOverSubscriptionUsesPrimaryGroupAsDialerProxy() {
        val sub = SubscriptionFetcher.parseLocalContent(sampleSubscriptionYaml, "MyAirport").getOrThrow()
        val state = ActiveSelectionState(
            selectedOpenVpnId = sampleOpenVpn.id,
            selectedSubscriptionId = sub.id,
            routingMode = RoutingMode.CHAIN_OVPN_OVER_PROXY,
        )
        val yaml = ConfigSynthesizer.synthesize(sampleOpenVpn, null, state, sub).getOrThrow()
        assertTrue(yaml.contains("dialer-proxy: \"🚀 节点选择\""))
    }

    @Test
    fun subscriptionOverridesIpv6FalseToEnabledDualStack() {
        val subYaml = """
            ipv6: false
            dns:
              enable: true
              ipv6: false
              nameserver:
                - 223.5.5.5
            proxies:
              - name: "V6-Node"
                type: vless
                server: "240e:1234::1"
                port: 443
                uuid: "11111111-2222-3333-4444-555555555555"
                tls: true
            proxy-groups:
              - name: "Proxy"
                type: select
                proxies:
                  - "V6-Node"
            rules:
              - MATCH,Proxy
        """.trimIndent()
        val sub = SubscriptionFetcher.parseLocalContent(subYaml, "V6Sub").getOrThrow()
        val state = ActiveSelectionState(selectedSubscriptionId = sub.id, ipv6Enabled = true)
        val yaml = ConfigSynthesizer.synthesize(null, null, state, sub).getOrThrow()

        assertTrue(yaml.contains("\nipv6: true\n"))
        assertTrue(yaml.contains("  ipv6: true"))
        assertTrue(yaml.contains("  fake-ip-range6: fc00::/18"))
        assertTrue(!yaml.contains("ipv6: false"))

        val disabledYaml = ConfigSynthesizer.synthesize(
            null,
            null,
            ActiveSelectionState(selectedSubscriptionId = sub.id, ipv6Enabled = false),
            sub,
        ).getOrThrow()
        assertTrue(disabledYaml.contains("\nipv6: false\n"))
        assertTrue(disabledYaml.contains("  ipv6: false"))
        assertTrue(!disabledYaml.contains("fake-ip-range6"))
    }
}
