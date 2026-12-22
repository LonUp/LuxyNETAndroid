package com.example.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.data.import.ProfileImporter
import com.example.data.local.LuxyVpnDatabase
import com.example.data.local.SettingsDataStore
import com.example.data.repository.LuxyVpnRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Refreshes one subscription when its autoUpdateHours alarm fires, then reschedules. */
class SubscriptionRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SubscriptionRefreshScheduler.ACTION_REFRESH_DUE) return
        val subscriptionId = intent.getStringExtra(SubscriptionRefreshScheduler.EXTRA_SUBSCRIPTION_ID)
            ?: return
        val appContext = context.applicationContext
        val result = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val repository = resolveRepository(appContext)
                ProfileImporter(repository).refreshSubscription(subscriptionId, automatic = true)
                SubscriptionRefreshScheduler.scheduleAll(
                    appContext,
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

    internal fun resolveRepository(context: Context): com.example.data.repository.LuxyVpnRepository {
        val application = context as? com.example.LuxyVpnApplication
        if (application != null) return application.repository
        return LuxyVpnRepository(
            LuxyVpnDatabase.getInstance(context),
            SettingsDataStore(context)
        )
    }
}
