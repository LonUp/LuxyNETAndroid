package com.example.xraycore

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class NativeCoreLifecycleTest {
    private val starter = Executors.newSingleThreadExecutor { Thread(it, "test-native-start").apply { isDaemon = true } }
    private val stopper = Executors.newSingleThreadExecutor { Thread(it, "test-native-stop").apply { isDaemon = true } }
    private val lifecycle = NativeCoreLifecycle(starter, stopper)

    @After
    fun closeExecutors() {
        starter.shutdownNow()
        stopper.shutdownNow()
    }

    @Test
    fun blockedStaleStopLeavesBookkeepingResponsiveAndCannotStopTheReplacement() = runBlocking {
        val stopEntered = CompletableDeferred<Boolean>()
        val release = CountDownLatch(1)
        val first = core(stop = {
            stopEntered.complete(Thread.currentThread().isDaemon)
            release.await()
        })
        val replacementStops = AtomicInteger()
        val second = core(stop = { replacementStops.incrementAndGet() })
        assertTrue(lifecycle.startTunnel(1, { first }, {}).isSuccess)
        val replacement = async(start = CoroutineStart.UNDISPATCHED) { lifecycle.startTunnel(2, { second }, {}) }
        try {
            assertTrue(withTimeout(5_000) { stopEntered.await() })
            val ack = lifecycle.stopTunnel(1)
            assertFalse(ack.isCompleted)
            assertFalse(replacement.isCompleted)
            assertNull(lifecycle.withProbe({ true }, { error("Tunnel pending") }, {}) { "unexpected" })
            release.countDown()
            withTimeout(5_000) { ack.await() }
            assertTrue(withTimeout(5_000) { replacement.await() }.isSuccess)
            assertSame(second, lifecycle.tunnelCore())
            assertTrue(lifecycle.stopTunnel(1).isCompleted)
            assertEquals(0, replacementStops.get())
            withTimeout(5_000) { lifecycle.stopTunnel(2).await() }
            assertEquals(1, replacementStops.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun readinessFailureReturnsWhileItsStopIsBlockedAndQueuedStartCanBeInvalidated() = runBlocking {
        val stopEntered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val failed = core(stop = {
            stopEntered.complete(Unit)
            release.await()
        })
        try {
            val result = lifecycle.startTunnel(1, { failed }, { error("Listener did not authenticate") })
            assertEquals("Listener did not authenticate", result.exceptionOrNull()?.message)
            withTimeout(5_000) { stopEntered.await() }
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                lifecycle.startTunnel(2, { error("Cancelled attempt entered JNI") }, {})
            }
            val ack = lifecycle.stopTunnel(2)
            assertFalse(ack.isCompleted)
            assertTrue(withTimeout(5_000) { queued.await() }.isFailure)
            release.countDown()
            withTimeout(5_000) { ack.await() }
            assertTrue(lifecycle.startTunnel(3, { core() }, {}).isSuccess)
            withTimeout(5_000) { lifecycle.stopTunnel(3).await() }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun tunnelPreemptsEphemeralCallerButWaitsForItsNativeStartAndStop() = runBlocking {
        val nativeEntered = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val release = CountDownLatch(1)
        val ephemeral = async {
            lifecycle.withProbe(
                canProbe = { true },
                create = {
                    core(start = {
                        nativeEntered.complete(Unit)
                        release.await()
                        events += "probe start returned"
                    }, stop = { events += "probe stopped" })
                },
                requireReady = { error("Preempted probe checked readiness") }
            ) { error("Preempted probe tried HTTP") }
        }
        try {
            withTimeout(5_000) { nativeEntered.await() }
            val tunnel = async(start = CoroutineStart.UNDISPATCHED) {
                lifecycle.startTunnel(1, { core(start = { events += "tunnel started" }) }, {})
            }
            assertNull(withTimeout(5_000) { ephemeral.await() })
            assertFalse(tunnel.isCompleted)
            assertNull(lifecycle.withProbe({ true }, { error("Tunnel starting") }, {}) { "unexpected" })
            release.countDown()
            assertTrue(withTimeout(5_000) { tunnel.await() }.isSuccess)
            assertEquals(listOf("probe start returned", "probe stopped", "tunnel started"), events)
            assertNull(lifecycle.withProbe({ true }, { error("Tunnel active") }, {}) { "unexpected" })
            withTimeout(5_000) { lifecycle.stopTunnel(1).await() }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun stopAcknowledgesOnlyAfterAnAlreadyEnteredNativeStartReturns() = runBlocking {
        val nativeEntered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val stopped = AtomicInteger()
        val attempt = async {
            lifecycle.startTunnel(1, {
                core(start = {
                    nativeEntered.complete(Unit)
                    release.await()
                }, stop = { stopped.incrementAndGet() })
            }, { error("Cancelled startup checked readiness") })
        }
        try {
            withTimeout(5_000) { nativeEntered.await() }
            val ack = lifecycle.stopTunnel(1)
            assertTrue(withTimeout(5_000) { attempt.await() }.isFailure)
            assertFalse(ack.isCompleted)
            assertEquals(0, stopped.get())
            release.countDown()
            withTimeout(5_000) { ack.await() }
            assertEquals(1, stopped.get())
        } finally {
            release.countDown()
        }
    }

    private fun core(start: () -> Unit = {}, stop: () -> Unit = {}): NativeCore = object : NativeCore {
        override fun start() = start.invoke()
        override fun stop() = stop.invoke()
    }
}
