package com.example

import com.example.core.EffectiveTrafficPolicy
import com.example.data.local.ServerProfileEntity
import com.example.data.model.ProxyProtocol
import com.example.data.model.SecurityType
import com.example.data.model.StabilitySettings
import com.example.xraycore.BuiltInNetworkDefaults
import com.example.xraycore.VerificationEndpoint
import com.example.xraycore.XrayConfigCompiler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the config handed to the native core (ADR 0001).
 *
 * The core ignores unknown JSON keys. These assertions pin the TUN contract and prevent
 * unused statistics collection from returning to the import-and-connect runtime.
 */
class CoreTunnelConfigTest {

    private fun node(): ServerProfileEntity = ServerProfileEntity(
        id = "node-core",
        name = "Core Contract",
        protocol = ProxyProtocol.VLESS.name,
        address = "203.0.113.7",
        port = 443,
        uuidOrPassword = "11111111-2222-3333-4444-555555555555",
        transport = "TCP",
        security = SecurityType.REALITY.name,
        sni = "www.cloudflare.com",
        publicKey = "test-pbk",
        shortId = "abcd"
    )

    @Test
    fun configUsesTheFixedBaselineMtuRegardlessOfFormerSettings() {
        val settings = StabilitySettings(mtu = 1360)
        val json = compileTestTunnelConfig(node(), settings)
        assertTrue("built-in DNS policy must be compiled into the core config", json.has("dns"))

        val inbounds = json.getJSONArray("inbounds")
        val protocols = (0 until inbounds.length()).map { inbounds.getJSONObject(it).getString("protocol") }

        assertTrue("tun inbound required for fd-based tunnelling, got $protocols", protocols.contains("tun"))
        assertTrue("loopback SOCKS inbound required for connection verification", protocols.contains("socks"))

        val tun = (0 until inbounds.length())
            .map { inbounds.getJSONObject(it) }
            .first { it.getString("protocol") == "tun" }
        assertEquals(1400, tun.getJSONObject("settings").getInt("MTU"))
    }

    @Test
    fun tunnelAndProbeCompileOnlyTheSuppliedAuthenticatedLoopbackListener() {
        val first = VerificationEndpoint(24111, "first-user", "first-password")
        val second = VerificationEndpoint(24112, "second-user", "second-password")
        val tunnel = compileTestTunnelConfig(node(), endpoint = first)
        val probe = JSONObject(XrayConfigCompiler.compileProbeConfig(node(), second))
        val inboundless = JSONObject(XrayConfigCompiler.compileProbeConfig(node()))
        for ((listener, endpoint) in listOf(
            tunnel.getJSONArray("inbounds").getJSONObject(1) to first,
            probe.getJSONArray("inbounds").getJSONObject(0) to second
        )) {
            assertEquals("socks", listener.getString("protocol"))
            assertEquals("127.0.0.1", listener.getString("listen"))
            assertEquals(endpoint.port, listener.getInt("port"))
            val settings = listener.getJSONObject("settings")
            assertEquals("password", settings.getString("auth"))
            assertFalse(settings.getBoolean("udp"))
            val accounts = settings.getJSONArray("accounts")
            assertEquals(1, accounts.length())
            assertEquals(endpoint.username, accounts.getJSONObject(0).getString("user"))
            assertEquals(endpoint.password, accounts.getJSONObject(0).getString("pass"))
        }
        assertEquals(1, probe.getJSONArray("inbounds").length())
        assertEquals(0, inboundless.getJSONArray("inbounds").length())
    }

    @Test
    fun iranUsesIpv4OnlyAnswersWhileOtherRegionsStayDualStack() {
        val settings = StabilitySettings()
        val iran = BuiltInNetworkDefaults.dns(EffectiveTrafficPolicy.resolve(settings, "ir"))
        assertEquals("UseIPv4", iran.getString("queryStrategy"))
        assertEquals("UseIP", BuiltInNetworkDefaults.dns(EffectiveTrafficPolicy.resolve(settings, "us")).getString("queryStrategy"))
        assertEquals("UseIP", BuiltInNetworkDefaults.dns(EffectiveTrafficPolicy.resolve(settings, null)).getString("queryStrategy"))
        val servers = iran.getJSONArray("servers")
        val localServer = servers.getJSONObject(0)
        assertEquals("localhost", localServer.getString("address"))
        assertTrue(localServer.getBoolean("finalQuery"))
        assertTrue(localServer.getBoolean("skipFallback"))
        val domesticServer = servers.getJSONObject(1)
        assertEquals("localhost", domesticServer.getString("address"))
        assertTrue(domesticServer.getBoolean("skipFallback"))
        val domestic = domesticServer.getJSONArray("domains")
        assertTrue(
            "Iranian services must bypass the tunneled DoH resolver",
            (0 until domestic.length()).map(domestic::getString).contains("domain:varzesh3.com")
        )
    }

    @Test
    fun configEnablesOnlyOutboundTrafficStatistics() {
        val json = compileTestTunnelConfig(node())
        assertTrue(json.has("stats"))
        assertTrue(json.getJSONObject("stats").length() == 0)
        val policy = json.getJSONObject("policy")
        val system = policy.getJSONObject("system")
        assertTrue(system.getBoolean("statsOutboundUplink"))
        assertTrue(system.getBoolean("statsOutboundDownlink"))
        val level0 = policy.getJSONObject("levels").getJSONObject("0")
        assertFalse(level0.getBoolean("statsUserUplink"))
        assertFalse(level0.getBoolean("statsUserDownlink"))
        assertFalse(level0.getBoolean("statsUserOnline"))
        assertEquals(64, level0.getInt("bufferSize"))
    }

    @Test
    fun unmatchedTrafficDefaultsToTheProxyWithoutRedundantRoutingDnsLookups() {
        val json = compileTestTunnelConfig(node())

        assertEquals("proxy-out", json.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
        val routing = json.getJSONObject("routing")
        assertEquals("AsIs", routing.getString("domainStrategy"))
        val rules = routing.getJSONArray("rules")
        for (index in 0 until rules.length()) {
            val rule = rules.getJSONObject(index)
            assertTrue("Every rule must be scoped so unmatched traffic falls through to proxy-out",
                rule.has("inboundTag") || rule.has("domain") || rule.has("ip"))
        }
        val hasPrivateDnsProbeBlock = (0 until rules.length()).map { rules.getJSONObject(it) }.any { rule ->
            rule.getString("outboundTag") == "block-out" &&
                rule.optString("port") == "853" &&
                rule.optJSONArray("ip")?.let { arr -> (0 until arr.length()).any { arr.getString(it) == BuiltInNetworkDefaults.VPN_DNS } } == true
        }
        assertTrue("Opportunistic Private DNS probes to VPN_DNS:853 must be blocked", hasPrivateDnsProbeBlock)
    }

    @Test
    fun dnsOutboundForwardsNonAddressQueriesAndRejectsLocalNonIpQueries() {
        val policy = EffectiveTrafficPolicy.resolve(StabilitySettings(), null)
        val dnsOut = BuiltInNetworkDefaults.supportingOutbounds(policy).first { it.getString("tag") == "dns-out" }
        val settings = dnsOut.getJSONObject("settings")
        val rules = settings.getJSONArray("rules")
        assertEquals("return", rules.getJSONObject(0).getString("action"))
        assertEquals("hijack", rules.getJSONObject(1).getString("action"))
        assertEquals("1,28", rules.getJSONObject(1).getString("qType"))
        assertEquals("return", rules.getJSONObject(2).getString("action"))
        assertEquals(3, rules.getJSONObject(2).getInt("rCode"))
        assertEquals("direct", rules.getJSONObject(rules.length() - 1).getString("action"))
        assertEquals("tcp", settings.getString("network"))
        assertEquals("proxy-out", dnsOut.getJSONObject("streamSettings")
            .getJSONObject("sockopt").getString("dialerProxy"))
    }

    @Test
    fun localDnsMatchesSingleLabelsAndSuffixesWithoutFallingBackToPublicResolvers() {
        val policy = EffectiveTrafficPolicy.resolve(StabilitySettings(), null)
        val dns = BuiltInNetworkDefaults.dns(policy)
        val servers = dns.getJSONArray("servers")
        val local = servers.getJSONObject(0)
        val domains = local.getJSONArray("domains")
        val rules = (0 until domains.length()).map(domains::getString)
        fun matchesLocal(name: String): Boolean {
            val host = name.removeSuffix(".")
            return rules.any { rule ->
                when {
                    rule.startsWith("regexp:") -> Regex(rule.removePrefix("regexp:")).matches(host)
                    rule.startsWith("domain:") -> {
                        val suffix = rule.removePrefix("domain:")
                        host == suffix || host.endsWith(".$suffix")
                    }
                    else -> error("Unexpected DNS rule: $rule")
                }
            }
        }

        listOf("printer", "nas.", "workstation.local", "router.lan", "host.home.arpa")
            .forEach { assertTrue(it, matchesLocal(it)) }
        listOf("public.example", "notlocal.example", "fakehome.arpa")
            .forEach { assertFalse(it, matchesLocal(it)) }
        assertEquals("localhost", local.getString("address"))
        assertTrue(local.getBoolean("skipFallback"))
        assertTrue(local.getBoolean("finalQuery"))
        val dnsOutbound = BuiltInNetworkDefaults.supportingOutbounds(policy).first { it.getString("tag") == "dns-out" }
        val nonAddressDomains = dnsOutbound.getJSONObject("settings").getJSONArray("rules")
            .getJSONObject(2).getJSONArray("domain")
        assertEquals(rules, (0 until nonAddressDomains.length()).map(nonAddressDomains::getString))

        assertEquals("https://1.1.1.1/dns-query", servers.getJSONObject(1).getString("address"))
        assertEquals("https://8.8.8.8/dns-query", servers.getJSONObject(2).getString("address"))
        val firstRoute = BuiltInNetworkDefaults.routing(policy).getJSONArray("rules").getJSONObject(0)
        assertEquals("proxy-out", firstRoute.getString("outboundTag"))
        assertEquals(listOf("connection-check", dns.getString("tag")),
            firstRoute.getJSONArray("inboundTag").let { tags -> (0 until tags.length()).map(tags::getString) })
    }

}
