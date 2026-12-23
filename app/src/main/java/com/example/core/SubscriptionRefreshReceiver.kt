package com.example.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.LuxyVpnApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Refreshes one subscription when its autoUpdateHours alarm fires, then reschedules. */
class SubscriptionRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SubscriptionRefreshScheduler.ACTION_REFRESH_DUE) return
        val subscriptionId = intent.data
            ?.takeIf { it.scheme == SubscriptionRefreshScheduler.REFRESH_URI_SCHEME }
            ?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: return
        val app = context.applicationContext as LuxyVpnApplication
        val result = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                refreshDue(app, subscriptionId)
            } catch (_: Exception) {
                // A later app-start or boot scheduling pass can re-arm after a storage error.
            } finally {
                result?.finish()
            }
        }
    }

    internal suspend fun refreshDue(app: LuxyVpnApplication, id: String) {
        withTimeoutOrNull(8_000L) {
            // Leave time for the DB write and alarm reconciliation even when the network stalls.
            withTimeoutOrNull(7_000L) {
                app.subscriptionImporter.refreshSubscription(id, automatic = true, canFetch = {
                    NetworkFingerprintProvider.hasValidatedPhysicalNetwork(app)
                })
            }
            SubscriptionRefreshScheduler.reconcile(app, app.repository, id)
        }
    }
}
