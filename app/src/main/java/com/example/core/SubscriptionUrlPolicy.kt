package com.example.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Rejects cleartext subscription URLs. Fetching over http:// leaks config contents
 *  (server addresses, UUIDs) to the network and inherits whatever a network attacker
 *  injects into the response. Loopback hosts never leave the device, so local panels
 *  keep working. */
object SubscriptionUrlPolicy {
    /** null when the URL is acceptable; otherwise the user-visible rejection message. */
    fun rejection(url: String): String? {
        val parsed = url.trim().toHttpUrlOrNull() ?: return "Subscription URL must use HTTP or HTTPS"
        return rejection(parsed)
    }

    internal fun rejection(url: HttpUrl): String? =
        if (url.isHttps || isLoopback(url.host)) null else "Subscription URL must use HTTPS"

    private fun isLoopback(host: String): Boolean {
        if (host == "localhost" || host == "::1") return true
        val octets = host.split('.')
        return octets.size == 4 && octets.first() == "127" && octets.all { part ->
            val octet = part.toIntOrNull()
            octet != null && octet in 0..255 && part == octet.toString()
        }
    }
}
