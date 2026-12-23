package com.example.core

import com.example.core.AutomaticServerSelector.SelectionPlan
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SubscriptionEntity
import com.example.data.model.HealthStatus
import com.example.data.model.StabilitySettings

sealed interface ConnectionTarget {
    data object Automatic : ConnectionTarget
    data class Country(val code: String) : ConnectionTarget
    data class Exact(val profileId: String) : ConnectionTarget

    fun applyTo(settings: StabilitySettings): StabilitySettings = settings.copy(
        selectedProfileId = (this as? Exact)?.profileId,
        selectedCountryCode = (this as? Country)?.code
    )

    companion object {
        fun country(code: String?): ConnectionTarget =
            ServerCountryResolver.normalizeCode(code)?.let(::Country) ?: Automatic

        fun from(settings: StabilitySettings): ConnectionTarget =
            settings.selectedProfileId?.let(::Exact) ?: country(settings.selectedCountryCode)
    }
}

object ConnectionTargetResolver {
    const val EXACT_UNAVAILABLE = "The selected server is unavailable"

    enum class UnavailableReason { MISSING, DISABLED, UNSUPPORTED, SOURCE_DISABLED }

    data class ExactUnavailable(val reason: UnavailableReason) : SelectionPlan

    fun resolve(
        target: ConnectionTarget,
        profiles: List<ServerProfileEntity>,
        subscriptions: List<SubscriptionEntity>,
        settings: StabilitySettings,
        networkFingerprint: String? = null,
        previousActiveId: String? = settings.activeProfileId,
        nowMs: Long = System.currentTimeMillis()
    ): SelectionPlan {
        if (target is ConnectionTarget.Exact) {
            val profile = profiles.firstOrNull { it.id == target.profileId }
            val unavailable = exactUnavailableReason(profile, subscriptions, settings.manualConfigsEnabledForConnection)
            return if (unavailable != null) ExactUnavailable(unavailable)
            else SelectionPlan.Candidates(listOf(checkNotNull(profile)), AutomaticServerSelector.TierCounts())
        }
        return AutomaticServerSelector.buildPlan(
            profiles, subscriptions, settings.manualConfigsEnabledForConnection,
            (target as? ConnectionTarget.Country)?.code, previousActiveId, networkFingerprint, nowMs
        )
    }

    fun exactUnavailableReason(
        profile: ServerProfileEntity?,
        subscriptions: List<SubscriptionEntity>,
        manualEnabled: Boolean
    ): UnavailableReason? {
        if (profile == null) return UnavailableReason.MISSING
        if (!profile.isEnabled) return UnavailableReason.DISABLED
        if (!ClientPolicy.isSupported(profile) || HealthStatus.parse(profile.healthStatus) == HealthStatus.INVALID) {
            return UnavailableReason.UNSUPPORTED
        }
        val enabledIds = subscriptions.filter { it.isEnabledForConnection }.mapTo(HashSet()) { it.id }
        return if (AutomaticServerSelector.isProfileFromEnabledSource(profile, enabledIds, manualEnabled)) null
        else UnavailableReason.SOURCE_DISABLED
    }

    /** In priority order for choosing a duplicate keeper; all three IDs are protected. */
    fun protectedIds(liveId: String?, selectedId: String?, lastActiveId: String?): Set<String> =
        setOfNotNull(liveId, selectedId, lastActiveId)

    fun isSameServer(first: ServerProfileEntity, second: ServerProfileEntity?): Boolean =
        second != null && first.id == second.id && first.sourceType == second.sourceType &&
            first.subscriptionId == second.subscriptionId &&
            ConfigFingerprint.compute(first) == ConfigFingerprint.compute(second)
}

internal val SelectionPlan.failureMessage: String?
    get() = when (this) {
        SelectionPlan.EmptyLibrary -> "Import a supported server first"
        SelectionPlan.NoSourcesEnabled -> "All connection sources are disabled. Enable at least one source in Subscriptions"
        SelectionPlan.AllConfigsDisabled -> "All configurations in enabled sources are disabled"
        SelectionPlan.NoSupportedConfigs -> "No supported configurations in enabled sources"
        is SelectionPlan.NoServersForCountry -> "No servers available for the selected country"
        is ConnectionTargetResolver.ExactUnavailable -> ConnectionTargetResolver.EXACT_UNAVAILABLE
        is SelectionPlan.Candidates -> if (ordered.isEmpty()) "No supported server is available" else null
    }
