package com.example.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.DiagnosticMode
import com.example.core.DiagnosticResult
import com.example.core.ServerCountryResolver
import com.example.i18n.BidiText
import com.example.i18n.Digits
import com.example.ui.theme.LocalLuxyColors
import java.util.Locale

@Composable
internal fun DiagnosticsSheet(
    session: DiagnosticsSession,
    vpnAvailable: Boolean,
    onDismiss: () -> Unit
) {
    val state by session.state.collectAsStateWithLifecycle()
    DisposableEffect(session) { onDispose { session.dismiss() } }
    HomeToolSheet(onDismiss = { session.dismiss(); onDismiss() }) {
        DiagnosticsContent(state, vpnAvailable, onRun = { session.run(it) }, onCancel = session::cancel)
    }
}

@Composable
internal fun DiagnosticsContent(
    state: DiagnosticsUiState,
    vpnAvailable: Boolean,
    onRun: (DiagnosticMode) -> Unit,
    onCancel: () -> Unit
) {
    val colors = LocalLuxyColors.current
    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { HomeToolHeading(stringResource(R.string.diagnostics_title)) }
        items(DiagnosticMode.entries, key = { it.name }) { mode ->
            val vpn = mode == DiagnosticMode.VPN
            val running = state.running == mode
            Surface(
                color = colors.surface,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, colors.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        stringResource(if (vpn) R.string.diagnostics_vpn else R.string.diagnostics_direct),
                        Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        stringResource(if (vpn) R.string.diagnostics_vpn_note else R.string.diagnostics_direct_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (vpn && !vpnAvailable && !running && state.results[mode] != DiagnosticResult.NoVerifiedTunnel) {
                        DiagnosticMessage(R.string.diagnostics_no_verified_tunnel)
                    }
                    if (running) {
                        val progressLabel = stringResource(R.string.diagnostics_running)
                        LinearProgressIndicator(
                            Modifier.fillMaxWidth().padding(vertical = 6.dp)
                                .semantics { contentDescription = progressLabel }
                        )
                        OutlinedButton(
                            onClick = onCancel,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            border = BorderStroke(1.dp, colors.outline),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onSurface)
                        ) {
                            Icon(Icons.Rounded.Close, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.diagnostics_cancel))
                        }
                    } else {
                        state.results[mode]?.let { DiagnosticsResult(it, vpn) }
                        FilledTonalButton(
                            onClick = { onRun(mode) },
                            enabled = state.running == null && (!vpn || vpnAvailable),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.accentSoft,
                                contentColor = colors.primary
                            )
                        ) {
                            Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(if (vpn) R.string.diagnostics_run_vpn else R.string.diagnostics_run_direct))
                        }
                    }
                }
            }
        }
        item {
            Text(
                stringResource(R.string.diagnostics_sample_note),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun DiagnosticsResult(result: DiagnosticResult, vpn: Boolean) {
    when (result) {
        is DiagnosticResult.Measured -> DiagnosticMetrics(result, vpn)
        DiagnosticResult.NoValidatedNetwork -> DiagnosticMessage(R.string.diagnostics_no_network)
        DiagnosticResult.NoVerifiedTunnel -> DiagnosticMessage(R.string.diagnostics_no_verified_tunnel)
        DiagnosticResult.RouteChanged -> DiagnosticMessage(R.string.diagnostics_route_changed)
        DiagnosticResult.Unreachable -> DiagnosticMessage(R.string.diagnostics_unreachable)
        DiagnosticResult.Cancelled -> DiagnosticMessage(R.string.diagnostics_cancelled)
    }
}

@Composable
private fun DiagnosticMessage(@StringRes message: Int) {
    Text(
        stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall,
        color = LocalLuxyColors.current.onSurfaceVariant
    )
}

@Composable
private fun DiagnosticMetrics(measured: DiagnosticResult.Measured, vpn: Boolean) {
    val locale = LocalConfiguration.current.locales[0]
    val latency = BidiText.isolateLtr(Digits.localize(measured.latencyMs.toString(), locale.language), locale)
    Column(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        HorizontalDivider(thickness = Dp.Hairline, color = LocalLuxyColors.current.outlineVariant)
        DiagnosticMetric(
            stringResource(R.string.diagnostics_latency),
            stringResource(R.string.diagnostics_latency_value, latency)
        )
        if (vpn) {
            measured.exit?.exitIp?.let { ip ->
                DiagnosticMetric(stringResource(R.string.diagnostics_exit_ip), BidiText.isolateLtr(ip, locale))
            }
            val country = measured.exit?.countryCode?.let { ServerCountryResolver.optionForCode(it, locale)?.name }
            DiagnosticMetric(
                stringResource(R.string.diagnostics_exit_country),
                country ?: stringResource(R.string.diagnostics_no_exit_country)
            )
            val speedValue = measured.download?.let { sample ->
                val speed = String.format(Locale.ROOT, "%.2f", sample.megabitsPerSecond)
                BidiText.isolateLtr("${Digits.localize(speed, locale.language)} Mbps", locale)
            } ?: stringResource(R.string.diagnostics_no_sample)
            DiagnosticMetric(stringResource(R.string.diagnostics_speed), speedValue)
        }
    }
}

@Composable
private fun DiagnosticMetric(label: String, value: String) {
    val colors = LocalLuxyColors.current
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Text(
            text = value,
            modifier = Modifier.weight(1.7f),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurface,
            textAlign = TextAlign.End
        )
    }
}
