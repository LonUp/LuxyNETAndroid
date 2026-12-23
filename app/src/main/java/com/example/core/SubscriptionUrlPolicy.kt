package com.example.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class SubscriptionInputFailure(val message: String) {
    INVALID_URL("Invalid HTTP(S) subscription URL"),
    HTTPS_REQUIRED("Subscription URL must use HTTPS"),
    DUPLICATE_URL("Subscription URL already exists"),
    TOO_LARGE(ImportInput.TOO_LARGE)
}

class SubscriptionInputException(val reason: SubscriptionInputFailure) : IllegalArgumentException(reason.message)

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
        if (url.isHttps || isLoopback(url.host)) null else SubscriptionInputFailure.HTTPS_REQUIRED.message

    internal fun normalizeInput(rawUrl: String): String {
        if (!ImportInput.isWithinLimit(rawUrl)) throw SubscriptionInputException(SubscriptionInputFailure.TOO_LARGE)
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true) && !trimmed.startsWith("http://", ignoreCase = true)) {
            throw SubscriptionInputException(SubscriptionInputFailure.INVALID_URL)
        }
        val url = trimmed.toHttpUrlOrNull()
            ?: throw SubscriptionInputException(SubscriptionInputFailure.INVALID_URL)
        if (rejection(url) != null) throw SubscriptionInputException(SubscriptionInputFailure.HTTPS_REQUIRED)
        return url.newBuilder().fragment(null).build().toString()
    }

    private fun isLoopback(host: String): Boolean {
        if (host == "localhost" || host == "::1") return true
        val octets = host.split('.')
        return octets.size == 4 && octets.first() == "127" && octets.all { part ->
            val octet = part.toIntOrNull()
            octet != null && octet in 0..255 && part == octet.toString()
        }
    }
}
