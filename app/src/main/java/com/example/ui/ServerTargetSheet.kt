package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.ConfigIdentityLabel
import com.example.core.ConnectionTarget
import com.example.core.ConnectionTargetResolver.UnavailableReason
import com.example.core.CountryOption
import com.example.core.SensitiveDataRedactor
import com.example.core.ServerCountryResolver
import com.example.data.local.ServerProfileEntity
import com.example.data.model.HealthPolicy
import com.example.data.model.MeasurementType
import com.example.i18n.BidiText
import com.example.i18n.Digits
import com.example.ui.theme.LocalLuxyColors
import java.util.Locale

internal data class ExactTargetDisplay(
    val target: ConnectionTarget.Exact,
    val profile: ServerProfileEntity?,
    val unavailable: UnavailableReason?
)

@Composable
internal fun HomeTargetPill(
    country: CountryOption?,
    exact: ExactTargetDisplay?,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalLuxyColors.current
    val label = when {
        exact != null -> targetDisplayName(exact.profile)
        country != null -> country.name
        else -> stringResource(R.string.location_automatic)
    }
    val announcement = when {
        exact != null -> isolateTargetName(label)
        country != null -> listOf(country.flag, label).filter(String::isNotEmpty).joinToString(" ")
        else -> label
    }
    val description = stringResource(R.string.location_selector_cd, announcement)
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(999.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outline),
        modifier = Modifier.widthIn(max = 280.dp).heightIn(min = 48.dp)
            .semantics { contentDescription = description }
    ) {
        Row(
            Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (country?.flag?.isNotEmpty() == true && exact == null) {
                Text(country.flag, style = MaterialTheme.typography.bodyMedium)
            } else {
                Icon(
                    if (exact == null) Icons.Rounded.Public else Icons.Outlined.Dns,
                    contentDescription = null,
                    tint = if (enabled) colors.primary else colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            Text(
                label,
                modifier = Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                color = if (enabled) colors.onSurface else colors.onSurfaceVariant
            )
            Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun UnavailableExactTarget(
    reason: UnavailableReason,
    enabled: Boolean,
    onAutomatic: () -> Unit,
    onBrowse: () -> Unit
) {
    val colors = LocalLuxyColors.current
    val message = when (reason) {
        UnavailableReason.MISSING -> R.string.target_missing
        UnavailableReason.DISABLED -> R.string.target_disabled
        UnavailableReason.SOURCE_DISABLED -> R.string.target_source_disabled
        UnavailableReason.UNSUPPORTED -> R.string.target_unsupported
    }
    Text(
        stringResource(message),
        modifier = Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall,
        color = colors.error,
        textAlign = TextAlign.Center
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        TextButton(onClick = onAutomatic, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.target_use_automatic))
        }
        TextButton(onClick = onBrowse, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.target_pick_another))
        }
    }
}

@Composable
internal fun ServerTargetSwitchDialog(
    target: ConnectionTarget,
    profiles: List<ServerProfileEntity>,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalLuxyColors.current
    val locale = LocalConfiguration.current.locales[0]
    val name = when (target) {
        ConnectionTarget.Automatic -> stringResource(R.string.location_automatic)
        is ConnectionTarget.Country -> ServerCountryResolver.displayLabel(target.code, locale)
        is ConnectionTarget.Exact -> isolateTargetName(targetDisplayName(profiles.firstOrNull { it.id == target.profileId }))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        titleContentColor = colors.onBackground,
        textContentColor = colors.onSurfaceVariant,
        title = { Text(stringResource(R.string.location_switch_title)) },
        text = {
            Text(stringResource(R.string.location_switch_message, name), Modifier.verticalScroll(rememberScrollState()))
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.location_switch_confirm), color = colors.primary) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.minimal_cancel), color = colors.onSurfaceVariant) }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerTargetSheet(
    selected: ConnectionTarget,
    countries: List<CountryOption>,
    counts: Map<String, Int>,
    profiles: List<ServerProfileEntity>,
    sourceNames: Map<String, String>,
    networkFingerprint: String,
    openExact: Boolean,
    onSelect: (ConnectionTarget) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalLuxyColors.current
    val language = LocalConfiguration.current.locales[0].language
    var browsing by rememberSaveable { mutableStateOf(openExact) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.background,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { BottomSheetDefaults.DragHandle(color = colors.outline) }
    ) {
        if (browsing) {
            ExactServerList(
                profiles, sourceNames, (selected as? ConnectionTarget.Exact)?.profileId, networkFingerprint,
                onSelect = { onSelect(ConnectionTarget.Exact(it)) }, onBack = { browsing = false }
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                item("title") { TargetHeading(stringResource(R.string.location_sheet_title)) }
                item("automatic") {
                    TargetRow(selected == ConnectionTarget.Automatic, { onSelect(ConnectionTarget.Automatic) },
                        leading = { TargetIcon(exact = false) }) {
                        Text(stringResource(R.string.location_automatic), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.location_recommended), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (profiles.isNotEmpty()) item("exact") {
                    TargetRow(
                        selected = false,
                        onClick = { browsing = true },
                        leading = { TargetIcon(exact = true) },
                        trailing = {
                            Icon(
                                Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
                                Modifier.size(20.dp), tint = colors.onSurfaceVariant
                            )
                        }
                    ) {
                        Text(stringResource(R.string.target_exact_servers), style = MaterialTheme.typography.bodyLarge)
                    }
                }
                items(countries, key = { it.code }) { country ->
                    val target = ConnectionTarget.Country(country.code)
                    val count = counts[country.code]?.takeIf { it > 1 }?.let { Digits.localize(it.toString(), language) }
                    TargetRow(selected == target, { onSelect(target) }, leading = {
                        Text(country.flag, Modifier.widthIn(min = 36.dp).clearAndSetSemantics {}, fontSize = 20.sp)
                    }, trailing = {
                        if (count != null) {
                            val label = stringResource(R.string.minimal_configs_matching_many, count)
                            Text(
                                count, Modifier.clearAndSetSemantics { contentDescription = label },
                                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant
                            )
                        }
                    }) {
                        Text(country.name, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SubscriptionServerTargetSheet(
    profiles: List<ServerProfileEntity>,
    subscriptionNames: Map<String, String>,
    selectedProfileId: String?,
    networkFingerprint: String,
    enabledIds: Set<String>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalLuxyColors.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.background,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { BottomSheetDefaults.DragHandle(color = colors.outline) }
    ) {
        ExactServerList(profiles, subscriptionNames, selectedProfileId, networkFingerprint, onSelect, enabledIds)
    }
}

@Composable
private fun ExactServerList(
    profiles: List<ServerProfileEntity>,
    sourceNames: Map<String, String>,
    selectedId: String?,
    networkFingerprint: String,
    onSelect: (String) -> Unit,
    enabledIds: Set<String>? = null,
    onBack: (() -> Unit)? = null
) {
    val colors = LocalLuxyColors.current
    val locale = LocalConfiguration.current.locales[0]
    val manual = stringResource(R.string.manual_title)
    val locked = stringResource(R.string.target_locked_server)
    val unnamed = stringResource(R.string.target_unnamed_server)
    val searchLabel = stringResource(R.string.target_search)
    // Search only presentation fields. A query, subscription URL, or raw profile never enters saved state.
    var search by remember { mutableStateOf("") }
    val groups = remember(profiles, sourceNames, search, locale, manual, locked, unnamed) {
        val query = search.trim()
        profiles.filter { profile ->
            query.isEmpty() ||
                safeTargetName(profile, locked, unnamed).contains(query, ignoreCase = true) ||
                (profile.subscriptionId?.let(sourceNames::get)?.let(::safeUserLabel) ?: manual).contains(query, ignoreCase = true) ||
                ServerCountryResolver.effectiveCountryCode(profile)?.let { ServerCountryResolver.optionForCode(it, locale) }
                    ?.name?.contains(query, ignoreCase = true) == true
        }.groupBy { it.subscriptionId }
    }
    LazyColumn(
        Modifier.fillMaxWidth().imePadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item("search") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                                stringResource(R.string.target_back_to_location),
                                tint = colors.onSurfaceVariant
                            )
                        }
                    }
                    HomeToolHeading(stringResource(R.string.target_exact_servers))
                }
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text(searchLabel) },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    trailingIcon = {
                        if (search.isNotEmpty()) {
                            IconButton(onClick = { search = "" }) {
                                Icon(Icons.Rounded.Close, stringResource(R.string.target_clear_search))
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = searchLabel },
                    shape = RoundedCornerShape(14.dp),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = colors.surface,
                        unfocusedContainerColor = colors.surface,
                        focusedBorderColor = colors.primary.copy(alpha = 0.6f),
                        unfocusedBorderColor = colors.outlineVariant,
                        focusedLeadingIconColor = colors.onSurfaceVariant,
                        unfocusedLeadingIconColor = colors.onSurfaceVariant
                    )
                )
            }
        }
        if (groups.isEmpty()) item("empty") { TargetHeading(stringResource(R.string.target_no_matches)) }
        for ((sourceId, rows) in groups) {
            item(key = "source:${sourceId.orEmpty()}") {
                val name = if (sourceId == null) manual
                else sourceNames[sourceId]?.let(::safeUserLabel)?.takeIf(String::isNotBlank)
                    ?: stringResource(R.string.target_subscription_source)
                TargetHeading(name)
            }
            items(rows, key = { "server:${it.id}" }) { profile ->
                val country = remember(profile, locale) {
                    ServerCountryResolver.effectiveCountryCode(profile)?.let { ServerCountryResolver.optionForCode(it, locale) }
                }
                ExactServerCard(
                    profile = profile,
                    country = country,
                    locale = locale,
                    networkFingerprint = networkFingerprint,
                    selected = selectedId == profile.id,
                    enabled = enabledIds == null || profile.id in enabledIds,
                    onClick = { onSelect(profile.id) }
                )
            }
        }
    }
}

@Composable
private fun ExactServerCard(
    profile: ServerProfileEntity,
    country: CountryOption?,
    locale: Locale,
    networkFingerprint: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalLuxyColors.current
    val name = targetDisplayName(profile)
    val flaglessName = countryFlagPattern.replace(name, "").trim()
    val label = when {
        flaglessName.isBlank() -> country?.name ?: stringResource(R.string.target_unnamed_server)
        country != null && flaglessName.equals(country.code, ignoreCase = true) -> country.name
        else -> flaglessName
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().semantics { this.selected = selected },
        shape = RoundedCornerShape(14.dp),
        color = if (selected) lerp(colors.surface, colors.primary, 0.07f) else colors.surface,
        border = BorderStroke(1.dp, if (selected) colors.primary.copy(alpha = 0.65f) else colors.outlineVariant)
    ) {
        Column(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 7.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (country != null) {
                    Text(country.flag, fontSize = 18.sp)
                } else {
                    Icon(
                        Icons.Outlined.Dns, stringResource(R.string.manual_country_unknown),
                        Modifier.size(20.dp), tint = colors.onSurfaceVariant
                    )
                }
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = label,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (enabled) colors.onSurface else colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (profile.isPinned) {
                        Icon(
                            Icons.Rounded.Star, stringResource(R.string.manual_filter_preferred),
                            Modifier.size(16.dp), tint = colors.primary
                        )
                    }
                }
                if (enabled) {
                    HealthBadge(
                        HealthPolicy.effectiveHealthState(profile, currentNetworkFingerprint = networkFingerprint),
                        profile.latencyMs, locale.language,
                        modifier = Modifier.widthIn(max = 136.dp),
                        measurementType = MeasurementType.parse(profile.lastMeasurementType),
                        stale = HealthPolicy.isHealthStale(profile, currentNetworkFingerprint = networkFingerprint),
                        compact = true
                    )
                } else {
                    Surface(
                        modifier = Modifier.widthIn(max = 136.dp),
                        shape = CircleShape,
                        color = colors.surfaceContainer
                    ) {
                        Text(
                            stringResource(R.string.target_row_unavailable),
                            Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Text(
                text = BidiText.isolateLtr(ConfigIdentityLabel.shortLabel(profile), locale),
                modifier = Modifier.padding(start = 28.dp),
                style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TargetHeading(label: String) {
    Text(label, Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun TargetIcon(exact: Boolean) {
    val colors = LocalLuxyColors.current
    Box(Modifier.size(36.dp).background(colors.accentSoft, CircleShape), contentAlignment = Alignment.Center) {
        Icon(if (exact) Icons.Outlined.Dns else Icons.Rounded.Public, null, Modifier.size(20.dp), tint = colors.primary)
    }
}

@Composable
private fun TargetRow(
    selected: Boolean,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit = {},
    content: @Composable () -> Unit
) {
    val colors = LocalLuxyColors.current
    Surface(
        onClick = onClick, shape = RoundedCornerShape(14.dp),
        color = if (selected) lerp(colors.surface, colors.primary, 0.07f) else colors.surface,
        border = BorderStroke(1.dp, if (selected) colors.primary.copy(alpha = 0.65f) else colors.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            leading()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) { content() }
            trailing()
            if (selected) Icon(
                Icons.Rounded.Check, stringResource(R.string.location_selected_cd), Modifier.size(20.dp), tint = colors.primary
            )
        }
    }
}

@Composable
private fun targetDisplayName(profile: ServerProfileEntity?): String {
    val locked = stringResource(R.string.target_locked_server)
    val unnamed = stringResource(R.string.target_unnamed_server)
    return if (profile == null) stringResource(R.string.target_exact_server)
    else remember(profile, locked, unnamed) { safeTargetName(profile, locked, unnamed) }
}

private val targetLabelControls = Regex("[\\p{Cc}\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")
private val countryFlagPattern = Regex("[\\x{1F1E6}-\\x{1F1FF}]{2}")

private fun safeUserLabel(label: String): String = SensitiveDataRedactor.redact(label)
    .replace(targetLabelControls, " ").trim()

private fun safeTargetName(profile: ServerProfileEntity, locked: String, unnamed: String): String {
    val clean = profile.name.replace(targetLabelControls, " ").trim()
    val safe = if (profile.isLocked) SensitiveDataRedactor.redact(clean, profile, listOf(profile.port.toString()))
    else SensitiveDataRedactor.redact(clean, extraSecrets = listOf(profile.uuidOrPassword))
    if (profile.isLocked && (safe.isBlank() || safe != clean ||
            listOf(profile.address, profile.uuidOrPassword, profile.sni, profile.hostHeader, profile.port.toString())
                .any { clean.equals(it, ignoreCase = true) })
    ) return locked
    return safe.ifBlank { unnamed }
}

private fun isolateTargetName(name: String): String = "\u2068$name\u2069"
