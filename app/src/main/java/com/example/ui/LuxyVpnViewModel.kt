package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.LuxyVpnApplication
import com.example.BuildConfig
import com.example.core.AutomaticServerSelector
import com.example.core.BackupExport
import com.example.core.ClientPolicy
import com.example.core.ConfigFingerprint
import com.example.core.ConnectionTarget
import com.example.core.ConnectionTargetResolver
import com.example.core.DiagnosticResult
import com.example.core.DirectRoutingMode
import com.example.core.EncryptedConfigVault
import com.example.core.failureMessage
import com.example.core.ImportInput
import com.example.core.ImportTooLargeException
import com.example.core.NetworkFingerprintProvider
import com.example.core.ProbeBatchPolicy
import com.example.core.ProfileHealthObservation
import com.example.core.QrPayloadRejected
import com.example.core.ServerCountryResolver
import com.example.core.SubscriptionInputException
import com.example.core.SubscriptionRefreshSchedule
import com.example.core.SubscriptionRefreshScheduler
import com.example.core.ServerProbe
import com.example.core.SmartCleanupAnalyzer
import com.example.core.userInfo
import com.example.data.import.ImportSummary
import com.example.data.import.PreparedQrImport
import com.example.data.import.QrImportResult
import com.example.data.import.QrProviderConsent
import com.example.data.local.ServerProfileEntity
import com.example.data.local.SettingsUnavailableException
import com.example.data.local.SubscriptionEntity
import com.example.data.model.ConnectionSourceSummary
import com.example.data.model.ConnectionState
import com.example.data.model.DeletedBackupBatch
import com.example.data.model.EffectiveHealthState
import com.example.data.model.HealthPolicy
import com.example.data.model.ManualConfigCounts
import com.example.data.model.SourceType
import com.example.data.model.StabilitySettings
import com.example.data.model.TunnelTelemetry
import com.example.data.model.MeasurementType
import com.example.data.model.SmartCleanupItem
import com.example.data.model.SmartCleanupPlan
import com.example.data.model.TrashEntry
import com.example.data.repository.BackupRepositoryHelper
import com.example.data.repository.BackupRestoreSummary
import com.example.data.repository.RestoreReconciliationException
import com.example.vpn.TunnelManager
import com.example.vpn.TargetChange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

class LuxyVpnViewModel internal constructor(
    application: Application,
    private val customProbe: ServerProbe? = null
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, null)

    private val app = application as LuxyVpnApplication
    private val repository = app.repository
    private val tunnelManager = app.tunnelManager
    private val countryDetector = app.countryDetector
    private val serverProbe: ServerProbe get() = customProbe ?: app.serverProbe
    private val importer = app.subscriptionImporter
    private val operation = Mutex()
    private var selectionJob: Job? = null
    private var retestJob: Job? = null
    private var lastTrashPurgeAtElapsedMs = Long.MIN_VALUE
    private val _uiNotice = MutableStateFlow<String?>(null)
    val uiNotice: StateFlow<String?> = _uiNotice.asStateFlow()

    val settings: StateFlow<StabilitySettings> = repository.settingsFlow
        .map(ClientPolicy::settings)
        .catch { showNotice("Could not read settings") }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ClientPolicy.settings(StabilitySettings()))

    val allProfiles: StateFlow<List<ServerProfileEntity>> = repository.profilesFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val profiles: StateFlow<List<ServerProfileEntity>> = allProfiles
        .map { list -> list.filter(ClientPolicy::isSupported) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val subscriptions: StateFlow<List<SubscriptionEntity>> = repository.subscriptionsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val telemetry: StateFlow<TunnelTelemetry> = tunnelManager.telemetry
    internal val diagnostics by lazy {
        DiagnosticsSession(viewModelScope) { mode ->
            val profile = telemetry.value.activeNode
            val result = app.networkDiagnostics.run(mode)
            if (result is DiagnosticResult.Measured && result.exit != null) {
                result.copy(exit = result.exit.copy(
                    exitIp = result.exit.exitIp?.let { EncryptedConfigVault.sanitizeLogText(it, profile) }
                ))
            } else result
        }
    }
    internal val logConsole = repository.appLogs
    internal suspend fun clearLogConsole(): Boolean = try {
        repository.clearEvents()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    internal val networkFingerprint = tunnelManager.networkRoutes
        .map { it.snapshot.fingerprint }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), tunnelManager.networkRoutes.value.snapshot.fingerprint)
    val homeTelemetry: StateFlow<TunnelTelemetry> = telemetry
        .map { it.toHomeSnapshot() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, telemetry.value.toHomeSnapshot())

    internal val trafficRulesPendingReconnect: StateFlow<Boolean> = combine(
        settings,
        homeTelemetry.map { it.trafficPolicy }.distinctUntilChanged()
    ) { saved, active -> active?.matches(saved) == false }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val smartCleanupPlan: StateFlow<SmartCleanupPlan> = combine(
        allProfiles,
        subscriptions,
        telemetry.map { it.activeNode?.id }.distinctUntilChanged(),
        settings.distinctUntilChanged { old, new ->
            old.activeProfileId == new.activeProfileId && old.selectedProfileId == new.selectedProfileId &&
                old.dismissedCleanupKeys == new.dismissedCleanupKeys
        },
        networkFingerprint
    ) { all, subs, activeNodeId, current, fingerprint ->
        SmartCleanupAnalyzer.analyze(
            allProfiles = all,
            subscriptions = subs,
            activeNodeId = activeNodeId,
            currentNetworkFingerprint = fingerprint,
            dismissedKeys = current.dismissedCleanupKeys,
            selectedProfileId = current.selectedProfileId,
            lastActiveProfileId = current.activeProfileId
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, SmartCleanupPlan(emptyList(), 0))

    val trashEntries: StateFlow<List<TrashEntry>> = repository.trashEntriesFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val eligibleProfiles: StateFlow<List<ServerProfileEntity>> = combine(
        allProfiles,
        subscriptions,
        settings
    ) { all, subs, currentSettings ->
        AutomaticServerSelector.eligibleProfiles(
            allProfiles = all,
            subscriptions = subs,
            manualConfigsEnabled = currentSettings.manualConfigsEnabledForConnection,
            currentNetworkFingerprint = NetworkFingerprintProvider.current(app)
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val connectionSources: StateFlow<List<ConnectionSourceSummary>> = combine(
        allProfiles,
        subscriptions,
        settings,
        telemetry.map { if (it.connectionState == ConnectionState.CONNECTED) it.activeNode else null }
            .distinctUntilChanged()
    ) { all, subs, currentSettings, activeNode ->
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val networkFingerprint = NetworkFingerprintProvider.current(app)

        val countsBySubscription = HashMap<String, SourceCounts>()
        val manual = SourceCounts()
        for (profile in all) {
            val counts = when (SourceType.parse(profile.sourceType)) {
                SourceType.SUBSCRIPTION -> profile.subscriptionId?.let {
                    countsBySubscription.getOrPut(it) { SourceCounts() }
                } ?: continue
                SourceType.MANUAL -> manual
                else -> continue
            }
            counts.total++
            if (profile.isEnabled &&
                HealthPolicy.effectiveHealthState(profile, nowMs, networkFingerprint) != EffectiveHealthState.INVALID
            ) counts.eligible++
        }

        val subSummaries = subs.map { sub ->
            val counts = countsBySubscription[sub.id]
            val quota = sub.userInfo
            val failed = !sub.lastError.isNullOrBlank() || sub.lastStatus.equals("Failed", ignoreCase = true)
            val connectedHere = activeNode != null &&
                SourceType.parse(activeNode.sourceType) == SourceType.SUBSCRIPTION &&
                activeNode.subscriptionId == sub.id
            ConnectionSourceSummary(
                id = sub.id,
                isManual = false,
                name = sub.name,
                totalCount = counts?.total ?: if (sub.lastUpdatedAt == null) sub.nodeCount else 0,
                eligibleCount = counts?.eligible ?: 0,
                isEnabledForConnection = sub.isEnabledForConnection,
                isConnected = connectedHere,
                hasError = failed || quota.isExpired(nowSec) || quota.isExhausted,
                subscription = sub
            )
        }

        val manualConnected = activeNode != null &&
            SourceType.parse(activeNode.sourceType) == SourceType.MANUAL
        val manualSummary = ConnectionSourceSummary(
            id = MANUAL_SOURCE_ID,
            isManual = true,
            name = "Manual Configurations",
            totalCount = manual.total,
            eligibleCount = manual.eligible,
            isEnabledForConnection = currentSettings.manualConfigsEnabledForConnection,
            isConnected = manualConnected,
            hasError = false,
            subscription = null
        )

        if (manual.total > 0) subSummaries + manualSummary else subSummaries
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private class SourceCounts(var total: Int = 0, var eligible: Int = 0)

    val manualProfiles: StateFlow<List<ServerProfileEntity>> = allProfiles
        .map { list ->
            list.filter {
                val src = SourceType.parse(it.sourceType)
                src == SourceType.MANUAL || src == SourceType.LEGACY_UNCLASSIFIED
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val manualCounts: StateFlow<ManualConfigCounts> = combine(
        manualProfiles, smartCleanupPlan, networkFingerprint
    ) { list, cleanupPlan, netFp ->
            val nowMs = System.currentTimeMillis()
            var working = 0
            var failed = 0
            var untested = 0
            var disabled = 0
            var invalid = 0
            var unclassified = 0
            val seenFp = HashSet<String>(list.size)
            var duplicates = 0
            for (p in list) {
                val src = SourceType.parse(p.sourceType)
                if (src == SourceType.LEGACY_UNCLASSIFIED) {
                    unclassified++
                } else {
                    val fp = p.canonicalFingerprint.ifBlank { ConfigFingerprint.compute(p) }
                    if (!seenFp.add(fp)) duplicates++
                }
                when (HealthPolicy.effectiveHealthState(p, nowMs, netFp)) {
                    EffectiveHealthState.WORKING -> working++
                    EffectiveHealthState.FAILED -> failed++
                    EffectiveHealthState.UNTESTED -> untested++
                    EffectiveHealthState.DISABLED -> disabled++
                    EffectiveHealthState.INVALID -> invalid++
                }
            }
            ManualConfigCounts(
                total = list.size,
                working = working,
                failed = failed,
                untested = untested,
                disabled = disabled,
                preferred = list.count { it.isPinned },
                invalid = invalid,
                unclassified = unclassified,
                duplicateCount = duplicates,
                cleanupSuggestionCount = cleanupPlan.groups.sumOf { group ->
                    group.items.count { item ->
                        val sourceType = SourceType.parse(item.profile.sourceType)
                        sourceType == SourceType.MANUAL || sourceType == SourceType.LEGACY_UNCLASSIFIED
                    }
                }
            )
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ManualConfigCounts())

    val deletedBackups: StateFlow<List<DeletedBackupBatch>> = repository.deletedBackupsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _isImporting = MutableStateFlow(false)
    val isImporting: StateFlow<Boolean> = _isImporting.asStateFlow()
    private val _isSelectingFastestServer = MutableStateFlow(false)
    val isSelectingFastestServer: StateFlow<Boolean> = _isSelectingFastestServer.asStateFlow()
    private val _isRetesting = MutableStateFlow(false)
    val isRetesting: StateFlow<Boolean> = _isRetesting.asStateFlow()
    private val _retestProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val retestProgress: StateFlow<Pair<Int, Int>?> = _retestProgress.asStateFlow()
    private val _sourceChangePendingReconnect = MutableStateFlow(false)
    val sourceChangePendingReconnect: StateFlow<Boolean> = _sourceChangePendingReconnect.asStateFlow()
    private val _lastDeletedBatch = MutableStateFlow<DeletedBackupBatch?>(null)
    val lastDeletedBatch: StateFlow<DeletedBackupBatch?> = _lastDeletedBatch.asStateFlow()
    private val _detailsExpanded = MutableStateFlow(false)
    val detailsExpanded: StateFlow<Boolean> = _detailsExpanded.asStateFlow()
    internal val appLanguage: StateFlow<String> = app.appLanguage

    // Survives rotation while the picker is open, but never enters Android saved state.
    internal var pendingExportPassphrase: String? = null

    init {
        purgeExpiredTrashIfNeeded()
        viewModelScope.launch {
            telemetry.map { it.connectionState }.distinctUntilChanged().collect { state ->
                if (state == ConnectionState.DISCONNECTED || state == ConnectionState.ERROR) {
                    _sourceChangePendingReconnect.value = false
                    _detailsExpanded.value = false
                    tunnelManager.setDetailsExpanded(false)
                }
            }
        }
    }

    fun clearUiNotice() { _uiNotice.value = null }
    fun clearLastDeletedBatch() { _lastDeletedBatch.value = null }
    fun showNotice(message: String) { _uiNotice.value = message }
    fun purgeExpiredTrashIfNeeded() {
        val nowElapsedMs = SystemClock.elapsedRealtime()
        if (lastTrashPurgeAtElapsedMs != Long.MIN_VALUE &&
            nowElapsedMs - lastTrashPurgeAtElapsedMs < TRASH_PURGE_INTERVAL_MS
        ) return
        lastTrashPurgeAtElapsedMs = nowElapsedMs
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repository.purgeExpiredTrash() }
        }
    }
    fun prepareVpnIntent(): Intent? = tunnelManager.prepareVpnIntent()
    fun toggleDetailsExpanded() = setDetailsExpanded(!_detailsExpanded.value)
    fun setDetailsExpanded(expanded: Boolean) {
        _detailsExpanded.value = expanded
        tunnelManager.setDetailsExpanded(expanded)
    }
    fun setAppForegrounded(foregrounded: Boolean) = tunnelManager.setAppForegrounded(foregrounded)
    fun retryVerification() = tunnelManager.retryVerification()

    internal fun targetPreflightFailure(): String? {
        val current = settings.value
        return when (val target = ConnectionTarget.from(current)) {
            ConnectionTarget.Automatic -> null
            is ConnectionTarget.Country -> if (eligibleProfiles.value.any { ServerCountryResolver.matches(it, target.code) }) {
                null
            } else AutomaticServerSelector.SelectionPlan.NoServersForCountry(target.code).failureMessage
            is ConnectionTarget.Exact -> ConnectionTargetResolver.exactUnavailableReason(
                allProfiles.value.firstOrNull { it.id == target.profileId }, subscriptions.value,
                current.manualConfigsEnabledForConnection
            )?.let { ConnectionTargetResolver.EXACT_UNAVAILABLE }
        }
    }

    internal data class PendingTargetSwitch(val target: ConnectionTarget, val requestId: Long)

    private val _pendingTargetSwitch = MutableStateFlow<PendingTargetSwitch?>(null)
    internal val pendingTargetSwitch = _pendingTargetSwitch.asStateFlow()

    internal fun requestTarget(target: ConnectionTarget): Job {
        dismissTargetSwitch()
        return changeTarget(target)
    }

    internal fun dismissTargetSwitch() { _pendingTargetSwitch.value = null }

    internal fun confirmTargetSwitch(): Job? {
        val pending = _pendingTargetSwitch.getAndUpdate { null } ?: return null
        return changeTarget(pending.target, pending.requestId)
    }

    private fun changeTarget(target: ConnectionTarget, confirmedRequest: Long? = null): Job = viewModelScope.launch {
        operation.withLock {
            val request = confirmedRequest ?: tunnelManager.currentRequestId()
            try {
                when (val change = tunnelManager.changeTarget(target, request, reconnectConfirmed = confirmedRequest != null)) {
                    TargetChange.Applied -> _sourceChangePendingReconnect.value = false
                    TargetChange.ConfirmReconnect -> _pendingTargetSwitch.value = PendingTargetSwitch(target, request)
                    TargetChange.Superseded -> if (confirmedRequest != null) showNotice("Selected location changed. Try again")
                    is TargetChange.Unavailable -> change.plan.failureMessage?.let(::showNotice)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (reportSettingsFailure(failure)) return@launch
                showNotice("Could not select a server. Try again")
            }
        }
    }

    /** A deliberate second press cancels selection or disconnects the tunnel. */
    fun toggleConnect() {
        if (_isSelectingFastestServer.value) {
            selectionJob?.cancel()
            showNotice("Server selection cancelled")
            return
        }
        when (telemetry.value.connectionState) {
            ConnectionState.CONNECTED, ConnectionState.CONNECTING,
            ConnectionState.RECONNECTING, ConnectionState.FAILOVER -> {
                tunnelManager.disconnect("User disconnected tunnel")
                return
            }
            ConnectionState.DISCONNECTING -> return
            ConnectionState.DISCONNECTED, ConnectionState.ERROR -> connectIfIdle()
        }
    }

    /** Completes a connect request without treating a late callback as a disconnect. */
    fun connectIfIdle() {
        val startingState = telemetry.value.connectionState
        if (_isSelectingFastestServer.value ||
            (startingState != ConnectionState.DISCONNECTED && startingState != ConnectionState.ERROR)
        ) return
        if (!operation.tryLock()) return
        val request = tunnelManager.currentRequestId()
        _isSelectingFastestServer.value = true
        selectionJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val plan = tunnelManager.connectSelectedTargetIfIdle(request) ?: return@launch
                val failure = plan.failureMessage
                if (failure != null) showNotice(failure) else _sourceChangePendingReconnect.value = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (reportSettingsFailure(failure)) return@launch
                showNotice("Could not select a server. Try again")
            } finally {
                if (selectionJob == currentCoroutineContext()[Job]) {
                    selectionJob = null
                }
                _isSelectingFastestServer.value = false
                operation.unlock()
            }
        }
    }

    private fun reportSettingsFailure(failure: Exception): Boolean {
        if (failure !is SettingsUnavailableException && failure !is RestoreReconciliationException) return false
        showNotice(checkNotNull(failure.message))
        return true
    }

    internal fun setDirectRoutingMode(mode: DirectRoutingMode): Job =
        saveTrafficRules { it.copy(directRoutingMode = mode) }

    internal fun setBypassLan(enabled: Boolean): Job = saveTrafficRules { it.copy(bypassLan = enabled) }

    internal fun setBlockAds(enabled: Boolean): Job = saveTrafficRules { it.copy(blockAds = enabled) }

    internal fun setAppExcluded(packageName: String, excluded: Boolean): Job = saveTrafficRules { current ->
        if (packageName == app.packageName) current
        else current.copy(
            excludedAppPackages = if (excluded) current.excludedAppPackages + packageName
                else current.excludedAppPackages - packageName
        )
    }

    internal fun clearAppExclusions(): Job = saveTrafficRules { it.copy(excludedAppPackages = emptySet()) }

    private fun saveTrafficRules(transform: (StabilitySettings) -> StabilitySettings): Job = viewModelScope.launch {
        operation.withLock {
            try {
                repository.reconcilePendingRestore()
                repository.updateSettings(transform)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!reportSettingsFailure(failure)) showNotice("Could not save traffic rules")
            }
        }
    }

    internal fun reconnectWithTrafficRules(): Job {
        val request = tunnelManager.currentRequestId()
        return viewModelScope.launch {
            operation.withLock {
                try {
                    val plan = tunnelManager.reconnectWithTrafficRules(request) ?: return@launch
                    val failure = plan.failureMessage
                    if (failure != null) showNotice(failure) else _sourceChangePendingReconnect.value = false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!reportSettingsFailure(failure)) showNotice("Could not select a server. Try again")
                }
            }
        }
    }

    fun setSubscriptionEnabledForConnection(id: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.setSubscriptionEnabledForConnection(id, enabled)
            if (tunnelManager.isTunnelActiveOrConnecting()) {
                _sourceChangePendingReconnect.value = true
            }
        }
    }

    fun setManualConfigsEnabledForConnection(enabled: Boolean) {
        viewModelScope.launch {
            repository.setManualConfigsEnabledForConnection(enabled)
            if (tunnelManager.isTunnelActiveOrConnecting()) {
                _sourceChangePendingReconnect.value = true
            }
        }
    }

    fun setProfileEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.setProfileEnabled(id, enabled)
            if (tunnelManager.isTunnelActiveOrConnecting() && telemetry.value.activeNode?.id == id && !enabled) {
                _sourceChangePendingReconnect.value = true
            }
        }
    }
    fun setProfilePreferred(id: String, preferred: Boolean) {
        viewModelScope.launch {
            repository.setPreferred(id, preferred)
        }
    }

    fun setProfilesEnabled(ids: List<String>, enabled: Boolean) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            repository.setProfilesEnabled(ids, enabled)
            val activeId = telemetry.value.activeNode?.id
            if (tunnelManager.isTunnelActiveOrConnecting() && activeId != null && activeId in ids && !enabled) {
                _sourceChangePendingReconnect.value = true
            }
        }
    }

    fun deleteManualProfiles(ids: List<String>, label: String = "Manual deletion") {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            val activeId = telemetry.value.activeNode?.id
            val activeProtected = tunnelManager.isTunnelActiveOrConnecting() && activeId != null && activeId in ids
            val safeIds = if (activeProtected) ids.filter { it != activeId } else ids
            if (safeIds.isEmpty()) {
                showNotice("Disconnect before deleting the active server")
                return@launch
            }
            val batch = repository.deleteProfilesWithBackup(safeIds, label)
            if (batch != null) {
                val msg = if (activeProtected) "Deleted ${batch.count} configuration(s); active server kept"
                else "Deleted ${batch.count} configuration(s)"
                _lastDeletedBatch.value = batch.copy(noticeMessage = msg)
            }
        }
    }
    fun moveCleanupItemsToTrash(items: List<SmartCleanupItem>) {
        if (items.isEmpty()) return
        viewModelScope.launch {
            if (!operation.tryLock()) {
                showNotice("Wait for the current operation to finish")
                return@launch
            }
            try {
                val batch = repository.moveProfilesToTrash(
                    items, "Smart cleanup",
                    activeNodeId = { telemetry.value.activeNode?.id },
                    currentNetworkFingerprint = { NetworkFingerprintProvider.current(app) }
                )
                if (batch == null) {
                    showNotice("Cleanup suggestions changed. Review them again")
                    return@launch
                }
                val notice = "Moved ${batch.count} configuration(s) to Trash"
                _lastDeletedBatch.value = batch.copy(noticeMessage = notice)
                showNotice(notice)
            } finally {
                operation.unlock()
            }
        }
    }

    fun dismissCleanupSuggestions(items: List<SmartCleanupItem>) {
        if (items.isEmpty()) return
        viewModelScope.launch {
            val validProfileIds = allProfiles.value.mapTo(HashSet<String>()) { it.id }
            repository.updateSettings { current ->
                val nextKeys = current.dismissedCleanupKeys
                    .filterTo(mutableSetOf()) { key ->
                        val profileId = key.split(':').getOrNull(1)
                        profileId != null && profileId in validProfileIds
                    }
                    .apply { addAll(items.map(SmartCleanupAnalyzer::dismissalKey)) }
                current.copy(dismissedCleanupKeys = nextKeys)
            }
            showNotice("Kept ${items.size} configuration(s)")
        }
    }
    fun restoreTrashEntries(entryIds: List<String>) {
        viewModelScope.launch {
            val count = repository.restoreTrashEntries(entryIds)
            showNotice("Restored $count configuration(s)")
        }
    }

    fun permanentlyDeleteTrashEntries(entryIds: List<String>) {
        viewModelScope.launch {
            val count = repository.permanentlyDeleteTrashEntries(entryIds)
            showNotice("Permanently deleted $count configuration(s)")
        }
    }

    fun restoreBackupBatch(batchId: String) {
        viewModelScope.launch {
            val count = repository.restoreBackupBatch(batchId)
            if (_lastDeletedBatch.value?.batchId == batchId) {
                _lastDeletedBatch.value = null
            }
            if (count > 0) {
                showNotice("Restored $count configuration(s)")
            }
        }
    }
    suspend fun exportEncryptedBackup(passphrase: String): Result<BackupExport> =
        BackupRepositoryHelper.exportBackup(
            db = app.database,
            dataStore = app.settingsDataStore,
            passphrase = passphrase,
            appVersion = BuildConfig.VERSION_NAME
        )

    suspend fun restoreEncryptedBackup(
        rawBackup: String,
        passphrase: String
    ): Result<BackupRestoreSummary> = restoreBackup(passphrase) { rawBackup }

    private suspend fun restoreBackup(
        passphrase: String,
        readBackup: suspend () -> String
    ): Result<BackupRestoreSummary> {
        if (!operation.tryLock()) return Result.failure(IllegalStateException(RESTORE_BUSY))
        try {
            if (tunnelManager.isTunnelActiveOrConnecting()) {
                return Result.failure(IllegalStateException(TunnelManager.RESTORE_CONNECTED))
            }
            _isImporting.value = true
            val result = tunnelManager.whileDisconnectedForRestore {
                repository.restoreBackup(readBackup(), passphrase, countryDetector)
            }
            if (result.isSuccess || result.exceptionOrNull() is RestoreReconciliationException) {
                rescheduleSubscriptionRefreshAlarms()
            }
            return result
        } finally {
            _isImporting.value = false
            operation.unlock()
        }
    }

    fun exportBackupToUri(uri: Uri, passphrase: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val backup = exportEncryptedBackup(passphrase).getOrThrow()
                app.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
                    it.write(backup.document)
                } ?: error("Could not open backup destination")
                val notice = if (backup.skippedProfiles > 0 || backup.skippedSubscriptions > 0) {
                    "Backup exported; skipped ${backup.skippedProfiles} configuration(s) and ${backup.skippedSubscriptions} subscription(s)"
                } else {
                    "Backup exported"
                }
                showNotice(notice)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showNotice(if (failure.message == ImportInput.TOO_LARGE) ImportInput.TOO_LARGE else "Could not export backup")
            }
        }
    }

    fun restoreBackupFromUri(uri: Uri, passphrase: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = restoreBackup(passphrase) {
                    app.contentResolver.openInputStream(uri)?.use(ImportInput::readText)
                        ?: error("Could not open backup file")
                }
                val summary = result.getOrElse { failure ->
                    val notice = when {
                        failure is RestoreReconciliationException -> checkNotNull(failure.message)
                        failure.message == TunnelManager.RESTORE_CONNECTED -> TunnelManager.RESTORE_CONNECTED
                        failure.message == RESTORE_BUSY -> RESTORE_BUSY
                        else -> "Invalid backup file or wrong passphrase"
                    }
                    showNotice(notice)
                    return@launch
                }
                showNotice(
                    "Restored ${summary.restoredProfiles} configuration(s) and " +
                        "${summary.restoredSubscriptions} subscription(s)"
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ImportTooLargeException) {
                showNotice(ImportInput.TOO_LARGE)
            } catch (_: Exception) {
                showNotice("Invalid backup file or wrong passphrase")
            }
        }
    }

    fun removeDuplicateManualProfiles() {
        viewModelScope.launch {
            val activeId = if (tunnelManager.isTunnelActiveOrConnecting()) telemetry.value.activeNode?.id else null
            val batch = repository.removeDuplicateManualProfiles(activeId)
            if (batch == null) {
                showNotice("No duplicate configurations found")
            } else {
                _lastDeletedBatch.value = batch.copy(
                    noticeMessage = "Removed ${batch.count} duplicate configuration(s)"
                )
            }
        }
    }

    fun reclassifyLegacyToManual(ids: List<String>) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            repository.reclassifyLegacyToManual(ids)
            showNotice("Moved ${ids.size} configuration(s) to Manual Configurations")
        }
    }

    fun setManualCountry(id: String, countryCode: String?) {
        viewModelScope.launch {
            repository.setManualCountry(id, countryCode, countryDetector)
        }
    }

    fun detectCountriesForProfiles(ids: List<String>) {
        if (ids.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val updated = repository.enrichCountriesWithGeoIp(ids, countryDetector)
            showNotice(
                if (updated > 0) "Updated country estimates for $updated configuration(s)"
                else "No additional country metadata found"
            )
        }
    }

    fun cancelRetest() {
        retestJob?.cancel()
    }

    fun retestProfiles(ids: List<String>) {
        // Keep a single batch; the native lifecycle separately owns any draining controller.
        if (ids.isEmpty() || retestJob?.isCompleted == false) return
        retestJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            _isRetesting.value = true
            _retestProgress.value = 0 to ids.size
            try {
                val targets = repository.getProfiles(ids)
                if (targets.isEmpty()) return@launch
                val nextIdx = AtomicInteger(0)
                val total = targets.size
                _retestProgress.value = 0 to total
                val concurrency = minOf(4, total)
                val outcomes = arrayOfNulls<ProfileHealthObservation>(total)
                withContext(Dispatchers.IO) {
                    coroutineScope {
                        repeat(concurrency) {
                            launch {
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val idx = nextIdx.getAndIncrement()
                                    if (idx >= total) break
                                    val before = tunnelManager.observeHealth()
                                    val outcome = serverProbe.probe(targets[idx], verifyExitCountry = true)
                                    val observed = outcome.observedAt ?: tunnelManager.observeHealth()
                                    if (outcome.recordable && before.networkGeneration == observed.networkGeneration) {
                                        outcomes[idx] = ProfileHealthObservation(
                                            targets[idx], observed, outcome, MeasurementType.PROXY_HTTP_204
                                        )
                                    }
                                    _retestProgress.update { progress -> (checkNotNull(progress).first + 1) to total }
                                }
                            }
                        }
                    }
                }
                // A batch dominated by transient network failures must not stamp health. Probe each
                // configuration first, then decide once for the whole batch.
                val generation = tunnelManager.currentNetworkGeneration()
                val results = outcomes.filterNotNull().filter { it.time.networkGeneration == generation }
                val suppressFailures = ProbeBatchPolicy.shouldSuppressHealthStamp(results.map { it.outcome.errorCategory })
                repository.recordProfileObservations(
                    results.filter { it.outcome.success || !suppressFailures }, tunnelManager::currentNetworkGeneration
                )
                showNotice("Finished testing $total configuration(s)")
            } catch (cancelled: CancellationException) {
                showNotice("Health check cancelled")
                throw cancelled
            } finally {
                _isRetesting.value = false
                _retestProgress.value = null
            }
        }
    }

    fun importText(rawInput: String) {
        viewModelScope.launch { importDeepLinksAsync(rawInput) }
    }

    fun importUri(uri: Uri) {
        viewModelScope.launch { importDeepLinkUriAsync(uri) }
    }

    suspend fun importSubscriptionUrlAsync(
        rawUrl: String,
        customName: String = "",
        groupName: String = "Imported",
        schedule: SubscriptionRefreshSchedule = SubscriptionRefreshSchedule.DEFAULT
    ): ImportSummary = importInput { importer.importSubscriptionUrl(rawUrl, customName, groupName, schedule) }

    suspend fun importDeepLinksAsync(rawInput: String, groupName: String = "Imported"): ImportSummary =
        importInput { importer.importText(rawInput, groupName) }

    internal suspend fun inspectQrImport(payload: String): QrImportResult {
        if (tunnelManager.isTunnelActiveOrConnecting()) return QrImportResult.Rejected(IMPORT_CONNECTED)
        val prepared = try {
            withContext(Dispatchers.Default) {
                val context = currentCoroutineContext()
                PreparedQrImport.inspect(payload, context::ensureActive)
            }
        } catch (rejected: QrPayloadRejected) {
            return QrImportResult.Rejected(rejected.reason)
        } catch (invalid: SubscriptionInputException) {
            return QrImportResult.Rejected(invalid.reason.message)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return QrImportResult.Rejected("Could not read the QR configuration")
        }
        if (tunnelManager.isTunnelActiveOrConnecting()) return QrImportResult.Rejected(IMPORT_CONNECTED)
        return if (prepared.hosts.isEmpty()) {
            QrImportResult.Finished(importPreparedQr(prepared, emptyList(), SubscriptionRefreshSchedule.DEFAULT))
        } else QrProviderConsent(prepared)
    }

    internal suspend fun confirmQrImport(
        consent: QrProviderConsent,
        names: List<String>,
        schedule: SubscriptionRefreshSchedule
    ): ImportSummary? = consent.take()?.let { importPreparedQr(it, names, schedule) }

    private suspend fun importPreparedQr(
        prepared: PreparedQrImport,
        names: List<String>,
        schedule: SubscriptionRefreshSchedule
    ): ImportSummary = importInput {
        tunnelManager.whileDisconnectedForQrImport { importer.importQr(prepared, names, schedule) }
            ?: ImportSummary(failures = listOf(IMPORT_CONNECTED))
    }

    suspend fun importDeepLinkUriAsync(uri: Uri): ImportSummary = importInput {
        if (uri.scheme.equals("content", true)) {
            val text = withContext(Dispatchers.IO) {
                app.contentResolver.openInputStream(uri)?.use(ImportInput::readText)
            }
            if (text.isNullOrBlank()) ImportSummary(failures = listOf("Could not read the imported file"))
            else importer.importText(text)
        } else importer.importText(uri.toString())
    }

    fun refreshSubscription(id: String) {
        viewModelScope.launch {
            manageSubscription("Subscription updated", "Could not update subscription") {
                val summary = importer.refreshSubscription(id)
                summary.subscriptionFailure?.let { throw SubscriptionInputException(it) }
                check(summary.subscriptions == 1)
            }
        }
    }

    suspend fun saveSubscription(
        id: String, name: String, url: String, schedule: SubscriptionRefreshSchedule
    ): Result<Unit> = manageSubscription(
        "Subscription saved", "Could not save subscription"
    ) { repository.editSubscription(id, name, url, schedule.hours) }

    fun deleteSubscription(id: String) {
        viewModelScope.launch {
            manageSubscription("Subscription deleted", "Could not delete subscription") {
                SubscriptionRefreshScheduler.deleteSubscription(app, repository, id)
            }
        }
    }

    private suspend fun manageSubscription(success: String, failure: String, action: suspend () -> Unit): Result<Unit> {
        if (!operation.tryLock()) {
            showNotice(RESTORE_BUSY)
            return Result.failure(IllegalStateException(RESTORE_BUSY))
        }
        try {
            if (tunnelManager.isTunnelActiveOrConnecting()) {
                val message = "Disconnect before managing subscriptions"
                showNotice(message)
                return Result.failure(IllegalStateException(message))
            }
            _isImporting.value = true
            val result = try {
                action()
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (invalid: SubscriptionInputException) {
                Result.failure(invalid)
            } catch (_: Exception) {
                Result.failure(IllegalStateException(failure))
            }
            rescheduleSubscriptionRefreshAlarms()
            showNotice(result.exceptionOrNull()?.message ?: success)
            return result
        } finally {
            _isImporting.value = false
            operation.unlock()
        }
    }

    /** Re-arms autoUpdateHours alarms after any subscription change. */
    private suspend fun rescheduleSubscriptionRefreshAlarms() {
        try {
            SubscriptionRefreshScheduler.reconcile(app, repository)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Startup and the next alarm reconcile from stored state.
        }
    }

    private suspend fun importInput(block: suspend () -> ImportSummary): ImportSummary {
        if (!operation.tryLock()) {
            return ImportSummary(failures = listOf("Wait for the current operation to finish"))
                .also { showNotice(it.failures.single()) }
        }
        try {
            if (telemetry.value.connectionState !in setOf(ConnectionState.DISCONNECTED, ConnectionState.ERROR)) {
                return ImportSummary(failures = listOf(IMPORT_CONNECTED))
                    .also { showNotice(it.failures.single()) }
            }
            _isImporting.value = true
            val summary = try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ImportTooLargeException) {
                ImportSummary(failures = listOf(ImportInput.TOO_LARGE))
            } catch (_: Exception) {
                ImportSummary(failures = listOf("Could not read or save the imported configuration"))
            }
            rescheduleSubscriptionRefreshAlarms()
            if (summary.profiles > 0 && summary.duplicates == 0 && summary.failures.isEmpty() && summary.notes.isEmpty()) {
                showNotice("Imported ${summary.profiles} server(s)")
            } else {
                showNotice(buildString {
                    if (summary.profiles > 0) append("Imported ${summary.profiles} server(s)")
                    else if (summary.duplicates > 0) append("Skipped ${summary.duplicates} duplicate(s)")
                    else append("Nothing imported")
                    if (summary.profiles > 0 && summary.duplicates > 0) {
                        append(", skipped ${summary.duplicates} duplicate(s)")
                    }
                    if (summary.failures.isNotEmpty()) {
                        append(". Rejected ${summary.failures.size}: ${summary.failures.first()}")
                    }
                    if (summary.notes.isNotEmpty()) append(". Ignored unsafe or app-managed configuration directives")
                })
            }
            return summary
        } finally {
            _isImporting.value = false
            operation.unlock()
        }
    }

    private fun TunnelTelemetry.toHomeSnapshot(): TunnelTelemetry = TunnelTelemetry(
        connectionState = connectionState,
        activeNode = activeNode,
        connectedAtElapsedMs = connectedAtElapsedMs,
        exitIp = exitIp,
        exitCountryCode = exitCountryCode,
        exitCountryConfidence = exitCountryConfidence,
        socksReachable = socksReachable,
        exitVerified = exitVerified,
        proxiedDnsResolved = proxiedDnsResolved,
        vpnDnsOnly = vpnDnsOnly,
        dualStackRoutesPresent = dualStackRoutesPresent,
        alwaysOnEnabled = alwaysOnEnabled,
        lockdownEnabled = lockdownEnabled,
        trafficPolicy = trafficPolicy,
        appliedExcludedAppCount = appliedExcludedAppCount,
        verificationState = verificationState,
        lastError = lastError,
        lastErrorTechnicalDetail = lastErrorTechnicalDetail
    )

    companion object {
        const val MANUAL_SOURCE_ID = "manual"
        private const val TRASH_PURGE_INTERVAL_MS = 60L * 60L * 1000L
        private const val RESTORE_BUSY = "Wait for the current operation to finish"
        private const val IMPORT_CONNECTED = "Disconnect before importing"
    }
}
