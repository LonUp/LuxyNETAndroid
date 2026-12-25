package com.example.core

import com.example.TunnelVerificationAndLeakTest.FakeSocksDnsProxy
import com.example.xraycore.VerificationEndpoint
import java.io.EOFException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NetworkDiagnosticsTest {
    private lateinit var server: MockWebServer
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private lateinit var rootUrl: String
    private val tls = LocalTestTls()

    @Before fun setUp() {
        server = MockWebServer().apply {
            useHttps(tls.server.socketFactory, false)
            start(loopback, 0)
        }
        rootUrl = "https://diagnostics.test:${server.port}"
    }

    @After fun tearDown() {
        server.shutdown()
    }

    @Test fun directUsesOwnedDnsAndSocketExactlyAndNeverUsesTheVpnEndpoint() = runBlocking {
        val physical = PhysicalFixture()
        server.enqueue(MockResponse().setResponseCode(204))
        val result = diagnostics(
            direct = { physical.capture() }, vpn = { error("Direct check looked up a tunnel") }
        ).run(DiagnosticMode.DIRECT) as DiagnosticResult.Measured

        assertTrue(result.latencyMs >= 0L)
        assertNull(result.exit)
        assertNull(result.download)
        assertEquals(listOf("diagnostics.test"), physical.lookups)
        assertEquals(listOf(loopback), physical.dials)
        assertEquals("/check", server.takeRequest(1, TimeUnit.SECONDS)?.path)
        assertTrue(physical.released.isCompleted)
    }

    @Test fun refusalDoesNotOpenAnyTransportOrRetryOnTheOtherPath() = runBlocking {
        val directResult = diagnostics(vpn = { error("Unexpected tunnel lookup") }).run(DiagnosticMode.DIRECT)
        assertEquals(DiagnosticResult.NoValidatedNetwork, directResult)
        val vpnResult = diagnostics(direct = { error("Unexpected physical lookup") }).run(DiagnosticMode.VPN)
        assertEquals(DiagnosticResult.NoVerifiedTunnel, vpnResult)
        assertEquals(0, server.requestCount)
    }

    @Test fun injectedPlaintextEndpointsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            NetworkDiagnostics({ null }, { null }, checkUrl = "http://127.0.0.1/check")
        }
        assertThrows(IllegalArgumentException::class.java) {
            NetworkDiagnostics({ null }, { null }, downloadUrl = "http://127.0.0.1/sample")
        }
    }

    @Test fun directRefusesRedirectsAndRequiresAnActual204() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "$rootUrl/redirect"))
        val result = diagnostics(direct = PhysicalFixture()::capture).run(DiagnosticMode.DIRECT)
        assertEquals(DiagnosticResult.Unreachable, result)
        assertEquals(1, server.requestCount)
    }

    @Test fun physicalHandoffCancelsTheOutstandingCallAndReleasesTheRoute() = runBlocking {
        val physical = PhysicalFixture()
        val received = CompletableDeferred<String?>()
        val cancelled = CompletableDeferred<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                received.complete(request.path)
                return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
        }
        val result = async { diagnostics(direct = physical::capture, cancelled = cancelled).run(DiagnosticMode.DIRECT) }

        withTimeout(3_000) {
            assertEquals("/check", received.await())
            physical.changed.complete(Unit)
            assertEquals(DiagnosticResult.RouteChanged, result.await())
            assertEquals("/check", cancelled.await())
            physical.released.await()
        }
        assertEquals(listOf("diagnostics.test"), physical.lookups)
        assertEquals(listOf(loopback), physical.dials)
        assertEquals(1, server.requestCount)
    }

    @Test fun vpnChecksHttpsAndExitAndCapsAnOversizedDownloadThroughAuthenticatedSocks() = runBlocking {
        val requested = CopyOnWriteArrayList<String>()
        val ranges = CopyOnWriteArrayList<String>()
        val limit = NetworkDiagnostics.DOWNLOAD_LIMIT_BYTES
        val offered = limit + 64 * 1024
        proxy { socket, request, headers ->
            requested += request
            when (request) {
                "/check" -> socket.reply("204 No Content")
                "/exit" -> socket.reply("200 OK", "ip=198.51.100.27\nloc=DE\n".toByteArray())
                "/sample" -> {
                    ranges += checkNotNull(headers["range"])
                    assertEquals("identity", headers["accept-encoding"])
                    socket.reply("200 OK", ByteArray(offered.toInt()))
                }
                else -> error("Unexpected request $request")
            }
        }.use { proxy ->
            val result = diagnostics(
                direct = { error("Tunnel looked up a physical network") },
                vpn = { VpnDiagnosticRoute(41L, proxy.endpoint, emptyFlow()) { true } }
            ).run(DiagnosticMode.VPN) as DiagnosticResult.Measured

            assertTrue(result.latencyMs >= 0L)
            assertEquals(ExitCountryVerifier.ExitVerificationResult("198.51.100.27", "DE"), result.exit)
            val sample = checkNotNull(result.download)
            assertEquals(limit, sample.bytes)
            assertTrue(sample.elapsedNanos > 0L && sample.megabitsPerSecond > 0.0)
            assertEquals(listOf("bytes=0-1048575"), ranges)
            assertEquals(listOf("/check", "/exit", "/sample"), requested)
            assertEquals(
                List(3) { listOf("1.1.1.1" to 53, "1.1.1.1" to 53, "203.0.113.10" to server.port) }.flatten(),
                proxy.destinations.toList()
            )
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun wrongAttemptCredentialsFailWithoutDirectFallback() = runBlocking {
        proxy { _, _, _ -> error("SOCKS server accepted mismatched credentials") }.use { proxy ->
            val wrongEndpoint = VerificationEndpoint(proxy.endpoint.port, proxy.endpoint.username, "another attempt")
            assertEquals(
                DiagnosticResult.Unreachable,
                diagnostics(
                    direct = { error("Tunnel tried direct") },
                    vpn = { VpnDiagnosticRoute(7L, wrongEndpoint, emptyFlow()) { true } }
                ).run(DiagnosticMode.VPN)
            )
            assertTrue(proxy.destinations.isEmpty())
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun attemptRetirementWhileReadingSampleCancelsSocksAndDiscardsAllMetrics() = runBlocking {
        cancelledSample(retireAttempt = true)
    }

    @Test fun tunnelReverificationOnTheSameAttemptCancelsSocksAndDiscardsAllMetrics() = runBlocking {
        cancelledSample(retireAttempt = false)
    }

    private suspend fun cancelledSample(retireAttempt: Boolean) = kotlinx.coroutines.coroutineScope {
        val reading = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<String>()
        val disconnected = CompletableDeferred<Int>()
        val routeChanges = MutableSharedFlow<Unit>(replay = 1)
        stalledSample(reading, disconnected).use { proxy ->
            val result = async {
                diagnostics(
                    vpn = { VpnDiagnosticRoute(8L, proxy.endpoint, routeChanges) { true } }, cancelled = cancelled
                ).run(DiagnosticMode.VPN)
            }
            withTimeout(3_000) {
                reading.await()
                if (retireAttempt) proxy.endpoint.retire() else routeChanges.emit(Unit)
                assertEquals(DiagnosticResult.RouteChanged, result.await())
                assertEquals("/sample", cancelled.await())
                assertEquals(-1, disconnected.await())
            }
            assertEquals(3, proxy.destinations.count { it.second == server.port })
        }
        assertEquals(0, server.requestCount)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun downloadDeadlineIsEightSecondsAndCancelsTheStillOpenSample() = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val reading = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<String>()
        val disconnected = CompletableDeferred<Int>()
        stalledSample(reading, disconnected).use { proxy ->
            val result = async {
                diagnostics(
                    vpn = { VpnDiagnosticRoute(8L, proxy.endpoint, emptyFlow()) { true } },
                    dispatcher = UnconfinedTestDispatcher(scheduler), cancelled = cancelled
                ).run(DiagnosticMode.VPN)
            }
            withTimeout(3_000) {
                reading.await()
                scheduler.advanceTimeBy(7_999)
                assertFalse(cancelled.isCompleted)
                assertFalse(result.isCompleted)
                scheduler.advanceTimeBy(1)
                scheduler.runCurrent()
                val measured = result.await() as DiagnosticResult.Measured
                assertEquals("DE", measured.exit?.countryCode)
                assertNull(measured.download)
                assertEquals("/sample", cancelled.await())
                assertEquals(-1, disconnected.await())
            }
        }
    }

    private fun stalledSample(reading: CompletableDeferred<Unit>, disconnected: CompletableDeferred<Int>) =
        proxy { socket, request, _ ->
            when (request) {
                "/check" -> socket.reply("204 No Content")
                "/exit" -> socket.reply("200 OK", "ip=198.51.100.27\nloc=DE\n".toByteArray())
                "/sample" -> {
                    socket.reply("200 OK", byteArrayOf(1), contentLength = 100L)
                    reading.complete(Unit)
                    disconnected.complete(socket.inputStream.read())
                }
                else -> error("Unexpected request $request")
            }
        }

    private fun proxy(handle: (SSLSocket, String, Map<String, String>) -> Unit) =
        FakeSocksDnsProxy(httpPort = server.port, tunnel = { underlying ->
            tls.accept(underlying).use { socket ->
                val reader = socket.inputStream.bufferedReader(Charsets.US_ASCII)
                val path = (reader.readLine() ?: throw EOFException()).split(' ')[1]
                val headers = buildMap {
                    while (true) {
                        val line = reader.readLine().orEmpty()
                        if (line.isEmpty()) break
                        put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
                    }
                }
                handle(socket, path, headers)
            }
        })

    private fun SSLSocket.reply(code: String, data: ByteArray = ByteArray(0), contentLength: Long = data.size.toLong()) {
        outputStream.write("HTTP/1.1 $code\r\nContent-Length: $contentLength\r\nConnection: close\r\n\r\n".toByteArray())
        outputStream.write(data)
        outputStream.flush()
    }

    private fun diagnostics(
        direct: () -> PhysicalDiagnosticRoute? = { null },
        vpn: suspend () -> VpnDiagnosticRoute? = { null },
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        cancelled: CompletableDeferred<String> = CompletableDeferred()
    ) = NetworkDiagnostics(
        direct, vpn, ExitCountryVerifier(endpoints = listOf("$rootUrl/exit")),
        checkUrl = "$rootUrl/check", downloadUrl = "$rootUrl/sample",
        dispatcher = dispatcher,
        clientBuilder = {
            tls.clientBuilder().eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    cancelled.complete(call.request().url.encodedPath)
                }
            })
        }
    )

    private inner class PhysicalFixture {
        val lookups = CopyOnWriteArrayList<String>()
        val dials = CopyOnWriteArrayList<InetAddress>()
        val changed = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        private val handle = 9L
        private val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback).also { lookups.add(hostname) }
        }
        private val sockets = object : SocketFactory() {
            override fun createSocket(): Socket = object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    dials.add((endpoint as java.net.InetSocketAddress).address)
                    super.connect(endpoint, timeout)
                }
            }
            override fun createSocket(host: String, port: Int): Socket = error("Unbound hostname")
            override fun createSocket(host: InetAddress, port: Int): Socket = error("Unexpected direct socket")
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
                error("Unbound hostname")
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
                error("Unexpected direct socket")
        }

        fun capture() = PhysicalDiagnosticRoute(handle, sockets, dns, changed, { handle }) { released.complete(Unit) }
    }

}

/** A disposable test key; the client still performs standard TLS validation and name checks. */
internal class LocalTestTls {
    private val material = checkNotNull(javaClass.getResourceAsStream("/diagnostics-test.pem"))
        .bufferedReader().use { it.readText() }
    private val keyBytes = Base64.getMimeDecoder().decode(material.substringAfter("-----BEGIN PRIVATE KEY-----")
        .substringBefore("-----END PRIVATE KEY-----"))
    private val cert = CertificateFactory.getInstance("X.509").generateCertificate(
        material.substringAfter("-----END PRIVATE KEY-----").trim().byteInputStream()
    )
    private val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("trust", cert)
    }
    private val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(keyStore)
    }.trustManagers.filterIsInstance<X509TrustManager>().single()
    val server: SSLContext = SSLContext.getInstance("TLS").apply {
        val password = charArrayOf()
        keyStore.setKeyEntry(
            "server", KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyBytes)), password, arrayOf(cert)
        )
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(keyStore, password)
        init(keys.keyManagers, null, null)
    }

    fun clientBuilder(): OkHttpClient.Builder {
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return OkHttpClient.Builder().sslSocketFactory(context.socketFactory, trust)
    }

    fun accept(socket: Socket): SSLSocket =
        (server.socketFactory.createSocket(socket, "diagnostics.test", socket.port, true) as SSLSocket).apply {
            useClientMode = false
        }
}
