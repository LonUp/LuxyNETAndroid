@file:Suppress("DEPRECATION") // ShadowConnectivityManager models platform routes using NetworkInfo.

package com.example.core

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PhysicalDiagnosticRoutesTest {
    @Test
    fun vpnAndUnvalidatedWifiAreRefusedAndValidationLossInvalidatesTheCapturedPhysicalRoute() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(manager)
        shadow.clearAllNetworks()
        val selection = PhysicalDiagnosticRoutes(context)
        shadow.setActiveNetworkInfo(info(ConnectivityManager.TYPE_VPN))
        val vpn = checkNotNull(manager.activeNetwork)
        shadow.setNetworkCapabilities(vpn, capabilities(TRANSPORT_VPN, true))
        assertNull(selection.capture())
        assertTrue(shadow.networkCallbacks.isEmpty())

        val wifi = ShadowNetwork.newInstance(43)
        shadow.addNetwork(wifi, info(ConnectivityManager.TYPE_WIFI))
        shadow.setNetworkCapabilities(wifi, capabilities(TRANSPORT_WIFI, false))
        assertNull(selection.capture())
        assertTrue(shadow.networkCallbacks.isEmpty())

        shadow.setNetworkCapabilities(wifi, capabilities(TRANSPORT_WIFI, true))
        checkNotNull(selection.capture()).use { route ->
            assertEquals(wifi.networkHandle, route.networkHandle)
            assertTrue(route.isCurrent())
            assertEquals(2, shadow.networkCallbacks.size)
            assertBoundTo(wifi, vpn, route)
            val unvalidated = capabilities(TRANSPORT_WIFI, false)
            shadow.setNetworkCapabilities(wifi, unvalidated)
            shadow.networkCallbacks.toList().forEach { it.onCapabilitiesChanged(wifi, unvalidated) }
            assertFalse(route.isCurrent())
            assertTrue(route.changed.isCompleted)
            // A later validation callback cannot make the old route current again.
            shadow.setNetworkCapabilities(wifi, capabilities(TRANSPORT_WIFI, true))
            assertFalse(route.isCurrent())
        }
        assertTrue(shadow.networkCallbacks.isEmpty())
    }

    private fun assertBoundTo(wifi: Network, vpn: Network, route: PhysicalDiagnosticRoute) {
        route.sockets.createSocket().use { socket ->
            assertTrue(shadowOf(wifi).isSocketBound(socket))
            assertFalse(shadowOf(vpn).isSocketBound(socket))
        }
    }

    private fun info(type: Int) = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, true)

    private fun capabilities(transport: Int, validated: Boolean): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also {
            val shadow = shadowOf(it)
            shadow.addTransportType(transport)
            shadow.addCapability(NET_CAPABILITY_INTERNET)
            if (transport == TRANSPORT_WIFI) shadow.addCapability(NET_CAPABILITY_NOT_VPN)
            if (validated) shadow.addCapability(NET_CAPABILITY_VALIDATED)
        }
}
