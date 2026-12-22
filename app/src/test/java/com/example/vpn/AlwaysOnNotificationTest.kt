package com.example.vpn

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.net.VpnService
import android.os.Looper
import androidx.annotation.StringRes
import androidx.test.core.app.ApplicationProvider
import com.example.LuxyVpnApplication
import com.example.R
import com.example.data.model.ConnectionState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** The always-on start of an idle tunnel must show Connecting, never the stale
 *  pre-boot Disconnected state in the foreground notification. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlwaysOnNotificationTest {

    @Test
    fun alwaysOnStartShowsConnectingInsteadOfStaleDisconnectedState() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        val manager = app.tunnelManager
        manager.disconnectAndAwait("always-on test setup")
        assertEquals(ConnectionState.DISCONNECTED, manager.telemetry.value.connectionState)

        val controller = Robolectric.buildService(LuxyVpnService::class.java).create()
        val service = controller.get()
        val startupLock = ReflectionHelpers.getField<Mutex>(manager, "tunnelMutex")
        try {
            startupLock.withLock {
                startAlwaysOn(service)
                val connecting = service.getString(R.string.details_status_connecting)
                val foreground = Shadows.shadowOf(service).lastForegroundNotification
                assertEquals(connecting, foreground.statusText())
                assertEquals(connecting, service.postedStatusText())

                // The collector can first run after onStartCommand while startup still waits.
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals(ConnectionState.DISCONNECTED, manager.telemetry.value.connectionState)
                assertEquals(connecting, service.postedStatusText())
            }

            // With no saved profiles, the real Always-on startup ends in Error.
            service.awaitPostedStatus(R.string.details_status_error)
            assertEquals(ConnectionState.ERROR, manager.telemetry.value.connectionState)

            startupLock.withLock {
                startAlwaysOn(service)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals(service.getString(R.string.details_status_connecting), service.postedStatusText())
            }
            // A retry can end in the same telemetry state it started from.
            service.awaitPostedStatus(R.string.details_status_error)
        } finally {
            controller.destroy()
            manager.disconnectAndAwait("always-on test cleanup")
        }
    }

    @Test
    fun alwaysOnStartWhileDisconnectingShowsDisconnectingAndThenDisconnected() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        val manager = app.tunnelManager
        val controller = Robolectric.buildService(LuxyVpnService::class.java).create()
        val service = controller.get()
        val startupLock = ReflectionHelpers.getField<Mutex>(manager, "tunnelMutex")
        try {
            startupLock.withLock {
                manager.disconnect("test disconnect")
                startAlwaysOn(service)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals(service.getString(R.string.details_status_disconnecting), service.postedStatusText())
            }

            service.awaitPostedStatus(R.string.minimal_disconnected)
            assertEquals(ConnectionState.DISCONNECTED, manager.telemetry.value.connectionState)
        } finally {
            controller.destroy()
            manager.disconnectAndAwait("always-on test cleanup")
        }
    }

    private fun startAlwaysOn(service: LuxyVpnService) {
        service.onStartCommand(
            Intent(service, LuxyVpnService::class.java).setAction(VpnService.SERVICE_INTERFACE),
            0, 100
        )
    }

    private fun LuxyVpnService.postedStatusText(): String? =
        getSystemService(NotificationManager::class.java).activeNotifications
            .single { it.id == 10808 }.notification.statusText()

    private suspend fun LuxyVpnService.awaitPostedStatus(@StringRes status: Int) = withTimeout(5_000L) {
        val expected = getString(status)
        while (postedStatusText() != expected) {
            delay(10L)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun Notification.statusText(): String? =
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
}
