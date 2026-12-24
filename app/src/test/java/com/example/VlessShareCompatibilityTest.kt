package com.example

import com.example.core.Base64Compat
import com.example.core.ClientPolicy
import com.example.core.ConfigFingerprint
import com.example.core.ImportFailure
import com.example.core.ProxyParseResult
import com.example.core.ProxyRejectionReason
import com.example.core.ProxyUriParser
import com.example.data.import.LinkImporter
import com.example.data.local.ServerProfileEntity
import com.example.data.model.NodeFeatureOverrides
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VlessShareCompatibilityTest {
    private val id = "11111111-2222-3333-4444-555555555555"
    private val address = "share-fixture.example.test"
    private val base = "vless://$id@$address"
    private val reality = "$base?security=REALITY&pbk=fixture-public-key&sid=A1b2&sni=front.example.test"

    @Test fun realityAliasesCompileWithTheirTransportSettings() {
        for ((type, network) in listOf(
            "raw" to "tcp", "tcp" to "tcp", "xhttp" to "xhttp", "splithttp" to "xhttp", "grpc" to "grpc"
        )) {
            val options = when (network) {
                "xhttp" -> "&path=%2Fxray&host=xhttp.example.test&mode=stream-up&extra=%7B%7D"
                "grpc" -> "&serviceName=fixture-service&authority=grpc.example.test&mode=%20GuN%20"
                else -> "&headerType="
            }
            val node = parse("$reality&type=%20${type.uppercase(Locale.ROOT)}%20$options")
            val stream = outbound(node).getJSONObject("streamSettings")
            assertEquals(network, stream.getString("network"))
            assertEquals("reality", stream.getString("security"))
            val security = stream.getJSONObject("realitySettings")
            assertEquals("fixture-public-key", security.getString("publicKey"))
            assertEquals("A1b2", security.getString("shortId"))
            assertEquals("front.example.test", security.getString("serverName"))
            assertEquals("/", security.getString("spiderX"))
            if (network == "xhttp") {
                val settings = stream.getJSONObject("xhttpSettings")
                assertEquals("/xray", settings.getString("path"))
                assertEquals("xhttp.example.test", settings.getString("host"))
                assertEquals("stream-up", settings.getString("mode"))
                assertFalse(settings.has("extra"))
            }
            if (network == "grpc") {
                val settings = stream.getJSONObject("grpcSettings")
                assertEquals("fixture-service", settings.getString("serviceName"))
                assertEquals("grpc.example.test", settings.getString("authority"))
                assertFalse(settings.has("multiMode"))
            }
        }
    }

    @Test fun bothVisionFlowsRequireRawEvenWhenRealitySupportsTheTransport() {
        for (flow in listOf("xtls-rprx-vision", "xtls-rprx-vision-udp443")) {
            for (type in listOf("raw", "tcp")) {
                val node = parse("$reality&type=$type&flow=%20$flow%20")
                assertEquals(flow, vlessUser(node).getString("flow"))
            }
            for (type in listOf("xhttp", "splithttp", "grpc", "ws", "httpupgrade")) {
                rejection("$base?security=tls&type=$type&flow=$flow", ProxyRejectionReason.VISION_REQUIRES_RAW)
            }
            for (type in listOf("xhttp", "splithttp", "grpc")) {
                rejection("$reality&type=$type&flow=$flow", ProxyRejectionReason.VISION_REQUIRES_RAW)
            }
        }
        rejection("$reality&flow=xtls-rprx-origin", ProxyRejectionReason.UNSUPPORTED_FLOW)
    }

    @Test fun realityRequiresItsPublicKeyAndSupportedTransport() {
        for (type in listOf("raw", "tcp", "xhttp", "splithttp", "grpc")) {
            rejection("$base?security=reality&type=$type&pbk=%20", ProxyRejectionReason.MISSING_REALITY_KEY)
        }
        for (type in listOf("ws", "httpupgrade")) {
            rejection("$reality&type=$type", ProxyRejectionReason.UNSUPPORTED_REALITY_TRANSPORT)
        }
        for (shortId in listOf("A", "not-hex", "ab".repeat(9))) {
            rejection(
                "$base?security=reality&pbk=fixture-public-key&sid=$shortId",
                ProxyRejectionReason.INVALID_REALITY_SHORT_ID
            )
        }
        val valid = "$base?security=reality&pbk=fixture-public-key&sid=001122334455aAcC"
        assertEquals("001122334455aAcC", parse(valid).shortId)
        assertEquals("", parse("$base?security=reality&pbk=fixture-public-key&sid=").shortId)
    }

    @Test fun grpcDefaultMultiAndSpiderPathRoundTripWithoutCollisions() {
        val grpc = "$reality&type=grpc&serviceName=tunnel&authority=grpc.example.test"
        val implicit = parse(grpc)
        for (default in listOf("&mode=", "&mode=%20gUn%20", "&spx=%2F")) {
            assertEquals(ConfigFingerprint.compute(implicit), ConfigFingerprint.compute(parse(grpc + default)))
        }
        val rootSpider = parse("$grpc&spx=%2F")
        assertTrue(ProxyUriParser.toShareUri(rootSpider.copy(rawUri = "")).contains("spx=%2F"))
        val hostAlias = parse("$reality&type=grpc&serviceName=tunnel&authority=&host=grpc.example.test")
        assertEquals(ConfigFingerprint.compute(implicit), ConfigFingerprint.compute(hostAlias))
        val multi = parse("$grpc&mode=%20MuLtI%20")
        val raw = "$grpc&mode=multi&spx=%2Fcover%3Fseed%3D%252F%26slot%3D1#Provider%20name"
        val withSpider = parse(raw)
        val features = NodeFeatureOverrides.decode(withSpider.featureOverrides)
        assertEquals(NodeFeatureOverrides(spiderX = "/cover?seed=%2F&slot=1", grpcMultiMode = true), features)
        assertEquals(3, listOf(implicit, multi, withSpider).map(ConfigFingerprint::compute).toSet().size)
        assertEquals(raw, ProxyUriParser.toShareUri(withSpider))

        val freshShare = ProxyUriParser.toShareUri(withSpider.copy(rawUri = ""))
        assertTrue(freshShare.contains("mode=multi"))
        assertTrue(freshShare.contains("spx=%2Fcover%3Fseed%3D%252F%26slot%3D1"))
        assertTrue(freshShare.contains("authority=grpc.example.test"))
        assertFalse(ProxyUriParser.toShareUri(implicit.copy(rawUri = "")).contains("mode="))
        val reimported = parse(freshShare)
        assertEquals(features, NodeFeatureOverrides.decode(reimported.featureOverrides))
        assertEquals(outbound(withSpider).toString(), outbound(reimported).toString())
        assertEquals(ConfigFingerprint.compute(withSpider), ConfigFingerprint.compute(reimported))

        val compiled = compileTestTunnelConfig(reimported)
        val stream = outbound(reimported).getJSONObject("streamSettings")
        assertEquals(features.spiderX, stream.getJSONObject("realitySettings").getString("spiderX"))
        assertTrue(stream.getJSONObject("grpcSettings").getBoolean("multiMode"))
        val fromJson = ProxyUriParser.parseBatchWithReport(compiled.toString()).nodes.single()
        assertEquals(ConfigFingerprint.compute(withSpider), ConfigFingerprint.compute(fromJson))
        assertEquals(outbound(withSpider).toString(), outbound(parse(ProxyUriParser.toShareUri(fromJson))).toString())
    }

    @Test fun previouslyStoredRawUriWithAnIgnoredOptionCanStillBeExported() {
        val node = parse("$base?security=tls&type=tcp")
        val legacy = node.copy(rawUri = "${node.rawUri}&path=%2Fold", path = "/old")
        val exported = ProxyUriParser.toShareUri(legacy)
        assertFalse(exported.contains("path="))
        assertEquals(outbound(legacy).toString(), outbound(parse(exported)).toString())
    }

    @Test fun emptyOptionsAndEmptyXhttpExtraAreNoOps() {
        val emptyOptions = "&pcs=&vcn=&spx=&alpn=&fp=&sid=&flow=&mode=&serviceName=&authority=&host=&path=&headerType=%20"
        for (type in listOf("tcp", "xhttp", "grpc")) {
            val query = "$base?security=reality&pbk=fixture-public-key&type=$type"
            val defaults = parse(query)
            val explicit = parse(query + emptyOptions)
            assertEquals("chrome", explicit.fingerprint)
            assertEquals(outbound(defaults).toString(), outbound(explicit).toString())
            assertEquals(ConfigFingerprint.compute(defaults), ConfigFingerprint.compute(explicit))
        }
        val xhttp = "$base?type=xhttp&security=tls"
        for (extra in listOf("", "{}", "%7B%7D", "%7B%20%0A%20%7D", "%7B%20%09%0D%0A%7D", "%20%7B%7D%20")) {
            assertEquals(ConfigFingerprint.compute(parse(xhttp)), ConfigFingerprint.compute(parse("$xhttp&extra=$extra")))
        }
    }

    @Test fun unsupportedOptionsProduceFixedReasons() {
        val xhttp = "$base?security=tls&type=xhttp"
        val examples = listOf(
            "$xhttp&mode=unsupported" to ProxyRejectionReason.UNSUPPORTED_XHTTP_MODE,
            "$base?security=tls&type=grpc&mode=unsupported" to ProxyRejectionReason.UNSUPPORTED_GRPC_MODE,
            "$xhttp&extra=%7B%22headers%22%3A1%7D" to ProxyRejectionReason.UNSUPPORTED_XHTTP_EXTRA,
            "$xhttp&extra=%7B%0C%7D" to ProxyRejectionReason.UNSUPPORTED_XHTTP_EXTRA,
            "$xhttp&extra=%7B%C2%A0%7D" to ProxyRejectionReason.UNSUPPORTED_XHTTP_EXTRA,
            "$xhttp&extra=%5B%5D" to ProxyRejectionReason.UNSUPPORTED_XHTTP_EXTRA,
            "$xhttp&extra=null" to ProxyRejectionReason.UNSUPPORTED_XHTTP_EXTRA,
            "$base?security=tls&extra=%7B%7D" to ProxyRejectionReason.UNSUPPORTED_XHTTP_EXTRA,
            "$xhttp&pcs=pin-fixture" to ProxyRejectionReason.UNSUPPORTED_CERTIFICATE_PIN,
            "$xhttp&vcn=peer-fixture" to ProxyRejectionReason.UNSUPPORTED_CERTIFICATE_NAME,
            "$xhttp&ech=&echConfigList=ech-fixture" to ProxyRejectionReason.UNSUPPORTED_ECH,
            "$xhttp&ech=ech-fixture" to ProxyRejectionReason.UNSUPPORTED_ECH,
            "$reality&pqv=&mldsa65Verify=pqv-fixture" to ProxyRejectionReason.UNSUPPORTED_REALITY_PQV,
            "$reality&pqv=pqv-fixture" to ProxyRejectionReason.UNSUPPORTED_REALITY_PQV,
            "$xhttp&fm=&finalMask=mask-fixture" to ProxyRejectionReason.UNSUPPORTED_FINAL_MASK,
            "$xhttp&finalMask=none" to ProxyRejectionReason.UNSUPPORTED_FINAL_MASK,
            "$xhttp&headerType=http" to ProxyRejectionReason.UNSUPPORTED_HEADER_TYPE,
            "$xhttp&packetEncoding=unsupported" to ProxyRejectionReason.UNSUPPORTED_PACKET_ENCODING,
            "$xhttp&mystery-option" to ProxyRejectionReason.UNKNOWN_QUERY_OPTION,
            "$base?security=tls&type=grpc&host=first&authority=second" to ProxyRejectionReason.CONFLICTING_QUERY_OPTIONS,
            "$base?security=tls&type=grpc&path=%2Fignored" to ProxyRejectionReason.UNSUPPORTED_TRANSPORT_OPTION,
            "$xhttp&serviceName=ignored" to ProxyRejectionReason.UNSUPPORTED_TRANSPORT_OPTION,
            "$xhttp&authority=ignored" to ProxyRejectionReason.UNSUPPORTED_TRANSPORT_OPTION,
            "$base?security=tls&sni=first&host=ignored" to ProxyRejectionReason.UNSUPPORTED_TRANSPORT_OPTION,
            "$reality&alpn=h2" to ProxyRejectionReason.UNSUPPORTED_SECURITY_OPTION,
            "$xhttp&spx=%2Fignored" to ProxyRejectionReason.REALITY_OPTION_REQUIRES_REALITY,
            "$xhttp&pbk=ignored" to ProxyRejectionReason.REALITY_OPTION_REQUIRES_REALITY,
            "$reality&spx=relative" to ProxyRejectionReason.INVALID_REALITY_SPIDER_PATH,
            "$base?type=quic&security=tls" to ProxyRejectionReason.UNSUPPORTED_TRANSPORT,
            "$base?security=unsupported" to ProxyRejectionReason.UNSUPPORTED_SECURITY,
            "$base?security=tls&host=%ZZ" to ProxyRejectionReason.MALFORMED_LINK
        )
        for ((uri, reason) in examples) rejection(uri, reason)
    }

    @Test fun insecureFlagsAreRejectedForBothAliasesAndCannotBeOverridden() {
        for (flag in listOf("allowInsecure", "insecure")) {
            for (value in listOf("1", "true", "TRUE", "%20True%20")) {
                rejection("$base?security=tls&$flag=$value", ProxyRejectionReason.TLS_VERIFICATION_DISABLED)
            }
            for (value in listOf("", "0", "false", "FALSE")) {
                assertFalse(parse("$base?security=tls&$flag=$value").allowInsecure)
            }
        }
        rejection("$base?security=tls&allowInsecure=0&insecure=true", ProxyRejectionReason.TLS_VERIFICATION_DISABLED)
        rejection("$base?security=tls&insecure=1&%69nsecure=0", ProxyRejectionReason.CONFLICTING_QUERY_OPTIONS)
        rejection("$base?security=tls&insecure=yes", ProxyRejectionReason.INVALID_TLS_VERIFICATION_OPTION)
    }

    @Test fun normalizesOnlyTheNoneSentinelAndPreservesCaseSensitiveEncryption() {
        val tls = "$base?security=%20TLS%20"
        val default = parse(tls)
        val explicit = parse("$tls&encryption=NoNe")
        assertEquals("none", explicit.encryption)
        assertEquals("none", vlessUser(explicit).getString("encryption"))
        assertEquals("none", vlessUser(default.copy(encryption = " NONE ")).getString("encryption"))
        assertEquals(ConfigFingerprint.compute(default), ConfigFingerprint.compute(explicit))
        assertTrue(ProxyUriParser.toShareUri(explicit.copy(rawUri = "")).contains("encryption=none"))
        val key = Base64Compat.encodeToString(ByteArray(32) { it.toByte() }, urlSafe = true, noPadding = true)
        val value = "mlkem768x25519plus.native.1rtt.$key"
        val encrypted = parse("$base?security=none&type=raw&encryption=$value")
        assertEquals(value, encrypted.encryption)
        assertEquals(value, vlessUser(encrypted).getString("encryption"))
        assertEquals(value, parse(ProxyUriParser.toShareUri(encrypted.copy(rawUri = ""))).encryption)
        assertNotEquals(ConfigFingerprint.compute(encrypted), ConfigFingerprint.compute(
            encrypted.copy(encryption = "mlkem768x25519plus.native.1rtt.${key.lowercase(Locale.ROOT)}")
        ))
        rejection("$tls&encryption=${value.uppercase(Locale.ROOT)}", ProxyRejectionReason.UNSUPPORTED_ENCRYPTION)
        rejection("$base?security=none&encryption=NONE", ProxyRejectionReason.UNENCRYPTED_VLESS)
    }

    @Test fun blankSecurityStillRequiresVlessPayloadEncryption() {
        for (security in listOf("", "%20%09")) {
            for (encryption in listOf("", "&encryption=", "&encryption=none")) {
                rejection("$base?security=$security$encryption", ProxyRejectionReason.UNENCRYPTED_VLESS)
            }
        }
        rejection(
            "$base?security=&encryption=mlkem768x25519plus.xorpub.0rtt.short",
            ProxyRejectionReason.UNSUPPORTED_ENCRYPTION
        )
    }

    @Test fun blankTransportDefaultsToTcpButUnknownOrConflictingOptionsStillReject() {
        val tls = "$base?security=tls"
        val omitted = parse(tls)
        for (type in listOf("", "%20%09")) {
            val explicit = parse("$tls&type=$type")
            assertEquals("TCP", explicit.transport)
            assertEquals(ConfigFingerprint.compute(omitted), ConfigFingerprint.compute(explicit))
        }
        rejection("$tls&type=kcp", ProxyRejectionReason.UNSUPPORTED_TRANSPORT)
        rejection("$tls&type=&type=kcp", ProxyRejectionReason.CONFLICTING_QUERY_OPTIONS)
        rejection("$base?security=&security=tls", ProxyRejectionReason.CONFLICTING_QUERY_OPTIONS)
    }

    @Test fun bracketedIpv6DefaultPortAndTolerantFragmentsSurviveEdgeMarks() {
        val fragment = "Server 🇮🇷 ? /! %ZZ"
        val wrapped = "\uFEFF\u202A \u200Evless://$id@[2001:db8::1]?security=tls#$fragment\u2069\u200B"
        val node = parse(wrapped)
        assertEquals("2001:db8::1", node.address)
        assertEquals(443, node.port)
        assertEquals(fragment, node.name)
        assertTrue(ProxyUriParser.toShareUri(node.copy(rawUri = "")).contains("@[2001:db8::1]:443"))
        for (authority in listOf("::1", "2001:db8::1", "2001:db8::1:443")) {
            rejection("vless://$id@$authority?security=tls", ProxyRejectionReason.IPV6_NEEDS_BRACKETS)
        }
        rejection("vless://$id@[2001:db8::1]:99999?security=tls", ProxyRejectionReason.INVALID_PORT)
        rejection("vless://$id@?security=tls", ProxyRejectionReason.MISSING_HOST)
        rejection("vless://$address?security=tls", ProxyRejectionReason.MISSING_CREDENTIAL)
    }

    @Test fun mixedListsKeepPhysicalLineNumbersAndOpaqueRejections() {
        val bad = "$base?security=tls&type=grpc&mode=mode-fixture#fragment-fixture"
        val content = "\r\n\uFEFF\u200F$bad\r\n  // Comment\r\n\u2066$reality&type=grpc\u2069\r\n$base?security=tls&insecure=true"
        val expected = listOf(
            ImportFailure.Link(2, ProxyRejectionReason.UNSUPPORTED_GRPC_MODE),
            ImportFailure.Link(5, ProxyRejectionReason.TLS_VERIFICATION_DISABLED)
        )
        val encoded = Base64Compat.encodeToString(content.toByteArray())
        for (input in listOf(content, encoded)) {
            val batch = ProxyUriParser.parseBatchWithReport(input)
            assertEquals(expected, batch.failures)
            assertEquals(1, batch.nodes.size)
            val entries = LinkImporter.handleMany(input)
            assertEquals(expected, entries.filterIsInstance<LinkImporter.Result.Unsupported>().map { it.failure })
            assertEquals(1, entries.filterIsInstance<LinkImporter.Result.Nodes>().single().nodes.size)
            val diagnosticText = (batch.failures + entries.filterIsInstance<LinkImporter.Result.Unsupported>()).toString()
            for (privateInput in listOf(id, address, "mode-fixture", "fragment-fixture", "vless://")) {
                assertFalse(diagnosticText.contains(privateInput))
            }
        }
        val malformedText = "\r\nnot_a_share_link"
        val failure = ImportFailure.Link(2, ProxyRejectionReason.MALFORMED_LINK)
        assertEquals(listOf(failure), ProxyUriParser.parseBatchWithReport(malformedText).failures)
        assertEquals(LinkImporter.Result.Unsupported(failure), LinkImporter.handleMany(malformedText).single())
    }

    private fun parse(link: String): ServerProfileEntity =
        (ProxyUriParser.parseSingleProxyUri(link) as ProxyParseResult.Success).profile.also { profile ->
            assertEquals(null, ClientPolicy.rejectionReason(profile))
        }

    private fun rejection(link: String, reason: ProxyRejectionReason) {
        assertEquals(ProxyParseResult.Failure(reason), ProxyUriParser.parseSingleProxyUri(link))
    }

    private fun outbound(node: ServerProfileEntity) =
        compileTestTunnelConfig(node).getJSONArray("outbounds").getJSONObject(0)

    private fun vlessUser(node: ServerProfileEntity) = outbound(node).getJSONObject("settings")
        .getJSONArray("vnext").getJSONObject(0).getJSONArray("users").getJSONObject(0)
}
