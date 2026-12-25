package com.example.core

import com.example.TunnelVerificationAndLeakTest.FakeSocksDnsProxy
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionFetcherAddressPolicyTest {
    private val feed = "socks://fixture.example.test:1080"
    private val reason = SubscriptionInputFailure.NON_PUBLIC_ADDRESS
    private val host = "provider.example.test"
    private val ipv4Loopback = ipv4(127, 0, 0, 1)
    private val ipv6Loopback = InetAddress.getByName("::1")
    private val mappedPrivate = Inet6Address.getByAddress(null, byteArrayOf(
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 192.toByte(), 168.toByte(), 1, 1
    ), -1)
    private val blockedAnswers = listOf(
        listOf(ipv4(10, 0, 0, 1)),
        listOf(ipv4(240, 0, 0, 1)),
        listOf(ipv4(169, 254, 169, 254)),
        listOf(InetAddress.getByName("fc00::1")),
        listOf(InetAddress.getByName("ff02::1")),
        listOf(ipv4(0, 0, 0, 0)),
        listOf(mappedPrivate),
        listOf(ipv4(8, 8, 8, 8), ipv4Loopback),
        listOf(ipv4(8, 8, 8, 8), mappedPrivate)
    )

    @Test
    fun rejectsLiteralsBeforeEitherTransportCanResolveOrConnect() = runBlocking {
        MockWebServer().use { target ->
            target.start(ipv4Loopback, 0)
            FakeSocksDnsProxy(httpPort = target.port).use { proxy ->
                val connects = CopyOnWriteArrayList<InetSocketAddress>()
                val direct = clientBuilder(connects).dns(fixtureDns { error("A literal must not reach DNS") }).build()
                for (address in blockedSubscriptionLiterals + "[::ffff:127.0.0.1]") {
                    val url = "https://$address:${target.port}/feed?token=fixture-secret"
                    assertBlocked(SubscriptionFetcher.fetchSubscription(url, "sub", "Imported", directClient = direct))
                    assertBlocked(SubscriptionFetcher.fetchSubscription(url, "sub", "Imported", endpoint = proxy.endpoint))
                }
                assertTrue(connects.isEmpty())
                assertTrue(proxy.destinations.isEmpty())
                assertEquals(0, target.requestCount)
            }
        }
    }

    @Test
    fun blocksAllDirectConnectionsWhenAnySystemDnsAnswerIsNonPublic() = runBlocking {
        MockWebServer().use { target ->
            target.start(ipv4Loopback, 0)
            val url = "https://$host:${target.port}/feed?token=fixture-secret"
            for (answers in blockedAnswers) {
                val lookups = CopyOnWriteArrayList<String>()
                val connects = CopyOnWriteArrayList<InetSocketAddress>()
                val direct = clientBuilder(connects).dns(fixtureDns {
                    lookups += it
                    answers
                }).build()
                assertBlocked(SubscriptionFetcher.fetchSubscription(url, "sub", "Imported", directClient = direct))
                assertEquals(listOf(host), lookups)
                assertTrue("Unexpected TCP destination for $answers", connects.isEmpty())
            }
            assertEquals(0, target.requestCount)
        }
    }

    @Test
    fun checksBothSocksDnsAnswerFamiliesWithoutConnectingToTheTargetOrUsingDirectDns() = runBlocking {
        MockWebServer().use { target ->
            target.start(ipv4Loopback, 0)
            val url = "https://$host:${target.port}/feed?token=fixture-secret"
            val direct = OkHttpClient.Builder().dns(fixtureDns { error("Tunnel fetch used direct DNS") }).build()
            for (answers in blockedAnswers) {
                FakeSocksDnsProxy(httpPort = target.port, dnsAddresses = { type ->
                    val length = if (type == 1) 4 else 16
                    answers.map { it.address }.filter { it.size == length }
                }).use { proxy ->
                    val result = SubscriptionFetcher.fetchSubscription(
                        url, "sub", "Imported", endpoint = proxy.endpoint, directClient = direct
                    )
                    assertBlocked(result)
                    assertEquals(setOf(host to 1, host to 28), proxy.dnsQuestions.toSet())
                    assertTrue("Unexpected SOCKS destination for $answers", proxy.destinations.all { it.second == 53 })
                }
            }
            assertEquals(0, target.requestCount)
        }
    }

    @Test
    fun httpsRedirectsRejectMappedLoopbackPrivateLiteralsAndPrivateDnsAnswers() = runBlocking {
        val tls = LocalTestTls()
        MockWebServer().use { origin ->
            origin.useHttps(tls.server.socketFactory, false)
            origin.start(ipv4Loopback, 0)
            MockWebServer().use { target ->
                target.useHttps(tls.server.socketFactory, false)
                target.start(ipv4Loopback, 0)
                val lookups = CopyOnWriteArrayList<String>()
                val connects = CopyOnWriteArrayList<InetSocketAddress>()
                val client = tls.clientBuilder()
                    .hostnameVerifier { hostname, _ -> hostname == "localhost" || hostname == host }
                    .eventListener(recordConnections(connects))
                    .dns(fixtureDns {
                        lookups += it
                        listOf(ipv4Loopback)
                    })
                    .build()
                val url = "https://localhost:${origin.port}/start"
                for (destination in listOf("10.0.0.1", "[::ffff:127.0.0.1]", host)) {
                    origin.enqueue(MockResponse().setResponseCode(302)
                        .setHeader("Location", "https://$destination:${target.port}/feed?token=fixture-secret"))
                    assertBlocked(SubscriptionFetcher.fetchSubscription(url, "sub", "Imported", directClient = client))
                }
                assertEquals(listOf(host), lookups)
                assertEquals(3, origin.requestCount)
                assertTrue(connects.isNotEmpty())
                assertTrue(connects.all { it.port == origin.port })
                assertEquals(0, target.requestCount)
            }
        }
    }

    @Test
    fun loopbackHttpAndHttpsReachLocalPanelsWithoutConsultingDns() = runBlocking {
        val tls = LocalTestTls()
        val client = tls.clientBuilder()
            .hostnameVerifier { hostname, _ -> hostname in listOf("localhost", "127.0.0.1") }
            .dns(fixtureDns { error("Canonical loopback must not reach DNS") })
            .build()
        for (scheme in listOf("http", "https")) {
            MockWebServer().use { server ->
                if (scheme == "https") server.useHttps(tls.server.socketFactory, false)
                server.start(ipv4Loopback, 0)
                for (address in listOf("localhost", "127.0.0.1")) {
                    server.enqueue(MockResponse().setBody(feed))
                    val url = "$scheme://$address:${server.port}/feed"
                    val result = SubscriptionFetcher.fetchSubscription(url, "sub", "Imported", directClient = client)
                    assertTrue(result.error, result.success)
                }
                assertEquals(2, server.requestCount)
            }
        }
        MockWebServer().use { server ->
            server.start(ipv6Loopback, 0)
            server.enqueue(MockResponse().setBody(feed))
            val url = "http://[::1]:${server.port}/feed"
            val result = SubscriptionFetcher.fetchSubscription(url, "sub", "Imported", directClient = client)
            assertTrue(result.error, result.success)
            assertEquals(1, server.requestCount)
        }
    }

    private fun assertBlocked(result: SubscriptionFetchResult) {
        assertFalse(result.success)
        assertEquals(reason, result.inputFailure)
        assertEquals(reason.message, result.error)
    }

    private fun clientBuilder(connects: MutableList<InetSocketAddress>): OkHttpClient.Builder =
        OkHttpClient.Builder().eventListener(recordConnections(connects))

    private fun fixtureDns(resolve: (String) -> List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = resolve(hostname)
    }

    private fun recordConnections(connects: MutableList<InetSocketAddress>): EventListener = object : EventListener() {
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            connects += inetSocketAddress
        }
    }

    private fun ipv4(vararg octets: Int): InetAddress =
        InetAddress.getByAddress(ByteArray(octets.size) { octets[it].toByte() })
}
