package com.example.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.data.model.ConnectionState
import com.example.data.model.TunnelTelemetry
import com.example.data.model.VerificationState
import com.example.xraycore.VerificationEndpoint
import java.io.Closeable
import java.net.InetAddress
import javax.net.SocketFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import okhttp3.Dns

/** Both bindings belong to the same Android Network, for the lifetime of a single check. */
internal class PhysicalDiagnosticRoute(
    val networkHandle: Long,
    val sockets: SocketFactory,
    val dns: Dns,
    val changed: Deferred<Unit>,
    private val currentHandle: () -> Long?,
    private val release: () -> Unit = {}
) : Closeable {
    fun isCurrent(): Boolean = !changed.isCompleted && currentHandle() == networkHandle
    override fun close() = release()
}

internal class VpnDiagnosticRoute(
    val attemptId: Long,
    val endpoint: VerificationEndpoint,
    invalidated: Flow<Unit>,
    private val ownsAttempt: () -> Boolean
) {
    val changes: Flow<Unit> = merge(
        flow { endpoint.retired.await(); emit(Unit) },
        invalidated
    )

    fun isCurrent(): Boolean = !endpoint.retired.isCompleted && ownsAttempt()
}

internal val TunnelTelemetry.hasVerifiedDiagnosticTunnel: Boolean
    get() = connectionState == ConnectionState.CONNECTED && socksReachable && exitVerified &&
        verificationState == VerificationState.VERIFIED

internal class PhysicalDiagnosticRoutes(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    fun capture(): PhysicalDiagnosticRoute? {
        val manager = connectivity ?: return null
        val network = selectedNetwork(manager) ?: return null
        val changed = CompletableDeferred<Unit>()
        fun checkSelection() {
            if (selectedNetwork(manager) != network) changed.complete(Unit)
        }

        val physicalCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = checkSelection()
            override fun onLost(lost: Network) {
                if (lost == network) changed.complete(Unit) else checkSelection()
            }
            override fun onCapabilitiesChanged(changedNetwork: Network, caps: NetworkCapabilities) {
                if (changedNetwork == network && !isValidatedPhysical(caps)) changed.complete(Unit)
                else checkSelection()
            }
        }
        val defaultCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = checkSelection()
            override fun onLost(network: Network) = checkSelection()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = checkSelection()
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        fun unregister() {
            runCatching { manager.unregisterNetworkCallback(physicalCallback) }
            runCatching { manager.unregisterNetworkCallback(defaultCallback) }
        }
        return try {
            manager.registerNetworkCallback(request, physicalCallback)
            manager.registerDefaultNetworkCallback(defaultCallback)
            checkSelection()
            val dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = network.getAllByName(hostname).toList()
            }
            PhysicalDiagnosticRoute(
                network.networkHandle, network.socketFactory, dns, changed,
                currentHandle = { selectedNetwork(manager)?.networkHandle }, release = ::unregister
            )
        } catch (_: RuntimeException) {
            unregister()
            null
        }
    }

    @Suppress("DEPRECATION") // Android can report a VPN as default; inspect available networks without requesting one.
    private fun selectedNetwork(manager: ConnectivityManager): Network? = runCatching {
        fun eligible(network: Network) = isValidatedPhysical(manager.getNetworkCapabilities(network))
        manager.activeNetwork?.takeIf(::eligible)
            ?: manager.allNetworks.asSequence().filter(::eligible).minByOrNull { it.networkHandle }
    }.getOrNull()

    private fun isValidatedPhysical(caps: NetworkCapabilities?): Boolean =
        caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}
