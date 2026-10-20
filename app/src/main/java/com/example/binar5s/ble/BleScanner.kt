package com.example.binar5s.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import com.example.binar5s.log.Diagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ScanResultItem(
    val name: String,
    val address: String,
    val rssi: Int,
    /** The advertisement carries one of the known protocol services. */
    val advertisesProtocol: Boolean,
    /** Service UUIDs present in the advertisement, for the log. */
    val advertisedServices: List<String>,
    val lastSeenMs: Long,
)

/**
 * BLE scanner.
 *
 * The scan is deliberately *not* filtered by service UUID: the heater's BLE module does not
 * necessarily advertise its serial service, so a hardware filter would hide the target device.
 * Instead every advertisement is checked and devices that do advertise one of the known services
 * are marked. The real module type is determined after connecting, during service discovery.
 *
 * RSSI is refreshed on every advertisement, which is well above the required 1 Hz.
 * Every newly seen device is written to the persistent log together with its advertised service
 * UUIDs, because that is what identifies the BLE module when the heater is far away.
 */
@SuppressLint("MissingPermission")
class BleScanner(
    private val context: Context,
    private val diagnostics: Diagnostics,
) {

    private val _devices = MutableStateFlow<List<ScanResultItem>>(emptyList())
    val devices: StateFlow<List<ScanResultItem>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private var leScanner: BluetoothLeScanner? = null
    private val found = LinkedHashMap<String, ScanResultItem>()

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = onFound(result)

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach(::onFound)
        }

        override fun onScanFailed(errorCode: Int) {
            diagnostics.event("SCAN", "onScanFailed errorCode=$errorCode")
            _error.value = "Ошибка сканирования BLE (код $errorCode)"
            stop()
        }
    }

    /** Starts scanning. Returns `false` when Bluetooth is unavailable or switched off. */
    fun start(): Boolean {
        if (_scanning.value) return true
        _error.value = null

        val manager = context.getSystemService(BluetoothManager::class.java)
        if (manager == null) {
            diagnostics.event("SCAN", "BluetoothManager unavailable")
            _error.value = "Bluetooth недоступен на этом устройстве"
            return false
        }
        val adapter = manager.adapter
        if (adapter == null) {
            diagnostics.event("SCAN", "BluetoothAdapter unavailable")
            _error.value = "Bluetooth недоступен на этом устройстве"
            return false
        }
        if (!adapter.isEnabled) {
            diagnostics.event("SCAN", "Bluetooth is disabled")
            _error.value = "Bluetooth выключен"
            return false
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            diagnostics.event("SCAN", "BluetoothLeScanner unavailable")
            _error.value = "BLE недоступен"
            return false
        }

        leScanner = scanner
        found.clear()
        _devices.value = emptyList()
        diagnostics.event(
            "SCAN",
            "start scan (unfiltered, marking devices that advertise ${BleModules.SERVICE_UUIDS})",
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        return try {
            scanner.startScan(emptyList(), settings, callback)
            _scanning.value = true
            true
        } catch (e: SecurityException) {
            diagnostics.event("SCAN", "startScan denied: ${e.message}")
            _error.value = "Нет разрешения на сканирование BLE"
            false
        }
    }

    fun stop() {
        if (!_scanning.value) return
        val scanner = leScanner
        leScanner = null
        _scanning.value = false
        diagnostics.event("SCAN", "stop scan, ${found.size} device(s) seen")
        if (scanner != null) {
            try {
                scanner.stopScan(callback)
            } catch (_: SecurityException) {
                // already gone
            }
        }
    }

    fun clearError() {
        _error.value = null
    }

    private fun onFound(result: ScanResult) {
        val record = result.scanRecord
        val deviceName = try {
            result.device.name
        } catch (_: SecurityException) {
            null
        } ?: record?.deviceName

        val services = record?.serviceUuids?.map { it.uuid.toString().lowercase() }.orEmpty()
        val isNew = !found.containsKey(result.device.address)

        val item = ScanResultItem(
            name = deviceName?.takeIf { it.isNotBlank() } ?: "(без имени)",
            address = result.device.address,
            rssi = result.rssi,
            advertisesProtocol = BleModules.matchesAdvertised(record),
            advertisedServices = services,
            lastSeenMs = System.currentTimeMillis(),
        )
        found[result.device.address] = item
        _devices.value = found.values.sortedWith(
            compareByDescending<ScanResultItem> { it.advertisesProtocol }.thenByDescending { it.rssi },
        )

        if (isNew) {
            diagnostics.event(
                "SCAN-FOUND",
                "${item.address} name='${item.name}' rssi=${item.rssi} " +
                    "services=${if (services.isEmpty()) "(none advertised)" else services}" +
                    if (item.advertisesProtocol) "  <-- protocol service advertised" else "",
            )
        }
    }
}
