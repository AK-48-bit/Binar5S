package com.example.binar5s.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.binar5s.R
import com.example.binar5s.log.StageRecord
import com.example.binar5s.protocol.HeaterStage
import com.example.binar5s.protocol.StageKind
import com.example.binar5s.session.BinarSession
import com.example.binar5s.ui.theme.Binar5STheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Journal of operating stages.
 *
 * One row per completed stay: when it began (local date and time), how long it lasted, and the
 * liquid temperature and supply voltage reported at its end. The list accumulates across app runs
 * because it is written to disk as each stage closes.
 *
 * The stage currently running is shown on top, marked as in progress, so the screen is useful
 * while the heater is working rather than only afterwards.
 */
@Composable
fun StageLogScreen(session: BinarSession) {
    val records by session.stageJournal.records.collectAsState()
    val current by session.stageJournal.current.collectAsState()
    // Clearing is irreversible, so it goes through the same confirmation as the exchange journal:
    // a stray tap must not cost a test run.
    var confirmClear by remember { mutableStateOf(false) }

    StageLogContent(
        records = records,
        current = current,
        onClear = { confirmClear = true },
    )

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.stagelog_clear_confirm_title)) },
            text = { Text(stringResource(R.string.stagelog_clear_confirm_text)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        session.stageJournal.clear()
                    },
                ) {
                    Text(stringResource(R.string.stagelog_clear))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

/** Stateless body, so the table can be previewed and reasoned about without a session. */
@Composable
fun StageLogContent(
    records: List<StageRecord>,
    current: StageRecord?,
    onClear: () -> Unit,
) {
    // Two-digit year and no units in the cells: the column headers already say what each column
    // is, and every character saved keeps the six columns readable on a phone.
    // (`onClear` only asks for confirmation; the dialog belongs to the stateful caller.)
    val dateFormat = remember { SimpleDateFormat("dd.MM.yy", Locale.getDefault()) }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.stagelog_count, records.size),
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(onClick = onClear) {
                Text(stringResource(R.string.stagelog_clear))
            }
        }

        TableHeader()

        if (records.isEmpty() && current == null) {
            Text(
                text = stringResource(R.string.stagelog_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }

        LazyColumn(modifier = Modifier.fillMaxWidth()) {
            // The stage in progress has no end readings yet; it is flagged rather than faked.
            current?.let { running ->
                item(key = "current") {
                    StageRow(
                        record = running,
                        dateFormat = dateFormat,
                        timeFormat = timeFormat,
                        inProgress = true,
                    )
                    HorizontalDivider()
                }
            }
            itemsIndexed(records, key = { index, record -> "$index-${record.startedAtMs}" }) { _, record ->
                StageRow(
                    record = record,
                    dateFormat = dateFormat,
                    timeFormat = timeFormat,
                    inProgress = false,
                )
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun TableHeader() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(vertical = 8.dp),
    ) {
        HeaderCell(stringResource(R.string.stagelog_col_date), 1.2f)
        HeaderCell(stringResource(R.string.stagelog_col_time), 1.0f)
        HeaderCell(stringResource(R.string.stagelog_col_stage), 1.8f)
        HeaderCell(stringResource(R.string.stagelog_col_duration), 1.0f)
        HeaderCell(stringResource(R.string.stagelog_col_liquid), 1.0f)
        HeaderCell(stringResource(R.string.stagelog_col_voltage), 1.0f)
    }
}

@Composable
private fun RowScope.HeaderCell(text: String, weight: Float) {
    Text(
        text = text,
        modifier = Modifier.weight(weight),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Start,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun StageRow(
    record: StageRecord,
    dateFormat: SimpleDateFormat,
    timeFormat: SimpleDateFormat,
    inProgress: Boolean,
) {
    val stage = remember(record.number, record.kind, record.power) {
        HeaterStage(record.number, record.kind, record.power)
    }
    val accent = if (inProgress) {
        MaterialTheme.colorScheme.primary
    } else {
        stageColor(record.kind)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BodyCell(dateFormat.format(Date(record.startedAtMs)), 1.2f)
        BodyCell(timeFormat.format(Date(record.startedAtMs)), 1.0f)
        Text(
            text = stageLabel(stage),
            modifier = Modifier.weight(1.8f),
            style = MaterialTheme.typography.bodySmall,
            color = accent,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        BodyCell(
            text = if (inProgress) {
                stringResource(R.string.stagelog_in_progress)
            } else {
                formatDuration(record.durationMs)
            },
            weight = 1.0f,
        )
        BodyCell(formatTemperatureValue(record.endLiquidTemp), 1.0f)
        BodyCell(formatVoltageValue(record.endVoltage), 1.0f)
    }
}

@Composable
private fun RowScope.BodyCell(
    text: String,
    weight: Float,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    Text(
        text = text,
        modifier = Modifier.weight(weight),
        style = MaterialTheme.typography.bodySmall,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** `mm:ss`, or `h:mm:ss` once past an hour. */
fun formatDuration(millis: Long): String {
    val totalSeconds = millis / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%02d:%02d".format(minutes, seconds)
    }
}

// ---------------------------------------------------------------------------
// Preview
// ---------------------------------------------------------------------------

/** Rows mirroring a real start-up cycle, plus the stage running right now. */
@Preview(name = "Work log", showBackground = true, heightDp = 700)
@Composable
private fun StageLogPreview() {
    val base = 1_763_000_000_000L
    Binar5STheme(dynamicColor = false) {
        StageLogContent(
            records = listOf(
                StageRecord(base, 12_000, 4, StageKind.COMPLETION, 0, 68, 13.5f, 0),
                StageRecord(base - 240_000, 240_000, 3, StageKind.RUNNING, 3, 68, 13.5f, 0),
                StageRecord(base - 420_000, 180_000, 14, StageKind.HEATING, 0, 50, 13.6f, 0),
                StageRecord(base - 480_000, 60_000, 13, StageKind.IGNITION, 0, 24, 12.6f, 0),
            ),
            current = StageRecord(base + 12_000, 0, 3, StageKind.RUNNING, 2, 70, 13.4f, 0),
            onClear = {},
        )
    }
}
