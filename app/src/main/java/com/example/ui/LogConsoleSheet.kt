package com.example.ui

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.AppLogEntry
import com.example.data.model.LogCategory
import com.example.data.model.LogLevel
import com.example.i18n.BidiText
import com.example.i18n.Digits
import com.example.ui.theme.LocalLuxyColors
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

private val logFont = FontFamily(Font(R.font.jetbrains_mono))

@Composable
internal fun LogConsoleSheet(
    entries: List<AppLogEntry>,
    formatExport: (List<AppLogEntry>, String) -> String,
    onClear: suspend () -> Boolean,
    onDismiss: () -> Unit
) {
    HomeToolSheet(onDismiss) { LogConsoleContent(entries, formatExport, onClear) }
}

@Composable
internal fun LogConsoleContent(
    entries: List<AppLogEntry>,
    formatExport: (List<AppLogEntry>, String) -> String,
    onClear: suspend () -> Boolean
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val header = stringResource(R.string.logs_export_header)
    val copied = stringResource(R.string.logs_copied)
    val clearFailed = stringResource(R.string.logs_clear_failed)
    val locale = LocalConfiguration.current.locales[0]
    val date = remember(locale) { DateFormat.getTimeInstance(DateFormat.MEDIUM, locale) }
    var category by rememberSaveable { mutableStateOf<LogCategory?>(null) }
    val visible = remember(entries, category) { entries.filter { category == null || it.category == category } }
    val colors = LocalLuxyColors.current
    Column {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item("controls") {
                HomeToolHeading(stringResource(R.string.logs_title))
                Text(stringResource(R.string.logs_session_note), style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (option in listOf(null) + LogCategory.entries) {
                        FilterChip(
                            selected = option == category, onClick = { category = option },
                            label = { Text(stringResource(option?.label ?: R.string.logs_all)) }
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        modifier = Modifier.heightIn(min = 48.dp), enabled = visible.isNotEmpty(),
                        onClick = {
                            scope.launch {
                                val clip = ClipData.newPlainText(header, formatExport(visible, header))
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    clip.description.extras = PersistableBundle().apply {
                                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                    }
                                }
                                clipboard.setClipEntry(ClipEntry(clip))
                                snackbar.showSnackbar(copied)
                            }
                        }
                    ) { Text(stringResource(R.string.logs_copy)) }
                    TextButton(
                        modifier = Modifier.heightIn(min = 48.dp), enabled = entries.isNotEmpty(),
                        onClick = { scope.launch { if (!onClear()) snackbar.showSnackbar(clearFailed) } }
                    ) { Text(stringResource(R.string.logs_clear)) }
                }
            }
            if (visible.isEmpty()) item("empty") {
                Text(stringResource(R.string.logs_empty), color = colors.onSurfaceVariant)
            }
            items(visible.asReversed(), key = { it.sequence }) { entry ->
                Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            BidiText.isolateLtr(Digits.localize(date.format(Date(entry.timestampMs)), locale.language), locale),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                        Surface(
                            color = colors.surfaceHigh,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                stringResource(entry.level.label), Modifier.padding(horizontal = 5.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (entry.level == LogLevel.ERROR || entry.level == LogLevel.WARN) colors.error else colors.primary
                            )
                        }
                        Text(stringResource(entry.category.label), style = MaterialTheme.typography.labelSmall)
                    }
                    Text(
                        BidiText.isolateLtr(entry.message, locale),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = logFont, textDirection = TextDirection.Ltr)
                    )
                }
            }
        }
        SnackbarHost(snackbar)
    }
}

private val LogCategory.label: Int
    get() = when (this) {
        LogCategory.TUNNEL -> R.string.logs_tunnel
        LogCategory.NETWORK -> R.string.logs_network
        LogCategory.SUBSCRIPTION -> R.string.logs_subscription
        LogCategory.CORE -> R.string.logs_core
        LogCategory.DIAGNOSTICS -> R.string.logs_diagnostics
    }

private val LogLevel.label: Int
    get() = when (this) {
        LogLevel.INFO -> R.string.logs_info
        LogLevel.WARN -> R.string.logs_warning
        LogLevel.ERROR -> R.string.logs_error
        LogLevel.RECOVERY -> R.string.logs_recovery
    }
