package com.example.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.annotation.StringRes
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.DiagnosticMode
import com.example.core.DiagnosticResult
import com.example.core.ServerCountryResolver
import com.example.i18n.BidiText
import com.example.i18n.Digits
import com.example.ui.theme.LocalLuxyColors
import java.text.NumberFormat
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
    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { HomeToolHeading(stringResource(R.string.diagnostics_title)) }
        items(DiagnosticMode.entries, key = { it.name }) { mode ->
            val vpn = mode == DiagnosticMode.VPN
            val running = state.running == mode
            Surface(color = LocalLuxyColors.current.surfaceContainer, shape = RoundedCornerShape(16.dp)) {
                Column(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        stringResource(if (vpn) R.string.diagnostics_vpn else R.string.diagnostics_direct),
                        Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        stringResource(if (vpn) R.string.diagnostics_vpn_note else R.string.diagnostics_direct_note),
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (vpn && !vpnAvailable && !running && state.results[mode] != DiagnosticResult.NoVerifiedTunnel) {
                        Text(stringResource(R.string.diagnostics_no_verified_tunnel), style = MaterialTheme.typography.bodyMedium)
                    }
                    if (running) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.diagnostics_cancel))
                        }
                    } else {
                        state.results[mode]?.let { DiagnosticsResult(it, vpn) }
                        TextButton(
                            onClick = { onRun(mode) },
                            enabled = state.running == null && (!vpn || vpnAvailable),
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text(stringResource(if (vpn) R.string.diagnostics_run_vpn else R.string.diagnostics_run_direct))
                        }
                    }
                }
            }
        }
        item { Text(stringResource(R.string.diagnostics_sample_note), style = MaterialTheme.typography.bodySmall) }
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
        style = MaterialTheme.typography.bodyMedium
    )
}

@Composable
private fun DiagnosticMetrics(measured: DiagnosticResult.Measured, vpn: Boolean) {
    val locale = LocalConfiguration.current.locales[0]
    fun isolatedNumber(number: String) = BidiText.isolateLtr(Digits.localize(number, locale.language), locale)
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(stringResource(R.string.diagnostics_latency, isolatedNumber(measured.latencyMs.toString())))
        if (vpn) {
            measured.exit?.exitIp?.let { Text(stringResource(R.string.diagnostics_exit_ip, BidiText.isolateLtr(it, locale))) }
            val country = measured.exit?.countryCode?.let { ServerCountryResolver.optionForCode(it, locale)?.name }
            Text(if (country != null) stringResource(R.string.diagnostics_exit_country, country)
                else stringResource(R.string.diagnostics_no_exit_country))
            val sample = measured.download
            if (sample == null) {
                Text(stringResource(R.string.diagnostics_no_sample))
            } else {
                val speed = String.format(Locale.ROOT, "%.2f", sample.megabitsPerSecond)
                val bytes = NumberFormat.getIntegerInstance(locale).format(sample.bytes)
                Text(stringResource(R.string.diagnostics_speed,
                    BidiText.isolateLtr("${Digits.localize(speed, locale.language)} Mbps", locale), isolatedNumber(bytes)))
            }
        }
    }
}
