package com.example

import com.example.xraycore.TunnelConnectivityCheck
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TunnelConnectivityCheckTest {
    private lateinit var slowOrFailing: MockWebServer
    private lateinit var healthy: MockWebServer

    @Before
    fun setUp() {
        slowOrFailing = MockWebServer().apply { start() }
        healthy = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        runCatching { slowOrFailing.shutdown() }
        runCatching { healthy.shutdown() }
    }

    @Test
    fun concurrentRaceSucceedsQuicklyWhenOneEndpointStalls() = runBlocking {
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        slowOrFailing.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                stalled.countDown()
                release.await()
                return MockResponse().setResponseCode(503)
            }
        }
        healthy.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(if (stalled.await(5, TimeUnit.SECONDS)) 204 else 500)
        }

        val check = TunnelConnectivityCheck(
            endpoints = listOf(
                slowOrFailing.url("/generate_204").toString(),
                healthy.url("/generate_204").toString()
            ),
            overallTimeoutMs = 6_000L,
            callTimeoutMs = 5_000L
        )

        try {
            directVerificationTransport().use { assertTrue(check.check(it).reachable) }
            assertTrue("Healthy check finished without releasing the other endpoint", release.count == 1L)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun returnsFalseWhenAllEndpointsFail() = runBlocking {
        slowOrFailing.enqueue(MockResponse().setResponseCode(503))
        healthy.enqueue(MockResponse().setResponseCode(200))

        val check = TunnelConnectivityCheck(
            endpoints = listOf(
                slowOrFailing.url("/generate_204").toString(),
                healthy.url("/generate_204").toString()
            ),
            overallTimeoutMs = 2_000L,
            callTimeoutMs = 1_500L
        )

        directVerificationTransport().use { assertFalse(check.check(it).reachable) }
    }
}
