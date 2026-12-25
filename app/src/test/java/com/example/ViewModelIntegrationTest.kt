package com.example

import android.app.Application
import android.content.res.Configuration
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.core.ImportFailure
import com.example.core.ImportFailure.Message
import com.example.core.ImportInput
import com.example.core.ProxyRejectionReason
import com.example.core.SubscriptionInputException
import com.example.core.SubscriptionInputFailure
import com.example.core.SubscriptionRefreshSchedule
import com.example.data.import.QrImportResult
import com.example.data.import.QrProviderConsent
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SubscriptionEntity
import com.example.data.model.HealthStatus
import com.example.data.model.StabilitySettings
import com.example.data.model.ConnectionState
import com.example.data.model.SourceType
import com.example.i18n.LocaleManager
import com.example.i18n.UiNotice
import com.example.i18n.UiText
import com.example.ui.LuxyVpnViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ViewModelIntegrationTest {
    private lateinit var app: LuxyVpnApplication
    private lateinit var repository: com.example.data.repository.LuxyVpnRepository

    @Before
    fun setUp() = runBlocking {
        app = ApplicationProvider.getApplicationContext()
        repository = app.repository
        withContext(Dispatchers.IO) {
            app.tunnelManager.disconnectAndAwait("integration test setup")
            clearStoredData()
        }
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) {
            app.tunnelManager.disconnectAndAwait("integration test teardown")
            clearStoredData()
        }
    }

    private suspend fun clearStoredData() {
        repository.getAllProfiles().forEach { repository.deleteProfile(it.id) }
        repository.getAllSubscriptions().forEach { repository.deleteSubscriptionAndNodes(it.id) }
        repository.trashEntriesFlow.first().forEach {
            repository.permanentlyDeleteTrashEntries(listOf(it.id))
        }
        repository.updateSettings { StabilitySettings() }
    }

    private fun profile(id: String, healthStatus: HealthStatus = HealthStatus.UNTESTED) =
        ServerProfileEntity(
            id = id,
            name = id,
            address = "$id.example.com",
            port = 443,
            protocol = "VLESS",
            security = "TLS",
            transport = "TCP",
            uuidOrPassword = "11111111-2222-3333-4444-555555555555",
            healthStatus = healthStatus.name
        )

    @Test
    fun subscriptionFormsPersistPresetsAndReturnTypedFailuresWithoutChangingTheFeed() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val viewModel = LuxyVpnViewModel(app)
            val body = "socks://fixture.example.test:1080"
            val url = server.url("/subscription").toString()
            server.enqueue(MockResponse().setBody(body).setHeader("subscription-userinfo", "upload=0; download=0"))
            val added = viewModel.importSubscriptionUrlAsync(url, "Fixture", schedule = SubscriptionRefreshSchedule.DAILY)
            assertEquals(1, added.subscriptions)
            val stored = repository.getAllSubscriptions().single()
            assertEquals(24, stored.autoUpdateHours)
            assertEquals(0L, stored.uploadBytes)
            assertEquals(0L, stored.downloadBytes)
            assertNull(stored.totalBytes)

            val duplicate = viewModel.importSubscriptionUrlAsync("$url#duplicate")
            assertEquals(SubscriptionInputFailure.DUPLICATE_URL, duplicate.subscriptionFailure)
            val large = viewModel.importSubscriptionUrlAsync("https://" + "a".repeat(ImportInput.MAX_BYTES))
            assertEquals(SubscriptionInputFailure.TOO_LARGE, large.subscriptionFailure)
            val insecure = viewModel.saveSubscription(stored.id, "Changed", "http://example.test/feed",
                SubscriptionRefreshSchedule.MANUAL)
            assertEquals(SubscriptionInputFailure.HTTPS_REQUIRED, (insecure.exceptionOrNull() as SubscriptionInputException).reason)
            val invalid = viewModel.saveSubscription(stored.id, "Changed", "example.test",
                SubscriptionRefreshSchedule.MANUAL)
            assertEquals(SubscriptionInputFailure.INVALID_URL, (invalid.exceptionOrNull() as SubscriptionInputException).reason)
            assertEquals(stored, repository.getSubscription(stored.id))
            assertEquals(1, server.requestCount)

            viewModel.saveSubscription(stored.id, "Renamed", url, SubscriptionRefreshSchedule.MANUAL).getOrThrow()
            val edited = requireNotNull(repository.getSubscription(stored.id))
            assertEquals("Renamed", edited.name)
            assertEquals(0, edited.autoUpdateHours)
            assertEquals(0L, edited.downloadBytes)

            server.enqueue(MockResponse().setBody(body))
            assertEquals(1, viewModel.importDeepLinksAsync(url).subscriptions)
            val refreshed = requireNotNull(repository.getSubscription(stored.id))
            assertNull(refreshed.uploadBytes)
            assertNull(refreshed.downloadBytes)
            assertEquals(0, refreshed.autoUpdateHours)
        }
    }

    @Test
    fun subscriptionAddressErrorsAreLocalizedAndDoNotExposeRedirectDetails() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val vm = LuxyVpnViewModel(app)
            val reason = SubscriptionInputFailure.NON_PUBLIC_ADDRESS
            val safeNotice = UiNotice.Message(reason.message)
            val internalIp = "192.168.1.1"
            val token = "fixture-secret"
            val blocked = "https://$internalIp/private?token=$token"
            val url = server.url("/subscription").toString()
            server.enqueue(MockResponse().setBody("socks://fixture.example.test:1080"))
            assertEquals(1, vm.importSubscriptionUrlAsync(url).subscriptions)
            val saved = repository.getAllSubscriptions().single()

            val edit = vm.saveSubscription(saved.id, "Changed", blocked, SubscriptionRefreshSchedule.DEFAULT)
            assertEquals(reason, (edit.exceptionOrNull() as? SubscriptionInputException)?.reason)
            assertEquals(safeNotice, vm.uiNotice.value)
            assertEquals(saved, repository.getSubscription(saved.id))

            val imported = vm.importDeepLinksAsync(blocked)
            assertEquals(reason, imported.subscriptionFailure)
            val importNotice = vm.uiNotice.value as UiNotice.Import
            assertEquals(Message(reason.message), importNotice.firstFailure)
            assertEquals(1, server.requestCount)

            vm.clearUiNotice()
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", blocked))
            vm.refreshSubscription(saved.id)
            awaitMainUntil { vm.uiNotice.value == safeNotice }
            val english = localizedNotice("en", safeNotice)
            val persian = localizedNotice("fa", safeNotice)
            assertEquals("Subscription URL points to a private or reserved address", english)
            assertEquals("لینک اشتراک به یک نشانی خصوصی یا رزروشده اشاره می‌کند", persian)
            for (output in listOf(english, persian, localizedNotice("en", importNotice), localizedNotice("fa", importNotice))) {
                assertFalse(output.contains(internalIp))
                assertFalse(output.contains(token))
                assertFalse(output.contains("/private"))
            }
            assertEquals(url, repository.getSubscription(saved.id)?.url)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun mixedQrRequiresConsentAndOnlySavesFeedsWithAcceptedNodes() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val vm = LuxyVpnViewModel(app)
            val first = server.url("/private-path?token=first").toString()
            val second = server.url("/other-feed?token=second").toString()
            val payload = "$first\n$first#duplicate\n$second\nsocks://direct.example.test:1080"
            val draft = vm.inspectQrImport(payload) as QrProviderConsent
            assertEquals(List(2) { server.url("/").host }, draft.hosts)
            assertEquals(1, draft.directServerCount)
            assertEquals(0, server.requestCount)
            assertTrue(repository.getAllSubscriptions().isEmpty())
            assertTrue(repository.getAllProfiles().isEmpty())

            draft.cancel()
            assertNull(vm.confirmQrImport(draft, listOf("Cancelled"), SubscriptionRefreshSchedule.HOURLY))
            assertEquals(0, server.requestCount)
            assertTrue(repository.getAllSubscriptions().isEmpty())
            assertTrue(repository.getAllProfiles().isEmpty())

            val accepted = vm.inspectQrImport(payload) as QrProviderConsent
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse().setBody("socks://from-feed.example.test:1080"))
            server.enqueue(MockResponse().setBody("no usable servers"))
            val summary = checkNotNull(vm.confirmQrImport(
                accepted, listOf("Work", "Invalid"), SubscriptionRefreshSchedule.EVERY_6_HOURS
            ))
            assertEquals(1, summary.subscriptions)
            assertEquals(2, summary.profiles)
            assertEquals(1, summary.failures.size)
            val stored = repository.getAllSubscriptions().single()
            assertEquals(first, stored.url)
            assertEquals("Work", stored.name)
            assertEquals(6, stored.autoUpdateHours)
            assertEquals(setOf("direct.example.test", "from-feed.example.test"), repository.getAllProfiles().map { it.address }.toSet())
            assertEquals(2, server.requestCount)
            assertNull(vm.confirmQrImport(accepted, emptyList(), SubscriptionRefreshSchedule.DEFAULT))
            val duplicate = vm.inspectQrImport(first) as QrProviderConsent
            val duplicateResult = vm.confirmQrImport(duplicate, listOf("Different name"), SubscriptionRefreshSchedule.DEFAULT)
            assertEquals(SubscriptionInputFailure.DUPLICATE_URL, duplicateResult?.subscriptionFailure)
            assertEquals(stored, repository.getAllSubscriptions().single())
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun qrImportSharesDirectDeduplicationAndRejectsCleartextBeforeAnyWrites() = runBlocking {
        val vm = LuxyVpnViewModel(app)
        val direct = "socks://fixture.example.test:1080"
        assertEquals(
            QrImportResult.Rejected(SubscriptionInputFailure.HTTPS_REQUIRED.message),
            vm.inspectQrImport("$direct\nhttp://public.example.test/private?token=one")
        )
        assertTrue(repository.getAllProfiles().isEmpty())
        val first = vm.inspectQrImport(direct) as QrImportResult.Finished
        assertEquals(1, first.summary.profiles)
        val fromText = vm.importDeepLinksAsync(direct)
        val fromQr = vm.inspectQrImport(direct) as QrImportResult.Finished
        assertEquals(1, fromQr.summary.duplicates)
        assertEquals(fromText, fromQr.summary)
        assertEquals(1, repository.getAllProfiles().size)
        assertTrue(repository.getAllSubscriptions().isEmpty())
    }

    @Test
    fun qrProviderConfirmationRechecksDisconnectedOnlyAdmission() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val vm = LuxyVpnViewModel(app)
            val url = server.url("/private").toString()
            val draft = vm.inspectQrImport(url) as QrProviderConsent
            val node = profile("connecting")
            repository.saveProfile(node)
            assertTrue(app.tunnelManager.connectCandidates(listOf(node)))
            val blocked = checkNotNull(vm.confirmQrImport(draft, emptyList(), SubscriptionRefreshSchedule.DEFAULT))
            assertEquals(listOf(Message("Disconnect before importing")), blocked.failures)
            assertEquals(QrImportResult.Rejected("Disconnect before importing"), vm.inspectQrImport(url))
            assertEquals(0, server.requestCount)
            assertTrue(repository.getAllSubscriptions().isEmpty())
            assertEquals(listOf(node.id), repository.getAllProfiles().map { it.id })
        }
    }

    private suspend fun awaitMainUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
            if (condition()) return
            delay(20)
        }
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        assertTrue("Condition was not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun smartCleanupPlanTracksProfilesAndNeverSuggestsActiveNode() = runBlocking {
        val active = profile("active", HealthStatus.INVALID)
        val cleanup = profile("cleanup", HealthStatus.INVALID)
        withContext(Dispatchers.IO) {
            repository.saveProfiles(listOf(active, cleanup))
            repository.setActiveProfile(null)
        }

        val viewModel = LuxyVpnViewModel(app)
        awaitMainUntil {
            viewModel.smartCleanupPlan.value.totalSuggested == 2
        }

        app.tunnelManager.connectCandidates(listOf(active))
        awaitMainUntil {
            val suggestedIds = viewModel.smartCleanupPlan.value.groups
                .flatMap { it.items }
                .map { it.profile.id }
            viewModel.telemetry.value.activeNode?.id == active.id &&
                active.id !in suggestedIds && cleanup.id in suggestedIds
        }
    }

    @Test
    fun dismissCleanupSuggestionsUpdatesPlanAndPersistsInSettings() = runBlocking {
        val invalid = profile("keep-me", HealthStatus.INVALID)
        withContext(Dispatchers.IO) {
            repository.saveProfiles(listOf(invalid))
            repository.setActiveProfile(null)
        }

        val viewModel = LuxyVpnViewModel(app)
        val settingsJob = kotlinx.coroutines.CoroutineScope(Dispatchers.Main.immediate).launch {
            viewModel.settings.collect {}
        }
        try {
            awaitMainUntil { viewModel.smartCleanupPlan.value.totalSuggested == 1 }
            val item = viewModel.smartCleanupPlan.value.groups.single().items.single()
            val key = com.example.core.SmartCleanupAnalyzer.dismissalKey(item)

            viewModel.dismissCleanupSuggestions(listOf(item))
            awaitMainUntil {
                viewModel.smartCleanupPlan.value.totalSuggested == 0 &&
                    viewModel.uiNotice.value == UiNotice.Message("Kept 1 configuration(s)")
            }

            assertEquals(setOf(key), repository.settingsFlow.first().dismissedCleanupKeys)
            repository.updateSettings { it.copy(language = "en") }
            assertEquals(setOf(key), repository.settingsFlow.first().dismissedCleanupKeys)
        } finally {
            settingsJob.cancel()
        }
    }

    @Test
    fun disconnectResetsExpandedDetails() = runBlocking {
        val viewModel = LuxyVpnViewModel(app)
        val active = profile("expanded-details")
        app.tunnelManager.connectCandidates(listOf(active))
        awaitMainUntil { viewModel.telemetry.value.activeNode?.id == active.id }

        viewModel.setDetailsExpanded(true)
        assertTrue(tunnelManagerFlag("detailsExpanded"))

        withContext(Dispatchers.IO) {
            app.tunnelManager.disconnectAndAwait("details reset integration test")
        }
        awaitMainUntil {
            !viewModel.detailsExpanded.value &&
                viewModel.telemetry.value.connectionState == ConnectionState.DISCONNECTED &&
                !tunnelManagerFlag("detailsExpanded")
        }
    }

    @Test
    fun cleanupTrashEntriesCanBeMovedRestoredAndPermanentlyDeleted() = runBlocking {
        val invalid = profile("trash-me", HealthStatus.INVALID)
        withContext(Dispatchers.IO) {
            repository.saveProfiles(listOf(invalid))
            repository.setActiveProfile(null)
        }
        val viewModel = LuxyVpnViewModel(app)
        awaitMainUntil { viewModel.smartCleanupPlan.value.totalSuggested == 1 }

        val cleanupItem = viewModel.smartCleanupPlan.value.groups.single().items.single()
        viewModel.moveCleanupItemsToTrash(listOf(cleanupItem))
        awaitMainUntil {
            viewModel.allProfiles.value.isEmpty() &&
                viewModel.trashEntries.value.size == 1 &&
                viewModel.lastDeletedBatch.value != null &&
                viewModel.uiNotice.value == UiNotice.Message("Moved 1 configuration(s) to Trash")
        }
        assertEquals(UiNotice.Message("Moved 1 configuration(s) to Trash"), viewModel.uiNotice.value)

        val trashEntry = viewModel.trashEntries.value.single()
        viewModel.restoreTrashEntries(listOf(trashEntry.id))
        awaitMainUntil {
            viewModel.allProfiles.value.singleOrNull()?.id == invalid.id &&
                viewModel.trashEntries.value.isEmpty() &&
                viewModel.uiNotice.value == UiNotice.Message("Restored 1 configuration(s)")
        }
        assertEquals(UiNotice.Message("Restored 1 configuration(s)"), viewModel.uiNotice.value)

        awaitMainUntil { viewModel.smartCleanupPlan.value.totalSuggested == 1 }
        val restoredItem = viewModel.smartCleanupPlan.value.groups.single().items.single()
        viewModel.moveCleanupItemsToTrash(listOf(restoredItem))
        awaitMainUntil { viewModel.trashEntries.value.size == 1 }
        val finalEntry = viewModel.trashEntries.value.single()
        viewModel.permanentlyDeleteTrashEntries(listOf(finalEntry.id))
        awaitMainUntil {
            viewModel.trashEntries.value.isEmpty() &&
                viewModel.uiNotice.value == UiNotice.Message("Permanently deleted 1 configuration(s)")
        }
        assertEquals(UiNotice.Message("Permanently deleted 1 configuration(s)"), viewModel.uiNotice.value)
    }

    @Test
    fun emptyManualLibraryDoesNotInflateConnectionSourcesOrEnabledSourceCount() = runBlocking {
        val subscription = SubscriptionEntity(
            id = "sub-only",
            name = "Only subscription",
            url = "https://feed.example.test/subscription",
            nodeCount = 4,
            lastUpdatedAt = System.currentTimeMillis()
        )
        withContext(Dispatchers.IO) { repository.saveSubscription(subscription) }

        val viewModel = LuxyVpnViewModel(app)
        awaitMainUntil {
            viewModel.connectionSources.value.singleOrNull()?.id == subscription.id
        }

        val sources = viewModel.connectionSources.value
        assertEquals(1, sources.size)
        assertEquals(1, sources.count { it.isEnabledForConnection })
        assertEquals(0, sources.single().totalCount)
    }

    @Test
    fun invalidProfilesAreExcludedFromEligibleProfilesAndSourceCounts() = runBlocking {
        val subscription = SubscriptionEntity(
            id = "health-sub",
            name = "Health subscription",
            url = "https://feed.example.test/health"
        )
        val invalid = profile("invalid", HealthStatus.INVALID).copy(
            sourceType = SourceType.SUBSCRIPTION.name,
            subscriptionId = subscription.id
        )
        val valid = profile("valid").copy(
            sourceType = SourceType.SUBSCRIPTION.name,
            subscriptionId = subscription.id
        )
        withContext(Dispatchers.IO) {
            repository.saveSubscription(subscription)
            repository.saveProfiles(listOf(invalid, valid))
        }

        val viewModel = LuxyVpnViewModel(app)
        awaitMainUntil {
            viewModel.eligibleProfiles.value.map { it.id } == listOf(valid.id) &&
                viewModel.connectionSources.value.singleOrNull()?.eligibleCount == 1
        }

        assertEquals(listOf(valid.id), viewModel.eligibleProfiles.value.map { it.id })
        assertEquals(1, viewModel.connectionSources.value.single().eligibleCount)
    }

    @Test
    fun sourceCountsForLargeMixedLibraryStaySeparate() = runBlocking {
        val feeds = List(10) { index ->
            SubscriptionEntity(
                id = "feed-$index", name = "Feed $index", url = "https://example.test/feed/$index",
                isEnabledForConnection = index != 0
            )
        }
        withContext(Dispatchers.IO) {
            feeds.forEach { repository.saveSubscription(it) }
            repository.saveProfiles(feeds.flatMap { feed ->
                List(100) { index ->
                    profile("${feed.id}-$index").copy(
                        sourceType = SourceType.SUBSCRIPTION.name,
                        subscriptionId = feed.id,
                        isEnabled = index % 2 == 0
                    )
                }
            } + profile("manual-a"))
        }

        val viewModel = LuxyVpnViewModel(app)
        awaitMainUntil { viewModel.connectionSources.value.size == 11 }
        val sources = viewModel.connectionSources.value.associateBy { it.id }
        assertEquals(1, sources.getValue(LuxyVpnViewModel.MANUAL_SOURCE_ID).eligibleCount)
        feeds.forEach { feed ->
            val summary = sources.getValue(feed.id)
            assertEquals(100, summary.totalCount)
            assertEquals(50, summary.eligibleCount)
            assertEquals(feed.isEnabledForConnection, summary.isEnabledForConnection)
        }
    }

    @Test
    fun preferredProfileUpdatesManualCounts() = runBlocking {
        val config = profile("preferred")
        withContext(Dispatchers.IO) { repository.saveProfiles(listOf(config)) }
        val viewModel = LuxyVpnViewModel(app)
        val countsCollector = CoroutineScope(Dispatchers.Unconfined).launch {
            viewModel.manualCounts.collect { }
        }
        try {
            awaitMainUntil { viewModel.manualCounts.value.total == 1 }
            assertEquals(0, viewModel.manualCounts.value.preferred)

            viewModel.setProfilePreferred(config.id, true)
            awaitMainUntil {
                viewModel.allProfiles.value.singleOrNull()?.isPinned == true &&
                    viewModel.manualCounts.value.preferred == 1
            }
        } finally {
            countsCollector.cancel()
        }
    }

    @Test
    fun encryptedBackupRoundTripsAndCannotRestoreWhileConnected() = runBlocking {
        val config = profile("backup-profile")
        val subscription = SubscriptionEntity(
            id = "backup-subscription",
            name = "Backup feed",
            url = "https://feed.example.test/subscription"
        )
        withContext(Dispatchers.IO) {
            repository.saveProfiles(listOf(config))
            repository.saveSubscription(subscription)
        }
        val viewModel = LuxyVpnViewModel(app)
        val passphrase = "integration backup passphrase"
        val backup = viewModel.exportEncryptedBackup(passphrase).getOrThrow().document
        assertTrue(backup.isNotBlank())

        withContext(Dispatchers.IO) {
            repository.deleteProfile(config.id)
            repository.deleteSubscriptionAndNodes(subscription.id)
        }
        val summary = viewModel.restoreEncryptedBackup(backup, passphrase).getOrThrow()
        assertEquals(1, summary.restoredProfiles)
        assertEquals(1, summary.restoredSubscriptions)

        val restored = withContext(Dispatchers.IO) { repository.getAllProfiles().single() }
        app.tunnelManager.connectCandidates(listOf(restored))
        assertTrue(app.tunnelManager.isTunnelActiveOrConnecting())
        val blocked = viewModel.restoreEncryptedBackup(backup, passphrase)
        assertTrue(blocked.isFailure)
        assertEquals("Disconnect before restoring a backup", blocked.exceptionOrNull()?.message)
    }

    @Test
    fun restoreFromDocumentBlocksOverlapAndAppliesTheRestoredLocale() = runBlocking {
        val original = profile("from-backup")
        LocaleManager.setTag(app, "fa")
        withContext(Dispatchers.IO) {
            repository.saveProfiles(listOf(original))
            repository.updateSettings { it.copy(language = "en") }
        }
        val viewModel = LuxyVpnViewModel(app)
        val passphrase = "restore from document"
        val backup = viewModel.exportEncryptedBackup(passphrase).getOrThrow().document
        withContext(Dispatchers.IO) {
            repository.deleteProfile(original.id)
            repository.updateSettings { it.copy(language = "fa") }
        }

        val uri = Uri.parse("content://backup.test/pending.json")
        val reading = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            reading.countDown()
            check(finishRead.await(10, TimeUnit.SECONDS)) { "Timed out waiting for the import attempt" }
            backup.byteInputStream()
        }

        viewModel.restoreBackupFromUri(uri, passphrase)
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            val result = viewModel.importDeepLinksAsync(
                "vless://11111111-2222-3333-4444-555555555556@import.example:443?security=tls"
            )
            assertEquals(listOf(Message("Wait for the current operation to finish")), result.failures)
        } finally {
            finishRead.countDown()
        }
        awaitMainUntil { viewModel.uiNotice.value == UiNotice.Message("Restored 1 configuration(s) and 0 subscription(s)") }
        assertEquals(listOf(original.address), repository.getAllProfiles().map { it.address })
        assertEquals("en", LocaleManager.currentTag(app))
        assertEquals("en", viewModel.appLanguage.value)
    }

    @Test
    fun oversizedBackupReportsTheSizeLimitRatherThanWrongPassword() = runBlocking {
        val uri = Uri.parse("content://backup.test/oversized.json")
        shadowOf(app.contentResolver).registerInputStream(uri, ByteArray(ImportInput.MAX_BYTES + 1).inputStream())
        val viewModel = LuxyVpnViewModel(app)
        viewModel.restoreBackupFromUri(uri, "not a real passphrase")
        awaitMainUntil { viewModel.uiNotice.value == UiNotice.Message(ImportInput.TOO_LARGE) }
        assertTrue(repository.getAllProfiles().isEmpty())
    }

    @Test
    fun documentImportsRequireContentUrisRatherThanLocalFilePaths() = runBlocking {
        val fixture = "vless://11111111-2222-3333-4444-555555555556@document.example:443?security=tls"
        val uri = Uri.parse("content://documents.test/config.txt")
        shadowOf(app.contentResolver).registerInputStream(uri, fixture.byteInputStream())
        val file = File.createTempFile("shared-config-", ".txt", app.cacheDir)
        try {
            file.writeText(fixture)
            val viewModel = LuxyVpnViewModel(app)
            assertEquals(0, viewModel.importDeepLinkUriAsync(Uri.fromFile(file)).profiles)
            assertTrue(repository.getAllProfiles().isEmpty())
            assertEquals(1, viewModel.importDeepLinkUriAsync(uri).profiles)
            assertEquals("document.example", repository.getAllProfiles().single().address)
        } finally {
            file.delete()
        }
    }

    @Test
    fun clipboardAndDocumentRejectionsRenderPhysicalLineTwoWithoutLinkData() = runBlocking {
        val viewModel = LuxyVpnViewModel(app)
        val tokens = listOf(
            "11111111-2222-3333-4444-555555555555", "private-host.example.test", "private-key-fixture",
            "secret-sni.example.test", "secret-fragment-marker", "spider-fixture"
        )
        val rejectedLink = "vless://${tokens[0]}@${tokens[1]}?security=reality&pbk=${tokens[2]}" +
            "&sni=${tokens[3]}&type=xhttp&extra=%7B%22${tokens[5]}%22%3A1%7D#${tokens[4]}"
        val clipboard = "\r\n\uFEFF\u200F$rejectedLink"
        val document = "  # Provider list\r\n\u2066$rejectedLink\u2069"
        val expected = ImportFailure.Link(2, ProxyRejectionReason.UNSUPPORTED_XHTTP_EXTRA)

        viewModel.importText(clipboard)
        awaitMainUntil { viewModel.uiNotice.value is UiNotice.Import }
        val clipboardNotice = viewModel.uiNotice.value as UiNotice.Import
        assertEquals(1, clipboardNotice.rejectionCount)
        assertEquals(expected, clipboardNotice.firstFailure)
        viewModel.clearUiNotice()

        val uri = Uri.parse("content://documents.test/rejected-config.txt")
        shadowOf(app.contentResolver).registerInputStream(uri, document.byteInputStream())
        val documentSummary = viewModel.importDeepLinkUriAsync(uri)
        assertEquals(listOf(expected), documentSummary.failures)
        assertEquals(1, documentSummary.invalid)
        assertEquals(clipboardNotice, viewModel.uiNotice.value)
        assertTrue(repository.getAllProfiles().isEmpty())

        val english = localizedNotice("en", clipboardNotice)
        val persian = localizedNotice("fa", clipboardNotice)
        assertEquals("Nothing imported. Rejected 1: Line 2: Unsupported XHTTP extra settings", english)
        assertEquals("پیکربندی اضافه نشد؛ ۱ مورد پذیرفته نشد: خط ۲: تنظیمات اضافی XHTTP پشتیبانی نمی‌شود", persian)
        for (output in listOf(english, persian, clipboardNotice.toString(), documentSummary.toString())) {
            assertFalse(output.contains("vless://"))
            assertTrue(tokens.none { output.contains(it) })
        }
    }

    private fun localizedNotice(language: String, notice: UiNotice): String {
        val configuration = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
        return UiText.render(app.createConfigurationContext(configuration), notice)
    }

    @Test
    fun detailsAndForegroundStateAreForwardedToTunnelManager() {
        val viewModel = LuxyVpnViewModel(app)
        assertFalse(viewModel.detailsExpanded.value)

        viewModel.toggleDetailsExpanded()
        assertTrue(viewModel.detailsExpanded.value)
        assertEquals(true, tunnelManagerFlag("detailsExpanded"))

        viewModel.setDetailsExpanded(false)
        assertFalse(viewModel.detailsExpanded.value)
        assertEquals(false, tunnelManagerFlag("detailsExpanded"))

        viewModel.setAppForegrounded(false)
        assertEquals(false, tunnelManagerFlag("appForegrounded"))
        viewModel.setAppForegrounded(true)
        assertEquals(true, tunnelManagerFlag("appForegrounded"))
    }

    private fun tunnelManagerFlag(name: String): Boolean {
        val field = app.tunnelManager.javaClass.getDeclaredField(name).apply { isAccessible = true }
        return field.getBoolean(app.tunnelManager)
    }
}
