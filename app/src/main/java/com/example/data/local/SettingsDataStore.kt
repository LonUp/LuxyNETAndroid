package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.DirectRoutingMode
import com.example.core.ServerCountryResolver
import com.example.data.model.AntiCensorshipPreset
import com.example.data.model.DnsPoolStrategy
import com.example.data.model.StabilitySettings
import com.example.data.model.ThemeCodec
import com.example.data.model.ThemeConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

// A missing file is a fresh install. A corrupt file must not widen the connection target.
private val Context.luxyDataStore: DataStore<Preferences> by preferencesDataStore(name = "luxyvpn_settings")

internal class SettingsUnavailableException(cause: Throwable? = null) :
    IOException("Could not read settings", cause)

class SettingsDataStore internal constructor(private val dataStore: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.luxyDataStore)

    private object Keys {
        val ACTIVE_PROFILE_ID = stringPreferencesKey("active_profile_id")
        val SELECTED_COUNTRY_CODE = stringPreferencesKey("selected_country_code")
        val SELECTED_PROFILE_ID = stringPreferencesKey("selected_profile_id")
        val THEME_CONFIG = stringPreferencesKey("theme_config")
        val LANGUAGE = stringPreferencesKey("language")
        val DIRECT_ROUTING_MODE = stringPreferencesKey("direct_routing_mode")
        val BYPASS_LAN = booleanPreferencesKey("bypass_lan")
        val BLOCK_ADS = booleanPreferencesKey("block_ads")
        val EXCLUDED_APP_PACKAGES = stringSetPreferencesKey("excluded_app_packages")
        val AUTO_CONNECT_ON_LAUNCH = booleanPreferencesKey("auto_connect_on_launch")
        val AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
        val SMART_FAILOVER = booleanPreferencesKey("smart_failover")
        val PROBE_INTERVAL_SEC = intPreferencesKey("probe_interval_sec")
        val MUX_ENABLED = booleanPreferencesKey("mux_enabled")
        val MUX_CONCURRENCY = intPreferencesKey("mux_concurrency")
        val TLS_FRAGMENT_ENABLED = booleanPreferencesKey("tls_fragment_enabled")
        val TCP_FAST_OPEN = booleanPreferencesKey("tcp_fast_open")
        val PRIMARY_DNS = stringPreferencesKey("primary_dns")
        val FALLBACK_DNS = stringPreferencesKey("fallback_dns")
        val DOH_ENABLED = booleanPreferencesKey("doh_enabled")
        val MTU = intPreferencesKey("mtu")
        val ANTI_CENSORSHIP_PRESET = stringPreferencesKey("anti_censorship_preset")
        val FRAGMENT_PACKETS = stringPreferencesKey("fragment_packets")
        val FRAGMENT_LENGTH = stringPreferencesKey("fragment_length")
        val FRAGMENT_INTERVAL = stringPreferencesKey("fragment_interval")
        val FRAGMENT_HOST = stringPreferencesKey("fragment_host")
        val FRAGMENT_MAX_SPLIT = stringPreferencesKey("fragment_max_split")
        val NOISE_ENABLED = booleanPreferencesKey("noise_enabled")
        val NOISE_TYPE = stringPreferencesKey("noise_type")
        val NOISE_PACKET_SIZE = stringPreferencesKey("noise_packet_size")
        val NOISE_DELAY_MS = stringPreferencesKey("noise_delay_ms")
        val NOISE_APPLY_TO = stringPreferencesKey("noise_apply_to")
        val UTLS_FINGERPRINT = stringPreferencesKey("utls_fingerprint")
        val XHTTP_MODE = stringPreferencesKey("xhttp_mode")
        val XHTTP_PADDING_BYTES = stringPreferencesKey("xhttp_padding_bytes")
        val DOH_SERVER_URL = stringPreferencesKey("doh_server_url")
        val CIPHER_SUITES = stringPreferencesKey("cipher_suites")
        val FINAL_MASK_TYPE = stringPreferencesKey("final_mask_type")
        val ECH_ENABLED = booleanPreferencesKey("ech_enabled")
        val ECH_CONFIG_LIST = stringPreferencesKey("ech_config_list")
        val ECH_FORCE_QUERY = stringPreferencesKey("ech_force_query")
        val HAPPY_EYEBALLS_ENABLED = booleanPreferencesKey("happy_eyeballs_enabled")
        val HAPPY_EYEBALLS_DELAY_MS = intPreferencesKey("happy_eyeballs_delay_ms")
        val ALLOW_UNENCRYPTED_VLESS = booleanPreferencesKey("allow_unencrypted_vless")
        val SUBSCRIPTION_TOP_N = intPreferencesKey("subscription_top_n")
        val WARP_ENDPOINT = stringPreferencesKey("warp_endpoint")
        val WARP_PRIVATE_KEY = stringPreferencesKey("warp_private_key")
        val WARP_PUBLIC_KEY = stringPreferencesKey("warp_public_key")
        val WARP_RESERVED = stringPreferencesKey("warp_reserved")
        val WARP_LOCAL_ADDRESS = stringPreferencesKey("warp_local_address")
        val AWG_JC = intPreferencesKey("awg_jc")
        val AWG_JMIN = intPreferencesKey("awg_jmin")
        val AWG_JMAX = intPreferencesKey("awg_jmax")
        val AWG_S1 = intPreferencesKey("awg_s1")
        val AWG_S2 = intPreferencesKey("awg_s2")
        val AWG_H1 = intPreferencesKey("awg_h1")
        val AWG_H2 = intPreferencesKey("awg_h2")
        val AWG_H3 = intPreferencesKey("awg_h3")
        val AWG_H4 = intPreferencesKey("awg_h4")
        val WARP_NOISE_PRESET = stringPreferencesKey("warp_noise_preset")
        val MIXED_CASE_SNI = booleanPreferencesKey("mixed_case_sni")
        val TLS_PADDING_ENABLED = booleanPreferencesKey("tls_padding_enabled")
        val REALITY_FRAGMENT_ENABLED = booleanPreferencesKey("reality_fragment_enabled")
        val FINAL_MASK_FAMILY = stringPreferencesKey("final_mask_family")
        val TCP_HANDSHAKE_TIMEOUT_MS = intPreferencesKey("tcp_handshake_timeout_ms")
        val TLS_HANDSHAKE_TIMEOUT_MS = intPreferencesKey("tls_handshake_timeout_ms")
        val DNS_POOL_STRATEGY = stringPreferencesKey("dns_pool_strategy")
        val DNS_INTEGRITY_FILTER = booleanPreferencesKey("dns_integrity_filter")
        val DNS_DOT_SERVER = stringPreferencesKey("dns_dot_server")
        val DNS_TCP_ENABLED = booleanPreferencesKey("dns_tcp_enabled")
        val DNS_DOT_ENABLED = booleanPreferencesKey("dns_dot_enabled")
        val DNS_UDP_ENABLED = booleanPreferencesKey("dns_udp_enabled")
        val FLAG_SECURE_ENABLED = booleanPreferencesKey("flag_secure_enabled")
        val EXCLUDE_FROM_RECENTS = booleanPreferencesKey("exclude_from_recents")
        val APP_LOCK_ENABLED = booleanPreferencesKey("app_lock_enabled")
        val SUBSCRIPTION_USER_AGENT = stringPreferencesKey("subscription_user_agent")
        val ADAPTIVE_FALLBACK_ENABLED = booleanPreferencesKey("adaptive_fallback_enabled")
        val FAIL_CLOSED_ECH = booleanPreferencesKey("fail_closed_ech")
        val STALL_THRESHOLD_SEC = intPreferencesKey("stall_threshold_sec")
        val EXPERIMENTAL_MODE_ENABLED = booleanPreferencesKey("experimental_mode_enabled")
        val MANUAL_CONFIGS_ENABLED_FOR_CONNECTION = booleanPreferencesKey("manual_configs_enabled_for_connection")
        val DISMISSED_CLEANUP_KEYS = stringSetPreferencesKey("dismissed_cleanup_keys")
    }

    val settingsFlow: Flow<StabilitySettings> = dataStore.data.map(::decode).catch { failure ->
        throw if (failure is SettingsUnavailableException) failure else SettingsUnavailableException(failure)
    }

    private fun decode(prefs: Preferences): StabilitySettings {
        val def = StabilitySettings()
        val selectedProfile = prefs[Keys.SELECTED_PROFILE_ID]
        val selectedCountry = prefs[Keys.SELECTED_COUNTRY_CODE]?.let {
            ServerCountryResolver.normalizeCode(it) ?: throw SettingsUnavailableException()
        }
        if (selectedProfile?.isBlank() == true || (selectedProfile != null && selectedCountry != null)) {
            throw SettingsUnavailableException()
        }
        val directMode = prefs[Keys.DIRECT_ROUTING_MODE]?.let { stored ->
            DirectRoutingMode.entries.firstOrNull { it.name == stored } ?: throw SettingsUnavailableException()
        } ?: def.directRoutingMode
        return StabilitySettings(
            activeProfileId = prefs[Keys.ACTIVE_PROFILE_ID],
            selectedCountryCode = selectedCountry,
            selectedProfileId = selectedProfile,
            theme = ThemeCodec.decode(prefs[Keys.THEME_CONFIG]) ?: ThemeConfig(),
            language = prefs[Keys.LANGUAGE] ?: def.language,
            directRoutingMode = directMode,
            bypassLan = prefs[Keys.BYPASS_LAN] ?: def.bypassLan,
            blockAds = prefs[Keys.BLOCK_ADS] ?: def.blockAds,
            excludedAppPackages = prefs[Keys.EXCLUDED_APP_PACKAGES] ?: def.excludedAppPackages,
            autoConnectOnLaunch = prefs[Keys.AUTO_CONNECT_ON_LAUNCH] ?: def.autoConnectOnLaunch,
            autoReconnect = prefs[Keys.AUTO_RECONNECT] ?: def.autoReconnect,
            smartFailover = prefs[Keys.SMART_FAILOVER] ?: def.smartFailover,
            probeIntervalSec = prefs[Keys.PROBE_INTERVAL_SEC] ?: def.probeIntervalSec,
            muxEnabled = prefs[Keys.MUX_ENABLED] ?: def.muxEnabled,
            muxConcurrency = prefs[Keys.MUX_CONCURRENCY] ?: def.muxConcurrency,
            tlsFragmentEnabled = prefs[Keys.TLS_FRAGMENT_ENABLED] ?: def.tlsFragmentEnabled,
            tcpFastOpen = prefs[Keys.TCP_FAST_OPEN] ?: def.tcpFastOpen,
            primaryDns = prefs[Keys.PRIMARY_DNS] ?: def.primaryDns,
            fallbackDns = prefs[Keys.FALLBACK_DNS] ?: def.fallbackDns,
            dohEnabled = prefs[Keys.DOH_ENABLED] ?: def.dohEnabled,
            mtu = prefs[Keys.MTU] ?: def.mtu,
            antiCensorshipPreset = AntiCensorshipPreset.parse(prefs[Keys.ANTI_CENSORSHIP_PRESET]),
            fragmentPackets = prefs[Keys.FRAGMENT_PACKETS] ?: def.fragmentPackets,
            fragmentLength = prefs[Keys.FRAGMENT_LENGTH] ?: def.fragmentLength,
            fragmentInterval = prefs[Keys.FRAGMENT_INTERVAL] ?: def.fragmentInterval,
            fragmentHost = prefs[Keys.FRAGMENT_HOST] ?: def.fragmentHost,
            fragmentMaxSplit = prefs[Keys.FRAGMENT_MAX_SPLIT] ?: def.fragmentMaxSplit,
            noiseEnabled = prefs[Keys.NOISE_ENABLED] ?: def.noiseEnabled,
            noiseType = prefs[Keys.NOISE_TYPE] ?: def.noiseType,
            noisePacketSize = prefs[Keys.NOISE_PACKET_SIZE] ?: def.noisePacketSize,
            noiseDelayMs = prefs[Keys.NOISE_DELAY_MS] ?: def.noiseDelayMs,
            noiseApplyTo = prefs[Keys.NOISE_APPLY_TO] ?: def.noiseApplyTo,
            utlsFingerprint = prefs[Keys.UTLS_FINGERPRINT] ?: def.utlsFingerprint,
            xhttpMode = prefs[Keys.XHTTP_MODE] ?: def.xhttpMode,
            xhttpPaddingBytes = prefs[Keys.XHTTP_PADDING_BYTES] ?: def.xhttpPaddingBytes,
            dohServerUrl = prefs[Keys.DOH_SERVER_URL] ?: def.dohServerUrl,
            cipherSuites = prefs[Keys.CIPHER_SUITES] ?: def.cipherSuites,
            finalMaskType = prefs[Keys.FINAL_MASK_TYPE] ?: def.finalMaskType,
            echEnabled = prefs[Keys.ECH_ENABLED] ?: def.echEnabled,
            echConfigList = prefs[Keys.ECH_CONFIG_LIST] ?: def.echConfigList,
            echForceQuery = prefs[Keys.ECH_FORCE_QUERY] ?: def.echForceQuery,
            happyEyeballsEnabled = prefs[Keys.HAPPY_EYEBALLS_ENABLED] ?: def.happyEyeballsEnabled,
            happyEyeballsTryDelayMs = prefs[Keys.HAPPY_EYEBALLS_DELAY_MS] ?: def.happyEyeballsTryDelayMs,
            allowUnencryptedVless = prefs[Keys.ALLOW_UNENCRYPTED_VLESS] ?: def.allowUnencryptedVless,
            subscriptionTopNLimit = prefs[Keys.SUBSCRIPTION_TOP_N] ?: def.subscriptionTopNLimit,
            warpEndpoint = prefs[Keys.WARP_ENDPOINT] ?: def.warpEndpoint,
            warpPrivateKey = prefs[Keys.WARP_PRIVATE_KEY] ?: def.warpPrivateKey,
            warpPublicKey = prefs[Keys.WARP_PUBLIC_KEY] ?: def.warpPublicKey,
            warpReserved = prefs[Keys.WARP_RESERVED] ?: def.warpReserved,
            warpLocalAddress = prefs[Keys.WARP_LOCAL_ADDRESS] ?: def.warpLocalAddress,
            awgJc = prefs[Keys.AWG_JC] ?: def.awgJc,
            awgJmin = prefs[Keys.AWG_JMIN] ?: def.awgJmin,
            awgJmax = prefs[Keys.AWG_JMAX] ?: def.awgJmax,
            awgS1 = prefs[Keys.AWG_S1] ?: def.awgS1,
            awgS2 = prefs[Keys.AWG_S2] ?: def.awgS2,
            awgH1 = prefs[Keys.AWG_H1] ?: def.awgH1,
            awgH2 = prefs[Keys.AWG_H2] ?: def.awgH2,
            awgH3 = prefs[Keys.AWG_H3] ?: def.awgH3,
            awgH4 = prefs[Keys.AWG_H4] ?: def.awgH4,
            warpNoisePreset = prefs[Keys.WARP_NOISE_PRESET] ?: def.warpNoisePreset,
            mixedCaseSni = prefs[Keys.MIXED_CASE_SNI] ?: def.mixedCaseSni,
            tlsPaddingEnabled = prefs[Keys.TLS_PADDING_ENABLED] ?: def.tlsPaddingEnabled,
            realityFragmentEnabled = prefs[Keys.REALITY_FRAGMENT_ENABLED] ?: def.realityFragmentEnabled,
            finalMaskFamily = prefs[Keys.FINAL_MASK_FAMILY] ?: def.finalMaskFamily,
            tcpHandshakeTimeoutMs = prefs[Keys.TCP_HANDSHAKE_TIMEOUT_MS] ?: def.tcpHandshakeTimeoutMs,
            tlsHandshakeTimeoutMs = prefs[Keys.TLS_HANDSHAKE_TIMEOUT_MS] ?: def.tlsHandshakeTimeoutMs,
            dnsPoolStrategy = DnsPoolStrategy.parse(prefs[Keys.DNS_POOL_STRATEGY]),
            dnsIntegrityFilterEnabled = prefs[Keys.DNS_INTEGRITY_FILTER] ?: def.dnsIntegrityFilterEnabled,
            dnsDotServer = prefs[Keys.DNS_DOT_SERVER] ?: def.dnsDotServer,
            dnsTcpEnabled = prefs[Keys.DNS_TCP_ENABLED] ?: def.dnsTcpEnabled,
            dnsDotEnabled = prefs[Keys.DNS_DOT_ENABLED] ?: def.dnsDotEnabled,
            dnsUdpEnabled = prefs[Keys.DNS_UDP_ENABLED] ?: def.dnsUdpEnabled,
            flagSecureEnabled = prefs[Keys.FLAG_SECURE_ENABLED] ?: def.flagSecureEnabled,
            excludeFromRecents = prefs[Keys.EXCLUDE_FROM_RECENTS] ?: def.excludeFromRecents,
            appLockEnabled = prefs[Keys.APP_LOCK_ENABLED] ?: def.appLockEnabled,
            subscriptionUserAgent = prefs[Keys.SUBSCRIPTION_USER_AGENT] ?: def.subscriptionUserAgent,
            adaptiveFallbackEnabled = prefs[Keys.ADAPTIVE_FALLBACK_ENABLED] ?: def.adaptiveFallbackEnabled,
            failClosedEch = prefs[Keys.FAIL_CLOSED_ECH] ?: def.failClosedEch,
            stallThresholdSec = prefs[Keys.STALL_THRESHOLD_SEC] ?: def.stallThresholdSec,
            experimentalModeEnabled = prefs[Keys.EXPERIMENTAL_MODE_ENABLED] ?: def.experimentalModeEnabled,
            manualConfigsEnabledForConnection = prefs[Keys.MANUAL_CONFIGS_ENABLED_FOR_CONNECTION] ?: def.manualConfigsEnabledForConnection,
            dismissedCleanupKeys = prefs[Keys.DISMISSED_CLEANUP_KEYS] ?: def.dismissedCleanupKeys
        )
    }

    suspend fun updateSettings(transform: (StabilitySettings) -> StabilitySettings) {
        dataStore.edit { prefs ->
            val current = decode(prefs)
            val next = transform(current)
            if (next == current) return@edit

            if (next.activeProfileId != null) prefs[Keys.ACTIVE_PROFILE_ID] = next.activeProfileId else prefs.remove(Keys.ACTIVE_PROFILE_ID)
            val normalizedCountry = ServerCountryResolver.normalizeCode(next.selectedCountryCode)
            require(next.selectedProfileId?.isNotBlank() != false && (next.selectedProfileId == null || normalizedCountry == null))
            if (next.selectedProfileId != null) prefs[Keys.SELECTED_PROFILE_ID] = next.selectedProfileId else prefs.remove(Keys.SELECTED_PROFILE_ID)
            if (normalizedCountry != null) prefs[Keys.SELECTED_COUNTRY_CODE] = normalizedCountry else prefs.remove(Keys.SELECTED_COUNTRY_CODE)
            prefs[Keys.THEME_CONFIG] = ThemeCodec.encode(next.theme)
            prefs[Keys.LANGUAGE] = next.language
            prefs[Keys.DIRECT_ROUTING_MODE] = next.directRoutingMode.name
            prefs[Keys.BYPASS_LAN] = next.bypassLan
            prefs[Keys.BLOCK_ADS] = next.blockAds
            prefs[Keys.EXCLUDED_APP_PACKAGES] = next.excludedAppPackages
            prefs[Keys.AUTO_CONNECT_ON_LAUNCH] = next.autoConnectOnLaunch
            prefs[Keys.AUTO_RECONNECT] = next.autoReconnect
            prefs[Keys.SMART_FAILOVER] = next.smartFailover
            prefs[Keys.PROBE_INTERVAL_SEC] = next.probeIntervalSec
            prefs[Keys.MUX_ENABLED] = next.muxEnabled
            prefs[Keys.MUX_CONCURRENCY] = next.muxConcurrency
            prefs[Keys.TLS_FRAGMENT_ENABLED] = next.tlsFragmentEnabled
            prefs[Keys.TCP_FAST_OPEN] = next.tcpFastOpen
            prefs[Keys.PRIMARY_DNS] = next.primaryDns
            prefs[Keys.FALLBACK_DNS] = next.fallbackDns
            prefs[Keys.DOH_ENABLED] = next.dohEnabled
            prefs[Keys.MTU] = next.mtu
            prefs[Keys.ANTI_CENSORSHIP_PRESET] = next.antiCensorshipPreset.name
            prefs[Keys.FRAGMENT_PACKETS] = next.fragmentPackets
            prefs[Keys.FRAGMENT_LENGTH] = next.fragmentLength
            prefs[Keys.FRAGMENT_INTERVAL] = next.fragmentInterval
            prefs[Keys.FRAGMENT_HOST] = next.fragmentHost
            prefs[Keys.FRAGMENT_MAX_SPLIT] = next.fragmentMaxSplit
            prefs[Keys.NOISE_ENABLED] = next.noiseEnabled
            prefs[Keys.NOISE_TYPE] = next.noiseType
            prefs[Keys.NOISE_PACKET_SIZE] = next.noisePacketSize
            prefs[Keys.NOISE_DELAY_MS] = next.noiseDelayMs
            prefs[Keys.NOISE_APPLY_TO] = next.noiseApplyTo
            prefs[Keys.UTLS_FINGERPRINT] = next.utlsFingerprint
            prefs[Keys.XHTTP_MODE] = next.xhttpMode
            prefs[Keys.XHTTP_PADDING_BYTES] = next.xhttpPaddingBytes
            prefs[Keys.DOH_SERVER_URL] = next.dohServerUrl
            prefs[Keys.CIPHER_SUITES] = next.cipherSuites
            prefs[Keys.FINAL_MASK_TYPE] = next.finalMaskType
            prefs[Keys.ECH_ENABLED] = next.echEnabled
            prefs[Keys.ECH_CONFIG_LIST] = next.echConfigList
            prefs[Keys.ECH_FORCE_QUERY] = next.echForceQuery
            prefs[Keys.HAPPY_EYEBALLS_ENABLED] = next.happyEyeballsEnabled
            prefs[Keys.HAPPY_EYEBALLS_DELAY_MS] = next.happyEyeballsTryDelayMs
            prefs[Keys.ALLOW_UNENCRYPTED_VLESS] = next.allowUnencryptedVless
            prefs[Keys.SUBSCRIPTION_TOP_N] = next.subscriptionTopNLimit
            prefs[Keys.WARP_ENDPOINT] = next.warpEndpoint
            prefs[Keys.WARP_PRIVATE_KEY] = next.warpPrivateKey
            prefs[Keys.WARP_PUBLIC_KEY] = next.warpPublicKey
            prefs[Keys.WARP_RESERVED] = next.warpReserved
            prefs[Keys.WARP_LOCAL_ADDRESS] = next.warpLocalAddress
            prefs[Keys.AWG_JC] = next.awgJc
            prefs[Keys.AWG_JMIN] = next.awgJmin
            prefs[Keys.AWG_JMAX] = next.awgJmax
            prefs[Keys.AWG_S1] = next.awgS1
            prefs[Keys.AWG_S2] = next.awgS2
            prefs[Keys.AWG_H1] = next.awgH1
            prefs[Keys.AWG_H2] = next.awgH2
            prefs[Keys.AWG_H3] = next.awgH3
            prefs[Keys.AWG_H4] = next.awgH4
            prefs[Keys.WARP_NOISE_PRESET] = next.warpNoisePreset
            prefs[Keys.MIXED_CASE_SNI] = next.mixedCaseSni
            prefs[Keys.TLS_PADDING_ENABLED] = next.tlsPaddingEnabled
            prefs[Keys.REALITY_FRAGMENT_ENABLED] = next.realityFragmentEnabled
            prefs[Keys.FINAL_MASK_FAMILY] = next.finalMaskFamily
            prefs[Keys.TCP_HANDSHAKE_TIMEOUT_MS] = next.tcpHandshakeTimeoutMs
            prefs[Keys.TLS_HANDSHAKE_TIMEOUT_MS] = next.tlsHandshakeTimeoutMs
            prefs[Keys.DNS_POOL_STRATEGY] = next.dnsPoolStrategy.name
            prefs[Keys.DNS_INTEGRITY_FILTER] = next.dnsIntegrityFilterEnabled
            prefs[Keys.DNS_DOT_SERVER] = next.dnsDotServer
            prefs[Keys.DNS_TCP_ENABLED] = next.dnsTcpEnabled
            prefs[Keys.DNS_DOT_ENABLED] = next.dnsDotEnabled
            prefs[Keys.DNS_UDP_ENABLED] = next.dnsUdpEnabled
            prefs[Keys.FLAG_SECURE_ENABLED] = next.flagSecureEnabled
            prefs[Keys.EXCLUDE_FROM_RECENTS] = next.excludeFromRecents
            prefs[Keys.APP_LOCK_ENABLED] = next.appLockEnabled
            prefs[Keys.SUBSCRIPTION_USER_AGENT] = next.subscriptionUserAgent
            prefs[Keys.ADAPTIVE_FALLBACK_ENABLED] = next.adaptiveFallbackEnabled
            prefs[Keys.FAIL_CLOSED_ECH] = next.failClosedEch
            prefs[Keys.STALL_THRESHOLD_SEC] = next.stallThresholdSec
            prefs[Keys.EXPERIMENTAL_MODE_ENABLED] = next.experimentalModeEnabled
            prefs[Keys.DISMISSED_CLEANUP_KEYS] = next.dismissedCleanupKeys
            prefs[Keys.MANUAL_CONFIGS_ENABLED_FOR_CONNECTION] = next.manualConfigsEnabledForConnection
        }
    }

    internal suspend fun replaceActiveProfileIfUnchanged(expected: StabilitySettings, replacement: String?) {
        updateSettings { current ->
            if (current.activeProfileId == expected.activeProfileId &&
                current.selectedCountryCode == expected.selectedCountryCode &&
                current.selectedProfileId == expected.selectedProfileId
            ) current.copy(activeProfileId = replacement) else current
        }
    }
}
