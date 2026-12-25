package com.example.core

import com.example.xraycore.VerificationEndpoint
import com.example.xraycore.VerificationTransport
import com.example.xraycore.VpnSocketProtector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class SubscriptionFetchResult(
    val success: Boolean,
    val report: BatchParseReport = BatchParseReport(emptyList(), 0, 0, emptyList()),
    val error: String? = null,
    val inputFailure: SubscriptionInputFailure? = null,
    /** Quota reported through `subscription-userinfo`, null when the panel omits it. */
    val userInfo: SubscriptionUserInfo? = null,
    /** Panel-supplied name (`profile-title`), usually base64-prefixed. */
    val profileTitle: String? = null
)

object SubscriptionFetcher {
    private const val FETCH_TIMEOUT_MS = 25_000L
    /**
     * `profile-title` is either plain UTF-8 or `base64:<payload>`; panels are inconsistent about
     * padding, so decoding is tolerant and falls back to the raw string.
     */
    private fun decodePanelTitle(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        if (!value.startsWith("base64:", ignoreCase = true)) return value
        val payload = value.substringAfter(':').trim()
        return runCatching {
            String(Base64Compat.decode(payload), Charsets.UTF_8).trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private val directClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .socketFactory(VpnSocketProtector.createProtectedSocketFactory())
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .forSubscriptions(Dns.SYSTEM)
    }

    internal suspend fun fetchSubscription(
        url: String,
        subscriptionId: String,
        groupName: String,
        userAgent: String = "LuxyVPN",
        topNLimit: Int = 0,
        endpoint: VerificationEndpoint? = null
    ): SubscriptionFetchResult = withContext(Dispatchers.IO) {
        val cleanUrl = try {
            SubscriptionUrlPolicy.normalizeInput(url)
        } catch (failure: SubscriptionInputException) {
            return@withContext SubscriptionFetchResult(false, error = failure.reason.message, inputFailure = failure.reason)
        }
        val request = Request.Builder().url(cleanUrl).header("User-Agent", userAgent.ifBlank { "LuxyVPN" }).build()
        if (endpoint == null) return@withContext fetch(directClient, request, subscriptionId, groupName, topNLimit)

        val retired = SubscriptionFetchResult(false, error = "VPN stopped during subscription refresh")
        if (endpoint.retired.isCompleted) return@withContext retired
        VerificationTransport(endpoint).use { transport ->
            val baseClient = transport.client(FETCH_TIMEOUT_MS)
            val client = baseClient.newBuilder().forSubscriptions(baseClient.dns)
            coroutineScope {
                val fetching = async { fetch(client, request, subscriptionId, groupName, topNLimit) }
                select {
                    endpoint.retired.onAwait {
                        fetching.cancel()
                        retired
                    }
                    fetching.onAwait { if (endpoint.retired.isCompleted) retired else it }
                }
            }
        }
    }

    private fun OkHttpClient.Builder.forSubscriptions(dns: Dns): OkHttpClient =
        dns(SubscriptionUrlPolicy.validatingDns(dns))
            .followRedirects(false).followSslRedirects(false)
            .addInterceptor(SubscriptionRedirectInterceptor).build()

    private suspend fun fetch(
        client: OkHttpClient, request: Request, subscriptionId: String, groupName: String, topNLimit: Int
    ): SubscriptionFetchResult = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                val redirect = e as? SubscriptionRedirectException
                continuation.resume(SubscriptionFetchResult(
                    false,
                    error = redirect?.message ?: "Subscription request failed. Check your network and URL",
                    inputFailure = redirect?.inputFailure
                ))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        parseResponse(it, subscriptionId, groupName, topNLimit) {
                            if (call.isCanceled() || !continuation.isActive) throw IOException("Request cancelled")
                        }
                    }
                } catch (_: ImportTooLargeException) {
                    SubscriptionFetchResult(false, error = ImportInput.TOO_LARGE, inputFailure = SubscriptionInputFailure.TOO_LARGE)
                } catch (_: Exception) {
                    SubscriptionFetchResult(false, error = "Could not read subscription response")
                }
                if (continuation.isActive) continuation.resume(result)
            }
        })
    }

    private fun parseResponse(
        response: Response,
        subscriptionId: String,
        groupName: String,
        topNLimit: Int,
        checkCancelled: () -> Unit
    ): SubscriptionFetchResult {
        if (!response.isSuccessful) {
            return SubscriptionFetchResult(false, error = "Subscription returned HTTP ${response.code}")
        }
        val body = response.body
        if ((body?.contentLength() ?: 0L) > ImportInput.MAX_BYTES) throw ImportTooLargeException()
        val text = body?.byteStream()?.use(ImportInput::readText).orEmpty()
        val report = ProxyUriParser.parseBatchWithReport(text, subscriptionId, groupName, topNLimit, checkCancelled)
        val success = report.nodes.isNotEmpty()
        return SubscriptionFetchResult(
            success = success,
            report = report,
            error = if (success) null else (report.failures.firstOrNull() as? ImportFailure.Message)?.text
                ?: "No supported stable Xray servers in subscription",
            inputFailure = SubscriptionInputFailure.TOO_LARGE.takeIf { ImportFailure.Message(ImportInput.TOO_LARGE) in report.failures },
            userInfo = SubscriptionUserInfo.parse(response.header("subscription-userinfo")),
            profileTitle = response.header("profile-title")?.let(::decodePanelTitle)
        )
    }
}

private class SubscriptionRedirectException(message: String, val inputFailure: SubscriptionInputFailure? = null) :
    IOException(message)

/** Follow validated GET redirects in one cancellable call, sharing the request deadline. */
internal object SubscriptionRedirectInterceptor : Interceptor {
    private const val MAX_REDIRECTS = 5
    private val redirectCodes = setOf(300, 301, 302, 303, 307, 308)

    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        var redirects = 0
        while (true) {
            if (chain.call().isCanceled()) throw IOException("Subscription request cancelled")
            val response = chain.proceed(request)
            val location = response.header("Location")
            if (response.code !in redirectCodes || location == null) return response
            response.close()

            if (redirects == MAX_REDIRECTS) throw SubscriptionRedirectException("Too many subscription redirects")
            val nextUrl = request.url.resolve(location)
                ?: throw SubscriptionRedirectException("Invalid subscription redirect URL", SubscriptionInputFailure.INVALID_URL)
            val policyFailure = SubscriptionUrlPolicy.rejectionFailure(nextUrl)
            if ((request.url.isHttps && !nextUrl.isHttps) || policyFailure != null) {
                val reason = policyFailure ?: SubscriptionInputFailure.HTTPS_REQUIRED
                throw SubscriptionRedirectException(reason.message, reason)
            }
            request = request.newBuilder().url(nextUrl).build()
            redirects++
        }
    }
}
