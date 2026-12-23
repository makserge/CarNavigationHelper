package com.smsoft.carnavigationhelper.ui.composable

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.ui.sync.TransferLogRules

/**
 * The transfer log (debug): a row that opens the newest lines of TransferLog, with Refresh, Copy and Share. Closed by
 * default; the file is only read when the row is opened ([onLoad]) or refreshed.
 */
@Composable
fun TransferLogViewer(lines: List<String>, onLoad: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(open) { if (open) onLoad() }
    val stateText = stringResource(if (open) R.string.sync_log_hide else R.string.sync_log_show)
    Column(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = SettingsDimens.RowMin)
                .toggleable(value = open, role = Role.Button, onValueChange = { open = it })
                .semantics { stateDescription = stateText }
                .padding(vertical = SettingsDimens.RowGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = SettingsDimens.TextEnd)) {
                Text(stringResource(R.string.sync_log_title), style = MaterialTheme.typography.bodyLarge)
                SettingsDescription(stringResource(R.string.sync_log_hint))
            }
            Icon(
                if (open) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier.padding(end = 4.dp),
            )
        }
        if (open) {
            ActionButtons {
                SettingsButton(text = stringResource(R.string.sync_log_refresh), onClick = onLoad)
                SettingsButton(
                    text = stringResource(R.string.sync_log_copy),
                    onClick = { copyLog(context, TransferLogRules.text(lines)) },
                    enabled = lines.isNotEmpty(),
                )
                SettingsButton(
                    text = stringResource(R.string.sync_log_share),
                    onClick = { shareLog(context, TransferLogRules.text(lines)) },
                    enabled = lines.isNotEmpty(),
                )
            }
            if (lines.isEmpty()) {
                StatusLine(stringResource(R.string.sync_log_empty), modifier = Modifier.padding(top = 4.dp))
            } else {
                StatusLine(
                    pluralStringResource(R.plurals.sync_log_lines, lines.size, lines.size),
                    modifier = Modifier.padding(top = 4.dp),
                )
                // A log is read line by line and compared by column: small fixed-width type, long lines scroll sideways
                LogBox(lines.map { TransferLogRules.shortLine(it) }, Modifier.padding(top = 4.dp))
            }
        }
    }
}

private fun copyLog(context: Context, text: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.sync_log_share_title), text))
    // Android 13+ shows its own "copied" note
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, R.string.sync_log_copied, Toast.LENGTH_SHORT).show()
    }
}

private fun shareLog(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.sync_log_share_title))
        .putExtra(Intent.EXTRA_TEXT, text)
    val chooser = Intent.createChooser(send, context.getString(R.string.sync_log_share_title))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    // A box without any app that takes text: nothing to open
    runCatching { context.startActivity(chooser) }
}
