package com.example.ui

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.AppLogEntry
import com.example.data.model.LogCategory
import com.example.data.model.LogLevel
import com.example.i18n.BidiText
import com.example.i18n.Digits
import com.example.ui.theme.LocalLuxyColors
import com.example.ui.theme.LuxySnackbarHost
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
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            HomeToolHeading(stringResource(R.string.logs_title))
            Text(
                stringResource(R.string.logs_session_note),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (option in listOf(null) + LogCategory.entries) {
                    FilterChip(
                        selected = option == category, onClick = { category = option },
                        label = { Text(stringResource(option?.label ?: R.string.logs_all), maxLines = 1) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = colors.accentSoft,
                            selectedLabelColor = colors.primary
                        )
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    enabled = visible.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.accentSoft, contentColor = colors.primary
                    ),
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
                ) {
                    Icon(Icons.Outlined.ContentCopy, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.logs_copy))
                }
                OutlinedButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    enabled = entries.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onSurface),
                    onClick = { scope.launch { if (!onClear()) snackbar.showSnackbar(clearFailed) } }
                ) {
                    Icon(Icons.Outlined.Delete, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.logs_clear))
                }
            }
            Surface(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                shape = RoundedCornerShape(16.dp),
                color = colors.surface,
                border = BorderStroke(1.dp, colors.outlineVariant)
            ) {
                LazyColumn {
                    if (visible.isEmpty()) item("empty") {
                        Text(stringResource(R.string.logs_empty), Modifier.padding(14.dp), color = colors.onSurfaceVariant)
                    }
                    itemsIndexed(visible.asReversed(), key = { _, entry -> entry.sequence }) { index, entry ->
                        val timestamp = Digits.localize(date.format(Date(entry.timestampMs)), locale.language)
                        LogEntryRow(entry, BidiText.isolateLtr(timestamp, locale), BidiText.isolateLtr(entry.message, locale))
                        if (index < visible.lastIndex) {
                            HorizontalDivider(thickness = Dp.Hairline, color = colors.outlineVariant)
                        }
                    }
                }
            }
        }
        LuxySnackbarHost(snackbar)
    }
}

@Composable
private fun LogEntryRow(entry: AppLogEntry, timestamp: String, message: String) {
    val colors = LocalLuxyColors.current
    val level = stringResource(entry.level.label)
    val category = stringResource(entry.category.label)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(timestamp, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            Surface(
                modifier = Modifier.weight(1f, fill = false),
                color = colors.surfaceHigh,
                shape = CircleShape
            ) {
                Text(
                    "$level · $category",
                    Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (entry.level == LogLevel.ERROR || entry.level == LogLevel.WARN) colors.error else colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Text(
            text = message,
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = logFont, textDirection = TextDirection.Ltr),
            textAlign = TextAlign.Left
        )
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
