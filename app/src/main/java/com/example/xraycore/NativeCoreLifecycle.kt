package com.example.xraycore

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal interface NativeCore {
    fun start()
    fun stop()
    fun trafficStats(): Pair<Long, Long> = 0L to 0L
    fun lastError(): String? = null
}

/**
 * AndroidLibXrayLite writes xray.tun.fd before entering its per-controller mutex. A lease
 * therefore covers startup and shutdown of either kind of controller, even after a caller
 * times out. Inbound-less measureOutboundDelay does not use this API or write that global.
 */
internal class NativeCoreLifecycle(
    private val starter: Executor,
    private val stopper: Executor,
    private val onStopFailure: (Throwable) -> Unit = {}
) {
    private class TunnelRequest(val attempt: Long) {
        val superseded = CompletableDeferred<Unit>()
    }

    private class Owner(val attempt: Long?) {
        val started = CompletableDeferred<Result<Unit>>()
        val stopRequested = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        @Volatile var core: NativeCore? = null
    }

    private val startLock = Any()
    private var newestAttempt = 0L
    private var pendingTunnel: TunnelRequest? = null
    private var owner: Owner? = null
    private var tunnelRequested = CompletableDeferred<Unit>()

    suspend fun startTunnel(
        attempt: Long,
        create: () -> NativeCore,
        requireReady: () -> Unit,
        timeoutMs: Long = 15_000L
    ): Result<Unit> {
        val request = TunnelRequest(attempt)
        val (previous, previousRequest, waitingProbes) = synchronized(startLock) {
            if (attempt <= newestAttempt) return Result.failure(IllegalStateException("Stale connection attempt"))
            newestAttempt = attempt
            Triple(owner, pendingTunnel, tunnelRequested).also {
                pendingTunnel = request
                tunnelRequested = CompletableDeferred()
            }
        }
        waitingProbes.complete(Unit)
        previousRequest?.superseded?.complete(Unit)
        previous?.let(::requestStop)
        var acquired: Owner? = null
        var ready = false
        try {
            val result = withTimeoutOrNull(timeoutMs) {
                if (previous != null) {
                    val released = select {
                        request.superseded.onAwait { false }
                        previous.stopped.onAwait { true }
                    }
                    if (!released) return@withTimeoutOrNull staleStart()
                }
                val next = synchronized(startLock) {
                    if (pendingTunnel !== request || owner != null) null
                    else Owner(attempt).also { owner = it }
                } ?: return@withTimeoutOrNull staleStart()
                acquired = next
                launchStart(next, create, requireReady)
                awaitStart(next)
            } ?: Result.failure(IllegalStateException("Timed out waiting for the VPN core"))
            ready = result.isSuccess
            return result
        } finally {
            if (!ready) acquired?.let(::requestStop)
            synchronized(startLock) {
                if (pendingTunnel === request) pendingTunnel = null
            }
        }
    }

    suspend fun <T> withProbe(
        canProbe: () -> Boolean,
        create: () -> NativeCore,
        requireReady: () -> Unit,
        check: suspend () -> T
    ): T? {
        var acquired: Owner? = null
        try {
            val next = withTimeoutOrNull(20_000L) {
                do {
                    val (current, preempted) = synchronized(startLock) {
                        if (!canProbe() || pendingTunnel != null || owner?.attempt != null) return@withTimeoutOrNull null
                        val current = owner ?: Owner(attempt = null).also {
                            owner = it
                            acquired = it
                        }
                        current to tunnelRequested
                    }
                    if (current === acquired) {
                        launchStart(current, create, requireReady)
                    } else {
                        val released = select {
                            preempted.onAwait { false }
                            current.stopped.onAwait { true }
                        }
                        if (!released) return@withTimeoutOrNull null
                    }
                } while (acquired == null)
                acquired
            } ?: return null
            val started = withTimeoutOrNull(5_000L) { awaitStart(next) }
                ?: throw IllegalStateException("Timed out waiting for the probe core")
            if (next.stopRequested.isCompleted) return null
            started.getOrThrow()
            return coroutineScope {
                val checking = async { check() }
                select {
                    next.stopRequested.onAwait {
                        checking.cancel()
                        null
                    }
                    checking.onAwait { it }
                }
            }
        } finally {
            acquired?.let(::requestStop)
        }
    }

    fun stopTunnel(throughAttempt: Long): Deferred<Unit> {
        val (pending, current) = synchronized(startLock) {
            newestAttempt = maxOf(newestAttempt, throughAttempt)
            val pending = pendingTunnel?.takeIf { it.attempt <= throughAttempt }
            if (pending != null) pendingTunnel = null
            pending to owner?.takeIf { it.attempt != null && it.attempt <= throughAttempt }
        }
        pending?.superseded?.complete(Unit)
        return current?.let(::requestStop) ?: STOPPED
    }

    fun tunnelCore(attempt: Long? = null): NativeCore? = synchronized(startLock) {
        owner?.takeIf {
            it.attempt != null && (attempt == null || it.attempt == attempt) && !it.stopRequested.isCompleted
        }?.core
    }

    fun ownsTunnel(attempt: Long): Boolean = synchronized(startLock) {
        owner?.let { it.attempt == attempt && !it.stopRequested.isCompleted } == true
    }

    private fun launchStart(owner: Owner, create: () -> NativeCore, requireReady: () -> Unit) {
        try {
            starter.execute {
                val result = runCatching {
                    check(!owner.stopRequested.isCompleted) { "Connection cancelled" }
                    val core = create().also { owner.core = it }
                    check(!owner.stopRequested.isCompleted) { "Connection cancelled" }
                    core.start()
                    if (!owner.stopRequested.isCompleted) requireReady()
                }
                owner.started.complete(result)
            }
        } catch (rejected: RejectedExecutionException) {
            owner.started.complete(Result.failure(rejected))
        }
    }

    private suspend fun awaitStart(owner: Owner): Result<Unit> = select {
        owner.stopRequested.onAwait { staleStart() }
        owner.started.onAwait { result ->
            if (owner.stopRequested.isCompleted) staleStart() else result
        }
    }

    private fun requestStop(target: Owner): Deferred<Unit> {
        if (target.stopRequested.complete(Unit)) {
            // Stop only after this worker has left startup, including cancellation before
            // JNI has entered StartLoop. No old start can run after a stop acknowledgment.
            target.started.invokeOnCompletion {
                stopper.execute {
                    runCatching { target.core?.stop() }
                        .onFailure(onStopFailure)
                        .onSuccess {
                            synchronized(startLock) { if (owner === target) owner = null }
                            target.stopped.complete(Unit)
                        }
                    // If stop fails, keep the lease and FD quarantined until process exit.
                }
            }
        }
        return target.stopped
    }

    private fun staleStart(): Result<Unit> = Result.failure(IllegalStateException("Connection cancelled"))

    private companion object {
        val STOPPED: Deferred<Unit> = CompletableDeferred(Unit)
    }
}
