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

internal val blockedSubscriptionLiterals = listOf(
    "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.169.254", "0.0.0.0",
    "[fc00::1]", "[fe80::1]", "[::ffff:192.168.1.1]"
)

class SubscriptionUrlPolicyTest {
    @Test
    fun policyPermitsOnlyCanonicalLoopbackOverHttp() {
        for (host in listOf("localhost", "127.0.0.1", "127.255.255.255", "[::1]", "[0:0:0:0:0:0:0:1]")) {
            assertNull(host, SubscriptionUrlPolicy.rejection("http://$host/feed"))
            assertNull(host, SubscriptionUrlPolicy.rejection("https://$host/feed"))
        }
        for (host in listOf("127.evil.com", "127.0.0.1.example", "127.0.0.256", "127.0.00.1",
            "127.1", "localhost.example", "localhost.", "[::2]", "128.0.0.1")) {
            assertEquals(host, "Subscription URL must use HTTPS", SubscriptionUrlPolicy.rejection("http://$host/feed"))
        }
        assertNull(SubscriptionUrlPolicy.rejection("https://127.evil.com/feed"))
    }

    @Test
    fun policyRejectsSpecialPurposeAndAmbiguousAddressesBeforeDns() {
        val blocked = blockedSubscriptionLiterals + listOf(
            "100.64.0.1", "192.0.0.1", "192.0.2.1", "192.88.99.1", "198.18.0.1", "198.51.100.1",
            "203.0.113.1", "224.0.0.1", "240.0.0.1", "255.255.255.255",
            "[::]", "[::192.168.1.1]", "[fec0::1]", "[ff02::1]", "[2001:db8::1]", "[2002::1]", "[3fff::1]",
            "[::ffff:127.0.0.1]", "%31%32%37.0.0.1", "127.0.0.1.", "127.1", "0177.0.0.1", "0x7f000001"
        )
        for (host in blocked) {
            assertEquals(host, SubscriptionInputFailure.NON_PUBLIC_ADDRESS.message, SubscriptionUrlPolicy.rejection("https://$host/feed"))
        }
        for (host in listOf("8.8.8.8", "100.128.0.1", "172.32.0.1", "[2606:4700::1111]", "provider.example")) {
            assertNull(host, SubscriptionUrlPolicy.rejection("https://$host/feed"))
        }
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
