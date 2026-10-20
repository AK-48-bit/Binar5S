package com.example.binar5s.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Shown instead of a value that is not known. Silently showing a stale number is never acceptable. */
const val DASH = "—"

fun formatTemperature(value: Int?, unit: String = "°C"): String =
    if (value == null) DASH else "%+d %s".format(value, unit)

fun formatVoltage(value: Float?): String =
    if (value == null) DASH else "%.1f В".format(value)

/**
 * Value without a unit, for cramped tables whose column header already says what it is.
 * On the work log screen this keeps six columns readable on a phone.
 */
fun formatTemperatureValue(value: Int?): String =
    if (value == null) DASH else "%+d".format(value)

/** Value without a unit. See [formatTemperatureValue]. */
fun formatVoltageValue(value: Float?): String =
    if (value == null) DASH else "%.1f".format(value)

fun formatWorkTime(hours: Int, minutes: Int): String = "%02d:%02d".format(hours, minutes)

fun formatClock(ms: Long): String =
    if (ms <= 0L) DASH else SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))

fun formatBool(value: Boolean?): String = when (value) {
    null -> DASH
    true -> "да"
    false -> "нет"
}

fun formatNumber(value: Int?): String = value?.toString() ?: DASH

@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
fun KeyValueRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}

/** A large numeric readout, as required for the control panel. */
@Composable
fun BigValue(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = label, style = MaterialTheme.typography.labelMedium)
        Text(text = value, style = MaterialTheme.typography.headlineSmall)
    }
}
