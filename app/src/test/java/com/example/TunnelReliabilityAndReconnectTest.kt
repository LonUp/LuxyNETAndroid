package com.example.vpn

import android.app.Application
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import android.net.LinkAddress
import android.net.LinkProperties
import com.example.core.ExitCountryVerifier
import com.example.core.ConnectionTarget
import com.example.core.ConnectionTargetResolver
import com.example.core.DirectRoutingMode
import com.example.core.AutomaticServerSelector.SelectionPlan
import com.example.core.VpnMode
import com.example.core.VpnPosture
import com.example.core.TunnelLeakChecker
import com.example.core.VpnPostureInspector
import com.example.data.local.LuxyVpnDatabase
import com.example.data.local.PendingRestoreSettings
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SettingsDataStore
import com.example.data.model.ConnectionState
import com.example.data.model.CountryConfidence
import com.example.data.model.CountrySource
import com.example.data.model.ErrorCategory
import com.example.data.model.StabilitySettings
import com.example.data.model.TunnelTelemetry
import com.example.data.model.VerificationState
import com.example.data.repository.LuxyVpnRepository
import com.example.R
import com.example.directVerificationTransport
import com.example.xraycore.TunnelConnectivityCheck
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class TunnelReliabilityAndReconnectTest {
    private lateinit var context: Application
    private lateinit var database: LuxyVpnDatabase
    private lateinit var repository: LuxyVpnRepository
    private lateinit var server: MockWebServer
    private lateinit var serviceStarts: Channel<Long>
    private var manager: TunnelManager? = null

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, LuxyVpnDatabase::class.java).build()
        repository = LuxyVpnRepository(database, SettingsDataStore(context))
        repository.updateSettings { StabilitySettings() }
        server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        serviceStarts = Channel(Channel.UNLIMITED)
    }

    @After
    fun tearDown() = runBlocking {
        manager?.disconnectAndAwait("test cleanup")
        server.shutdown()
        database.close()
    }

    private fun profile(
        id: String,
        country: String? = "DE",
        confidence: CountryConfidence = CountryConfidence.ESTIMATED
    ) = ServerProfileEntity(
        id = id,
        name = id,
        address = "$id.example.com",
        port = 443,
        protocol = "VLESS",
        security = "TLS",
        transport = "TCP",
        uuidOrPassword = "11111111-2222-3333-4444-555555555555",
        countryCode = country,
        countryConfidence = confidence.name,
        countrySource = if (confidence == CountryConfidence.VERIFIED) {
            CountrySource.EXIT_VERIFIED.name
        } else {
            CountrySource.METADATA.name
        }
    )

    private fun createManager(
        recoveryDelay: (Int) -> Long = { 0L },
        dnsProbe: suspend () -> Boolean = { true },
        trafficStats: () -> Pair<Long, Long> = { 0L to 0L },
        vpnPostureProvider: () -> VpnPosture? = { VpnPosture(hasIpv6TunRoute = true, hasVpnDnsOnly = true) },
        geoIpLookup: (String) -> String? = { "DE" },
        networkSnapshotProvider: () -> NetworkSnapshot = { NetworkSnapshot(true, "Wi-Fi", "wifi:test") },
        serviceContext: Context = context
    ): TunnelManager = TunnelManager(
        context = object : ContextWrapper(serviceContext) {
            override fun startForegroundService(service: Intent): ComponentName? =
                super.startForegroundService(service).also {
                    if (service.action == LuxyVpnService.ACTION_START) {
                        serviceStarts.trySend(service.getLongExtra(LuxyVpnService.EXTRA_ATTEMPT_ID, -1L)).getOrThrow()
                    }
                }
        },
        repository = repository,
        connectivityCheck = TunnelConnectivityCheck(
            endpoints = listOf("http://127.0.0.1:${server.port}/check"),
            overallTimeoutMs = 2_000L,
            callTimeoutMs = 1_500L
        ),
        exitCountryVerifier = ExitCountryVerifier(
            endpoints = listOf("http://127.0.0.1:${server.port}/exit"),
            overallTimeoutMs = 2_000L,
            callTimeoutMs = 1_500L,
            geoIpLookup = geoIpLookup
        ),
        leakChecker = TunnelLeakChecker(dnsProbe = dnsProbe),
        networkMonitorFactory = { app ->
            NetworkMonitor(app, debounceMs = 0L, snapshotProvider = networkSnapshotProvider).apply {
                // An initially offline emission could otherwise arrive after Connect starts.
                publishSnapshot(networkSnapshotProvider())
            }
        },
        trafficStatsProvider = trafficStats,
        recoveryDelayMs = recoveryDelay,
        vpnPostureProvider = vpnPostureProvider,
        verificationTransport = { directVerificationTransport() }
    ).also { manager = it }

    private fun enqueueCheck(code: Int = 204) {
        server.enqueue(MockResponse().setResponseCode(code))
    }

    private fun enqueueExit(country: String? = "DE") {
        val location = country?.let { "loc=$it\n" }.orEmpty()
        server.enqueue(MockResponse().setBody("ip=198.51.100.17\n$location"))
    }

    private suspend fun awaitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            delay(10L)
        }
        assertTrue("Condition was not met within ${timeoutMs}ms", condition())
    }

    private suspend fun saveProfiles(vararg profiles: ServerProfileEntity) {
        repository.saveProfiles(profiles.toList())
    }

    private suspend fun connectAndVerify(
        tunnelManager: TunnelManager,
        profiles: List<ServerProfileEntity>,
        selectedCountryCode: String? = null,
        readMode: () -> VpnMode? = { null }
    ): Long {
        enqueueCheck()
        enqueueExit()
        tunnelManager.connectCandidates(profiles, ConnectionTarget.country(selectedCountryCode))
        val attempt = awaitServiceStart(tunnelManager)
        assertEquals(profiles.first().id, tunnelManager.telemetry.value.activeNode?.id)
        tunnelManager.onTunnelEstablished(attempt, readMode = readMode)
        withTimeout(5_000) { tunnelManager.telemetry.first { it.connectionState == ConnectionState.CONNECTED } }
        return attempt
    }

    private suspend fun awaitServiceStart(tm: TunnelManager): Long = withTimeout(5_000) {
        serviceStarts.receive().also { assertEquals("Service start generation", tm.currentAttemptId(), it) }
    }

    @Test
    fun unexpectedCoreFailureRetriesCurrentServerAndRecovers() = runBlocking {
        val first = profile("first")
        val alternate = profile("alternate")
        saveProfiles(first, alternate)
        val tm = createManager()
        val initialAttempt = connectAndVerify(tm, listOf(first, alternate))

        tm.onTunnelFailed(initialAttempt, "connection timed out")
        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                tm.currentAttemptId() > initialAttempt && tm.telemetry.value.activeNode?.id == first.id
        }
        enqueueCheck()
        enqueueExit()
        val retryAttempt = awaitServiceStart(tm)
        tm.onTunnelEstablished(retryAttempt)
        awaitUntil { tm.telemetry.value.connectionState == ConnectionState.CONNECTED }

        assertEquals(first.id, tm.telemetry.value.activeNode?.id)
        assertEquals(VerificationState.VERIFIED, tm.telemetry.value.verificationState)
        assertTrue(tm.telemetry.value.reconnectAttempt > 0)
        assertEquals(ErrorCategory.NONE, tm.telemetry.value.lastErrorCategory)
    }

    @Test
    fun alwaysOnUsesExactAndExhaustsRecoveryOnThatServerAlone() = runBlocking {
        val selected = profile("only-exact")
        val sibling = profile("preferred-sibling").copy(isPinned = true)
        saveProfiles(sibling, selected)
        repository.updateSettings(ConnectionTarget.Exact(selected.id)::applyTo)
        val tm = createManager()
        enqueueCheck()
        enqueueExit()
        checkNotNull(tm.onAlwaysOnStart()).join()
        var attempt = awaitServiceStart(tm)
        assertEquals(selected.id, tm.telemetry.value.activeNode?.id)
        tm.onTunnelEstablished(attempt)
        withTimeout(5_000) { tm.telemetry.first { it.connectionState == ConnectionState.CONNECTED } }

        repeat(5) {
            tm.onTunnelFailed(attempt, "Remote server refused connection")
            val retry = awaitServiceStart(tm)
            assertTrue(retry > attempt)
            attempt = retry
            assertEquals(selected.id, tm.telemetry.value.activeNode?.id)
            assertEquals(it + 1, tm.telemetry.value.reconnectAttempt)
        }
        tm.onTunnelFailed(attempt, "Remote server refused connection")
        withTimeout(5_000) { tm.telemetry.first { it.connectionState == ConnectionState.ERROR } }
        assertTrue(serviceStarts.tryReceive().isFailure)
        assertEquals(selected.id, repository.getSettings().selectedProfileId)
    }

    @Test
    fun selectingTheLiveExactServerKeepsTheAttemptAndRevalidationProtectsTheHealthyTunnel() = runBlocking {
        val live = profile("live-exact")
        val other = profile("other-exact")
        saveProfiles(live, other)
        val tm = createManager()
        val attempt = connectAndVerify(tm, listOf(live, other))
        val request = tm.currentRequestId()
        assertEquals(TargetChange.Applied, tm.changeTarget(ConnectionTarget.Exact(live.id), request))
        assertEquals(live.id, repository.getSettings().selectedProfileId)
        assertEquals(TargetChange.ConfirmReconnect, tm.changeTarget(ConnectionTarget.Exact(other.id), request))
        repository.setProfileEnabled(other.id, false)
        assertEquals(
            TargetChange.Unavailable(ConnectionTargetResolver.ExactUnavailable(ConnectionTargetResolver.UnavailableReason.DISABLED)),
            tm.changeTarget(ConnectionTarget.Exact(other.id), request, reconnectConfirmed = true)
        )
        assertEquals(live.id, repository.getSettings().selectedProfileId)
        assertEquals(ConnectionState.CONNECTED, tm.telemetry.value.connectionState)
        assertEquals(attempt, tm.currentAttemptId())
        assertEquals(request, tm.currentRequestId())
        assertTrue(serviceStarts.tryReceive().isFailure)

        repository.setProfileEnabled(live.id, false)
        assertEquals(ConnectionState.CONNECTED, tm.telemetry.value.connectionState)
        repository.setProfileEnabled(other.id, true)
        tm.onTunnelFailed(attempt, "Connection timed out")
        val failed = withTimeout(5_000) { tm.telemetry.first { it.connectionState == ConnectionState.ERROR } }
        assertEquals(ConnectionTargetResolver.EXACT_UNAVAILABLE, failed.lastError)
        assertTrue(serviceStarts.tryReceive().isFailure)
    }

    @Test
    fun livePolicyUsesPreparedSettingsAndExplicitReconnectUsesTheLatestExactTargetSettings() = runBlocking {
        val exact = profile("traffic-rules-exact")
        val sibling = profile("traffic-rules-sibling").copy(isPinned = true)
        saveProfiles(exact, sibling)
        repository.updateSettings { settings ->
            ConnectionTarget.Exact(exact.id).applyTo(settings).copy(excludedAppPackages = setOf("com.example.old"))
        }
        val tm = createManager()
        val request = tm.currentRequestId()
        assertTrue(tm.connectSelectedTargetIfIdle(request) is SelectionPlan.Candidates)
        val beforeAttempt = awaitServiceStart(tm)
        val oldPolicy = checkNotNull(tm.tunSpec(beforeAttempt)).policy

        repository.updateSettings {
            it.copy(directRoutingMode = DirectRoutingMode.IRAN_DIRECT, bypassLan = false, blockAds = false,
                excludedAppPackages = setOf("com.example.installed", "com.example.missing"))
        }
        enqueueCheck()
        enqueueExit()
        tm.onTunnelEstablished(beforeAttempt, appliedExcludedAppCount = 1)
        val before = withTimeout(5_000) { tm.telemetry.first { it.connectionState == ConnectionState.CONNECTED } }
        assertEquals(oldPolicy, before.trafficPolicy)
        assertFalse(oldPolicy.matches(repository.getSettings()))
        assertEquals(1, before.appliedExcludedAppCount)
        assertEquals(beforeAttempt, tm.currentAttemptId())
        assertTrue(serviceStarts.tryReceive().isFailure)

        val liveRequest = tm.currentRequestId()
        repository.setProfileEnabled(exact.id, false)
        assertEquals(ConnectionTargetResolver.ExactUnavailable(ConnectionTargetResolver.UnavailableReason.DISABLED),
            tm.reconnectWithTrafficRules(liveRequest))
        assertEquals(beforeAttempt, tm.currentAttemptId())
        assertEquals(ConnectionState.CONNECTED, tm.telemetry.value.connectionState)
        repository.setProfileEnabled(exact.id, true)

        val candidates = tm.reconnectWithTrafficRules(liveRequest) as SelectionPlan.Candidates
        assertEquals(listOf(exact.id), candidates.ordered.map { it.id })
        val nextAttempt = awaitServiceStart(tm)
        assertTrue(nextAttempt > beforeAttempt)
        assertNull(tm.tunSpec(beforeAttempt))
        assertNull(tm.reconnectWithTrafficRules(liveRequest))
        assertTrue(serviceStarts.tryReceive().isFailure)

        enqueueCheck()
        enqueueExit()
        tm.onTunnelEstablished(beforeAttempt, appliedExcludedAppCount = 99)
        tm.onTunnelEstablished(nextAttempt, appliedExcludedAppCount = 1) { VpnMode(true, true) }
        val active = withTimeout(5_000) { tm.telemetry.first { it.connectionState == ConnectionState.CONNECTED } }
        assertEquals(exact.id, active.activeNode?.id)
        assertEquals(DirectRoutingMode.IRAN_DIRECT, active.trafficPolicy?.directRoutingMode)
        assertTrue(checkNotNull(active.trafficPolicy).matches(repository.getSettings()))
        assertEquals(1, active.appliedExcludedAppCount)
        assertEquals(true, active.lockdownEnabled)
        assertNull(tm.reconnectWithTrafficRules(tm.currentRequestId()))
        assertEquals(nextAttempt, tm.currentAttemptId())
        assertTrue(tm.disconnectAndAwait())
        assertNull(tm.telemetry.value.trafficPolicy)
        assertEquals(0, tm.telemetry.value.appliedExcludedAppCount)
    }

    @Test
    fun tileAdmissionRequiresConsentAndUsesTheCurrentExactCountryOrAutomaticPlan() = runBlocking {
        val automatic = profile("tile-automatic", country = "US").copy(isPinned = true)
        val country = profile("tile-country", country = "DE")
        val exact = profile("tile-exact", country = "FI")
        saveProfiles(automatic, country, exact)
        val tm = createManager()
        val initialRequest = tm.currentRequestId()
        ShadowVpnService.setPrepareResult(Intent("test.vpn.CONSENT"))
        assertFalse(tm.connectFromQuickSettings())
        assertEquals(initialRequest, tm.currentRequestId())
        ShadowVpnService.setPrepareResult(null)

        repository.updateSettings(ConnectionTarget.Exact("missing")::applyTo)
        assertFalse(tm.connectFromQuickSettings())
        repository.updateSettings(ConnectionTarget.Country("BR")::applyTo)
        assertFalse(tm.connectFromQuickSettings())
        repository.updateSettings { ConnectionTarget.Automatic.applyTo(it).copy(manualConfigsEnabledForConnection = false) }
        assertFalse(tm.connectFromQuickSettings())
        assertTrue(serviceStarts.tryReceive().isFailure)

        val targets = listOf(
            ConnectionTarget.Exact(exact.id) to exact,
            ConnectionTarget.Country("DE") to country,
            ConnectionTarget.Automatic to automatic
        )
        for ((target, selected) in targets) {
            repository.updateSettings { target.applyTo(it).copy(manualConfigsEnabledForConnection = true) }
            assertTrue(tm.connectFromQuickSettings())
            awaitServiceStart(tm)
            assertEquals(ConnectionState.CONNECTING, tm.telemetry.value.connectionState)
            assertEquals(selected.id, tm.telemetry.value.activeNode?.id)
            assertFalse(tm.connectFromQuickSettings())
            assertTrue(tm.disconnectAndAwait("test cleanup"))
        }
    }

    @Test
    fun tileAdmissionRefusesAnActiveRestoreAndAnUnreconciledRestoreJournal() = runBlocking {
        saveProfiles(profile("tile-profile"))
        ShadowVpnService.setPrepareResult(null)
        val tm = createManager()
        val restoreEntered = CompletableDeferred<Unit>()
        val restoreMayFinish = CompletableDeferred<Unit>()
        val restore = async {
            tm.whileDisconnectedForRestore {
                restoreEntered.complete(Unit)
                restoreMayFinish.await()
                Result.success(Unit)
            }
        }
        try {
            withTimeout(5_000) {
                restoreEntered.await()
                assertFalse(tm.connectFromQuickSettings())
                assertTrue(restore.isActive)
                assertEquals(ConnectionState.DISCONNECTED, tm.telemetry.value.connectionState)
                assertTrue(serviceStarts.tryReceive().isFailure)
            }
        } finally {
            restoreMayFinish.complete(Unit)
        }
        assertTrue(restore.await().isSuccess)

        val journal = PendingRestoreSettings(null, true, "en", "{}", null, "AUTOMATIC", true, true)
        database.pendingRestoreSettingsDao().save(journal)
        assertFalse(tm.connectFromQuickSettings())
        assertEquals(journal, database.pendingRestoreSettingsDao().get())
        assertTrue(serviceStarts.tryReceive().isFailure)
    }

    @Test
    fun diagnosticAdmissionIsStricterThanSubscriptionAndInvalidatesOnPhysicalGenerationChange() = runBlocking {
        val selected = profile("diagnostic-profile")
        saveProfiles(selected)
        val tm = createManager(networkSnapshotProvider = { NetworkSnapshot(true, "Wi-Fi", "wifi:test", 50L) })
        assertNull(tm.verifiedDiagnosticRoute())
        val attempt = connectAndVerify(tm, listOf(selected))
        val route = checkNotNull(tm.verifiedDiagnosticRoute())
        assertEquals(attempt, route.attemptId)
        assertSame(tm.subscriptionEndpoint(), route.endpoint)
        assertTrue(route.isCurrent())

        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Wi-Fi", "wifi:test", 51L))
        assertFalse(route.isCurrent())
        assertNull(tm.verifiedDiagnosticRoute())
        assertEquals(attempt, tm.currentAttemptId())
    }

    @Test
    fun alwaysOnWithDeletedExactServerDoesNotStartASibling() = runBlocking {
        val selected = profile("deleted")
        saveProfiles(selected, profile("still-available"))
        repository.updateSettings(ConnectionTarget.Exact(selected.id)::applyTo)
        repository.deleteProfile(selected.id)
        val tm = createManager()
        checkNotNull(tm.onAlwaysOnStart()).join()
        assertEquals(ConnectionState.ERROR, tm.telemetry.value.connectionState)
        assertEquals(ConnectionTargetResolver.EXACT_UNAVAILABLE, tm.telemetry.value.lastError)
        assertEquals(selected.id, repository.getSettings().selectedProfileId)
        assertTrue(serviceStarts.tryReceive().isFailure)
    }

    @Test
    fun acceptedInconclusiveRecoveryStartsAFreshBudgetAfterThePreviousWindow() = runBlocking {
        val profiles = (1..6).map { profile("fresh-budget-$it") }
        saveProfiles(*profiles.toTypedArray())
        val delays = mutableListOf<Int>()
        val tm = createManager(geoIpLookup = { null }, recoveryDelay = { delays += it; 0L })
        val initial = connectAndVerify(tm, profiles)
        tm.onTunnelFailed(initial, "connection timed out")
        val firstRecovery = awaitServiceStart(tm)
        enqueueCheck()
        enqueueExit(country = null)
        tm.onTunnelEstablished(firstRecovery)
        val accepted = withTimeout(5_000) { tm.telemetry.first { it.connectionState == ConnectionState.CONNECTED } }
        assertEquals(VerificationState.INCONCLUSIVE, accepted.verificationState)
        assertEquals(1, accepted.reconnectAttempt)

        ShadowSystemClock.advanceBy(Duration.ofSeconds(36))
        var lost = firstRecovery
        repeat(5) {
            tm.onTunnelFailed(lost, "connection timed out")
            lost = awaitServiceStart(tm)
            assertEquals(ConnectionState.FAILOVER, tm.telemetry.value.connectionState)
            assertEquals(it + 1, tm.telemetry.value.reconnectAttempt)
        }
        tm.onTunnelFailed(lost, "connection timed out")
        withTimeout(5_000) { tm.telemetry.first { it.connectionState == ConnectionState.ERROR } }
        assertEquals(listOf(1, 1, 2, 3, 4, 5), delays)
    }

    @Test
    fun sameFingerprintDifferentNetworkReverifiesAndResamplesLockdown() = runBlocking {
        val node = profile("same-fingerprint")
        saveProfiles(node)
        val original = NetworkSnapshot(true, "Wi-Fi", "wifi:same", networkHandle = 10L)
        val mode = AtomicReference(VpnMode(true, false))
        val tm = createManager(networkSnapshotProvider = { original })
        val attempt = connectAndVerify(tm, listOf(node), readMode = mode::get)
        assertEquals(false, tm.telemetry.value.lockdownEnabled)
        mode.set(VpnMode(true, true))
        enqueueCheck()
        server.enqueue(MockResponse().setBody("ip=198.51.100.18\nloc=DE\n"))
        tm.onNetworkSnapshotForTest(original.copy(networkHandle = 11L))
        val reverified = withTimeout(5_000) { tm.telemetry.first { it.exitIp == "198.51.100.18" } }
        assertEquals(VerificationState.VERIFIED, reverified.verificationState)
        assertEquals(true, reverified.lockdownEnabled)
        assertEquals("wifi:same", reverified.networkFingerprint)
        assertEquals(attempt, tm.currentAttemptId())
        assertEquals(4, server.requestCount)
    }

    @Test
    fun countrySwitchKeepsConnectedTunnelWhenTheTargetDisappearsBeforeCommit() = runBlocking {
        val us = profile("connected-us", "US")
        val de = profile("about-to-disappear")
        saveProfiles(us, de)
        repository.updateSettings(ConnectionTarget.Country("US")::applyTo)
        val tm = createManager(geoIpLookup = { "US" })
        val attempt = connectAndVerify(tm, listOf(us), "US")
        assertTrue(repository.getAllProfiles().any { it.id == de.id })
        val deleting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val refresh = async {
            // Hold the library transaction as if a refresh were replacing the last DE candidate.
            database.withTransaction {
                deleting.complete(Unit)
                release.await()
                database.serverProfileDao().deleteById(de.id)
            }
        }
        try {
            withTimeout(5_000) { deleting.await() }
            val switch = async(start = CoroutineStart.UNDISPATCHED) {
                tm.changeTarget(ConnectionTarget.Country("DE"), tm.currentRequestId(), reconnectConfirmed = true)
            }
            assertFalse(switch.isCompleted)
            release.complete(Unit)
            withTimeout(5_000) { refresh.await() }
            assertEquals(
                TargetChange.Unavailable(SelectionPlan.NoServersForCountry("DE")),
                withTimeout(5_000) { switch.await() }
            )
            assertEquals("US", repository.getSettings().selectedCountryCode)
            assertEquals(ConnectionState.CONNECTED, tm.telemetry.value.connectionState)
            assertEquals(us.id, tm.telemetry.value.activeNode?.id)
            assertEquals(attempt, tm.currentAttemptId())
            assertTrue(serviceStarts.tryReceive().isFailure)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun disconnectWaitsForItsServiceAcknowledgmentAndLateStopDoesNotReplaceNewAttempt() = runBlocking {
        val node = profile("acknowledged-stop")
        saveProfiles(node)
        val stops = Channel<Long>(Channel.UNLIMITED)
        val tm = createManager(serviceContext = object : ContextWrapper(context) {
            override fun startService(service: Intent): ComponentName? = super.startService(service).also {
                if (service.action == LuxyVpnService.ACTION_STOP) {
                    stops.trySend(service.getLongExtra(LuxyVpnService.EXTRA_ATTEMPT_ID, -1)).getOrThrow()
                }
            }
        })
        connectAndVerify(tm, listOf(node))
        val service = Robolectric.buildService(LuxyVpnService::class.java).get()
        tm.onServiceCreated(service)
        try {
            val first = async { tm.disconnectAndAwait("test the service acknowledgment") }
            val cutoff = withTimeout(5_000) { stops.receive() }
            assertEquals(ConnectionState.DISCONNECTING, tm.telemetry.value.connectionState)
            tm.onServiceStopped(cutoff - 1, true)
            assertFalse(first.isCompleted)
            tm.onServiceStopped(cutoff, true)
            assertTrue(withTimeout(5_000) { first.await() })
            assertEquals(ConnectionState.DISCONNECTED, tm.telemetry.value.connectionState)
            assertNull(tm.telemetry.value.lockdownEnabled)
            assertEquals("offline", tm.telemetry.value.networkFingerprint)

            connectAndVerify(tm, listOf(node))
            val oldStop = async { tm.disconnectAndAwait("stop immediately before restart") }
            val oldCutoff = withTimeout(5_000) { stops.receive() }
            tm.connectCandidates(listOf(node))
            val next = awaitServiceStart(tm)
            tm.onServiceStopped(oldCutoff, true)
            assertTrue(withTimeout(5_000) { oldStop.await() })
            assertEquals(next, tm.currentAttemptId())
            assertEquals(ConnectionState.CONNECTING, tm.telemetry.value.connectionState)
        } finally {
            tm.onServiceDestroyed(-1, instance = service)
        }
    }

    @Test
    fun returningToPreviousNetworkRefreshesExitCountryBeforeKeepingSession() = runBlocking {
        val first = profile("returning-network-first")
        val second = profile("returning-network-fallback")
        saveProfiles(first, second)
        val tm = createManager(
            geoIpLookup = { ip -> if (ip == "198.51.100.18") "NL" else "DE" }
        )
        val initialAttempt = connectAndVerify(tm, listOf(first, second), selectedCountryCode = "DE")

        enqueueCheck()
        enqueueExit()
        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Cellular", "cellular:return"))
        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.CONNECTED &&
                tm.telemetry.value.networkFingerprint == "cellular:return" &&
                tm.telemetry.value.verificationState == VerificationState.VERIFIED
        }

        enqueueCheck()
        server.enqueue(MockResponse().setBody("ip=198.51.100.18\nloc=NL\n"))
        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Wi-Fi", "wifi:test"))
        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                tm.currentAttemptId() > initialAttempt &&
                tm.telemetry.value.activeNode?.id == second.id
        }
    }

    @Test
    fun healthyNetworkHandoffKeepsServerAndBrokenHandoffStartsRecovery() = runBlocking {
        val first = profile("first")
        val alternate = profile("alternate")
        saveProfiles(first, alternate)
        val tm = createManager()
        val initialAttempt = connectAndVerify(tm, listOf(first, alternate))

        enqueueCheck()
        enqueueExit()
        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Cellular", "cellular:one"))
        awaitUntil {
            tm.telemetry.value.networkFingerprint == "cellular:one" &&
                tm.telemetry.value.verificationState == VerificationState.VERIFIED
        }
        assertEquals(ConnectionState.CONNECTED, tm.telemetry.value.connectionState)
        assertEquals(initialAttempt, tm.currentAttemptId())
        assertEquals(first.id, tm.telemetry.value.activeNode?.id)

        enqueueCheck(code = 500)
        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Wi-Fi", "wifi:two"))
        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                tm.currentAttemptId() > initialAttempt
        }
        assertEquals(first.id, tm.telemetry.value.activeNode?.id)
    }

    @Test
    fun secondNetworkHandoffKeepsSessionWhenItCancelsInFlightReachabilityProbe() = runBlocking {
        val node = profile("rapid-handoffs")
        saveProfiles(node)
        val tm = createManager(recoveryDelay = { 10_000L })
        val attempt = connectAndVerify(tm, listOf(node))
        withContext(Dispatchers.IO) {
            assertEquals("/check", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            assertEquals("/exit", server.takeRequest(5, TimeUnit.SECONDS)?.path)
        }

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        enqueueCheck()
        server.enqueue(MockResponse().setBody("ip=198.51.100.18\nloc=DE\n"))
        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Cellular", "cellular:first"))
        val firstProbe = withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }
        assertEquals("The first handoff probe must be in flight", "/check", firstProbe?.path)

        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Wi-Fi", "wifi:latest"))
        awaitUntil {
            val state = tm.telemetry.value
            state.connectionState != ConnectionState.CONNECTED ||
                (state.networkFingerprint == "wifi:latest" && state.verificationState == VerificationState.VERIFIED)
        }
        val telemetry = tm.telemetry.value
        assertEquals(
            "Recovery recorded: ${ReflectionHelpers.getField<String>(tm, "lastRecoveryOriginalMessage")}",
            ConnectionState.CONNECTED,
            telemetry.connectionState
        )
        assertEquals("wifi:latest", telemetry.networkFingerprint)
        assertEquals(VerificationState.VERIFIED, telemetry.verificationState)
        assertEquals("198.51.100.18", telemetry.exitIp)
        assertEquals(attempt, tm.currentAttemptId())
        assertEquals(0, repository.getAllProfiles().single().consecutiveFailures)
    }

    @Test
    fun networkLossWaitsWithoutCooldownAndRecoveryResumesWhenRestored() = runBlocking {
        val first = profile("first")
        val alternate = profile("alternate")
        saveProfiles(first, alternate)
        val tm = createManager()
        val attempt = connectAndVerify(tm, listOf(first, alternate))

        tm.onNetworkSnapshotForTest(NetworkSnapshot(false, "None", "offline"))
        awaitUntil { tm.telemetry.value.connectionState == ConnectionState.RECONNECTING }
        tm.onTunnelFailed(attempt, "VPN core stopped")
        delay(50L)
        assertEquals(0, repository.getAllProfiles().first { it.id == first.id }.consecutiveFailures)
        assertEquals("Waiting for network to reconnect…", tm.telemetry.value.lastError)

        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Cellular", "cellular:restored"))
        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                tm.currentAttemptId() > attempt
        }
        assertTrue(tm.telemetry.value.reconnectAttempt > 0)
    }
    @Test
    fun newConnectCancelsPendingRecovery() = runBlocking {
        val first = profile("first")
        val second = profile("second")
        saveProfiles(first, second)
        val tm = createManager(recoveryDelay = { 5_000L })
        val initialAttempt = connectAndVerify(tm, listOf(first, second))

        tm.onTunnelFailed(initialAttempt, "connection timed out")
        awaitUntil { tm.telemetry.value.connectionState == ConnectionState.FAILOVER }
        tm.connectCandidates(listOf(second), ConnectionTarget.Country("DE"))
        awaitUntil {
            tm.currentAttemptId() > initialAttempt &&
                tm.telemetry.value.activeNode?.id == second.id &&
                tm.telemetry.value.connectionState == ConnectionState.CONNECTING
        }
        val explicitAttempt = tm.currentAttemptId()
        delay(100L)

        assertEquals(explicitAttempt, tm.currentAttemptId())
        assertEquals(second.id, tm.telemetry.value.activeNode?.id)
        assertEquals(ConnectionState.CONNECTING, tm.telemetry.value.connectionState)
        assertTrue(tm.disconnectAndAwait("cancel new connection"))
    }

    @Test
    fun networkMonitorStartStopIsIdempotent() {
        val monitor = NetworkMonitor(context, debounceMs = 0L)
        monitor.start()
        monitor.start()
        monitor.stop()
        monitor.stop()
        monitor.start()
        monitor.stop()
    }

    @Test
    fun postureInspectionSelectsLuxyTunInsteadOfAnUnrelatedActiveVpn() {
        fun vpnWithAddress(address: String) = LinkProperties().apply {
            val linkAddress = ReflectionHelpers.callConstructor(
                LinkAddress::class.java, ReflectionHelpers.ClassParameter.from(String::class.java, address)
            )
            ReflectionHelpers.callInstanceMethod<Boolean>(
                this, "addLinkAddress", ReflectionHelpers.ClassParameter.from(LinkAddress::class.java, linkAddress)
            )
        }
        val unrelatedVpn = vpnWithAddress("10.89.0.2/24")
        val luxyTun = vpnWithAddress("10.89.0.1/24")

        assertSame(
            luxyTun,
            VpnPostureInspector.findLuxyTunLinkProperties(sequenceOf(unrelatedVpn, luxyTun))
        )
        assertNull(VpnPostureInspector.findLuxyTunLinkProperties(sequenceOf(unrelatedVpn)))
    }

    @Test
    fun notificationExtrasUseLocalizedGenericConnectionState() {
        val controller = Robolectric.buildService(LuxyVpnService::class.java).create()
        val service = controller.get()
        try {
            val notification = service.buildNotification(ConnectionState.FAILOVER)
            assertEquals(
                service.getString(R.string.app_name),
                notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            )
            assertEquals(
                service.getString(R.string.details_status_failover),
                notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            )
            assertEquals(
                service.getString(R.string.minimal_connected),
                service.buildNotification(ConnectionState.CONNECTED)
                    .extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun explicitDisconnectPreventsReconnectAfterNetworkEvents() = runBlocking {
        val first = profile("first")
        saveProfiles(first)
        val tm = createManager(recoveryDelay = { 10_000L })
        val attempt = connectAndVerify(tm, listOf(first))

        tm.onTunnelFailed(attempt, "connection timed out")
        awaitUntil { tm.telemetry.value.connectionState == ConnectionState.FAILOVER }
        tm.disconnectAndAwait("user disconnected")
        val disconnectedAttempt = tm.currentAttemptId()
        assertEquals(ConnectionState.DISCONNECTED, tm.telemetry.value.connectionState)

        tm.onNetworkSnapshotForTest(NetworkSnapshot(false, "None", "offline"))
        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Cellular", "cellular:again"))
        delay(100L)

        assertEquals(ConnectionState.DISCONNECTED, tm.telemetry.value.connectionState)
        assertEquals(disconnectedAttempt, tm.currentAttemptId())
    }

    @Test
    fun recoveryStopsAtFiveAttemptsAndUsesExponentialBackoff() = runBlocking {
        val profiles = (1..7).map { profile("node-$it") }
        saveProfiles(*profiles.toTypedArray())
        val requestedBackoffs = mutableListOf<Int>()
        val tm = createManager(recoveryDelay = { index -> requestedBackoffs += index; 0L })
        val initialAttempt = connectAndVerify(tm, profiles)

        tm.onTunnelFailed(initialAttempt, "connection timed out")
        var failedAttempt = initialAttempt
        repeat(5) {
            awaitUntil {
                tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                    tm.currentAttemptId() > failedAttempt
            }
            failedAttempt = tm.currentAttemptId()
            tm.onTunnelFailed(failedAttempt, "connection timed out")
        }
        awaitUntil { tm.telemetry.value.connectionState == ConnectionState.ERROR }

        assertEquals(listOf(1, 2, 3, 4, 5), requestedBackoffs)
        assertEquals(5, tm.telemetry.value.reconnectAttempt)
        assertEquals(5, tm.telemetry.value.maxReconnectAttempts)
        assertEquals("Connection timed out", tm.telemetry.value.lastError)
        assertEquals(ErrorCategory.TIMEOUT, tm.telemetry.value.lastErrorCategory)
        assertEquals(VerificationState.FAILED, tm.telemetry.value.verificationState)
    }

    @Test
    fun failoverRequeriesSelectorWithoutLeavingRequestedCountry() = runBlocking {
        val de1 = profile("de-1", "DE", CountryConfidence.ESTIMATED)
        val de2 = profile("de-2", "DE", CountryConfidence.ESTIMATED)
        val us = profile("us-1", "US", CountryConfidence.VERIFIED)
        saveProfiles(de1, de2, us)
        val tm = createManager()
        val initialAttempt = connectAndVerify(tm, listOf(de1, de2, us), selectedCountryCode = "DE")

        tm.onTunnelFailed(initialAttempt, "connection timed out")
        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                tm.currentAttemptId() > initialAttempt && tm.telemetry.value.activeNode?.id == de1.id
        }
        val retryAttempt = tm.currentAttemptId()
        tm.onTunnelFailed(retryAttempt, "connection timed out")
        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                tm.currentAttemptId() > retryAttempt
        }

        assertEquals(de2.id, tm.telemetry.value.activeNode?.id)
        assertNotEquals(us.id, tm.telemetry.value.activeNode?.id)
        assertEquals("DE", tm.telemetry.value.activeNode?.countryCode)
    }

    @Test
    fun verificationStateAndLeakFlagsReflectEachVerificationOutcome() = runBlocking {
        val first = profile("first")
        val failed = profile("failed")
        saveProfiles(first, failed)
        val starts = Channel<Long>(Channel.UNLIMITED)
        val dnsAnswers = Channel<Boolean>(Channel.UNLIMITED)
        val dnsEntered = Channel<Unit>(Channel.UNLIMITED)
        val serviceContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                val component = super.startForegroundService(service)
                if (service.action == LuxyVpnService.ACTION_START) {
                    starts.trySend(service.getLongExtra(LuxyVpnService.EXTRA_ATTEMPT_ID, -1L)).getOrThrow()
                }
                return component
            }
        }
        val tm = createManager(dnsProbe = {
            dnsEntered.send(Unit)
            dnsAnswers.receive()
        }, serviceContext = serviceContext)

        suspend fun awaitStart(phase: String, profileId: String): Long {
            val attempt = withTimeoutOrNull(5_000L) { starts.receive() }
                ?: throw AssertionError("$phase: no service start; state=${tm.telemetry.value.connectionState}")
            assertTrue("$phase: valid service attempt ID", attempt > 0L)
            assertEquals("$phase: service owns the current attempt", tm.currentAttemptId(), attempt)
            assertEquals("$phase: candidate", profileId, tm.telemetry.value.activeNode?.id)
            return attempt
        }

        suspend fun awaitVerification(
            phase: String,
            expected: VerificationState,
            state: ConnectionState
        ): TunnelTelemetry {
            val snapshot = withTimeoutOrNull(5_000L) {
                tm.telemetry.first {
                    it.connectionState == ConnectionState.ERROR ||
                        (it.connectionState == state && it.verificationState == expected)
                }
            } ?: tm.telemetry.value
            assertEquals("$phase: connection state (${snapshot.lastErrorCategory})", state, snapshot.connectionState)
            assertEquals("$phase: verification", expected, snapshot.verificationState)
            return snapshot
        }

        enqueueCheck()
        enqueueExit()
        tm.connectCandidates(listOf(first), ConnectionTarget.Country("DE"))
        val attempt = awaitStart("verified startup", first.id)
        tm.onTunnelEstablished(attempt) { VpnMode(alwaysOnEnabled = true, lockdownEnabled = true) }
        withTimeout(5_000) { dnsEntered.receive() }
        assertEquals("initial check before DNS completes", VerificationState.CHECKING, tm.telemetry.value.verificationState)
        dnsAnswers.send(true)
        val verified = awaitVerification("successful verification", VerificationState.VERIFIED, ConnectionState.CONNECTED)
        assertTrue("verified: reachable", verified.socksReachable)
        assertTrue("verified: exit country", verified.exitVerified)
        assertTrue("verified: SOCKS DNS", verified.proxiedDnsResolved)
        assertEquals("verified: IPv4 and IPv6 routes", true, verified.dualStackRoutesPresent)
        assertEquals("verified: VPN DNS", true, verified.vpnDnsOnly)
        assertEquals("verified: Always-on", true, verified.alwaysOnEnabled)
        assertEquals("verified: Lockdown", true, verified.lockdownEnabled)
        assertEquals(attempt, tm.verifiedDiagnosticRoute()?.attemptId)

        enqueueCheck()
        enqueueExit()
        tm.retryVerification()
        withTimeout(5_000) { dnsEntered.receive() }
        assertEquals("retry before DNS completes", VerificationState.CHECKING, tm.telemetry.value.verificationState)
        assertNull("checking: diagnostics cannot start", tm.verifiedDiagnosticRoute())
        dnsAnswers.send(false)
        val partial = awaitVerification("retry with failed DNS", VerificationState.PARTIAL, ConnectionState.CONNECTED)
        assertTrue("partial: reachable", partial.socksReachable)
        assertTrue("partial: exit country", partial.exitVerified)
        assertFalse("partial: SOCKS DNS", partial.proxiedDnsResolved)
        assertEquals("partial: IPv4 and IPv6 routes", true, partial.dualStackRoutesPresent)
        assertNotNull("partial: subscription refresh may still use the reachable endpoint", tm.subscriptionEndpoint())
        assertNull("partial: diagnostics cannot start", tm.verifiedDiagnosticRoute())

        tm.disconnectAndAwait("switch test profile")
        enqueueCheck(code = 500)
        tm.connectCandidates(listOf(failed))
        val failedAttempt = awaitStart("failed startup", failed.id)
        assertTrue("failed startup: new service attempt", failedAttempt > attempt)
        tm.onTunnelEstablished(failedAttempt)
        val failure = awaitVerification("HTTP connectivity failure", VerificationState.FAILED, ConnectionState.ERROR)
        assertFalse("failed: reachable", failure.socksReachable)
        assertEquals("failed: error category", ErrorCategory.UNKNOWN, failure.lastErrorCategory)
    }

    @Test
    fun unknownExitCountryAfterConnectivityStaysConnectedAndInconclusive() = runBlocking {
        val node = profile("unknown-exit", "NL", CountryConfidence.ESTIMATED)
        saveProfiles(node)
        val tm = createManager(geoIpLookup = { null })

        enqueueCheck()
        enqueueExit(country = null)
        tm.connectCandidates(listOf(node), ConnectionTarget.Country("DE"))
        tm.onTunnelEstablished(awaitServiceStart(tm))
        awaitUntil { tm.telemetry.value.connectionState == ConnectionState.CONNECTED }

        val telemetry = tm.telemetry.value
        val saved = repository.getAllProfiles().first { it.id == node.id }
        assertEquals(ConnectionState.CONNECTED, telemetry.connectionState)
        assertEquals(VerificationState.INCONCLUSIVE, telemetry.verificationState)
        assertNull(tm.verifiedDiagnosticRoute())
        assertTrue(telemetry.socksReachable)
        assertFalse(telemetry.exitVerified)
        assertEquals(node.consecutiveFailures, saved.consecutiveFailures)
        assertNull(telemetry.lastError)
        assertEquals(ErrorCategory.NONE, telemetry.lastErrorCategory)
        assertNull(telemetry.exitCountryCode)
        assertEquals("198.51.100.17", telemetry.exitIp)
        assertEquals("NL", saved.countryCode)
        assertEquals(CountryConfidence.ESTIMATED.name, saved.countryConfidence)
        assertNull(saved.countryVerifiedAt)
    }

    @Test
    fun networkChangeWithUnknownExitCountryStaysConnectedAndInconclusive() = runBlocking {
        val node = profile("refresh-unknown-exit")
        saveProfiles(node)
        val tm = createManager(geoIpLookup = { null })
        connectAndVerify(tm, listOf(node), selectedCountryCode = "DE")

        enqueueCheck()
        enqueueExit(country = null)
        tm.onNetworkSnapshotForTest(
            NetworkSnapshot(true, "Cellular", "cellular:unknown-exit")
        )
        awaitUntil {
            tm.telemetry.value.networkFingerprint == "cellular:unknown-exit" &&
                tm.telemetry.value.verificationState == VerificationState.INCONCLUSIVE
        }

        val telemetry = tm.telemetry.value
        val saved = repository.getAllProfiles().first { it.id == node.id }
        assertEquals(ConnectionState.CONNECTED, telemetry.connectionState)
        assertTrue(telemetry.socksReachable)
        assertFalse(telemetry.exitVerified)
        assertEquals(ErrorCategory.NONE, telemetry.lastErrorCategory)
        assertNull(telemetry.lastError)
        assertNull(telemetry.exitCountryCode)
        assertEquals(CountryConfidence.UNKNOWN, telemetry.exitCountryConfidence)
        assertEquals("DE", saved.countryCode)
    }


    @Test
    fun offlineStartupWaitsForNetworkInsteadOfFailingVerification() = runBlocking {
        val node = profile("offline")
        saveProfiles(node)
        val tm = createManager(
            networkSnapshotProvider = { NetworkSnapshot(false, "None", "offline") }
        )
        enqueueCheck(code = 500)
        tm.connectCandidates(listOf(node))
        val attempt = awaitServiceStart(tm)
        tm.onTunnelEstablished(attempt)

        awaitUntil { tm.telemetry.value.connectionState == ConnectionState.RECONNECTING }
        assertEquals("Waiting for network to reconnect…", tm.telemetry.value.lastError)
        assertNotEquals(VerificationState.VERIFIED, tm.telemetry.value.verificationState)
        assertFalse(tm.telemetry.value.socksReachable)
    }

    @Test
    fun networkFlappingPreservesRecoveryAttemptBudget() = runBlocking {
        val first = profile("flap-first")
        val second = profile("flap-second")
        saveProfiles(first, second)
        val tm = createManager()
        val initialAttempt = connectAndVerify(tm, listOf(first, second))

        tm.onTunnelFailed(initialAttempt, "connection timed out")
        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                tm.currentAttemptId() > initialAttempt
        }
        val firstRecoveryAttempt = tm.currentAttemptId()
        assertEquals(1, tm.telemetry.value.reconnectAttempt)

        tm.onNetworkSnapshotForTest(NetworkSnapshot(false, "None", "offline"))
        awaitUntil { tm.telemetry.value.connectionState == ConnectionState.RECONNECTING }
        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Cellular", "cellular:flapped"))
        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                tm.currentAttemptId() > firstRecoveryAttempt &&
                tm.telemetry.value.reconnectAttempt == 2
        }
        assertEquals(2, tm.telemetry.value.reconnectAttempt)
    }

    @Test
    fun wrongVerifiedCountryRejectsCandidateBeforeConnected() = runBlocking {
        val wrong = profile("wrong-country", "DE", CountryConfidence.ESTIMATED)
        val next = profile("next-country", "DE", CountryConfidence.ESTIMATED)
        saveProfiles(wrong, next)
        val tm = createManager(geoIpLookup = { null })

        enqueueCheck()
        enqueueExit("NL")
        tm.connectCandidates(listOf(wrong, next), ConnectionTarget.Country("DE"))
        val wrongAttempt = awaitServiceStart(tm)
        tm.onTunnelEstablished(wrongAttempt)

        awaitUntil {
            tm.currentAttemptId() > wrongAttempt && tm.telemetry.value.activeNode?.id == next.id
        }
        assertEquals(ConnectionState.CONNECTING, tm.telemetry.value.connectionState)
        assertNotEquals(ConnectionState.CONNECTED, tm.telemetry.value.connectionState)
        assertNotEquals(wrong.id, tm.telemetry.value.activeNode?.id)
    }

    @Test
    fun wrongCountryMismatchDoesNotRetryTheSameRecoveryServer() = runBlocking {
        val first = profile("mismatch-first")
        val second = profile("mismatch-second")
        saveProfiles(first, second)
        val tm = createManager(
            geoIpLookup = { ip -> if (ip == "198.51.100.18") "NL" else "DE" }
        )
        val initialAttempt = connectAndVerify(tm, listOf(first, second), selectedCountryCode = "DE")
        enqueueCheck()
        server.enqueue(MockResponse().setBody("ip=198.51.100.18\nloc=NL\n"))
        tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Cellular", "cellular:wrong-exit"))

        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                tm.currentAttemptId() > initialAttempt &&
                tm.telemetry.value.activeNode?.id != first.id
        }
        assertEquals(second.id, tm.telemetry.value.activeNode?.id)
        assertEquals(
            ErrorCategory.EXIT_COUNTRY_MISMATCH,
            com.example.core.ErrorClassifier.classify("Server exited in a different country").category
        )
    }

    @Test
    fun destroyedServiceDuringFailoverMovesManagerToTerminalError() = runBlocking {
        val first = profile("destroy-first")
        val second = profile("destroy-second")
        saveProfiles(first, second)
        val tm = createManager()
        val initialAttempt = connectAndVerify(tm, listOf(first, second))
        tm.onTunnelFailed(initialAttempt, "connection timed out")
        awaitUntil {
            tm.telemetry.value.connectionState == ConnectionState.FAILOVER &&
                tm.currentAttemptId() > initialAttempt
        }

        tm.onServiceDestroyed(tm.currentAttemptId())
        awaitUntil { tm.telemetry.value.connectionState == ConnectionState.ERROR }
        assertEquals(ErrorCategory.UNKNOWN, tm.telemetry.value.lastErrorCategory)
    }

    @Test
    fun alwaysOnStartDuringDisconnectingDoesNotReconnect() = runBlocking {
        val node = profile("disconnecting")
        saveProfiles(node)
        val tm = createManager()
        connectAndVerify(tm, listOf(node))

        val disconnectLock = ReflectionHelpers.getField<Mutex>(tm, "tunnelMutex")
        disconnectLock.withLock {
            tm.disconnect("user disconnect")
            assertEquals(ConnectionState.DISCONNECTING, tm.telemetry.value.connectionState)
            tm.onAlwaysOnStart()
        }
        awaitUntil { tm.telemetry.value.connectionState == ConnectionState.DISCONNECTED }
        delay(100L)
        assertEquals(ConnectionState.DISCONNECTED, tm.telemetry.value.connectionState)
        assertNull(tm.telemetry.value.activeNode)
    }

    @Test
    fun unavailablePlatformPostureNeverClaimsVerifiedProtection() = runBlocking {
        val node = profile("posture-unavailable")
        saveProfiles(node)
        val tm = createManager(vpnPostureProvider = { null })
        connectAndVerify(tm, listOf(node), selectedCountryCode = "DE")

        assertEquals(VerificationState.PARTIAL, tm.telemetry.value.verificationState)
        assertTrue(tm.telemetry.value.socksReachable)
        assertTrue(tm.telemetry.value.exitVerified)
        assertTrue(tm.telemetry.value.proxiedDnsResolved)
        assertNull(tm.telemetry.value.vpnDnsOnly)
        assertNull(tm.telemetry.value.dualStackRoutesPresent)
    }


    @Test
    fun trafficCountersAccumulateAndResetWithSession() = runBlocking {
        val profile = profile("traffic")
        saveProfiles(profile)
        val stats = AtomicReference(0L to 0L)
        val tm = createManager(trafficStats = { stats.get() })
        tm.setAppForegrounded(true)
        tm.setDetailsExpanded(true)
        val attempt = connectAndVerify(tm, listOf(profile))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        stats.set(900L to 1_700L)

        awaitUntil(timeoutMs = 4_000L) {
            tm.telemetry.value.rxBytes >= 900L && tm.telemetry.value.txBytes >= 1_700L
        }
        assertTrue(tm.telemetry.value.connectedAtElapsedMs > 0L)
        assertTrue(tm.telemetry.value.connectedSinceMs > 0L)
        assertTrue(tm.telemetry.value.sessionDurationMs > 0L)
        assertTrue(tm.telemetry.value.rxBytesPerSec > 0L)

        tm.disconnectAndAwait("end session")
        assertEquals(ConnectionState.DISCONNECTED, tm.telemetry.value.connectionState)
        assertEquals(0L, tm.telemetry.value.connectedSinceMs)
        assertEquals(0L, tm.telemetry.value.connectedAtElapsedMs)
        assertEquals(0L, tm.telemetry.value.sessionDurationMs)
        assertEquals(0L, tm.telemetry.value.rxBytes)
        assertEquals(0L, tm.telemetry.value.txBytes)
        assertEquals(0L, tm.telemetry.value.rxBytesPerSec)
        assertEquals(0L, tm.telemetry.value.txBytesPerSec)
        assertEquals(VerificationState.IDLE, tm.telemetry.value.verificationState)
        assertNull(tm.telemetry.value.exitIp)
        assertNull(tm.telemetry.value.exitCountryCode)
        assertNotEquals(attempt, tm.currentAttemptId())
    }

    @Test
    fun statsReadSpanningAHandoffIsDiscardedBeforeTheNextSample() = runBlocking {
        val node = profile("handoff-traffic")
        saveProfiles(node)
        val staleRead = CompletableDeferred<Unit>()
        val nextRead = CompletableDeferred<Unit>()
        val releaseStale = CountDownLatch(1)
        val releaseNext = CountDownLatch(1)
        val reads = AtomicInteger()
        val tm = createManager(trafficStats = {
            when (reads.incrementAndGet()) {
                1 -> 0L to 0L
                2 -> {
                    staleRead.complete(Unit)
                    check(releaseStale.await(5, TimeUnit.SECONDS))
                    7_000L to 8_000L
                }
                else -> {
                    nextRead.complete(Unit)
                    check(releaseNext.await(5, TimeUnit.SECONDS))
                    9_000L to 10_000L
                }
            }
        })
        tm.setDetailsExpanded(true)
        tm.setAppForegrounded(true)
        val attempt = connectAndVerify(tm, listOf(node))
        try {
            withTimeout(5_000) { staleRead.await() }
            tm.onNetworkSnapshotForTest(NetworkSnapshot(true, "Cellular", "cellular:stats"))
            releaseStale.countDown()
            withTimeout(5_000) { nextRead.await() }
            assertEquals(attempt, tm.currentAttemptId())
            assertEquals(0L, tm.telemetry.value.rxBytes)
            assertEquals(0L, tm.telemetry.value.txBytes)
            releaseNext.countDown()
            val fresh = withTimeout(5_000) { tm.telemetry.first { it.rxBytes != 0L } }
            assertEquals(9_000L, fresh.rxBytes)
            assertEquals(10_000L, fresh.txBytes)
        } finally {
            releaseStale.countDown()
            releaseNext.countDown()
            tm.disconnectAndAwait("handoff sampling test")
        }
    }

    @Test
    fun backgroundTrafficSamplingPausesAndAccumulatesTotalsAndDurationOnResume() = runBlocking {
        val profile = profile("background-traffic")
        saveProfiles(profile)
        val stats = AtomicReference(0L to 0L)
        val statsReads = AtomicInteger()
        val tm = createManager(trafficStats = {
            statsReads.incrementAndGet()
            stats.get()
        })
        tm.setDetailsExpanded(true)
        connectAndVerify(tm, listOf(profile))

        delay(2_100L)
        assertEquals(1, statsReads.get())

        tm.setAppForegrounded(true)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        awaitUntil {
            statsReads.get() > 1 && tm.telemetry.value.sessionDurationMs > 0L
        }
        tm.setAppForegrounded(false)
        delay(100L)
        val backgroundReadCount = statsReads.get()
        stats.set(5_000L to 7_000L)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        delay(2_100L)
        assertEquals(backgroundReadCount, statsReads.get())
        assertEquals(0L, tm.telemetry.value.rxBytes)
        assertEquals(0L, tm.telemetry.value.txBytes)

        tm.setAppForegrounded(true)
        awaitUntil {
            tm.telemetry.value.rxBytes == 5_000L && tm.telemetry.value.txBytes == 7_000L
        }
        assertTrue(tm.telemetry.value.sessionDurationMs >= 10_000L)
        assertTrue(tm.telemetry.value.rxBytesPerSec in 1L..999L)
        assertTrue(tm.disconnectAndAwait("background sampling test"))
    }
}
