package com.example.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.DirectRoutingMode
import com.example.core.ServerCountryResolver
import com.example.data.model.ConnectionState
import com.example.data.model.StabilitySettings
import com.example.data.model.TunnelTelemetry
import com.example.i18n.Digits
import com.example.ui.theme.LocalLuxyColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrafficRulesSheet(
    settings: StabilitySettings,
    telemetry: TunnelTelemetry,
    pendingReconnect: Boolean,
    snackbar: SnackbarHostState,
    onSelectMode: (DirectRoutingMode) -> Unit,
    onBypassLan: (Boolean) -> Unit,
    onBlockAds: (Boolean) -> Unit,
    onManageExclusions: () -> Unit,
    onReconnect: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalLuxyColors.current
    val language = LocalConfiguration.current.locales[0].language
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surface,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { BottomSheetDefaults.DragHandle(color = colors.outline) }
    ) {
        Column {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    Text(
                        stringResource(R.string.traffic_rules_title),
                        Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge
                    )
                }
                if (pendingReconnect) item {
                    TrafficRulesPending(telemetry.connectionState == ConnectionState.CONNECTED, onReconnect)
                }
                item {
                    Column(Modifier.selectableGroup()) {
                        for (mode in DirectRoutingMode.entries) {
                            val selected = mode == settings.directRoutingMode
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .selectable(selected, role = Role.RadioButton, onClick = { onSelectMode(mode) })
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                RadioButton(selected = selected, onClick = null)
                                TrafficRuleLabel(stringResource(mode.title), stringResource(mode.description))
                            }
                        }
                    }
                }
                item {
                    HorizontalDivider(color = colors.outlineVariant)
                    TrafficRuleSwitch(
                        stringResource(R.string.traffic_bypass_lan), settings.bypassLan, onBypassLan,
                        stringResource(R.string.traffic_bypass_lan_note)
                    )
                    TrafficRuleSwitch(
                        stringResource(R.string.traffic_block_ads), settings.blockAds, onBlockAds,
                        stringResource(R.string.traffic_block_ads_note)
                    )
                }
                item {
                    TextButton(onClick = onManageExclusions, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.traffic_apps_entry,
                            Digits.localize(settings.excludedAppPackages.size.toString(), language)))
                    }
                    TrafficRuleLabel(stringResource(R.string.traffic_apps_note))
                }
                if (telemetry.trafficPolicy != null) item { ActiveTrafficRules(telemetry) }
            }
            SnackbarHost(snackbar)
        }
    }
}

@Composable
internal fun TrafficRulesPending(canReconnect: Boolean, onReconnect: () -> Unit) {
    Column {
        Text(
            stringResource(R.string.traffic_applies_next),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium
        )
        if (canReconnect) TextButton(onClick = onReconnect, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.traffic_reconnect))
        }
    }
}

@Composable
internal fun TrafficRuleSwitch(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    description: String? = null
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f)) { TrafficRuleLabel(label, description) }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun TrafficRuleLabel(label: String, description: String? = null) {
    Text(label, style = MaterialTheme.typography.bodyMedium)
    if (description != null) {
        Text(description, style = MaterialTheme.typography.bodySmall, color = LocalLuxyColors.current.onSurfaceVariant)
    }
}

@Composable
private fun ActiveTrafficRules(telemetry: TunnelTelemetry) {
    val policy = telemetry.trafficPolicy ?: return
    val locale = LocalConfiguration.current.locales[0]
    val domestic = policy.directCountry?.let { ServerCountryResolver.optionForCode(it, locale)?.name }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HorizontalDivider(color = LocalLuxyColors.current.outlineVariant)
        Text(
            stringResource(R.string.traffic_active_title),
            Modifier.semantics { heading() }.padding(top = 4.dp),
            style = MaterialTheme.typography.titleSmall
        )
        TrafficRuleLabel(stringResource(R.string.traffic_active_mode, stringResource(policy.directRoutingMode.title)))
        TrafficRuleLabel(
            if (domestic == null) stringResource(R.string.traffic_no_domestic)
            else stringResource(R.string.traffic_active_domestic, domestic)
        )
        TrafficRuleLabel(stringResource(R.string.traffic_active_switches,
            stringResource(if (policy.bypassLan) R.string.traffic_on else R.string.traffic_off),
            stringResource(if (policy.blockAds) R.string.traffic_on else R.string.traffic_off)))
        TrafficRuleLabel(stringResource(R.string.traffic_apps_applied,
            Digits.localize(telemetry.appliedExcludedAppCount.toString(), locale.language)))
        if (telemetry.lockdownEnabled == true) {
            TrafficRuleLabel(stringResource(R.string.traffic_lockdown_active))
        }
    }
}

private val DirectRoutingMode.title: Int
    get() = when (this) {
        DirectRoutingMode.AUTOMATIC -> R.string.traffic_automatic
        DirectRoutingMode.IRAN_DIRECT -> R.string.traffic_iran_direct
        DirectRoutingMode.PROXY_ALL -> R.string.traffic_proxy_all
    }

private val DirectRoutingMode.description: Int
    get() = when (this) {
        DirectRoutingMode.AUTOMATIC -> R.string.traffic_automatic_note
        DirectRoutingMode.IRAN_DIRECT -> R.string.traffic_iran_direct_note
        DirectRoutingMode.PROXY_ALL -> R.string.traffic_proxy_all_note
    }
