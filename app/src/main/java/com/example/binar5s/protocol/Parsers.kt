package com.example.binar5s.protocol

/**
 * Decoders for the device answers.
 *
 * ## Wire reality
 *
 * The Binar-5S fitted with an nRF UART module answers every read request with a frame of type
 * `2` whose **slots mirror the requested parameter numbers**, each slot carrying its own value
 * and availability flags. Frame types `8` (version) and `9` (key) are **never produced by this
 * firmware**: the reference implementation rejects any
 * frame with `packet[0] > 5`. The version, the serial numbers and the device fingerprint all
 * arrive as ordinary `F` slots (41/42/43, 59/60, 57/58, 3/4), and the live state arrives as `R`
 * slots (3, 4, 5, 6, 7, 8, 9, 10, 11, 12).
 *
 * Everything here is a pure function on the raw 20 byte frame, so it can be replayed against
 * saved journals (see the field-log analysis) and unit tested without a heater.
 */

// ---------------------------------------------------------------------------
// Parameter numbers
// ---------------------------------------------------------------------------

/** RAM parameters, `typeParam == 2`, read with `getParameters`. */
object RamParam {
    const val VOLTAGE = 3
    const val CLOCK = 4
    const val WARMING_UP = 5
    const val WORK_TIME = 6
    const val FAULT_CODE = 7
    const val TEMP_AIR = 8
    const val TEMP_LIQUID = 9
    const val STAGE = 10
    const val MODE = 11
    const val BAUDRATE = 12
}

/** Flash parameters, `typeParam == 1`, read with `getSetup`. */
object FlashParam {
    const val FINGERPRINT_A = 3
    const val FINGERPRINT_B = 4
    /** Write port of the same register; the heater never echoes these back on a read. */
    const val FINGERPRINT_WRITE_A = 8
    const val FINGERPRINT_WRITE_B = 9
    const val VERSION_HEATER = 41
    const val VERSION_PANEL = 42
    const val MOTO_HOURS = 43
    const val ADAPTER_ASSEMBLY = 57
    const val ADAPTER_SERIAL = 58
    const val HEATER_ASSEMBLY = 59
    const val HEATER_SERIAL = 60
    const val HEATER_SERIAL_TAIL = 61
}

/** Arrays, `typeParam == 3`, read with `getArrays`. */
object ArrayParam {
    const val GRAPH = 3
    const val STORY = 4
}

/** Temperatures live in a single signed byte; the reference ignores anything outside this. */
private const val TEMP_MIN = -50
private const val TEMP_MAX = 126

// ---------------------------------------------------------------------------
// Slots
// ---------------------------------------------------------------------------

/**
 * One slot of a device answer together with its availability flags.
 *
 * A slot only carries a usable value when it is not a setter, not "wait" and not "empty" — the
 * same rule the reference implementation applies before touching a value. Honouring the flags is
 * what keeps unavailable readings off the screen instead of showing a stale or zero value.
 */
data class SlotValue(
    val numParam: Int,
    val typeParam: Int,
    val value: Long,
    val isSetter: Boolean = false,
    val isWait: Boolean = false,
    val isEmpty: Boolean = false,
) {
    val isUsable: Boolean get() = !isSetter && !isWait && !isEmpty

    /** Short marker used in the journal: `*` setter, `E` empty, `W` wait. */
    val markers: String
        get() = buildString {
            if (isSetter) append('*')
            if (isEmpty) append('E')
            if (isWait) append('W')
        }
}

/** Every identified slot of a frame, regardless of its flags. */
fun ParsedFrame.readableSlots(): List<SlotValue> =
    slots.filter { it.typeParam != ParamType.NONE && it.numParam != 0 }
        .map {
            SlotValue(
                numParam = it.numParam,
                typeParam = it.typeParam,
                value = it.value,
                isSetter = it.isSetter,
                isWait = it.isWait,
                isEmpty = it.isEmpty,
            )
        }

/**
 * Values of the usable slots that carry [typeParam], keyed by parameter number.
 *
 * Slots marked empty / wait / setter are dropped here: they mean "no value now", and the caller
 * must leave whatever it had alone rather than overwrite it with zero.
 */
fun ParsedFrame.usableValues(typeParam: Int): Map<Int, Long> =
    readableSlots()
        .filter { it.typeParam == typeParam && it.isUsable }
        .associate { it.numParam to it.value }

// ---------------------------------------------------------------------------
// Device state, accumulated from RAM slots
// ---------------------------------------------------------------------------

/**
 * Live heater state.
 *
 * Every field is nullable and `null` means "never received" — the UI renders that as a dash.
 * Values are accumulated across several answer frames, because the poll cycle asks for
 * R3/R8/R9, then R10/R11/R6, then R5/R7/R4.
 */
data class DeviceState(
    val voltage: Float? = null,
    val tempAir: Int? = null,
    val tempPanel: Int? = null,
    val tempLiquid: Int? = null,
    val workTimeMinutes: Int? = null,
    val faultCode: Int? = null,
    /** Raw stage, `R10`. Human readable mapping needs on-device calibration. */
    val stage: Int? = null,
    /** Raw mode, `R11`. */
    val mode: Int? = null,
    val warmingUp: Boolean? = null,
    val clockUnix: Long? = null,
    val baudrate: Int? = null,
) {
    val workTimeText: String?
        get() = workTimeMinutes?.let { "%02d:%02d".format(it / 60, it % 60) }

    val hasFault: Boolean get() = (faultCode ?: 0) != 0

    /** True when nothing at all has been received yet. */
    val isEmpty: Boolean
        get() = voltage == null && tempAir == null && tempLiquid == null &&
            workTimeMinutes == null && stage == null

    /**
     * Merges freshly received RAM slots into this state.
     *
     * Only the parameters actually present are touched, so a partial answer cannot wipe the rest.
     */
    fun applyRamSlots(values: Map<Int, Long>): DeviceState {
        var result = this

        values[RamParam.VOLTAGE]?.let { result = result.copy(voltage = it / 10.0f) }
        values[RamParam.CLOCK]?.let { result = result.copy(clockUnix = it) }
        values[RamParam.WARMING_UP]?.let { result = result.copy(warmingUp = it == 1L) }
        values[RamParam.WORK_TIME]?.let { result = result.copy(workTimeMinutes = it.toInt()) }
        values[RamParam.FAULT_CODE]?.let { result = result.copy(faultCode = it.toInt()) }
        values[RamParam.BAUDRATE]?.let { result = result.copy(baudrate = it.toInt()) }

        values[RamParam.TEMP_AIR]?.toSignedByte()
            ?.takeIf { it.isPlausibleTemperature() }
            ?.let { temperature ->
                // The reference assigns the same sensor to air and panel.
                result = result.copy(tempAir = temperature, tempPanel = temperature)
            }

        values[RamParam.TEMP_LIQUID]?.toSignedByte()
            ?.takeIf { it.isPlausibleTemperature() }
            ?.let { result = result.copy(tempLiquid = it) }

        values[RamParam.STAGE]?.let { result = result.copy(stage = it.toInt()) }
        values[RamParam.MODE]?.let { result = result.copy(mode = it.toInt()) }

        return result
    }
}

// ---------------------------------------------------------------------------
// Version, built from F41 / F42 / F43
// ---------------------------------------------------------------------------

data class VersionInfo(
    val heaterVersion: String,
    val panelVersion: String,
    val motohours: Int,
    val heaterMajor: Int,
) {
    /** The high version byte is 6 or 10 for a Binar-5S. */
    val isBinar5s: Boolean get() = heaterMajor in BINAR_5S_MAJOR

    companion object {
        val BINAR_5S_MAJOR = setOf(6, 10)
    }
}

/**
 * Collects F41 (heater version), F42 (panel version) and F43 (motohours) until the version is
 * known. They normally arrive in one frame, but any of them may come alone.
 */
data class VersionAccumulator(
    val heaterBytes: List<Int>? = null,
    val panelBytes: List<Int>? = null,
    val motohours: Int? = null,
) {
    val isKnown: Boolean get() = heaterBytes != null

    fun accept(values: Map<Int, Long>): VersionAccumulator {
        var result = this
        values[FlashParam.VERSION_HEATER]?.let { result = result.copy(heaterBytes = it.toFourBytes()) }
        values[FlashParam.VERSION_PANEL]?.let { result = result.copy(panelBytes = it.toFourBytes()) }
        values[FlashParam.MOTO_HOURS]?.let { result = result.copy(motohours = it.toLowBe16()) }
        return result
    }

    fun toVersionInfo(): VersionInfo? {
        val heater = heaterBytes ?: return null
        return VersionInfo(
            heaterVersion = heater.joinToString("."),
            panelVersion = (panelBytes ?: listOf(0, 0, 0, 0)).joinToString("."),
            motohours = motohours ?: 0,
            heaterMajor = heater.firstOrNull() ?: 0,
        )
    }
}

// ---------------------------------------------------------------------------
// Device fingerprint (F3 / F4)
// ---------------------------------------------------------------------------

/**
 * The pairing bytes stored by the heater, read back from F3/F4.
 *
 * The bytes are deliberately never rendered; only presence and a match verdict are
 * exposed. [matches] compares them against the eight byte pairing key that is actually sent.
 */
class HeaterFingerprint(val bytes: List<Int>) {

    /** All zeroes or all `0xFF` means the register has never been programmed. */
    val isPresent: Boolean get() = bytes.any { it != 0 && it != 0xFF }

    /** True when the heater already holds exactly this key, so no further write is needed. */
    fun matches(key: ByteArray): Boolean =
        key.size == PAIRING_KEY_LENGTH && bytes == key.map { it.toInt() and 0xFF }

    /** The register's own content as bytes, or `null` when it is blank. */
    fun storedKey(): ByteArray? =
        if (isPresent && bytes.size == PAIRING_KEY_LENGTH) {
            ByteArray(bytes.size) { bytes[it].toByte() }
        } else {
            null
        }

    /** The bytes are deliberately excluded from the string representation. */
    override fun toString(): String = "HeaterFingerprint(present=$isPresent, bytes=<hidden>)"

    companion object {
        /**
         * Assembles the eight bytes from F3 and F4. Returns `null` until both halves are known.
         */
        fun from(values: Map<Int, Long>): HeaterFingerprint? {
            val a = values[FlashParam.FINGERPRINT_A] ?: return null
            val b = values[FlashParam.FINGERPRINT_B] ?: return null
            return HeaterFingerprint(a.toFourBytes() + b.toFourBytes())
        }
    }
}

// ---------------------------------------------------------------------------
// Serial numbers (F59 / F60 for the heater, F57 / F58 for the adapter)
// ---------------------------------------------------------------------------

/**
 * Serial numbers, packed exactly as the reference implementation does:
 * `assembly = first two bytes`, `serial = remaining two bytes + the next byte`.
 *
 * `null` means "not read / not programmed" and is rendered as a dash.
 */
data class SerialNumbers(
    val heaterAssembly: Int? = null,
    val heaterSerial: Int? = null,
    val adapterAssembly: Int? = null,
    val adapterSerial: Int? = null,
) {
    val heaterId: String? get() = format(heaterAssembly, heaterSerial)
    val adapterId: String? get() = format(adapterAssembly, adapterSerial)

    fun applyFlashValues(values: Map<Int, Long>): SerialNumbers {
        var result = this

        values[FlashParam.HEATER_ASSEMBLY]?.let { first ->
            val tail = values[FlashParam.HEATER_SERIAL]
            result = result.copy(
                heaterAssembly = first.assemblyHalf(),
                heaterSerial = tail?.let { first.serialHalf() or it.topByte() } ?: result.heaterSerial,
            )
        }

        values[FlashParam.ADAPTER_ASSEMBLY]?.let { first ->
            val tail = values[FlashParam.ADAPTER_SERIAL]
            result = result.copy(
                adapterAssembly = first.assemblyHalf(),
                adapterSerial = tail?.let { first.serialHalf() or it.topByte() } ?: result.adapterSerial,
            )
        }

        return result
    }

    private fun format(assembly: Int?, serial: Int?): String? {
        if (assembly == null || serial == null) return null
        // A blank slot reads back as zeroes, so treat it as "not programmed".
        if (assembly == 0 || assembly == 0xFFFF) return null
        return (assembly.toString() + "%07d".format(serial)).padStart(11, '0')
    }
}

// ---------------------------------------------------------------------------
// Arrays (frame type 3)
// ---------------------------------------------------------------------------

/**
 * A point of the heater graph, array `A3` (one point per minute).
 *
 * The 32 bit value packs three sensors:
 * `voltage = (value >> 16)`, `temp1 = (value >> 8) & 0xFF`, `temp2 = value & 0xFF`.
 */
data class GraphPoint(
    val index: Int,
    val timeSeconds: Long,
    val voltage: Float,
    val temp1: Int,
    val temp2: Int,
)

/** A point of the heater story, array `A4`: `time` is a unix timestamp, the value is a code. */
data class StoryPoint(
    val index: Int,
    val timeUnix: Long,
    val code: Long,
)

/** Common layout of an array frame: `[1]` flags, `[2]` numParam, `[3..6]` index, `[7..10]` time, `[11..14]` value. */
private data class ArrayEntry(
    val numParam: Int,
    val isEmpty: Boolean,
    val isWait: Boolean,
    val index: Long,
    val time: Long,
    val value: Long,
)

private fun ParsedFrame.arrayEntry(): ArrayEntry? {
    if (frameType != FrameType.ARRAYS) return null
    if (raw.size < FRAME_SIZE) return null
    val flags = raw[1].toInt() and 0xFF
    return ArrayEntry(
        numParam = raw[2].toInt() and 0xFF,
        isEmpty = (flags and 0x40) != 0,
        isWait = (flags and 0x20) != 0,
        index = be32(raw, 3),
        time = be32(raw, 7),
        value = be32(raw, 11),
    )
}

fun ParsedFrame.graphPoint(): GraphPoint? {
    val entry = arrayEntry() ?: return null
    if (entry.numParam != ArrayParam.GRAPH || entry.isEmpty || entry.isWait) return null
    val value = entry.value
    return GraphPoint(
        index = entry.index.toInt(),
        timeSeconds = entry.time,
        voltage = ((value shr 16) and 0xFFFF) / 10.0f,
        temp1 = ((value shr 8) and 0xFF).toInt(),
        temp2 = (value and 0xFF).toInt(),
    )
}

fun ParsedFrame.storyPoint(): StoryPoint? {
    val entry = arrayEntry() ?: return null
    if (entry.numParam != ArrayParam.STORY || entry.isEmpty || entry.isWait) return null
    return StoryPoint(index = entry.index.toInt(), timeUnix = entry.time, code = entry.value)
}

// ---------------------------------------------------------------------------
// Setup frame, type 1 from the device
// ---------------------------------------------------------------------------

/**
 * Setup fields, frame type `1` **from the device**.
 *
 * NOT VERIFIED: no type `1` frame was ever observed from the hardware during the field test, so
 * this layout is unchecked against the device and must be confirmed before it is trusted.
 * The live state does not depend on it.
 */
data class SetupData(
    val deviceType: Int,
    val workDays: Int,
    val workHours: Int,
    val workMinutes: Int,
    val noTimeLimit: Boolean,
    val warmAuto: Boolean,
    val warmManual: Boolean,
    val warmSetpoint: Int,
    val preheatSetpoint: Int,
    val pumpIdle: Boolean,
    val pumpEngine: Boolean,
    val boilerEnabled: Boolean,
    val boilerSetpoint: Int,
    val externalControl: Boolean,
    val celsius: Boolean,
    val hour12: Boolean,
) {
    val isBinar5s: Boolean get() = deviceType == DEVICE_TYPE_BINAR_5S

    companion object {
        const val DEVICE_TYPE_BINAR_5S = 0
        const val DEVICE_TYPE_14TC_MINI = 1
        const val DEVICE_TYPE_BINAR_10 = 2

        fun parse(bytes: ByteArray): SetupData? {
            if (bytes.size < FRAME_SIZE) return null
            if ((bytes[0].toInt() and 0xFF) != FrameType.SETUP) return null
            val b = bytes
            return SetupData(
                deviceType = b[2].toInt() and 0xFF,
                workDays = b[3].toInt() and 0xFF,
                workHours = b[4].toInt() and 0xFF,
                workMinutes = b[5].toInt() and 0xFF,
                noTimeLimit = (b[6].toInt() and 0xFF) == 1,
                warmAuto = (b[7].toInt() and 0xFF) == 1,
                warmManual = (b[8].toInt() and 0xFF) == 1,
                warmSetpoint = b[9].toInt(),
                preheatSetpoint = b[10].toInt(),
                pumpIdle = (b[11].toInt() and 0xFF) == 1,
                pumpEngine = (b[12].toInt() and 0xFF) == 1,
                boilerEnabled = (b[13].toInt() and 0xFF) == 1,
                boilerSetpoint = b[14].toInt(),
                externalControl = (b[15].toInt() and 0xFF) == 1,
                celsius = (b[16].toInt() and 0xFF) == 1,
                hour12 = (b[17].toInt() and 0xFF) == 1,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Naming, for the journal
// ---------------------------------------------------------------------------

/** Human readable name of a parameter, for the journal only. */
fun paramName(typeParam: Int, numParam: Int): String = when (typeParam) {
    ParamType.R -> when (numParam) {
        RamParam.VOLTAGE -> "U"
        RamParam.CLOCK -> "clock"
        RamParam.WARMING_UP -> "warm"
        RamParam.WORK_TIME -> "work"
        RamParam.FAULT_CODE -> "fault"
        RamParam.TEMP_AIR -> "tAir"
        RamParam.TEMP_LIQUID -> "tLiq"
        RamParam.STAGE -> "stage"
        RamParam.MODE -> "mode"
        RamParam.BAUDRATE -> "baud"
        else -> "R$numParam"
    }

    ParamType.F -> when (numParam) {
        FlashParam.VERSION_HEATER -> "verHeater"
        FlashParam.VERSION_PANEL -> "verPanel"
        FlashParam.MOTO_HOURS -> "motohours"
        FlashParam.HEATER_ASSEMBLY -> "heaterAsm"
        FlashParam.HEATER_SERIAL -> "heaterSer"
        FlashParam.HEATER_SERIAL_TAIL -> "heaterSer2"
        FlashParam.ADAPTER_ASSEMBLY -> "adapterAsm"
        FlashParam.ADAPTER_SERIAL -> "adapterSer"
        else -> "F$numParam"
    }

    ParamType.A -> "A$numParam"
    ParamType.C -> commandName(numParam)
    ParamType.G -> "G$numParam"
    else -> "#$numParam"
}

/** Human readable name of a control command, for the journal only. */
fun commandName(numParam: Int): String = when (numParam) {
    CommandParam.START -> "start"
    CommandParam.VENTILATION -> "ventilation"
    CommandParam.PUMP -> "pump"
    CommandParam.STOP -> "stop"
    CommandParam.BOOTLOADER -> "bootloader"
    CommandParam.WRITE_SETUP -> "writeSetup"
    CommandParam.ERASE_STORY -> "eraseStory"
    CommandParam.ERASE_GRAPH -> "eraseGraph"
    else -> "C$numParam"
}

// ---------------------------------------------------------------------------
// Small helpers
// ---------------------------------------------------------------------------

/** Interprets the low byte of [this] as a signed 8 bit temperature. */
private fun Long.toSignedByte(): Int = (this and 0xFF).toByte().toInt()

private fun Int.isPlausibleTemperature(): Boolean = this > TEMP_MIN && this < TEMP_MAX

/** `[b3, b2, b1, b0]`, big endian, as used by the version and fingerprint slots. */
private fun Long.toFourBytes(): List<Int> = listOf(
    ((this shr 24) and 0xFF).toInt(),
    ((this shr 16) and 0xFF).toInt(),
    ((this shr 8) and 0xFF).toInt(),
    (this and 0xFF).toInt(),
)

private fun Long.assemblyHalf(): Int = ((this shr 16) and 0xFFFF).toInt()

private fun Long.serialHalf(): Int = ((this and 0xFFFF) shl 8).toInt()

private fun Long.topByte(): Int = ((this shr 24) and 0xFF).toInt()

/** Motohours occupy `[8..9]` of the assembled buffer, so only the low 16 bits matter. */
private fun Long.toLowBe16(): Int = ((((this shr 8) and 0xFF) shl 8) or (this and 0xFF)).toInt()

internal fun be32(bytes: ByteArray, offset: Int): Long =
    ((bytes[offset].toLong() and 0xFF) shl 24) or
        ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
        ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
        (bytes[offset + 3].toLong() and 0xFF)
