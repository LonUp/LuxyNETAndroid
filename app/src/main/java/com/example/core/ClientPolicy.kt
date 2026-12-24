package com.example.core

import com.example.data.local.ServerProfileEntity
import com.example.data.model.AntiCensorshipPreset
import com.example.data.model.DnsPoolStrategy
import com.example.data.model.NodeFeatureOverrides
import com.example.data.model.StabilitySettings
import com.example.data.model.TriState
import java.util.Locale

/** The minimal client's allowlist, independent of any previously persisted experimental opt-in. */
object ClientPolicy {
    private val transports = setOf("TCP", "WS", "GRPC", "HTTPUPGRADE", "XHTTP")
    internal val xhttpModes = setOf("auto", "packet-up", "stream-up", "stream-one")
    private val realityTransports = setOf("TCP", "XHTTP", "GRPC")
    private val visionFlows = setOf("xtls-rprx-vision", "xtls-rprx-vision-udp443")
    private val securities = setOf("NONE", "TLS", "REALITY")
    private val defaultFeatures = NodeFeatureOverrides()
    private val vmessCiphers = setOf("auto", "aes-128-gcm", "chacha20-poly1305")
    private val shadowsocksCiphers = setOf(
        "aes-128-gcm", "aes-256-gcm", "chacha20-poly1305", "chacha20-ietf-poly1305",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305"
    )

    // Official Xray v26.11.9 accepts protocol encryption independently of TLS.
    // Never lowercase case-sensitive public-key material.
    private fun hasVlessEncryption(value: String): Boolean {
        if (value != value.trim()) return false
        val parts = value.split('.')
        if (parts.size < 4 || parts[0] != "mlkem768x25519plus" ||
            parts[1] !in setOf("native", "xorpub", "random") ||
            parts[2] !in setOf("0rtt", "1rtt")) return false
        var keys = 0
        for (part in parts.drop(3)) {
            // Upstream short segments are padding; native initialization validates them.
            if (part.length < 20) continue
            if (part.length % 4 == 1 || part.any {
                    it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it != '-' && it != '_'
                }) return false
            if (Base64Compat.decode(part).size !in setOf(32, 1184)) return false
            keys++
        }
        return keys > 0 && parts.last().length >= 20
    }

    internal fun canonicalVlessEncryption(value: String): String {
        return if (value.isBlank() || value.trim().equals("none", ignoreCase = true)) "none" else value
    }

    fun isSupported(profile: ServerProfileEntity): Boolean = rejectionReason(profile) == null

    fun rejectionReason(profile: ServerProfileEntity): ProxyRejectionReason? {
        val protocol = profile.protocol.trim().uppercase(Locale.ROOT)
        val transport = when (val value = profile.transport.trim().uppercase(Locale.ROOT)) {
            "RAW" -> "TCP"
            "SPLITHTTP" -> "XHTTP"
            "WEBSOCKET" -> "WS"
            else -> value
        }
        val security = profile.security.trim().uppercase(Locale.ROOT)
        if (profile.address.isBlank()) return ProxyRejectionReason.MISSING_HOST
        if (profile.address.any { it.isWhitespace() || it.isISOControl() || it == '/' || it == '@' }) {
            return ProxyRejectionReason.INVALID_HOST
        }
        if (profile.port !in 1..65535) return ProxyRejectionReason.INVALID_PORT
        if (protocol != "SOCKS" && profile.uuidOrPassword.isBlank()) return ProxyRejectionReason.MISSING_CREDENTIAL
        if (profile.isLocked && profile.vaultExpiresAtMs?.let { it <= System.currentTimeMillis() } == true) {
            return ProxyRejectionReason.PROFILE_EXPIRED
        }
        if (transport !in transports) return ProxyRejectionReason.UNSUPPORTED_TRANSPORT
        if (security !in securities) return ProxyRejectionReason.UNSUPPORTED_SECURITY
        if (profile.allowInsecure) return ProxyRejectionReason.TLS_VERIFICATION_DISABLED
        if (profile.fingerprint.trim().equals("unsafe", ignoreCase = true)) {
            return ProxyRejectionReason.UNSUPPORTED_FINGERPRINT
        }
        if (profile.finalMask.isNotBlank() && !profile.finalMask.equals("none", ignoreCase = true)) {
            return ProxyRejectionReason.UNSUPPORTED_FINAL_MASK
        }
        if (profile.echConfigList.isNotBlank() ||
            (profile.echForceQuery.isNotBlank() && !profile.echForceQuery.equals("none", ignoreCase = true))
        ) return ProxyRejectionReason.UNSUPPORTED_ECH
        if (profile.mldsa65Verify.isNotBlank()) return ProxyRejectionReason.UNSUPPORTED_REALITY_PQV

        val features = if (profile.featureOverrides.isBlank()) defaultFeatures
            else NodeFeatureOverrides.decode(profile.featureOverrides)
        if (features.fragment == TriState.ON || features.realityFragment == TriState.ON ||
            features.ech == TriState.ON || features.failClosedEch == TriState.ON ||
            features.noise == TriState.ON || features.tlsPadding == TriState.ON ||
            features.allowUnencryptedVless == TriState.ON || features.mixedCaseSni == TriState.ON
        ) return ProxyRejectionReason.UNSUPPORTED_PROFILE_OPTION
        if (features.packetEncoding.isNotBlank() && features.packetEncoding != "xudp") {
            return ProxyRejectionReason.UNSUPPORTED_PACKET_ENCODING
        }
        if (features.xhttpMode.isNotBlank() && (transport != "XHTTP" || features.xhttpMode !in xhttpModes)) {
            return ProxyRejectionReason.UNSUPPORTED_XHTTP_MODE
        }
        if (features.grpcMultiMode && transport != "GRPC") return ProxyRejectionReason.UNSUPPORTED_GRPC_MODE
        if (security == "REALITY") {
            if (protocol != "VLESS" || transport !in realityTransports) {
                return ProxyRejectionReason.UNSUPPORTED_REALITY_TRANSPORT
            }
            if (profile.publicKey.isBlank()) return ProxyRejectionReason.MISSING_REALITY_KEY
        } else if (features.spiderX.isNotBlank()) {
            return ProxyRejectionReason.REALITY_OPTION_REQUIRES_REALITY
        }
        if (features.spiderX.isNotBlank() &&
            (!features.spiderX.startsWith('/') || features.spiderX.any { it.isISOControl() })
        ) return ProxyRejectionReason.INVALID_REALITY_SPIDER_PATH

        if (profile.flow.isNotBlank()) {
            if (protocol != "VLESS" || profile.flow !in visionFlows) return ProxyRejectionReason.UNSUPPORTED_FLOW
            if (transport != "TCP") return ProxyRejectionReason.VISION_REQUIRES_RAW
        }
        return when (protocol) {
            "VLESS" -> {
                val value = canonicalVlessEncryption(profile.encryption)
                when {
                    value == "none" && security == "NONE" -> ProxyRejectionReason.UNENCRYPTED_VLESS
                    value != "none" && !hasVlessEncryption(value) -> ProxyRejectionReason.UNSUPPORTED_ENCRYPTION
                    else -> null
                }
            }
            "VMESS" -> ProxyRejectionReason.UNSUPPORTED_ENCRYPTION.takeUnless {
                profile.encryption.trim().lowercase(Locale.ROOT).ifBlank { "auto" } in vmessCiphers
            }
            "TROJAN" -> ProxyRejectionReason.UNSUPPORTED_SECURITY.takeUnless { security == "TLS" }
            "SHADOWSOCKS" -> ProxyRejectionReason.UNSUPPORTED_ENCRYPTION.takeUnless {
                profile.encryption.trim().lowercase(Locale.ROOT) in shadowsocksCiphers
            }
            // SOCKS follows the imported proxy semantics; it does not claim to encrypt payloads.
            "SOCKS" -> ProxyRejectionReason.UNSUPPORTED_TRANSPORT.takeUnless { transport == "TCP" }
            else -> ProxyRejectionReason.UNSUPPORTED_PROTOCOL
        }
    }

    /** A runtime projection only: stored profiles, subscriptions and former settings remain intact. */
    fun settings(current: StabilitySettings): StabilitySettings = StabilitySettings(
        activeProfileId = current.activeProfileId,
        selectedCountryCode = ServerCountryResolver.normalizeCode(current.selectedCountryCode),
        selectedProfileId = current.selectedProfileId,
        theme = current.theme,
        language = current.language,
        directRoutingMode = current.directRoutingMode,
        bypassLan = current.bypassLan,
        blockAds = current.blockAds,
        excludedAppPackages = current.excludedAppPackages,
        subscriptionUserAgent = current.subscriptionUserAgent,
        subscriptionTopNLimit = current.subscriptionTopNLimit,
        manualConfigsEnabledForConnection = current.manualConfigsEnabledForConnection,
        dismissedCleanupKeys = current.dismissedCleanupKeys,
        autoConnectOnLaunch = false,
        autoReconnect = false,
        smartFailover = false,
        probeIntervalSec = 0,
        muxEnabled = false,
        tcpFastOpen = false,
        antiCensorshipPreset = AntiCensorshipPreset.DIRECT_LOW_LATENCY,
        utlsFingerprint = "chrome",
        happyEyeballsEnabled = false,
        echForceQuery = "none",
        awgJc = 0,
        awgJmin = 0,
        awgJmax = 0,
        warpNoisePreset = "off",
        dnsPoolStrategy = DnsPoolStrategy.SEQUENTIAL_FALLBACK,
        dnsIntegrityFilterEnabled = false,
        dnsTcpEnabled = false,
        dnsDotEnabled = false,
        dnsUdpEnabled = false,
        adaptiveFallbackEnabled = false,
        experimentalModeEnabled = false
    )
}
