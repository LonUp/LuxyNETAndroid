package com.example

import com.example.core.ExitCountryVerifier
import com.example.core.SubscriptionFetcher
import com.example.core.TunnelLeakChecker
import com.example.core.VpnMode
import com.example.core.VpnPosture
import com.example.data.model.ErrorCategory
import com.example.xraycore.SocksProxiedDns
import com.example.xraycore.TunnelConnectivityCheck
import com.example.xraycore.XrayEngine
import com.example.xraycore.VerificationEndpoint
import com.example.xraycore.VerificationSocketFactory
import com.example.xraycore.VerificationTransport
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TunnelVerificationAndLeakTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test
    fun socksDnsQueriesAAndAaaaThroughLiteralProxyTargetsAndUsesFallbackResolver() {
        FakeSocksDnsProxy(failPrimaryDns = true).use { fakeProxy ->
            val addresses = VerificationSocketFactory(fakeProxy.endpoint).use {
                SocksProxiedDns(it, timeoutMs = 2_000).lookup("verification.example")
            }
            fakeProxy.awaitConnections(4)

            assertEquals(setOf("1.1.1.1", "8.8.8.8"), fakeProxy.destinations.map { it.first }.toSet())
            assertTrue(fakeProxy.destinations.all { it.second == 53 })
            assertEquals(
                setOf("203.0.113.10", InetAddress.getByName("2001:db8::10").hostAddress),
                addresses.map { it.hostAddress }.toSet()
            )
        }
    }

    @Test
    fun socksDnsFailureNeverFallsBackToSystemDns() {
        FakeSocksDnsProxy(closeDnsConnection = true).use { fakeProxy ->
            val failure = VerificationSocketFactory(fakeProxy.endpoint).use {
                runCatching { SocksProxiedDns(it, timeoutMs = 2_000).lookup("localhost") }.exceptionOrNull()
            }
            fakeProxy.awaitConnections(4)

            assertTrue(failure is UnknownHostException)
            assertEquals(
                listOf("1.1.1.1", "8.8.8.8", "1.1.1.1", "8.8.8.8"),
                fakeProxy.destinations.map { it.first }
            )
        }
    }

    @Test
    fun connectivityCheckReportsReachabilityAndOnlyClaimsSocksDnsVerification() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        val result = directVerificationTransport().use {
            TunnelConnectivityCheck(
                endpoints = listOf(server.url("/generate_204").toString()),
                overallTimeoutMs = 2_000L,
                callTimeoutMs = 1_500L
            ).check(it)
        }

        assertTrue(result.reachable)
        assertNotNull(result.latencyMs)
        assertEquals(ErrorCategory.NONE, result.errorCategory)
        assertFalse(result.proxiedDnsResolved)
    }

    @Test
    fun exitVerificationAlwaysFetchesFreshEvidenceForTheCurrentTransport() = runBlocking {
        val verifier = ExitCountryVerifier(endpoints = listOf(server.url("/ip").toString()))
        val addresses = listOf("203.0.113.7", "203.0.113.8", "203.0.113.9")
        addresses.forEach { server.enqueue(MockResponse().setBody("$it\n")) }
        directVerificationTransport().use { first ->
            assertEquals(addresses[0], verifier.verifyExit(first)?.exitIp)
            assertEquals(addresses[1], verifier.verifyExit(first)?.exitIp)
        }
        directVerificationTransport().use { afterHandoff ->
            assertEquals(addresses[2], verifier.verifyExit(afterHandoff)?.exitIp)
        }
        assertEquals(addresses.size, server.requestCount)
    }

    @Test
    fun leakCheckerDistinguishesSuccessfulSocksDnsFromAndroidPosture() = runBlocking {
        directVerificationTransport().use { transport ->
            val bothObserved = TunnelLeakChecker(dnsProbe = { true }).checkObserved(
                transport, VpnPosture(true, true), VpnMode(true, false), proxiedDnsResolved = false
            )
            assertTrue(bothObserved.proxiedDnsResolved)
            assertEquals(true, bothObserved.vpnDnsOnly)
            assertEquals(true, bothObserved.dualStackRoutesPresent)
            assertTrue(bothObserved.detail.contains("Always-on VPN is enabled"))
            assertTrue(bothObserved.detail.contains("VPN lockdown is disabled"))
            assertTrue(bothObserved.detail.contains("does not assert system-wide leak protection"))
            assertTrue(bothObserved.detail.contains("Route presence does not verify that all IPv6 traffic is tunneled or blocked."))
            assertTrue(bothObserved.detail.contains("Local and direct traffic policy is not checked."))

            val missingVpnDnsPosture = TunnelLeakChecker(dnsProbe = { true }).checkObserved(
                transport, VpnPosture(false, false), VpnMode(false, true), proxiedDnsResolved = false
            )
            assertTrue(missingVpnDnsPosture.proxiedDnsResolved)
            assertEquals(false, missingVpnDnsPosture.vpnDnsOnly)
            assertEquals(false, missingVpnDnsPosture.dualStackRoutesPresent)
            assertTrue(missingVpnDnsPosture.detail.contains("Always-on VPN is disabled"))
            assertTrue(missingVpnDnsPosture.detail.contains("VPN lockdown is enabled"))

            val failedDns = TunnelLeakChecker(dnsProbe = { false }).checkObserved(
                transport, VpnPosture(true, true), VpnMode(false, false), proxiedDnsResolved = false
            )
            assertFalse(failedDns.proxiedDnsResolved)
            assertEquals(true, failedDns.vpnDnsOnly)
        }
    }

    @Test
    fun unavailableVpnPostureDoesNotClaimLeakProtection() = runBlocking {
        val result = directVerificationTransport().use {
            TunnelLeakChecker(dnsProbe = { true }).checkObserved(it, null, null, proxiedDnsResolved = false)
        }
        assertTrue(result.proxiedDnsResolved)
        assertNull(result.vpnDnsOnly)
        assertNull(result.dualStackRoutesPresent)
        assertTrue(result.detail.contains("VPN platform posture is unavailable"))
        assertTrue(result.detail.contains("Always-on and lockdown settings are unavailable"))
    }

    @Test
    fun listenersRejectNoAuthAndCrossAttemptCredentials() {
        FakeSocksDnsProxy().use { first ->
            FakeSocksDnsProxy().use { second ->
                assertNotEquals(first.endpoint.port, second.endpoint.port)
                assertNotEquals(first.endpoint.username, second.endpoint.username)
                assertNotEquals(first.endpoint.password, second.endpoint.password)
                first.endpoint.requireReady()
                second.endpoint.requireReady()
                Socket(Proxy.NO_PROXY).use { socket ->
                    socket.soTimeout = 2_000
                    socket.connect(InetSocketAddress("127.0.0.1", first.endpoint.port), 1_000)
                    socket.getOutputStream().write(byteArrayOf(5, 1, 0))
                    assertEquals(0x05ff, DataInputStream(socket.getInputStream()).readUnsignedShort())
                }
                val wrongAttempt = VerificationEndpoint(first.endpoint.port, second.endpoint.username, second.endpoint.password)
                assertTrue(runCatching { wrongAttempt.requireReady() }.exceptionOrNull() is IOException)
            }
        }
    }

    @Test
    fun authenticatedTransportCarriesBothDnsAndHttpAndCannotBeReusedAfterClose() = runBlocking {
        FakeSocksDnsProxy().use { proxy ->
            val check = TunnelConnectivityCheck(endpoints = listOf("http://verification.example:8080/check"))
            val transport = VerificationTransport(proxy.endpoint)
            transport.use {
                val result = check.check(it)
                assertTrue(result.reachable)
                assertTrue(result.proxiedDnsResolved)
                proxy.awaitConnections(3)
                assertEquals(2, proxy.destinations.count { (_, port) -> port == 53 })
                assertEquals("203.0.113.10" to 8080, proxy.destinations.last())
            }
            assertFalse(check.check(transport).reachable)
            assertEquals(3, proxy.destinations.size)
        }
    }

    @Test
    fun subscriptionUsesTheAuthenticatedAttemptRatherThanTheDirectServer() = runBlocking {
        val body = "socks://proxy.example.test:1080#Proxied"
        FakeSocksDnsProxy(httpPort = server.port, httpReply = { output, _ ->
            output.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
        }).use { proxy ->
            val url = server.url("/subscription").newBuilder().host("127.0.0.1").build().toString()
            val result = SubscriptionFetcher.fetchSubscription(url, "sub", "Imported", endpoint = proxy.endpoint)
            assertTrue(result.success)
            assertEquals("proxy.example.test", result.report.nodes.single().address)
            assertEquals(listOf("127.0.0.1" to server.port), proxy.destinations)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun retiringTheAttemptCancelsAnInProgressFetchWithoutDirectRetry() = runBlocking {
        val requested = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Int>()
        FakeSocksDnsProxy(httpPort = server.port, httpReply = { _, input ->
            requested.complete(Unit)
            disconnected.complete(input.read())
        }).use { proxy ->
            val url = server.url("/subscription").newBuilder().host("127.0.0.1").build().toString()
            val pending = async {
                SubscriptionFetcher.fetchSubscription(url, "sub", "Imported", endpoint = proxy.endpoint)
            }
            withTimeout(5_000) {
                requested.await()
                proxy.endpoint.retire()
                val result = pending.await()
                assertFalse(result.success)
                assertEquals("VPN stopped during subscription refresh", result.error)
                assertEquals(-1, disconnected.await())
            }
            assertEquals(1, proxy.destinations.size)
            assertEquals(0, server.requestCount)
        }
    }


    @Test
    fun parsesAndSumsOnlyProxyOutboundTrafficStats() {
        val stats = """
            proxy-out,downlink,100;
            proxy-out,uplink,40;
            direct-out,downlink,900;
            proxy-out,downlink,200;
            proxy-out,uplink,60;
            proxy-out,unknown,30;
            proxy-out,downlink,not-a-number
        """.trimIndent()

        assertEquals(300L to 100L, XrayEngine.parseOutboundTrafficStats(stats))
        assertEquals(0L to 0L, XrayEngine.parseOutboundTrafficStats(null))
    }

    /** Minimal local SOCKS5 tunnel endpoint that emulates DNS-over-TCP without external networking. */
    internal class FakeSocksDnsProxy(
        private val failPrimaryDns: Boolean = false,
        private val closeDnsConnection: Boolean = false,
        private val httpPort: Int = 8080,
        private val httpReply: (DataOutputStream, DataInputStream) -> Unit = { output, _ ->
            output.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
        },
        private val tunnel: ((Socket) -> Unit)? = null,
        private val dnsAddresses: (Int) -> List<ByteArray> = { type ->
            when (type) {
                1 -> listOf(byteArrayOf(203.toByte(), 0, 113, 10))
                28 -> listOf(InetAddress.getByName("2001:db8::10").address)
                else -> throw AssertionError("Unexpected DNS type $type")
            }
        }
    ) : Closeable {
        val endpoint = VerificationEndpoint.allocate()
        private val listener = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(VerificationEndpoint.HOST, endpoint.port))
            soTimeout = 5_000
        }
        private val executor = Executors.newSingleThreadExecutor()
        private val handledConnections = LinkedBlockingQueue<Unit>()
        val destinations = CopyOnWriteArrayList<Pair<String, Int>>()
        val dnsQuestions = CopyOnWriteArrayList<Pair<String, Int>>()

        init {
            executor.execute {
                try {
                    while (!listener.isClosed) {
                        listener.accept().use { client ->
                            try {
                                handleConnection(client)
                            } catch (_: java.io.EOFException) {
                                // The readiness check only authenticates; it never sends CONNECT.
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Closing the fixture ends its accept loop.
                }
            }
        }

        fun awaitConnections(count: Int) {
            repeat(count) {
                assertNotNull("SOCKS proxy did not receive the expected CONNECT requests",
                    handledConnections.poll(5, TimeUnit.SECONDS))
            }
        }

        private fun handleConnection(socket: Socket) {
            socket.soTimeout = 3_000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            val version = input.readUnsignedByte()
            val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
            if (version != 5) throw AssertionError("Expected SOCKS5 handshake")
            if (2.toByte() !in methods) {
                output.write(byteArrayOf(5, 0xff.toByte()))
                return
            }
            output.write(byteArrayOf(5, 2))
            assertEquals(1, input.readUnsignedByte())
            val user = ByteArray(input.readUnsignedByte()).also(input::readFully).decodeToString()
            val pass = ByteArray(input.readUnsignedByte()).also(input::readFully).decodeToString()
            val accepted = user == endpoint.username && pass == endpoint.password
            output.write(byteArrayOf(1, if (accepted) 0 else 0xff.toByte()))
            output.flush()
            if (!accepted) return

            input.readUnsignedByte() // version
            input.readUnsignedByte() // CONNECT
            input.readUnsignedByte() // reserved
            val addressType = input.readUnsignedByte()
            val address = when (addressType) {
                1 -> ByteArray(4).also(input::readFully)
                4 -> ByteArray(16).also(input::readFully)
                3 -> ByteArray(input.readUnsignedByte()).also(input::readFully)
                else -> throw AssertionError("Unexpected SOCKS address type: $addressType")
            }
            val remotePort = input.readUnsignedShort()
            val destination = if (addressType == 1 || addressType == 4) {
                InetAddress.getByAddress(address).hostAddress
            } else {
                String(address, Charsets.US_ASCII)
            }
            destinations.add(destination to remotePort)
            output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
            handledConnections.add(Unit)

            if (remotePort == httpPort) {
                if (tunnel != null) {
                    tunnel.invoke(socket)
                    return
                }
                val request = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                while (!request.readLine().isNullOrEmpty()) Unit
                httpReply(output, input)
                return
            }
            if (closeDnsConnection) return
            val primaryFailed = failPrimaryDns && destination == "1.1.1.1"
            if (primaryFailed) return

            val queryLength = input.readUnsignedShort()
            val query = ByteArray(queryLength).also(input::readFully)
            val response = dnsAnswer(query)
            output.writeShort(response.size)
            output.write(response)
            output.flush()
        }

        private fun dnsAnswer(query: ByteArray): ByteArray {
            var offset = 12
            val labels = mutableListOf<String>()
            while (true) {
                val length = query[offset].toInt() and 0xff
                offset += 1
                if (length == 0) break
                labels += String(query, offset, length, Charsets.US_ASCII)
                offset += length
            }
            val type = ((query[offset].toInt() and 0xff) shl 8) or (query[offset + 1].toInt() and 0xff)
            dnsQuestions += labels.joinToString(".") to type
            val addresses = dnsAddresses(type)
            val response = ByteArrayOutputStream().apply {
                val headerAndQuestion = query.copyOf().apply {
                    this[2] = 0x81.toByte()
                    this[3] = 0x80.toByte()
                    this[6] = 0
                    this[7] = addresses.size.toByte()
                    this[8] = 0
                    this[9] = 0
                    this[10] = 0
                    this[11] = 0
                }
                write(headerAndQuestion)
                val answer = DataOutputStream(this)
                for (address in addresses) {
                    answer.writeShort(0xc00c)
                    answer.writeShort(type)
                    answer.writeShort(1)
                    answer.writeInt(60)
                    answer.writeShort(address.size)
                    answer.write(address)
                }
                answer.flush()
            }.toByteArray()
            return response
        }

        override fun close() {
            runCatching { listener.close() }
            executor.shutdownNow()
            executor.awaitTermination(1, TimeUnit.SECONDS)
        }
    }
}
