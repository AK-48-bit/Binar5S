package com.example.binar5s.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.binar5s.R
import com.example.binar5s.protocol.SetupData
import com.example.binar5s.session.BinarSession

/**
 * Settings screen. Read only in this build: the parameter numbers for the writable setup fields
 * are not known until the HCI dump stage has been carried out, so nothing is written to the
 * heater.
 */
@Composable
fun SettingsScreen(session: BinarSession) {
    val ui by session.ui.collectAsState()
    val setup = ui.setup

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { session.requestSetup() },
                    enabled = ui.isOnline,
                ) {
                    Text(stringResource(R.string.settings_read))
                }
                OutlinedButton(
                    onClick = { session.requestTimers() },
                    enabled = ui.isOnline,
                ) {
                    Text("Читать таймеры")
                }
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { session.startParameterSweep() },
                    enabled = ui.isOnline && !ui.sweepRunning,
                ) {
                    Text(stringResource(R.string.settings_sweep))
                }
                ui.sweepProgress?.let { progress ->
                    Text(
                        text = progress,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
        }

        item {
            Text(
                text = stringResource(R.string.settings_sweep_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        item {
            Text(
                text = stringResource(R.string.settings_read_only_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (setup == null) {
            item {
                Text(
                    text = stringResource(R.string.settings_not_read),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            if (!setup.isBinar5s) {
                item {
                    Text(
                        text = stringResource(R.string.settings_device_mismatch),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            item { SetupContent(setup) }
        }
    }
}

@Composable
private fun SetupContent(setup: SetupData) {
    SectionCard(title = "Тип прибора") {
        KeyValueRow("deviceType [2]", "${setup.deviceType} (${deviceTypeName(setup.deviceType)})")
    }

    SectionCard(title = "Время работы") {
        KeyValueRow("Дни [3]", setup.workDays.toString())
        KeyValueRow("Часы [4]", setup.workHours.toString())
        KeyValueRow("Минуты [5]", setup.workMinutes.toString())
        KeyValueRow("Без ограничения времени [6]", formatBool(setup.noTimeLimit))
    }

    SectionCard(title = "Прогрев") {
        KeyValueRow("Прогрев автоматический [7]", formatBool(setup.warmAuto))
        KeyValueRow("Прогрев ручной [8]", formatBool(setup.warmManual))
        KeyValueRow("Уставка прогрева [9]", formatTemperature(setup.warmSetpoint))
        KeyValueRow("Уставка предпускового подогрева [10]", formatTemperature(setup.preheatSetpoint))
    }

    SectionCard(title = "Насос и котёл") {
        KeyValueRow("Насос в режиме ожидания [11]", formatBool(setup.pumpIdle))
        KeyValueRow("Насос при работающем двигателе [12]", formatBool(setup.pumpEngine))
        KeyValueRow("Включение котла [13]", formatBool(setup.boilerEnabled))
        KeyValueRow("Уставка температуры котла [14]", formatTemperature(setup.boilerSetpoint))
    }

    SectionCard(title = "Отображение") {
        KeyValueRow("Цельсий / Фаренгейт [16]", if (setup.celsius) "C" else "F")
        KeyValueRow("12-часовой формат [17]", formatBool(setup.hour12))
    }

    SectionCard(title = "Внешнее управление") {
        KeyValueRow("Внешнее управление [15]", formatBool(setup.externalControl))
    }
}

private fun deviceTypeName(deviceType: Int): String = when (deviceType) {
    SetupData.DEVICE_TYPE_BINAR_5S -> "Binar-5S"
    SetupData.DEVICE_TYPE_14TC_MINI -> "14TC-Mini"
    SetupData.DEVICE_TYPE_BINAR_10 -> "Binar-10"
    else -> "неизвестный"
}
