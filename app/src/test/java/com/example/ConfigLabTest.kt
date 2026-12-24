package com.example

import com.example.core.Base64Compat
import com.example.core.ProxyParseResult
import com.example.core.ProxyRejectionReason
import com.example.core.ProxyUriParser
import com.example.data.import.LinkImporter
import com.example.data.local.ServerProfileEntity
import com.example.data.model.ProxyProtocol
import com.example.data.model.SecurityType
import com.example.data.model.StabilitySettings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/** Import-to-compiler contracts for the minimal official-core protocol subset. */
class ConfigLabTest {
    private val settings = StabilitySettings(experimentalModeEnabled = true)
    private val uuid = "11111111-2222-3333-4444-555555555555"
    private val vmessLink = "vmess://" + Base64Compat.encodeToString(JSONObject()
        .put("v", "2").put("add", "vmess.example.com").put("port", "443").put("id", uuid)
        .put("aid", "0").put("scy", "auto").put("net", "ws").put("path", "/ray")
        .put("tls", "tls").put("sni", "vmess.example.com").toString().toByteArray())
    private val ssUser = Base64Compat.encodeToString("aes-256-gcm:secret".toByteArray())
    private val samples = mapOf(
        ProxyProtocol.VLESS to "vless://$uuid@vless.example.com:443?type=ws&security=tls&sni=sni.example.com&path=%2Fws",
        ProxyProtocol.VMESS to vmessLink,
        ProxyProtocol.TROJAN to "trojan://secret@trojan.example.com:443?sni=sni.example.com",
        ProxyProtocol.SHADOWSOCKS to "ss://$ssUser@ss.example.com:8388",
        ProxyProtocol.SOCKS to "socks5://user:pass@socks.example.com:1080"
    )

    private fun parse(link: String) = (ProxyUriParser.parseSingleProxyUri(link) as ProxyParseResult.Success).profile

    @Test
    fun theLabCoversExactlyTheSupportedProtocols() {
        assertEquals(LinkImporter.compilableProtocols, samples.keys)
    }

    @Test
    fun everySupportedUriCompilesToItsOfficialOutbound() {
        for ((protocol, link) in samples) {
            val node = parse(link)
            val compiled = compileTestTunnelConfig(node, settings)
            val outbounds = compiled.getJSONArray("outbounds")
            assertEquals(protocol.name.lowercase(), outbounds.getJSONObject(0).getString("protocol"))
            assertEquals(2, compiled.getJSONArray("inbounds").length())
        }
    }

    @Test
    fun socksTlsJsonSharesWithTheSameCompiledOutbound() {
        val imported = socksTlsProfile()
        val withStaleUri = imported.copy(rawUri = "socks://socks.example.com:443")
        val shared = parse(ProxyUriParser.toShareUri(withStaleUri))

        assertEquals(SecurityType.TLS.name, shared.security)
        assertEquals("tls.example.com", shared.sni)
        val originalOutbound = compileTestTunnelConfig(imported, settings)
            .getJSONArray("outbounds").getJSONObject(0)
        val sharedOutbound = compileTestTunnelConfig(shared, settings)
            .getJSONArray("outbounds").getJSONObject(0)
        assertEquals(originalOutbound.toString(), sharedOutbound.toString())
    }

    @Test
    fun socksTlsShareRefusesJsonOptionsThatWouldBeLost() {
        val imported = socksTlsProfile(""", "alpn": ["h2"]""")
        assertEquals("h2", imported.alpn)
        val failure = assertThrows(IllegalArgumentException::class.java) { ProxyUriParser.toShareUri(imported) }
        assertTrue(failure.message.orEmpty().contains("cannot be represented losslessly"))
    }

    private fun socksTlsProfile(extraTlsSettings: String = "") = ProxyUriParser.parseBatchWithReport(
        """
        {"outbounds":[{
          "protocol":"socks",
          "settings":{"servers":[{"address":"socks.example.com","port":443,"users":[{"user":"test","pass":"fixture"}]}]},
          "streamSettings":{"network":"tcp","security":"tls","tlsSettings":{
            "serverName":"tls.example.com","fingerprint":"firefox" $extraTlsSettings
          }}
        }]}
        """.trimIndent()
    ).nodes.single()

    @Test
    fun experimentalAndUnsupportedUrisAreRejectedBeforeNodeCreation() {
        val links = mapOf(
            ProxyProtocol.HYSTERIA2 to "hy2://auth@h.example.com:443",
            ProxyProtocol.WIREGUARD to "wireguard://key@h.example.com:51820?publickey=key",
            ProxyProtocol.MASQUE to "masque://key@h.example.com:443?publickey=key",
            ProxyProtocol.HYSTERIA to "hysteria://auth@h.example.com:443",
            ProxyProtocol.TUIC to "tuic://uuid:pass@h.example.com:443",
            ProxyProtocol.ANYTLS to "anytls://pass@h.example.com:443",
            ProxyProtocol.SSH to "ssh://user:pass@h.example.com:22",
            ProxyProtocol.OPENCONNECT to "openconnect://user@h.example.com:443",
            ProxyProtocol.OPENVPN to "openvpn://user@h.example.com:1194",
            ProxyProtocol.DNSTT to "dnstt://h.example.com:53?publickey=key",
            ProxyProtocol.MASTERDNS to "masterdns://h.example.com:53?publickey=key",
            ProxyProtocol.HTTP to "http://user:pass@h.example.com:8080",
            ProxyProtocol.MIERU to "mieru://unsupported"
        )
        assertEquals(ProxyProtocol.entries.toSet() - samples.keys, links.keys)
        for ((protocol, link) in links) {
            assertEquals(
                "$protocol must not enter the connection pool",
                ProxyParseResult.Failure(ProxyRejectionReason.UNSUPPORTED_PROTOCOL),
                ProxyUriParser.parseSingleProxyUri(link)
            )
        }
    }

    @Test
    fun rawVlessAndTrojanRemainRejectedRegardlessOfFormerOptIns() {
        val node = parse(samples.getValue(ProxyProtocol.VLESS))
        for (protocol in listOf(ProxyProtocol.VLESS, ProxyProtocol.TROJAN)) {
            val failure = runCatching {
                compileTestTunnelConfig(
                    node.copy(protocol = protocol.name, security = SecurityType.NONE.name),
                    settings.copy(allowUnencryptedVless = true)
                )
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertTrue(failure?.message.orEmpty().contains("not supported"))
            assertFalse(failure?.message.orEmpty().contains(node.address))
            assertFalse(failure?.message.orEmpty().contains(node.uuidOrPassword))
        }
    }

    @Test
    fun encryptedVlessSurvivesImportAndCompilationWithoutExperimentalOptIn() {
        val key = Base64Compat.encodeToString(ByteArray(32) { it.toByte() }, urlSafe = true, noPadding = true)
        for (mode in listOf("native", "xorpub", "random")) {
            for (rtt in listOf("0rtt", "1rtt")) {
                val encryption = "mlkem768x25519plus.$mode.$rtt.$key"
                val node = parse(
                    "vless://$uuid@vless.example.com:443?security=none&type=tcp&headerType=none" +
                        "&flow=xtls-rprx-vision&encryption=$encryption"
                )
                val config = compileTestTunnelConfig(node)
                val outbound = config.getJSONArray("outbounds").getJSONObject(0)
                assertEquals(encryption, outbound.getJSONObject("settings").getJSONArray("vnext")
                    .getJSONObject(0).getJSONArray("users").getJSONObject(0).getString("encryption"))
                assertEquals("none", outbound.getJSONObject("streamSettings").getString("security"))
                assertEquals(encryption, ProxyUriParser.parseBatchWithReport(config.toString()).nodes.single().encryption)
            }
        }
    }

    @Test
    fun rawXrayJsonBlankStreamFieldsUseTheOmittedDefaultsAndStillRequireEncryption() {
        val key = Base64Compat.encodeToString(ByteArray(32) { it.toByte() }, urlSafe = true, noPadding = true)
        val encryption = "mlkem768x25519plus.xorpub.0rtt.$key"
        val raw = compileTestTunnelConfig(parse("vless://$uuid@fixture.example?encryption=$encryption"))
        val outbound = raw.getJSONArray("outbounds").getJSONObject(0)
        for (stream in listOf(JSONObject(), JSONObject().put("network", "").put("security", " \t"))) {
            outbound.put("streamSettings", stream)
            val node = ProxyUriParser.parseBatchWithReport(raw.toString()).nodes.single()
            assertEquals("TCP", node.transport)
            assertEquals(SecurityType.NONE.name, node.security)
            assertEquals(encryption, node.encryption)
        }
        outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0).put("encryption", "none")
        assertTrue(ProxyUriParser.parseBatchWithReport(raw.toString()).nodes.isEmpty())
    }

    @Test
    fun rawXrayJsonDoesNotInferTrojanTlsOrAcceptUnknownFieldsAsDefaults() {
        val raw = compileTestTunnelConfig(parse(samples.getValue(ProxyProtocol.TROJAN)))
        val stream = raw.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        stream.put("network", "")
        assertEquals("TCP", ProxyUriParser.parseBatchWithReport(raw.toString()).nodes.single().transport)
        stream.put("network", "kcp")
        assertTrue(ProxyUriParser.parseBatchWithReport(raw.toString()).nodes.isEmpty())
        stream.remove("network")
        stream.remove("security")
        assertTrue(ProxyUriParser.parseBatchWithReport(raw.toString()).nodes.isEmpty())
        stream.put("security", "")
        assertTrue(ProxyUriParser.parseBatchWithReport(raw.toString()).nodes.isEmpty())
    }

    @Test
    fun malformedVlessEncryptionCannotEnterParserOrCompiler() {
        val node = parse(samples.getValue(ProxyProtocol.VLESS))
        for (encryption in listOf(
            "mlkem768x25519plus.native.1rtt." + "A".repeat(1578),
            "mlkem768x25519plus.xorpub.0rtt.short",
            "mlkem768x25519plus.xorpub.0rtt." + "!".repeat(43), "unknown"
        )) {
            assertEquals(
                ProxyParseResult.Failure(ProxyRejectionReason.UNSUPPORTED_ENCRYPTION),
                ProxyUriParser.parseSingleProxyUri("vless://$uuid@vless.example.com:443?security=tls&encryption=$encryption")
            )
            assertTrue(runCatching {
                compileTestTunnelConfig(node.copy(encryption = encryption), settings)
            }.isFailure)
        }
    }

    @Test
    fun visionUdp443PacketEncodingXudpAndXhttpModesSurviveImportAndCompilation() {
        val visionUdp = parse(
            "vless://$uuid@vless.example.com:443?security=reality&type=tcp&pbk=test-pbk&sni=www.cloudflare.com&flow=xtls-rprx-vision-udp443&packetEncoding=xudp"
        )
        val visionConfig = compileTestTunnelConfig(visionUdp)
        val visionUser = visionConfig.getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)
        assertEquals("xtls-rprx-vision-udp443", visionUser.getString("flow"))
        assertEquals("xudp", visionUser.getString("packetEncoding"))
        val visionRoundTrip = ProxyUriParser.toShareUri(visionUdp.copy(rawUri = ""))
        assertTrue(visionRoundTrip.contains("packetEncoding=xudp"))
        assertEquals(visionUdp.flow, parse(visionRoundTrip).flow)

        for (mode in listOf("auto", "packet-up", "stream-up", "stream-one")) {
            val xhttpNode = parse(
                "vless://$uuid@xhttp.example.com:443?security=tls&type=xhttp&path=%2Fxhttp&mode=$mode"
            )
            val xhttpConfig = compileTestTunnelConfig(xhttpNode)
            assertEquals(
                mode,
                xhttpConfig.getJSONArray("outbounds").getJSONObject(0)
                    .getJSONObject("streamSettings").getJSONObject("xhttpSettings").getString("mode")
            )
            val jsonRoundTrip = ProxyUriParser.parseBatchWithReport(xhttpConfig.toString()).nodes.single()
            val recompiled = compileTestTunnelConfig(jsonRoundTrip)
            assertEquals(
                mode,
                recompiled.getJSONArray("outbounds").getJSONObject(0)
                    .getJSONObject("streamSettings").getJSONObject("xhttpSettings").getString("mode")
            )
        }
    }

    @Test
    fun unsupportedStoredProfilesFailInsteadOfCreatingABlackholeVpn() {
        for (protocol in ProxyProtocol.entries.toSet() - samples.keys) {
            val stored = ServerProfileEntity(
                protocol = protocol.name, address = "server.example.com", uuidOrPassword = "secret"
            )
            assertTrue("$protocol must fail before native startup", runCatching {
                compileTestTunnelConfig(stored, settings)
            }.isFailure)
        }
    }
}
