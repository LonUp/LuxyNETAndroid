package com.example

import com.example.core.AutomaticServerSelector.SelectionPlan
import com.example.core.ConnectionTarget
import com.example.core.ConnectionTargetResolver
import com.example.core.ConnectionTargetResolver.ExactUnavailable
import com.example.core.ConnectionTargetResolver.UnavailableReason
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SubscriptionEntity
import com.example.data.model.HealthStatus
import com.example.data.model.SourceType
import com.example.data.model.StabilitySettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConnectionTargetResolverTest {
    private fun profile(id: String) = ServerProfileEntity(
        id = id, name = id, address = "$id.example.test",
        security = "TLS", uuidOrPassword = "11111111-2222-3333-4444-555555555555"
    )

    @Test
    fun exactIgnoresCooldownRankingAndTheTwelveCandidateCap() {
        val now = 100_000L
        val profiles = (1..16).map { rank ->
            profile("cooldown-$rank").copy(
                healthStatus = HealthStatus.FAILED.name, lastAttemptAt = now - 1000,
                cooldownUntilMs = now + rank * 1000, consecutiveFailures = 2
            )
        }
        val exact = profiles.last()
        val settings = StabilitySettings(activeProfileId = profiles.first().id)
        val ranked = ConnectionTargetResolver.resolve(ConnectionTarget.Automatic, profiles, emptyList(), settings, nowMs = now)
            as SelectionPlan.Candidates
        assertEquals(12, ranked.ordered.size)
        assertFalse(exact in ranked.ordered)
        val plan = ConnectionTargetResolver.resolve(ConnectionTarget.Exact(exact.id), profiles, emptyList(), settings, nowMs = now)
            as SelectionPlan.Candidates
        assertEquals(listOf(exact), plan.ordered)
    }

    @Test
    fun exactRejectionIsTypedAndDoesNotUseAnEligibleSibling() {
        val source = SubscriptionEntity(id = "feed", name = "Feed", url = "https://example.test/sub")
        val exact = profile("exact").copy(subscriptionId = source.id, sourceType = SourceType.SUBSCRIPTION.name)
        val sibling = profile("sibling")
        val target = ConnectionTarget.Exact(exact.id)
        fun plan(candidate: ServerProfileEntity?, subscriptions: List<SubscriptionEntity> = listOf(source)) =
            ConnectionTargetResolver.resolve(target, listOfNotNull(candidate, sibling), subscriptions, StabilitySettings())

        assertEquals(ExactUnavailable(UnavailableReason.MISSING), plan(null))
        assertEquals(ExactUnavailable(UnavailableReason.DISABLED), plan(exact.copy(isEnabled = false)))
        assertEquals(ExactUnavailable(UnavailableReason.UNSUPPORTED), plan(exact.copy(protocol = "unsupported")))
        assertEquals(ExactUnavailable(UnavailableReason.UNSUPPORTED), plan(exact.copy(healthStatus = HealthStatus.INVALID.name)))
        assertEquals(ExactUnavailable(UnavailableReason.SOURCE_DISABLED), plan(exact, emptyList()))
        assertEquals(ExactUnavailable(UnavailableReason.SOURCE_DISABLED), plan(exact, listOf(source.copy(isEnabledForConnection = false))))
        assertEquals(
            ExactUnavailable(UnavailableReason.SOURCE_DISABLED),
            ConnectionTargetResolver.resolve(
                ConnectionTarget.Exact(sibling.id), listOf(sibling, exact), listOf(source),
                StabilitySettings(manualConfigsEnabledForConnection = false)
            )
        )
    }
}
