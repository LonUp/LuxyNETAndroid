package com.example.core

import com.example.data.model.StabilitySettings
import com.example.xraycore.BuiltInRegion

enum class DirectRoutingMode { AUTOMATIC, IRAN_DIRECT, PROXY_ALL }

/** The settings and device-region decisions captured for one tunnel attempt. */
@ConsistentCopyVisibility
data class EffectiveTrafficPolicy private constructor(
    val directRoutingMode: DirectRoutingMode,
    val directCountry: String?,
    val ipv4OnlyDns: Boolean,
    val bypassLan: Boolean,
    val blockAds: Boolean,
    val excludedAppPackages: Set<String>
) {
    val domesticDomains: List<String> get() = BuiltInRegion.directDomains(directCountry)

    fun matches(settings: StabilitySettings): Boolean =
        directRoutingMode == settings.directRoutingMode && bypassLan == settings.bypassLan &&
            blockAds == settings.blockAds && excludedAppPackages == settings.excludedAppPackages

    companion object {
        fun resolve(settings: StabilitySettings, deviceCountry: String? = BuiltInRegion.country()): EffectiveTrafficPolicy {
            val country = BuiltInRegion.bundledCountry(deviceCountry)
            return EffectiveTrafficPolicy(
                directRoutingMode = settings.directRoutingMode,
                directCountry = when (settings.directRoutingMode) {
                    DirectRoutingMode.AUTOMATIC -> country
                    DirectRoutingMode.IRAN_DIRECT -> "ir"
                    DirectRoutingMode.PROXY_ALL -> null
                },
                ipv4OnlyDns = country == "ir",
                bypassLan = settings.bypassLan,
                blockAds = settings.blockAds,
                excludedAppPackages = settings.excludedAppPackages.toSet()
            )
        }
    }
}
