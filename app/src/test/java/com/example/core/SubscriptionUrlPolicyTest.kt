package com.example.core

import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SubscriptionUrlPolicyTest {
    @Test
    fun policyPermitsOnlyCanonicalLoopbackOverHttp() {
        for (host in listOf("localhost", "127.0.0.1", "127.255.255.255", "[::1]", "[0:0:0:0:0:0:0:1]")) {
            assertNull(host, SubscriptionUrlPolicy.rejection("http://$host/feed"))
        }
        for (host in listOf("127.evil.com", "127.0.0.1.example", "127.0.0.256", "127.0.00.1",
            "127.1", "localhost.example", "localhost.", "[::2]", "128.0.0.1")) {
            assertEquals(host, "Subscription URL must use HTTPS", SubscriptionUrlPolicy.rejection("http://$host/feed"))
        }
        assertNull(SubscriptionUrlPolicy.rejection("https://127.evil.com/feed"))
    }

    @Test
    fun httpsRedirectsCannotDowngradeToPublicOrLoopbackHttp() {
        for (destination in listOf("http://public.example/feed", "http://[::1]/feed")) {
            val visited = mutableListOf<String>()
            val client = client(visited) { destination }
            val failure = assertThrows(IOException::class.java) {
                client.newCall(Request.Builder().url("https://provider.example/start").build()).execute().close()
            }
            assertEquals("Subscription URL must use HTTPS", failure.message)
            assertEquals(listOf("https://provider.example/start"), visited)
        }
    }

    @Test
    fun policyIsCheckedAfterEveryAllowedRedirect() {
        val visited = mutableListOf<String>()
        val client = client(visited) { url ->
            when (url.encodedPath) {
                "/start" -> "/intermediate"
                else -> "http://127.evil.com/feed"
            }
        }
        val failure = assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url("http://127.0.0.1/start").build()).execute().close()
        }
        assertEquals("Subscription URL must use HTTPS", failure.message)
        assertEquals(listOf("http://127.0.0.1/start", "http://127.0.0.1/intermediate"), visited)
    }

    @Test
    fun relativeRedirectsCanSucceedButLoopsStopAfterFiveHops() {
        val visited = mutableListOf<String>()
        val request = Request.Builder().url("https://provider.example/start").build()
        client(visited) { url -> "/feed".takeUnless { url.encodedPath == it } }
            .newCall(request).execute().use { assertEquals(204, it.code) }
        assertEquals(listOf("https://provider.example/start", "https://provider.example/feed"), visited)

        visited.clear()
        val failure = assertThrows(IOException::class.java) {
            client(visited) { "/start" }.newCall(request).execute().close()
        }
        assertEquals("Too many subscription redirects", failure.message)
        assertEquals("Original request plus five redirects", 6, visited.size)
    }

    private fun client(visited: MutableList<String>, redirect: (HttpUrl) -> String?): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor(SubscriptionRedirectInterceptor)
            .addInterceptor { chain ->
                val request = chain.request()
                visited += request.url.toString()
                val next = redirect(request.url)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(if (next == null) 204 else 302)
                    .message("fixture").body("".toResponseBody())
                    .apply { if (next != null) header("Location", next) }
                    .build()
            }
            .build()
}
