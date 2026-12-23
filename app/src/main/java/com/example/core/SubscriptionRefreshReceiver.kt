package com.example.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.LuxyVpnApplication
import com.example.data.import.ProfileImporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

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
                val repository = app.repository
                ProfileImporter(repository, app.countryDetector).refreshSubscription(subscriptionId, automatic = true)
                SubscriptionRefreshScheduler.scheduleAll(
                    app,
                    listOfNotNull(repository.getSubscription(subscriptionId)),
                    System.currentTimeMillis()
                )
            } catch (_: Exception) {
                // A later app-start or boot scheduling pass can re-arm after a storage error.
            } finally {
                result?.finish()
            }
        }
    }
}
