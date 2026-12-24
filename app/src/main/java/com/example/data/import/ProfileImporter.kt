package com.example.data.import

import com.example.core.ClientPolicy
import com.example.core.ConfigFingerprint
import com.example.core.CountryDetector
import com.example.core.ImportFailure
import com.example.core.ImportFailure.Message
import com.example.core.SubscriptionFetchResult
import com.example.core.SubscriptionFetcher
import com.example.core.SubscriptionInputException
import com.example.core.SubscriptionInputFailure
import com.example.core.SubscriptionRefreshSchedule
import com.example.core.SubscriptionUrlPolicy
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SubscriptionEntity
import com.example.data.model.LogCategory
import com.example.data.model.LogLevel
import com.example.data.repository.LuxyVpnRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Finishes network fetches and persistence before reporting any successful import. */
class ProfileImporter internal constructor(
    private val repository: LuxyVpnRepository,
    private val countryDetector: CountryDetector,
    private val fetch: suspend (SubscriptionEntity, String) -> SubscriptionFetchResult
) {
    constructor(repository: LuxyVpnRepository, countryDetector: CountryDetector = CountryDetector()) :
        this(repository, countryDetector, { sub, group ->
            SubscriptionFetcher.fetchSubscription(sub.url, sub.id, group)
        })

    suspend fun importText(rawInput: String, groupName: String = "Imported"): ImportSummary = withContext(Dispatchers.IO) {
        val jobContext = currentCoroutineContext()
        val results = LinkImporter.handleMany(rawInput, groupName, jobContext::ensureActive)
        importEntries(results) { entry ->
            val url = SubscriptionUrlPolicy.normalizeInput(entry.url)
            val existing = repository.findSubscriptionIdByUrl(url)
            if (existing != null) refreshSubscription(existing, groupName = groupName)
            else addSubscription(url, entry.name, groupName, SubscriptionRefreshSchedule.DEFAULT)
        }
    }

    internal suspend fun importQr(
        prepared: PreparedQrImport,
        names: List<String>,
        schedule: SubscriptionRefreshSchedule
    ): ImportSummary = withContext(Dispatchers.IO) {
        var index = 0
        importEntries(prepared.entries) { entry ->
            importSubscriptionUrl(entry.url, names.getOrNull(index++).orEmpty(), schedule = schedule)
        }
    }

    private suspend fun importEntries(
        results: List<LinkImporter.Result>,
        importProvider: suspend (LinkImporter.Result.Subscription) -> ImportSummary
    ): ImportSummary {
        if (results.isEmpty()) return ImportSummary(failures = listOf(Message("Nothing to import")))
        var profiles = 0
        var duplicates = 0
        var invalid = 0
        var subscriptions = 0
        var subscriptionFailure: SubscriptionInputFailure? = null
        val failures = mutableListOf<ImportFailure>()
        val notes = mutableListOf<String>()
        val pendingManualNodes = mutableListOf<ServerProfileEntity>()
        for (result in results) {
            currentCoroutineContext().ensureActive()
            try {
                when (result) {
                    is LinkImporter.Result.Unsupported -> {
                        failures += result.failure
                        subscriptionFailure = subscriptionFailure ?: result.subscriptionFailure
                        invalid++
                    }
                    is LinkImporter.Result.Nodes -> {
                        failures += result.failures
                        invalid += result.failures.size
                        notes += result.notes
                        val accepted = result.nodes.filter(ClientPolicy::isSupported)
                        val rejectedCount = result.nodes.size - accepted.size
                        if (rejectedCount > 0) {
                            failures += Message("Unsupported experimental servers were rejected")
                            invalid += rejectedCount
                        }
                        pendingManualNodes += accepted
                    }
                    is LinkImporter.Result.Subscription -> {
                        // Process one feed at a time; the parser has already bounded the total.
                        val summary = importProvider(result)
                        failures += summary.failures
                        subscriptionFailure = subscriptionFailure ?: summary.subscriptionFailure
                        notes += summary.notes
                        profiles += summary.profiles
                        duplicates += summary.duplicates
                        invalid += summary.invalid
                        subscriptions += summary.subscriptions
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: SubscriptionInputException) {
                failures += Message(failure.reason.message)
                subscriptionFailure = subscriptionFailure ?: failure.reason
                invalid++
            } catch (_: Exception) {
                failures += Message("Imported configuration could not be saved")
            }
        }
        if (pendingManualNodes.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val manualResult = repository.importManualProfiles(pendingManualNodes, countryDetector)
            profiles += manualResult.imported
            duplicates += manualResult.duplicates
            invalid += manualResult.invalid
        }
        return ImportSummary(
            profiles = profiles,
            duplicates = duplicates,
            invalid = invalid,
            subscriptions = subscriptions,
            failures = failures,
            notes = notes.distinct(),
            subscriptionFailure = subscriptionFailure
        )
    }

    suspend fun refreshSubscription(
        id: String,
        automatic: Boolean = false,
        canFetch: () -> Boolean = { true },
        groupName: String = "Imported"
    ): ImportSummary = repository.refreshSubscription(id, automatic) fetching@{ subscription ->
        if (!canFetch()) {
            repository.recordSubscriptionRefreshFailure(subscription)
            repository.logEvent(LogLevel.WARN, LogCategory.SUBSCRIPTION, "Subscription refresh skipped: no validated network")
            return@fetching ImportSummary(failures = listOf(Message("No validated network for subscription refresh")))
        }
        fetchAndReplace(subscription, groupName, isNew = false, useProviderName = false, automatic = automatic)
    } ?: ImportSummary(failures = listOf(Message("Could not update subscription")))

    suspend fun importSubscriptionUrl(
        rawUrl: String,
        customName: String = "",
        groupName: String = "Imported",
        schedule: SubscriptionRefreshSchedule = SubscriptionRefreshSchedule.DEFAULT
    ): ImportSummary = withContext(Dispatchers.IO) {
        try {
            val url = SubscriptionUrlPolicy.normalizeInput(rawUrl)
            if (repository.findSubscriptionIdByUrl(url) != null) {
                return@withContext inputFailure(SubscriptionInputFailure.DUPLICATE_URL)
            }
            addSubscription(url, customName, groupName, schedule)
        } catch (failure: SubscriptionInputException) {
            inputFailure(failure.reason)
        }
    }

    private suspend fun addSubscription(
        url: String, customName: String, groupName: String, schedule: SubscriptionRefreshSchedule
    ): ImportSummary {
        val cleanName = customName.trim()
        val subscription = SubscriptionEntity(
            name = cleanName.ifBlank { "Subscription" },
            url = url,
            autoUpdateHours = schedule.hours
        )
        return fetchAndReplace(subscription, groupName, isNew = true, useProviderName = cleanName.isBlank())
    }

    private fun inputFailure(reason: SubscriptionInputFailure, invalid: Int = 0): ImportSummary =
        ImportSummary(invalid = invalid, failures = listOf(Message(reason.message)), subscriptionFailure = reason)

    private suspend fun fetchAndReplace(
        subscription: SubscriptionEntity,
        groupName: String,
        isNew: Boolean,
        useProviderName: Boolean,
        automatic: Boolean = false
    ): ImportSummary {
        try {
            val fetched = if (automatic) {
                withTimeoutOrNull(6_000L) { fetch(subscription, groupName) } ?: SubscriptionFetchResult(false)
            } else fetch(subscription, groupName)
            val accepted = fetched.report.nodes.filter(ClientPolicy::isSupported)
            val rejectedCount = fetched.report.nodes.size - accepted.size
            val invalidCount = fetched.report.failures.size + rejectedCount
            if (!fetched.success || accepted.isEmpty()) {
                if (!isNew) repository.recordSubscriptionRefreshFailure(subscription)
                repository.logEvent(LogLevel.WARN, LogCategory.SUBSCRIPTION, "Subscription returned no usable servers")
                fetched.inputFailure?.let { return inputFailure(it, invalidCount) }
                val linkFailures: List<ImportFailure> = fetched.report.failures.filterIsInstance<ImportFailure.Link>()
                return ImportSummary(
                    invalid = invalidCount,
                    failures = linkFailures.ifEmpty { listOf(Message("Could not update subscription")) }
                )
            }
            currentCoroutineContext().ensureActive()
            val seenFingerprints = HashSet<String>(accepted.size)
            val deduped = ArrayList<ServerProfileEntity>(accepted.size)
            var duplicateCount = 0
            for (node in accepted) {
                currentCoroutineContext().ensureActive()
                val fp = ConfigFingerprint.compute(node)
                if (seenFingerprints.add(fp)) {
                    deduped += node.copy(canonicalFingerprint = fp)
                } else {
                    duplicateCount++
                }
            }
            val quota = fetched.userInfo
            val persistedCount = repository.importSubscription(
                subscription.copy(
                    name = if (useProviderName) fetched.profileTitle ?: subscription.name else subscription.name,
                    lastUpdatedAt = System.currentTimeMillis(),
                    lastStatus = "Updated",
                    lastError = null,
                    uploadBytes = quota?.uploadBytes,
                    downloadBytes = quota?.downloadBytes,
                    totalBytes = quota?.totalBytes,
                    expireAtEpochSec = quota?.expireAtEpochSec,
                    profileTitle = fetched.profileTitle
                ),
                deduped,
                countryDetector,
                isNew = isNew
            ) ?: return ImportSummary(failures = listOf(Message("Could not update subscription")))
            repository.logEvent(LogLevel.INFO, LogCategory.SUBSCRIPTION,
                if (isNew) "Subscription imported" else "Subscription refreshed")
            return ImportSummary(
                profiles = persistedCount,
                duplicates = duplicateCount,
                invalid = invalidCount,
                subscriptions = 1,
                failures = fetched.report.failures,
                notes = fetched.report.strippedDirectives.map { "Ignored imported directive: $it" }
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SubscriptionInputException) {
            return inputFailure(failure.reason)
        } catch (_: Exception) {
            if (!isNew) repository.recordSubscriptionRefreshFailure(subscription)
            repository.logEvent(LogLevel.WARN, LogCategory.SUBSCRIPTION, "Subscription update failed")
            return ImportSummary(failures = listOf(Message("Could not update subscription")))
        }
    }
}
