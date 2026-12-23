package com.example.data.repository

import androidx.room.withTransaction
import com.example.core.AppLogBuffer
import com.example.core.AutomaticServerSelector.SelectionPlan
import com.example.core.ClientPolicy
import com.example.core.ConfigFingerprint
import com.example.core.ConfigurationHealthTracker
import com.example.core.ConnectionTarget
import com.example.core.ConnectionTargetResolver
import com.example.core.CountryDetector
import com.example.core.LuxyBackupManager
import com.example.core.HealthObservationTime
import com.example.core.ProfileHealthObservation
import com.example.core.ProtocolGuardrails
import com.example.core.ServerCountryResolver
import com.example.core.SmartCleanupAnalyzer
import com.example.core.SubscriptionInputException
import com.example.core.SubscriptionInputFailure
import com.example.core.SubscriptionRefreshScheduler
import com.example.core.SubscriptionUrlPolicy
import com.example.data.import.ImportSummary
import com.example.data.local.DeletedProfileBackupEntity
import com.example.data.local.LuxyVpnDatabase
import com.example.data.local.NetworkStrategyEntity
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SettingsDataStore
import com.example.data.local.StabilityEventEntity
import com.example.data.local.SubscriptionEntity
import com.example.data.model.CountryConfidence
import com.example.data.model.CountrySource
import com.example.data.model.DeletedBackupBatch
import com.example.data.model.ErrorCategory
import com.example.data.model.HealthPolicy
import com.example.data.model.HealthStatus
import com.example.data.model.LogCategory
import com.example.data.model.LogLevel
import com.example.data.model.ServerProfileCodec
import com.example.data.model.SmartCleanupItem
import com.example.data.model.SourceType
import com.example.data.model.StabilitySettings
import com.example.data.model.TrashEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

data class ManualImportResult(
    val imported: Int,
    val duplicates: Int,
    val invalid: Int
)

class LuxyVpnRepository(
    private val db: LuxyVpnDatabase,
    private val dataStore: SettingsDataStore,
    private val applyRestoredLocale: suspend (String) -> Unit = {}
) {
    private val restoreSettingsMutex = Mutex()
    private val logMutex = Mutex()
    @Volatile private var logProfile: () -> ServerProfileEntity? = { null }
    internal val appLogs = AppLogBuffer { logProfile() }
    val profilesFlow: Flow<List<ServerProfileEntity>> = db.serverProfileDao().observeAll()
    val subscriptionsFlow: Flow<List<SubscriptionEntity>> = db.subscriptionDao().observeAll()
    val stabilityEventsFlow: Flow<List<StabilityEventEntity>> = db.stabilityEventDao().observeRecent()
    val networkStrategiesFlow: Flow<List<NetworkStrategyEntity>> = db.networkStrategyDao().observeAll()
    val settingsFlow: Flow<StabilitySettings> = dataStore.settingsFlow
    val deletedBackupsFlow: Flow<List<DeletedBackupBatch>> = db.deletedProfileBackupDao().observeAll()
        .map { rows ->
            rows.groupBy { it.batchId }
                .map { (batchId, items) ->
                    val first = items.first()
                    DeletedBackupBatch(
                        batchId = batchId,
                        deletedAt = first.deletedAt,
                        label = first.label,
                        count = items.size
                    )
                }
                .sortedByDescending { it.deletedAt }
        }

    val trashEntriesFlow: Flow<List<TrashEntry>> = db.deletedProfileBackupDao().observeAll()
        .map { rows -> rows.map { it.toTrashEntry() } }

    suspend fun getSettings(): StabilitySettings = settingsFlow.first()
    internal suspend fun getConnectionSettings(): StabilitySettings {
        reconcilePendingRestore()
        return getSettings()
    }

    internal suspend fun reconcilePendingRestore() = restoreSettingsMutex.withLock {
        BackupRepositoryHelper.reconcilePendingSettings(db, dataStore, applyRestoredLocale)
    }

    /** A tile tap must hand off to Home if restore or settings reconciliation is pending. */
    internal suspend fun <T> withoutPendingRestore(block: suspend () -> T): T? {
        if (!restoreSettingsMutex.tryLock()) return null
        try {
            if (db.pendingRestoreSettingsDao().get() != null) return null
            return block()
        } finally {
            restoreSettingsMutex.unlock()
        }
    }

    internal suspend fun restoreBackup(
        rawBackup: String,
        passphrase: String,
        countryDetector: CountryDetector
    ): Result<BackupRestoreSummary> = withContext(Dispatchers.IO) {
        restoreSettingsMutex.withLock {
            BackupRepositoryHelper.restoreBackup(db, dataStore, rawBackup, passphrase, countryDetector, applyRestoredLocale)
        }
    }
    suspend fun getAllProfiles(): List<ServerProfileEntity> = db.serverProfileDao().getAll()
    internal suspend fun getProfiles(ids: List<String>): List<ServerProfileEntity> =
        ids.distinct().chunked(SQLITE_CHUNK_SIZE).flatMap { db.serverProfileDao().getByIds(it) }
            .sortedWith(compareByDescending<ServerProfileEntity> { it.isPinned }.thenByDescending { it.createdAt })
    suspend fun getAllSubscriptions(): List<SubscriptionEntity> = db.subscriptionDao().getAll()
    suspend fun getSubscription(id: String): SubscriptionEntity? = db.subscriptionDao().getById(id)
    internal suspend fun getSubscriptionAlarmStates(id: String?) = db.subscriptionDao().getAlarmStates(id)

    /** Opens the current Room schema for app/Always-on startup and applies Trash retention. */
    suspend fun ensureMigrated() {
        purgeExpiredTrash()
        db.stabilityEventDao().prune()
    }
    suspend fun updateSettings(transform: (StabilitySettings) -> StabilitySettings) {
        dataStore.updateSettings(transform)
    }

    suspend fun saveProfile(
        profile: ServerProfileEntity, countryDetector: CountryDetector = CountryDetector()
    ): Unit = withContext(Dispatchers.IO) {
        val prepared = prepareProfileForSave(profile, countryDetector)
        db.serverProfileDao().upsert(prepared)
        val settings = getSettings()
        if (settings.activeProfileId == null) {
            updateSettings { it.copy(activeProfileId = prepared.id) }
        }
    }

    suspend fun saveProfiles(
        profiles: List<ServerProfileEntity>, countryDetector: CountryDetector = CountryDetector()
    ): Unit = withContext(Dispatchers.IO) {
        if (profiles.isEmpty()) return@withContext
        val prepared = profiles.map { prepareProfileForSave(it, countryDetector) }
        db.withTransaction {
            prepared.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                db.serverProfileDao().upsertAll(chunk)
            }
        }
        val settings = getSettings()
        if (settings.activeProfileId == null) {
            updateSettings { it.copy(activeProfileId = prepared.first().id) }
        }
    }

    suspend fun importManualProfiles(
        nodes: List<ServerProfileEntity>,
        countryDetector: CountryDetector = CountryDetector()
    ): ManualImportResult {
        if (nodes.isEmpty()) return ManualImportResult(0, 0, 0)
        return withContext(Dispatchers.IO) {
            val existingAll = db.serverProfileDao().getAll()
            val existingIds = existingAll.mapTo(HashSet(existingAll.size)) { it.id }
            val existingManualFingerprints = existingAll.asSequence()
                .filter { SourceType.parse(it.sourceType) == SourceType.MANUAL }
                .mapTo(HashSet()) { it.canonicalFingerprint.ifBlank { ConfigFingerprint.compute(it) } }

            val toInsert = ArrayList<ServerProfileEntity>(nodes.size)
            var duplicates = 0
            var invalid = 0
            for (rawNode in nodes) {
                if (!ClientPolicy.isSupported(rawNode)) {
                    invalid++
                    continue
                }
                val sanitized = ProtocolGuardrails.sanitizeProfileForSave(rawNode)
                val fp = ConfigFingerprint.compute(sanitized)
                if (!existingManualFingerprints.add(fp)) {
                    duplicates++
                    continue
                }
                val candidateId = ConfigFingerprint.stableId(SourceType.MANUAL, null, fp)
                val finalId = if (existingIds.add(candidateId)) candidateId else UUID.randomUUID().toString().also { existingIds.add(it) }
                val detected = countryDetector.detectOffline(
                    sanitized.copy(
                        id = finalId,
                        subscriptionId = null,
                        sourceType = SourceType.MANUAL.name,
                        groupName = sanitized.groupName.ifBlank { "Imported" },
                        canonicalFingerprint = fp,
                        isEnabled = true,
                        healthStatus = HealthStatus.UNTESTED.name
                    )
                )
                toInsert += detected
            }
            if (toInsert.isNotEmpty()) {
                db.withTransaction {
                    toInsert.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                        db.serverProfileDao().upsertAll(chunk)
                    }
                }
                val settings = getSettings()
                if (settings.activeProfileId == null) {
                    updateSettings { it.copy(activeProfileId = toInsert.first().id) }
                }
            }
            ManualImportResult(imported = toInsert.size, duplicates = duplicates, invalid = invalid)
        }
    }

    suspend fun deleteProfile(id: String) {
        db.serverProfileDao().deleteById(id)
        val remaining = db.serverProfileDao().getAll()
        val settings = getSettings()
        if (settings.activeProfileId == id) {
            updateSettings { it.copy(activeProfileId = remaining.firstOrNull()?.id) }
        }
    }

    suspend fun setSubscriptionEnabledForConnection(id: String, enabled: Boolean) {
        db.subscriptionDao().setEnabledForConnection(id, enabled)
    }

    suspend fun setManualConfigsEnabledForConnection(enabled: Boolean) = db.withTransaction {
        updateSettings { it.copy(manualConfigsEnabledForConnection = enabled) }
    }

    suspend fun setProfileEnabled(id: String, enabled: Boolean) {
        db.withTransaction {
            db.serverProfileDao().setEnabledWithTimestamp(
                id = id,
                enabled = enabled,
                disabledAt = if (enabled) null else System.currentTimeMillis()
            )
        }
    }

    suspend fun setProfilesEnabled(ids: List<String>, enabled: Boolean) {
        if (ids.isEmpty()) return
        val disabledAt = if (enabled) null else System.currentTimeMillis()
        db.withTransaction {
            ids.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                db.serverProfileDao().setEnabledByIdsWithTimestamp(chunk, enabled, disabledAt)
            }
        }
    }

    suspend fun deleteProfilesWithBackup(ids: List<String>, label: String): DeletedBackupBatch? {
        if (ids.isEmpty()) return null
        val idSet = ids.toHashSet()
        val now = System.currentTimeMillis()
        val batchId = UUID.randomUUID().toString()
        var createdBatch: DeletedBackupBatch? = null
        val remaining = db.withTransaction {
            val all = db.serverProfileDao().getAll()
            val targets = all.filter { it.id in idSet }
            if (targets.isEmpty()) return@withTransaction all
            val backups = targets.map { profile ->
                DeletedProfileBackupEntity(
                    batchId = batchId,
                    deletedAt = now,
                    label = label,
                    profileId = profile.id,
                    payloadJson = ServerProfileCodec.encode(profile),
                    category = MANUAL_DELETE_CATEGORY,
                    reason = label,
                    expiresAt = now + HealthPolicy.TRASH_RETENTION_MS,
                    sourceType = profile.sourceType,
                    subscriptionId = profile.subscriptionId
                )
            }
            backups.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                db.deletedProfileBackupDao().insertAll(chunk)
            }
            targets.map { it.id }.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                db.serverProfileDao().deleteByIds(chunk)
            }
            val affectedSubscriptionIds = targets.asSequence()
                .filter { SourceType.parse(it.sourceType) == SourceType.SUBSCRIPTION }
                .mapNotNull { it.subscriptionId }
                .toSet()
            syncSubscriptionNodeCounts(affectedSubscriptionIds)
            createdBatch = DeletedBackupBatch(
                batchId = batchId,
                deletedAt = now,
                label = label,
                count = targets.size
            )
            db.serverProfileDao().getAll()
        }
        val settings = getSettings()
        if (settings.activeProfileId != null && remaining.none { it.id == settings.activeProfileId }) {
            updateSettings { it.copy(activeProfileId = remaining.firstOrNull()?.id) }
        }
        return createdBatch
    }

    suspend fun restoreBackupBatch(batchId: String): Int =
        db.withTransaction {
            val rows = db.deletedProfileBackupDao().getByBatchId(batchId)
            restoreTrashRows(rows)
        }

    /**
     * Rebuilds the review against current evidence in the same transaction that moves rows.
     * A callback samples the live node after obtaining the write transaction.
     */
    suspend fun moveProfilesToTrash(
        items: List<SmartCleanupItem>,
        label: String,
        activeNodeId: () -> String? = { null },
        currentNetworkFingerprint: () -> String? = { null }
    ): DeletedBackupBatch? {
        if (items.isEmpty()) return null
        val requested = items.associateBy { it.profile.id }
        return db.withTransaction {
            val profileDao = db.serverProfileDao()
            val all = profileDao.getAll()
            val subscriptions = db.subscriptionDao().getAll()
            val settings = getSettings()
            val active = activeNodeId()
            val now = System.currentTimeMillis()
            val plan = SmartCleanupAnalyzer.analyze(
                allProfiles = all,
                subscriptions = subscriptions,
                activeNodeId = active,
                currentNetworkFingerprint = currentNetworkFingerprint(),
                nowMs = now,
                dismissedKeys = settings.dismissedCleanupKeys,
                selectedProfileId = settings.selectedProfileId,
                lastActiveProfileId = settings.activeProfileId
            )
            val targets = plan.groups.flatMap { it.items }.filter { current ->
                val reviewed = requested[current.profile.id] ?: return@filter false
                SmartCleanupAnalyzer.reviewKey(current) == SmartCleanupAnalyzer.reviewKey(reviewed) &&
                    ConfigFingerprint.compute(current.profile) == ConfigFingerprint.compute(reviewed.profile)
            }
            if (targets.isEmpty()) return@withTransaction null

            val batchId = UUID.randomUUID().toString()
            val rows = targets.map { item ->
                val profile = item.profile
                DeletedProfileBackupEntity(
                    batchId = batchId,
                    deletedAt = now,
                    label = label,
                    profileId = profile.id,
                    payloadJson = ServerProfileCodec.encode(profile),
                    category = item.category.name,
                    reason = item.reason,
                    expiresAt = now + HealthPolicy.TRASH_RETENTION_MS,
                    sourceType = profile.sourceType,
                    subscriptionId = profile.subscriptionId
                )
            }
            val latestSettings = getSettings()
            if (latestSettings.activeProfileId != settings.activeProfileId ||
                latestSettings.selectedProfileId != settings.selectedProfileId ||
                latestSettings.dismissedCleanupKeys != settings.dismissedCleanupKeys ||
                activeNodeId() != active
            ) return@withTransaction null

            rows.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                db.deletedProfileBackupDao().insertAll(chunk)
            }
            rows.map { it.profileId }.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                profileDao.deleteByIds(chunk)
            }
            val affectedSubscriptionIds = rows.asSequence()
                .filter { SourceType.parse(it.sourceType) == SourceType.SUBSCRIPTION }
                .mapNotNull { it.subscriptionId }
                .toSet()
            syncSubscriptionNodeCounts(affectedSubscriptionIds)
            DeletedBackupBatch(
                batchId = batchId,
                deletedAt = now,
                label = label,
                count = rows.size
            )
        }
    }

    /**
     * Restores unexpired Trash rows preserving their original IDs, source ownership, and preferences.
     * A configuration whose fingerprint already exists in the same manual/subscription scope is
     * not inserted twice; its Trash row is still cleared.
     */
    suspend fun restoreTrashEntries(entryIds: List<String>): Int {
        if (entryIds.isEmpty()) return 0
        return db.withTransaction {
            val rows = entryIds.chunked(SQLITE_CHUNK_SIZE)
                .flatMap { chunk -> db.deletedProfileBackupDao().getByIds(chunk) }
            restoreTrashRows(rows)
        }
    }

    suspend fun permanentlyDeleteTrashEntries(entryIds: List<String>): Int {
        if (entryIds.isEmpty()) return 0
        return db.withTransaction {
            val count = entryIds.chunked(SQLITE_CHUNK_SIZE)
                .sumOf { chunk -> db.deletedProfileBackupDao().getByIds(chunk).size }
            if (count == 0) return@withTransaction 0
            entryIds.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                db.deletedProfileBackupDao().deleteByIds(chunk)
            }
            count
        }
    }

    suspend fun purgeExpiredTrash(nowMs: Long = System.currentTimeMillis()): Int =
        db.deletedProfileBackupDao().deleteExpired(nowMs)

    suspend fun removeDuplicateManualProfiles(activeNodeId: String? = null): DeletedBackupBatch? = db.withTransaction {
        val manual = db.serverProfileDao().getBySourceType(SourceType.MANUAL.name)
        if (manual.size <= 1) return@withTransaction null
        val settings = getSettings()
        val protectedIds = ConnectionTargetResolver.protectedIds(activeNodeId, settings.selectedProfileId, settings.activeProfileId)
        val grouped = manual.groupBy { it.canonicalFingerprint.ifBlank { ConfigFingerprint.compute(it) } }
        val duplicateIds = mutableListOf<String>()
        for ((_, group) in grouped) {
            if (group.size <= 1) continue
            val keeper = protectedIds.firstNotNullOfOrNull { id -> group.firstOrNull { it.id == id } }
                ?: group.sortedWith(
                    compareByDescending<ServerProfileEntity> { HealthStatus.parse(it.healthStatus) == HealthStatus.WORKING }
                        .thenByDescending { CountryConfidence.parse(it.countryConfidence) == CountryConfidence.VERIFIED }
                        .thenByDescending { it.isPinned }
                        .thenByDescending { it.isEnabled }
                        .thenBy { it.latencyMs ?: Int.MAX_VALUE }
                        .thenBy { it.createdAt }
                ).first()
            group.filter { it.id != keeper.id && it.id !in protectedIds }.forEach { duplicateIds += it.id }
        }
        deleteProfilesWithBackup(duplicateIds, "Duplicate cleanup")
    }

    suspend fun reclassifyLegacyToManual(ids: List<String>) {
        if (ids.isEmpty()) return
        db.withTransaction {
            ids.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                db.serverProfileDao().updateSourceOwnership(
                    ids = chunk,
                    sourceType = SourceType.MANUAL.name,
                    subscriptionId = null,
                    groupName = "Imported"
                )
            }
        }
    }

    suspend fun setManualCountry(
        id: String,
        countryCode: String?,
        countryDetector: CountryDetector = CountryDetector()
    ) {
        val normalized = ServerCountryResolver.normalizeCode(countryCode)
        db.withTransaction {
            val existing = db.serverProfileDao().getById(id) ?: return@withTransaction
            val updated = if (normalized != null) {
                existing.copy(
                    manualCountryCode = normalized,
                    countryCode = null,
                    countryConfidence = CountryConfidence.ESTIMATED.name,
                    countrySource = CountrySource.MANUAL.name,
                    countryVerifiedAt = null,
                    exitIp = null
                )
            } else {
                countryDetector.detectOffline(
                    existing.copy(
                        manualCountryCode = null,
                        countryCode = null,
                        countryConfidence = CountryConfidence.UNKNOWN.name,
                        countrySource = CountrySource.NONE.name,
                        countryVerifiedAt = null,
                        exitIp = null
                    )
                )
            }
            db.serverProfileDao().upsert(updated)
        }
    }

    private val healthWrites = Mutex()
    private val lastHealthObservation = mutableMapOf<String, HealthObservationTime>()
    private class ObservationNetworkChanged : RuntimeException()

    internal suspend fun recordProfileObservations(
        observations: List<ProfileHealthObservation>,
        currentGeneration: () -> Long
    ): List<ServerProfileEntity> = healthWrites.withLock {
        if (observations.isEmpty()) return@withLock emptyList()
        val caller = currentCoroutineContext()
        // Keep the process-local ordering record consistent even if cancellation arrives as Room
        // commits. The caller is checked inside the transaction so an abandoned batch rolls back.
        withContext(NonCancellable) {
            val committed = try {
                db.withTransaction {
                    val generation = currentGeneration()
                    val dao = db.serverProfileDao()
                    val written = linkedMapOf<String, Pair<HealthObservationTime, ServerProfileEntity>>()
                    for (observation in observations) {
                        caller.ensureActive()
                        val (profile, time, outcome) = observation
                        if (!outcome.recordable || time.networkGeneration != generation) continue
                        val last = written[profile.id]?.first ?: lastHealthObservation[profile.id]
                        if (last != null && time <= last) continue
                        val current = dao.getById(profile.id) ?: continue
                        if (ConfigFingerprint.compute(current) != ConfigFingerprint.compute(profile)) continue
                        val updated = ConfigurationHealthTracker.applyObservation(current, observation)
                        dao.upsert(updated)
                        written[profile.id] = time to updated
                    }
                    caller.ensureActive()
                    if (written.isNotEmpty() && currentGeneration() != generation) throw ObservationNetworkChanged()
                    written
                }
            } catch (_: ObservationNetworkChanged) {
                return@withContext emptyList()
            }
            committed.forEach { (id, result) -> lastHealthObservation[id] = result.first }
            committed.values.map { it.second }
        }
    }

    suspend fun enrichCountriesWithGeoIp(
        ids: List<String>,
        countryDetector: CountryDetector
    ): Int = withContext(Dispatchers.IO) {
        val targets = getProfiles(ids)
        val updates = targets.mapNotNull { original ->
            val detected = countryDetector.detectWithEndpointGeoIp(original)
            if (detected == original) null else original to detected
        }
        if (updates.isEmpty()) return@withContext 0
        db.withTransaction {
            val dao = db.serverProfileDao()
            var count = 0
            for ((original, detected) in updates) {
                // Do not overwrite changes made during the DNS lookup or recreate deleted rows.
                if (dao.getById(original.id) != original) continue
                dao.upsert(detected)
                count++
            }
            count
        }
    }

    private fun prepareProfileForSave(
        profile: ServerProfileEntity,
        countryDetector: CountryDetector
    ): ServerProfileEntity {
        val clean = ProtocolGuardrails.sanitizeProfileForSave(profile)
        val fp = clean.canonicalFingerprint.ifBlank { ConfigFingerprint.compute(clean) }
        val source = if (clean.subscriptionId != null && SourceType.parse(clean.sourceType) == SourceType.MANUAL) {
            SourceType.SUBSCRIPTION.name
        } else {
            clean.sourceType
        }
        val withMeta = clean.copy(canonicalFingerprint = fp, sourceType = source)
        return if (CountryConfidence.parse(withMeta.countryConfidence) == CountryConfidence.UNKNOWN &&
            withMeta.countryCode == null
        ) {
            countryDetector.detectOffline(withMeta)
        } else {
            withMeta
        }
    }

    suspend fun setActiveProfile(id: String?) {
        updateSettings { it.copy(activeProfileId = id) }
    }

    internal suspend fun <T> withResolvedTarget(
        target: ConnectionTarget?,
        networkFingerprint: String,
        previousActiveId: String? = null,
        usePlan: (ConnectionTarget, SelectionPlan) -> T
    ): T = db.withTransaction {
        val settings = getSettings()
        val chosen = target ?: ConnectionTarget.from(settings)
        val (profiles, subscriptions) = readTargetLibrary(chosen)
        val plan = ConnectionTargetResolver.resolve(
            chosen, profiles, subscriptions, settings, networkFingerprint, previousActiveId ?: settings.activeProfileId
        )
        usePlan(chosen, plan)
    }

    /**
     * Keeps eligibility stable against library edits (including cleanup) until the selection takes
     * ownership. Read the manual-source preference in the same DataStore edit that selects.
     */
    internal suspend fun commitTargetSelection(
        target: ConnectionTarget,
        networkFingerprint: String,
        stillCurrent: () -> Boolean,
        shouldCommit: (StabilitySettings, SelectionPlan) -> Boolean,
        onCommitted: () -> Boolean
    ): SelectionPlan? = db.withTransaction {
        val (profiles, subscriptions) = readTargetLibrary(target)
        var plan: SelectionPlan? = null
        var previousTarget: ConnectionTarget? = null
        withContext(NonCancellable) {
            updateSettings { settings ->
                if (!stillCurrent()) return@updateSettings settings
                val latest = ConnectionTargetResolver.resolve(target, profiles, subscriptions, settings, networkFingerprint)
                plan = latest
                if (!shouldCommit(settings, latest)) return@updateSettings settings
                previousTarget = ConnectionTarget.from(settings)
                target.applyTo(settings)
            }
            previousTarget?.let { previous ->
                if (!stillCurrent() || !onCommitted()) {
                    updateSettings { settings ->
                        if (ConnectionTarget.from(settings) == target) previous.applyTo(settings) else settings
                    }
                    plan = null
                }
            }
        }
        plan
    }

    private suspend fun readTargetLibrary(target: ConnectionTarget): Pair<List<ServerProfileEntity>, List<SubscriptionEntity>> {
        if (target !is ConnectionTarget.Exact) return getAllProfiles() to getAllSubscriptions()
        val profile = db.serverProfileDao().getById(target.profileId) ?: return emptyList<ServerProfileEntity>() to emptyList()
        val source = profile.subscriptionId?.let { getSubscription(it) }
        return listOf(profile) to listOfNotNull(source)
    }

    suspend fun setPinned(id: String, pinned: Boolean) {
        db.serverProfileDao().updatePinned(id, pinned)
    }

    suspend fun setPreferred(id: String, preferred: Boolean) {
        setPinned(id, preferred)
    }

    suspend fun updateLatency(id: String, latencyMs: Int?, jitterMs: Int) {
        db.serverProfileDao().updateLatency(id, latencyMs, jitterMs, System.currentTimeMillis())
    }

    suspend fun saveSubscription(sub: SubscriptionEntity) {
        db.withTransaction {
            val current = getSubscription(sub.id)
            val sameProvider = current?.takeIf { it.url == sub.url && it.createdAt == sub.createdAt }
            db.subscriptionDao().upsert(sub.copy(
                refreshRequestToken = sameProvider?.refreshRequestToken,
                refreshRevision = sameProvider?.refreshRevision ?: (current?.refreshRevision ?: -1L) + 1L
            ))
        }
    }

    private class RefreshFlight(
        val claim: SubscriptionEntity,
        val result: Deferred<ImportSummary>,
        var waiters: Int = 1
    ) {
        fun matches(current: SubscriptionEntity): Boolean =
            claim.refreshRevision == current.refreshRevision && claim.createdAt == current.createdAt &&
                claim.url == current.url &&
                (current.refreshRequestToken == null || claim.refreshRequestToken == current.refreshRequestToken)
    }

    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshClaims = Mutex()
    private val inFlightRefreshes = HashMap<String, RefreshFlight>()

    /** A caller joins only the current claim. The last departing caller cancels an unneeded fetch. */
    internal suspend fun refreshSubscription(
        id: String,
        automatic: Boolean,
        fetch: suspend (SubscriptionEntity) -> ImportSummary
    ): ImportSummary? {
        val flight = refreshClaims.withLock {
            val stored = getSubscription(id) ?: return null
            synchronized(inFlightRefreshes) {
                val running = inFlightRefreshes[id]
                if (running != null && running.matches(stored) && !running.result.isCompleted) {
                    running.waiters++
                    return@withLock running
                }
            }
            val claim = claimSubscriptionRefresh(id, automatic) ?: return null
            val work = refreshScope.async(start = CoroutineStart.LAZY) { fetch(claim) }
            RefreshFlight(claim, work).also {
                synchronized(inFlightRefreshes) { inFlightRefreshes[id] = it }
            }
        }
        return try {
            flight.result.await()
        } finally {
            synchronized(inFlightRefreshes) {
                if (--flight.waiters == 0) {
                    if (inFlightRefreshes[id] === flight) inFlightRefreshes.remove(id)
                    flight.result.cancel()
                }
            }
        }
    }

    internal suspend fun claimSubscriptionRefresh(id: String, automatic: Boolean = false): SubscriptionEntity? =
        db.withTransaction {
            val subscription = getSubscription(id) ?: return@withTransaction null
            if (automatic) {
                val dueAt = SubscriptionRefreshScheduler.nextDueAt(subscription) ?: return@withTransaction null
                if (dueAt > System.currentTimeMillis()) return@withTransaction null
            }
            claimSubscriptionRefresh(subscription)
        }

    private suspend fun claimSubscriptionRefresh(subscription: SubscriptionEntity): SubscriptionEntity {
        val token = UUID.randomUUID().toString()
        db.subscriptionDao().claimRefresh(subscription.id, token)
        return subscription.copy(refreshRequestToken = token)
    }

    /** Keep identity and working nodes; a different provider must not inherit old metadata. */
    suspend fun editSubscription(id: String, name: String, url: String, autoUpdateHours: Int? = null) {
        val normalized = SubscriptionUrlPolicy.normalizeInput(url)
        require(name.isNotBlank()) { "Invalid subscription details" }
        db.withTransaction {
            val subscriptions = db.subscriptionDao().getAll()
            val existing = subscriptions.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Subscription not found")
            if (subscriptions.any { it.id != id && normalizeSubscriptionUrl(it.url) == normalized }) {
                throw SubscriptionInputException(SubscriptionInputFailure.DUPLICATE_URL)
            }
            val edited = existing.copy(name = name.trim(), autoUpdateHours = autoUpdateHours ?: existing.autoUpdateHours)
            val updated = if (existing.url == normalized) {
                edited
            } else {
                edited.copy(url = normalized, lastUpdatedAt = null,
                    lastStatus = "Idle", lastError = null, uploadBytes = null, downloadBytes = null,
                    totalBytes = null, expireAtEpochSec = null, profileTitle = null,
                    lastRefreshFailedAt = null, refreshFailureCount = 0, refreshRequestToken = null,
                    refreshRevision = existing.refreshRevision + 1)
            }
            if (updated != existing) db.subscriptionDao().upsert(updated)
        }
    }

    suspend fun deleteSubscriptionAndNodes(subId: String) {
        val settings = getSettings()
        refreshClaims.withLock {
            db.withTransaction {
                db.serverProfileDao().deleteBySubscriptionId(subId)
                db.subscriptionDao().deleteById(subId)
            }
            synchronized(inFlightRefreshes) { inFlightRefreshes.remove(subId) }
        }
        if (settings.activeProfileId != null) reconcileActiveProfile(settings, preferredId = null)
    }

    internal suspend fun recordSubscriptionRefreshFailure(subscription: SubscriptionEntity) {
        val token = subscription.refreshRequestToken ?: return
        db.subscriptionDao().recordRefreshFailure(
            id = subscription.id,
            url = subscription.url,
            token = token,
            failedAt = System.currentTimeMillis(),
            error = "Could not update subscription"
        )
    }

    /** A fetched replacement with a superseded claim (or conflicting creation) returns null. */
    suspend fun importSubscription(
        subscription: SubscriptionEntity,
        nodes: List<ServerProfileEntity>,
        countryDetector: CountryDetector = CountryDetector(),
        isNew: Boolean = false
    ): Int? {
        require(nodes.isNotEmpty() && nodes.all {
            it.subscriptionId == subscription.id && ClientPolicy.isSupported(it)
        }) { "Subscription has no valid stable Xray replacement" }
        val settings = getSettings()
        val (firstMergedId, mergedNodeCount) = db.withTransaction {
            val subscriptionDao = db.subscriptionDao()
            val storedSubscription = subscriptionDao.getById(subscription.id)
            val current = if (isNew) {
                val normalizedUrl = normalizeSubscriptionUrl(subscription.url)
                if (normalizedUrl != null && findSubscriptionIdByUrl(normalizedUrl) != null) {
                    throw SubscriptionInputException(SubscriptionInputFailure.DUPLICATE_URL)
                }
                if (storedSubscription != null) return@withTransaction null
                subscription
            } else {
                if (storedSubscription == null || storedSubscription.url != subscription.url ||
                    subscription.refreshRequestToken == null ||
                    storedSubscription.refreshRequestToken != subscription.refreshRequestToken
                ) {
                    return@withTransaction null
                }
                storedSubscription
            }
            val pendingPreferences = LuxyBackupManager
                .decodePendingNodePreferences(current)
                .associateByTo(HashMap()) { it.canonicalFingerprint }
            val existing = db.serverProfileDao().getBySubscriptionId(subscription.id)
            // Older unsupported profiles remain stored, but are never eligible to connect.
            val preserved = existing.filter { !ClientPolicy.isSupported(it) }
            val preservedIds = preserved.mapTo(HashSet()) { it.id }
            val existingByFp = existing
                .filter(ClientPolicy::isSupported)
                .associateBy { it.canonicalFingerprint.ifBlank { ConfigFingerprint.compute(it) } }

            // Suppress nodes only while their backup remains in Trash. Permanently deleting a
            // Trash row allows a later subscription refresh to import that node again.
            val trashedFingerprints = db.deletedProfileBackupDao()
                .getBySubscriptionId(subscription.id)
                .mapNotNull { row -> ServerProfileCodec.decode(row.payloadJson) }
                .mapTo(HashSet()) { profile ->
                    profile.canonicalFingerprint.ifBlank { ConfigFingerprint.compute(profile) }
                }
            val seenFp = HashSet<String>(nodes.size)
            val mergedNodes = ArrayList<ServerProfileEntity>(nodes.size)
            for (rawNode in nodes) {
                val clean = ProtocolGuardrails.sanitizeProfileForSave(rawNode)
                val fp = clean.canonicalFingerprint.ifBlank { ConfigFingerprint.compute(clean) }
                if (!seenFp.add(fp) || fp in trashedFingerprints) continue
                val prev = existingByFp[fp]
                val merged = if (prev != null) {
                    val base = clean.copy(
                        id = prev.id,
                        sourceType = SourceType.SUBSCRIPTION.name,
                        canonicalFingerprint = fp,
                        isEnabled = prev.isEnabled,
                        isPinned = prev.isPinned,
                        disabledAt = prev.disabledAt,
                        createdAt = prev.createdAt,
                        latencyMs = prev.latencyMs,
                        lastJitterMs = prev.lastJitterMs,
                        lastTestedAt = prev.lastTestedAt,
                        healthStatus = prev.healthStatus,
                        lastSuccessAt = prev.lastSuccessAt,
                        lastAttemptAt = prev.lastAttemptAt,
                        consecutiveFailures = prev.consecutiveFailures,
                        lastErrorCategory = prev.lastErrorCategory,
                        lastErrorMessage = prev.lastErrorMessage,
                        lastNetworkFingerprint = prev.lastNetworkFingerprint,
                        lastMeasurementType = prev.lastMeasurementType,
                        cooldownUntilMs = prev.cooldownUntilMs,
                        manualCountryCode = prev.manualCountryCode,
                        countryCode = if (CountryConfidence.parse(prev.countryConfidence) == CountryConfidence.VERIFIED) prev.countryCode else null,
                        countryConfidence = if (CountryConfidence.parse(prev.countryConfidence) == CountryConfidence.VERIFIED) prev.countryConfidence else CountryConfidence.UNKNOWN.name,
                        countrySource = if (CountryConfidence.parse(prev.countryConfidence) == CountryConfidence.VERIFIED) prev.countrySource else CountrySource.NONE.name,
                        countryVerifiedAt = if (CountryConfidence.parse(prev.countryConfidence) == CountryConfidence.VERIFIED) prev.countryVerifiedAt else null,
                        exitIp = if (CountryConfidence.parse(prev.countryConfidence) == CountryConfidence.VERIFIED) prev.exitIp else null
                    )
                    if (CountryConfidence.parse(base.countryConfidence) == CountryConfidence.VERIFIED) base
                    else countryDetector.detectOffline(base)
                } else {
                    val candidateId = ConfigFingerprint.stableId(SourceType.SUBSCRIPTION, subscription.id, fp)
                    val finalId = if (candidateId !in preservedIds) candidateId else UUID.randomUUID().toString()
                    countryDetector.detectOffline(
                        clean.copy(
                            id = finalId,
                            sourceType = SourceType.SUBSCRIPTION.name,
                            canonicalFingerprint = fp
                        )
                    )
                }
                val restored = pendingPreferences.remove(fp)
                mergedNodes += if (restored == null) merged else merged.copy(
                    isEnabled = restored.isEnabled,
                    isPinned = restored.isPinned,
                    manualCountryCode = restored.manualCountryCode,
                    disabledAt = if (restored.isEnabled) null else merged.disabledAt ?: System.currentTimeMillis()
                )
            }

            val dao = db.serverProfileDao()
            val mergedIds = mergedNodes.mapTo(HashSet(mergedNodes.size)) { it.id }
            val removedIds = existing.filter { it.id !in mergedIds && it.id !in preservedIds }.map { it.id }
            removedIds.chunked(SQLITE_CHUNK_SIZE).forEach { dao.deleteByIds(it) }
            val existingById = existing.associateBy { it.id }
            mergedNodes.filter { existingById[it.id] != it }.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                dao.upsertAll(chunk)
            }
            subscriptionDao.upsert(
                current.copy(
                    nodeCount = mergedNodes.size + preserved.count { it.sourceType == SourceType.SUBSCRIPTION.name },
                    lastUpdatedAt = subscription.lastUpdatedAt,
                    lastStatus = subscription.lastStatus,
                    lastError = subscription.lastError,
                    uploadBytes = subscription.uploadBytes,
                    downloadBytes = subscription.downloadBytes,
                    totalBytes = subscription.totalBytes,
                    expireAtEpochSec = subscription.expireAtEpochSec,
                    profileTitle = subscription.profileTitle,
                    pendingNodePreferences = LuxyBackupManager.encodePendingNodePreferences(pendingPreferences.values),
                    lastRefreshFailedAt = null,
                    refreshFailureCount = 0,
                    refreshRequestToken = null
                )
            )
            mergedNodes.firstOrNull()?.id to mergedNodes.size
        } ?: return null
        reconcileActiveProfile(settings, firstMergedId)
        return mergedNodeCount
    }

    private suspend fun reconcileActiveProfile(expected: StabilitySettings, preferredId: String?) {
        db.withTransaction {
            val dao = db.serverProfileDao()
            if (expected.activeProfileId?.let { dao.exists(it) } == true) return@withTransaction
            val replacement = preferredId?.takeIf { dao.exists(it) } ?: dao.firstId()
            if (expected.activeProfileId != replacement) {
                dataStore.replaceActiveProfileIfUnchanged(expected, replacement)
            }
        }
    }

    private fun normalizeSubscriptionUrl(url: String): String? =
        url.toHttpUrlOrNull()?.newBuilder()?.fragment(null)?.build()?.toString()

    internal suspend fun findSubscriptionIdByUrl(normalizedUrl: String): String? =
        db.subscriptionDao().getUrls().firstOrNull { normalizeSubscriptionUrl(it.url) == normalizedUrl }?.id

    internal fun useActiveLogProfile(profile: () -> ServerProfileEntity?) {
        logProfile = profile
    }

    internal suspend fun logEvent(
        level: LogLevel,
        category: LogCategory,
        message: String,
        latencyMs: Int? = null
    ) = logMutex.withLock {
        val entry = appLogs.record(level, category, message)
        try {
            db.withTransaction {
                val dao = db.stabilityEventDao()
                dao.insert(StabilityEventEntity(
                    timestamp = entry.timestampMs, level = entry.level.name, category = entry.category.name,
                    message = entry.message, latencyMs = latencyMs
                ))
                dao.prune()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The console remains usable even if disk logging fails.
        }
    }

    internal suspend fun clearEvents() = logMutex.withLock {
        withContext(NonCancellable) {
            db.stabilityEventDao().clearAll()
            appLogs.clear()
        }
    }

    suspend fun getStrategy(fingerprint: String): NetworkStrategyEntity? =
        db.networkStrategyDao().getByFingerprint(fingerprint)

    suspend fun upsertStrategy(strategy: NetworkStrategyEntity) {
        db.networkStrategyDao().upsert(strategy)
    }

    private suspend fun restoreTrashRows(rows: List<DeletedProfileBackupEntity>): Int {
        if (rows.isEmpty()) return 0
        val now = System.currentTimeMillis()
        val decodedRows = rows.mapNotNull { row ->
            if (row.expiresAt <= now) return@mapNotNull null
            ServerProfileCodec.decode(row.payloadJson)?.let { row to it }
        }
        if (decodedRows.isEmpty()) return 0

        val profilesById = db.serverProfileDao().getAll().associateByTo(HashMap()) { it.id }
        val existingIds = profilesById.keys.toMutableSet()
        val existingKeys = profilesById.values.mapTo(HashSet()) { it.scopeFingerprintKey() }
        val subscriptionIds = db.subscriptionDao().getAll().mapTo(HashSet()) { it.id }
        val toInsert = ArrayList<ServerProfileEntity>(decodedRows.size)
        val handledTrashIds = ArrayList<String>(decodedRows.size)
        val affectedSubscriptionIds = HashSet<String>()

        for ((row, decoded) in decodedRows) {
            var profile = decoded
            if (SourceType.parse(profile.sourceType) == SourceType.SUBSCRIPTION &&
                (profile.subscriptionId == null || profile.subscriptionId !in subscriptionIds)
            ) {
                profile = profile.copy(
                    sourceType = SourceType.MANUAL.name,
                    subscriptionId = null,
                    groupName = "Restored"
                )
            }

            val existingWithId = profilesById[profile.id]
            if (existingWithId != null) {
                if (ConfigFingerprint.compute(existingWithId) == ConfigFingerprint.compute(profile)) {
                    handledTrashIds += row.id
                    continue
                }
                var freshId: String
                do {
                    freshId = UUID.randomUUID().toString()
                } while (freshId in existingIds)
                profile = profile.copy(id = freshId)
            }

            val key = profile.scopeFingerprintKey()
            handledTrashIds += row.id
            if (key in existingKeys) continue

            toInsert += profile
            existingIds += profile.id
            profilesById[profile.id] = profile
            existingKeys += key
            if (SourceType.parse(profile.sourceType) == SourceType.SUBSCRIPTION) {
                profile.subscriptionId?.let { affectedSubscriptionIds += it }
            }
        }

        if (toInsert.isNotEmpty()) {
            toInsert.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
                db.serverProfileDao().upsertAll(chunk)
            }
        }
        syncSubscriptionNodeCounts(affectedSubscriptionIds)
        handledTrashIds.chunked(SQLITE_CHUNK_SIZE).forEach { chunk ->
            db.deletedProfileBackupDao().deleteByIds(chunk)
        }
        return toInsert.size
    }

    private suspend fun syncSubscriptionNodeCounts(subscriptionIds: Set<String>) {
        for (subscriptionId in subscriptionIds) {
            val count = db.serverProfileDao().countBySubscriptionId(subscriptionId)
            db.subscriptionDao().updateNodeCount(subscriptionId, count)
        }
    }

    private fun DeletedProfileBackupEntity.toTrashEntry(): TrashEntry {
        val profile = ServerProfileCodec.decode(payloadJson)
        return TrashEntry(
            id = id,
            batchId = batchId,
            deletedAt = deletedAt,
            expiresAt = expiresAt,
            label = label,
            category = category,
            reason = reason,
            profileId = profileId,
            profileName = profile?.name.orEmpty(),
            sourceType = sourceType,
            subscriptionId = subscriptionId,
            profile = profile
        )
    }

    /**
     * Identity used to reject duplicate restores: fingerprint within the same ownership scope.
     * Legacy rows have no reliable scope, so their own ID is used to keep the restore lossless.
     */
    private fun ServerProfileEntity.scopeFingerprintKey(): String {
        val scope = when (SourceType.parse(sourceType)) {
            SourceType.SUBSCRIPTION -> subscriptionId?.let { "sub:$it" } ?: "sub-unowned:$id"
            SourceType.MANUAL -> "manual"
            SourceType.LEGACY_UNCLASSIFIED -> "legacy:$id"
        }
        return "$scope:${ConfigFingerprint.compute(this)}"
    }

    companion object {
        private const val SQLITE_CHUNK_SIZE = 450
        private const val MANUAL_DELETE_CATEGORY = "MANUAL_DELETE"
    }
}
