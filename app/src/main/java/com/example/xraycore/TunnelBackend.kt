package com.example.xraycore

import android.content.Context
import kotlinx.coroutines.Deferred

/** Native lifecycle seam; attempt IDs keep delayed teardown from stopping a newer core. */
internal interface TunnelBackend {

    /** Starts a specific attempt against an established VPN descriptor, never a proxy-only fallback. */
    suspend fun start(configJson: String, tunFd: Int, attempt: Long, endpoint: VerificationEndpoint): Result<Unit>

    /** Stops only this or an older attempt; delayed teardown must not stop a newer core. */
    fun stop(throughAttempt: Long): Deferred<Unit>
    fun queryTrafficStats(attempt: Long): Pair<Long, Long>? = null

    fun lastCoreError(): String? = null


}

internal class XrayBackend(private val context: Context, private val onStopped: (Long) -> Unit) : TunnelBackend {
    override suspend fun start(configJson: String, tunFd: Int, attempt: Long, endpoint: VerificationEndpoint): Result<Unit> =
        XrayEngine.start(context, configJson, tunFd, attempt, endpoint, onStopped)

    override fun stop(throughAttempt: Long) = XrayEngine.stop(throughAttempt)
    override fun queryTrafficStats(attempt: Long): Pair<Long, Long>? = XrayEngine.queryTrafficStats(attempt)

    override fun lastCoreError(): String? = XrayEngine.lastCoreError()



}
