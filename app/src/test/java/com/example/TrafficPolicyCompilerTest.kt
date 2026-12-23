package com.example

import com.example.core.DirectRoutingMode
import com.example.core.EffectiveTrafficPolicy
import com.example.data.local.ServerProfileEntity
import com.example.data.model.StabilitySettings
import com.example.xraycore.BuiltInRegion
import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class TrafficPolicyCompilerTest(
    private val mode: DirectRoutingMode,
    private val bypassLan: Boolean,
    private val blockAds: Boolean
) {
    @Test
    fun routingAndDnsHonorPolicyWhileVerificationAndMandatoryDropsKeepPriority() {
        val settings = StabilitySettings(directRoutingMode = mode, bypassLan = bypassLan, blockAds = blockAds)
        val config = compileTestTunnelConfig(fixture, settings, deviceCountry = "de")
        val outbounds = config.getJSONArray("outbounds").objects()
        assertEquals(listOf("proxy-out", "direct-out", "block-out", "dns-out"), outbounds.map { it.getString("tag") })
        val router = config.getJSONObject("routing")
        assertEquals("AsIs", router.getString("domainStrategy"))
        val routes = router.getJSONArray("rules").objects()
        fun tags(route: JSONObject) = route.optJSONArray("inboundTag").strings()
        fun outbound(route: JSONObject) = route.getString("outboundTag")
        assertEquals(listOf("connection-check", "dns-proxy"), tags(routes[0]))
        assertEquals("proxy-out", outbound(routes[0]))
        assertEquals(listOf("tun-in"), tags(routes[1]))
        assertEquals("853", routes[1].getString("port"))
        assertEquals("tcp", routes[1].getString("network"))
        assertEquals(listOf("10.89.0.2"), routes[1].getJSONArray("ip").strings())
        assertEquals("block-out", outbound(routes[1]))
        assertEquals(listOf("0.0.0.0/8", "224.0.0.0/4", "240.0.0.0/4", "::/128", "ff00::/8"),
            routes[2].getJSONArray("ip").strings())
        assertEquals("block-out", outbound(routes[2]))
        assertEquals("dns-out", outbound(routes[3]))
        assertEquals(listOf("tun-in"), tags(routes[3]))
        assertEquals("53", routes[3].getString("port"))
        assertEquals("tcp,udp", routes[3].getString("network"))

        val loopbackIndex = if (blockAds) 5 else 4
        if (blockAds) {
            assertEquals(listOf(ADS), routes[4].getJSONArray("domain").strings())
            assertEquals("block-out", outbound(routes[4]))
        } else {
            assertFalse(routes.any { ADS in it.optJSONArray("domain").strings() })
        }
        assertEquals("direct-out", outbound(routes[loopbackIndex]))
        assertEquals(listOf("127.0.0.0/8", "::1/128"), routes[loopbackIndex].getJSONArray("ip").strings())
        val privateRoute = routes[loopbackIndex + 1]
        assertEquals(if (bypassLan) "direct-out" else "proxy-out", outbound(privateRoute))
        assertEquals(listOf("geoip:private", "100.64.0.0/10"), privateRoute.getJSONArray("ip").strings())

        val expectedCountry = when (mode) {
            DirectRoutingMode.AUTOMATIC -> "de"
            DirectRoutingMode.IRAN_DIRECT -> "ir"
            DirectRoutingMode.PROXY_ALL -> null
        }
        val domesticDomains = BuiltInRegion.directDomains(expectedCountry)
        val remaining = routes.drop(loopbackIndex + 2)
        assertTrue(remaining.all { outbound(it) == "direct-out" })
        assertEquals(listOfNotNull(expectedCountry?.let { "geoip:$it" }),
            remaining.flatMap { it.optJSONArray("ip").strings() })
        assertEquals((if (bypassLan) LOCAL_DOMAINS else emptyList()) + domesticDomains,
            remaining.flatMap { it.optJSONArray("domain").strings() })
        assertEquals((if (bypassLan || domesticDomains.isNotEmpty()) 1 else 0) +
            (if (expectedCountry != null) 1 else 0), remaining.size)

        val dns = config.getJSONObject("dns")
        assertEquals("UseIP", dns.getString("queryStrategy"))
        assertEquals("dns-proxy", dns.getString("tag"))
        val servers = dns.getJSONArray("servers").objects()
        val localResolvers = servers.filter { it.getString("address") == "localhost" }
        assertEquals(listOf(LOCAL_DOMAINS).filter { bypassLan } + listOf(domesticDomains).filter { it.isNotEmpty() },
            localResolvers.map { it.getJSONArray("domains").strings() })
        assertTrue(localResolvers.all { it.getBoolean("skipFallback") })
        if (bypassLan) {
            assertTrue(localResolvers.first().getBoolean("finalQuery"))
            assertFalse(dns.has("hosts"))
        } else {
            assertEquals(listOf("127.0.0.1", "::1"), dns.getJSONObject("hosts").getJSONArray("domain:localhost").strings())
        }
        assertEquals(listOf("https://1.1.1.1/dns-query", "https://8.8.8.8/dns-query"),
            servers.takeLast(2).map { it.getString("address") })

        val dnsOut = outbounds.last()
        assertEquals("proxy-out", dnsOut.getJSONObject("streamSettings").getJSONObject("sockopt").getString("dialerProxy"))
        val answers = dnsOut.getJSONObject("settings").getJSONArray("rules").objects()
        assertEquals("direct", answers.last().getString("action"))
        val regularAnswers = if (blockAds) {
            assertEquals(listOf(ADS), answers.first().getJSONArray("domain").strings())
            assertEquals("return", answers.first().getString("action"))
            assertEquals(3, answers.first().getInt("rCode"))
            answers.drop(1)
        } else {
            assertFalse(answers.any { ADS in it.optJSONArray("domain").strings() })
            answers
        }
        val localAnswer = regularAnswers.single { it.optJSONArray("domain").strings() == LOCAL_DOMAINS }
        assertEquals(3, localAnswer.getInt("rCode"))
        assertEquals("return", localAnswer.getString("action"))
        val addressAnswer = regularAnswers.single { it.optString("qType") == "1,28" && !it.has("domain") }
        assertEquals("hijack", addressAnswer.getString("action"))
        assertEquals(bypassLan, regularAnswers.indexOf(addressAnswer) < regularAnswers.indexOf(localAnswer))
        if (!bypassLan) {
            assertEquals("hijack", regularAnswers.first().getString("action"))
            assertEquals("1,28", regularAnswers.first().getString("qType"))
            assertEquals(listOf("domain:localhost"), regularAnswers.first().getJSONArray("domain").strings())
        }
    }

    companion object {
        private const val ADS = "geosite:category-ads-all"
        private val LOCAL_DOMAINS = listOf(
            "regexp:^[^.]+$", "domain:localhost", "domain:localdomain", "domain:local", "domain:lan", "domain:home.arpa"
        )
        private val fixture = ServerProfileEntity(protocol = "SOCKS", security = "NONE", address = "proxy.example.test", port = 1080)

        private fun JSONArray?.strings(): List<String> = this?.let { List(it.length(), it::getString) }.orEmpty()
        private fun JSONArray.objects(): List<JSONObject> = List(length(), ::getJSONObject)

        @JvmStatic
        @Parameterized.Parameters(name = "{0}, LAN={1}, ads={2}")
        fun combinations(): List<Array<Any>> = DirectRoutingMode.entries.flatMap { mode ->
            listOf(false, true).flatMap { lan ->
                listOf(false, true).map { ads -> arrayOf<Any>(mode, lan, ads) }
            }
        }
    }
}

class EffectiveTrafficPolicyTest {
    @Test
    fun iranIpv4OnlyDnsFollowsTheDeviceEvenWhenIranDirectIsOverridden() {
        for (mode in DirectRoutingMode.entries) {
            val settings = StabilitySettings(directRoutingMode = mode)
            for (region in listOf("ir", "de", null)) {
                val resolved = EffectiveTrafficPolicy.resolve(settings, region)
                assertEquals(region == "ir", resolved.ipv4OnlyDns)
                val node = ServerProfileEntity(protocol = "SOCKS", security = "NONE", address = "proxy.example.test", port = 1080)
                val dns = compileTestTunnelConfig(node, settings, deviceCountry = region).getJSONObject("dns")
                assertEquals(if (region == "ir") "UseIPv4" else "UseIP", dns.getString("queryStrategy"))
            }
        }
        assertNull(EffectiveTrafficPolicy.resolve(StabilitySettings(), "unknown").directCountry)
    }

    @Test
    fun allEmittableGeoIpCountriesAndTheAdCategoryExistInThePinnedAssets() {
        val relative = "src/main/assets/geodata-sources.json"
        val asset = File(relative).takeIf { it.isFile } ?: File("app/$relative")
        val generated = JSONObject(asset.readText()).getJSONObject("generated")
        val countries = generated.getJSONObject("countries")
        val supportedCountries = ('a'..'z').flatMap { first -> ('a'..'z').map { second -> "$first$second" } }
            .mapNotNull(BuiltInRegion::bundledCountry)
            .map { it.uppercase(Locale.ROOT) }
            .toSet()
        assertEquals(countries.keys().asSequence().toSet() - "PRIVATE", supportedCountries)
        for (tag in listOf("IR", "PRIVATE")) {
            assertTrue(countries.getJSONObject(tag).getInt("ipv4_cidrs") > 0)
            assertTrue(countries.getJSONObject(tag).getInt("ipv6_cidrs") > 0)
        }
        assertEquals("CATEGORY-ADS-ALL", generated.getJSONArray("geosite_categories").getString(0))
    }
}
