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

/** Re-arms autoUpdateHours refresh alarms after a reboot (alarms do not survive one). */
class SubscriptionBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as LuxyVpnApplication
        val result = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(8_000L) {
                    SubscriptionRefreshScheduler.reconcile(app, app.repository)
                }
            } catch (_: Exception) {
                // The next app start reschedules anyway.
            } finally {
                result.finish()
            }
        }
    }
}
