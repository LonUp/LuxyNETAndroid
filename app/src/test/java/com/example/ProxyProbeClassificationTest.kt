package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.core.connectivityFailureOutcome
import com.example.core.HealthObservationTime
import com.example.core.XrayServerProbe
import com.example.data.local.ServerProfileEntity
import com.example.data.model.ErrorCategory
import com.example.xraycore.ConnectivityCheckResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ProxyProbeClassificationTest {

    @Test
    fun `connectivity failure keeps the reported category`() {
        val categories = listOf(
            ErrorCategory.DNS_FAILURE,
            ErrorCategory.TLS_OR_HANDSHAKE,
            ErrorCategory.CONNECTION_REFUSED,
            ErrorCategory.AUTH_OR_PROTOCOL,
            ErrorCategory.TIMEOUT
        )

        categories.forEach { category ->
            val outcome = connectivityFailureOutcome(
                ConnectivityCheckResult(
                    reachable = false,
                    errorCategory = category,
                    safeMessage = "reported for $category"
                )
            )

            assertFalse("probe must fail for $category", outcome.success)
            assertEquals("category must be preserved for $category", category, outcome.errorCategory)
            assertEquals("message must be preserved for $category", "reported for $category", outcome.errorMessage)
        }
    }

    @Test
    fun `connectivity failure without a safe message still reports the category`() {
        val outcome = connectivityFailureOutcome(
            ConnectivityCheckResult(reachable = false, errorCategory = ErrorCategory.DNS_FAILURE)
        )

        assertFalse(outcome.success)
        assertEquals(ErrorCategory.DNS_FAILURE, outcome.errorCategory)
        assertEquals("Server did not pass connectivity check", outcome.errorMessage)
    }

    @Test
    fun `blocking JNI measurement uses two daemon workers and caller cancellation does not join them`() = runBlocking {
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val entered = Channel<Pair<Int, Boolean>>(Channel.UNLIMITED)
        val sequence = AtomicInteger()
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val probe = XrayServerProbe(
            ApplicationProvider.getApplicationContext(),
            isVpnActive = { true },
            observe = { HealthObservationTime(1, "wifi:test", System.nanoTime(), 1L) },
            measureOutbound = {
                val worker = sequence.incrementAndGet()
                val running = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, running) }
                entered.trySend(worker to Thread.currentThread().isDaemon).getOrThrow()
                try {
                    if (worker == 1) releaseFirst.await()
                    if (worker == 2) releaseSecond.await()
                    14L
                } finally {
                    active.decrementAndGet()
                }
            }
        )
        val profile = ServerProfileEntity(
            id = "measure", name = "measure", protocol = "SOCKS", address = "example.com",
            port = 443, security = "TLS"
        )
        val first = async { probe.probe(profile) }
        try {
            assertEquals(1 to true, withTimeout(5_000) { entered.receive() })
            val second = async { probe.probe(profile) }
            assertEquals(2 to true, withTimeout(5_000) { entered.receive() })
            val third = async { probe.probe(profile) }
            withTimeout(5_000) { first.cancelAndJoin() }
            assertEquals("Cancellation returns while JNI is still blocked", 1L, releaseFirst.count)
            assertEquals(2, active.get())
            releaseFirst.countDown()
            assertEquals(3 to true, withTimeout(5_000) { entered.receive() })
            assertEquals(14, third.await().latencyMs)
            releaseSecond.countDown()
            assertTrue(second.await().success)
            assertEquals(2, maxActive.get())
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
        }
    }
}
