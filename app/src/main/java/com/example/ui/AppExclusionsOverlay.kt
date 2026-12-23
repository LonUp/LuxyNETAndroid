package com.example.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.InstalledAppCatalog
import com.example.i18n.BidiText
import com.example.i18n.Digits
import com.example.ui.theme.LocalLuxyColors
import com.example.ui.theme.LuxySnackbarHost
import java.util.Locale
import kotlinx.coroutines.CancellationException

@Composable
internal fun AppExclusionsOverlay(
    excludedPackages: Set<String>,
    pendingReconnect: Boolean,
    canReconnect: Boolean,
    snackbar: SnackbarHostState,
    onChange: (String, Boolean) -> Unit,
    onClear: () -> Unit,
    onReconnect: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val catalog = remember(context) { InstalledAppCatalog(context) }
    val excluded = remember(excludedPackages, context) { excludedPackages - context.packageName }
    val loaded by produceState<Result<List<InstalledAppCatalog.App>>?>(null, catalog) {
        value = try {
            Result.success(catalog.load(excluded))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    AppExclusionsContent(
        loaded, excluded, pendingReconnect, canReconnect, snackbar, catalog::icon,
        onChange, onClear, onReconnect, onBack
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppExclusionsContent(
    loaded: Result<List<InstalledAppCatalog.App>>?,
    excluded: Set<String>,
    pendingReconnect: Boolean,
    canReconnect: Boolean,
    snackbar: SnackbarHostState,
    loadIcon: suspend (String, Int) -> Bitmap?,
    onChange: (String, Boolean) -> Unit,
    onClear: () -> Unit,
    onReconnect: () -> Unit,
    onBack: () -> Unit
) {
    val colors = LocalLuxyColors.current
    val locale = LocalConfiguration.current.locales[0]
    var query by rememberSaveable { mutableStateOf("") }
    var showSystem by rememberSaveable { mutableStateOf(false) }
    val apps = remember(loaded, excluded, query, showSystem, locale) {
        loaded?.getOrNull()?.let { InstalledAppCatalog.visibleApps(it, excluded, query, showSystem, locale) }
    }

    BackHandler(onBack = onBack)
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.traffic_apps_title), Modifier.semantics { heading() }) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.traffic_apps_back))
                    }
                }
            )
        },
        snackbarHost = { LuxySnackbarHost(snackbar) },
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item("intro") {
                Text(stringResource(R.string.traffic_apps_note), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.traffic_apps_catalog_note),
                    modifier = Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            if (pendingReconnect) item("pending") { TrafficRulesPending(canReconnect, onReconnect) }
            item("selection") {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        stringResource(R.string.traffic_apps_selected, Digits.localize(excluded.size.toString(), locale.language)),
                        Modifier.weight(1f)
                    )
                    TextButton(onClick = onClear, enabled = excluded.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.traffic_apps_clear))
                    }
                }
            }
            item("search") {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.traffic_apps_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item("system") {
                TrafficRuleSwitch(stringResource(R.string.traffic_apps_system), showSystem, { showSystem = it })
            }
            if (apps.isNullOrEmpty()) {
                item("status") {
                    Text(
                        stringResource(when {
                            loaded == null -> R.string.traffic_apps_loading
                            apps == null -> R.string.traffic_apps_load_failed
                            else -> R.string.traffic_apps_empty
                        }),
                        modifier = Modifier.padding(vertical = 8.dp),
                        color = colors.onSurfaceVariant
                    )
                }
            } else {
                items(apps, key = { "app:${it.packageName}" }) { app ->
                    ExclusionRow(app, app.packageName in excluded, loadIcon, locale) { onChange(app.packageName, it) }
                }
            }
        }
    }
}

@Composable
private fun ExclusionRow(
    app: InstalledAppCatalog.App,
    checked: Boolean,
    loadIcon: suspend (String, Int) -> Bitmap?,
    locale: Locale,
    onChange: (Boolean) -> Unit
) {
    val pixels = with(LocalDensity.current) { 36.dp.roundToPx() }
    val icon by produceState<Bitmap?>(null, app, pixels) {
        value = app.label?.let { loadIcon(app.packageName, pixels) }
    }
    val image = remember(icon) { icon?.asImageBitmap() }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, role = Role.Checkbox, onValueChange = onChange)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (image == null) Icon(Icons.Outlined.Apps, null, Modifier.size(36.dp))
        else Image(image, null, Modifier.size(36.dp))
        Column(Modifier.weight(1f)) {
            Text(app.label ?: stringResource(R.string.traffic_apps_not_installed))
            Text(
                BidiText.isolateLtr(app.packageName, locale),
                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                color = LocalLuxyColors.current.onSurfaceVariant
            )
        }
        Checkbox(checked = checked, onCheckedChange = null)
    }
}
