package com.example.binar5s.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.binar5s.R
import com.example.binar5s.session.BinarSession
import com.example.binar5s.session.SessionUiState

@Composable
fun AboutScreen(session: BinarSession) {
    val ui by session.ui.collectAsState()
    val context = LocalContext.current
    val appVersion = remember { appVersionName(context) }
    val deviceIdMasked = remember { maskId(session.deviceIdHex()) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (ui.deviceAddress == null) {
            item {
                Text(
                    text = stringResource(R.string.about_not_connected),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        item { ConnectionSection(ui) }
        item { FirmwareSection(ui) }
        item { AppSection(appVersion, deviceIdMasked) }
    }
}

@Composable
private fun ConnectionSection(ui: SessionUiState) {
    SectionCard(title = "Соединение") {
        KeyValueRow(stringResource(R.string.about_device_name), ui.deviceName ?: DASH)
        KeyValueRow(stringResource(R.string.about_device_address), ui.deviceAddress ?: DASH)
        KeyValueRow(stringResource(R.string.about_ble_module), ui.moduleName ?: DASH)
        KeyValueRow("UUID сервиса", ui.moduleServiceUuid ?: DASH)
        KeyValueRow(stringResource(R.string.about_payload), "${ui.payloadSize} байт")
        KeyValueRow(
            stringResource(R.string.about_device_type),
            ui.version?.let { info ->
                if (info.isBinar5s) "Binar-5S" else "не Binar-5S"
            } ?: DASH,
        )
        KeyValueRow(
            stringResource(R.string.about_confirmed),
            if (ui.version == null) {
                DASH
            } else {
                stringResource(if (ui.version.isBinar5s) R.string.about_yes else R.string.about_no)
            },
        )
        ui.firmwareWarning?.let { warning ->
            Text(
                text = warning,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun FirmwareSection(ui: SessionUiState) {
    SectionCard(title = "Прошивки") {
        KeyValueRow(stringResource(R.string.about_fw_heater), ui.version?.heaterVersion ?: DASH)
        KeyValueRow(stringResource(R.string.about_fw_panel), ui.version?.panelVersion ?: DASH)
        KeyValueRow(stringResource(R.string.about_motohours), formatNumber(ui.version?.motohours))
    }
}

@Composable
private fun AppSection(appVersion: String, deviceIdMasked: String) {
    SectionCard(title = "Приложение") {
        KeyValueRow(stringResource(R.string.about_app_version), appVersion)
        KeyValueRow(stringResource(R.string.about_app_id), deviceIdMasked)
        Text(
            text = "Приложение работает локально, без доступа в интернет. Ключ прибора не отображается.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The device_ID is not shown in full. */
private fun maskId(hex: String): String =
    if (hex.length <= 8) hex else hex.take(8) + "…"
