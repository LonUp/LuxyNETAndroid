package com.example.core

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.net.InetAddress

enum class SubscriptionInputFailure(val message: String) {
    INVALID_URL("Invalid HTTP(S) subscription URL"),
    HTTPS_REQUIRED("Subscription URL must use HTTPS"),
    NON_PUBLIC_ADDRESS("Subscription URL points to a private or reserved address"),
    DUPLICATE_URL("Subscription URL already exists"),
    TOO_LARGE(ImportInput.TOO_LARGE)
}

class SubscriptionInputException(val reason: SubscriptionInputFailure) : IllegalArgumentException(reason.message)

internal class SubscriptionRequestException(message: String, val inputFailure: SubscriptionInputFailure? = null) :
    IOException(message) {
    constructor(reason: SubscriptionInputFailure) : this(reason.message, reason)
}

/** Network subscriptions require public HTTPS. Canonical loopback URLs also support local panels. */
object SubscriptionUrlPolicy {
    private val localhostAddresses = listOf(
        InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
        InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 })
    )

    fun rejection(url: String): String? = try {
        validateInput(url)
        null
    } catch (failure: SubscriptionInputException) {
        failure.reason.message
    }

    internal fun rejection(url: HttpUrl, reference: String, from: HttpUrl? = null): SubscriptionInputFailure? {
        val literal = literalAddress(url.host)
        val loopback = url.host == "localhost" || literal?.isLoopbackAddress == true
        if (from?.isHttps == true && !url.isHttps) return SubscriptionInputFailure.HTTPS_REQUIRED
        if (loopback && hasCanonicalLoopbackAuthority(url, reference, from)) return null
        if (!url.isHttps) return SubscriptionInputFailure.HTTPS_REQUIRED
        if (loopback || (literal != null && !isPublicAddress(literal)) ||
            (literal == null && looksLikeLegacyIpv4(url.host))) {
            return SubscriptionInputFailure.NON_PUBLIC_ADDRESS
        }
        return null
    }

    internal fun validateInput(rawUrl: String): HttpUrl {
        if (!ImportInput.isWithinLimit(rawUrl)) throw SubscriptionInputException(SubscriptionInputFailure.TOO_LARGE)
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true) && !trimmed.startsWith("http://", ignoreCase = true)) {
            throw SubscriptionInputException(SubscriptionInputFailure.INVALID_URL)
        }
        val url = trimmed.toHttpUrlOrNull()
            ?: throw SubscriptionInputException(SubscriptionInputFailure.INVALID_URL)
        rejection(url, trimmed)?.let { throw SubscriptionInputException(it) }
        return url
    }

    internal fun normalizeInput(rawUrl: String): String =
        validateInput(rawUrl).newBuilder().fragment(null).build().toString()

    /** Filter the actual route candidates, so the socket never uses a second DNS lookup. */
    internal fun checkedDns(upstream: Dns): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            // URL validation already admitted these explicit loopback authorities. Never resolve
            // localhost externally or honor a DNS answer that redirects it off the device.
            if (hostname == "localhost") return localhostAddresses
            val literal = literalAddress(hostname)
            if (literal?.isLoopbackAddress == true) return listOf(literal)
            val addresses = if (literal != null) listOf(literal) else upstream.lookup(hostname)
            if (addresses.any { !isPublicAddress(it) }) {
                throw SubscriptionRequestException(SubscriptionInputFailure.NON_PUBLIC_ADDRESS)
            }
            return addresses
        }
    }

    private fun hasCanonicalLoopbackAuthority(url: HttpUrl, reference: String, from: HttpUrl?): Boolean {
        // HttpUrl reduces IPv4-mapped IPv6 to IPv4. Check the original authority before
        // granting the loopback exception, including when a redirect supplies a new host.
        val input = reference.trim()
        val afterScheme = if (input.startsWith("${url.scheme}:", true)) input.drop(url.scheme.length + 1) else input
        val afterSlashes = afterScheme.trimStart('/', '\\')
        if (from?.scheme == url.scheme && afterScheme.length - afterSlashes.length < 2) return true
        val authority = afterSlashes.takeWhile { it !in "/\\?#" }.substringAfterLast('@')
        return if (url.host == "::1") {
            authority.startsWith('[') && '%' !in authority.substringBefore(']')
        } else {
            authority.substringBefore(':').equals(url.host, ignoreCase = true)
        }
    }

    private fun literalAddress(host: String): InetAddress? {
        // HttpUrl has already parsed and canonicalized colon-containing IPv6 literals.
        if (':' in host) return InetAddress.getByName(host)
        val octets = host.split('.')
        if (octets.size != 4) return null
        val bytes = ByteArray(4)
        for ((index, part) in octets.withIndex()) {
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255 || part != octet.toString()) return null
            bytes[index] = octet.toByte()
        }
        return InetAddress.getByAddress(bytes)
    }

    // Resolvers differ on abbreviated, octal, hexadecimal and single-integer IPv4 syntax.
    private fun looksLikeLegacyIpv4(host: String): Boolean = host.removeSuffix(".").split('.').all { part ->
        val hex = part.startsWith("0x")
        val digits = if (hex) part.drop(2) else part
        digits.isNotEmpty() && digits.all { it in '0'..'9' || (hex && it in 'a'..'f') }
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        val bytes = address.address
        if (bytes.size == 4) return isPublicIpv4(bytes, 0)
        // Some InetAddress implementations retain mapped answers as sixteen bytes.
        if (bytes.take(10).all { it == 0.toByte() } && bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()) {
            return isPublicIpv4(bytes, 12)
        }
        val first = bytes[0].toInt() and 0xff
        val second = bytes[1].toInt() and 0xff
        val third = bytes[2].toInt() and 0xff
        val fourth = bytes[3].toInt() and 0xff
        // Only global unicast space, excluding special-purpose, documentation and 6to4 ranges.
        return first in 0x20..0x3f &&
            !(first == 0x20 && second == 0x01 && (third < 2 || (third == 0x0d && fourth == 0xb8))) &&
            !(first == 0x20 && second == 0x02) &&
            !(first == 0x3f && second == 0xff && third < 0x10)
    }

    private fun isPublicIpv4(bytes: ByteArray, offset: Int): Boolean {
        val first = bytes[offset].toInt() and 0xff
        val second = bytes[offset + 1].toInt() and 0xff
        val third = bytes[offset + 2].toInt() and 0xff
        return when (first) {
            0, 10, 127, in 224..255 -> false
            100 -> second !in 64..127 // Shared address space (CGNAT)
            169 -> second != 254
            172 -> second !in 16..31
            192 -> when (second) {
                0 -> third != 0 && third != 2 // Protocol assignments and TEST-NET-1
                88 -> third != 99 // Deprecated 6to4 relay anycast
                168 -> false
                else -> true
            }
            198 -> second !in 18..19 && !(second == 51 && third == 100)
            203 -> second != 0 || third != 113
            else -> true
        }
    }
}
