package com.example.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import com.example.data.local.SubscriptionAlarmState
import com.example.data.local.SubscriptionEntity
import com.example.data.repository.LuxyVpnRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    internal const val REFRESH_URI_SCHEME = "luxynet-subscription"
    private val retryDelaysMinutes = longArrayOf(15, 30, 60, 120, 240)
    private val reconciliation = Mutex()

    /** Read current rows under the same lock used to remove a subscription and its alarm. */
    internal suspend fun reconcile(context: Context, repository: LuxyVpnRepository, id: String? = null) {
        reconciliation.withLock {
            val now = System.currentTimeMillis()
            val states = repository.getSubscriptionAlarmStates(id)
            if (id != null && states.isEmpty()) cancel(context, id)
            else scheduleStates(context, states, now)
        }
    }

    internal suspend fun deleteSubscription(context: Context, repository: LuxyVpnRepository, id: String) {
        reconciliation.withLock {
            try {
                repository.deleteSubscriptionAndNodes(id)
            } finally {
                if (repository.getSubscription(id) == null) cancel(context, id)
            }
        }
    }

    internal fun scheduleAll(context: Context, subscriptions: List<SubscriptionEntity>, nowMs: Long) {
        scheduleStates(context, subscriptions.map { it.alarmState() }, nowMs)
    }

    private fun scheduleStates(context: Context, subscriptions: List<SubscriptionAlarmState>, nowMs: Long) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        subscriptions.forEach { subscription ->
            val dueAt = nextDueAt(subscription)
            if (dueAt == null) {
                cancel(context, alarmManager, subscription.id)
                return@forEach
            }
            val delayMs = if (dueAt > nowMs) dueAt - nowMs else 60_000L
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                PendingIntent.getBroadcast(
                    context, 0, refreshIntent(context, subscription.id), PendingIntent.FLAG_IMMUTABLE
                )
            )
        }
    }

    internal fun nextDueAt(subscription: SubscriptionEntity): Long? = nextDueAt(subscription.alarmState())

    private fun nextDueAt(subscription: SubscriptionAlarmState): Long? {
        val intervalMs = subscription.autoUpdateHours * 3_600_000L
        if (intervalMs <= 0L) return null
        val normalDueAt = (subscription.lastUpdatedAt ?: subscription.createdAt) + intervalMs
        val failedAt = subscription.lastRefreshFailedAt ?: return normalDueAt
        val retryIndex = subscription.refreshFailureCount.coerceIn(1, retryDelaysMinutes.size) - 1
        val retryDelayMs = minOf(retryDelaysMinutes[retryIndex] * 60_000L, intervalMs)
        return maxOf(normalDueAt, failedAt + retryDelayMs)
    }

    private fun SubscriptionEntity.alarmState() =
        SubscriptionAlarmState(id, autoUpdateHours, createdAt, lastUpdatedAt, lastRefreshFailedAt, refreshFailureCount)

    internal fun cancel(context: Context, subscriptionId: String) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        cancel(context, alarmManager, subscriptionId)
    }

    internal fun cancelAll(context: Context, subscriptions: List<SubscriptionEntity>) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        subscriptions.forEach { cancel(context, alarmManager, it.id) }
    }

    fun refreshIntent(context: Context, subscriptionId: String): Intent =
        Intent(context, SubscriptionRefreshReceiver::class.java).apply {
            action = ACTION_REFRESH_DUE
            data = Uri.fromParts(REFRESH_URI_SCHEME, subscriptionId, null)
        }

    private fun cancel(context: Context, alarmManager: AlarmManager, subscriptionId: String) {
        PendingIntent.getBroadcast(
            context,
            0,
            refreshIntent(context, subscriptionId),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )?.let(alarmManager::cancel)
    }
}
