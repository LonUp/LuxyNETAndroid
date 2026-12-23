package com.example.ui.theme

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R

@Composable
internal fun LuxySnackbarHost(state: SnackbarHostState) {
    val shape = RoundedCornerShape(14.dp)
    SnackbarHost(state) { data ->
        val actionLabel = data.visuals.actionLabel
        Snackbar(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .border(1.dp, Color(0xFF2C2C32), shape),
            shape = shape,
            containerColor = Color(0xFF1C1C20),
            contentColor = Color(0xFFF2F2F5),
            action = if (actionLabel != null) {
                {
                    TextButton(
                        onClick = data::performAction,
                        colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFE2B46B))
                    ) { Text(actionLabel) }
                }
            } else null,
            dismissAction = if (data.visuals.withDismissAction) {
                {
                    IconButton(onClick = data::dismiss) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.snackbar_dismiss))
                    }
                }
            } else null
        ) { Text(data.visuals.message) }
    }
}
