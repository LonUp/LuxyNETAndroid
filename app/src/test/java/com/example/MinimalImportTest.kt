package com.example

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.Base64Compat
import com.example.core.ImportFailure
import com.example.core.ImportFailure.Message
import com.example.core.ImportInput
import com.example.core.ProxyRejectionReason
import com.example.core.ProxyUriParser
import com.example.core.SubscriptionInputException
import com.example.core.SubscriptionInputFailure
import com.example.core.blockedSubscriptionLiterals
import com.example.data.import.ImportSummary
import com.example.data.import.ProfileImporter
import com.example.data.local.LuxyVpnDatabase
import com.example.data.local.SettingsDataStore
import com.example.data.local.SubscriptionEntity
import com.example.data.model.NodeFeatureOverrides
import com.example.data.model.StabilitySettings
import com.example.data.repository.LuxyVpnRepository
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MinimalImportTest {
    private lateinit var database: LuxyVpnDatabase
    private lateinit var repository: LuxyVpnRepository
    private lateinit var importer: ProfileImporter
    private lateinit var server: MockWebServer
    private val first = "vless://11111111-2222-3333-4444-555555555555@one.example:443?security=tls"
    private val second = "trojan://secret@two.example:443?sni=tls.example"

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        database = Room.inMemoryDatabaseBuilder(context, LuxyVpnDatabase::class.java).build()
        repository = LuxyVpnRepository(database, SettingsDataStore(context))
        runBlocking { repository.updateSettings { StabilitySettings() } }
        importer = ProfileImporter(repository)
        server = MockWebServer().apply { start() }
    }

    @After fun tearDown() {
        server.shutdown()
        database.close()
    }

    @Test fun subscriptionImportReturnsOnlyAfterNodesAndSubscriptionAreReadable() = runBlocking {
        server.enqueue(MockResponse().setBody(Base64Compat.encodeToString("$first\n$second".toByteArray()))
            .setBodyDelay(100, TimeUnit.MILLISECONDS)
            .setHeader("profile-title", "My subscription")
            .setHeader("subscription-userinfo", "upload=12; download=34; total=100"))
        val summary = importer.importText(server.url("/subscription?token=private").toString())
        assertEquals(2, summary.profiles)
        assertEquals(1, summary.subscriptions)
        assertTrue(summary.failures.isEmpty())
        val nodes = repository.getAllProfiles()
        val subscription = repository.getAllSubscriptions().single()
        assertEquals(2, nodes.size)
        assertTrue(nodes.all { it.subscriptionId == subscription.id })
        assertEquals("My subscription", subscription.name)
        assertEquals(34L, subscription.downloadBytes)
        assertTrue(nodes.any { it.id == repository.getSettings().activeProfileId })
        assertFalse(repository.getSettings().experimentalModeEnabled)
    }

    @Test fun encryptedVlessSubscriptionPersistsWithoutExperimentalSettings() = runBlocking {
        val key = Base64Compat.encodeToString(ByteArray(32) { it.toByte() }, urlSafe = true, noPadding = true)
        val encryption = "mlkem768x25519plus.xorpub.0rtt.$key"
        val links = (1..10).joinToString("\n") { index ->
            "vless://11111111-2222-3333-4444-555555555555@node$index.example:443" +
                "?encryption=$encryption&security=none&type=tcp&headerType=none&flow=xtls-rprx-vision"
        }
        server.enqueue(MockResponse().setBody(Base64Compat.encodeToString(links.toByteArray())))
        val summary = importer.importText(server.url("/encrypted").toString())
        assertEquals(10, summary.profiles)
        assertEquals(1, summary.subscriptions)
        assertTrue(summary.failures.isEmpty())
        val nodes = repository.getAllProfiles()
        assertEquals(10, nodes.size)
        assertTrue(nodes.all { it.encryption == encryption && it.security == "NONE" })
        assertFalse(repository.getSettings().experimentalModeEnabled)
    }

    @Test fun clipboardVlessWithBlankSecurityPersistsMlKemAndVision() = runBlocking {
        val encryption = "mlkem768x25519plus.xorpub.0rtt.hSDwCYkwp1R0i33ctD73Wg2_Og0mOBr066SpjqqbTmo"
        val clipboard = "vless://00000000-0000-4000-8000-000000000000@example.com:443?security=" +
            "&encryption=$encryption&headerType=none&type=tcp&flow=xtls-rprx-vision#%F0%9F%87%A9%F0%9F%87%AA%20DE"

        assertEquals(ImportSummary(profiles = 1), importer.importText(clipboard))
        val profile = repository.getAllProfiles().single()
        assertEquals("NONE", profile.security)
        assertEquals("TCP", profile.transport)
        assertEquals(encryption, profile.encryption)
        assertEquals("xtls-rprx-vision", profile.flow)
        assertEquals("🇩🇪 DE", profile.name)
        assertTrue(repository.getAllSubscriptions().isEmpty())
    }

    @Test fun failedRefreshNeverCountsSuccessOrOverwritesWorkingNodes() = runBlocking {
        val url = server.url("/subscription").toString()
        server.enqueue(MockResponse().setBody(first))
        assertEquals(1, importer.importText(url).profiles)
        val original = repository.getAllProfiles()
        val subscription = repository.getAllSubscriptions().single()
        for ((index, response) in listOf(
            MockResponse().setResponseCode(503),
            MockResponse().setBody("hy2://secret@unsupported.example:443"),
            MockResponse().setBody("<html>sign in</html>"),
            MockResponse().setBody("vless://id@broken.example:0?security=tls")
        ).withIndex()) {
            server.enqueue(response)
            val failed = importer.importText(url)
            assertEquals(0, failed.profiles)
            assertEquals(0, failed.subscriptions)
            assertTrue(failed.failures.isNotEmpty())
            assertEquals(original, repository.getAllProfiles())
            val stored = repository.getAllSubscriptions().single()
            assertNotNull(stored.lastRefreshFailedAt)
            assertEquals(subscription.copy(lastStatus = "Failed",
                lastError = "Could not update subscription",
                lastRefreshFailedAt = stored.lastRefreshFailedAt, refreshFailureCount = index + 1), stored)
        }
    }

    @Test fun successfulRefreshReusesSubscriptionAndCommitsNewNodes() = runBlocking {
        val url = server.url("/subscription").toString()
        server.enqueue(MockResponse().setBody(first))
        importer.importText(url)
        val id = repository.getAllSubscriptions().single().id
        server.enqueue(MockResponse().setBody(second))
        val refreshed = importer.importText(url)
        assertEquals(1, refreshed.profiles)
        assertEquals(1, repository.getAllSubscriptions().size)
        assertEquals(id, repository.getAllSubscriptions().single().id)
        assertEquals("two.example", repository.getAllProfiles().single().address)
        assertEquals(repository.getAllProfiles().single().id, repository.getSettings().activeProfileId)
    }

    @Test fun refreshCannotRestoreADeletedSubscriptionOrItsNodes() = runBlocking {
        val url = server.url("/subscription").toString()
        server.enqueue(MockResponse().setBody(first))
        assertEquals(1, importer.importText(url).subscriptions)
        val subscription = repository.getAllSubscriptions().single()

        val result = fetchAcrossEdit({ importer.refreshSubscription(subscription.id) }) {
            repository.deleteSubscriptionAndNodes(subscription.id)
        }

        assertTrue(repository.getAllSubscriptions().isEmpty())
        assertTrue(repository.getAllProfiles().isEmpty())
        assertEquals(null, repository.getSettings().activeProfileId)
        assertEquals(0, result.subscriptions)
        assertTrue(result.failures.isNotEmpty())
    }

    @Test fun reimportKeepsConcurrentSubscriptionEditsAndUpdatesProviderMetadata() = runBlocking {
        val url = server.url("/subscription").toString()
        server.enqueue(MockResponse().setBody(first))
        assertEquals(1, importer.importText(url).subscriptions)
        val subscription = repository.getAllSubscriptions().single()

        val result = fetchAcrossEdit({ importer.importText(url) }) {
            repository.editSubscription(subscription.id, "New name", url)
            repository.setSubscriptionEnabledForConnection(subscription.id, false)
            val current = repository.getAllSubscriptions().single()
            repository.saveSubscription(current.copy(autoUpdateHours = 0, refreshRequestToken = null))
        }

        assertEquals(1, result.subscriptions)
        val refreshed = repository.getAllSubscriptions().single()
        assertEquals("New name", refreshed.name)
        assertEquals(0, refreshed.autoUpdateHours)
        assertFalse(refreshed.isEnabledForConnection)
        assertEquals(subscription.createdAt, refreshed.createdAt)
        assertEquals("Provider refreshed", refreshed.profileTitle)
        assertEquals("two.example", repository.getAllProfiles().single().address)
    }

    @Test fun inFlightRefreshCannotReplaceNodesAfterUrlChange() = runBlocking {
        server.enqueue(MockResponse().setBody(first))
        assertEquals(1, importer.importText(server.url("/old").toString()).subscriptions)
        val subscription = repository.getAllSubscriptions().single()
        val nodes = repository.getAllProfiles()
        val newUrl = server.url("/new").toString()

        val result = fetchAcrossEdit({ importer.refreshSubscription(subscription.id) }) {
            repository.editSubscription(subscription.id, "New provider", newUrl)
        }

        assertEquals(0, result.subscriptions)
        val edited = repository.getAllSubscriptions().single()
        assertEquals(newUrl, edited.url)
        assertEquals("Idle", edited.lastStatus)
        assertEquals(null, edited.profileTitle)
        assertEquals(nodes, repository.getAllProfiles())
    }

    @Test fun staleFailureAfterSuccessDoesNotStartBackoff() = runBlocking {
        server.enqueue(MockResponse().setBody(first))
        assertEquals(1, importer.importText(server.url("/sub").toString()).subscriptions)
        val id = repository.getAllSubscriptions().single().id
        val older = fetchAcrossEdit(
            fetch = { importer.refreshSubscription(id) },
            heldResponse = MockResponse().setResponseCode(503),
            concurrentResponse = MockResponse().setBody(second)
        ) {
            repository.editSubscription(id, "New provider", server.url("/new").toString())
            assertEquals(1, importer.refreshSubscription(id).subscriptions)
        }

        assertEquals(0, older.subscriptions)
        assertTrue(older.failures.isNotEmpty())
        val latest = repository.getAllSubscriptions().single()
        assertEquals("Updated", latest.lastStatus)
        assertEquals(null, latest.lastError)
        assertEquals(null, latest.lastRefreshFailedAt)
        assertEquals(0, latest.refreshFailureCount)
        assertEquals("two.example", repository.getAllProfiles().single().address)
    }

    @Test fun changingUrlAwayAndBackInvalidatesTheOriginalRequest() = runBlocking {
        val url = server.url("/original").toString()
        server.enqueue(MockResponse().setBody(first))
        assertEquals(1, importer.importText(url).subscriptions)
        val id = repository.getAllSubscriptions().single().id
        val nodes = repository.getAllProfiles()

        val older = fetchAcrossEdit({ importer.refreshSubscription(id) }) {
            repository.editSubscription(id, "Other provider", server.url("/other").toString())
            repository.editSubscription(id, "Original provider again", url)
        }

        assertEquals(0, older.subscriptions)
        assertTrue(older.failures.isNotEmpty())
        val edited = repository.getAllSubscriptions().single()
        assertEquals("Original provider again", edited.name)
        assertEquals(url, edited.url)
        assertEquals("Idle", edited.lastStatus)
        assertEquals(null, edited.lastUpdatedAt)
        assertEquals(null, edited.profileTitle)
        assertEquals(nodes, repository.getAllProfiles())
    }

    @Test fun oldRequestCannotChangeRecreatedSubscriptionWithSameIdAndCreatedAt() = runBlocking {
        val url = server.url("/subscription").toString()
        server.enqueue(MockResponse().setBody(first))
        assertEquals(1, importer.importText(url).subscriptions)
        val original = repository.getAllSubscriptions().single()
        val restored = SubscriptionEntity(
            id = original.id, name = "Restored", url = url, createdAt = original.createdAt
        )

        val older = fetchAcrossEdit({ importer.refreshSubscription(original.id) }) {
            repository.deleteSubscriptionAndNodes(original.id)
            repository.saveSubscription(restored)
        }

        assertEquals(0, older.subscriptions)
        assertTrue(older.failures.isNotEmpty())
        assertEquals(restored, repository.getAllSubscriptions().single())
        assertTrue(repository.getAllProfiles().isEmpty())
        assertEquals(null, repository.getSettings().activeProfileId)
    }

    @Test fun failureFromDeletedRowCannotStartBackoffOnRecreatedRow() = runBlocking {
        val original = SubscriptionEntity(name = "Original", url = server.url("/subscription").toString())
        val restored = original.copy(name = "Restored")
        repository.saveSubscription(original)

        val older = fetchAcrossEdit(
            fetch = { importer.refreshSubscription(original.id) },
            heldResponse = MockResponse().setResponseCode(503)
        ) {
            repository.deleteSubscriptionAndNodes(original.id)
            repository.saveSubscription(restored)
        }

        assertEquals(0, older.subscriptions)
        assertTrue(older.failures.isNotEmpty())
        assertEquals(restored, repository.getAllSubscriptions().single())
    }

    @Test fun automaticRefreshHonorsOptOutEvenWhenOverdueAndManualRefreshStillRuns() = runBlocking {
        val subscription = SubscriptionEntity(
            name = "Disabled", url = server.url("/sub").toString(), autoUpdateHours = 0,
            lastUpdatedAt = System.currentTimeMillis() - 24 * 3_600_000L
        )
        repository.saveSubscription(subscription)
        server.enqueue(MockResponse().setBody(first))

        assertEquals(0, importer.refreshSubscription(subscription.id, automatic = true).subscriptions)
        assertEquals(0, server.requestCount)
        assertEquals(subscription, repository.getAllSubscriptions().single())
        assertEquals(1, importer.refreshSubscription(subscription.id).subscriptions)
        assertEquals(1, server.requestCount)
    }

    @Test fun cancelledNetworkImportCannotCreateSubscriptionOrNodes() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = async { importer.importText(server.url("/waiting").toString()) }
        assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
        pending.cancelAndJoin()
        assertTrue(repository.getAllProfiles().isEmpty())
        assertTrue(repository.getAllSubscriptions().isEmpty())
    }

    @Test fun mixedImportStoresRealNodesAndReportsUnsupportedEntries() = runBlocking {
        val summary = importer.importText("$first\nhy2://secret@unsupported.example:443\n$second")
        assertEquals(2, summary.profiles)
        assertEquals(listOf(ImportFailure.Link(2, ProxyRejectionReason.UNSUPPORTED_PROTOCOL)), summary.failures)
        assertEquals(setOf("one.example", "two.example"), repository.getAllProfiles().map { it.address }.toSet())
        assertFalse(repository.getSettings().experimentalModeEnabled)
    }

    @Test fun manualImportDeduplicatesGrpcGunButPreservesMultiAndDistinctSpiderPaths() = runBlocking {
        val base = first.substringBefore('?') + "?type=grpc&security=reality&pbk=fixture-key&serviceName=tunnel"
        val links = listOf(
            base, "$base&mode=%20GUN%20&spx=%2F&encryption=NONE#Equivalent",
            "$base&mode=multi", "$base&mode=multi&spx=%2Fother"
        ).joinToString("\n")
        val summary = importer.importText(links)
        assertEquals(ImportSummary(profiles = 3, duplicates = 1), summary)

        val stored = repository.getAllProfiles()
        val features = stored.map { NodeFeatureOverrides.decode(it.featureOverrides) }.toSet()
        assertEquals(setOf(
            NodeFeatureOverrides(), NodeFeatureOverrides(grpcMultiMode = true),
            NodeFeatureOverrides(grpcMultiMode = true, spiderX = "/other")
        ), features)
        assertEquals(3, stored.map { it.canonicalFingerprint }.toSet().size)
        val reimport = stored.joinToString("\n") { ProxyUriParser.toShareUri(it.copy(rawUri = "")) }
        assertEquals(ImportSummary(duplicates = 3), importer.importText(reimport))
        assertEquals(3, repository.getAllProfiles().size)
    }

    @Test fun subscriptionPreservesTypedRejectionsOnPhysicalLinesInDecodedFeed() = runBlocking {
        val decoded = "\r\n$first&insecure=true\r\n$second"
        server.enqueue(MockResponse().setBody(Base64Compat.encodeToString(decoded.toByteArray())))
        val summary = importer.importSubscriptionUrl(server.url("/typed-errors").toString())
        assertEquals(1, summary.profiles)
        assertEquals(1, summary.invalid)
        assertEquals(listOf(ImportFailure.Link(2, ProxyRejectionReason.TLS_VERIFICATION_DISABLED)), summary.failures)
        assertEquals("two.example", repository.getAllProfiles().single().address)
    }

    @Test fun aFeedWithNoUsableLinksReportsItsTypedFailureWithoutBeingSaved() = runBlocking {
        server.enqueue(MockResponse().setBody("\r\n$first&insecure=true"))
        val summary = importer.importText(server.url("/rejected-feed").toString())
        assertEquals(0, summary.profiles)
        assertEquals(1, summary.invalid)
        assertEquals(listOf(ImportFailure.Link(2, ProxyRejectionReason.TLS_VERIFICATION_DISABLED)), summary.failures)
        assertTrue(repository.getAllSubscriptions().isEmpty())
    }

    @Test fun oversizedSubscriptionResponseCannotOverwriteExistingNodes() = runBlocking {
        val url = server.url("/subscription").toString()
        server.enqueue(MockResponse().setBody(first))
        importer.importText(url)
        val original = repository.getAllProfiles()
        server.enqueue(MockResponse().setBody(second)
            .setHeader("Content-Length", ImportInput.MAX_BYTES + 1))
        val rejected = importer.importText(url)
        assertEquals(0, rejected.profiles)
        assertEquals(0, rejected.subscriptions)
        assertEquals(listOf(Message(ImportInput.TOO_LARGE)), rejected.failures)
        assertEquals(original, repository.getAllProfiles())
    }

    @Test fun subscriptionRefreshPreservesStoredUnsupportedProfilesWithoutImportingNewOnes() = runBlocking {
        val url = server.url("/subscription").toString()
        server.enqueue(MockResponse().setBody(first))
        importer.importText(url)
        val old = repository.getAllProfiles().single()
        val preserved = old.copy(id = "old-experimental", protocol = "HYSTERIA2")
        database.serverProfileDao().upsert(preserved)
        server.enqueue(MockResponse().setBody(second))
        val refreshed = importer.importText(url)
        assertEquals(1, refreshed.profiles)
        assertEquals(2, repository.getAllProfiles().size)
        assertEquals(preserved, repository.getAllProfiles().first { it.id == preserved.id })
    }

    @Test fun invalidReplacementIsRejectedBeforeDeletingWorkingNodes() = runBlocking {
        server.enqueue(MockResponse().setBody(first))
        importer.importText(server.url("/subscription").toString())
        val subscription = repository.getAllSubscriptions().single()
        val original = repository.getAllProfiles()
        try {
            repository.importSubscription(subscription, listOf(original.single().copy(port = 0)))
            throw AssertionError("Invalid replacement should be rejected")
        } catch (_: IllegalArgumentException) {
            assertEquals(original, repository.getAllProfiles())
        }
    }

    @Test fun subscriptionRefreshReportsPersistedCountAfterTrashSuppression() = runBlocking {
        server.enqueue(MockResponse().setBody(first))
        assertEquals(1, importer.importText(server.url("/subscription").toString()).profiles)
        val subscription = repository.getAllSubscriptions().single()
        val node = repository.getAllProfiles().single()

        repository.deleteProfilesWithBackup(listOf(node.id), "Delete subscription node")
        server.enqueue(MockResponse().setBody(first))
        val refresh = importer.refreshSubscription(subscription.id)
        assertEquals(1, refresh.subscriptions)
        assertEquals(0, refresh.profiles)
        assertTrue(repository.getAllProfiles().isEmpty())
        assertEquals(0, repository.getAllSubscriptions().single().nodeCount)
    }

    @Test fun refreshFailureRecordsSafeStatusAndPreservesLastSuccessAndActiveNode() = runBlocking {
        val url = server.url("/subscription?token=private-secret").toString()
        server.enqueue(MockResponse().setBody(first)
            .setHeader("subscription-userinfo", "upload=10; download=20; total=100; expire=2000000000"))
        importer.importText(url)
        val original = repository.getAllSubscriptions().single()
        val nodes = repository.getAllProfiles()
        val active = repository.getSettings().activeProfileId
        for ((index, response) in listOf(
            MockResponse().setResponseCode(503),
            MockResponse().setBody("vless://private-secret@broken.example:0"),
            MockResponse().setBody("<html>private-secret</html>")
        ).withIndex()) {
            server.enqueue(response)
            assertEquals(0, importer.refreshSubscription(original.id).subscriptions)
            val failed = repository.getAllSubscriptions().single()
            assertNotNull(failed.lastRefreshFailedAt)
            assertEquals(original.copy(lastStatus = "Failed",
                lastError = "Could not update subscription", lastRefreshFailedAt = failed.lastRefreshFailedAt,
                refreshFailureCount = index + 1), failed)
            assertFalse(failed.lastError.orEmpty().contains("private-secret"))
            assertEquals(nodes, repository.getAllProfiles())
            assertEquals(active, repository.getSettings().activeProfileId)
        }
    }

    @Test fun manualNameSurvivesRefreshAndMissingMetadataClearsOldQuota() = runBlocking {
        val url = server.url("/subscription").toString()
        server.enqueue(MockResponse().setBody(first).setHeader("profile-title", "Provider")
            .setHeader("subscription-userinfo", "upload=10; download=20; total=100; expire=2000000000"))
        importer.importText(url)
        val original = repository.getAllSubscriptions().single()
        repository.editSubscription(original.id, " My name ", url)
        server.enqueue(MockResponse().setBody(second).setHeader("profile-title", "Provider renamed"))
        assertEquals(1, importer.refreshSubscription(original.id).subscriptions)
        val updated = repository.getAllSubscriptions().single()
        assertEquals(original.id, updated.id)
        assertEquals("My name", updated.name)
        assertEquals("Provider renamed", updated.profileTitle)
        assertNull(updated.uploadBytes)
        assertNull(updated.downloadBytes)
        assertNull(updated.totalBytes)
        assertNull(updated.expireAtEpochSec)
        assertEquals("Updated", updated.lastStatus)
        assertEquals(null, updated.lastError)
        // Importing the same URL is also a refresh, not a provider-controlled rename.
        server.enqueue(MockResponse().setBody(first).setHeader("profile-title", "Another title"))
        importer.importText(url)
        assertEquals("My name", repository.getAllSubscriptions().single().name)
    }

    @Test fun changingUrlClearsProviderMetadataButRetainsNodesUntilSuccessfulReplacement() = runBlocking {
        server.enqueue(MockResponse().setBody(first).setHeader("profile-title", "Old provider")
            .setHeader("subscription-userinfo", "upload=10; download=20; total=100; expire=2000000000"))
        importer.importText(server.url("/old").toString())
        val original = repository.getAllSubscriptions().single()
        val nodes = repository.getAllProfiles()
        val active = repository.getSettings().activeProfileId
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(importer.refreshSubscription(original.id).failures.isNotEmpty())
        val newUrl = server.url("/new?token=new-secret").toString()
        repository.editSubscription(original.id, "New provider", " $newUrl#display ")
        val edited = repository.getAllSubscriptions().single()
        assertEquals(original.id, edited.id)
        assertEquals(newUrl, edited.url)
        assertEquals(original.createdAt, edited.createdAt)
        assertEquals(null, edited.lastUpdatedAt)
        assertEquals(null, edited.lastError)
        assertEquals(null, edited.lastRefreshFailedAt)
        assertEquals(0, edited.refreshFailureCount)
        assertEquals(null, edited.profileTitle)
        assertEquals("Idle", edited.lastStatus)
        assertNull(edited.uploadBytes)
        assertNull(edited.downloadBytes)
        assertNull(edited.totalBytes)
        assertNull(edited.expireAtEpochSec)
        assertEquals(nodes, repository.getAllProfiles())
        server.enqueue(MockResponse().setResponseCode(403))
        importer.refreshSubscription(original.id)
        assertEquals(nodes, repository.getAllProfiles())
        assertEquals(active, repository.getSettings().activeProfileId)
        server.enqueue(MockResponse().setBody(second))
        assertEquals(1, importer.refreshSubscription(original.id).subscriptions)
        val updated = repository.getAllSubscriptions().single()
        assertEquals(null, updated.lastRefreshFailedAt)
        assertEquals(0, updated.refreshFailureCount)
        assertEquals("two.example", repository.getAllProfiles().single().address)
        assertEquals(original.id, repository.getAllProfiles().single().subscriptionId)
        assertEquals("New provider", updated.name)
    }

    @Test fun invalidOrDuplicateUrlEditsCannotAlterSubscriptionsOrNodes() = runBlocking {
        for (path in listOf("/one", "/two")) {
            server.enqueue(MockResponse().setBody(first))
            importer.importText(server.url(path).toString())
        }
        val subscriptions = repository.getAllSubscriptions()
        val original = subscriptions.first()
        val other = subscriptions.last()
        val nodes = repository.getAllProfiles()
        for (url in listOf("ftp://example.com/file", "not a url", other.url + "#duplicate")) {
            try {
                repository.editSubscription(original.id, "Changed", url)
                throw AssertionError("Invalid or duplicate URL was accepted")
            } catch (_: IllegalArgumentException) {
                assertEquals(subscriptions, repository.getAllSubscriptions())
                assertEquals(nodes, repository.getAllProfiles())
            }
        }
    }

    @Test fun deleteRemovesOnlyOwnedNodesAndRepairsActiveProfile() = runBlocking {
        server.enqueue(MockResponse().setBody(first))
        importer.importText(server.url("/one").toString())
        val firstSubscription = repository.getAllSubscriptions().single()
        server.enqueue(MockResponse().setBody(second))
        importer.importText(server.url("/two").toString())
        val other = repository.getAllSubscriptions().first { it.id != firstSubscription.id }
        val remainingNodes = repository.getAllProfiles().filter { it.subscriptionId == other.id }
        repository.setActiveProfile(repository.getAllProfiles().first { it.subscriptionId == firstSubscription.id }.id)
        repository.deleteSubscriptionAndNodes(firstSubscription.id)
        assertEquals(listOf(other), repository.getAllSubscriptions())
        assertEquals(remainingNodes, repository.getAllProfiles())
        assertEquals(remainingNodes.single().id, repository.getSettings().activeProfileId)
        repository.deleteSubscriptionAndNodes(firstSubscription.id)
        assertEquals(remainingNodes.single().id, repository.getSettings().activeProfileId)
        repository.deleteSubscriptionAndNodes(other.id)
        assertTrue(repository.getAllSubscriptions().isEmpty())
        assertTrue(repository.getAllProfiles().isEmpty())
        assertEquals(null, repository.getSettings().activeProfileId)
    }

    @Test fun importSubscriptionUrlValidatesPreservesCustomNameAndDeduplicates() = runBlocking {
        val invalid = importer.importSubscriptionUrl("vless://11111111-2222-3333-4444-555555555555@one.example:443")
        assertEquals(0, invalid.subscriptions)
        assertEquals(listOf(Message("Invalid HTTP(S) subscription URL")), invalid.failures)
        assertTrue(repository.getAllSubscriptions().isEmpty())

        val url = server.url("/custom-sub").toString()
        server.enqueue(MockResponse().setBody(first).setHeader("profile-title", "Provider Title"))
        val created = importer.importSubscriptionUrl(" $url#display ", customName = "My Custom Plan")
        assertEquals(1, created.subscriptions)
        assertEquals(1, created.profiles)
        val saved = repository.getAllSubscriptions().single()
        assertEquals("My Custom Plan", saved.name)
        assertEquals(url, saved.url)

        val duplicate = importer.importSubscriptionUrl("$url#another-fragment", customName = "Ignored Duplicate Name")
        assertEquals(0, duplicate.subscriptions)
        assertEquals(com.example.core.SubscriptionInputFailure.DUPLICATE_URL, duplicate.subscriptionFailure)
        assertEquals(listOf(saved), repository.getAllSubscriptions())
        assertEquals("one.example", repository.getAllProfiles().single().address)
        assertEquals(1, server.requestCount)
    }

    @Test fun cleartextPublicSubscriptionUrlsAreRejectedAtEveryBoundary() = runBlocking {
        // Direct import of a public http:// URL.
        val direct = importer.importSubscriptionUrl("http://subs.example.net/base64-list")
        assertEquals(listOf(Message("Subscription URL must use HTTPS")), direct.failures)
        assertTrue(repository.getAllSubscriptions().isEmpty())

        // Via LinkImporter (clipboard / file / SEND import path).
        val viaText = importer.importText("http://subs.example.net/base64-list")
        assertEquals(0, viaText.profiles)
        assertEquals(0, viaText.subscriptions)
        assertEquals(listOf(Message("Subscription URL must use HTTPS")), viaText.failures)
        assertTrue(repository.getAllSubscriptions().isEmpty())

        // Editing an existing subscription to a public http:// URL.
        server.enqueue(MockResponse().setBody(first))
        importer.importText(server.url("/seed").toString())
        val seeded = repository.getAllSubscriptions().single()
        val nodes = repository.getAllProfiles()
        try {
            repository.editSubscription(seeded.id, "Changed", "http://subs.example.net/base64-list")
            throw AssertionError("Public http:// URL was accepted by editSubscription")
        } catch (_: IllegalArgumentException) {
            assertEquals(listOf(seeded), repository.getAllSubscriptions())
            assertEquals(nodes, repository.getAllProfiles())
        }
        // Loopback URLs stay allowed (local panels).
        repository.editSubscription(seeded.id, "Local", server.url("/still-local").toString())
        assertEquals("Local", repository.getAllSubscriptions().single().name)
    }

    @Test fun nonPublicHttpsLiteralsAreRejectedBySubscriptionImportAndEdit() = runBlocking {
        server.enqueue(MockResponse().setBody(first))
        assertEquals(1, importer.importText(server.url("/seed").toString()).subscriptions)
        val seeded = repository.getAllSubscriptions().single()
        val nodes = repository.getAllProfiles()
        val reason = SubscriptionInputFailure.NON_PUBLIC_ADDRESS

        for (host in blockedSubscriptionLiterals + "[::ffff:127.0.0.1]") {
            val url = "https://$host/feed?token=fixture-secret"
            for (summary in listOf(importer.importSubscriptionUrl(url), importer.importText(url))) {
                assertEquals(host, reason, summary.subscriptionFailure)
                assertEquals(listOf(Message(reason.message)), summary.failures)
                assertEquals(0, summary.subscriptions)
            }
            val failure = runCatching { repository.editSubscription(seeded.id, "Changed", url) }.exceptionOrNull()
            assertEquals(host, reason, (failure as? SubscriptionInputException)?.reason)
        }
        assertEquals(listOf(seeded), repository.getAllSubscriptions())
        assertEquals(nodes, repository.getAllProfiles())
        assertEquals(1, server.requestCount)
    }

    @Test fun fetchFollowsLocalRedirectsAndRejectsPublicHttpBeforeSaving() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/feed"))
        server.enqueue(MockResponse().setBody(first))
        assertEquals(1, importer.importSubscriptionUrl(server.url("/local").toString()).subscriptions)
        assertEquals(2, server.requestCount)

        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://public.example/feed"))
        val rejected = importer.importSubscriptionUrl(server.url("/blocked").toString())
        assertEquals(0, rejected.subscriptions)
        assertEquals(listOf(Message("Subscription URL must use HTTPS")), rejected.failures)
        assertEquals(3, server.requestCount)
        assertEquals(server.url("/local").toString(), repository.getAllSubscriptions().single().url)
    }

    private suspend fun fetchAcrossEdit(
        fetch: suspend () -> ImportSummary,
        heldResponse: MockResponse = MockResponse().setBody(second).setHeader("profile-title", "Provider refreshed"),
        concurrentResponse: MockResponse? = null,
        edit: suspend () -> Unit
    ): ImportSummary = coroutineScope {
        val requestStarted = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val firstRequest = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!firstRequest.getAndSet(false)) return concurrentResponse ?: MockResponse().setResponseCode(404)
                requestStarted.countDown()
                check(releaseResponse.await(15, TimeUnit.SECONDS)) { "Test did not release the fetch" }
                return heldResponse
            }
        }
        val inFlight = async(Dispatchers.IO) { fetch() }
        try {
            assertTrue(requestStarted.await(10, TimeUnit.SECONDS))
            edit()
        } finally {
            releaseResponse.countDown()
        }
        inFlight.await()
    }
}
