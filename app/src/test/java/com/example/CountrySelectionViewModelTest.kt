package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.core.ConnectionTarget
import com.example.core.DirectRoutingMode
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SettingsDataStore
import com.example.data.model.ConnectionState
import com.example.data.model.ErrorCategory
import com.example.data.model.HealthStatus
import com.example.data.model.StabilitySettings
import com.example.data.repository.LuxyVpnRepository
import com.example.i18n.UiNotice
import com.example.ui.LuxyVpnViewModel
import com.example.vpn.LuxyVpnService
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CountrySelectionViewModelTest {
    private fun profile(id: String, name: String) = ServerProfileEntity(
        id = id,
        name = name,
        address = "$id.example.com",
        port = 443,
        protocol = "VLESS",
        security = "TLS",
        transport = "TCP",
        uuidOrPassword = "11111111-2222-3333-4444-555555555555"
    )

    @Before
    fun setUp() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        Shadows.shadowOf(app).clearStartedServices()
        withContext(Dispatchers.IO) {
            app.tunnelManager.disconnectAndAwait("test setup")
            app.repository.getAllProfiles().forEach { app.repository.deleteProfile(it.id) }
            app.repository.updateSettings { StabilitySettings() }
        }
    }

    @After
    fun tearDown() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        withContext(Dispatchers.IO) {
            app.tunnelManager.disconnectAndAwait("test teardown")
            app.repository.getAllProfiles().forEach { app.repository.deleteProfile(it.id) }
            app.repository.updateSettings { StabilitySettings() }
        }
    }

    private suspend fun awaitMainUntil(timeoutMs: Long = 5_000, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            withContext(Dispatchers.IO) { delay(20) }
        }
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun selectedCountryPersistsAcrossFreshDataStoreAndRepositoryInstances() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        withContext(Dispatchers.IO) {
            app.repository.updateSettings { it.copy(selectedCountryCode = "DE") }
            val freshStore = SettingsDataStore(app)
            val freshRepo = LuxyVpnRepository(app.database, freshStore)
            assertEquals("DE", freshRepo.getSettings().selectedCountryCode)

            freshRepo.updateSettings { it.copy(selectedCountryCode = null) }
            assertNull(app.repository.getSettings().selectedCountryCode)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun trafficControlsPersistIndependentlyAndClearOnlyDeviceAppSelections() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        app.repository.updateSettings(ConnectionTarget.Country("DE")::applyTo)
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val vm = LuxyVpnViewModel(app)
        try {
            val initial = withTimeout(5_000) { vm.settings.first { it.selectedCountryCode == "DE" } }
            assertEquals(DirectRoutingMode.AUTOMATIC, initial.directRoutingMode)
            assertTrue(initial.bypassLan)
            assertTrue(initial.blockAds)
            assertTrue(initial.excludedAppPackages.isEmpty())
            val pending = listOf(
                vm.setDirectRoutingMode(DirectRoutingMode.PROXY_ALL), vm.setBypassLan(false), vm.setBlockAds(false),
                vm.setAppExcluded("com.example.selected", true), vm.setAppExcluded("com.example.missing", true),
                vm.setAppExcluded(app.packageName, true)
            )
            pending.forEach { it.join() }
            val fresh = LuxyVpnRepository(app.database, SettingsDataStore(app)).getSettings()
            assertEquals("DE", fresh.selectedCountryCode)
            assertEquals(DirectRoutingMode.PROXY_ALL, fresh.directRoutingMode)
            assertFalse(fresh.bypassLan)
            assertFalse(fresh.blockAds)
            assertEquals(setOf("com.example.selected", "com.example.missing"), fresh.excludedAppPackages)
            val shown = withTimeout(5_000) { vm.settings.first { it.excludedAppPackages == fresh.excludedAppPackages } }
            assertEquals(fresh.directRoutingMode, shown.directRoutingMode)
            assertFalse(vm.trafficRulesPendingReconnect.value)
            vm.setAppExcluded("com.example.missing", false).join()
            assertEquals(setOf("com.example.selected"), app.repository.getSettings().excludedAppPackages)
            vm.clearAppExclusions().join()
            assertEquals(fresh.copy(excludedAppPackages = emptySet()), app.repository.getSettings())
        } finally {
            vm.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun automaticConnectsWithoutProbingEveryServerAndCountryRestrictsTheAttempt() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        val de1 = profile("de1", "🇩🇪 Germany 1")
        val de2 = profile("de2", "DE-Frankfurt-2")
        val us1 = profile("us1", "🇺🇸 US 1")
        val unknown = profile("unk1", "My server")
        withContext(Dispatchers.IO) {
            app.repository.saveProfiles(listOf(us1, de1, de2, unknown))
            app.repository.updateSettings { it.copy(selectedCountryCode = null) }
        }

        val autoVm = LuxyVpnViewModel(app)
        autoVm.toggleConnect()
        awaitMainUntil {
            !autoVm.isSelectingFastestServer.value &&
                autoVm.telemetry.value.connectionState == ConnectionState.CONNECTING
        }
        assertTrue(autoVm.telemetry.value.activeNode?.id in setOf("us1", "de1", "de2", "unk1"))
        assertFalse((autoVm.uiNotice.value as? UiNotice.Message)?.text?.contains("No servers responded") == true)
        assertTrue(withContext(Dispatchers.IO) { app.tunnelManager.disconnectAndAwait("test cleanup") })

        withContext(Dispatchers.IO) { app.repository.updateSettings { it.copy(selectedCountryCode = "DE") } }
        val deVm = LuxyVpnViewModel(app)
        deVm.toggleConnect()
        awaitMainUntil {
            !deVm.isSelectingFastestServer.value &&
                deVm.telemetry.value.connectionState == ConnectionState.CONNECTING
        }
        assertTrue(deVm.telemetry.value.activeNode?.id in setOf("de1", "de2"))
        assertTrue(withContext(Dispatchers.IO) { app.tunnelManager.disconnectAndAwait("test cleanup") })
    }

    @Test
    fun missingServersForSelectedCountryShowsClearMessageWithoutSilentlySwitching() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        withContext(Dispatchers.IO) {
            app.repository.saveProfiles(listOf(profile("us1", "🇺🇸 US 1")))
            app.repository.updateSettings { it.copy(selectedCountryCode = "DE") }
        }

        val vm = LuxyVpnViewModel(app)
        awaitMainUntil { vm.settings.value.selectedCountryCode == "DE" && vm.profiles.value.size == 1 }
        assertEquals("No servers available for the selected country", vm.targetPreflightFailure())

        vm.toggleConnect()
        awaitMainUntil { vm.uiNotice.value != null }
        assertEquals(UiNotice.Message("No servers available for the selected country"), vm.uiNotice.value)
        assertEquals("DE", withContext(Dispatchers.IO) { app.repository.getSettings().selectedCountryCode })
        assertNotEquals(ConnectionState.CONNECTED, vm.telemetry.value.connectionState)
    }
    @Test
    fun failedReconnectReportsFailureWithoutFalselyReportingConnected() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        val de1 = profile("de1", "🇩🇪 Germany 1").copy(createdAt = 2L)
        val de2 = profile("de2", "🇩🇪 Germany 2").copy(createdAt = 1L)
        val us1 = profile("us1", "🇺🇸 US 1")
        withContext(Dispatchers.IO) {
            app.repository.saveProfiles(listOf(us1, de1, de2))
            app.repository.updateSettings { it.copy(selectedCountryCode = "US") }
        }

        // Start an active connection attempt on US first.
        app.tunnelManager.connectCandidates(listOf(us1))
        assertEquals(ConnectionState.CONNECTING, app.tunnelManager.telemetry.value.connectionState)
        awaitMainUntil {
            Shadows.shadowOf(app).peekNextStartedService()?.action == LuxyVpnService.ACTION_START
        }
        assertEquals(us1.id, app.tunnelManager.telemetry.value.activeNode?.id)

        val vm = LuxyVpnViewModel(app)
        // Switching to a country with no servers preserves existing selection and connection.
        vm.requestTarget(ConnectionTarget.Country("FR"))
        awaitMainUntil { vm.uiNotice.value != null }
        assertEquals(UiNotice.Message("No servers available for the selected country"), vm.uiNotice.value)
        assertEquals("US", withContext(Dispatchers.IO) { app.repository.getSettings().selectedCountryCode })
        assertEquals(ConnectionState.CONNECTING, vm.telemetry.value.connectionState)

        // Switching to DE disconnects US, persists DE, and reports ERROR when tunnel startup fails.
        Shadows.shadowOf(app).clearStartedServices()
        vm.requestTarget(ConnectionTarget.Country("DE"))
        val startedNodes = mutableListOf<String?>()
        awaitMainUntil {
            if (vm.pendingTargetSwitch.value != null) vm.confirmTargetSwitch()
            while (true) {
                val intent = Shadows.shadowOf(app).nextStartedService ?: break
                if (intent.action == LuxyVpnService.ACTION_START) {
                    startedNodes += vm.telemetry.value.activeNode?.id
                    val attempt = intent.getLongExtra(LuxyVpnService.EXTRA_ATTEMPT_ID, -1L)
                    assertTrue(attempt > 0L)
                    app.tunnelManager.onTunnelFailed(attempt, "Unable to establish the VPN interface")
                }
            }
            vm.telemetry.value.connectionState == ConnectionState.ERROR
        }
        assertEquals(listOf(de1.id, de2.id), startedNodes)
        assertEquals("DE", withContext(Dispatchers.IO) { app.repository.getSettings().selectedCountryCode })
        assertEquals(ConnectionState.ERROR, vm.telemetry.value.connectionState)
        assertEquals("Unable to establish the VPN interface", vm.telemetry.value.lastError)

        withContext(Dispatchers.IO) { app.tunnelManager.disconnectAndAwait("reset") }
        assertEquals(ConnectionState.DISCONNECTED, app.tunnelManager.telemetry.value.connectionState)
        app.tunnelManager.failConnection("No servers responded. Check your network and try again")
        assertEquals(ConnectionState.ERROR, app.tunnelManager.telemetry.value.connectionState)
        assertEquals("No servers responded. Check your network and try again", app.tunnelManager.telemetry.value.lastError)
    }

    @Test
    fun connectionStartsWithoutTcpProbeAndDoesNotStampHealth() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        val profiles = listOf(profile("offline-one", "Offline 1"), profile("offline-two", "Offline 2"))
        withContext(Dispatchers.IO) { app.repository.saveProfiles(profiles) }

        val vm = LuxyVpnViewModel(app)
        vm.toggleConnect()
        awaitMainUntil {
            !vm.isSelectingFastestServer.value &&
                vm.telemetry.value.connectionState == ConnectionState.CONNECTING
        }

        assertTrue(vm.telemetry.value.activeNode?.id in setOf("offline-one", "offline-two"))
        assertFalse((vm.uiNotice.value as? UiNotice.Message)?.text?.contains("No servers responded") == true)

        val stored = withContext(Dispatchers.IO) { app.repository.getAllProfiles() }
        assertEquals(2, stored.size)
        assertTrue(stored.all { it.healthStatus == HealthStatus.UNTESTED.name })
        assertTrue(stored.all {
            it.lastErrorCategory == ErrorCategory.NONE.name && it.lastAttemptAt == null
        })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun exactTargetSelectionIsExclusiveAndAStaleConfirmationCannotSwitchAttempts() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<LuxyVpnApplication>()
        val exact = profile("exact", "Germany").copy(manualCountryCode = "DE")
        val other = profile("other", "United States").copy(manualCountryCode = "US")
        app.repository.saveProfiles(listOf(other, exact))
        app.repository.setActiveProfile(other.id)
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val vm = LuxyVpnViewModel(app)
        try {
            vm.requestTarget(ConnectionTarget.Country("US")).join()
            assertEquals("US", app.repository.getSettings().selectedCountryCode)
            vm.requestTarget(ConnectionTarget.Exact(exact.id)).join()
            val fresh = LuxyVpnRepository(app.database, SettingsDataStore(app)).getSettings()
            assertEquals(exact.id, fresh.selectedProfileId)
            assertNull(fresh.selectedCountryCode)
            assertEquals(other.id, fresh.activeProfileId)

            vm.requestTarget(ConnectionTarget.Automatic).join()
            assertEquals(ConnectionTarget.Automatic, ConnectionTarget.from(app.repository.getSettings()))
            vm.requestTarget(ConnectionTarget.Exact(exact.id)).join()
            vm.connectIfIdle()
            withTimeout(5_000) { vm.telemetry.first { it.connectionState == ConnectionState.CONNECTING } }
            val running = app.tunnelManager.currentRequestId()
            assertEquals(exact.id, vm.telemetry.value.activeNode?.id)
            vm.requestTarget(ConnectionTarget.Exact(other.id)).join()
            assertEquals(ConnectionTarget.Exact(other.id), vm.pendingTargetSwitch.value?.target)
            vm.dismissTargetSwitch()
            assertNull(vm.confirmTargetSwitch())
            assertEquals(running, app.tunnelManager.currentRequestId())

            vm.requestTarget(ConnectionTarget.Exact(other.id)).join()
            app.repository.setProfileEnabled(other.id, false)
            checkNotNull(vm.confirmTargetSwitch()).join()
            assertEquals(UiNotice.Message("The selected server is unavailable"), vm.uiNotice.value)
            assertEquals(exact.id, app.repository.getSettings().selectedProfileId)
            assertEquals(running, app.tunnelManager.currentRequestId())
        } finally {
            vm.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
