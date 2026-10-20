package com.example.binar5s.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import com.example.binar5s.log.Diagnostics
import com.example.binar5s.protocol.FRAME_SIZE
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.ByteArrayOutputStream

sealed interface TransportEvent {
    data class Connected(val name: String?, val address: String) : TransportEvent
    data class ModuleFound(val module: BleModule) : TransportEvent
    data class Ready(val payloadSize: Int) : TransportEvent
    class FrameReceived(val frame: ByteArray) : TransportEvent
    data class Disconnected(val status: Int) : TransportEvent
    data class Failed(val message: String) : TransportEvent
}

/**
 * GATT layer (`GattTransport` + `WriteQueue`).
 *
 * Responsibilities:
 *  * connect without bonding / PIN (`connectGatt(..., TRANSPORT_LE)`),
 *  * `discoverServices()`, then resolve the BLE module by service priority,
 *  * `requestMtu(512)` and derive the payload size from the negotiated MTU,
 *  * subscribe to the RX characteristic (notify or indicate, chosen from `getProperties()`),
 *  * strictly sequential writes: the next fragment is only sent from `onCharacteristicWrite`
 *    with `GATT_SUCCESS`, so two concurrent `writeCharacteristic` calls can never happen.
 *
 * Incoming notifications are re-assembled into 20 byte frames and published as
 * [TransportEvent.FrameReceived].
 */
@SuppressLint("MissingPermission")
class GattTransport(
    private val context: Context,
    private val diagnostics: Diagnostics,
) : BluetoothGattCallback() {

    private val _events = MutableSharedFlow<TransportEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<TransportEvent> = _events.asSharedFlow()

    @Volatile
    private var gatt: BluetoothGatt? = null

    @Volatile
    private var rxChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var txChar: BluetoothGattCharacteristic? = null

    @Volatile
    var module: BleModule? = null
        private set

    @Volatile
    var payloadSize: Int = DEFAULT_PAYLOAD
        private set

    @Volatile
    var isReady: Boolean = false
        private set

    /**
     * True when no fragment is being written and none is queued. The session only starts a new
     * frame when this is true, so two frames are never in flight at the same time.
     */
    val isWriteIdle: Boolean
        get() = synchronized(writeLock) { writeQueue.isEmpty() && !writeBusy }

    private val writeLock = Any()
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writeBusy = false

    private val rxBuffer = ByteArrayOutputStream(FRAME_SIZE * 4)

    fun connect(device: BluetoothDevice) {
        close()
        module = null
        isReady = false
        payloadSize = DEFAULT_PAYLOAD
        synchronized(rxBuffer) { rxBuffer.reset() }
        diagnostics.event("GATT", "connectGatt(${device.address}) transport=LE autoConnect=false")

        val newGatt = try {
            device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            diagnostics.event("GATT", "connectGatt denied: ${e.message}")
            emit(TransportEvent.Failed("Нет разрешения на подключение к Bluetooth"))
            return
        }
        if (newGatt == null) {
            diagnostics.event("GATT", "connectGatt returned null")
            emit(TransportEvent.Failed("Не удалось создать GATT-соединение"))
            return
        }
        gatt = newGatt
    }

    fun close() {
        val current = gatt
        gatt = null
        rxChar = null
        txChar = null
        isReady = false
        synchronized(writeLock) {
            writeQueue.clear()
            writeBusy = false
        }
        if (current != null) {
            try {
                current.disconnect()
            } catch (_: SecurityException) {
                // ignore
            }
            try {
                current.close()
            } catch (_: SecurityException) {
                // ignore
            }
        }
    }

    /** Queues [frame] for transmission, splitting it into payload sized fragments. */
    fun write(frame: ByteArray) {
        val chunkSize = payloadSize.coerceAtLeast(1)
        val chunks = frame.asList().chunked(chunkSize).map { it.toByteArray() }
        synchronized(writeLock) { writeQueue.addAll(chunks) }
        pumpWrite()
    }

    // ---- internals -------------------------------------------------------

    private fun emit(event: TransportEvent) {
        _events.tryEmit(event)
    }

    private fun pumpWrite() {
        val current = gatt ?: return
        val characteristic = txChar ?: return
        val chunk = synchronized(writeLock) {
            if (writeQueue.isEmpty()) {
                writeBusy = false
                null
            } else {
                writeBusy = true
                writeQueue.removeFirst()
            }
        } ?: return

        characteristic.writeType =
            if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }

        @Suppress("DEPRECATION")
        characteristic.value = chunk

        val started = try {
            current.writeCharacteristic(characteristic)
        } catch (_: SecurityException) {
            false
        }
        if (!started) {
            synchronized(writeLock) {
                writeQueue.clear()
                writeBusy = false
            }
            emit(TransportEvent.Failed("Не удалось отправить фрагмент кадра"))
        }
    }

    private fun resolveModule(bluetoothGatt: BluetoothGatt): ResolvedModule? {
        for (candidate in BleModules.ALL) {
            val service = bluetoothGatt.getService(candidate.service) ?: continue
            val rx = service.getCharacteristic(candidate.rx) ?: continue
            val tx = service.getCharacteristic(candidate.tx) ?: continue
            return ResolvedModule(candidate, rx, tx)
        }
        return null
    }

    private fun enableNotifications(bluetoothGatt: BluetoothGatt) {
        val rx = rxChar ?: return
        if (!bluetoothGatt.setCharacteristicNotification(rx, true)) {
            emit(TransportEvent.Failed("Не удалось включить уведомления для RX-характеристики"))
            return
        }
        val descriptor = rx.getDescriptor(CCCD_UUID)
        if (descriptor == null) {
            emit(TransportEvent.Failed("У RX-характеристики нет дескриптора CCCD"))
            return
        }
        val properties = rx.properties
        val value = when {
            (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ->
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE

            (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 ->
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE

            else -> {
                emit(TransportEvent.Failed("RX-характеристика не поддерживает notify/indicate"))
                return
            }
        }
        @Suppress("DEPRECATION")
        descriptor.value = value
        diagnostics.event(
            "GATT",
            "writeDescriptor CCCD " +
                if (value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)) {
                    "ENABLE_INDICATION"
                } else {
                    "ENABLE_NOTIFICATION"
                },
        )
        if (!bluetoothGatt.writeDescriptor(descriptor)) {
            diagnostics.event("GATT", "writeDescriptor returned false")
            emit(TransportEvent.Failed("Не удалось записать дескриптор CCCD"))
        }
    }

    private fun appendAndEmit(value: ByteArray) {
        val dropped = synchronized(rxBuffer) {
            rxBuffer.write(value, 0, value.size)
            if (rxBuffer.size() > MAX_RX_BUFFER_BYTES) {
                val size = rxBuffer.size()
                rxBuffer.reset()
                size
            } else {
                0
            }
        }
        if (dropped > 0) {
            diagnostics.event(
                "GATT",
                "RX buffer reached $dropped bytes without a frame boundary, discarded " +
                    "(the heater may not be using 20 byte frames)",
            )
        }
        while (true) {
            val frame = synchronized(rxBuffer) {
                if (rxBuffer.size() < FRAME_SIZE) return
                val all = rxBuffer.toByteArray()
                rxBuffer.reset()
                if (all.size > FRAME_SIZE) {
                    rxBuffer.write(all, FRAME_SIZE, all.size - FRAME_SIZE)
                }
                all.copyOfRange(0, FRAME_SIZE)
            }
            emit(TransportEvent.FrameReceived(frame))
        }
    }

    // ---- BluetoothGattCallback -------------------------------------------

    override fun onConnectionStateChange(bluetoothGatt: BluetoothGatt, status: Int, newState: Int) {
        if (bluetoothGatt !== gatt) return
        diagnostics.event(
            "GATT",
            "onConnectionStateChange status=$status newState=$newState" +
                " (${connectionStateName(newState)})",
        )
        when (newState) {
            BluetoothProfile.STATE_CONNECTED -> {
                val name = try {
                    bluetoothGatt.device.name
                } catch (_: SecurityException) {
                    null
                }
                emit(TransportEvent.Connected(name, bluetoothGatt.device.address))
                if (!bluetoothGatt.discoverServices()) {
                    diagnostics.event("GATT", "discoverServices() returned false")
                    emit(TransportEvent.Failed("Не удалось запустить обнаружение сервисов"))
                }
            }

            BluetoothProfile.STATE_DISCONNECTED -> {
                isReady = false
                emit(TransportEvent.Disconnected(status))
            }
        }
    }

    override fun onServicesDiscovered(bluetoothGatt: BluetoothGatt, status: Int) {
        if (bluetoothGatt !== gatt) return
        diagnostics.event("GATT", "onServicesDiscovered status=$status")
        dumpGattTable(bluetoothGatt)
        if (status != BluetoothGatt.GATT_SUCCESS) {
            emit(TransportEvent.Failed("Обнаружение сервисов завершилось с ошибкой (status $status)"))
            return
        }
        val resolved = resolveModule(bluetoothGatt)
        if (resolved == null) {
            diagnostics.event(
                "GATT",
                "no known module matched the ${BleModules.ALL.size} candidate services",
            )
            emit(
                TransportEvent.Failed(
                    "Устройство не поддерживает протокол: не найден ни один из BLE-сервисов",
                ),
            )
            return
        }
        module = resolved.module
        rxChar = resolved.rx
        txChar = resolved.tx
        diagnostics.event(
            "GATT",
            "module=${resolved.module.name} rx=${resolved.module.rxString} " +
                "tx=${resolved.module.txString} " +
                "rxProps=0x%02X txProps=0x%02X".format(
                    resolved.rx.properties,
                    resolved.tx.properties,
                ),
        )
        emit(TransportEvent.ModuleFound(resolved.module))

        if (!bluetoothGatt.requestMtu(MAX_MTU)) {
            diagnostics.event("GATT", "requestMtu($MAX_MTU) rejected, staying at payload $DEFAULT_PAYLOAD")
            payloadSize = DEFAULT_PAYLOAD
            enableNotifications(bluetoothGatt)
        } else {
            diagnostics.event("GATT", "requestMtu($MAX_MTU) requested")
        }
    }

    /**
     * Writes the complete discovered GATT table to the journal. This is the primary artifact for
     * identifying which BLE module a particular heater is fitted with, and it is the reason the
     * scan itself is not filtered by service UUID.
     */
    private fun dumpGattTable(bluetoothGatt: BluetoothGatt) {
        runCatching {
            for (service in bluetoothGatt.services) {
                val known = BleModules.ALL.firstOrNull { it.service == service.uuid }
                diagnostics.event(
                    "GATT-TABLE",
                    "service ${service.uuid}" + if (known != null) "  <-- ${known.name}" else "",
                )
                for (characteristic in service.characteristics) {
                    val hasCccd = runCatching {
                        characteristic.getDescriptor(CCCD_UUID) != null
                    }.getOrDefault(false)
                    diagnostics.event(
                        "GATT-TABLE",
                        "  characteristic ${characteristic.uuid}" +
                            " props=0x%02X".format(characteristic.properties) +
                            propertyNames(characteristic.properties) +
                            if (hasCccd) " cccd" else "",
                    )
                }
            }
        }.onFailure { diagnostics.event("GATT", "could not enumerate services: ${it.message}") }
    }

    private fun propertyNames(properties: Int): String {
        val names = buildList {
            if (properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("read")
            if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("write")
            if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("writeNoRsp")
            if (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("notify")
            if (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("indicate")
        }
        return if (names.isEmpty()) "" else " (${names.joinToString("|")})"
    }

    private fun connectionStateName(state: Int): String = when (state) {
        BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
        BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
        BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
        BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
        else -> "STATE_$state"
    }

    override fun onMtuChanged(bluetoothGatt: BluetoothGatt, mtu: Int, status: Int) {
        if (bluetoothGatt !== gatt) return
        payloadSize = if (status == BluetoothGatt.GATT_SUCCESS) {
            (mtu - ATT_HEADER_SIZE).coerceAtLeast(DEFAULT_PAYLOAD)
        } else {
            DEFAULT_PAYLOAD
        }
        diagnostics.event(
            "GATT",
            "onMtuChanged mtu=$mtu status=$status -> payload=$payloadSize",
        )
        enableNotifications(bluetoothGatt)
    }

    override fun onDescriptorWrite(
        bluetoothGatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        status: Int,
    ) {
        if (bluetoothGatt !== gatt) return
        if (descriptor.characteristic !== rxChar) return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            diagnostics.event("GATT", "CCCD written, notifications active")
            isReady = true
            emit(TransportEvent.Ready(payloadSize))
        } else {
            diagnostics.event("GATT", "CCCD write failed status=$status")
            emit(TransportEvent.Failed("Не удалось включить уведомления (status $status)"))
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onCharacteristicChanged(
        bluetoothGatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ) {
        if (bluetoothGatt !== gatt) return
        if (characteristic !== rxChar) return
        @Suppress("DEPRECATION")
        val value = characteristic.value ?: return
        // Raw bytes are written verbatim when the chunk is not a clean 20 byte frame, so an
        // unexpected MTU or a different framing is visible in the journal.
        diagnostics.rawChunk(payloadSize, value)
        appendAndEmit(value)
    }

    override fun onCharacteristicWrite(
        bluetoothGatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (bluetoothGatt !== gatt) return
        if (characteristic !== txChar) return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            pumpWrite()
        } else {
            synchronized(writeLock) {
                writeQueue.clear()
                writeBusy = false
            }
            diagnostics.event("GATT", "onCharacteristicWrite failed status=$status")
            emit(TransportEvent.Failed("Ошибка записи в прибор (status $status)"))
        }
    }

    private class ResolvedModule(
        val module: BleModule,
        val rx: BluetoothGattCharacteristic,
        val tx: BluetoothGattCharacteristic,
    )

    companion object {
        const val DEFAULT_PAYLOAD = 20
        const val MAX_MTU = 512
        private const val ATT_HEADER_SIZE = 3

        /** Guard against unbounded growth if the incoming stream never aligns to a frame. */
        private const val MAX_RX_BUFFER_BYTES = 1024
    }
}
