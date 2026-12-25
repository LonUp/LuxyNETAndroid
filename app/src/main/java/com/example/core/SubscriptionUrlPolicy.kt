package com.example.core

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException

enum class SubscriptionInputFailure(val message: String) {
    INVALID_URL("Invalid HTTP(S) subscription URL"),
    HTTPS_REQUIRED("Subscription URL must use HTTPS"),
    NON_PUBLIC_DESTINATION("Subscription URL must use a public network destination"),
    DUPLICATE_URL("Subscription URL already exists"),
    TOO_LARGE(ImportInput.TOO_LARGE)
}

class SubscriptionInputException(val reason: SubscriptionInputFailure) : IllegalArgumentException(reason.message)

/** Rejects cleartext remote URLs and non-public subscription destinations. Loopback hosts
 *  never leave the device, so local HTTP panels keep working. */
object SubscriptionUrlPolicy {
    /** null when the URL is acceptable; otherwise the user-visible rejection message. */
    fun rejection(url: String): String? {
        val parsed = url.trim().toHttpUrlOrNull() ?: return "Subscription URL must use HTTP or HTTPS"
        return rejection(parsed)
    }

    internal fun rejection(url: HttpUrl): String? = rejectionFailure(url)?.message

    internal fun rejectionFailure(url: HttpUrl): SubscriptionInputFailure? {
        if (!url.isHttps) {
            return if (isLoopback(url.host)) null else SubscriptionInputFailure.HTTPS_REQUIRED
        }
        if (isLoopback(url.host) || numericAddress(url.host)?.let(::isNonPublicAddress) == true) {
            return SubscriptionInputFailure.NON_PUBLIC_DESTINATION
        }
        return null
    }

    internal fun normalizeInput(rawUrl: String): String {
        if (!ImportInput.isWithinLimit(rawUrl)) throw SubscriptionInputException(SubscriptionInputFailure.TOO_LARGE)
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true) && !trimmed.startsWith("http://", ignoreCase = true)) {
            throw SubscriptionInputException(SubscriptionInputFailure.INVALID_URL)
        }
        val url = trimmed.toHttpUrlOrNull()
            ?: throw SubscriptionInputException(SubscriptionInputFailure.INVALID_URL)
        rejectionFailure(url)?.let { throw SubscriptionInputException(it) }
        return url.newBuilder().fragment(null).build().toString()
    }

    internal fun validatingDns(delegate: Dns): Dns = Dns { hostname ->
        val addresses = delegate.lookup(hostname)
        if (addresses.isEmpty() || addresses.any { address ->
                isNonPublicAddress(address) && !(isLoopback(hostname) && address.isLoopbackAddress)
            }
        ) {
            throw UnknownHostException("Subscription destination resolves to a non-public address")
        }
        addresses
    }

    private fun numericAddress(host: String): InetAddress? {
        if (!host.contains(':') && host.any { !it.isDigit() && it != '.' }) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }

    private fun isNonPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return true

        val bytes = address.address.map { it.toInt() and 0xff }
        if (address !is Inet4Address && bytes.take(10).all { it == 0 } &&
            bytes[10] == 0xff && bytes[11] == 0xff
        ) {
            return isNonPublicAddress(InetAddress.getByAddress(ByteArray(4) { bytes[it + 12].toByte() }))
        }
        if (address is Inet4Address) {
            val first = bytes[0]
            val second = bytes[1]
            val third = bytes[2]
            return first == 0 || first == 10 || first == 127 ||
                first == 100 && second in 64..127 ||
                first == 169 && second == 254 ||
                first == 172 && second in 16..31 ||
                first == 192 && second == 0 && third in 0..2 ||
                first == 192 && second == 168 ||
                first == 198 && second in 18..19 ||
                first == 198 && second == 51 && third == 100 ||
                first == 203 && second == 0 && third == 113 ||
                first >= 224
        }
        return (bytes[0] and 0xfe) == 0xfc ||
            bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0x0d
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
