package com.example

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.example.core.Base64Compat
import com.example.core.ConfigFingerprint
import com.example.data.import.ProfileImporter
import com.example.data.local.LuxyVpnDatabase
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SettingsDataStore
import com.example.data.model.CountryConfidence
import com.example.data.model.CountrySource
import com.example.data.model.HealthStatus
import com.example.data.model.SourceType
import com.example.data.model.StabilitySettings
import com.example.data.repository.LuxyVpnRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ProfileImportAndDeduplicationTest {
    private lateinit var database: LuxyVpnDatabase
    private lateinit var repository: LuxyVpnRepository
    private lateinit var importer: ProfileImporter
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        database = Room.inMemoryDatabaseBuilder(context, LuxyVpnDatabase::class.java).build()
        repository = LuxyVpnRepository(database, SettingsDataStore(context))
        runBlocking { repository.updateSettings { StabilitySettings() } }
        importer = ProfileImporter(repository)
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
        database.close()
    }

    @Test
    fun initializationDoesNotRecreateDeletedProfilesOrRewriteConcurrentPreferences() = runBlocking {
        val dao = database.serverProfileDao()
        // A stored row missing optional metadata used to trigger a full-row startup rewrite.
        val keep = ServerProfileEntity(
            id = "keep", name = "Germany node", protocol = "VLESS",
            address = "keep.example", port = 443, security = "TLS",
            uuidOrPassword = "11111111-2222-3333-4444-555555555555"
        )
        val deleted = keep.copy(id = "deleted", address = "deleted.example")
        dao.upsertAll(listOf(keep, deleted))

        val writing = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        val writer = async {
            database.withTransaction {
                writing.complete(Unit)
                finishWrite.await()
                dao.deleteById(deleted.id)
                dao.updatePinned(keep.id, true)
                dao.setEnabledWithTimestamp(keep.id, false, 1_000L)
            }
        }
        writing.await()
        val startup = async(start = CoroutineStart.UNDISPATCHED) { repository.ensureMigrated() }
        finishWrite.complete(Unit)
        writer.await()
        startup.await()

        assertNull(dao.getById(deleted.id))
        assertEquals(keep.copy(isPinned = true, isEnabled = false, disabledAt = 1_000L), dao.getAll().single())
    }

    @Test
    fun fingerprintDetectsGenuineDuplicatesWithoutMergingMeaningfulDifferences() {
        val base = ServerProfileEntity(
            name = "Node A",
            protocol = "VLESS",
            address = "2001:0db8:0000:0000:0000:0000:0000:0001",
            port = 443,
            uuidOrPassword = "11111111-2222-3333-4444-555555555555",
            transport = "WS",
            security = "TLS",
            sni = "CDN.Example.COM",
            alpn = "h2, http/1.1",
            path = "/ws",
            hostHeader = "cdn.example.com"
        )
        val cosmeticVariant = base.copy(
            id = "other-id",
            name = "Renamed Node B",
            address = "[2001:db8::1]",
            sni = "cdn.example.com",
            alpn = "h2,http/1.1",
            groupName = "Other"
        )
        assertEquals(ConfigFingerprint.compute(base), ConfigFingerprint.compute(cosmeticVariant))

        // Meaningful differences must NEVER collide
        val diffSni = base.copy(sni = "other.example.com")
        val diffPath = base.copy(path = "/ws2")
        val diffTransport = base.copy(transport = "GRPC")
        val diffSecurity = base.copy(security = "REALITY", publicKey = "pbk123")
        val diffUuid = base.copy(uuidOrPassword = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
        val diffPort = base.copy(port = 8443)
        val diffFp = base.copy(fingerprint = "firefox")
        val diffFlow = base.copy(flow = "xtls-rprx-vision")

        val baseFp = ConfigFingerprint.compute(base)
        for (variant in listOf(diffSni, diffPath, diffTransport, diffSecurity, diffUuid, diffPort, diffFp, diffFlow)) {
            assertNotEquals(baseFp, ConfigFingerprint.compute(variant))
        }
    }

    @Test
    fun repeatedManualImportsDeduplicateAndReportCountsWithoutGrowingDatabase() = runBlocking {
        val link1 = "vless://11111111-2222-3333-4444-555555555555@one.example:443?security=tls&sni=one.example#First"
        val link1Renamed = "vless://11111111-2222-3333-4444-555555555555@one.example:443?sni=ONE.EXAMPLE&security=tls#Renamed"
        val link2 = "trojan://secret@two.example:443?sni=two.example#Second"
        val invalid = "hy2://secret@bad.example:443#Unsupported"

        val firstSummary = importer.importText("$link1\n$link1Renamed\n$link2\n$invalid")
        assertEquals(2, firstSummary.profiles)
        assertEquals(1, firstSummary.duplicates)
        assertEquals(1, firstSummary.invalid)
        assertEquals(2, repository.getAllProfiles().size)

        // Re-importing the same links skips all duplicates and does not grow DB
        val secondSummary = importer.importText("$link1\n$link2")
        assertEquals(0, secondSummary.profiles)
        assertEquals(2, secondSummary.duplicates)
        assertEquals(2, repository.getAllProfiles().size)
    }

    @Test
    fun subscriptionRefreshPreservesSourceToggleHealthVerifiedCountryAndManualConfigs() = runBlocking {
        val manualLink = "vless://11111111-2222-3333-4444-555555555555@one.example:443?security=tls#ManualCopy"
        importer.importText(manualLink)
        val manualId = repository.getAllProfiles().single().id

        val subLink1 = "vless://11111111-2222-3333-4444-555555555555@one.example:443?security=tls#SubNode1"
        val subLink2 = "trojan://secret@two.example:443?sni=two.example#SubNode2"
        val url = server.url("/sub").toString()
        server.enqueue(MockResponse().setBody(Base64Compat.encodeToString("$subLink1\n$subLink2".toByteArray())))
        importer.importSubscriptionUrl(url, customName = "MySub")

        val sub = repository.getAllSubscriptions().single()
        repository.setSubscriptionEnabledForConnection(sub.id, false)

        val nodeId = repository.getAllProfiles().first { it.subscriptionId == sub.id && it.address == "one.example" }.id
        repository.setProfileEnabled(nodeId, false)
        val subNode1 = repository.getAllProfiles().first { it.id == nodeId }
        val disabledAt = subNode1.disabledAt
        repository.updateProfileHealth(
            subNode1.copy(
                healthStatus = HealthStatus.WORKING.name,
                lastSuccessAt = 123_456L,
                countryCode = "DE",
                countryConfidence = CountryConfidence.VERIFIED.name,
                countrySource = CountrySource.EXIT_VERIFIED.name,
                countryVerifiedAt = 123_456L,
                exitIp = "203.0.113.10",
                lastMeasurementType = "PROXY_HTTP_204"
            )
        )

        // Refresh with subLink1 (renamed) + duplicate subLink1 + new subLink3
        val subLink1Renamed = "vless://11111111-2222-3333-4444-555555555555@one.example:443?security=tls#SubNode1-Updated"
        val subLink3 = "trojan://secret3@three.example:443?sni=three.example#SubNode3"
        server.enqueue(MockResponse().setBody(Base64Compat.encodeToString("$subLink1Renamed\n$subLink1\n$subLink3".toByteArray())))
        val refreshSummary = importer.refreshSubscription(sub.id)

        assertEquals(2, refreshSummary.profiles)
        assertEquals(1, refreshSummary.duplicates)

        val refreshedSub = repository.getAllSubscriptions().single()
        assertFalse(refreshedSub.isEnabledForConnection)
        assertEquals(2, refreshedSub.nodeCount)

        val all = repository.getAllProfiles()
        // Manual node untouched
        val manualAfter = all.first { it.id == manualId }
        assertEquals(SourceType.MANUAL.name, manualAfter.sourceType)
        assertEquals("ManualCopy", manualAfter.name)

        // Unchanged fingerprint in subscription kept its ID, health, verified country, and disabled state
        val subNode1After = all.first { it.id == subNode1.id }
        assertEquals("SubNode1-Updated", subNode1After.name)
        assertEquals(HealthStatus.WORKING.name, subNode1After.healthStatus)
        assertEquals("DE", subNode1After.countryCode)
        assertEquals(CountryConfidence.VERIFIED.name, subNode1After.countryConfidence)
        assertFalse(subNode1After.isEnabled)
        assertNotNull(disabledAt)
        assertEquals(disabledAt, subNode1After.disabledAt)
        assertEquals("PROXY_HTTP_204", subNode1After.lastMeasurementType)
    }

    @Test
    fun sourceToggleIsNotOverwrittenByAnInFlightRefresh() = runBlocking {
        val link = "vless://11111111-2222-3333-4444-555555555555@one.example:443?security=tls"
        server.enqueue(MockResponse().setBody(link))
        assertEquals(1, importer.importSubscriptionUrl(server.url("/sub").toString()).subscriptions)
        val sub = repository.getAllSubscriptions().single()

        suspend fun refreshWhileTogglingSource(response: MockResponse, enabled: Boolean) = coroutineScope {
            val requestReceived = CountDownLatch(1)
            val returnResponse = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestReceived.countDown()
                    return if (returnResponse.await(5, TimeUnit.SECONDS)) response
                    else MockResponse().setResponseCode(500)
                }
            }
            val refresh = async { importer.refreshSubscription(sub.id) }
            try {
                assertTrue(withContext(Dispatchers.IO) { requestReceived.await(5, TimeUnit.SECONDS) })
                repository.setSubscriptionEnabledForConnection(sub.id, enabled)
            } finally {
                returnResponse.countDown()
            }
            refresh.await()
        }

        val success = refreshWhileTogglingSource(MockResponse().setBody(link), enabled = false)
        assertEquals(1, success.profiles)
        assertFalse(repository.getAllSubscriptions().single().isEnabledForConnection)

        val failure = refreshWhileTogglingSource(MockResponse().setResponseCode(503), enabled = true)
        assertTrue(failure.failures.isNotEmpty())
        val afterFailure = repository.getAllSubscriptions().single()
        assertTrue(afterFailure.isEnabledForConnection)
        assertEquals("Failed", afterFailure.lastStatus)
        assertEquals(1, repository.getAllProfiles().size)

        val failedImport = importer.importSubscriptionUrl(server.url("/unavailable").toString(), "Unavailable")
        assertTrue(failedImport.failures.isNotEmpty())
        assertEquals(sub.id, repository.getAllSubscriptions().single().id)
    }

    @Test
    fun largeBatchImportOf1000ConfigsCompletesCleanlyWithoutDuplicates() = runBlocking {
        val lines = (1..1000).joinToString("\n") { i ->
            "vless://11111111-2222-3333-4444-555555555555@node$i.example:443?security=tls#Node-$i"
        }
        val summary = importer.importText(lines)
        assertEquals(1000, summary.profiles)
        assertEquals(0, summary.duplicates)
        assertEquals(1000, repository.getAllProfiles().size)
    }
}
