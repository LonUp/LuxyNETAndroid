package com.example.core

import com.example.xraycore.VerificationTransport
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response

internal enum class DiagnosticMode { DIRECT, VPN }

internal sealed interface DiagnosticResult {
    data object NoValidatedNetwork : DiagnosticResult
    data object NoVerifiedTunnel : DiagnosticResult
    data object RouteChanged : DiagnosticResult
    data object Unreachable : DiagnosticResult
    data object Cancelled : DiagnosticResult

    data class Measured(
        val latencyMs: Long,
        val exit: ExitCountryVerifier.ExitVerificationResult? = null,
        val download: DownloadSample? = null
    ) : DiagnosticResult
}

internal data class DownloadSample(val bytes: Long, val elapsedNanos: Long) {
    val megabitsPerSecond: Double get() = bytes * 8_000.0 / elapsedNanos
}

/** Diagnostics are invoked explicitly; neither route can be replaced once a test is admitted. */
internal class NetworkDiagnostics(
    private val physicalRoute: () -> PhysicalDiagnosticRoute?,
    private val vpnRoute: suspend () -> VpnDiagnosticRoute?,
    private val exitVerifier: ExitCountryVerifier = ExitCountryVerifier(),
    checkUrl: String = "https://cp.cloudflare.com/generate_204",
    downloadUrl: String = "https://speed.cloudflare.com/__down?bytes=1048576",
    private val clientBuilder: () -> OkHttpClient.Builder = { OkHttpClient.Builder() },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onResult: (DiagnosticMode, DiagnosticResult) -> Unit = { _, _ -> }
) {
    private val checkUrl = checkUrl.toHttpUrl().apply { require(isHttps) }
    private val downloadUrl = downloadUrl.toHttpUrl().apply { require(isHttps) }

    suspend fun run(mode: DiagnosticMode): DiagnosticResult = withContext(dispatcher) {
        when (mode) {
            DiagnosticMode.DIRECT -> direct()
            DiagnosticMode.VPN -> vpn()
        }.also { onResult(mode, it) }
    }

    private suspend fun direct(): DiagnosticResult {
        val route = physicalRoute() ?: return DiagnosticResult.NoValidatedNetwork
        return route.use {
            val changes = flow { route.changed.await(); emit(Unit) }
            checkOwnedRoute(changes, route::isCurrent) {
                val client = clientBuilder().proxy(Proxy.NO_PROXY)
                    .dns(route.dns).socketFactory(route.sockets)
                    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                    .callTimeout(CHECK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .build()
                try {
                    latency(client)?.let { DiagnosticResult.Measured(it) } ?: DiagnosticResult.Unreachable
                } finally {
                    client.dispatcher.cancelAll()
                    client.connectionPool.evictAll()
                    client.dispatcher.executorService.shutdown()
                }
            }
        }
    }

    private suspend fun vpn(): DiagnosticResult {
        val route = vpnRoute() ?: return DiagnosticResult.NoVerifiedTunnel
        return checkOwnedRoute(route.changes, route::isCurrent) {
            VerificationTransport(route.endpoint, clientBuilder()).use { transport ->
                val latency = latency(transport.client(CHECK_TIMEOUT_MS))
                    ?: return@checkOwnedRoute DiagnosticResult.Unreachable
                if (!route.isCurrent()) return@checkOwnedRoute DiagnosticResult.RouteChanged
                val exit = exitVerifier.verifyExit(transport)
                if (!route.isCurrent()) return@checkOwnedRoute DiagnosticResult.RouteChanged
                val download = withTimeoutOrNull(DOWNLOAD_TIMEOUT_MS) {
                    // HTTP/1.1 keeps body reads demand-driven even if a server ignores Range.
                    val sampleClient = transport.client(DOWNLOAD_TIMEOUT_MS).newBuilder()
                        .protocols(listOf(Protocol.HTTP_1_1))
                        .build()
                    download(sampleClient)
                }
                DiagnosticResult.Measured(latency, exit, download)
            }
        }
    }

    private suspend fun latency(client: OkHttpClient): Long? {
        val request = Request.Builder().url(checkUrl).header("Cache-Control", "no-cache").build()
        val start = System.nanoTime()
        return client.newCall(request).consume { response ->
            if (response.code == 204) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) else null
        }
    }

    private suspend fun download(client: OkHttpClient): DownloadSample? {
        val request = Request.Builder().url(downloadUrl)
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-cache")
            .header("Range", "bytes=0-${DOWNLOAD_LIMIT_BYTES - 1}")
            .build()
        val call = client.newCall(request)
        val started = System.nanoTime()
        return call.consume { response ->
            if (!response.isSuccessful) return@consume null
            val stream = response.body?.byteStream() ?: return@consume null
            val buffer = ByteArray(8192)
            var bytes = 0L
            while (bytes < DOWNLOAD_LIMIT_BYTES) {
                val remaining = (DOWNLOAD_LIMIT_BYTES - bytes).coerceAtMost(buffer.size.toLong()).toInt()
                val read = stream.read(buffer, 0, remaining)
                if (read == -1) break
                bytes += read
            }
            val elapsed = (System.nanoTime() - started).coerceAtLeast(1L)
            // Cancel before closing the body so OkHttp does not drain extra bytes to reuse the socket.
            if (bytes == DOWNLOAD_LIMIT_BYTES) call.cancel()
            if (bytes > 0) DownloadSample(bytes, elapsed) else null
        }
    }

    private suspend fun <T> Call.consume(read: (Response) -> T?): T? =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { if (continuation.isActive) read(it) else null }
                    } catch (_: IOException) {
                        null
                    }
                    if (continuation.isActive) continuation.resume(result)
                }
            })
        }

    private suspend fun checkOwnedRoute(
        changes: Flow<Unit>,
        isCurrent: () -> Boolean,
        check: suspend () -> DiagnosticResult
    ): DiagnosticResult = coroutineScope {
        if (!isCurrent()) return@coroutineScope DiagnosticResult.RouteChanged
        val changed = async(start = CoroutineStart.UNDISPATCHED) { changes.first() }
        val result = async { if (isCurrent()) check() else DiagnosticResult.RouteChanged }
        try {
            select<DiagnosticResult> {
                changed.onAwait {
                    result.cancel()
                    DiagnosticResult.RouteChanged
                }
                result.onAwait { if (!changed.isCompleted && isCurrent()) it else DiagnosticResult.RouteChanged }
            }
        } finally {
            changed.cancel()
        }
    }

    companion object {
        const val DOWNLOAD_LIMIT_BYTES = 1_048_576L
        const val DOWNLOAD_TIMEOUT_MS = 8_000L
        private const val CHECK_TIMEOUT_MS = 4_000L
    }
}
