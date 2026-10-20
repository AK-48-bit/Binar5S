package com.example.binar5s.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.binar5s.R
import com.example.binar5s.protocol.DeviceState
import com.example.binar5s.protocol.HeaterStage
import com.example.binar5s.protocol.StageKind
import com.example.binar5s.session.BinarSession
import com.example.binar5s.session.SessionPhase
import com.example.binar5s.session.SessionUiState
import com.example.binar5s.ui.theme.Binar5STheme

/**
 * Live readings panel.
 *
 * Ordered by importance: what the heater is doing right now comes first, then the temperatures.
 * The raw protocol bytes are still available but folded away, instead of competing with the
 * readings the way they used to.
 *
 * Note on the temperatures: the heater reports air and panel from the **same** sensor (`R8`), and
 * the vendor application assigns the one byte to both. They are therefore shown as a single tile
 * rather than pretending to be two independent probes.
 */
@Composable
fun PanelScreen(session: BinarSession) {
    val ui by session.ui.collectAsState()
    PanelContent(ui)
}

/** Stateless body, so it can be previewed and reasoned about without a session. */
@Composable
fun PanelContent(ui: SessionUiState) {
    var showDiagnostics by remember { mutableStateOf(false) }

    // A reading is only shown when it is fresh; a dash beats a stale number.
    val state: DeviceState? = if (ui.linkLost) null else ui.state

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ConnectionBar(ui) }

        if (ui.awaitingConfirmation) item { ConfirmationCard() }

        item { StageCard(state) }

        item {
            SectionCard(title = stringResource(R.string.panel_temperatures)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MetricTile(
                        label = stringResource(R.string.panel_temp_air_shared),
                        value = formatTemperature(state?.tempAir),
                        modifier = Modifier.weight(1f),
                    )
                    MetricTile(
                        label = stringResource(R.string.panel_temp_liquid),
                        value = formatTemperature(state?.tempLiquid),
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MetricTile(
                        label = stringResource(R.string.panel_voltage),
                        value = formatVoltage(state?.voltage),
                        modifier = Modifier.weight(1f),
                    )
                    MetricTile(
                        label = stringResource(R.string.panel_work_time),
                        value = state?.workTimeText ?: DASH,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    text = stringResource(
                        R.string.panel_warming_short,
                        formatBool(state?.warmingUp),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item { FaultCard(state) }

        item {
            DiagnosticsCard(
                state = state,
                expanded = showDiagnostics,
                onToggle = { showDiagnostics = !showDiagnostics },
            )
        }

        item {
            Text(
                text = stringResource(
                    if (ui.controlsEnabled) {
                        R.string.panel_read_only_note
                    } else {
                        R.string.panel_controls_disabled
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Link state and freshness, always visible at the top. */
@Composable
private fun ConnectionBar(ui: SessionUiState) {
    val (text, color) = when {
        ui.awaitingConfirmation ->
            stringResource(R.string.panel_awaiting_confirmation_short) to Color(0xFFF97316)

        ui.linkLost -> stringResource(R.string.panel_link_lost) to MaterialTheme.colorScheme.error
        ui.isOnline -> stringResource(R.string.panel_link_ok) to Color(0xFF166534)
        else -> ui.phaseText to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Dot(color)
        Text(text = text, style = MaterialTheme.typography.titleMedium, color = color)
        Text(
            text = formatClock(ui.lastStatusWallClockMs),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    ui.firmwareWarning?.let { warning ->
        Text(
            text = warning,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

/** The headline: what the heater is doing, colour coded. */
@Composable
private fun StageCard(state: DeviceState?) {
    val stage: HeaterStage? = remember(state?.stage, state?.mode) {
        val rawStage = state?.stage
        val rawMode = state?.mode
        if (rawStage == null || rawMode == null) null else HeaterStage.of(rawStage, rawMode)
    }
    val accent = stageColor(stage?.kind ?: StageKind.UNKNOWN)
    val animated by animateColorAsState(accent, label = "stageColor")

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = animated.copy(alpha = 0.12f)),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.panel_stage),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Dot(animated)
                Text(
                    text = stage?.let { stageLabel(it) } ?: DASH,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = animated,
                )
            }
            Text(
                text = stringResource(
                    R.string.panel_stage_raw,
                    formatNumber(state?.stage),
                    formatNumber(state?.mode),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FaultCard(state: DeviceState?) {
    SectionCard(title = stringResource(R.string.panel_fault)) {
        if (state?.hasFault != true) {
            Text(
                text = stringResource(R.string.panel_no_faults_short),
                color = Color(0xFF166534),
                style = MaterialTheme.typography.bodyLarge,
            )
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Dot(MaterialTheme.colorScheme.error)
                Text(
                    text = stringResource(R.string.panel_fault_code, state.faultCode ?: 0),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                text = stringResource(R.string.panel_fault_no_reference),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The raw protocol numbers, folded away by default. */
@Composable
private fun DiagnosticsCard(
    state: DeviceState?,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    SectionCard(title = stringResource(R.string.panel_diagnostics)) {
        TextButton(onClick = onToggle) {
            Text(
                stringResource(
                    if (expanded) {
                        R.string.panel_diagnostics_hide
                    } else {
                        R.string.panel_diagnostics_show
                    },
                ),
            )
        }
        if (expanded) {
            HorizontalDivider()
            KeyValueRow(stringResource(R.string.panel_raw_stage), formatNumber(state?.stage))
            KeyValueRow(stringResource(R.string.panel_raw_mode), formatNumber(state?.mode))
            KeyValueRow(
                stringResource(R.string.panel_raw_clock),
                formatNumber(state?.clockUnix?.toInt()),
            )
            KeyValueRow(stringResource(R.string.panel_raw_baudrate), formatNumber(state?.baudrate))
        }
    }
}

/** A small colour dot, tying a label to its colour. */
@Composable
private fun Dot(color: Color) {
    Box(
        modifier = Modifier
            .size(12.dp)
            .background(color = color, shape = CircleShape),
    )
}

/** Label above a large value. */
@Composable
private fun MetricTile(label: String, value: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/**
 * The heater withholds live values until the user authorises the connection on the BLE adapter:
 * until then every requested RAM slot comes back flagged `isEmpty`/`isWait`. That is a normal
 * waiting state, not a fault, so it gets its own explanation.
 */
@Composable
private fun ConfirmationCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
        ),
    ) {
        Text(
            text = stringResource(R.string.panel_awaiting_confirmation),
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

// ---------------------------------------------------------------------------
// Previews
// ---------------------------------------------------------------------------

/** Values copied from the recorded start-up cycle: burner running at medium power. */
@Preview(name = "Panel - running", showBackground = true)
@Composable
private fun PanelRunningPreview() {
    Binar5STheme(dynamicColor = false) {
        PanelContent(
            SessionUiState(
                phase = SessionPhase.ONLINE,
                state = DeviceState(
                    voltage = 13.6f,
                    tempAir = 47,
                    tempPanel = 47,
                    tempLiquid = 50,
                    workTimeMinutes = 3,
                    faultCode = 0,
                    stage = 3,
                    mode = 2,
                    warmingUp = true,
                    clockUnix = 1791966062L,
                    baudrate = 4,
                ),
                lastStatusWallClockMs = 1791966062000L,
            ),
        )
    }
}

/** The combination the heater reports when nothing is running. */
@Preview(name = "Panel - ready", showBackground = true)
@Composable
private fun PanelReadyPreview() {
    Binar5STheme(dynamicColor = false) {
        PanelContent(
            SessionUiState(
                phase = SessionPhase.ONLINE,
                state = DeviceState(
                    voltage = 14.2f,
                    tempAir = 69,
                    tempPanel = 69,
                    tempLiquid = 70,
                    workTimeMinutes = 0,
                    faultCode = 0,
                    stage = 0,
                    mode = 1,
                    warmingUp = true,
                    clockUnix = 1791966062L,
                    baudrate = 4,
                ),
                lastStatusWallClockMs = 1791966062000L,
            ),
        )
    }
}

/** Ignition, with a fault code present, to check the orange and red paths. */
@Preview(name = "Panel - fault", showBackground = true)
@Composable
private fun PanelFaultPreview() {
    Binar5STheme(dynamicColor = false) {
        PanelContent(
            SessionUiState(
                phase = SessionPhase.ONLINE,
                state = DeviceState(
                    voltage = 12.1f,
                    tempAir = 25,
                    tempPanel = 25,
                    tempLiquid = 24,
                    workTimeMinutes = 1,
                    faultCode = 12,
                    stage = 2,
                    mode = 3,
                    warmingUp = false,
                    clockUnix = 1791966062L,
                    baudrate = 4,
                ),
                lastStatusWallClockMs = 1791966062000L,
            ),
        )
    }
}
