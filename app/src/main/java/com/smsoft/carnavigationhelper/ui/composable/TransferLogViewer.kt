package com.smsoft.carnavigationhelper.ui.composable

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.ui.sync.TransferLogRules

/**
 * The transfer log (debug): a row that opens the newest lines of TransferLog, with Refresh, Copy and Share. Closed by
 * default; the file is only read when the row is opened ([onLoad]) or refreshed.
 */
@OptIn(ExperimentalLayoutApi::class)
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
                .heightIn(min = 56.dp)
                .toggleable(value = open, role = Role.Button, onValueChange = { open = it })
                .semantics { stateDescription = stateText },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.sync_log_title))
                Text(
                    stringResource(R.string.sync_log_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(if (open) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, contentDescription = null)
        }
        if (open) {
            FlowRow(
                modifier = Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onLoad, modifier = Modifier.heightIn(min = 56.dp)) {
                    Text(stringResource(R.string.sync_log_refresh))
                }
                OutlinedButton(
                    onClick = { copyLog(context, TransferLogRules.text(lines)) },
                    enabled = lines.isNotEmpty(),
                    modifier = Modifier.heightIn(min = 56.dp),
                ) { Text(stringResource(R.string.sync_log_copy)) }
                OutlinedButton(
                    onClick = { shareLog(context, TransferLogRules.text(lines)) },
                    enabled = lines.isNotEmpty(),
                    modifier = Modifier.heightIn(min = 56.dp),
                ) { Text(stringResource(R.string.sync_log_share)) }
            }
            if (lines.isEmpty()) {
                Text(
                    stringResource(R.string.sync_log_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            } else {
                Text(
                    pluralStringResource(R.plurals.sync_log_lines, lines.size, lines.size),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                val vertical = rememberScrollState()
                // The newest line is the one that matters: the list opens at its end
                LaunchedEffect(lines) { vertical.scrollTo(vertical.maxValue) }
                Box(
                    Modifier
                        .padding(top = 4.dp)
                        .fillMaxWidth()
                        .heightIn(max = 280.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .verticalScroll(vertical)
                        .horizontalScroll(rememberScrollState())
                        .padding(12.dp),
                ) {
                    // A log is read line by line and compared by column: small fixed-width type, long lines scroll sideways
                    Text(
                        lines.joinToString("\n") { TransferLogRules.shortLine(it) },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        softWrap = false,
                    )
                }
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
