package com.example.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.example.core.NetworkFingerprintProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class NetworkSnapshot(
    val available: Boolean,
    val transport: String,
    val fingerprint: String,
    val networkHandle: Long? = null
) {
    companion object {
        val OFFLINE = NetworkSnapshot(false, "None", "offline")
    }
}

internal data class NetworkRoute(val snapshot: NetworkSnapshot, val generation: Long)

/** Monitors the default route and debounces the burst of callbacks emitted during handoffs. */
internal class NetworkMonitor(
    private val context: Context,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val snapshotProvider: (() -> NetworkSnapshot)? = null
) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _routes = MutableStateFlow(NetworkRoute(NetworkSnapshot.OFFLINE, 0))
    val routes: StateFlow<NetworkRoute> = _routes.asStateFlow()

    @Synchronized
    fun sample(): NetworkRoute {
        if (snapshotProvider == null) publishSnapshot(readPlatformSnapshot())
        return _routes.value
    }

    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private var receiverRegistered = false
    @Volatile private var started = false
    private var pendingUpdate: Job? = null

    @Synchronized
    fun start() {
        if (started) return
        started = true
        if (snapshotProvider != null) {
            publishSnapshot(readSnapshot())
            return
        }
        val manager = connectivityManager ?: return

        val defaultCallback = networkCallback()
        val physicalCallback = networkCallback()
        runCatching { manager.registerDefaultNetworkCallback(defaultCallback) }
            .onSuccess { callbacks += defaultCallback }
        runCatching {
            manager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(),
                physicalCallback
            )
        }.onSuccess { callbacks += physicalCallback }
        if (callbacks.isEmpty()) registerBroadcastFallback()
        publishSnapshot(readSnapshot())
    }

    private fun networkCallback(): ConnectivityManager.NetworkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleSnapshot()
            override fun onLost(network: Network) {
                synchronized(this@NetworkMonitor) {
                    if (started && routes.value.snapshot.networkHandle == network.networkHandle) {
                        // Preserve the generation change even if callbacks settle back to a
                        // snapshot with the same ranking fingerprint.
                        publishSnapshot(readPlatformSnapshot(exclude = network))
                    }
                }
                scheduleSnapshot()
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = scheduleSnapshot()
            override fun onLinkPropertiesChanged(network: Network, properties: android.net.LinkProperties) = scheduleSnapshot()
        }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        pendingUpdate?.cancel()
        pendingUpdate = null
        callbacks.forEach { current -> runCatching { connectivityManager?.unregisterNetworkCallback(current) } }
        callbacks.clear()
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(connectivityReceiver) }
            receiverRegistered = false
        }
        scope.coroutineContext.cancelChildren()
    }

    /** Internal seam for deterministic lifecycle tests and the callback fallback. */
    @Synchronized
    internal fun publishSnapshot(snapshot: NetworkSnapshot) {
        val previous = _routes.value
        if (previous.snapshot != snapshot) _routes.value = NetworkRoute(snapshot, previous.generation + 1)
    }

    @Suppress("DEPRECATION")
    private fun registerBroadcastFallback() {
        receiverRegistered = runCatching {
            val filter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(connectivityReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(connectivityReceiver, filter)
            }
            true
        }.getOrDefault(false)
    }

    private val connectivityReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = scheduleSnapshot()
    }

    @Synchronized
    private fun scheduleSnapshot() {
        if (!started) return
        // Capture observable route changes immediately, then resample once the callback burst ends.
        val observed = readSnapshot()
        if (observed.available) publishSnapshot(observed)
        pendingUpdate?.cancel()
        pendingUpdate = scope.launch {
            delay(debounceMs)
            synchronized(this@NetworkMonitor) {
                if (started) publishSnapshot(readSnapshot())
            }
        }
    }

    private fun readSnapshot(): NetworkSnapshot =
        snapshotProvider?.invoke() ?: readPlatformSnapshot()

    private fun readPlatformSnapshot(exclude: Network? = null): NetworkSnapshot = runCatching {
        val manager = connectivityManager ?: return@runCatching NetworkSnapshot.OFFLINE
        val network = NetworkFingerprintProvider.activePhysicalNetwork(manager, exclude)
            ?: return@runCatching NetworkSnapshot.OFFLINE
        val capabilities = manager.getNetworkCapabilities(network)
            ?: return@runCatching NetworkSnapshot.OFFLINE
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@runCatching NetworkSnapshot.OFFLINE
        val transport = when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Other"
        }
        NetworkSnapshot(
            true, transport, NetworkFingerprintProvider.fingerprint(manager, network, capabilities),
            network.networkHandle
        )
    }.getOrDefault(NetworkSnapshot.OFFLINE)

    companion object {
        private const val DEFAULT_DEBOUNCE_MS = 250L
    }
}
