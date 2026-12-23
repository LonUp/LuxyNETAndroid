package com.example.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.example.R
import com.example.core.ConnectionTarget
import com.example.core.ConnectionTargetResolver
import com.example.core.CountryOption
import com.example.core.ServerCountryResolver
import com.example.core.hasVerifiedDiagnosticTunnel
import com.example.vpn.LuxyVpnTileService
import com.example.data.local.ServerProfileEntity
import com.example.data.model.ConnectionSourceSummary
import com.example.data.model.ConnectionState
import com.example.data.model.SourceType
import com.example.data.model.TunnelTelemetry
import com.example.i18n.Digits
import com.example.i18n.UiText
import com.example.ui.theme.LocalLuxyColors
import com.example.ui.theme.LuxySnackbarHost
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay

@Composable
fun LuxyVpnApp(
    viewModel: LuxyVpnViewModel,
    onRequestConnect: () -> Unit,
    onImportFile: () -> Unit,
    onExportBackup: (passphrase: String) -> Unit = {},
    onRequestRestoreBackup: () -> Unit = {},
    permissionPending: Boolean = false
) {
    // Home never redraws for traffic counters: only the slow-changing fields reach the orb screen,
    // and the expanded details card subscribes to the live flow itself.
    val homeTelemetry by viewModel.homeTelemetry.collectAsStateWithLifecycle()
    val state = homeTelemetry.connectionState
    val activeNode = homeTelemetry.activeNode
    val eligibleProfiles by viewModel.eligibleProfiles.collectAsStateWithLifecycle()
    val allProfiles by viewModel.allProfiles.collectAsStateWithLifecycle()
    val subscriptions by viewModel.subscriptions.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val networkFingerprint by viewModel.networkFingerprint.collectAsStateWithLifecycle()
    val pendingTargetSwitch by viewModel.pendingTargetSwitch.collectAsStateWithLifecycle()
    val sourceChangePendingReconnect by viewModel.sourceChangePendingReconnect.collectAsStateWithLifecycle()
    val importing by viewModel.isImporting.collectAsStateWithLifecycle()
    val selecting by viewModel.isSelectingFastestServer.collectAsStateWithLifecycle()
    val notice by viewModel.uiNotice.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val trafficSnackbar = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    val locale = LocalConfiguration.current.locales[0]
    val language = locale.language
    val emptyClipboard = stringResource(R.string.minimal_empty_clipboard)
    var showSubscriptions by rememberSaveable { mutableStateOf(false) }
    var showQrScanner by rememberSaveable { mutableStateOf(false) }
    var showAppExclusions by rememberSaveable { mutableStateOf(false) }
    var tool by rememberSaveable { mutableStateOf<HomeTool?>(null) }
    val showTrafficRules = tool == HomeTool.TRAFFIC_RULES
    val canManageSubscriptions = (state == ConnectionState.DISCONNECTED || state == ConnectionState.ERROR) &&
        !selecting && !permissionPending
    BackHandler(enabled = showSubscriptions) { showSubscriptions = false }
    if (showQrScanner) {
        QrScannerOverlay(
            enabled = canManageSubscriptions,
            onClose = { showQrScanner = false },
            onDecoded = viewModel::inspectQrImport,
            onConfirm = { consent, names, schedule -> viewModel.confirmQrImport(consent, names, schedule) }
        )
        return
    }
    LaunchedEffect(notice, language, showTrafficRules) {
        val message = notice ?: return@LaunchedEffect
        val host = if (showTrafficRules) trafficSnackbar else snackbar
        host.showSnackbar(UiText.translate(language, message), duration = SnackbarDuration.Long)
        if (viewModel.uiNotice.value == message) viewModel.clearUiNotice()
    }
    pendingTargetSwitch?.let { pending ->
        ServerTargetSwitchDialog(
            target = pending.target,
            profiles = allProfiles,
            onConfirm = { viewModel.confirmTargetSwitch() },
            onDismiss = viewModel::dismissTargetSwitch
        )
    }

    if (showAppExclusions) {
        val pending by viewModel.trafficRulesPendingReconnect.collectAsStateWithLifecycle()
        AppExclusionsOverlay(
            excludedPackages = settings.excludedAppPackages,
            pendingReconnect = pending,
            canReconnect = state == ConnectionState.CONNECTED,
            snackbar = trafficSnackbar,
            onChange = { name, excluded -> viewModel.setAppExcluded(name, excluded) },
            onClear = { viewModel.clearAppExclusions() },
            onReconnect = { viewModel.reconnectWithTrafficRules() },
            onBack = { showAppExclusions = false }
        )
        return
    }

    if (showSubscriptions) {
        val manualProfiles by viewModel.manualProfiles.collectAsStateWithLifecycle()
        val manualCounts by viewModel.manualCounts.collectAsStateWithLifecycle()
        val deletedBackups by viewModel.deletedBackups.collectAsStateWithLifecycle()
        val lastDeletedBatch by viewModel.lastDeletedBatch.collectAsStateWithLifecycle()
        val isRetesting by viewModel.isRetesting.collectAsStateWithLifecycle()
        val retestProgress by viewModel.retestProgress.collectAsStateWithLifecycle()
        val smartCleanupPlan by viewModel.smartCleanupPlan.collectAsStateWithLifecycle()
        val trashEntries by viewModel.trashEntries.collectAsStateWithLifecycle()
        val pageEligibleCounts = remember(subscriptions, eligibleProfiles) {
            buildMap {
                subscriptions.forEach { put(it.id, 0) }
                for (profile in eligibleProfiles) {
                    val id = profile.subscriptionId ?: continue
                    put(id, getOrDefault(id, 0) + 1)
                }
            }
        }
        val connectedSubId = if (state == ConnectionState.CONNECTED &&
            activeNode != null &&
            SourceType.parse(activeNode?.sourceType) == SourceType.SUBSCRIPTION
        ) activeNode?.subscriptionId else null
        val connectedIsManual = state == ConnectionState.CONNECTED &&
            activeNode != null &&
            SourceType.parse(activeNode?.sourceType) == SourceType.MANUAL
        SubscriptionsPage(
            subscriptions = subscriptions,
            managementEnabled = canManageSubscriptions,
            busy = importing,
            snackbar = snackbar,
            onHome = { showSubscriptions = false },
            onRefresh = viewModel::refreshSubscription,
            onSave = viewModel::saveSubscription,
            onDelete = viewModel::deleteSubscription,
            standaloneServerCount = manualCounts.total,
            onImportClipboard = {
                val text = clipboard.getText()?.text.orEmpty()
                if (text.isBlank()) viewModel.showNotice(emptyClipboard)
                else viewModel.importText(text)
            },
            onImportFile = onImportFile,
            onScanQr = { showQrScanner = true },
            onAddSubscriptionUrl = { url, name, schedule ->
                viewModel.importSubscriptionUrlAsync(url, name, schedule = schedule)
            },
            manualConfigsEnabled = settings.manualConfigsEnabledForConnection,
            manualProfiles = manualProfiles,
            manualCounts = manualCounts,
            deletedBackups = deletedBackups,
            lastDeletedBatch = lastDeletedBatch,
            isRetesting = isRetesting,
            retestProgress = retestProgress,
            connectedSubscriptionId = connectedSubId,
            connectedIsManual = connectedIsManual,
            sourceChangePendingReconnect = sourceChangePendingReconnect,
            onToggleSubscriptionSource = viewModel::setSubscriptionEnabledForConnection,
            onToggleManualSource = viewModel::setManualConfigsEnabledForConnection,
            onToggleProfileEnabled = viewModel::setProfileEnabled,
            onBulkSetEnabled = viewModel::setProfilesEnabled,
            onBulkDeleteManual = { ids -> viewModel.deleteManualProfiles(ids) },
            onBulkRetestManual = viewModel::retestProfiles,
            onCancelRetest = viewModel::cancelRetest,
            onRemoveDuplicates = viewModel::removeDuplicateManualProfiles,
            onRestoreBackup = viewModel::restoreBackupBatch,
            onClearLastDeletedBatch = viewModel::clearLastDeletedBatch,
            onReclassifyToManual = viewModel::reclassifyLegacyToManual,
            onSetManualCountry = viewModel::setManualCountry,
            onDetectCountries = viewModel::detectCountriesForProfiles,
            smartCleanupPlan = smartCleanupPlan,
            trashEntries = trashEntries,
            activeNodeId = activeNode?.id,
            eligibleCounts = pageEligibleCounts,
            onSetProfilePreferred = viewModel::setProfilePreferred,
            onMoveCleanupToTrash = viewModel::moveCleanupItemsToTrash,
            onRestoreTrash = viewModel::restoreTrashEntries,
            onPermanentlyDeleteTrash = viewModel::permanentlyDeleteTrashEntries,
            onExportBackup = onExportBackup,
            onRequestRestoreBackup = onRequestRestoreBackup,
            onDismissCleanupSuggestions = viewModel::dismissCleanupSuggestions,
            networkFingerprint = networkFingerprint,
            eligibleProfiles = eligibleProfiles,
            allProfiles = allProfiles,
            selectedProfileId = settings.selectedProfileId,
            targetSelectionEnabled = !importing && !permissionPending && state != ConnectionState.DISCONNECTING,
            onSelectExact = { viewModel.requestTarget(ConnectionTarget.Exact(it)) }
        )
        return
    }

    val selectedCountryCode = settings.selectedCountryCode
    val exactTarget = remember(settings.selectedProfileId, allProfiles, subscriptions, settings.manualConfigsEnabledForConnection) {
        settings.selectedProfileId?.let { id ->
            val profile = allProfiles.firstOrNull { it.id == id }
            ExactTargetDisplay(
                ConnectionTarget.Exact(id), profile,
                ConnectionTargetResolver.exactUnavailableReason(profile, subscriptions, settings.manualConfigsEnabledForConnection)
            )
        }
    }
    val sourceNames = remember(subscriptions) { subscriptions.associate { it.id to it.name } }
    val connectionSources by viewModel.connectionSources.collectAsStateWithLifecycle()
    val detailsExpanded by viewModel.detailsExpanded.collectAsStateWithLifecycle()
    val matchingCountsByCountry = remember(eligibleProfiles) {
        val now = System.currentTimeMillis()
        buildMap<String, Int> {
            for (profile in eligibleProfiles) {
                val code = ServerCountryResolver.effectiveCountryCode(profile, now) ?: continue
                put(code, getOrDefault(code, 0) + 1)
            }
        }
    }
    val availableCountries = remember(matchingCountsByCountry, locale) {
        ServerCountryResolver.countryOptions(matchingCountsByCountry.keys, locale)
    }
    val selectedCountry = remember(selectedCountryCode, availableCountries, locale) {
        selectedCountryCode?.let { code ->
            availableCountries.firstOrNull { it.code == code } ?: ServerCountryResolver.optionForCode(code, locale)
        }
    }
    val serverCount = when {
        exactTarget != null -> if (exactTarget.unavailable == null) 1 else 0
        selectedCountryCode != null -> matchingCountsByCountry[selectedCountryCode] ?: 0
        else -> eligibleProfiles.size
    }
    val context = LocalContext.current
    LaunchedEffect(serverCount > 0, language) { LuxyVpnTileService.requestRefresh(context) }
    MinimalHome(
        state = state,
        serverCount = serverCount,
        importing = importing,
        selecting = selecting,
        permissionPending = permissionPending,
        snackbar = snackbar,
        onConnect = onRequestConnect,
        onSubscriptions = { showSubscriptions = true },
        onSettings = { tool = HomeTool.MENU },
        selectedCountry = selectedCountry,
        availableCountries = availableCountries,
        countryCounts = matchingCountsByCountry,
        selectedCountryAvailable = selectedCountryCode == null || selectedCountryCode in matchingCountsByCountry,
        exactTarget = exactTarget,
        exactProfiles = eligibleProfiles,
        targetSourceNames = sourceNames,
        networkFingerprint = networkFingerprint,
        onSelectTarget = { viewModel.requestTarget(it) },
        enabledSourceCount = connectionSources.count { it.isEnabledForConnection },
        totalStoredCount = allProfiles.size,
        connectionSources = connectionSources,
        sourceChangePendingReconnect = sourceChangePendingReconnect,
        onToggleSubscriptionSource = viewModel::setSubscriptionEnabledForConnection,
        onToggleManualSource = viewModel::setManualConfigsEnabledForConnection,
        telemetry = homeTelemetry,
        telemetryFlow = viewModel.telemetry,
        detailsExpanded = detailsExpanded,
        onToggleDetailsExpanded = viewModel::toggleDetailsExpanded
    )
    when (tool) {
        HomeTool.MENU -> HomeToolsMenu(onSelect = { tool = it }, onDismiss = { tool = null })
        HomeTool.TRAFFIC_RULES -> {
            val pending by viewModel.trafficRulesPendingReconnect.collectAsStateWithLifecycle()
            TrafficRulesSheet(
                settings = settings,
                canReconnect = state == ConnectionState.CONNECTED,
                pendingReconnect = pending,
                snackbar = trafficSnackbar,
                onSelectMode = { viewModel.setDirectRoutingMode(it) },
                onBypassLan = { viewModel.setBypassLan(it) },
                onBlockAds = { viewModel.setBlockAds(it) },
                onManageExclusions = { showAppExclusions = true },
                onReconnect = { viewModel.reconnectWithTrafficRules() },
                onDismiss = { tool = null }
            )
        }
        HomeTool.DIAGNOSTICS -> DiagnosticsSheet(
            viewModel.diagnostics, homeTelemetry.hasVerifiedDiagnosticTunnel
        ) { tool = null }
        HomeTool.LOGS -> {
            val entries by viewModel.logConsole.entries.collectAsStateWithLifecycle()
            LogConsoleSheet(entries, viewModel.logConsole::formatForExport, viewModel::clearLogConsole) { tool = null }
        }
        null -> Unit
    }
}

/** One task per action: connect or manage subscriptions. No technical clutter. */
@Composable
internal fun MinimalHome(
    state: ConnectionState,
    serverCount: Int,
    importing: Boolean,
    selecting: Boolean,
    permissionPending: Boolean,
    snackbar: SnackbarHostState,
    onConnect: () -> Unit,
    onSubscriptions: (() -> Unit)? = null,
    onSettings: (() -> Unit)? = null,
    selectedCountry: CountryOption? = null,
    availableCountries: List<CountryOption> = emptyList(),
    selectedCountryAvailable: Boolean = true,
    exactTarget: ExactTargetDisplay? = null,
    exactProfiles: List<ServerProfileEntity> = emptyList(),
    targetSourceNames: Map<String, String> = emptyMap(),
    networkFingerprint: String = "",
    onSelectTarget: (ConnectionTarget) -> Unit = {},
    enabledSourceCount: Int = if (serverCount > 0) 1 else 0,
    totalStoredCount: Int = serverCount,
    connectionSources: List<ConnectionSourceSummary> = emptyList(),
    sourceChangePendingReconnect: Boolean = false,
    onToggleSubscriptionSource: (String, Boolean) -> Unit = { _, _ -> },
    onToggleManualSource: (Boolean) -> Unit = {},
    telemetry: TunnelTelemetry = TunnelTelemetry(),
    telemetryFlow: StateFlow<TunnelTelemetry>? = null,
    detailsExpanded: Boolean = false,
    onToggleDetailsExpanded: () -> Unit = {},
    errorTechnicalDetail: String? = telemetry.lastErrorTechnicalDetail,
    lastError: String? = telemetry.lastError,
    countryCounts: Map<String, Int> = emptyMap()
) {
    val colors = LocalLuxyColors.current
    val idle = state == ConnectionState.DISCONNECTED || state == ConnectionState.ERROR
    val locationEnabled = !importing && !permissionPending && state != ConnectionState.DISCONNECTING
    val connectEnabled = !importing && !permissionPending &&
        state != ConnectionState.DISCONNECTING &&
        ((serverCount > 0 && enabledSourceCount > 0) || !idle || selecting)
    var showLocationSheet by rememberSaveable { mutableStateOf(false) }
    var openExact by rememberSaveable { mutableStateOf(false) }
    var showSourcesSheet by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(locationEnabled) {
        if (!locationEnabled) showLocationSheet = false
    }
    val action = stringResource(
        when {
            selecting -> R.string.minimal_cancel
            state == ConnectionState.CONNECTED || state == ConnectionState.DISCONNECTING ->
                R.string.minimal_disconnect
            !idle && state != ConnectionState.DISCONNECTING -> R.string.minimal_cancel
            else -> R.string.minimal_connect
        }
    )
    val status = stringResource(
        when {
            importing -> R.string.minimal_importing
            permissionPending -> R.string.minimal_permission
            selecting -> R.string.minimal_selecting
            state == ConnectionState.CONNECTED -> R.string.minimal_connected
            state == ConnectionState.RECONNECTING -> R.string.minimal_reconnecting
            state == ConnectionState.FAILOVER -> R.string.minimal_failover
            state == ConnectionState.DISCONNECTING -> R.string.minimal_disconnecting
            !idle -> R.string.minimal_connecting
            state == ConnectionState.ERROR -> R.string.minimal_connection_failed
            else -> R.string.minimal_disconnected
        }
    )
    val statusColor = when {
        state == ConnectionState.CONNECTED || selecting || !idle -> colors.primary
        state == ConnectionState.ERROR -> colors.error
        else -> colors.onSurfaceVariant
    }
    val locale = LocalConfiguration.current.locales[0]
    val language = locale.language
    val localizedSources = Digits.localize(enabledSourceCount.toString(), language)
    val localizedConfigs = Digits.localize(serverCount.toString(), language)
    val sourcesLabel = if (enabledSourceCount == 1) {
        stringResource(R.string.minimal_sources_enabled_one, localizedSources)
    } else {
        stringResource(R.string.minimal_sources_enabled_many, localizedSources)
    }
    val configsLabel = when {
        selectedCountry != null && serverCount == 1 ->
            stringResource(R.string.minimal_configs_matching_one, localizedConfigs)
        selectedCountry != null ->
            stringResource(R.string.minimal_configs_matching_many, localizedConfigs)
        serverCount == 1 ->
            stringResource(R.string.minimal_configs_eligible_one, localizedConfigs)
        else ->
            stringResource(R.string.minimal_configs_eligible_many, localizedConfigs)
    }
    val orbBrush = remember(colors.primary) {
        Brush.verticalGradient(
            colors = listOf(
                lerp(colors.primary, Color.White, 0.14f),
                colors.primary,
                lerp(colors.primary, Color.Black, 0.08f)
            )
        )
    }

    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { LuxySnackbarHost(snackbar) }
    ) { insets ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
        ) {
            DottedGlobeBackdrop(
                dotColor = colors.onSurfaceVariant,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(220.dp)
            )
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 480.dp)
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.app_name),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineSmall,
                        color = colors.onBackground,
                        fontWeight = FontWeight.Bold
                    )
                    if (onSubscriptions != null) {
                        TextButton(
                            onClick = onSubscriptions,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.sub_title),
                                color = colors.primary,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    if (onSettings != null) {
                        Surface(
                            onClick = onSettings,
                            shape = CircleShape,
                            color = colors.surface,
                            border = BorderStroke(1.dp, colors.outlineVariant),
                            modifier = Modifier.size(48.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Tune,
                                    contentDescription = stringResource(R.string.home_tools),
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    val viewportHeight = maxHeight
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .heightIn(min = maxHeight),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Top
                    ) {

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .layout { measurable, constraints ->
                            val controls = measurable.measure(constraints)
                            // Balance against the viewport, not the expandable content below.
                            val freeSpace = (viewportHeight.roundToPx() - controls.height).coerceAtLeast(0)
                            val topSpace = freeSpace / 3
                            layout(controls.width, controls.height + topSpace) {
                                controls.placeRelative(0, topSpace)
                            }
                        }
                        .padding(top = 12.dp, bottom = 14.dp)
                ) {
                    Text(
                        text = status,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        color = statusColor,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = onConnect,
                        enabled = connectEnabled,
                        modifier = Modifier.size(148.dp),
                        shape = CircleShape,
                        contentPadding = PaddingValues(0.dp),
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (connectEnabled) {
                                lerp(colors.primary, Color.White, 0.25f).copy(alpha = 0.35f)
                            } else {
                                colors.outlineVariant
                            }
                        ),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.Transparent,
                            contentColor = colors.onPrimary,
                            disabledContainerColor = colors.surfaceContainer,
                            disabledContentColor = colors.onSurfaceVariant.copy(alpha = 0.5f)
                        )
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .then(
                                    if (connectEnabled) Modifier.background(orbBrush, CircleShape)
                                    else Modifier.background(colors.surfaceContainer, CircleShape)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (state == ConnectionState.CONNECTED) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(
                                        imageVector = Icons.Rounded.PowerSettingsNew,
                                        contentDescription = action,
                                        modifier = Modifier.size(36.dp)
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    ConnectionDurationText(
                                        connectedAtElapsedMs = telemetry.connectedAtElapsedMs,
                                        language = language,
                                        color = colors.onPrimary
                                    )
                                }
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.PowerSettingsNew,
                                    contentDescription = action,
                                    modifier = Modifier.size(44.dp)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = action,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onBackground
                    )
                    Spacer(Modifier.height(14.dp))
                    if (totalStoredCount > 0 || serverCount > 0 || selectedCountry != null || exactTarget != null) {
                        HomeTargetPill(selectedCountry, exactTarget, locationEnabled) {
                            openExact = false
                            showLocationSheet = true
                        }
                        if (exactTarget?.unavailable != null) {
                            UnavailableExactTarget(
                                exactTarget.unavailable, locationEnabled,
                                onAutomatic = { onSelectTarget(ConnectionTarget.Automatic) },
                                onBrowse = { openExact = true; showLocationSheet = true }
                            )
                        } else if (totalStoredCount > 0 && enabledSourceCount == 0) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.minimal_all_sources_disabled),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.error,
                                textAlign = TextAlign.Center
                            )
                            TextButton(
                                onClick = { showSourcesSheet = true },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.minimal_enable_source),
                                    color = colors.primary,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        } else if (selectedCountry != null && !selectedCountryAvailable) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.location_no_servers),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.error,
                                textAlign = TextAlign.Center
                            )
                        } else if (totalStoredCount > 0 && serverCount == 0) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.minimal_no_eligible_configs),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.error,
                                textAlign = TextAlign.Center
                            )
                        }
                    } else {
                        Text(
                            text = stringResource(R.string.minimal_start),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        if (onSubscriptions != null) {
                            Spacer(Modifier.height(4.dp))
                            TextButton(
                                onClick = onSubscriptions,
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.minimal_open_subscriptions),
                                    color = colors.primary,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                if (state == ConnectionState.ERROR && !lastError.isNullOrBlank() &&
                    !(exactTarget?.unavailable != null && lastError == ConnectionTargetResolver.EXACT_UNAVAILABLE)
                ) {
                    Spacer(Modifier.height(12.dp))
                    ConnectionErrorBanner(
                        errorMessage = lastError,
                        technicalDetail = errorTechnicalDetail
                    )
                }
                // Details stay one tap away on a live tunnel; the live traffic flow is only
                // collected inside the wrapper below, so the orb screen never redraws per tick.
                if (state == ConnectionState.CONNECTED) {
                    HomeConnectionDetailsCard(
                        telemetry = telemetry,
                        telemetryFlow = telemetryFlow,
                        expanded = detailsExpanded,
                        onToggleExpanded = onToggleDetailsExpanded,
                        language = language,
                        locale = locale
                    )
                }
                Spacer(Modifier.weight(1f))

                if (totalStoredCount == 0 && serverCount == 0) {
                    Row(
                        modifier = Modifier.padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Dns,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = colors.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.minimal_import_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                } else {
                    Surface(
                        onClick = { if (connectionSources.isNotEmpty()) showSourcesSheet = true },
                        enabled = connectionSources.isNotEmpty(),
                        shape = RoundedCornerShape(14.dp),
                        color = Color.Transparent,
                        modifier = Modifier.padding(bottom = 4.dp)
                    ) {
                        FlowRow(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                modifier = Modifier.align(Alignment.CenterVertically),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Layers,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = colors.onSurfaceVariant
                                )
                                Text(
                                    text = sourcesLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }
                            Text(
                                text = configsLabel,
                                modifier = Modifier.align(Alignment.CenterVertically),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
                    }
                }
            }
        }
    }
    if (showLocationSheet) {
        val selected = exactTarget?.target ?: ConnectionTarget.country(selectedCountry?.code)
        ServerTargetSheet(
            selected = selected,
            countries = availableCountries,
            counts = countryCounts,
            profiles = exactProfiles,
            sourceNames = targetSourceNames,
            networkFingerprint = networkFingerprint,
            openExact = openExact,
            onSelect = { target ->
                showLocationSheet = false
                if (target != selected) onSelectTarget(target)
            },
            onDismiss = { showLocationSheet = false }
        )
    }
    if (showSourcesSheet) {
        ConnectionSourcesSheet(
            sources = connectionSources,
            language = language,
            showNextConnectionNote = sourceChangePendingReconnect,
            onToggleSubscription = onToggleSubscriptionSource,
            onToggleManual = onToggleManualSource,
            onDismiss = { showSourcesSheet = false }
        )
    }
}

/**
 * Collects the live telemetry flow only while the card is expanded. When collapsed the caller's
 * static snapshot is used, so per-second traffic ticks never recompose Home.
 */
@Composable
private fun HomeConnectionDetailsCard(
    telemetry: TunnelTelemetry,
    telemetryFlow: StateFlow<TunnelTelemetry>?,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    language: String,
    locale: Locale
) {
    val snapshot = if (expanded && telemetryFlow != null) {
        val live by telemetryFlow.collectAsStateWithLifecycle()
        live
    } else telemetry
    ConnectionDetailsCard(
        telemetry = snapshot,
        expanded = expanded,
        onToggleExpanded = onToggleExpanded,
        language = language,
        locale = locale
    )
}

@Composable
private fun ConnectionDurationText(
    connectedAtElapsedMs: Long,
    language: String,
    color: Color
) {
    var nowElapsedMs by remember(connectedAtElapsedMs) {
        mutableLongStateOf(SystemClock.elapsedRealtime())
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, connectedAtElapsedMs) {
        if (connectedAtElapsedMs > 0L) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                nowElapsedMs = SystemClock.elapsedRealtime()
                delay(1_000L)
            }
        }
    }
    val duration = if (connectedAtElapsedMs <= 0L) {
        "00:00:00"
    } else {
        val totalSeconds = ((nowElapsedMs - connectedAtElapsedMs) / 1_000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }
    Text(
        text = Digits.localize(duration, language),
        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
        fontWeight = FontWeight.SemiBold,
        color = color
    )
}


@Composable
private fun DottedGlobeBackdrop(
    dotColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.clearAndSetSemantics {}) {
        val radius = minOf(size.width * 0.62f, size.height * 1.22f)
        val centerX = size.width * 0.5f
        val centerY = size.height + radius * 0.24f
        val dotRadius = 1.35.dp.toPx()
        val points = GlobeDots.points
        var i = 0
        while (i < points.size) {
            val nx = points[i]
            val ny = points[i + 1]
            val alpha = points[i + 2]
            val px = centerX + nx * radius
            val py = centerY + ny * radius
            if (py in 0f..size.height && px in 0f..size.width) {
                val bottomFade = ((size.height - py) / (size.height * 0.32f)).coerceIn(0f, 1f)
                val finalAlpha = alpha * bottomFade
                if (finalAlpha > 0.01f) {
                    drawCircle(
                        color = dotColor.copy(alpha = finalAlpha),
                        radius = dotRadius,
                        center = Offset(px, py)
                    )
                }
            }
            i += 3
        }
    }
}

private object GlobeDots {
    val points: FloatArray = buildPoints()

    private fun buildPoints(): FloatArray {
        val out = ArrayList<Float>(1800)
        val tilt = 18.0 * PI / 180.0
        val cosTilt = cos(tilt)
        val sinTilt = sin(tilt)
        var latDeg = -12
        while (latDeg <= 80) {
            val lat = latDeg * PI / 180.0
            val cosLat = cos(lat)
            val sinLat = sin(lat)
            val lonStep = if (latDeg >= 60) 8 else 5
            var lonDeg = -85
            while (lonDeg <= 85) {
                val lon = lonDeg * PI / 180.0
                val x = cosLat * sin(lon)
                val y0 = sinLat
                val z0 = cosLat * cos(lon)
                val y = y0 * cosTilt - z0 * sinTilt
                val z = y0 * sinTilt + z0 * cosTilt
                if (z > 0.08 && y > -0.15) {
                    val land = isLand(latDeg.toDouble(), lonDeg.toDouble())
                    val limb = sqrt(z).toFloat()
                    val alpha = if (land) 0.20f * limb else 0.045f * limb
                    out.add(x.toFloat())
                    out.add((-y).toFloat())
                    out.add(alpha)
                }
                lonDeg += lonStep
            }
            latDeg += 4
        }
        return out.toFloatArray()
    }

    private fun isLand(lat: Double, lon: Double): Boolean {
        // Simplified continent blobs centered on Europe/Africa/Asia/Americas for subtle dot density.
        val europe = inEllipse(lat, lon, 50.0, 14.0, 14.0, 22.0)
        val africa = inEllipse(lat, lon, 10.0, 18.0, 24.0, 22.0)
        val westAsia = inEllipse(lat, lon, 32.0, 48.0, 16.0, 20.0)
        val eastAsia = inEllipse(lat, lon, 42.0, 78.0, 20.0, 24.0)
        val northAmerica = inEllipse(lat, lon, 44.0, -68.0, 18.0, 22.0)
        val southAmerica = inEllipse(lat, lon, -8.0, -58.0, 18.0, 14.0)
        val greenland = inEllipse(lat, lon, 70.0, -38.0, 8.0, 14.0)
        return europe || africa || westAsia || eastAsia || northAmerica || southAmerica || greenland
    }

    private fun inEllipse(lat: Double, lon: Double, cLat: Double, cLon: Double, rLat: Double, rLon: Double): Boolean {
        val dLat = (lat - cLat) / rLat
        val dLon = (lon - cLon) / rLon
        return dLat * dLat + dLon * dLon <= 1.0
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConnectionSourcesSheet(
    sources: List<ConnectionSourceSummary>,
    language: String,
    showNextConnectionNote: Boolean,
    onToggleSubscription: (String, Boolean) -> Unit,
    onToggleManual: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalLuxyColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val useForConnectionLabel = stringResource(R.string.sources_use_for_connection)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surface,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { BottomSheetDefaults.DragHandle(color = colors.outline) }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.sources_sheet_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onBackground
                )
                Text(
                    text = stringResource(R.string.sources_sheet_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(sources, key = { it.id }) { source ->
                    val localizedCount = Digits.localize(source.totalCount.toString(), language)
                    val localizedEligibleCount = Digits.localize(source.eligibleCount.toString(), language)
                    val countText = if (source.eligibleCount != source.totalCount) {
                        stringResource(
                            R.string.sources_count_eligible,
                            localizedCount,
                            localizedEligibleCount
                        )
                    } else if (source.isManual) {
                        if (source.totalCount == 1) stringResource(R.string.manual_configs_count_one, localizedCount)
                        else stringResource(R.string.manual_configs_count_many, localizedCount)
                    } else {
                        stringResource(R.string.sub_servers, localizedCount)
                    }
                    val displayName = if (source.isManual) stringResource(R.string.manual_title) else source.name
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = colors.background,
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .background(colors.accentSoft, RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (source.isManual) Icons.Outlined.Folder else Icons.Outlined.Layers,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = displayName,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = countText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant
                                    )
                                    if (source.isConnected) {
                                        Text(
                                            text = "• ${stringResource(R.string.sources_connected)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.statusConnected
                                        )
                                    } else if (source.hasError) {
                                        Text(
                                            text = "• ${stringResource(R.string.sources_error)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.error
                                        )
                                    }
                                }
                            }
                            Switch(
                                checked = source.isEnabledForConnection,
                                onCheckedChange = { checked ->
                                    if (source.isManual) onToggleManual(checked)
                                    else onToggleSubscription(source.id, checked)
                                },
                                modifier = Modifier.semantics {
                                    contentDescription = "$displayName: $useForConnectionLabel"
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = colors.onPrimary,
                                    checkedTrackColor = colors.primary,
                                    uncheckedThumbColor = colors.onSurfaceVariant,
                                    uncheckedTrackColor = colors.surfaceContainer
                                )
                            )
                        }
                    }
                }
            }

            if (showNextConnectionNote) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(R.string.sources_changes_next_connection),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.primary
                    )
                }
            }
        }
    }
}
