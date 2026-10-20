package com.example.binar5s.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.binar5s.R
import com.example.binar5s.ble.ScanResultItem
import com.example.binar5s.session.BinarSession
import com.example.binar5s.session.SessionPhase
import com.example.binar5s.session.SessionUiState
import com.example.binar5s.storage.SavedDevice

@Composable
fun ConnectScreen(session: BinarSession) {
    val ui by session.ui.collectAsState()
    val devices by session.scanner.devices.collectAsState()
    val scanning by session.scanner.scanning.collectAsState()
    val scanError by session.scanner.error.collectAsState()

    // Re-read whenever the session moves between states, so a device saved by a connection made
    // in this very session shows up without leaving the screen.
    var savedDevices by remember { mutableStateOf(emptyList<SavedDevice>()) }
    LaunchedEffect(ui.phase, ui.paired, ui.deviceAddress) {
        savedDevices = session.savedDevices()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { ConnectionStatusCard(ui) }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { if (scanning) session.stopScan() else session.startScan() },
                ) {
                    Text(
                        stringResource(
                            if (scanning) R.string.connect_stop_scan else R.string.connect_start_scan,
                        ),
                    )
                }
                if (ui.isLinkUp || ui.phase == SessionPhase.CONNECTING || ui.phase == SessionPhase.RECONNECTING) {
                    OutlinedButton(onClick = { session.disconnect() }) {
                        Text(stringResource(R.string.connect_disconnect))
                    }
                }
            }
        }

        if (ui.phase == SessionPhase.ERROR) {
            item {
                Button(onClick = { session.retryNow() }) {
                    Text(stringResource(R.string.connect_reconnect))
                }
            }
        }

        scanError?.let { message ->
            item {
                Text(text = message, color = MaterialTheme.colorScheme.error)
            }
        }

        item {
            Text(
                text = stringResource(R.string.connect_found_devices),
                style = MaterialTheme.typography.titleMedium,
            )
        }
        if (devices.isEmpty()) {
            item { Text(stringResource(R.string.connect_no_devices)) }
        }
        items(devices, key = { it.address }) { device ->
            FoundDeviceRow(device) { session.connect(device.address) }
        }

        item {
            Text(
                text = stringResource(R.string.connect_saved_devices),
                style = MaterialTheme.typography.titleMedium,
            )
        }
        if (savedDevices.isEmpty()) {
            item { Text(stringResource(R.string.connect_saved_empty)) }
        }
        items(savedDevices, key = { it.address }) { saved ->
            SavedDeviceRow(saved) { session.connect(saved.address) }
        }
    }
}

@Composable
private fun ConnectionStatusCard(ui: SessionUiState) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(text = ui.phaseText, style = MaterialTheme.typography.titleLarge)
            ui.deviceName?.let { KeyValueRow(stringResource(R.string.common_device), it) }
            ui.deviceAddress?.let { KeyValueRow(stringResource(R.string.about_device_address), it) }
            ui.moduleName?.let { KeyValueRow(stringResource(R.string.about_ble_module), it) }
            ui.moduleServiceUuid?.let { KeyValueRow("UUID", it) }
            KeyValueRow(stringResource(R.string.about_payload), "${ui.payloadSize} байт")
            KeyValueRow(
                label = stringResource(R.string.about_paired),
                value = stringResource(if (ui.paired) R.string.paired_yes else R.string.paired_no),
            )
            KeyValueRow(stringResource(R.string.connect_last_packet), formatClock(ui.lastStatusWallClockMs))
            if (ui.reconnectAttempt > 0) {
                KeyValueRow("Попытка", "${ui.reconnectAttempt} из ${BinarSession.MAX_RECONNECT_ATTEMPTS}")
            }
            if (ui.linkLost) {
                Text(
                    text = "Связь с прибором потеряна",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            ui.errorMessage?.let { message ->
                Text(
                    text = message,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text(
                text = stringResource(R.string.pairing_register_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FoundDeviceRow(device: ScanResultItem, onConnect: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onConnect)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = device.name, style = MaterialTheme.typography.titleSmall)
            Text(text = device.address, style = MaterialTheme.typography.bodySmall)
            val protocolText = stringResource(
                if (device.advertisesProtocol) R.string.connect_protocol_ok else R.string.connect_protocol_unknown,
            )
            Text(
                text = "RSSI ${device.rssi} dBm · $protocolText",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SavedDeviceRow(device: SavedDevice, onConnect: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onConnect)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = device.name, style = MaterialTheme.typography.titleSmall)
            Text(text = device.address, style = MaterialTheme.typography.bodySmall)
            Text(
                text = "Binar-5S: ${formatBool(device.binar)} · ${formatClock(device.lastConnectedMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
