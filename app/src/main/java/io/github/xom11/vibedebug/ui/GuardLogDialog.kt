package io.github.xom11.vibedebug.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import io.github.xom11.vibedebug.BuildConfig
import io.github.xom11.vibedebug.R
import io.github.xom11.vibedebug.data.GuardLog
import io.github.xom11.vibedebug.ui.theme.AppTheme
import io.github.xom11.vibedebug.ui.theme.MonoFont

@Composable
internal fun GuardLogDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val palette = AppTheme.palette
    val log = remember(context) { GuardLog(context) }
    var entries by remember(log) { mutableStateOf(emptyList<String>()) }
    var enabled by remember(log) { mutableStateOf(log.enabled) }
    var confirmClear by remember { mutableStateOf(false) }
    val legend = stringResource(R.string.guard_log_legend)
    val copied = stringResource(R.string.action_copied)
    DisposableEffect(log, LocalConfiguration.current) {
        val unsubscribe = log.observe { entries = log.entries(context) }
        entries = log.entries(context)
        onDispose(unsubscribe)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(max = LocalAdaptiveLayout.current.dialogMaxWidthDp.dp)
            .fillMaxWidth(0.94f).testTag("dialog_guard_log"),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        containerColor = palette.surface,
        titleContentColor = palette.text,
        textContentColor = palette.soft,
        title = { Text(stringResource(R.string.guard_log_title)) },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    SwitchRow(
                        title = stringResource(R.string.guard_log_record),
                        checked = enabled,
                        onChange = { enabled = it; log.enabled = it },
                    )
                }
                item {
                    Text(stringResource(R.string.guard_log_notice, GuardLog.LIMIT), fontSize = 13.sp)
                    Text(legend, fontSize = 12.sp, color = palette.mint)
                }
                if (entries.isEmpty()) item { Text(stringResource(R.string.guard_log_empty)) }
                items(entries) { entry ->
                    Column {
                        RowDivider()
                        Text(entry, fontFamily = MonoFont, fontSize = 12.sp, lineHeight = 18.sp)
                    }
                }
            }
        },
        dismissButton = {
            TextButton(enabled = entries.isNotEmpty(), onClick = { confirmClear = true }) {
                Text(stringResource(R.string.action_clear_all), color = palette.amber)
            }
        },
        confirmButton = {
            TextButton(enabled = entries.isNotEmpty(), onClick = {
                val report = "App Guard ${BuildConfig.VERSION_NAME}\n$legend\n" + entries.joinToString("\n")
                context.copyText("App Guard", report)
                context.showToast(copied)
            }) { Text(stringResource(R.string.action_copy)) }
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        },
    )
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = palette.surface,
            title = { Text(stringResource(R.string.guard_log_clear), color = palette.text) },
            confirmButton = {
                TextButton(onClick = { log.clear(); confirmClear = false }) {
                    Text(stringResource(R.string.action_clear_all), color = palette.amber)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}
