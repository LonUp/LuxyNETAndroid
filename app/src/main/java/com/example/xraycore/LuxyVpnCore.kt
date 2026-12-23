package com.example.xraycore

import com.example.core.ClientPolicy
import com.example.core.EffectiveTrafficPolicy
import com.example.data.local.ServerProfileEntity
import com.example.data.model.StabilitySettings
import java.util.concurrent.atomic.AtomicReference

/** Compiles a supported profile, then starts the native core once the service owns a TUN fd. */
internal class LuxyVpnCore(private val backend: TunnelBackend) {

    data class TunSpec(val mtu: Int, val policy: EffectiveTrafficPolicy)

    private class PreparedConfig(
        val attempt: Long,
        val json: String,
        val endpoint: VerificationEndpoint,
        val tunSpec: TunSpec
    )

    private val preparedConfig = AtomicReference<PreparedConfig?>(null)

    fun startCore(node: ServerProfileEntity, settings: StabilitySettings, attempt: Long) {
        val endpoint = VerificationEndpoint.allocate()
        val tunSpec = TunSpec(ClientPolicy.settings(settings).mtu, EffectiveTrafficPolicy.resolve(settings))
        val json = XrayConfigCompiler.compileXrayConfigObject(node, tunSpec.policy, endpoint, tunSpec.mtu).toString()
        preparedConfig.getAndSet(PreparedConfig(attempt, json, endpoint, tunSpec))?.endpoint?.retire()
    }

    suspend fun attachTun(attempt: Long, tunFd: Int): Result<Unit> {
        val prepared = currentConfig(attempt)
            ?: return Result.failure(IllegalStateException("No current compiled config to start"))
        return backend.start(prepared.json, tunFd, attempt, prepared.endpoint)
    }

    fun endpoint(attempt: Long): VerificationEndpoint? = currentConfig(attempt)?.endpoint
    fun tunSpec(attempt: Long): TunSpec? = currentConfig(attempt)?.tunSpec

    private fun currentConfig(attempt: Long): PreparedConfig? =
        preparedConfig.get()?.takeIf { it.attempt == attempt && !it.endpoint.retired.isCompleted }

    fun retireEndpoint(throughAttempt: Long) {
        preparedConfig.get()?.takeIf { it.attempt <= throughAttempt }?.endpoint?.retire()
    }

    fun stopCore(throughAttempt: Long): kotlinx.coroutines.Deferred<Unit> {
        val previous = preparedConfig.getAndUpdate { it?.takeUnless { config -> config.attempt <= throughAttempt } }
        previous?.takeIf { it.attempt <= throughAttempt }?.endpoint?.retire()
        return backend.stop(throughAttempt)
    }

    fun queryTrafficStats(attempt: Long): Pair<Long, Long>? = backend.queryTrafficStats(attempt)

    fun lastCoreError(): String? = backend.lastCoreError()

}
