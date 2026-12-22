package com.example.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import com.example.data.local.SubscriptionEntity

/** Schedules per-subscription background refreshes on [SubscriptionEntity.autoUpdateHours].
 *
 *  Uses [AlarmManager.setAndAllowWhileIdle] (inexact, no SCHEDULE_EXACT_ALARM permission):
 *  subscription refresh is a background convenience, not a time-critical contract. Each
 *  subscription gets one alarm at its normal due time. After a failure, it also waits
 *  15 minutes, doubling on consecutive failures up to four hours or the normal interval,
 *  whichever is shorter. This delay is anchored to the persisted failure time. A success
 *  or URL change clears the backoff. `autoUpdateHours <= 0` disables auto-refresh.
 */
object SubscriptionRefreshScheduler {
    const val ACTION_REFRESH_DUE = "com.example.core.SUBSCRIPTION_REFRESH_DUE"
    const val EXTRA_SUBSCRIPTION_ID = "extra_subscription_id"
    private val retryDelaysMinutes = longArrayOf(15, 30, 60, 120, 240)

    fun scheduleAll(context: Context, subscriptions: List<SubscriptionEntity>, nowMs: Long) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        subscriptions.forEach { subscription ->
            cancelLegacyAlarm(context, alarmManager, subscription.id)
            val operation = pendingIntent(context, subscription.id)
            val dueAt = nextDueAt(subscription)
            if (dueAt == null) {
                alarmManager.cancel(operation)
                return@forEach
            }
            val delayMs = if (dueAt > nowMs) dueAt - nowMs else 60_000L
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                operation
            )
        }
    }

    internal fun nextDueAt(subscription: SubscriptionEntity): Long? {
        val intervalMs = subscription.autoUpdateHours * 3_600_000L
        if (intervalMs <= 0L) return null
        val normalDueAt = (subscription.lastUpdatedAt ?: subscription.createdAt) + intervalMs
        val failedAt = subscription.lastRefreshFailedAt ?: return normalDueAt
        val retryIndex = subscription.refreshFailureCount.coerceIn(1, retryDelaysMinutes.size) - 1
        val retryDelayMs = minOf(retryDelaysMinutes[retryIndex] * 60_000L, intervalMs)
        return maxOf(normalDueAt, failedAt + retryDelayMs)
    }

    fun cancel(context: Context, subscriptionId: String) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        cancel(context, alarmManager, subscriptionId)
    }

    fun cancelAll(context: Context, subscriptions: List<SubscriptionEntity>) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        subscriptions.forEach { cancel(context, alarmManager, it.id) }
    }

    fun refreshIntent(context: Context, subscriptionId: String): Intent =
        Intent(context, SubscriptionRefreshReceiver::class.java).apply {
            action = ACTION_REFRESH_DUE
            // PendingIntent identity ignores extras, and different IDs can share a hash code.
            data = Uri.fromParts("luxynet-subscription", subscriptionId, null)
            putExtra(EXTRA_SUBSCRIPTION_ID, subscriptionId)
        }

    private fun pendingIntent(context: Context, subscriptionId: String): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            refreshIntent(context, subscriptionId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun cancel(context: Context, alarmManager: AlarmManager, subscriptionId: String) {
        cancelLegacyAlarm(context, alarmManager, subscriptionId)
        alarmManager.cancel(pendingIntent(context, subscriptionId))
    }

    private fun cancelLegacyAlarm(context: Context, alarmManager: AlarmManager, subscriptionId: String) {
        // Alarms from before per-ID intent data used only the hash as their request code.
        val legacyIntent = refreshIntent(context, subscriptionId).apply { data = null }
        PendingIntent.getBroadcast(
            context,
            subscriptionId.hashCode(),
            legacyIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )?.let(alarmManager::cancel)
    }
}
