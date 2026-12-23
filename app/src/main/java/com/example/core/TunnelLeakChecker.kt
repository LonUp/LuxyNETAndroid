package com.example.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.os.Build
import com.example.xraycore.BuiltInNetworkDefaults
import com.example.xraycore.VerificationTransport
import java.net.Inet4Address
import java.net.Inet6Address
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

data class VpnPosture(
    val hasIpv6TunRoute: Boolean,
    val hasVpnDnsOnly: Boolean
)

/** Reads only platform-observed posture for the active VPN; unavailable evidence stays unknown. */
object VpnPostureInspector {
    private const val TUN_IPV4_ADDRESS = "10.89.0.1"

    @Suppress("DEPRECATION")
    fun inspect(context: Context): VpnPosture? = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching null
        val candidates = buildList {
            manager.activeNetwork?.let(::add)
            manager.allNetworks.forEach { net ->
                if (net !in this) add(net)
            }
        }
        val vpnProperties = findLuxyTunLinkProperties(
            candidates.asSequence().mapNotNull { network ->
                val capabilities = manager.getNetworkCapabilities(network)
                    ?: return@mapNotNull null
                if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return@mapNotNull null
                }
                manager.getLinkProperties(network)
            }
        ) ?: return@runCatching null

        val dnsServers = vpnProperties.dnsServers
        val dnsOnly = dnsServers.isNotEmpty() &&
            dnsServers.all { it.hostAddress == BuiltInNetworkDefaults.VPN_DNS } &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !vpnProperties.isPrivateDnsActive)
        val ipv4DefaultRoute = vpnProperties.routes.any { route ->
            val destination = route.destination
            destination.prefixLength == 0 &&
                destination.address is Inet4Address &&
                destination.address.isAnyLocalAddress
        }
        val ipv6DefaultRoute = vpnProperties.routes.any { route ->
            val destination = route.destination
            destination.prefixLength == 0 &&
                destination.address is Inet6Address &&
                destination.address.isAnyLocalAddress
        }
        VpnPosture(
            hasIpv6TunRoute = ipv4DefaultRoute && ipv6DefaultRoute,
            hasVpnDnsOnly = dnsOnly
        )
    }.getOrNull()

    internal fun findLuxyTunLinkProperties(
        candidates: Sequence<LinkProperties>
    ): LinkProperties? = candidates.firstOrNull { properties ->
        properties.linkAddresses.any { it.address?.hostAddress == TUN_IPV4_ADDRESS }
    }

}

internal data class VpnMode(
    val alwaysOnEnabled: Boolean,
    val lockdownEnabled: Boolean
)

internal data class LeakCheckResult(
    val proxiedDnsResolved: Boolean,
    val vpnDnsOnly: Boolean?,
    val dualStackRoutesPresent: Boolean?,
    val detail: String
)

/** Reports observed tunnel and platform posture; it does not infer system-wide protection from IP checks. */
internal class TunnelLeakChecker(
    private val dnsProbeHost: String = "cloudflare.com",
    private val timeoutMs: Long = 3_000L,
    private val dnsProbe: (suspend () -> Boolean)? = null
) {
    suspend fun checkObserved(
        transport: VerificationTransport,
        posture: VpnPosture?,
        mode: VpnMode?,
        proxiedDnsResolved: Boolean
    ): LeakCheckResult {
        val dnsResolutionSucceeded = proxiedDnsResolved || try {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                dnsProbe?.invoke() ?: dnsWorkers.await {
                    transport.resolve(
                        dnsProbeHost,
                        timeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                    )
                }
            } ?: false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        val details = buildList {
            add(if (dnsResolutionSucceeded) "The verification client resolved a name through SOCKS." else
                "The verification client did not confirm DNS resolution through SOCKS.")
            when {
                posture == null -> add("VPN platform posture is unavailable.")
                else -> {
                    add(if (posture.hasVpnDnsOnly) "Android reports only the configured VPN DNS." else
                        "Android did not report VPN-only DNS.")
                    add(if (posture.hasIpv6TunRoute) "Android reports IPv4 and IPv6 VPN default routes." else
                        "Android did not report both VPN default routes.")
                }
            }
            add("Route presence does not verify that all IPv6 traffic is tunneled or blocked.")
            add("Local and direct traffic policy is not checked.")
            if (mode == null) {
                add("Always-on and lockdown settings are unavailable.")
            } else {
                add(if (mode.alwaysOnEnabled) "Always-on VPN is enabled." else "Always-on VPN is disabled.")
                add(if (mode.lockdownEnabled) "VPN lockdown is enabled." else "VPN lockdown is disabled.")
            }
            add("This check does not assert system-wide leak protection.")
        }
        return LeakCheckResult(
            proxiedDnsResolved = dnsResolutionSucceeded,
            vpnDnsOnly = posture?.hasVpnDnsOnly,
            dualStackRoutesPresent = posture?.hasIpv6TunRoute,
            detail = details.joinToString(" ")
        )
    }

    private companion object {
        val dnsWorkers = BlockingTasks("luxy-socks-dns", workers = 2, queueCapacity = 8)
    }
}
