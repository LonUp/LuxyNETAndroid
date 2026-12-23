package com.example.core

import android.app.AlarmManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.example.LuxyVpnApplication
import com.example.data.import.ProfileImporter
import com.example.data.local.SubscriptionEntity
import com.example.data.model.CountryConfidence
import com.example.data.model.CountrySource
import com.example.data.repository.LuxyVpnRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/** autoUpdateHours background refresh: alarms per subscription, receiver refresh, reschedule. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SubscriptionRefreshSchedulingTest {
    private lateinit var app: LuxyVpnApplication
    private lateinit var server: MockWebServer
    private val node = "vless://11111111-2222-3333-4444-555555555555@one.example:443?security=tls"

    @Before
    fun setUp() = runBlocking {
        app = ApplicationProvider.getApplicationContext()
        server = MockWebServer().apply { start() }
        setNetworkValidated(true)
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            app.repository.getAllProfiles().forEach { app.repository.deleteProfile(it.id) }
            app.repository.getAllSubscriptions().forEach { app.repository.deleteSubscriptionAndNodes(it.id) }
        }
    }

    @After
    fun tearDown() = runBlocking {
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            val subscriptions = app.repository.getAllSubscriptions()
            SubscriptionRefreshScheduler.cancelAll(app, subscriptions)
            subscriptions.forEach { app.repository.deleteSubscriptionAndNodes(it.id) }
        }
        server.shutdown()
    }

    private fun alarmCount(): Int =
        Shadows.shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.size

    private fun triggerAt(id: String): Long? =
        Shadows.shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.singleOrNull { alarm ->
            Shadows.shadowOf(alarm.operation).savedIntent.data?.schemeSpecificPart == id
        }?.triggerAtMs

    private fun setNetworkValidated(validated: Boolean) {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        Shadows.shadowOf(manager).setNetworkCapabilities(checkNotNull(manager.activeNetwork),
            ShadowNetworkCapabilities.newInstance().also {
                Shadows.shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                Shadows.shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                if (validated) Shadows.shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
        )
    }

    @Test
    fun scheduleAllArmsOneAlarmPerTimedSubscriptionAndSkipsDisabledOnes() {
        val now = System.currentTimeMillis()
        val timed = SubscriptionEntity(id = "timed", name = "Timed", url = "https://a.example",
            autoUpdateHours = 12, lastUpdatedAt = now - 3_600_000L)
        val off = SubscriptionEntity(id = "off", name = "Off", url = "https://b.example", autoUpdateHours = 0)
        val never = SubscriptionEntity(id = "never", name = "Never", url = "https://c.example", autoUpdateHours = -1)

        SubscriptionRefreshScheduler.scheduleAll(app, listOf(timed, off, never), now)
        assertEquals(1, alarmCount())

        // Re-scheduling must not duplicate alarms for the same subscription.
        SubscriptionRefreshScheduler.scheduleAll(app, listOf(timed, off, never), now)
        assertEquals(1, alarmCount())
    }

    @Test
    fun disablingOneAlarmLeavesOtherSubscriptionWithSameIdHashScheduled() {
        val now = System.currentTimeMillis()
        val first = SubscriptionEntity(id = "Aa", name = "First", url = "https://a.example", createdAt = now)
        val second = SubscriptionEntity(id = "BB", name = "Second", url = "https://b.example", createdAt = now)
        assertEquals(first.id.hashCode(), second.id.hashCode())

        SubscriptionRefreshScheduler.scheduleAll(app, listOf(first, second), now)
        assertEquals(2, alarmCount())
        val secondAlarm = requireNotNull(triggerAt(second.id))
        SubscriptionRefreshScheduler.scheduleAll(app, listOf(first.copy(autoUpdateHours = 0)), now)
        assertEquals(null, triggerAt(first.id))
        assertEquals(secondAlarm, triggerAt(second.id))
    }

    @Test
    fun alarmIsScheduledEvenWhenTheIntervalIsAlreadyOverdue() {
        val now = System.currentTimeMillis()
        val overdue = SubscriptionEntity(id = "due", name = "Due", url = "https://a.example",
            autoUpdateHours = 12, lastUpdatedAt = now - 48 * 3_600_000L)
        SubscriptionRefreshScheduler.scheduleAll(app, listOf(overdue), now)
        val scheduled = Shadows.shadowOf(app.getSystemService(AlarmManager::class.java)).peekNextScheduledAlarm()
        assertNotNull(scheduled)
        assertEquals(60_000L, scheduled!!.triggerAtMs - SystemClock.elapsedRealtime())
    }

    @Test
    fun overdueFailureRetainsLastSuccessAndSchedulesABoundedRetry() = runBlocking {
        val now = System.currentTimeMillis()
        val subscription = SubscriptionEntity(
            id = "failed", name = "Failed", url = server.url("/sub").toString(),
            autoUpdateHours = 12, lastUpdatedAt = now - 13 * 3_600_000L
        )
        app.repository.saveSubscription(subscription)
        server.enqueue(MockResponse().setResponseCode(503))
        val summary = ProfileImporter(app.repository).refreshSubscription(subscription.id)
        assertTrue(summary.failures.isNotEmpty())
        val failed = app.repository.getAllSubscriptions().single()
        assertEquals(subscription.lastUpdatedAt, failed.lastUpdatedAt)
        assertEquals("Failed", failed.lastStatus)

        val failedAt = requireNotNull(failed.lastRefreshFailedAt)
        assertEquals(1, failed.refreshFailureCount)
        SubscriptionRefreshScheduler.scheduleAll(app, listOf(failed), failedAt)
        assertEquals(900_000L, requireNotNull(triggerAt(subscription.id)) - SystemClock.elapsedRealtime())

        // Recreate the repository and re-arm one second before the recorded deadline.
        SubscriptionRefreshScheduler.cancel(app, subscription.id)
        val reloaded = LuxyVpnRepository(app.database, app.settingsDataStore).getAllSubscriptions()
        SubscriptionRefreshScheduler.scheduleAll(app, reloaded, failedAt + 899_000L)
        assertEquals(1_000L, requireNotNull(triggerAt(subscription.id)) - SystemClock.elapsedRealtime())
    }

    @Test
    fun repeatedFailuresBackOffUpToFourHoursOrTheNormalInterval() {
        val now = System.currentTimeMillis()
        val failed = SubscriptionEntity(
            id = "due", name = "Due", url = "https://a.example",
            autoUpdateHours = 12, lastUpdatedAt = now - 48 * 3_600_000L, lastRefreshFailedAt = now
        )
        val expectedDelays = listOf(15L, 30L, 60L, 120L, 240L, 240L)
        expectedDelays.forEachIndexed { index, minutes ->
            assertEquals(now + minutes * 60_000L, SubscriptionRefreshScheduler.nextDueAt(
                failed.copy(refreshFailureCount = index + 1)
            ))
        }
        assertEquals(now + 3_600_000L, SubscriptionRefreshScheduler.nextDueAt(
            failed.copy(autoUpdateHours = 1, refreshFailureCount = 6)
        ))
    }

    @Test
    fun receiverRefreshesTheDueSubscriptionAndReschedules() = runBlocking {
        val url = server.url("/sub").toString()
        server.enqueue(MockResponse().setBody(node).setHeader("profile-title", "Auto"))
        val subscription = SubscriptionEntity(
            id = "receiver-test", name = "R", url = url, autoUpdateHours = 6,
            lastUpdatedAt = System.currentTimeMillis() - 7 * 3_600_000L
        )
        app.repository.saveSubscription(subscription)
        SubscriptionRefreshScheduler.scheduleAll(app, listOf(subscription), System.currentTimeMillis())
        val alarmsBefore = alarmCount()

        SubscriptionRefreshReceiver().refreshDue(app, subscription.id)

        assertEquals(1, app.repository.getAllSubscriptions().single().nodeCount)
        assertEquals(alarmsBefore, alarmCount())
    }

    @Test
    fun receiverRefreshRetainsGeoIpEstimateAndDetectsNewNumericNodes() = runBlocking {
        val ir = node.replace("one.example", "5.160.0.1")
        val nl = node.replace("one.example", "91.108.4.1")
        server.enqueue(MockResponse().setBody("$ir#First"))
        val url = server.url("/geoip").toString()
        val seed = ProfileImporter(app.repository, app.countryDetector).importSubscriptionUrl(url)
        assertEquals(1, seed.subscriptions)
        val original = app.repository.getAllProfiles().single()
        assertEquals("IR", original.countryCode)
        assertEquals(CountrySource.GEOIP.name, original.countrySource)

        val subscription = app.repository.getAllSubscriptions().single()
        app.repository.saveSubscription(subscription.copy(lastUpdatedAt = System.currentTimeMillis() - 13 * 3_600_000L))
        server.enqueue(MockResponse().setBody("$ir#Renamed\n$nl#New"))
        SubscriptionRefreshReceiver().refreshDue(app, subscription.id)
        assertNotNull(triggerAt(subscription.id))
        val refreshed = app.repository.getAllProfiles().associateBy { it.address }
        val retained = refreshed.getValue("5.160.0.1")
        val added = refreshed.getValue("91.108.4.1")
        assertEquals(original.id, retained.id)
        assertEquals("Renamed", retained.name)
        assertEquals("IR", retained.countryCode)
        assertEquals("NL", added.countryCode)
        for (profile in refreshed.values) {
            assertEquals(CountryConfidence.ESTIMATED.name, profile.countryConfidence)
            assertEquals(CountrySource.GEOIP.name, profile.countrySource)
        }
    }

    @Test
    fun receiverRearmsAfterFailureAndDoesNotRefetchBeforeTheRetryDeadline() = runBlocking {
        val subscription = SubscriptionEntity(
            id = "failed-receiver", name = "R", url = server.url("/sub").toString(),
            lastUpdatedAt = System.currentTimeMillis() - 13 * 3_600_000L
        )
        app.repository.saveSubscription(subscription)
        server.enqueue(MockResponse().setResponseCode(503))
        SubscriptionRefreshReceiver().refreshDue(app, subscription.id)
        val failed = requireNotNull(app.repository.getSubscription(subscription.id))
        assertEquals(1, failed.refreshFailureCount)
        assertEquals(subscription.lastUpdatedAt, failed.lastUpdatedAt)

        SubscriptionRefreshScheduler.cancel(app, subscription.id)
        SubscriptionRefreshReceiver().refreshDue(app, subscription.id)
        val rearmedDelay = requireNotNull(triggerAt(subscription.id)) - SystemClock.elapsedRealtime()
        assertTrue("Re-armed retry delay was $rearmedDelay ms", rearmedDelay in 840_000L..901_000L)
        assertEquals(failed, app.repository.getSubscription(subscription.id))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun receiverIgnoresUnknownSubscriptions() = runBlocking {
        SubscriptionRefreshReceiver().refreshDue(app, "missing-id")
        assertTrue(app.repository.getAllSubscriptions().isEmpty())
    }

    @Test
    fun unvalidatedNetworkSkipsHttpAndAppliesBackoffAndDeletionCannotRearm() = runBlocking {
        setNetworkValidated(false)
        val subscription = SubscriptionEntity(
            id = "unvalidated", name = "Feed", url = server.url("/sub").toString(), createdAt = 1L
        )
        app.repository.saveSubscription(subscription)
        SubscriptionRefreshReceiver().refreshDue(app, subscription.id)
        assertEquals(0, server.requestCount)
        val failed = requireNotNull(app.repository.getSubscription(subscription.id))
        assertEquals(1, failed.refreshFailureCount)
        assertEquals(requireNotNull(failed.lastRefreshFailedAt) + 900_000L, SubscriptionRefreshScheduler.nextDueAt(failed))
        assertNotNull(triggerAt(subscription.id))

        SubscriptionRefreshScheduler.deleteSubscription(app, app.repository, subscription.id)
        SubscriptionRefreshReceiver().refreshDue(app, subscription.id)
        assertEquals(null, triggerAt(subscription.id))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun bootReceiverReArmsAlarmsForStoredSubscriptions() = runBlocking {
        app.repository.saveSubscription(
            SubscriptionEntity(id = "boot-test", name = "B", url = "https://a.example", autoUpdateHours = 3)
        )
        assertEquals(0, alarmCount())
        val receiver = SubscriptionBootReceiver()
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        withTimeout(20_000) {
            while (alarmCount() == 0) delay(50)
        }
        assertEquals(1, alarmCount())
    }
}
