package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.DirectRoutingMode
import com.example.data.model.StabilitySettings
import com.example.i18n.Digits
import com.example.ui.theme.LocalLuxyColors
import com.example.ui.theme.LuxySnackbarHost

@Composable
internal fun TrafficRulesSheet(
    settings: StabilitySettings,
    canReconnect: Boolean,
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
    HomeToolSheet(onDismiss) {
        Column {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item { HomeToolHeading(stringResource(R.string.traffic_rules_title)) }
                if (pendingReconnect) item {
                    TrafficRulesPending(canReconnect, onReconnect)
                }
                item {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = colors.surface,
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.selectableGroup()) {
                            DirectRoutingMode.entries.forEachIndexed { index, mode ->
                                if (index > 0) HorizontalDivider(thickness = Dp.Hairline, color = colors.outlineVariant)
                                val selected = mode == settings.directRoutingMode
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .selectable(selected, role = Role.RadioButton, onClick = { onSelectMode(mode) })
                                        .background(if (selected) colors.accentSoft else colors.surface)
                                        .padding(horizontal = 14.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        TrafficRuleLabel(stringResource(mode.title), stringResource(mode.description))
                                    }
                                    RadioButton(selected = selected, onClick = null)
                                }
                            }
                        }
                    }
                }
                item {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = colors.surface,
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 2.dp)) {
                            TrafficRuleSwitch(
                                stringResource(R.string.traffic_bypass_lan), settings.bypassLan, onBypassLan,
                                stringResource(R.string.traffic_bypass_lan_note)
                            )
                            HorizontalDivider(thickness = Dp.Hairline, color = colors.outlineVariant)
                            TrafficRuleSwitch(
                                stringResource(R.string.traffic_block_ads), settings.blockAds, onBlockAds,
                                stringResource(R.string.traffic_block_ads_note)
                            )
                        }
                    }
                }
                item {
                    SheetNavigationCard(
                        icon = Icons.Outlined.Apps,
                        title = stringResource(R.string.traffic_apps_title),
                        onClick = onManageExclusions,
                        badge = Digits.localize(settings.excludedAppPackages.size.toString(), language)
                    )
                    Text(
                        text = stringResource(R.string.traffic_apps_lockdown_note),
                        modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            LuxySnackbarHost(snackbar)
        }
    }
}

@Composable
internal fun TrafficRulesPending(canReconnect: Boolean, onReconnect: () -> Unit) {
    val colors = LocalLuxyColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.accentSoft,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.20f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.traffic_applies_next),
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall
            )
            if (canReconnect) {
                OutlinedButton(
                    onClick = onReconnect,
                    modifier = Modifier.heightIn(min = 48.dp),
                    border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.35f)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(stringResource(R.string.traffic_reconnect))
                }
            }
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
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = LocalLuxyColors.current.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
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
