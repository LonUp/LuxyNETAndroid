package com.example.vpn

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.test.core.app.ApplicationProvider
import com.example.LuxyVpnApplication
import com.example.MainActivity
import com.example.R
import com.example.data.model.ConnectionState
import com.example.i18n.LocaleManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowService
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LuxyVpnTileServiceTest {
    @Test
    @Suppress("DEPRECATION")
    fun manifestDeclaresAnExportedTileWithTheSystemBindPermissionAndLocalizedLabel() {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        val component = ComponentName(app, LuxyVpnTileService::class.java)
        val resolved = app.packageManager.queryIntentServices(
            Intent(TileService.ACTION_QS_TILE).setPackage(app.packageName), PackageManager.GET_META_DATA
        ).single().serviceInfo
        assertEquals(component.className, resolved.name)
        assertTrue(resolved.exported)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", resolved.permission)
        assertTrue(resolved.metaData.getBoolean(TileService.META_DATA_ACTIVE_TILE))
        assertEquals(R.drawable.ic_vpn_tile, resolved.icon)
        assertEquals(R.string.tile_label, resolved.labelRes)
        try {
            LocaleManager.setTag(app, "en")
            assertEquals("LuxyNet VPN", LocaleManager.wrap(app, updateDefault = false).getString(resolved.labelRes))
            LocaleManager.setTag(app, "fa")
            assertEquals("وی‌پی‌ان لاکسی‌نت", LocaleManager.wrap(app, updateDefault = false).getString(resolved.labelRes))
        } finally {
            LocaleManager.setTag(app, LocaleManager.DEFAULT_TAG)
        }
    }

    @Test
    fun eachStateHasOnlyTheExpectedFixedStatusForBothEligibilityValues() {
        val statuses = mapOf(
            ConnectionState.CONNECTED to R.string.minimal_connected,
            ConnectionState.CONNECTING to R.string.details_status_connecting,
            ConnectionState.RECONNECTING to R.string.details_status_reconnecting,
            ConnectionState.FAILOVER to R.string.details_status_failover,
            ConnectionState.DISCONNECTING to R.string.details_status_disconnecting
        )
        val idle = setOf(ConnectionState.DISCONNECTED, ConnectionState.ERROR)
        assertEquals(ConnectionState.entries.toSet(), statuses.keys + idle)
        for (state in ConnectionState.entries) {
            for (hasServers in listOf(false, true)) {
                val expectedStatus = statuses[state] ?: if (hasServers) R.string.tile_disconnected else R.string.sub_status_no_servers
                assertEquals(
                    TilePresentation(if (state in idle) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE, expectedStatus),
                    tilePresentation(state, hasServers)
                )
            }
        }
    }

    @Test fun activeClickDisconnectsAndIdleClickOpensHomeOnlyWhenAdmissionFails() = runBlocking {
        for (state in ConnectionState.entries) {
            for (admitted in listOf(true, false)) {
                val calls = mutableListOf<String>()
                handleTileClick(
                    state, disconnect = { calls.add(it) }, connect = { calls.add("admit"); admitted },
                    openApp = { calls.add("home") }
                )
                val expected = when (state) {
                    ConnectionState.DISCONNECTED, ConnectionState.ERROR ->
                        if (admitted) listOf("admit") else listOf("admit", "home")
                    ConnectionState.DISCONNECTING -> emptyList()
                    else -> listOf("Disconnected from Quick Settings")
                }
                assertEquals("$state admitted=$admitted", expected, calls)
            }
        }
    }

    @Test
    @Config(sdk = [24, 33, 34], shadows = [LaunchTileShadow::class])
    fun consentFallbackCollapsesToMainActivityWithTheRightApiOverload() {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        ShadowVpnService.setPrepareResult(Intent("test.vpn.CONSENT"))
        val controller = Robolectric.buildService(LuxyVpnTileService::class.java).create()
        try {
            val service = controller.get()
            service.onClick()
            shadowOf(Looper.getMainLooper()).idle()
            val launch = Shadow.extract<LaunchTileShadow>(service)
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                assertNull(launch.legacyIntent)
                val pending = checkNotNull(launch.activity)
                assertTrue(shadowOf(pending).isImmutable)
                assertTrue(shadowOf(pending).isActivity)
                shadowOf(pending).savedIntent
            } else {
                assertNull(launch.activity)
                checkNotNull(launch.legacyIntent)
            }
            assertEquals(ComponentName(app, MainActivity::class.java), intent.component)
            assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertNull(intent.extras)
            assertFalse(app.tunnelManager.isTunnelActiveOrConnecting())
        } finally {
            controller.destroy()
        }
    }

    @Implements(TileService::class)
    class LaunchTileShadow : ShadowService() {
        var legacyIntent: Intent? = null
        var activity: PendingIntent? = null

        @Implementation
        protected fun isLocked(): Boolean = false

        @Implementation
        protected fun startActivityAndCollapse(intent: Intent) {
            legacyIntent = intent
        }

        @Implementation(minSdk = 34)
        protected fun startActivityAndCollapse(pending: PendingIntent) {
            activity = pending
        }
    }
}
