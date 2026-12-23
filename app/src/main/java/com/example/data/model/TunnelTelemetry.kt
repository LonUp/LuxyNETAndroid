package com.example.data.model

import com.example.core.DirectRoutingMode
import com.example.core.EffectiveTrafficPolicy
import com.example.data.local.ServerProfileEntity

/** Which phases a run executes. Individual phases are what the UI exposes as Ping/Download/Upload. */
enum class SpeedTestAction(val label: String) {
    FULL("All"),
    PING("Ping"),
    DOWNLOAD("Download"),
    UPLOAD("Upload")
}

const val SPEED_TEST_SINGLE_THREAD = 1
const val SPEED_TEST_MULTI_THREAD = 4

data class SpeedTestProgress(
    val mode: SpeedTestMode,
    val action: SpeedTestAction = SpeedTestAction.FULL,
    val threads: Int = SPEED_TEST_SINGLE_THREAD,
    val stage: SpeedTestStage,
    val progressFraction: Float,
    val currentMbps: Double,
    val pingMs: Double?,
    val jitterMs: Double?,
    val downloadMbps: Double?,
    val uploadMbps: Double?,
    val exitLabel: String,
    val statusNote: String? = null,
    val warnings: List<String> = emptyList()
)

data class SpeedTestResult(
    val mode: SpeedTestMode,
    val action: SpeedTestAction = SpeedTestAction.FULL,
    val threads: Int = SPEED_TEST_SINGLE_THREAD,
    val pingMs: Double,
    val jitterMs: Double,
    val downloadMbps: Double,
    val uploadMbps: Double,
    val exitLabel: String,
    val timestamp: Long,
    val probeCount: Int,
    val isHandshakeOnly: Boolean = false,
    val warnings: List<String> = emptyList()
)

data class TunnelTelemetry(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val activeNode: ServerProfileEntity? = null,
    val connectedSinceMs: Long = 0L,
    /** [android.os.SystemClock.elapsedRealtime] when this session was established. 0 unless the timer is running. */
    val connectedAtElapsedMs: Long = 0L,
    /** Length of the live session, or the last completed one after disconnect. */
    val sessionDurationMs: Long = 0L,
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val rxBytesPerSec: Long = 0L,
    val txBytesPerSec: Long = 0L,
    val activeLatencyMs: Int = -1,
    val networkTransport: String = "None",
    val isFailoverInProgress: Boolean = false,
    val lastError: String? = null,
    val activeAdaptiveStage: Int = 0,
    val adaptiveStageLabel: String = "Stage 0 • Baseline",
    val networkFingerprint: String = "offline",
    val isAdaptingRoute: Boolean = false,
    val exitIp: String? = null,
    val exitCountryCode: String? = null,
    val exitCountryConfidence: CountryConfidence = CountryConfidence.UNKNOWN,
    /** A probe reached an HTTPS endpoint through this attempt's authenticated SOCKS inbound. */
    val socksReachable: Boolean = false,
    val exitVerified: Boolean = false,
    val proxiedDnsResolved: Boolean = false,
    val vpnDnsOnly: Boolean? = null,
    val dualStackRoutesPresent: Boolean? = null,
    val alwaysOnEnabled: Boolean? = null,
    val lockdownEnabled: Boolean? = null,
    val trafficPolicy: EffectiveTrafficPolicy? = null,
    /** User exclusions accepted by Android for this TUN, excluding LuxyNet itself. */
    val appliedExcludedAppCount: Int = 0,
    val verificationState: VerificationState = VerificationState.IDLE,
    val lastErrorCategory: ErrorCategory = ErrorCategory.NONE,
    val lastErrorTechnicalDetail: String? = null,
    val reconnectAttempt: Int = 0,
    val maxReconnectAttempts: Int = 0
)

data class StabilitySettings(
    val activeProfileId: String? = null,
    val selectedCountryCode: String? = null,
    /** Device-local preference, independent of the last successfully connected profile. */
    val selectedProfileId: String? = null,
    val theme: ThemeConfig = ThemeConfig(),
    val language: String = "fa",
    val directRoutingMode: DirectRoutingMode = DirectRoutingMode.AUTOMATIC,
    val bypassLan: Boolean = true,
    val blockAds: Boolean = true,
    val excludedAppPackages: Set<String> = emptySet(),
    val autoConnectOnLaunch: Boolean = false,
    val autoReconnect: Boolean = true,
    val smartFailover: Boolean = true,
    val probeIntervalSec: Int = 15,
    val muxEnabled: Boolean = true,
    val muxConcurrency: Int = 8,
    val tlsFragmentEnabled: Boolean = false,
    val tcpFastOpen: Boolean = false,
    val primaryDns: String = "1.1.1.1",
    val fallbackDns: String = "9.9.9.9",
    val dohEnabled: Boolean = true,
    val mtu: Int = 1400,
    val antiCensorshipPreset: AntiCensorshipPreset = AntiCensorshipPreset.BALANCED_STEALTH,
    val fragmentPackets: String = "tlshello",
    val fragmentLength: String = "10-20",
    val fragmentInterval: String = "10-20",
    val fragmentHost: String = "",
    val fragmentMaxSplit: String = "32-64",
    val noiseEnabled: Boolean = false,
    val noiseType: String = "rand",
    val noisePacketSize: String = "10-20",
    val noiseDelayMs: String = "10-20",
    val noiseApplyTo: String = "ip",
    val utlsFingerprint: String = "randomized",
    val xhttpMode: String = "auto",
    val xhttpPaddingBytes: String = "100-1000",
    val dohServerUrl: String = "https://cloudflare-dns.com/dns-query",
    val cipherSuites: String = "",
    val finalMaskType: String = "none",
    val echEnabled: Boolean = false,
    val echConfigList: String = "",
    val echForceQuery: String = "half",
    val happyEyeballsEnabled: Boolean = true,
    val happyEyeballsTryDelayMs: Int = 250,
    val allowUnencryptedVless: Boolean = false,
    val subscriptionTopNLimit: Int = 50,
    val warpEndpoint: String = "162.159.192.1:2408",
    val warpPrivateKey: String = "",
    val warpPublicKey: String = "",
    val warpReserved: String = "0,0,0",
    val warpLocalAddress: String = "172.16.0.2/32",
    val awgJc: Int = 4,
    val awgJmin: Int = 40,
    val awgJmax: Int = 70,
    val awgS1: Int = 0,
    val awgS2: Int = 0,
    val awgH1: Int = 1,
    val awgH2: Int = 2,
    val awgH3: Int = 3,
    val awgH4: Int = 4,
    val warpNoisePreset: String = "quic",
    val mixedCaseSni: Boolean = false,
    val tlsPaddingEnabled: Boolean = false,
    val realityFragmentEnabled: Boolean = false,
    val finalMaskFamily: String = "tcp",
    val tcpHandshakeTimeoutMs: Int = 4000,
    val tlsHandshakeTimeoutMs: Int = 4000,
    val dnsPoolStrategy: DnsPoolStrategy = DnsPoolStrategy.PARALLEL_FASTEST,
    val dnsIntegrityFilterEnabled: Boolean = true,
    val dnsDotServer: String = "1.1.1.1:853",
    val dnsTcpEnabled: Boolean = true,
    val dnsDotEnabled: Boolean = true,
    val dnsUdpEnabled: Boolean = true,
    val flagSecureEnabled: Boolean = false,
    val excludeFromRecents: Boolean = false,
    val appLockEnabled: Boolean = false,
    val subscriptionUserAgent: String = "LuxyVPN/3.0",
    val adaptiveFallbackEnabled: Boolean = true,
    val failClosedEch: Boolean = false,
    val stallThresholdSec: Int = 8,
    val experimentalModeEnabled: Boolean = false,
    val manualConfigsEnabledForConnection: Boolean = true,
    val dismissedCleanupKeys: Set<String> = emptySet()
)
