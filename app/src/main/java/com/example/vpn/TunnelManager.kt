package com.example.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.SystemClock
import com.example.core.AutomaticServerSelector.SelectionPlan
import com.example.core.ClientPolicy
import com.example.core.ConnectionTarget
import com.example.core.ConnectionTargetResolver
import com.example.core.failureMessage
import com.example.core.ErrorClassifier
import com.example.core.ExitCountryVerifier
import com.example.core.GeoIpDatabase
import com.example.core.HealthObservationTime
import com.example.core.ProbeOutcome
import com.example.core.ProfileHealthObservation
import com.example.core.SensitiveDataRedactor
import com.example.core.TunnelLeakChecker
import com.example.core.VpnPosture
import com.example.core.VpnPostureInspector
import com.example.core.VpnMode
import com.example.core.VpnDiagnosticRoute
import com.example.core.hasVerifiedDiagnosticTunnel
import com.example.data.local.ServerProfileEntity
import com.example.data.model.ConnectionState
import com.example.data.model.CountryConfidence
import com.example.data.model.ErrorCategory
import com.example.data.model.LogCategory
import com.example.data.model.LogLevel
import com.example.data.model.MeasurementType
import com.example.data.model.TunnelTelemetry
import com.example.data.model.VerificationState
import com.example.data.repository.LuxyVpnRepository
import com.example.data.repository.RestoreReconciliationException
import com.example.xraycore.LuxyVpnCore
import com.example.xraycore.TunnelConnectivityCheck
import com.example.xraycore.VerificationEndpoint
import com.example.xraycore.VerificationTransport
import com.example.xraycore.XrayBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

class TunnelManager internal constructor(
    private val context: Context,
    private val repository: LuxyVpnRepository,
    private val connectivityCheck: TunnelConnectivityCheck = TunnelConnectivityCheck(),
    private val exitCountryVerifier: ExitCountryVerifier = ExitCountryVerifier(
        geoIpLookup = { ip -> GeoIpDatabase.getInstance(context)?.lookupCountry(ip) }
    ),
    private val leakChecker: TunnelLeakChecker = TunnelLeakChecker(),
    private val networkMonitorFactory: (Context) -> NetworkMonitor = { NetworkMonitor(it) },
    private val trafficStatsProvider: (() -> Pair<Long, Long>)? = null,
    private val recoveryDelayMs: (Int) -> Long = { attempt ->
        1_000L * (1L shl (attempt - 1).coerceIn(0, 2))
    },
    private val vpnPostureProvider: () -> VpnPosture? = { VpnPostureInspector.inspect(context) },
    private val verificationTransport: (VerificationEndpoint) -> VerificationTransport = ::VerificationTransport,
    private val serviceStopTimeoutMs: Long = SERVICE_STOP_TIMEOUT_MS
) {
    constructor(context: Context, repository: LuxyVpnRepository) : this(
        context = context,
        repository = repository,
        connectivityCheck = TunnelConnectivityCheck()
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tunnelMutex = Mutex()
    private val connectionAdmission = Any()
    private enum class OfflineLibraryOperation { RESTORE, QR_IMPORT }
    private var offlineLibraryOperation: OfflineLibraryOperation? = null
    private val connectionRequests = AtomicLong(0L)
    private val attempts = AtomicLong(0L)
    @Volatile private var attemptOwner: AttemptOwner? = null
    @Volatile private var lastHandledFailureAttempt = 0L
    private val core = LuxyVpnCore(XrayBackend(context) { attempt ->
        onTunnelFailed(attempt, "VPN core stopped")
    })
    private val trafficStats: (Long) -> Pair<Long, Long>? = if (trafficStatsProvider == null) {
        core::queryTrafficStats
    } else {
        { trafficStatsProvider() }
    }
    private val networkMonitor = networkMonitorFactory(context)
    private var candidates: List<ServerProfileEntity> = emptyList()
    private var candidateIndex = 0
    private var lastConnectCandidates: List<ServerProfileEntity> = emptyList()
    private var recoveryCandidates: List<ServerProfileEntity> = emptyList()
    private val recoveryAttemptedIds = HashSet<String>()
    private var recoveryCurrentProfile: ServerProfileEntity? = null
    private var recoveryCurrentRetryPending = false
    private var recoveryAttempts = 0
    private var recoveryStartedAtMs = 0L
    private var lastRecoveryCategory = ErrorCategory.UNKNOWN
    private var lastRecoveryUserMessage = ""
    private var lastRecoveryTechnicalDetail: String? = null
    private var lastRecoveryOriginalMessage = ""
    private var lastTrafficRx = 0L
    private var lastTrafficTx = 0L
    private var lastTrafficSampleElapsedMs = 0L
    @Volatile private var attemptTarget: ConnectionTarget = ConnectionTarget.Automatic
    @Volatile private var connectionDeadlineMs = 0L
    @Volatile private var intentionalDisconnect = false
    private var lastNetworkRoute = networkMonitor.routes.value
    private val networkAvailable: Boolean get() = networkMonitor.routes.value.snapshot.available
    @Volatile private var detailsExpanded = false
    @Volatile private var appForegrounded = false
    private val _telemetry = MutableStateFlow(TunnelTelemetry())
    val telemetry: StateFlow<TunnelTelemetry> = _telemetry.asStateFlow()

    @Volatile private var verificationJob: Job? = null
    @Volatile private var deadlineJob: Job? = null
    @Volatile private var recoveryJob: Job? = null
    @Volatile private var recoveryTimeoutJob: Job? = null
    @Volatile private var trafficStatsJob: Job? = null
    private val serviceLock = Any()
    private var serviceStartAttempt = NO_SERVICE
    private var serviceInstance: LuxyVpnService? = null
    private val pendingServiceStops = mutableMapOf<Long, CompletableDeferred<Boolean>>()
    private var establishedTunnel: EstablishedTunnel? = null

    private class EstablishedTunnel(val attempt: Long, val readMode: () -> VpnMode?) {
        var verifiedRouteGeneration: Long? = null
    }
    private class AttemptOwner(val request: Long, val attempt: Long)

    init {
        repository.useActiveLogProfile { telemetry.value.activeNode }
        networkMonitor.start()
        lastNetworkRoute = networkMonitor.routes.value
        scope.launch {
            networkMonitor.routes.collect { route ->
                val changed = route != lastNetworkRoute
                onNetworkRoute(route)
                if (changed && route == lastNetworkRoute) scope.launch {
                    repository.logEvent(
                        LogLevel.INFO, LogCategory.NETWORK,
                        if (route.snapshot.available) "Physical network changed" else "Physical network unavailable"
                    )
                }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            telemetry.map { it.connectionState }.distinctUntilChanged().drop(1).collect { state ->
                LuxyVpnTileService.requestRefresh(context)
                val message = when (state) {
                    ConnectionState.DISCONNECTED -> "VPN disconnected"
                    ConnectionState.CONNECTING -> "VPN connecting"
                    ConnectionState.CONNECTED -> "VPN connected"
                    ConnectionState.RECONNECTING -> "VPN reconnecting"
                    ConnectionState.DISCONNECTING -> "VPN disconnecting"
                    ConnectionState.FAILOVER -> "VPN switching server"
                    ConnectionState.ERROR -> "VPN connection failed"
                }
                scope.launch {
                    repository.logEvent(
                        if (state == ConnectionState.ERROR) LogLevel.WARN else LogLevel.INFO, LogCategory.TUNNEL, message
                    )
                }
            }
        }
    }

    internal fun currentNetworkGeneration(): Long = networkMonitor.sample().generation
    internal val networkRoutes: StateFlow<NetworkRoute> get() = networkMonitor.routes

    internal fun observeHealth(): HealthObservationTime {
        val observedAt = System.nanoTime()
        val wallTime = System.currentTimeMillis()
        val route = networkMonitor.sample()
        return HealthObservationTime(
            route.generation, route.snapshot.fingerprint, observedAt, wallTime
        )
    }

    fun isVpnPermissionGranted(): Boolean = VpnService.prepare(context) == null

    fun prepareVpnIntent(): Intent? = VpnService.prepare(context)

    internal fun currentAttemptId(): Long = attempts.get()
    internal fun currentRequestId(): Long = connectionRequests.get()

    internal suspend fun subscriptionEndpoint(): VerificationEndpoint? {
        // A confirmed QR import holds the idle admission guard and can only fetch directly.
        if (synchronized(connectionAdmission) { offlineLibraryOperation == OfflineLibraryOperation.QR_IMPORT }) return null
        return tunnelMutex.withLock {
            val current = _telemetry.value
            val attempt = establishedTunnel?.attempt ?: return@withLock null
            if (current.connectionState == ConnectionState.CONNECTED && current.socksReachable && isCurrentAttempt(attempt)) {
                core.endpoint(attempt)
            } else null
        }
    }

    internal suspend fun verifiedDiagnosticRoute(): VpnDiagnosticRoute? = tunnelMutex.withLock {
        val tunnel = establishedTunnel ?: return@withLock null
        val attempt = tunnel.attempt
        val generation = networkMonitor.sample().generation
        if (!telemetry.value.hasVerifiedDiagnosticTunnel || tunnel.verifiedRouteGeneration != generation ||
            !isCurrentAttempt(attempt) || lastHandledFailureAttempt == attempt
        ) {
            return@withLock null
        }
        val endpoint = core.endpoint(attempt) ?: return@withLock null
        val invalidated = combine(
            networkMonitor.routes, telemetry.map { it.hasVerifiedDiagnosticTunnel }.distinctUntilChanged()
        ) { route, verified -> route.generation != generation || !verified }.filter { it }.map { Unit }
        VpnDiagnosticRoute(attempt, endpoint, invalidated) {
            isCurrentAttempt(attempt) && lastHandledFailureAttempt != attempt &&
                telemetry.value.hasVerifiedDiagnosticTunnel && networkMonitor.sample().generation == generation
        }
    }

    internal suspend fun changeTarget(
        target: ConnectionTarget,
        expectedRequest: Long,
        reconnectConfirmed: Boolean = false
    ): TargetChange = tunnelMutex.withLock {
        val caller = currentCoroutineContext()
        repository.reconcilePendingRestore()
        val current = _telemetry.value
        val active = isTunnelActiveOrConnecting()
        var reconnectTo: List<ServerProfileEntity>? = null
        var result: TargetChange = TargetChange.Superseded
        repository.commitTargetSelection(
            target, activeNetworkFingerprint(),
            stillCurrent = {
                caller.isActive && isCurrentRequest(expectedRequest) &&
                    _telemetry.value.connectionState != ConnectionState.DISCONNECTING
            },
            shouldCommit = { settings, plan ->
                val ordered = (plan as? SelectionPlan.Candidates)?.ordered.orEmpty()
                val sameSelection = ConnectionTarget.from(settings) == target
                val alreadyLive = current.connectionState == ConnectionState.CONNECTED &&
                    target is ConnectionTarget.Exact &&
                    ordered.singleOrNull()?.let { ConnectionTargetResolver.isSameServer(it, current.activeNode) } == true
                val reconnect = active && !sameSelection && !alreadyLive
                result = when {
                    ordered.isEmpty() && (active || target != ConnectionTarget.Automatic) -> TargetChange.Unavailable(plan)
                    reconnect && !reconnectConfirmed -> TargetChange.ConfirmReconnect
                    else -> TargetChange.Applied
                }
                if (reconnect && result == TargetChange.Applied) reconnectTo = ordered
                result == TargetChange.Applied
            },
            onCommitted = {
                synchronized(connectionAdmission) {
                    if (!isCurrentRequest(expectedRequest)) return@synchronized false
                    val ordered = reconnectTo
                    if (ordered != null) {
                        val retiring = attempts.get()
                        if (!connectCandidates(ordered, target)) return@synchronized false
                        // The service awaits the retiring owner's stop before reusing the TUN.
                        if (retiring > 0) core.stopCore(retiring)
                    } else if (active) {
                        attemptTarget = target
                    }
                    true
                }
            }
        ) ?: return@withLock TargetChange.Superseded
        result
    }

    internal suspend fun connectSelectedTargetIfIdle(expectedRequest: Long): SelectionPlan? = tunnelMutex.withLock {
        if (isTunnelActiveOrConnecting() || !isCurrentRequest(expectedRequest)) return@withLock null
        repository.reconcilePendingRestore()
        startSelectedTargetLocked(expectedRequest)
    }

    internal suspend fun connectFromQuickSettings(): Boolean {
        // A tile tap must hand off to the UI during a restore, never wait and connect after it.
        if (!isVpnPermissionGranted() || !tunnelMutex.tryLock()) return false
        try {
            if (isTunnelActiveOrConnecting()) return false
            val request = currentRequestId()
            return repository.withoutPendingRestore {
                startSelectedTargetLocked(request, requireConsent = true) is SelectionPlan.Candidates
            } == true
        } finally {
            tunnelMutex.unlock()
        }
    }

    internal suspend fun reconnectWithTrafficRules(expectedRequest: Long): SelectionPlan? = tunnelMutex.withLock {
        if (_telemetry.value.connectionState != ConnectionState.CONNECTED || !isCurrentRequest(expectedRequest)) {
            return@withLock null
        }
        repository.reconcilePendingRestore()
        val activePolicy = _telemetry.value.trafficPolicy ?: return@withLock null
        if (activePolicy.matches(repository.getSettings())) return@withLock null
        startSelectedTargetLocked(expectedRequest, replaceLiveTunnel = true)
    }

    private suspend fun startSelectedTargetLocked(
        expectedRequest: Long,
        replaceLiveTunnel: Boolean = false,
        requireConsent: Boolean = false
    ): SelectionPlan? {
        val caller = currentCoroutineContext()
        return repository.withResolvedTarget(null, activeNetworkFingerprint()) { target, plan ->
            synchronized(connectionAdmission) {
                val canStart = if (replaceLiveTunnel) _telemetry.value.connectionState == ConnectionState.CONNECTED
                    else !isTunnelActiveOrConnecting()
                if (!caller.isActive || !isCurrentRequest(expectedRequest) || !canStart ||
                    (requireConsent && !isVpnPermissionGranted())
                ) {
                    return@synchronized null
                }
                if (plan is SelectionPlan.Candidates && plan.ordered.isNotEmpty()) {
                    val retiring = attempts.get()
                    if (!connectCandidates(plan.ordered, target)) return@synchronized null
                    if (replaceLiveTunnel) core.stopCore(retiring)
                }
                plan
            }
        }
    }

    fun isTunnelActiveOrConnecting(): Boolean {
        val s = _telemetry.value.connectionState
        return s == ConnectionState.CONNECTED ||
            s == ConnectionState.CONNECTING ||
            s == ConnectionState.RECONNECTING ||
            s == ConnectionState.FAILOVER ||
            s == ConnectionState.DISCONNECTING
    }

    internal suspend fun <T> whileDisconnectedForRestore(restore: suspend () -> Result<T>): Result<T> =
        whileTunnelIdle(OfflineLibraryOperation.RESTORE, restore) ?: Result.failure(IllegalStateException(RESTORE_CONNECTED))

    internal suspend fun <T : Any> whileDisconnectedForQrImport(importQr: suspend () -> T): T? =
        whileTunnelIdle(OfflineLibraryOperation.QR_IMPORT, importQr)

    private suspend fun <T : Any> whileTunnelIdle(
        kind: OfflineLibraryOperation,
        operation: suspend () -> T
    ): T? {
        if (isTunnelActiveOrConnecting()) return null
        return tunnelMutex.withLock {
            synchronized(connectionAdmission) {
                if (isTunnelActiveOrConnecting()) return@withLock null
                offlineLibraryOperation = kind
            }
            try {
                operation()
            } finally {
                synchronized(connectionAdmission) { offlineLibraryOperation = null }
            }
        }
    }

    /** Hands off synchronously so a second click always cancels, never starts a second selector. */
    internal fun connectCandidates(
        profiles: List<ServerProfileEntity>,
        target: ConnectionTarget = ConnectionTarget.Automatic
    ): Boolean = synchronized(connectionAdmission) {
        if (offlineLibraryOperation != null) return@synchronized false
        val eligible = profiles.asSequence()
            .filter { ClientPolicy.isSupported(it) && it.isEnabled &&
                (target !is ConnectionTarget.Exact || it.id == target.profileId) }
            .distinctBy { it.id }
            .take(MAX_CONNECTION_ATTEMPTS)
            .toList()
        if (target is ConnectionTarget.Exact && eligible.isEmpty()) return@synchronized false
        intentionalDisconnect = false
        attemptTarget = target
        networkMonitor.sample()
        lastConnectCandidates = eligible
        val request = connectionRequests.incrementAndGet()
        core.retireEndpoint(attempts.get())
        recoveryJob?.cancel()
        recoveryJob = null
        trafficStatsJob?.cancel()
        trafficStatsJob = null
        verificationJob?.cancel()
        deadlineJob?.cancel()
        connectionDeadlineMs = SystemClock.elapsedRealtime() + CONNECTION_TIMEOUT_MS
        resetRecoveryState()
        resetTrafficBaseline()
        _telemetry.value = resetSessionTelemetry(_telemetry.value).copy(
            connectionState = ConnectionState.CONNECTING,
            activeNode = eligible.firstOrNull(),
            lastError = null
        )
        deadlineJob = scope.launch {
            delay(CONNECTION_TIMEOUT_MS)
            tunnelMutex.withLock {
                if (!isCurrentRequest(request) || _telemetry.value.connectionState != ConnectionState.CONNECTING) return@withLock
                val cutoff = attempts.incrementAndGet()
                verificationJob?.cancel()
                deadlineJob = null
                publishConnectionFailure("Connection timed out; try again")
                core.stopCore(cutoff)
                stopService(cutoff)
            }
        }
        scope.launch {
            tunnelMutex.withLock {
                if (!isCurrentRequest(request)) return@withLock
                candidates = eligible
                candidateIndex = 0
                startNextCandidateLocked(request, "No supported server is available")
            }
        }
        true
    }

    private suspend fun startNextCandidateLocked(request: Long, failure: String) {
        var lastFailure = failure
        while (isCurrentRequest(request) && candidateIndex < candidates.size &&
            SystemClock.elapsedRealtime() < connectionDeadlineMs) {
            val profile = candidates[candidateIndex++]
            if (startProfileLocked(request, profile, ConnectionState.CONNECTING)) return
            lastFailure = "Unable to start this server"
        }
        if (!isCurrentRequest(request)) return
        if (attemptTarget is ConnectionTarget.Exact && candidateIndex > 0 &&
            SystemClock.elapsedRealtime() < connectionDeadlineMs
        ) {
            deadlineJob?.cancel()
            val profile = _telemetry.value.activeNode
            beginRecoveryLocked(
                request, profile, lastFailure, ErrorClassifier.classify(lastFailure, activeProfile = profile),
                immediate = false
            )
            return
        }
        val cutoff = attempts.incrementAndGet()
        core.stopCore(cutoff)
        stopService(cutoff)
        publishConnectionFailure(lastFailure)
    }

    private suspend fun startProfileLocked(
        request: Long,
        profile: ServerProfileEntity,
        state: ConnectionState
    ): Boolean {
        if (!isCurrentRequest(request)) return false
        if (verificationJob !== currentCoroutineContext().job) verificationJob?.cancel()
        establishedTunnel = null
        trafficStatsJob?.cancel()
        trafficStatsJob = null
        val attempt = attempts.incrementAndGet()
        attemptOwner = AttemptOwner(request, attempt)
        _telemetry.value = resetSessionTelemetry(_telemetry.value).copy(
            connectionState = state,
            activeNode = profile,
            lastError = null,
            activeLatencyMs = -1,
            isFailoverInProgress = state == ConnectionState.FAILOVER,
            reconnectAttempt = if (state == ConnectionState.FAILOVER) recoveryAttempts else 0,
            maxReconnectAttempts = if (state == ConnectionState.FAILOVER) MAX_RECOVERY_ATTEMPTS else 0,
            verificationState = if (state == ConnectionState.FAILOVER) {
                VerificationState.CHECKING
            } else {
                VerificationState.IDLE
            }
        )
        return try {
            val settings = repository.getConnectionSettings()
            if (!isCurrentRequest(request)) return false
            core.startCore(profile, settings, attempt)
            if (!isCurrentRequest(request)) {
                core.stopCore(attempt)
                return false
            }
            val intent = Intent(context, LuxyVpnService::class.java).apply {
                action = LuxyVpnService.ACTION_START
                putExtra(LuxyVpnService.EXTRA_ATTEMPT_ID, attempt)
            }
            startService(intent, attempt)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    suspend fun disconnectAndAwait(reason: String? = null): Boolean {
        val disconnect = disconnectJob(reason)
        return withTimeoutOrNull(serviceStopTimeoutMs + 1_000L) { disconnect.await() } == true
    }

    fun disconnect(reason: String? = null) {
        disconnectJob(reason)
    }

    private fun disconnectJob(reason: String?): Deferred<Boolean> = synchronized(connectionAdmission) {
        intentionalDisconnect = true
        val request = connectionRequests.incrementAndGet()
        val cutoff = attempts.incrementAndGet()
        verificationJob?.cancel()
        recoveryJob?.cancel()
        recoveryJob = null
        recoveryTimeoutJob?.cancel()
        recoveryTimeoutJob = null
        resetRecoveryState()
        deadlineJob?.cancel()
        trafficStatsJob?.cancel()
        trafficStatsJob = null
        _telemetry.value = resetSessionTelemetry(_telemetry.value).copy(connectionState = ConnectionState.DISCONNECTING)
        // Offload native stop immediately. The service will await the same per-owner handle.
        val nativeStop = core.stopCore(cutoff)
        scope.async {
            val completion = stopService(cutoff)
            val stopped = withTimeoutOrNull(serviceStopTimeoutMs) {
                val serviceClosed = completion?.await() ?: true
                if (serviceClosed) nativeStop.await()
                serviceClosed
            } == true
            synchronized(serviceLock) { pendingServiceStops.remove(cutoff) }
            tunnelMutex.withLock {
                if (isCurrentRequest(request)) {
                    candidates = emptyList()
                    establishedTunnel = null
                    if (stopped) {
                        publishIdle(ConnectionState.DISCONNECTED, null)
                    } else {
                        publishConnectionFailure("The VPN service did not finish stopping")
                    }
                }
            }
            if (stopped && reason == QUICK_SETTINGS_DISCONNECT) {
                repository.logEvent(LogLevel.INFO, LogCategory.TUNNEL, QUICK_SETTINGS_DISCONNECT)
            }
            stopped
        }
    }

    fun failConnection(message: String) {
        val request = connectionRequests.incrementAndGet()
        val cutoff = attempts.incrementAndGet()
        verificationJob?.cancel()
        recoveryJob?.cancel()
        recoveryJob = null
        recoveryTimeoutJob?.cancel()
        recoveryTimeoutJob = null
        resetRecoveryState()
        deadlineJob?.cancel()
        trafficStatsJob?.cancel()
        trafficStatsJob = null
        _telemetry.value = resetSessionTelemetry(_telemetry.value).copy(
            connectionState = ConnectionState.ERROR,
            lastError = message,
            activeLatencyMs = -1,
            verificationState = VerificationState.FAILED
        )
        scope.launch {
            tunnelMutex.withLock {
                if (!isCurrentRequest(request)) return@withLock
                core.stopCore(cutoff)
                candidates = emptyList()
                stopService(cutoff)
                publishIdle(ConnectionState.ERROR, message)
                val current = _telemetry.value
                val classified = ErrorClassifier.classify(message, activeProfile = current.activeNode)
                _telemetry.value = current.copy(
                    lastError = message,
                    lastErrorCategory = classified.category.takeUnless { it == ErrorCategory.NONE }
                        ?: ErrorCategory.UNKNOWN,
                    lastErrorTechnicalDetail = redactTechnicalDetail(
                        classified.technicalDetail ?: message,
                        current.activeNode
                    ),
                    verificationState = VerificationState.FAILED
                )
            }
        }
    }

    private fun startService(intent: Intent, attempt: Long) = synchronized(serviceLock) {
        // Publish the queued generation before the service can acknowledge an older stop.
        val previous = serviceStartAttempt
        serviceStartAttempt = attempt
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (failure: Exception) {
            serviceStartAttempt = previous
            throw failure
        }
    }

    private fun stopService(cutoff: Long): Deferred<Boolean>? {
        val (service, completion) = synchronized(serviceLock) {
            if (serviceStartAttempt == NO_SERVICE) return null
            // A queued start that has not created a service cannot have installed a TUN.
            // Its generation is already invalidated, so delivery of that start is harmless.
            val service = serviceInstance
            if (service == null) {
                if (serviceStartAttempt <= cutoff) serviceStartAttempt = NO_SERVICE
                return null
            }
            pendingServiceStops[cutoff]?.let { return it }
            service to CompletableDeferred<Boolean>().also { pendingServiceStops[cutoff] = it }
        }
        val intent = Intent(context, LuxyVpnService::class.java).apply {
            action = LuxyVpnService.ACTION_STOP
            putExtra(LuxyVpnService.EXTRA_ATTEMPT_ID, cutoff)
        }
        runCatching { context.startService(intent) }.onFailure {
            service.requestStop(cutoff)
        }
        scope.launch {
            delay(serviceStopTimeoutMs)
            val expired = synchronized(serviceLock) { pendingServiceStops.remove(cutoff) }
            expired?.complete(false)
        }
        return completion
    }

    internal fun onServiceStopped(cutoff: Long, closed: Boolean) {
        val completions = synchronized(serviceLock) {
            if (closed && serviceStartAttempt <= cutoff) serviceStartAttempt = NO_SERVICE
            val covered = pendingServiceStops.keys.filter { it == cutoff || (closed && it < cutoff) }
            covered.mapNotNull(pendingServiceStops::remove)
        }
        completions.forEach { it.complete(closed) }
    }

    internal fun onServiceCreated(service: LuxyVpnService) {
        synchronized(serviceLock) { serviceInstance = service }
    }

    internal fun isCurrentRequest(request: Long): Boolean = connectionRequests.get() == request

    internal fun isCurrentAttempt(attempt: Long): Boolean =
        attemptOwner?.let { it.attempt == attempt && attempts.get() == attempt && isCurrentRequest(it.request) } == true

    internal fun onServiceDestroyed(attempt: Long, closed: Boolean = true, instance: LuxyVpnService? = null) {
        val covered = synchronized(serviceLock) {
            if (serviceInstance === instance) serviceInstance = null
            val newest = serviceStartAttempt
            pendingServiceStops.keys.filter { it >= attempt && (newest <= attempt || it < newest) }
        }
        covered.forEach { onServiceStopped(it, closed) }
        scope.launch {
            tunnelMutex.withLock {
                if (!isCurrentAttempt(attempt)) return@withLock
                synchronized(serviceLock) {
                    if (serviceStartAttempt == attempt) serviceStartAttempt = NO_SERVICE
                }
                val state = _telemetry.value.connectionState
                if (state != ConnectionState.CONNECTING && state != ConnectionState.CONNECTED &&
                    state != ConnectionState.RECONNECTING && state != ConnectionState.FAILOVER
                ) return@withLock
                connectionRequests.incrementAndGet()
                attempts.incrementAndGet()
                core.retireEndpoint(attempt)
                verificationJob?.cancel()
                establishedTunnel = null
                deadlineJob?.cancel()
                deadlineJob = null
                trafficStatsJob?.cancel()
                trafficStatsJob = null
                recoveryJob?.cancel()
                recoveryJob = null
                recoveryTimeoutJob?.cancel()
                recoveryTimeoutJob = null
                publishConnectionFailure("VPN service stopped")
            }
        }
    }

    internal suspend fun attachTun(attempt: Long, tunFd: Int): Result<Unit> =
        if (isCurrentAttempt(attempt)) core.attachTun(attempt, tunFd)
        else Result.failure(CancellationException("Connection cancelled"))

    internal fun tunSpec(attempt: Long): LuxyVpnCore.TunSpec? =
        if (isCurrentAttempt(attempt)) core.tunSpec(attempt) else null

    internal fun stopCore(throughAttempt: Long) = core.stopCore(throughAttempt)

    /** Native startup alone proves nothing about credentials or the remote data path. */
    internal fun onTunnelEstablished(
        attempt: Long,
        appliedExcludedAppCount: Int = 0,
        readMode: () -> VpnMode? = { null }
    ) {
        scope.launch {
            tunnelMutex.withLock {
                if (lastHandledFailureAttempt == attempt) return@withLock
                val spec = tunSpec(attempt) ?: return@withLock
                val tunnel = EstablishedTunnel(attempt, readMode)
                establishedTunnel = tunnel
                val nowElapsed = SystemClock.elapsedRealtime()
                val baseline = runCatching { trafficStats(attempt) }.getOrNull() ?: (0L to 0L)
                if (!isCurrentAttempt(attempt)) return@withLock
                lastTrafficRx = baseline.first.coerceAtLeast(0L)
                lastTrafficTx = baseline.second.coerceAtLeast(0L)
                lastTrafficSampleElapsedMs = nowElapsed
                _telemetry.update { current ->
                    if (!isCurrentAttempt(attempt)) return@update current
                    clearVerification(current).copy(
                        connectedAtElapsedMs = nowElapsed,
                        connectedSinceMs = System.currentTimeMillis(),
                        sessionDurationMs = 0L,
                        rxBytes = 0L,
                        txBytes = 0L,
                        trafficPolicy = spec.policy,
                        appliedExcludedAppCount = appliedExcludedAppCount
                    )
                }
                runVerificationLocked(tunnel, networkMonitor.sample())
            }
        }
    }

    fun retryVerification() {
        scope.launch {
            tunnelMutex.withLock {
                if (_telemetry.value.connectionState == ConnectionState.CONNECTED) {
                    establishedTunnel?.let { runVerificationLocked(it, networkMonitor.sample()) }
                }
            }
        }
    }

    private fun runVerificationLocked(tunnel: EstablishedTunnel, route: NetworkRoute) {
        val attempt = tunnel.attempt
        if (!isCurrentAttempt(attempt)) return
        val endpoint = core.endpoint(attempt) ?: return
        val request = attemptOwner?.takeIf { it.attempt == attempt }?.request ?: return
        val mode = runCatching(tunnel.readMode).getOrNull()
        _telemetry.update { current ->
            if (!isCurrentAttempt(attempt)) return@update current
            clearVerification(current).copy(
                verificationState = VerificationState.CHECKING,
                alwaysOnEnabled = mode?.alwaysOnEnabled,
                lockdownEnabled = mode?.lockdownEnabled,
                networkTransport = route.snapshot.transport,
                networkFingerprint = route.snapshot.fingerprint,
                rxBytesPerSec = 0L,
                txBytesPerSec = 0L
            )
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val verification = coroutineContext.job
            val isCurrentVerification = {
                ownsVerification(attempt, request, verification) && networkMonitor.routes.value == route
            }
            if (!isCurrentVerification()) return@launch
            val profile = _telemetry.value.activeNode ?: return@launch
            verificationTransport(endpoint).use { transport ->
                val connectivity = runCatching { connectivityCheck.check(transport, ::observeHealth) }.getOrNull()
                val observation = connectivity?.observedAt ?: observeHealth()
                ensureActive()
                if (!isCurrentVerification()) return@launch
                if (connectivity?.reachable != true) {
                    if (!networkAvailable) {
                        waitForNetwork(isCurrentVerification)
                    } else {
                        onTunnelFailed(
                            attempt,
                            connectivity?.safeMessage ?: "No server passed the secure connection check",
                            isCurrentVerification,
                            observation
                        )
                    }
                    return@launch
                }
                val exit = runCatching { exitCountryVerifier.verifyExit(transport) }.getOrNull()
                if (!isCurrentVerification()) return@launch
                val country = exit?.countryCode
                val target = (attemptTarget as? ConnectionTarget.Country)?.code
                val matchesCountry = target == null || country == null || target == country
                val posture = if (matchesCountry) runCatching(vpnPostureProvider).getOrNull() else null
                val leak = if (matchesCountry) {
                    leakChecker.checkObserved(transport, posture, mode, connectivity.proxiedDnsResolved)
                } else {
                    null
                }

                tunnelMutex.withLock {
                    if (!isCurrentVerification() || currentNetworkGeneration() != observation.networkGeneration) return@withLock
                    val updated = recordProfileObservation(
                        profile, observation,
                        ProbeOutcome(true, connectivity.latencyMs, exitIp = exit?.exitIp, verifiedCountryCode = country)
                    ) ?: profile
                    if (!isCurrentVerification()) return@withLock
                    if (!matchesCountry) {
                        _telemetry.value = _telemetry.value.copy(activeNode = updated)
                        rejectEstablishedCandidateLocked(request, "Server exited in a different country")
                        return@withLock
                    }
                    if (SystemClock.elapsedRealtime() >= connectionDeadlineMs &&
                        _telemetry.value.connectionState == ConnectionState.CONNECTING
                    ) {
                        startNextCandidateLocked(request, "Connection timed out; try again")
                        return@withLock
                    }
                    runCatching { repository.setActiveProfile(updated.id) }
                    if (!isCurrentVerification()) return@withLock

                    val verificationState = when {
                        country.isNullOrBlank() -> VerificationState.INCONCLUSIVE
                        leak?.proxiedDnsResolved == true && leak.vpnDnsOnly == true &&
                            leak.dualStackRoutesPresent == true -> VerificationState.VERIFIED
                        else -> VerificationState.PARTIAL
                    }
                    val reconnectAttempt = maxOf(recoveryAttempts, _telemetry.value.reconnectAttempt)
                    deadlineJob?.cancel()
                    resetRecoveryState()
                    tunnel.verifiedRouteGeneration = route.generation.takeIf { verificationState == VerificationState.VERIFIED }
                    _telemetry.update { current ->
                        if (!isCurrentVerification()) return@update current
                        current.copy(
                            connectionState = ConnectionState.CONNECTED,
                            activeNode = updated,
                            lastError = null,
                            activeLatencyMs = connectivity.latencyMs ?: updated.latencyMs ?: -1,
                            exitIp = exit?.exitIp,
                            exitCountryCode = country,
                            exitCountryConfidence = if (country != null) CountryConfidence.VERIFIED else CountryConfidence.UNKNOWN,
                            socksReachable = true,
                            exitVerified = country != null,
                            proxiedDnsResolved = leak?.proxiedDnsResolved == true,
                            vpnDnsOnly = leak?.vpnDnsOnly,
                            dualStackRoutesPresent = leak?.dualStackRoutesPresent,
                            verificationState = verificationState,
                            lastErrorCategory = if (verificationState == VerificationState.PARTIAL) ErrorCategory.UNKNOWN
                                else ErrorCategory.NONE,
                            lastErrorTechnicalDetail = if (verificationState == VerificationState.PARTIAL) {
                                redactTechnicalDetail(leak?.detail, updated)
                            } else null,
                            isFailoverInProgress = false,
                            reconnectAttempt = reconnectAttempt,
                            maxReconnectAttempts = MAX_RECOVERY_ATTEMPTS
                        )
                    }
                    candidates = emptyList()
                    syncTrafficPollingLocked()
                }
            }
        }
        verificationJob?.cancel()
        verificationJob = job
        job.start()
    }

    private fun ownsVerification(attempt: Long, request: Long, job: Job): Boolean =
        verificationJob === job && !job.isCancelled && lastHandledFailureAttempt != attempt &&
            isCurrentAttempt(attempt) && isCurrentRequest(request)

    private suspend fun rejectEstablishedCandidateLocked(request: Long, message: String) {
        if (_telemetry.value.connectionState == ConnectionState.CONNECTING) {
            startNextCandidateLocked(request, message)
        } else {
            val classified = ErrorClassifier.classify(message, activeProfile = _telemetry.value.activeNode)
            beginRecoveryLocked(
                request,
                _telemetry.value.activeNode,
                message,
                classified,
                immediate = false
            )
        }
    }

    internal fun onTunnelFailed(attempt: Long, message: String) {
        onTunnelFailed(attempt, message, isCurrentVerification = null, observation = observeHealth())
    }

    @Synchronized
    private fun claimTunnelFailure(attempt: Long): Boolean {
        if (!isCurrentAttempt(attempt) || lastHandledFailureAttempt == attempt) return false
        lastHandledFailureAttempt = attempt
        core.retireEndpoint(attempt)
        return true
    }

    private fun onTunnelFailed(
        attempt: Long,
        message: String,
        isCurrentVerification: (() -> Boolean)?,
        observation: HealthObservationTime
    ) {
        if (isCurrentVerification == null && !claimTunnelFailure(attempt)) return
        scope.launch {
            tunnelMutex.withLock {
                if (!isCurrentAttempt(attempt)) return@withLock
                // A newer handoff can replace this verification without replacing the connection attempt.
                if (isCurrentVerification != null &&
                    (!isCurrentVerification() || !claimTunnelFailure(attempt))
                ) return@withLock
                verificationJob?.cancel()
                establishedTunnel = null
                if (intentionalDisconnect) return@withLock
                _telemetry.update { current ->
                    if (!isCurrentAttempt(attempt)) current
                    else current.copy(trafficPolicy = null, appliedExcludedAppCount = 0)
                }
                if (!networkAvailable && message != VPN_INTERFACE_FAILURE) {
                    enterWaitingForNetworkLocked()
                    return@withLock
                }
                val request = connectionRequests.get()
                val state = _telemetry.value.connectionState
                if (state != ConnectionState.CONNECTING &&
                    state != ConnectionState.CONNECTED &&
                    state != ConnectionState.RECONNECTING &&
                    state != ConnectionState.FAILOVER
                ) return@withLock

                val profile = _telemetry.value.activeNode
                val classified = ErrorClassifier.classify(message, activeProfile = profile)
                val category = classified.category.takeUnless { it == ErrorCategory.NONE } ?: ErrorCategory.UNKNOWN
                if (profile != null) recordProfileFailure(profile, category, classified.userMessage, observation)
                if (!isCurrentAttempt(attempt)) return@withLock

                if (state == ConnectionState.CONNECTING) {
                    if (attemptTarget is ConnectionTarget.Exact) {
                        deadlineJob?.cancel()
                        beginRecoveryLocked(request, profile, message, classified, immediate = false)
                        return@withLock
                    }
                    _telemetry.value = _telemetry.value.copy(
                        lastErrorCategory = category,
                        lastErrorTechnicalDetail = redactTechnicalDetail(
                            classified.technicalDetail ?: core.lastCoreError() ?: message,
                            profile
                        ),
                        verificationState = VerificationState.FAILED
                    )
                    startNextCandidateLocked(request, message)
                    return@withLock
                }

                lastRecoveryCategory = category
                lastRecoveryUserMessage = classified.userMessage
                lastRecoveryOriginalMessage = message
                lastRecoveryTechnicalDetail = core.lastCoreError() ?: classified.technicalDetail
                if (state == ConnectionState.FAILOVER && recoveryStartedAtMs > 0L) {
                    scheduleNextRecoveryLocked(request)
                } else {
                    beginRecoveryLocked(request, profile, message, classified, immediate = false)
                }
            }
        }
    }

    private suspend fun beginRecoveryLocked(
        request: Long,
        failedProfile: ServerProfileEntity?,
        message: String,
        classified: com.example.core.ClassifiedError,
        immediate: Boolean
    ) {
        if (!isCurrentRequest(request) || intentionalDisconnect) return
        establishedTunnel = null
        recoveryJob?.cancel()
        trafficStatsJob?.cancel()
        trafficStatsJob = null
        val newEpisode = recoveryStartedAtMs <= 0L
        if (newEpisode) {
            recoveryAttempts = 0
            recoveryStartedAtMs = SystemClock.elapsedRealtime().coerceAtLeast(1L)
            recoveryCandidates = emptyList()
            recoveryAttemptedIds.clear()
            recoveryCurrentProfile = null
            recoveryCurrentRetryPending = false
        }
        if (recoveryTimeoutJob?.isActive != true) {
            val remainingMs = (RECOVERY_WINDOW_MS -
                (SystemClock.elapsedRealtime() - recoveryStartedAtMs)).coerceAtLeast(0L)
            recoveryTimeoutJob = scope.launch {
                delay(remainingMs)
                tunnelMutex.withLock {
                    if (recoveryTimeoutJob !== coroutineContext.job) return@withLock
                    recoveryTimeoutJob = null
                    val state = _telemetry.value.connectionState
                    if (isCurrentRequest(request) && !intentionalDisconnect &&
                        recoveryStartedAtMs > 0L &&
                        (state == ConnectionState.FAILOVER || state == ConnectionState.RECONNECTING)
                    ) finishRecoveryLocked(request)
                }
            }
        }
        lastRecoveryCategory = classified.category.takeUnless { it == ErrorCategory.NONE } ?: ErrorCategory.UNKNOWN
        lastRecoveryUserMessage = classified.userMessage.ifBlank { message }
        lastRecoveryOriginalMessage = message
        lastRecoveryTechnicalDetail = core.lastCoreError() ?: classified.technicalDetail

        if (failedProfile != null && attemptTarget !is ConnectionTarget.Exact) {
            recoveryCurrentProfile = failedProfile
            recoveryCurrentRetryPending = isTransient(lastRecoveryCategory)
            if (!recoveryCurrentRetryPending) recoveryAttemptedIds += failedProfile.id
        }
        _telemetry.value = clearVerification(_telemetry.value).copy(
            connectionState = ConnectionState.FAILOVER,
            lastError = null,
            isFailoverInProgress = true,
            trafficPolicy = null,
            appliedExcludedAppCount = 0,
            rxBytesPerSec = 0L,
            txBytesPerSec = 0L,
            verificationState = VerificationState.CHECKING,
            reconnectAttempt = recoveryAttempts,
            maxReconnectAttempts = MAX_RECOVERY_ATTEMPTS
        )
        scheduleNextRecoveryLocked(request, if (immediate) 0L else null)
    }

    private suspend fun scheduleNextRecoveryLocked(request: Long, delayOverrideMs: Long? = null) {
        if (!isCurrentRequest(request) || intentionalDisconnect) return
        if (recoveryAttempts >= MAX_RECOVERY_ATTEMPTS) {
            finishRecoveryLocked(request)
            return
        }
        recoveryJob?.cancel()
        val pause = delayOverrideMs ?: recoveryDelayMs(recoveryAttempts + 1)
        recoveryJob = scope.launch {
            if (pause > 0L) delay(pause)
            tunnelMutex.withLock {
                recoveryJob = null
                if (!isCurrentRequest(request) || intentionalDisconnect) return@withLock
                if (!networkAvailable) {
                    enterWaitingForNetworkLocked()
                    return@withLock
                }
                if (SystemClock.elapsedRealtime() - recoveryStartedAtMs > RECOVERY_WINDOW_MS) {
                    finishRecoveryLocked(request)
                    return@withLock
                }
                val plan = try {
                    repository.withResolvedTarget(
                        attemptTarget, activeNetworkFingerprint(),
                        _telemetry.value.activeNode?.id ?: lastConnectCandidates.firstOrNull()?.id
                    ) { _, plan -> plan }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    finishRecoveryLocked(request, "Could not read settings")
                    return@withLock
                }
                if (!isCurrentRequest(request) || intentionalDisconnect) return@withLock
                if (plan is ConnectionTargetResolver.ExactUnavailable) {
                    finishRecoveryLocked(request, ConnectionTargetResolver.EXACT_UNAVAILABLE)
                    return@withLock
                }
                val ordered = (plan as? SelectionPlan.Candidates)?.ordered.orEmpty()
                val next = if (attemptTarget is ConnectionTarget.Exact) ordered.singleOrNull()
                else selectNextRankedRecoveryCandidate(ordered)
                if (SystemClock.elapsedRealtime() - recoveryStartedAtMs > RECOVERY_WINDOW_MS) {
                    finishRecoveryLocked(request)
                    return@withLock
                }
                if (next == null) {
                    finishRecoveryLocked(request)
                    return@withLock
                }
                recoveryAttempts += 1
                _telemetry.value = _telemetry.value.copy(
                    connectionState = ConnectionState.FAILOVER,
                    reconnectAttempt = recoveryAttempts,
                    maxReconnectAttempts = MAX_RECOVERY_ATTEMPTS,
                    isFailoverInProgress = true
                )
                if (!startProfileLocked(request, next, ConnectionState.FAILOVER)) {
                    val failed = ErrorClassifier.classify("Unable to start this server", activeProfile = next)
                    recordProfileFailure(next, failed.category, failed.userMessage, observeHealth())
                    lastRecoveryCategory = failed.category
                    lastRecoveryUserMessage = failed.userMessage
                    lastRecoveryOriginalMessage = "Unable to start this server"
                    lastRecoveryTechnicalDetail = core.lastCoreError() ?: failed.technicalDetail
                    scheduleNextRecoveryLocked(request)
                }
            }
        }
    }

    private fun selectNextRankedRecoveryCandidate(ordered: List<ServerProfileEntity>): ServerProfileEntity? {
        recoveryCandidates = ordered.filterNot { it.id in recoveryAttemptedIds }

        val currentRetry = if (recoveryCurrentRetryPending) {
            recoveryCurrentRetryPending = false
            val retryId = recoveryCurrentProfile?.id
            val eligibleRetry = retryId?.let { id -> recoveryCandidates.firstOrNull { it.id == id } }
            if (eligibleRetry == null) retryId?.let(recoveryAttemptedIds::add)
            eligibleRetry
        } else {
            null
        }
        val next = currentRetry ?: recoveryCandidates.firstOrNull()
        if (next != null) {
            recoveryAttemptedIds += next.id
            if (currentRetry != null) recoveryCurrentProfile = next
        }
        return next
    }

    private fun finishRecoveryLocked(request: Long, unavailable: String? = null) {
        if (!isCurrentRequest(request)) return
        recoveryJob?.cancel()
        recoveryJob = null
        val cutoff = attempts.incrementAndGet()
        core.stopCore(cutoff)
        stopService(cutoff)
        candidates = emptyList()
        val exactInterfaceFailure = lastRecoveryOriginalMessage == VPN_INTERFACE_FAILURE ||
            lastRecoveryUserMessage == VPN_INTERFACE_FAILURE ||
            _telemetry.value.lastError == VPN_INTERFACE_FAILURE
        val errorMessage = unavailable ?: if (exactInterfaceFailure) VPN_INTERFACE_FAILURE
        else lastRecoveryUserMessage.ifBlank { ErrorClassifier.userMessageFor(lastRecoveryCategory) }
        _telemetry.value = resetSessionTelemetry(_telemetry.value).copy(
            connectionState = ConnectionState.ERROR,
            lastError = errorMessage,
            lastErrorCategory = lastRecoveryCategory,
            lastErrorTechnicalDetail = if (unavailable != null) null else redactTechnicalDetail(
                lastRecoveryTechnicalDetail ?: lastRecoveryOriginalMessage,
                _telemetry.value.activeNode
            ),
            verificationState = VerificationState.FAILED,
            reconnectAttempt = recoveryAttempts,
            maxReconnectAttempts = MAX_RECOVERY_ATTEMPTS
        )
        establishedTunnel = null
        resetRecoveryState()
    }

    private fun enterWaitingForNetworkLocked() {
        recoveryJob?.cancel()
        recoveryJob = null
        verificationJob?.cancel()
        trafficStatsJob?.cancel()
        trafficStatsJob = null
        val mode = establishedTunnel?.let { runCatching(it.readMode).getOrNull() }
        val snapshot = networkMonitor.routes.value.snapshot
        _telemetry.value = clearVerification(_telemetry.value).copy(
            connectionState = ConnectionState.RECONNECTING,
            lastError = WAITING_FOR_NETWORK,
            lastErrorCategory = ErrorCategory.NO_INTERNET,
            lastErrorTechnicalDetail = null,
            isFailoverInProgress = false,
            alwaysOnEnabled = mode?.alwaysOnEnabled,
            lockdownEnabled = mode?.lockdownEnabled,
            networkTransport = snapshot.transport,
            networkFingerprint = snapshot.fingerprint,
            rxBytesPerSec = 0L,
            txBytesPerSec = 0L,
            verificationState = VerificationState.CHECKING,
            maxReconnectAttempts = MAX_RECOVERY_ATTEMPTS
        )
    }

    private fun waitForNetwork(isCurrentVerification: () -> Boolean) {
        scope.launch {
            tunnelMutex.withLock {
                if (!isCurrentVerification()) return@withLock
                enterWaitingForNetworkLocked()
            }
        }
    }

    private suspend fun onNetworkRoute(route: NetworkRoute) = tunnelMutex.withLock {
        if (route == lastNetworkRoute || route != networkMonitor.routes.value) return@withLock
        lastNetworkRoute = route
        if (intentionalDisconnect) return@withLock
        val state = _telemetry.value.connectionState
        if (!route.snapshot.available) {
            if (state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING ||
                state == ConnectionState.RECONNECTING || state == ConnectionState.FAILOVER
            ) enterWaitingForNetworkLocked()
        } else if (state == ConnectionState.RECONNECTING) {
            val profile = _telemetry.value.activeNode
            val classified = ErrorClassifier.classify(_telemetry.value.lastError, activeProfile = profile)
            beginRecoveryLocked(
                connectionRequests.get(), profile, _telemetry.value.lastError ?: WAITING_FOR_NETWORK,
                classified, immediate = true
            )
        } else if (state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING ||
            state == ConnectionState.FAILOVER
        ) {
            establishedTunnel?.let { runVerificationLocked(it, route) }
        }
    }

    internal fun onNetworkSnapshotForTest(snapshot: NetworkSnapshot) = networkMonitor.publishSnapshot(snapshot)

    fun setDetailsExpanded(expanded: Boolean) {
        detailsExpanded = expanded
        updateTrafficPolling()
    }

    fun setAppForegrounded(foregrounded: Boolean) {
        appForegrounded = foregrounded
        updateTrafficPolling(refreshMode = foregrounded)
    }

    private fun updateTrafficPolling(refreshMode: Boolean = false) {
        scope.launch {
            tunnelMutex.withLock {
                if (refreshMode) establishedTunnel?.let { tunnel ->
                    val mode = runCatching(tunnel.readMode).getOrNull()
                    _telemetry.update { current ->
                        if (!isCurrentAttempt(tunnel.attempt)) current
                        else current.copy(alwaysOnEnabled = mode?.alwaysOnEnabled, lockdownEnabled = mode?.lockdownEnabled)
                    }
                }
                syncTrafficPollingLocked()
            }
        }
    }

    private fun syncTrafficPollingLocked() {
        val shouldPoll = _telemetry.value.connectionState == ConnectionState.CONNECTED &&
            appForegrounded
        if (!shouldPoll) {
            trafficStatsJob?.cancel()
            trafficStatsJob = null
            return
        }
        if (trafficStatsJob?.isActive == true) return
        val attempt = attempts.get()
        trafficStatsJob = scope.launch {
            while (true) {
                val interval = if (detailsExpanded && appForegrounded) 1_000L else 2_000L
                delay(interval)
                val route = networkMonitor.routes.value
                val (rx, tx) = runCatching { trafficStats(attempt) }.getOrNull() ?: continue
                ensureActive()
                tunnelMutex.withLock {
                    if (trafficStatsJob !== coroutineContext.job || !isCurrentAttempt(attempt) ||
                        _telemetry.value.connectionState != ConnectionState.CONNECTED || !appForegrounded
                    ) return@launch
                    if (route != networkMonitor.routes.value) return@withLock
                    val rxDelta = (rx - lastTrafficRx).coerceAtLeast(0L)
                    val txDelta = (tx - lastTrafficTx).coerceAtLeast(0L)
                    lastTrafficRx = rx
                    lastTrafficTx = tx
                    val elapsed = SystemClock.elapsedRealtime()
                    val sampleIntervalMs =
                        (elapsed - lastTrafficSampleElapsedMs).coerceAtLeast(1L)
                    lastTrafficSampleElapsedMs = elapsed
                    val sessionStart = _telemetry.value.connectedAtElapsedMs
                    _telemetry.value = _telemetry.value.copy(
                        rxBytes = _telemetry.value.rxBytes + rxDelta,
                        txBytes = _telemetry.value.txBytes + txDelta,
                        rxBytesPerSec = rxDelta * 1_000L / sampleIntervalMs,
                        txBytesPerSec = txDelta * 1_000L / sampleIntervalMs,
                        sessionDurationMs = if (sessionStart > 0L) (elapsed - sessionStart).coerceAtLeast(0L) else 0L
                    )
                }
            }
        }
    }

    private fun resetTrafficBaseline() {
        lastTrafficRx = 0L
        lastTrafficTx = 0L
        lastTrafficSampleElapsedMs = 0L
    }

    private fun resetRecoveryState() {
        recoveryJob?.cancel()
        recoveryJob = null
        recoveryTimeoutJob?.cancel()
        recoveryTimeoutJob = null
        recoveryCandidates = emptyList()
        recoveryAttemptedIds.clear()
        recoveryCurrentProfile = null
        recoveryCurrentRetryPending = false
        recoveryAttempts = 0
        recoveryStartedAtMs = 0L
    }

    private fun activeNetworkFingerprint(): String =
        networkMonitor.sample().snapshot.fingerprint

    private fun isTransient(category: ErrorCategory): Boolean = when (category) {
        ErrorCategory.TIMEOUT,
        ErrorCategory.DNS_FAILURE,
        ErrorCategory.CONNECTION_REFUSED,
        ErrorCategory.NO_INTERNET,
        ErrorCategory.UNKNOWN -> true
        else -> false
    }

    private suspend fun recordProfileFailure(
        profile: ServerProfileEntity,
        category: ErrorCategory,
        safeMessage: String,
        observed: HealthObservationTime
    ) {
        val failed = recordProfileObservation(
            profile, observed, ProbeOutcome(false, errorCategory = category, errorMessage = safeMessage)
        ) ?: return
        if (_telemetry.value.activeNode?.id == profile.id) {
            _telemetry.value = _telemetry.value.copy(activeNode = failed)
        }
    }

    private suspend fun recordProfileObservation(
        profile: ServerProfileEntity,
        observed: HealthObservationTime,
        outcome: ProbeOutcome
    ): ServerProfileEntity? = try {
        val observation = ProfileHealthObservation(profile, observed, outcome, MeasurementType.TUNNEL_CONNECT)
        repository.recordProfileObservations(listOf(observation), ::currentNetworkGeneration).singleOrNull()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun redactTechnicalDetail(detail: String?, profile: ServerProfileEntity?): String? =
        detail?.takeIf { it.isNotBlank() }?.let { SensitiveDataRedactor.redact(it, activeProfile = profile) }

    private fun publishIdle(state: ConnectionState, error: String?) {
        establishedTunnel = null
        deadlineJob?.cancel()
        val current = _telemetry.value
        _telemetry.value = resetSessionTelemetry(current).copy(
            connectionState = state,
            activeNode = if (state == ConnectionState.DISCONNECTED) null else current.activeNode,
            lastError = error,
            activeLatencyMs = -1
        )
    }
    private fun publishConnectionFailure(message: String) {
        establishedTunnel = null
        val current = _telemetry.value
        val classified = ErrorClassifier.classify(message, activeProfile = current.activeNode)
        val category = current.lastErrorCategory.takeUnless { it == ErrorCategory.NONE }
            ?: classified.category.takeUnless { it == ErrorCategory.NONE }
            ?: ErrorCategory.UNKNOWN
        _telemetry.value = resetSessionTelemetry(current).copy(
            connectionState = ConnectionState.ERROR,
            lastError = if (message == VPN_INTERFACE_FAILURE) VPN_INTERFACE_FAILURE else classified.userMessage,
            lastErrorCategory = category,
            lastErrorTechnicalDetail = redactTechnicalDetail(
                classified.technicalDetail ?: message,
                current.activeNode
            ),
            verificationState = VerificationState.FAILED
        )
    }

    private fun resetSessionTelemetry(value: TunnelTelemetry): TunnelTelemetry = clearVerification(value).copy(
        connectedSinceMs = 0L,
        connectedAtElapsedMs = 0L,
        sessionDurationMs = 0L,
        rxBytes = 0L,
        txBytes = 0L,
        rxBytesPerSec = 0L,
        txBytesPerSec = 0L,
        activeLatencyMs = -1,
        networkTransport = "None",
        networkFingerprint = "offline",
        verificationState = VerificationState.IDLE,
        lastErrorCategory = ErrorCategory.NONE,
        lastErrorTechnicalDetail = null,
        isFailoverInProgress = false,
        trafficPolicy = null,
        appliedExcludedAppCount = 0,
        reconnectAttempt = 0,
        maxReconnectAttempts = 0
    )

    private fun clearVerification(value: TunnelTelemetry): TunnelTelemetry = value.copy(
        exitIp = null,
        exitCountryCode = null,
        exitCountryConfidence = CountryConfidence.UNKNOWN,
        socksReachable = false,
        exitVerified = false,
        proxiedDnsResolved = false,
        vpnDnsOnly = null,
        dualStackRoutesPresent = null,
        alwaysOnEnabled = null,
        lockdownEnabled = null
    )

    internal fun onAlwaysOnStart(): Job? {
        if (isTunnelActiveOrConnecting()) return null
        return scope.launch { startAlwaysOnIfIdle() }
    }

    internal suspend fun startAlwaysOnIfIdle(): Unit = tunnelMutex.withLock {
        if (isTunnelActiveOrConnecting()) return@withLock
        val request = currentRequestId()
        intentionalDisconnect = false
        synchronized(serviceLock) {
            if (serviceStartAttempt == NO_SERVICE) serviceStartAttempt = 0L
        }
        runCatching { repository.ensureMigrated() }
        val plan = try {
            repository.reconcilePendingRestore()
            startSelectedTargetLocked(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: RestoreReconciliationException) {
            failConnection(checkNotNull(failure.message))
            return@withLock
        } catch (_: Exception) {
            failConnection("Could not read settings")
            return@withLock
        }
        if (plan?.failureMessage != null && isCurrentRequest(request) && !isTunnelActiveOrConnecting()) {
            failConnection(if (plan is ConnectionTargetResolver.ExactUnavailable) ConnectionTargetResolver.EXACT_UNAVAILABLE
            else "No supported server is available")
        }
    }

    companion object {
        internal const val RESTORE_CONNECTED = "Disconnect before restoring a backup"
        private const val MAX_CONNECTION_ATTEMPTS = 5
        private const val MAX_RECOVERY_ATTEMPTS = 5
        private const val CONNECTION_TIMEOUT_MS = 25_000L
        private const val RECOVERY_WINDOW_MS = 35_000L
        private const val SERVICE_STOP_TIMEOUT_MS = 5_000L
        private const val NO_SERVICE = -1L
        private const val WAITING_FOR_NETWORK = "Waiting for network to reconnect…"
        private const val VPN_INTERFACE_FAILURE = "Unable to establish the VPN interface"
    }
}

