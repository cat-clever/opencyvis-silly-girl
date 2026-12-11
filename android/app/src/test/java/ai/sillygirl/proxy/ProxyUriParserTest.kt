package ai.sillygirl.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ProxyUriParserTest {

    @Test
    fun parseVlessRealityUri() {
        val uri = "vless://11111111-2222-3333-4444-555555555555@vless.example.com:443" +
            "?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com" +
            "&fp=chrome&pbk=PUBKEY123&sid=ab12&type=tcp#US-Reality"

        val res = ProxyUriParser.parseShareUri(uri)
        assertTrue(res.isSuccess)
        val p = res.getOrThrow()
        assertEquals("US-Reality", p.name)
        assertEquals("vless", p.type)
        assertEquals("vless.example.com", p.server)
        assertEquals(443, p.port)
        assertTrue(p.yamlSnippet.contains("flow: xtls-rprx-vision"))
        assertTrue(p.yamlSnippet.contains("public-key: \"PUBKEY123\""))
        assertTrue(p.yamlSnippet.contains("short-id: \"ab12\""))
    }

    @Test
    fun parseTrojanAndHysteria2BatchAndBase64() {
        val trojan = "trojan://pass123@tr.example.com:443?sni=tr.example.com#JP-Trojan"
        val hy2 = "hy2://hy2pass@hy.example.com:8443?sni=hy.example.com&insecure=1#SG-HY2"
        val rawBatch = "$trojan\n$hy2"
        val b64 = Base64.getEncoder().encodeToString(rawBatch.toByteArray(Charsets.UTF_8))

        val parsed = ProxyUriParser.parseAuto(b64)
        assertEquals(2, parsed.profiles.size)
        assertTrue(parsed.errors.isEmpty())
        assertEquals("trojan", parsed.profiles[0].type)
        assertEquals("hysteria2", parsed.profiles[1].type)
    }

    @Test
    fun parseMihomoYamlBlockAndFlow() {
        val yaml = """
            proxies:
              - name: "Node-A"
                type: vless
                server: a.example.com
                port: 443
                uuid: "11111111-2222-3333-4444-555555555555"
                tls: true
              - { name: "Node-B", type: trojan, server: b.example.com, port: 443, password: "secret" }
        """.trimIndent()

        val parsed = ProxyUriParser.parseAuto(yaml)
        assertEquals(2, parsed.profiles.size)
        assertEquals("Node-A", parsed.profiles[0].name)
        assertEquals("vless", parsed.profiles[0].type)
        assertEquals("Node-B", parsed.profiles[1].name)
        assertEquals("trojan", parsed.profiles[1].type)

        val exported = ProxyExporter.exportToMihomoYaml(parsed.profiles)
        assertTrue(exported.startsWith("proxies:"))
        assertTrue(exported.contains("Node-A"))
        assertTrue(exported.contains("Node-B"))
    }
}
