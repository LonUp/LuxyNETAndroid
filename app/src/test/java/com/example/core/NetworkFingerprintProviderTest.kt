package com.example.core

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class NetworkFingerprintProviderTest {
    @Test
    @Suppress("DEPRECATION")
    fun neverReturnsVpnEvenIfItIsTheDefaultAndOnlyNetwork() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val shadow = shadowOf(cm)
        shadow.clearAllNetworks()
        val vpnInfo = ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true
        )
        shadow.setActiveNetworkInfo(vpnInfo)
        val vpn = checkNotNull(cm.activeNetwork)
        shadow.setNetworkCapabilities(vpn, ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        })
        assertNull(NetworkFingerprintProvider.activePhysicalNetwork(cm))
        assertEquals("offline", NetworkFingerprintProvider.current(context))

        val wifi = ShadowNetwork.newInstance(43)
        shadow.addNetwork(wifi, ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true
        ))
        shadow.setNetworkCapabilities(wifi, ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        })
        assertEquals(wifi, NetworkFingerprintProvider.activePhysicalNetwork(cm))
        assertEquals("wifi:0", NetworkFingerprintProvider.current(context))
    }
}
