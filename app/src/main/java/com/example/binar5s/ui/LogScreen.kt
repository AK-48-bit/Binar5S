package com.example.binar5s.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.example.binar5s.R
import com.example.binar5s.log.Diagnostics
import com.example.binar5s.log.Direction
import com.example.binar5s.log.LogEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Exchange journal.
 *
 * The in-memory list is for watching the exchange live; the buttons at the top are what makes a
 * remote field test workable — every line is already in a file on the device, and the file can be
 * shared or copied to Downloads without a cable.
 */
@Composable
fun LogScreen(diagnostics: Diagnostics) {
    val entries by diagnostics.exchange.entries.collectAsState()
    val stats by diagnostics.exchange.stats.collectAsState()
    var crcOnly by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val visible = if (crcOnly) entries.filter { it.crcError } else entries

    // Recomputed as the journal grows so the file size stays current. The in-memory list is
    // per-process, but the file survives restarts, so its size is shown explicitly.
    val fileInfo = remember(stats, entries.size) {
        val totalKb = diagnostics.totalSizeBytes() / 1024
        buildString {
            append(diagnostics.currentFile.absolutePath)
            // Both copies are shown: the internal one is authoritative, the mirrored one is what
            // a cable pull finds. Keeping only one of them on screen is what made a lost run
            // hard to explain.
            diagnostics.mirrorFile?.let { mirror ->
                append("\nкопия для adb pull: ").append(mirror.absolutePath)
            }
            append("\nфайлов: ").append(diagnostics.files().size)
            append(", всего ").append(totalKb).append(" КБ (сохраняется между запусками)")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.log_sent) + ": " + stats.sent +
                " · " + stringResource(R.string.log_received) + ": " + stats.received +
                " · " + stringResource(R.string.log_crc_errors) + ": " + stats.crcErrors,
            style = MaterialTheme.typography.bodyMedium,
        )

        // FlowRow, not Row: three long Russian labels do not fit on a 360 dp phone, and a plain
        // Row squeezed "Очистить" into a one-character-wide column. Wrapping is the honest fix.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = { shareLog(context, diagnostics) }) {
                Text(stringResource(R.string.log_share))
            }
            OutlinedButton(
                onClick = {
                    scope.launch {
                        val name = withContext(Dispatchers.IO) { diagnostics.exportToDownloads() }
                        val message = if (name != null) {
                            "Журнал сохранён в Загрузки: $name"
                        } else {
                            "Не удалось сохранить журнал в Загрузки"
                        }
                        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                    }
                },
            ) {
                Text(stringResource(R.string.log_export))
            }
            // Clearing is irreversible and used to destroy a whole field run on a stray tap,
            // so it now asks first.
            OutlinedButton(onClick = { confirmClear = true }) {
                Text(stringResource(R.string.log_clear))
            }
        }

        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text(stringResource(R.string.log_clear_confirm_title)) },
                text = { Text(stringResource(R.string.log_clear_confirm_text)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmClear = false
                            diagnostics.clear()
                        },
                    ) {
                        Text(stringResource(R.string.log_clear))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmClear = false }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                },
            )
        }

        Text(
            text = stringResource(R.string.log_path, fileInfo),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = crcOnly, onCheckedChange = { crcOnly = it })
            Text(text = stringResource(R.string.log_only_crc))
        }

        if (visible.isEmpty()) {
            Text(
                text = stringResource(R.string.log_empty),
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                items(visible.asReversed()) { entry -> LogRow(entry) }
            }
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        val direction = if (entry.direction == Direction.TX) "TX" else "RX"
        val crc = if (entry.crcError) "  CRC ERROR" else ""
        Text(
            text = "${formatClock(entry.timeMs)}  $direction$crc",
            style = MaterialTheme.typography.labelSmall,
            color = if (entry.crcError) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Text(
            text = entry.hex,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = entry.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Hands every log file to another app, so a test run can be sent without a cable. */
private fun shareLog(context: Context, diagnostics: Diagnostics) {
    val files = diagnostics.files()
    if (files.isEmpty()) {
        Toast.makeText(context, "Журнал пуст", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        val authority = "${context.packageName}.fileprovider"
        val uris = ArrayList(
            files.map { FileProvider.getUriForFile(context, authority, it) },
        )
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "text/plain"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            putExtra(Intent.EXTRA_SUBJECT, "Binar-5S: журнал обмена")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Отправить журнал"))
    }.onFailure {
        Toast.makeText(context, "Не удалось поделиться журналом: ${it.message}", Toast.LENGTH_LONG)
            .show()
    }
}
