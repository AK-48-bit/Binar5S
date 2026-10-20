package com.example.binar5s.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import com.example.binar5s.R
import com.example.binar5s.protocol.HeaterStage
import com.example.binar5s.protocol.StageKind

/**
 * Wording and colour for a stage.
 *
 * The names are the vendor application's own (`Control.setStage`), and the colours follow a fixed
 * scheme: heating is red, work is blue, ready is green, faults and blocking are orange.
 */
@Composable
fun stageLabel(stage: HeaterStage): String = when (stage.kind) {
    StageKind.RUNNING -> when (stage.power) {
        1 -> stringResource(R.string.stage_running_low)
        2 -> stringResource(R.string.stage_running_medium)
        3 -> stringResource(R.string.stage_running_high)
        else -> stringResource(R.string.stage_running)
    }

    StageKind.READY -> stringResource(R.string.stage_ready)
    StageKind.IGNITION -> stringResource(R.string.stage_ignition)
    StageKind.HEATING -> stringResource(R.string.stage_heating)
    StageKind.BLOWING -> stringResource(R.string.stage_blowing)
    StageKind.REFILL -> stringResource(R.string.stage_refill)
    StageKind.PUMP -> stringResource(R.string.stage_pump)
    StageKind.WAITING -> stringResource(R.string.stage_waiting)
    StageKind.COMPLETION -> stringResource(R.string.stage_completion)
    StageKind.STOPPED -> stringResource(R.string.stage_stopped)
    StageKind.ECO -> stringResource(R.string.stage_eco)
    StageKind.BLOCKED -> stringResource(R.string.stage_blocked)
    StageKind.UNKNOWN -> stringResource(R.string.stage_unknown)
}

/**
 * Colours taken from the vendor application's own palette, so the panel reads the same way as the
 * original: `#166534` green, `#1d4ed8` blue, `#f97316` orange. Red is the heating colour.
 */
fun stageColor(kind: StageKind): Color = when (kind) {
    StageKind.READY -> Color(0xFF166534)
    StageKind.RUNNING, StageKind.PUMP, StageKind.REFILL, StageKind.ECO -> Color(0xFF1D4ED8)
    StageKind.IGNITION, StageKind.HEATING -> Color(0xFFB91C1C)
    StageKind.BLOCKED, StageKind.UNKNOWN -> Color(0xFFF97316)
    StageKind.COMPLETION, StageKind.STOPPED, StageKind.WAITING, StageKind.BLOWING -> Color(0xFF475569)
}
