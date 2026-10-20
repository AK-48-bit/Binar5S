package com.example.binar5s.ble

import android.bluetooth.le.ScanRecord
import java.util.UUID

/**
 * A serial-over-BLE module the heater can be equipped with.
 * The device is identified by the *first* service present on it, in [BleModules.ALL] order.
 */
data class BleModule(
    val name: String,
    val service: UUID,
    val rx: UUID,
    val tx: UUID,
) {
    val serviceString: String get() = service.toString().lowercase()
    val rxString: String get() = rx.toString().lowercase()
    val txString: String get() = tx.toString().lowercase()

    /** Some modules use a single read/write characteristic for both directions. */
    val singleCharacteristic: Boolean get() = rx == tx
}

object BleModules {

    val CC254X = BleModule(
        name = "CC254x / HM-10",
        service = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"),
        rx = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"),
        tx = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"),
    )

    val RN4870 = BleModule(
        name = "Microchip RN4870",
        service = UUID.fromString("49535343-fe7d-4ae5-8fa9-9fafd205e455"),
        rx = UUID.fromString("49535343-1e4d-4bd9-ba61-23c647249616"),
        tx = UUID.fromString("49535343-1e4d-4bd9-ba61-23c647249616"),
    )

    val NRF = BleModule(
        name = "nRF UART",
        service = UUID.fromString("d973f2e0-b19e-11e2-9e96-0800200c9a66"),
        rx = UUID.fromString("d973f2e1-b19e-11e2-9e96-0800200c9a66"),
        tx = UUID.fromString("d973f2e2-b19e-11e2-9e96-0800200c9a66"),
    )

    val TELIT = BleModule(
        name = "Telit / Thingy",
        service = UUID.fromString("0000fefb-0000-1000-8000-00805f9b34fb"),
        rx = UUID.fromString("00000002-0000-1000-8000-00805f9b34fb"),
        tx = UUID.fromString("00000001-0000-1000-8000-00805f9b34fb"),
    )

    val NATION = BleModule(
        name = "Nation uart",
        service = UUID.fromString("0000fee7-0000-1000-8000-00805f9b34fb"),
        rx = UUID.fromString("0000fec2-0000-1000-8000-00805f9b34fb"),
        tx = UUID.fromString("0000fec1-0000-1000-8000-00805f9b34fb"),
    )

    /** Order matters: this is the detection priority. */
    val ALL: List<BleModule> = listOf(CC254X, RN4870, NRF, TELIT, NATION)

    val SERVICE_UUIDS: List<UUID> = ALL.map { it.service }

    /** True when the advertisement carries one of the known protocol services. */
    fun matchesAdvertised(record: ScanRecord?): Boolean {
        val services = record?.serviceUuids?.map { it.uuid } ?: return false
        return services.any { SERVICE_UUIDS.contains(it) }
    }
}

/** Standard Client Characteristic Configuration Descriptor. */
val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
