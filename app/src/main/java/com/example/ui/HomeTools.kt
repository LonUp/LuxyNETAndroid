package com.example.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.LocalLuxyColors

internal enum class HomeTool { MENU, TRAFFIC_RULES, DIAGNOSTICS, LOGS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeToolSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val colors = LocalLuxyColors.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.background,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = { BottomSheetDefaults.DragHandle(color = colors.outline) },
        content = content
    )
}

@Composable
internal fun HomeToolsMenu(onSelect: (HomeTool) -> Unit, onDismiss: () -> Unit) {
    HomeToolSheet(onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            HomeToolHeading(stringResource(R.string.home_tools))
            SheetNavigationCard(
                icon = Icons.Rounded.Tune,
                title = stringResource(R.string.traffic_rules_title),
                description = stringResource(R.string.home_tools_traffic_note),
                descriptionMaxLines = 1,
                onClick = { onSelect(HomeTool.TRAFFIC_RULES) }
            )
            SheetNavigationCard(
                icon = Icons.Rounded.Speed,
                title = stringResource(R.string.diagnostics_title),
                description = stringResource(R.string.home_tools_diagnostics_note),
                descriptionMaxLines = 1,
                onClick = { onSelect(HomeTool.DIAGNOSTICS) }
            )
            SheetNavigationCard(
                icon = Icons.AutoMirrored.Outlined.Article,
                title = stringResource(R.string.logs_title),
                description = stringResource(R.string.home_tools_logs_note),
                descriptionMaxLines = 1,
                onClick = { onSelect(HomeTool.LOGS) }
            )
        }
    }
}

@Composable
internal fun HomeToolHeading(title: String) {
    Text(
        text = title,
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        color = LocalLuxyColors.current.onBackground
    )
}
