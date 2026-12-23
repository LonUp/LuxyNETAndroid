package com.example.core

import com.example.data.local.SubscriptionEntity
import java.util.Locale

/**
 * Quota and expiry a subscription endpoint reports through the `subscription-userinfo` header,
 * the de-facto panel standard:
 *
 * ```
 * subscription-userinfo: upload=123456; download=987654; total=107374182400; expire=1767225600
 * ```
 *
 * Bytes are bytes, `expire` is unix seconds. Panels disagree on which keys they emit and some
 * emit `expire` as an ISO date; anything non-numeric is ignored rather than guessed.
 */
data class SubscriptionUserInfo(
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val totalBytes: Long? = null,
    val expireAtEpochSec: Long? = null
) {
    data class RemainingTime(val days: Long, val hours: Int, val minutes: Int)
    val usedBytes: Long?
        get() = if (uploadBytes == null && downloadBytes == null) null
        else usedBytes(uploadBytes ?: 0L, downloadBytes ?: 0L)

    val hasCompleteUsage: Boolean get() = uploadBytes != null && downloadBytes != null
    val remainingBytes: Long?
        get() = if (!hasCompleteUsage || totalBytes == null) null
        else (totalBytes - checkNotNull(usedBytes)).coerceAtLeast(0L)

    val isExhausted: Boolean get() = hasQuota && (usedBytes ?: 0L) >= checkNotNull(totalBytes)

    /** 0…1, 0 when the panel reports no quota. */
    val usageFraction: Float
        get() = if (!hasCompleteUsage || totalBytes == null || totalBytes <= 0L) {
            0f
        } else {
            (checkNotNull(usedBytes).toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
        }

    val hasQuota: Boolean get() = totalBytes != null && totalBytes > 0L

    val hasExpiry: Boolean get() = expireAtEpochSec != null && expireAtEpochSec > 0L

    fun isExpired(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean =
        expireAtEpochSec != null && expireAtEpochSec > 0L && expireAtEpochSec <= nowEpochSec

    /** Whole days until expiry, 0 when unknown or already expired. */
    fun daysLeft(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Int {
        return (secondsUntilExpiry(nowEpochSec) / 86_400L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
    }
    /** Remaining time rounded down to whole displayed units; zero when unknown or expired. */
    fun remainingTime(nowEpochSec: Long = System.currentTimeMillis() / 1000L): RemainingTime {
        val seconds = secondsUntilExpiry(nowEpochSec)
        return RemainingTime(
            days = seconds / 86_400L,
            hours = ((seconds % 86_400L) / 3_600L).toInt(),
            minutes = ((seconds % 3_600L) / 60L).toInt()
        )
    }

    private fun secondsUntilExpiry(nowEpochSec: Long): Long {
        if (expireAtEpochSec == null || expireAtEpochSec <= 0L || expireAtEpochSec <= nowEpochSec) return 0L
        return if (nowEpochSec < 0L && expireAtEpochSec > Long.MAX_VALUE + nowEpochSec) {
            Long.MAX_VALUE
        } else {
            expireAtEpochSec - nowEpochSec
        }
    }

    companion object {
        /** Returns the nonnegative sum of upload and download, saturated instead of overflowing. */
        fun usedBytes(uploadBytes: Long, downloadBytes: Long): Long {
            val upload = uploadBytes.coerceAtLeast(0L)
            val download = downloadBytes.coerceAtLeast(0L)
            return if (upload > Long.MAX_VALUE - download) Long.MAX_VALUE else upload + download
        }

        /** Returns null when the header is absent or carries no usable number. */
        fun parse(header: String?): SubscriptionUserInfo? {
            val raw = header?.trim().orEmpty()
            if (raw.isEmpty()) return null
            var upload: Long? = null
            var download: Long? = null
            var total: Long? = null
            var expire: Long? = null
            raw.split(';').forEach { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) return@forEach
                val key = part.substring(0, eq).trim().lowercase(Locale.ROOT)
                val value = part.substring(eq + 1).trim().toLongOrNull()?.takeIf { it >= 0L } ?: return@forEach
                when (key) {
                    "upload" -> upload = value
                    "download" -> download = value
                    "total" -> total = value
                    "expire" -> expire = value
                }
            }
            if (upload == null && download == null && total == null && expire == null) return null
            return SubscriptionUserInfo(upload, download, total, expire)
        }
    }
}

internal val SubscriptionEntity.userInfo: SubscriptionUserInfo
    get() = SubscriptionUserInfo(uploadBytes, downloadBytes, totalBytes, expireAtEpochSec)
