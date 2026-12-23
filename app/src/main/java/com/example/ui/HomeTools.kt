package com.example.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.LocalLuxyColors

internal enum class HomeTool { MENU, DIAGNOSTICS, LOGS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeToolSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val colors = LocalLuxyColors.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surface,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { BottomSheetDefaults.DragHandle(color = colors.outline) },
        content = content
    )
}

@Composable
internal fun HomeToolsMenu(onSelect: (HomeTool) -> Unit, onDismiss: () -> Unit) {
    HomeToolSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            HomeToolHeading(stringResource(R.string.home_tools))
            ConnectionToolLinks({ onSelect(HomeTool.DIAGNOSTICS) }, { onSelect(HomeTool.LOGS) })
        }
    }
}

@Composable
internal fun HomeToolHeading(title: String) {
    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
}

@Composable
internal fun ConnectionToolLinks(onDiagnostics: (() -> Unit)?, onLogs: (() -> Unit)?) {
    if (onDiagnostics == null && onLogs == null) return
    FlowRow {
        if (onDiagnostics != null) TextButton(onClick = onDiagnostics, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.diagnostics_title))
        }
        if (onLogs != null) TextButton(onClick = onLogs, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.logs_title))
        }
    }
}
