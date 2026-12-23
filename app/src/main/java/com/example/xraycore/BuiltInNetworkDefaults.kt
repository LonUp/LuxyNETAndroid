package com.example.xraycore

import com.example.core.EffectiveTrafficPolicy
import org.json.JSONArray
import org.json.JSONObject

/** Xray representation of the attempt's traffic policy and mandatory routes. */
internal object BuiltInNetworkDefaults {
    const val VPN_DNS = "10.89.0.2"
    private const val ADS = "geosite:category-ads-all"
    private const val LOOPBACK_DOMAIN = "domain:localhost"
    private val loopbackIps = listOf("127.0.0.0/8", "::1/128")
    private val privateIps = listOf("geoip:private", "100.64.0.0/10")
    private val localDomains = listOf(
        // Xray's DNS matcher strips the trailing root dot before applying regexp rules.
        "regexp:^[^.]+$", LOOPBACK_DOMAIN, "domain:localdomain", "domain:local",
        "domain:lan", "domain:home.arpa"
    )

    fun dns(policy: EffectiveTrafficPolicy): JSONObject {
        val directDomains = policy.domesticDomains
        // Iran's IPv6 transit is intermittently withdrawn; AAAA answers only add failed
        // connection attempts. This depends on the device region, not the routing selection.
        val strategy = if (policy.ipv4OnlyDns) "UseIPv4" else "UseIP"
        val servers = JSONArray()
        if (policy.bypassLan) {
            // Local/dotless names must never fall back to public DoH if the system resolver fails.
            servers.put(JSONObject().put("address", "localhost")
                .put("domains", JSONArray(localDomains))
                .put("skipFallback", true)
                .put("finalQuery", true))
        }
        if (directDomains.isNotEmpty()) {
            servers.put(JSONObject().put("address", "localhost")
                .put("domains", JSONArray(directDomains))
                .put("skipFallback", true))
        }
        // IP-literal DoH endpoints avoid a bootstrap DNS lookup outside the tunnel.
        servers
            .put(JSONObject().put("address", "https://1.1.1.1/dns-query").put("timeoutMs", 3000))
            .put(JSONObject().put("address", "https://8.8.8.8/dns-query").put("timeoutMs", 3000))
        return JSONObject()
            .put("tag", "dns-proxy")
            .put("queryStrategy", strategy)
            .put("disableCache", false)
            .put("serveStale", true)
            .put("serveExpiredTTL", 60)
            // Sequential fallback avoids duplicating every query on mobile networks.
            .put("enableParallelQuery", false)
            .put("servers", servers)
            .apply {
                if (!policy.bypassLan) {
                    put("hosts", JSONObject().put(LOOPBACK_DOMAIN, JSONArray(listOf("127.0.0.1", "::1"))))
                }
            }
    }

    fun sniffing(): JSONObject = JSONObject().put("enabled", true)
        .put("destOverride", JSONArray(listOf("http", "tls")))
        // Inspect only for routing: never replace an application's actual destination.
        .put("routeOnly", true)

    fun supportingOutbounds(policy: EffectiveTrafficPolicy): List<JSONObject> = listOf(
        JSONObject().put("tag", "direct-out").put("protocol", "freedom")
            .put("settings", JSONObject()),
        JSONObject().put("tag", "block-out").put("protocol", "blackhole")
            .put("settings", JSONObject()),
        JSONObject().put("tag", "dns-out").put("protocol", "dns")
            // Non-address records (including HTTPS/SVCB) remain usable, via the proxy.
            .put("settings", JSONObject().put("network", "tcp").put("address", "1.1.1.1").put("port", 53)
                .put("rules", dnsRules(policy)))
            .put("streamSettings", JSONObject().put("sockopt", JSONObject().put("dialerProxy", "proxy-out")))
    )

    private fun dnsRules(policy: EffectiveTrafficPolicy): JSONArray {
        val rules = JSONArray()
        if (policy.blockAds) rules.put(nxdomain(listOf(ADS)))
        val addressQuery = JSONObject().put("qType", "1,28").put("action", "hijack")
        if (policy.bypassLan) {
            rules.put(addressQuery).put(nxdomain(localDomains))
        } else {
            // Keep localhost usable via the static hosts above; never send other LAN names
            // to either the Android resolver or a public/proxy resolver with LAN bypass off.
            rules.put(JSONObject().put("domain", JSONArray(listOf(LOOPBACK_DOMAIN)))
                .put("qType", "1,28").put("action", "hijack"))
            rules.put(nxdomain(localDomains)).put(addressQuery)
        }
        return rules.put(JSONObject().put("action", "direct"))
    }

    fun routing(policy: EffectiveTrafficPolicy): JSONObject {
        val rules = JSONArray()
            // Never let a DIRECT rule satisfy the successful-tunnel check or leak public DNS.
            .put(rule("proxy-out").put("inboundTag", JSONArray(listOf("connection-check", "dns-proxy"))))
            // Drop Android's opportunistic Private DNS probe to the VPN DNS IP so netd falls back to port 53.
            .put(rule("block-out").put("inboundTag", JSONArray(listOf("tun-in")))
                .put("network", "tcp").put("port", "853").put("ip", JSONArray(listOf(VPN_DNS))))
            .put(rule("block-out").put("ip", JSONArray(listOf(
                "0.0.0.0/8", "224.0.0.0/4", "240.0.0.0/4", "::/128", "ff00::/8"
            ))))
            .put(rule("dns-out").put("inboundTag", JSONArray(listOf("tun-in")))
                .put("network", "tcp,udp").put("port", "53"))
        if (policy.blockAds) rules.put(rule("block-out").put("domain", JSONArray(listOf(ADS))))
        rules.put(rule("direct-out").put("ip", JSONArray(loopbackIps)))
        // Match private destinations before a sniffed domestic hostname can send them DIRECT.
        rules.put(rule(if (policy.bypassLan) "direct-out" else "proxy-out").put("ip", JSONArray(privateIps)))
        val domains = (if (policy.bypassLan) localDomains else emptyList()) + policy.domesticDomains
        if (domains.isNotEmpty()) rules.put(rule("direct-out").put("domain", JSONArray(domains)))
        policy.directCountry?.let { country ->
            rules.put(rule("direct-out").put("ip", JSONArray(listOf("geoip:$country"))))
        }
        // TUN packets already carry destination IPs (routeOnly sniffing preserves ob.Target),
        // so AsIs matches geoip rules in Pass 1 without triggering redundant Pass 2 DoH lookups.
        // Xray's first outbound (proxy-out) remains the unmatched-traffic default.
        return JSONObject().put("domainStrategy", "AsIs").put("rules", rules)
    }

    private fun nxdomain(domains: List<String>): JSONObject =
        JSONObject().put("domain", JSONArray(domains)).put("action", "return").put("rCode", 3)

    private fun rule(outbound: String): JSONObject = JSONObject().put("type", "field").put("outboundTag", outbound)
}
