package com.example.core

import android.content.Context
import com.example.data.local.ServerProfileEntity
import com.example.data.model.ErrorCategory
import com.example.xraycore.ConnectivityCheckResult
import com.example.xraycore.TunnelConnectivityCheck
import com.example.xraycore.VerificationEndpoint
import com.example.xraycore.VerificationTransport
import com.example.xraycore.XrayConfigCompiler
import com.example.xraycore.XrayEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import libv2ray.Libv2ray

internal data class ProbeOutcome(
    val success: Boolean,
    val latencyMs: Int? = null,
    val errorCategory: ErrorCategory = ErrorCategory.NONE,
    val errorMessage: String? = null,
    val exitIp: String? = null,
    val verifiedCountryCode: String? = null,
    val observedAt: HealthObservationTime? = null,
    val recordable: Boolean = true
)

/** Preserve the actual DNS, TLS or HTTP failure rather than recording every failure as a timeout. */
internal fun connectivityFailureOutcome(result: ConnectivityCheckResult): ProbeOutcome =
    ProbeOutcome(
        success = false,
        errorCategory = result.errorCategory,
        errorMessage = result.safeMessage ?: "Server did not pass connectivity check"
    )

internal interface ServerProbe {
    suspend fun probe(profile: ServerProfileEntity, verifyExitCountry: Boolean = true): ProbeOutcome
}

internal class XrayServerProbe(
    private val context: Context,
    private val isVpnActive: () -> Boolean,
    private val observe: () -> HealthObservationTime,
    private val geoIpLookup: (String) -> String? = { ip ->
        GeoIpDatabase.getInstance(context)?.lookupCountry(ip)
    },
    private val measureOutbound: (String) -> Long = { config ->
        XrayEngine.initialize(context).getOrThrow()
        Libv2ray.measureOutboundDelay(config, "https://www.gstatic.com/generate_204")
    }
) : ServerProbe {
    override suspend fun probe(profile: ServerProfileEntity, verifyExitCountry: Boolean): ProbeOutcome =
        withContext(Dispatchers.IO) {
            if (!ClientPolicy.isSupported(profile)) {
                return@withContext ProbeOutcome(
                    success = false, errorCategory = ErrorCategory.INVALID_CONFIG,
                    errorMessage = "Unsupported or invalid configuration", observedAt = observe()
                )
            }
            try {
                if (isVpnActive()) measure(profile) else probeThroughSocks(profile, verifyExitCountry)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (busy: java.util.concurrent.RejectedExecutionException) {
                ProbeOutcome(success = false, recordable = false)
            } catch (failure: Exception) {
                failed(failure).copy(observedAt = observe())
            }
        }

    /**
     * The pinned wrapper strips inbounds here and never calls StartLoop or writes xray.tun.fd.
     * A detached, bounded worker performs the JNI call; a cancelled test does not join that worker.
     */
    private suspend fun measure(profile: ServerProfileEntity): ProbeOutcome {
        val config = XrayConfigCompiler.compileProbeConfig(profile)
        return withTimeoutOrNull(6_000L) {
            measures.await {
                val result = runCatching { measureOutbound(config) }
                val time = observe()
                result.fold(
                    onSuccess = { delay ->
                        if (delay >= 0L) ProbeOutcome(
                            success = true, latencyMs = delay.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                            observedAt = time
                        ) else ProbeOutcome(
                            success = false, errorCategory = ErrorCategory.UNKNOWN,
                            errorMessage = "Connection test failed", observedAt = time
                        )
                    },
                    onFailure = { failed(it).copy(observedAt = time) }
                )
            }
        } ?: ProbeOutcome(
            success = false, errorCategory = ErrorCategory.TIMEOUT,
            errorMessage = "Connection test timed out", observedAt = observe()
        )
    }

    private suspend fun probeThroughSocks(profile: ServerProfileEntity, verifyExitCountry: Boolean): ProbeOutcome {
        val endpoint = VerificationEndpoint.allocate()
        val config = XrayConfigCompiler.compileProbeConfig(profile, endpoint)
        return XrayEngine.withProbe(context, config, endpoint, canProbe = { !isVpnActive() }) {
            VerificationTransport(endpoint).use { transport ->
                val connectivity = TunnelConnectivityCheck().check(transport, observe)
                // Observe as soon as the handshake is known, before the optional exit lookup.
                val time = connectivity.observedAt ?: observe()
                if (!connectivity.reachable) return@use connectivityFailureOutcome(connectivity).copy(observedAt = time)
                val exit = if (verifyExitCountry) {
                    ExitCountryVerifier(
                        overallTimeoutMs = 3_500L, callTimeoutMs = 3_000L, geoIpLookup = geoIpLookup
                    ).verifyExit(transport)
                } else null
                ProbeOutcome(
                    success = true,
                    latencyMs = connectivity.latencyMs,
                    exitIp = exit?.exitIp,
                    verifiedCountryCode = exit?.countryCode,
                    observedAt = time,
                    recordable = observe().networkGeneration == time.networkGeneration
                )
            }
        } ?: ProbeOutcome(success = false, recordable = false)
    }

    private fun failed(failure: Throwable): ProbeOutcome = ProbeOutcome(
        success = false,
        errorCategory = ConfigurationHealthTracker.classifyError(failure.message, failure),
        errorMessage = failure.message ?: "Connection test failed"
    )

    private companion object {
        val measures = BlockingTasks("luxy-probe-measure", workers = 2, queueCapacity = 8)
    }
}
