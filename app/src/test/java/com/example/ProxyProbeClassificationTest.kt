package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.core.connectivityFailureOutcome
import com.example.data.model.ErrorCategory
import com.example.xraycore.ConnectivityCheckResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
    fun `measure dispatcher is a bounded daemon pool`() = runBlocking {
        val dispatcher = com.example.core.XrayServerProbe(
            ApplicationProvider.getApplicationContext(),
            isVpnActive = { false }
        ).measureDispatcher as ExecutorCoroutineDispatcher
        val executor = dispatcher.executor as ThreadPoolExecutor

        val workersOccupied = CountDownLatch(2)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val thirdStarted = CountDownLatch(1)
        val blockedWorkers = listOf(releaseFirst, releaseSecond).map { release ->
            async(dispatcher) {
                workersOccupied.countDown()
                // Native measurement blocks a thread; a suspending await would free the worker.
                release.await()
                Thread.currentThread().isDaemon
            }
        }
        try {
            assertTrue("Two workers must be occupied", workersOccupied.await(5, TimeUnit.SECONDS))
            val third = async(dispatcher) {
                thirdStarted.countDown()
                Thread.currentThread().isDaemon
            }
            assertEquals("Third task must be queued behind the two occupied workers", 1, executor.queue.size)
            assertEquals("Third task must not have entered", 1L, thirdStarted.count)

            releaseFirst.countDown()
            assertTrue("Third task must start once one slot frees", thirdStarted.await(5, TimeUnit.SECONDS))
            assertTrue("Third task must run on a daemon", third.await())
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
        }
        assertTrue("Both occupied workers must be daemons", blockedWorkers.map { it.await() }.all { it })
    }
}
