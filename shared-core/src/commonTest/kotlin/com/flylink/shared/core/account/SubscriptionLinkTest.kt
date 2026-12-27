package com.flylink.shared.core.account

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubscriptionLinkTest {
    private val clash = """
        mixed-port: 7890
        external-controller: 127.0.0.1:9090
        proxies:
          - name: 香港 Trojan
            type: trojan
            server: tj.example.com
            port: 443
            password: pw123
            sni: tj.example.com
            external-controller: 127.0.0.1:1
            script: evil
          - name: 日本 VMess
            type: vmess
            server: vm.example.com
            port: 443
            uuid: 11111111-2222-3333-4444-555555555555
            alterId: 0
            cipher: auto
            tls: true
            network: ws
            ws-opts:
              path: /ws
              headers:
                Host: cdn.example.com
          - name: 剩余流量：100GB
            type: ss
            server: info.example.com
            port: 8388
            cipher: aes-256-gcm
            password: pw
          - name: 坏节点
            type: trojan
            server: bad.example.com
            port: 443
    """.trimIndent()

    @Test
    fun clashImportKeepsRawAndDropsDangerousKeys() {
        val imp = parseSubscriptionLinkArtifact(clash)
        assertEquals(4, imp.nodes.size)
        val trojan = imp.nodes.first { it.name == "香港 Trojan" }
        assertTrue(trojan.localConnectable)
        assertTrue(trojan.usable)
        assertNull(trojan.grantNodeId)
        val raw = assertNotNull(imp.rawByNodeId[trojan.id])
        assertEquals("trojan", raw.protocol)
        assertFalse(raw.fields.containsKey("external-controller"))
        assertFalse(raw.fields.containsKey("script"))
        // Credentials never enter the display model or toString.
        assertFalse(trojan.toString().contains("pw123"))
        assertFalse(raw.toString().contains("pw123"))
        val vmess = imp.nodes.first { it.name == "日本 VMess" }
        assertTrue(vmess.localConnectable)
        val info = imp.nodes.first { it.info }
        assertFalse(info.localConnectable)
        assertFalse(info.usable)
        val bad = imp.nodes.first { it.name == "坏节点" }
        assertFalse(bad.localConnectable)
        assertFalse(bad.usable)
    }

    @Test
    fun wholeArtifactBase64UriListDecodes() {
        val b64 = "dHJvamFuOi8vcHcxMjNAdGouZXhhbXBsZS5jb206NDQzP3NuaT10ai5leGFtcGxlLmNvbSNUcm9qYW4lMjBISwp" +
            "zczovL1lXVnpMVEkxTmkxblkyMDZjMlZqY21WMExYQjNAc3MuZXhhbXBsZS5jb206ODM4OCNTUyUyMEpQ"
        val imp = parseSubscriptionLinkArtifact(b64)
        assertEquals(2, imp.nodes.size)
        assertTrue(imp.nodes.all { it.localConnectable })
        assertEquals(setOf("trojan", "ss"), imp.nodes.map { it.protocol }.toSet())
    }

    @Test
    fun uriSchemesConvertIncludingVmess() {
        val vmess = "vmess://eyJ2IjogIjIiLCAicHMiOiAiVk0gXHU4MjgyXHU3MGI5IiwgImFkZCI6ICJ2bS5leGFtcGxlLmNvbSIsICJwb3J0IjogIjQ0MyIsICJpZCI6ICIxMTExMTExMS0yMjIyLTMzMzMtNDQ0NC01NTU1NTU1NTU1NTUiLCAiYWlkIjogIjAiLCAic2N5IjogImF1dG8iLCAibmV0IjogIndzIiwgImhvc3QiOiAiY2RuLmV4YW1wbGUuY29tIiwgInBhdGgiOiAiL3dzIiwgInRscyI6ICJ0bHMiLCAic25pIjogInNuaS5leGFtcGxlLmNvbSJ9"
        val imp = parseSubscriptionLinkArtifact(
            listOf(
                "vless://11111111-2222-3333-4444-555555555555@vl.example.com:443?security=tls&sni=vl.example.com&type=ws&path=%2Fws&host=cdn.example.com#VLESS",
                "hysteria2://pw@hy.example.com:8443?sni=hy.example.com#HY2",
                "tuic://11111111-2222-3333-4444-555555555555:pw@tu.example.com:443?sni=tu.example.com#TUIC",
                vmess,
                "socks5://u:p@sk.example.com:1080#SOCKS",
            ).joinToString("\n"),
        )
        val byName = imp.nodes.associateBy { it.name }
        assertTrue(byName.getValue("VLESS").localConnectable)
        assertTrue(byName.getValue("HY2").localConnectable)
        assertTrue(byName.getValue("TUIC").localConnectable)
        assertTrue(imp.nodes.first { it.protocol == "vmess" }.localConnectable)
        assertFalse(byName.getValue("SOCKS").localConnectable)
    }

    @Test
    fun projectionPinsEndpointAndWhitelistsTopLevel() {
        val imp = parseSubscriptionLinkArtifact(clash)
        val trojan = imp.nodes.first { it.name == "香港 Trojan" }
        val raw = assertNotNull(imp.rawByNodeId[trojan.id])
        val proj = buildSubLinkProjection(raw, "203.0.113.9")
        assertTrue(proj.contains("\"endpoint\":\"203.0.113.9\""))
        assertTrue(proj.contains("server: '203.0.113.9'"))
        assertTrue(proj.contains("name: 'FlyLinkSubNode'"))
        // Original hostname survives only as TLS SNI.
        assertTrue(proj.contains("sni: 'tj.example.com'"))
        assertFalse(proj.contains("external-controller"))
        assertFalse(proj.contains("香港 Trojan"))
        assertTrue(proj.contains("MATCH,PROXY"))
        // Backend DNS parity (#1185): respect-rules + domestic
        // #DIRECT bootstrap + empty-NOERROR intranet policy.
        assertTrue(proj.contains("respect-rules: true"))
        assertTrue(proj.contains("'https://223.5.5.5/dns-query#DIRECT'"))
        assertTrue(proj.contains("'119.29.29.29#DIRECT'"))
        assertEquals(3, proj.split("rcode://success").size - 1)
        assertFalse(proj.contains("rcode://refused"))
        assertTrue(proj.contains("mode: rule"))
        assertTrue(proj.contains("\"splitMode\":\"auto\""))
        assertTrue(proj.contains("auto-route: false"))
        assertTrue(proj.contains("\\\"allowLan\\\":false") || proj.contains("\"allowLan\":false"))
        // Kill switch defaults off; the Settings choice reaches
        // the helper projection verbatim (Yi 2026-12-23).
        assertTrue(proj.contains("\"killSwitch\":false"))
        val ksProj = buildSubLinkProjection(
            raw, "203.0.113.9",
            killSwitch = true,
        )
        assertTrue(ksProj.contains("\"killSwitch\":true"))
    }

    @Test
    fun capsHold() {
        val many = (1..600).joinToString("\n") {
            "trojan://pw@h$it.example.com:443#N$it"
        }
        val imp = parseSubscriptionLinkArtifact(many)
        assertTrue(imp.nodes.size <= 512)
    }
}
