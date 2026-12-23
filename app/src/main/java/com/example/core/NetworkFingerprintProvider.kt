package com.example.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
/**
 * Lightweight network fingerprint used to invalidate stale health results when the device
 * switches between Wi-Fi, cellular, or different network interfaces.
 */
object NetworkFingerprintProvider {
    internal fun hasValidatedPhysicalNetwork(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val network = activePhysicalNetwork(manager) ?: return@runCatching false
        val capabilities = manager.getNetworkCapabilities(network) ?: return@runCatching false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    internal fun activePhysicalNetwork(cm: ConnectivityManager, exclude: Network? = null): Network? {
        val active = cm.activeNetwork?.takeUnless { it == exclude }
        val activeCaps = active?.let(cm::getNetworkCapabilities)
        if (activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return active
        @Suppress("DEPRECATION")
        val candidates = cm.allNetworks.asSequence()
            .filter { it != exclude }
            .mapNotNull { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
                net to caps
            }
            .toList()
        val validated = candidates.firstOrNull { (_, caps) ->
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }?.first
        return validated ?: candidates.firstOrNull()?.first
    }

    fun current(context: Context): String = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching "default"
        val network = activePhysicalNetwork(cm) ?: return@runCatching "offline"
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching "offline"
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@runCatching "offline"
        fingerprint(cm, network, caps)
    }.getOrDefault("default")

    internal fun fingerprint(cm: ConnectivityManager, network: Network, caps: NetworkCapabilities): String {
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        val link = cm.getLinkProperties(network)
        val iface = link?.interfaceName?.takeIf { it.isNotBlank() && !it.startsWith("tun") }
        val dnsHash = link?.dnsServers?.joinToString(",") { it.hostAddress.orEmpty() }?.hashCode() ?: 0
        return if (iface != null) "$transport:$iface:$dnsHash" else "$transport:$dnsHash"
    }
}
