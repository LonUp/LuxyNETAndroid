package com.example

import com.example.core.ConnectionTarget
import com.example.core.ConnectionTargetResolver
import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.BatchParseReport
import com.example.core.CountryDetector
import com.example.core.DirectRoutingMode
import com.example.core.ImportFailure.Message
import com.example.core.ImportInput
import com.example.core.LuxyBackupManager
import com.example.core.SubscriptionFetchResult
import com.example.data.import.ProfileImporter
import com.example.data.local.LuxyVpnDatabase
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SettingsDataStore
import com.example.data.local.SettingsUnavailableException
import com.example.data.local.SubscriptionEntity
import com.example.data.model.ConnectionState
import com.example.data.model.SourceType
import com.example.data.model.StabilitySettings
import com.example.data.repository.LuxyVpnRepository
import com.example.data.repository.RestoreReconciliationException
import com.example.vpn.TunnelManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LibraryOperationRacesTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val passphrase = "fixture passphrase"
    private val feed = SubscriptionEntity(
        id = "feed", name = "Feed", url = "https://example.test/feed",
        createdAt = 1L
    )

    private fun database() = Room.inMemoryDatabaseBuilder(context, LuxyVpnDatabase::class.java)

    private inline fun <T> LuxyVpnDatabase.useDatabase(block: (LuxyVpnDatabase) -> T): T =
        try { block(this) } finally { close() }

    private fun profile(id: String, subscriptionId: String? = null) = ServerProfileEntity(
        id = id, name = id, address = "$id.example.test", port = 443, protocol = "VLESS",
        security = "TLS", uuidOrPassword = "11111111-2222-3333-4444-555555555555",
        sourceType = if (subscriptionId == null) SourceType.MANUAL.name else SourceType.SUBSCRIPTION.name,
        subscriptionId = subscriptionId
    )

    private fun fetched(id: String) = SubscriptionFetchResult(
        success = true, report = BatchParseReport(listOf(profile(id, feed.id)), 1, 0, emptyList())
    )

    private fun backup(
        profiles: List<ServerProfileEntity> = emptyList(),
        subscriptions: List<SubscriptionEntity> = emptyList(),
        settings: StabilitySettings = StabilitySettings()
    ) = LuxyBackupManager.exportEncryptedBackup(
        passphrase, profiles, subscriptions, settings, "fixture"
    ).getOrThrow().document

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun overlappingAutomaticAndManualRefreshesShareTheSameFetchAndResult() = runTest {
        // The scheduler runs all fixture queries on the test thread so runCurrent drains the join.
        database().allowMainThreadQueries().setQueryCoroutineContext(StandardTestDispatcher(testScheduler))
            .build().useDatabase { db ->
            val repository = LuxyVpnRepository(db, SettingsDataStore(PreferencesFixture()))
            repository.saveSubscription(feed)
            val requests = AtomicInteger()
            val fetching = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val importer = ProfileImporter(repository, CountryDetector()) { _, _ ->
                requests.incrementAndGet()
                fetching.complete(Unit)
                release.await()
                fetched("shared")
            }
            val manual = async { importer.refreshSubscription(feed.id) }
            fetching.await()
            val automatic = async {
                repository.refreshSubscription(feed.id, automatic = true) {
                    error("Overlapping refresh started a second fetch")
                }
            }
            runCurrent()
            assertFalse(automatic.isCompleted)
            release.complete(Unit)
            val result = manual.await()
            assertEquals(1, result.subscriptions)
            assertEquals(result, automatic.await())
            assertEquals(1, requests.get())
            assertEquals("shared.example.test", repository.getAllProfiles().single().address)
        }
    }

    @Test
    fun restoreInvalidatesARefreshOfTheSameSubscriptionAndUrl() = runBlocking {
        database().build().useDatabase { db ->
            val repository = LuxyVpnRepository(db, SettingsDataStore(PreferencesFixture()))
            repository.saveSubscription(feed)
            val fetching = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val oldImporter = ProfileImporter(repository, CountryDetector()) { _, _ ->
                fetching.complete(Unit)
                release.await()
                fetched("before-restore")
            }
            val newImporter = ProfileImporter(repository, CountryDetector()) { _, _ -> fetched("after-restore") }
            val pending = async { oldImporter.refreshSubscription(feed.id) }
            try {
                withTimeout(5_000) { fetching.await() }
                val document = backup(subscriptions = listOf(feed.copy(name = "Restored", autoUpdateHours = 24)))
                assertEquals(1, repository.restoreBackup(document, passphrase, CountryDetector()).getOrThrow().restoredSubscriptions)
                assertNull(repository.getSubscription(feed.id)?.refreshRequestToken)
                val fresh = withTimeout(5_000) { newImporter.refreshSubscription(feed.id) }
                assertEquals(1, fresh.subscriptions)
            } finally {
                release.complete(Unit)
            }
            assertEquals(0, pending.await().subscriptions)
            val saved = requireNotNull(repository.getSubscription(feed.id))
            assertEquals(feed.url, saved.url)
            assertEquals("Restored", saved.name)
            assertEquals(24, saved.autoUpdateHours)
            assertEquals(0, saved.refreshFailureCount)
            assertEquals("after-restore.example.test", repository.getAllProfiles().single().address)
        }
    }

    @Test
    fun refreshRepairsItsMissingActiveIdWithoutOverwritingANewerSelection() = runBlocking {
        database().build().useDatabase { db ->
            val prefs = PreferencesFixture()
            val repository = LuxyVpnRepository(db, SettingsDataStore(prefs))
            repository.saveSubscription(feed)
            val oldActive = profile("removed", feed.id)
            val selected = profile("selected")
            db.serverProfileDao().upsertAll(listOf(oldActive, selected))
            repository.setActiveProfile(oldActive.id)
            repository.updateSettings(ConnectionTarget.Exact(oldActive.id)::applyTo)
            val firstEdit = AtomicBoolean(true)
            val reconciling = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            prefs.beforeUpdate = {
                if (firstEdit.getAndSet(false)) {
                    reconciling.complete(Unit)
                    release.await()
                }
            }
            val importer = ProfileImporter(repository, CountryDetector()) { _, _ -> fetched("replacement") }
            val pending = async { importer.refreshSubscription(feed.id) }
            try {
                withTimeout(5_000) { reconciling.await() }
                assertEquals(oldActive.id, repository.getSettings().activeProfileId)
                repository.setActiveProfile(selected.id)
            } finally {
                release.complete(Unit)
            }
            assertEquals(1, pending.await().subscriptions)
            assertNull(db.serverProfileDao().getById(oldActive.id))
            assertEquals(selected.id, repository.getSettings().activeProfileId)
            assertEquals(oldActive.id, repository.getSettings().selectedProfileId)
            val plan = repository.withResolvedTarget(null, "wifi:test") { target, plan ->
                assertEquals(ConnectionTarget.Exact(oldActive.id), target)
                plan
            }
            assertEquals(ConnectionTargetResolver.ExactUnavailable(ConnectionTargetResolver.UnavailableReason.MISSING), plan)
        }
    }

    @Test
    fun committedRestoreReplaysSettingsAndLocaleAfterSeparatePersistenceFailures() = runBlocking {
        database().build().useDatabase { db ->
            val prefs = PreferencesFixture()
            val store = SettingsDataStore(prefs)
            val profile = profile("restored")
            val settings = StabilitySettings(
                language = "en", selectedCountryCode = "DE", activeProfileId = profile.id,
                directRoutingMode = DirectRoutingMode.PROXY_ALL, bypassLan = false, blockAds = false
            )
            val document = backup(profiles = listOf(profile), settings = settings)
            val locales = mutableListOf<String>()
            val repository = LuxyVpnRepository(db, store) { locales += it }
            val localExclusions = setOf("com.example.device.local")
            repository.updateSettings {
                ConnectionTarget.Exact("device-local").applyTo(it).copy(excludedAppPackages = localExclusions)
            }
            prefs.beforeUpdate = { throw IOException("Injected DataStore write failure") }

            val result = repository.restoreBackup(document, passphrase, CountryDetector())
            assertTrue(result.exceptionOrNull() is RestoreReconciliationException)
            val committed = db.serverProfileDao().getAll().single()
            assertEquals(profile.id, committed.id)
            assertNull(repository.getSettings().selectedCountryCode)
            assertEquals("device-local", repository.getSettings().selectedProfileId)
            assertEquals(DirectRoutingMode.AUTOMATIC, repository.getSettings().directRoutingMode)
            assertTrue(locales.isEmpty())

            prefs.beforeUpdate = {}
            val failingLocale = LuxyVpnRepository(db, store) { throw IOException("Injected locale write failure") }
            assertTrue(runCatching { failingLocale.reconcilePendingRestore() }.exceptionOrNull() is RestoreReconciliationException)
            assertEquals("DE", repository.getSettings().selectedCountryCode)
            assertEquals("en", db.pendingRestoreSettingsDao().get()?.language)
            assertEquals("PROXY_ALL", db.pendingRestoreSettingsDao().get()?.directRoutingMode)

            val restarted = LuxyVpnRepository(db, store) { locales += it }
            val restored = restarted.getConnectionSettings()
            restarted.reconcilePendingRestore()
            assertEquals("DE", restored.selectedCountryCode)
            assertNull(restored.selectedProfileId)
            assertEquals("en", restored.language)
            assertEquals(profile.id, restored.activeProfileId)
            assertEquals(DirectRoutingMode.PROXY_ALL, restored.directRoutingMode)
            assertFalse(restored.bypassLan)
            assertFalse(restored.blockAds)
            assertEquals(localExclusions, restored.excludedAppPackages)
            assertEquals(listOf("en"), locales)
            assertEquals(listOf(committed), db.serverProfileDao().getAll())
            assertNull(db.pendingRestoreSettingsDao().get())
        }
    }

    @Test
    fun alwaysOnWaitsForRestoreSettingsAndAConcurrentManualConnectIsRejected() = runBlocking {
        database().build().useDatabase { db ->
            val prefs = PreferencesFixture()
            val repository = LuxyVpnRepository(db, SettingsDataStore(prefs))
            val decoy = profile("only-us").copy(manualCountryCode = "US")
            repository.saveProfile(decoy)
            val document = backup(settings = StabilitySettings(selectedCountryCode = "DE"))
            val manager = TunnelManager(context, repository)
            val persisting = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            prefs.beforeUpdate = {
                persisting.complete(Unit)
                release.await()
            }
            val restore = async {
                manager.whileDisconnectedForRestore { repository.restoreBackup(document, passphrase, CountryDetector()) }
            }
            withTimeout(5_000) { persisting.await() }
            val automatic = async(start = CoroutineStart.UNDISPATCHED) { manager.startAlwaysOnIfIdle() }
            try {
                assertFalse(automatic.isCompleted)
                assertFalse(manager.connectCandidates(listOf(decoy), ConnectionTarget.Country("US")))
                assertEquals(0L, manager.currentRequestId())
                assertEquals(ConnectionState.DISCONNECTED, manager.telemetry.value.connectionState)
            } finally {
                release.complete(Unit)
            }
            assertTrue(restore.await().isSuccess)
            automatic.await()
            assertEquals("DE", repository.getSettings().selectedCountryCode)
            assertEquals(ConnectionState.ERROR, manager.telemetry.value.connectionState)
            assertEquals("No supported server is available", manager.telemetry.value.lastError)
            assertNull(manager.telemetry.value.activeNode)
        }
    }

    @Test
    fun alwaysOnWaitsForAdmittedQrImportWhileItsProviderCanFetchDirectly() = runBlocking {
        database().build().useDatabase { db ->
            val repository = LuxyVpnRepository(db, SettingsDataStore(PreferencesFixture()))
            val manager = TunnelManager(context, repository)
            val admitted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val importing = async {
                manager.whileDisconnectedForQrImport {
                    assertNull(manager.subscriptionEndpoint())
                    admitted.complete(Unit)
                    release.await()
                    "Imported"
                }
            }
            withTimeout(5_000) { admitted.await() }
            val automatic = async(start = CoroutineStart.UNDISPATCHED) { manager.startAlwaysOnIfIdle() }
            try {
                assertFalse(automatic.isCompleted)
                assertFalse(manager.connectCandidates(listOf(profile("manual"))))
                assertEquals(ConnectionState.DISCONNECTED, manager.telemetry.value.connectionState)
            } finally {
                release.complete(Unit)
            }
            assertEquals("Imported", importing.await())
            automatic.await()
            assertEquals("No supported server is available", manager.telemetry.value.lastError)
        }
    }

    @Test
    fun unreadableSettingsNeverLetAlwaysOnChooseAutomatic() = runBlocking {
        database().build().useDatabase { db ->
            val prefs = PreferencesFixture()
            val repository = LuxyVpnRepository(db, SettingsDataStore(prefs))
            repository.saveSubscription(feed)
            db.serverProfileDao().upsert(profile("only-us", feed.id).copy(manualCountryCode = "US"))
            repository.updateSettings { it.copy(selectedCountryCode = "DE", experimentalModeEnabled = true) }
            val loaded = repository.getSettings()
            repository.updateSettings { decoded ->
                assertEquals(loaded, decoded)
                decoded
            }
            prefs.readError = IOException("Settings file unreadable")
            val manager = TunnelManager(context, repository)
            manager.onAlwaysOnStart()?.join()
            assertTrue(runCatching { repository.getSettings() }.exceptionOrNull() is SettingsUnavailableException)
            assertEquals(ConnectionState.ERROR, manager.telemetry.value.connectionState)
            assertEquals("Could not read settings", manager.telemetry.value.lastError)
            assertNull(manager.telemetry.value.activeNode)
            prefs.readError = null
            assertEquals(loaded, repository.getSettings())
        }
    }

    @Test
    fun bulkUrlLimitRejectsBeforeFetchingAndCancellationStopsBeforeTheNextUrl() = runBlocking {
        database().build().useDatabase { db ->
            val repository = LuxyVpnRepository(db, SettingsDataStore(PreferencesFixture()))
            val starts = AtomicInteger()
            val fetching = CompletableDeferred<Unit>()
            val importer = ProfileImporter(repository, CountryDetector()) { _, _ ->
                starts.incrementAndGet()
                fetching.complete(Unit)
                CompletableDeferred<SubscriptionFetchResult>().await()
            }
            val tooMany = (0..ImportInput.MAX_SUBSCRIPTION_URLS).joinToString("\n") { "https://example.test/$it" }
            assertEquals(
                listOf(Message(ImportInput.TOO_MANY_URLS)),
                importer.importText(tooMany).failures
            )
            assertEquals(0, starts.get())
            val pending = async { importer.importText("${feed.url}\nhttps://example.test/second") }
            withTimeout(5_000) { fetching.await() }
            pending.cancelAndJoin()
            assertEquals(1, starts.get())
            assertTrue(repository.getAllSubscriptions().isEmpty())
        }
    }

    @Test
    fun unreadableTrafficModeDoesNotFallBackToAutomatic() = runBlocking {
        val key = stringPreferencesKey("direct_routing_mode")
        val fixture = PreferencesFixture(mutablePreferencesOf(key to "unsupported"))
        val store = SettingsDataStore(fixture)
        assertTrue(runCatching { store.settingsFlow.first() }.exceptionOrNull() is SettingsUnavailableException)
        assertTrue(runCatching { store.updateSettings { it.copy(blockAds = false) } }.isFailure)
        assertEquals("unsupported", fixture.data.first()[key])
    }

    private class PreferencesFixture(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        private val values = MutableStateFlow(initial)
        private val updates = Mutex()
        var beforeUpdate: suspend () -> Unit = {}
        var readError: IOException? = null
        override val data: Flow<Preferences> = flow {
            readError?.let { throw it }
            emitAll(values)
        }

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            beforeUpdate()
            return updates.withLock { transform(values.value).also { values.value = it } }
        }
    }
}
