package com.example.binar5s.protocol

/**
 * Wire protocol of the Binar-5S heater (reverse engineered from com.ddinform.advers).
 *
 * Frame is always 20 bytes:
 * ```
 * [0]        frame type
 * [1..6]     slot 0
 * [7..12]    slot 1
 * [13..18]   slot 2
 * [19]       CRC-8
 * ```
 *
 * Slot is 6 bytes:
 * ```
 * +0       flags: bit7 isSetter, bit6 isEmpty, bit5 isWait, bits0..3 typeParam
 * +1       numParam
 * +2..+5   value, 32 bit big endian
 * ```
 *
 * All functions here are pure (no side effects) so they can be unit tested on recorded dumps.
 */

/** CRC-8, polynomial 0x31, init 0xFF, no reflection, no final XOR. */
object Crc8 {

    const val POLYNOMIAL = 0x31
    const val INIT = 0xFF

    fun compute(data: ByteArray, offset: Int = 0, length: Int = FRAME_SIZE - 1): Byte {
        var crc = INIT
        for (i in offset until (offset + length)) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 0x80) != 0) {
                    ((crc shl 1) xor POLYNOMIAL) and 0xFF
                } else {
                    (crc shl 1) and 0xFF
                }
            }
        }
        return crc.toByte()
    }
}

const val FRAME_SIZE = 20
const val SLOT_COUNT = 3
const val SLOT_SIZE = 6

/** typeParam values. */
object ParamType {
    const val NONE = 0
    const val F = 1 // settings / flash
    const val R = 2 // RAM parameter
    const val A = 3 // array
    const val C = 4 // command
    const val G = 5 // flags
    const val ANSWER = 6
}

/** Frame type values (byte [0]). */
object FrameType {
    const val REQUEST = 1
    const val SETUP = 1
    const val STATE = 2
    const val ARRAYS = 3
    const val HELLO = 5
    const val HELLO_ANSWER = 5
    const val TIMERS = 6
    const val VERSION = 8
    const val KEY = 9
}

/** One 6 byte slot of a frame. */
data class Slot(
    val isSetter: Boolean = false,
    val isEmpty: Boolean = false,
    val isWait: Boolean = false,
    val typeParam: Int = ParamType.NONE,
    val numParam: Int = 0,
    val value: Long = 0L,
) {
    companion object {
        /** Unused slot: typeParam == 0, numParam == 0. */
        fun blank(): Slot = Slot()

        fun read(typeParam: Int, numParam: Int): Slot =
            Slot(typeParam = typeParam, numParam = numParam)

        fun write(typeParam: Int, numParam: Int, value: Long): Slot =
            Slot(isSetter = true, typeParam = typeParam, numParam = numParam, value = value)

        /** Read slot that is blanked when [numParam] is 0 (as done by the original app). */
        fun readOrBlank(typeParam: Int, numParam: Int): Slot =
            if (numParam == 0) blank() else read(typeParam, numParam)
    }
}

/**
 * A slot only carries a value when none of the "no value" flags is set.
 *
 * On real hardware the heater answers with the `empty` (and sometimes `wait`) flag set until the
 * user confirms the connection on its own panel, and the value bytes are zero at that point.
 * Treating such a slot as data is what previously put nonsense on the screen.
 */
val Slot.isUsable: Boolean get() = !isSetter && !isWait && !isEmpty

/** A parsed 20 byte frame. */
data class ParsedFrame(
    val raw: ByteArray,
    val frameType: Int,
    val crcValid: Boolean,
    val slots: List<Slot>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ParsedFrame) return false
        return raw.contentEquals(other.raw) && frameType == other.frameType &&
            crcValid == other.crcValid && slots == other.slots
    }

    override fun hashCode(): Int {
        var result = raw.contentHashCode()
        result = 31 * result + frameType
        result = 31 * result + crcValid.hashCode()
        result = 31 * result + slots.hashCode()
        return result
    }
}

object FrameCodec {

    /** Builds a frame from [slots]. Missing slots are blanked. CRC-8 is appended. */
    fun buildFrame(frameType: Int, slots: List<Slot>): ByteArray {
        val packet = ByteArray(FRAME_SIZE)
        packet[0] = frameType.toByte()
        for (i in 0 until SLOT_COUNT) {
            val slot = slots.getOrElse(i) { Slot.blank() }
            val base = 1 + i * SLOT_SIZE
            var flags = slot.typeParam and 0x0F
            if (slot.isSetter) flags = flags or 0x80
            if (slot.isEmpty) flags = flags or 0x40
            if (slot.isWait) flags = flags or 0x20
            packet[base] = flags.toByte()
            packet[base + 1] = slot.numParam.toByte()
            val v = slot.value
            packet[base + 2] = ((v ushr 24) and 0xFF).toByte()
            packet[base + 3] = ((v ushr 16) and 0xFF).toByte()
            packet[base + 4] = ((v ushr 8) and 0xFF).toByte()
            packet[base + 5] = (v and 0xFF).toByte()
        }
        packet[FRAME_SIZE - 1] = Crc8.compute(packet)
        return packet
    }

    /**
     * Parses a frame. Never throws: a short frame yields an empty slot list and crcValid = false.
     * The caller decides what to do with an invalid CRC.
     */
    fun parseFrame(bytes: ByteArray): ParsedFrame {
        if (bytes.size < FRAME_SIZE) {
            return ParsedFrame(bytes.copyOf(), -1, false, emptyList())
        }
        val frameType = bytes[0].toInt() and 0xFF
        val crcValid = Crc8.compute(bytes) == bytes[FRAME_SIZE - 1]
        val slots = (0 until SLOT_COUNT).map { i ->
            val base = 1 + i * SLOT_SIZE
            val flags = bytes[base].toInt() and 0xFF
            Slot(
                isSetter = (flags and 0x80) != 0,
                isEmpty = (flags and 0x40) != 0,
                isWait = (flags and 0x20) != 0,
                typeParam = flags and 0x0F,
                numParam = bytes[base + 1].toInt() and 0xFF,
                value = ((bytes[base + 2].toLong() and 0xFF) shl 24) or
                    ((bytes[base + 3].toLong() and 0xFF) shl 16) or
                    ((bytes[base + 4].toLong() and 0xFF) shl 8) or
                    (bytes[base + 5].toLong() and 0xFF),
            )
        }
        return ParsedFrame(bytes.copyOf(), frameType, crcValid, slots)
    }
}

/**
 * Control command numbers, i.e. slots with `typeParam` = C written with the setter flag.
 *
 * Recovered from the vendor application (`com.ddinform.advers.bluetooth.Terminal`): every
 * `setCommand…()` method there builds the same frame — `[0] = 1`, a single setter slot with
 * `typeParam = C`, the number below as `numParam` and a zero value:
 *
 * ```
 * setCommandStart()       -> 01 84 01 00 00 00 00 … CRC 09
 * setCommandVentilation() -> 01 84 02 00 00 00 00 …
 * setCommandPump()        -> 01 84 03 00 00 00 00 …
 * setCommandStop()        -> 01 84 04 00 00 00 00 …
 * setCommandBoot()        -> 01 84 06 00 00 00 00 …
 * setCommandWriteSetup()  -> 01 84 07 00 00 00 00 … CRC 74
 * setCommandEraseStory()  -> 01 84 08 00 00 00 00 …
 * setCommandEraseGraph()  -> 01 84 09 00 00 00 00 …
 * ```
 *
 * The second and the last lines are confirmed by the reference frames recorded from the link
 * and pinned down in the tests.
 *
 * This object is a **map of the protocol**, not a menu: the application sends only the numbers
 * listed in [ControlCommand] below. Keeping the rest documented is deliberate — it saves
 * rediscovering them — but nothing outside that enum can reach the wire.
 */
@Suppress("unused")
object CommandParam {
    const val START = 1

    /**
     * Blow-out without ignition.
     *
     * The method exists in the vendor application, but its own interface has no such button, and
     * the user of this heater does not need one: blow-out is something the heater runs by itself
     * as part of start-up and shutdown, not a thing to be triggered from a phone. Not exposed.
     */
    const val VENTILATION = 2

    const val PUMP = 3
    const val STOP = 4

    /** Reboots the heater into the firmware loader. Never sent by this application. */
    const val BOOTLOADER = 6

    /** Writes the setup block back; the payload layout is not verified, so it is not exposed. */
    const val WRITE_SETUP = 7
    const val ERASE_STORY = 8
    const val ERASE_GRAPH = 9
}

/**
 * The commands the application is allowed to send.
 *
 * Three, and that is the whole list. Everything that changes the heater's persistent configuration
 * or restarts it (bootloader, setup write, history erase) is left out until the payload is
 * verified on the bench: a wrong byte there is not recoverable from the phone.
 *
 * C2 (`VENTILATION`) is left out too, for a different reason: it is a heater-internal step, not a
 * user action. The vendor application has the method but no button for it.
 */
enum class ControlCommand(val numParam: Int) {
    /** Ignition and heating at the stored setpoint. */
    START(CommandParam.START),

    /** Normal stop: the heater runs its cool-down and shuts down. */
    STOP(CommandParam.STOP),

    /** Runs the fuel pump / priming. */
    PUMP(CommandParam.PUMP),
}

/** Frame builders. Reads, the pairing registration write and the three control commands. */
object Commands {

    /** Read commands issued to the device. */
    fun getVersion(): ByteArray = FrameCodec.buildFrame(
        FrameType.REQUEST,
        listOf(
            Slot.read(ParamType.F, 41),
            Slot.read(ParamType.F, 42),
            Slot.read(ParamType.F, 43),
        ),
    )

    fun getKey(): ByteArray = FrameCodec.buildFrame(
        FrameType.REQUEST,
        listOf(
            // Reference frame getKey(): the third slot keeps typeParam F with numParam 0,
            // it is NOT blanked.
            Slot.read(ParamType.F, 3),
            Slot.read(ParamType.F, 4),
            Slot.read(ParamType.F, 0),
        ),
    )

    /**
     * The **only** write this application ever performs.
     *
     * The heater stores the identifying bytes of every application that paired with it in the
     * register that is exposed for reading as F3/F4 and for writing as F8/F9. Writing it once
     * makes the heater recognise the application afterwards, which is why the vendor application
     * needs the adapter button pressed only on the very first connection.
     *
     * [pairingKey] is the **eight byte key**, not the whole identifier. The vendor application
     * overwrites offsets 8..15 of its identifier with exactly these bytes; they are a fixed
     * sequence (`09 0A 0B 0C 0D 0E 0F 10`) on a first pairing, not random data. Sending random
     * bytes here is answered with the empty flag and the heater never releases its values.
     */
    fun setKey(pairingKey: ByteArray): ByteArray {
        val first = be32(pairingKey, 0)
        val second = be32(pairingKey, 4)
        return FrameCodec.buildFrame(
            FrameType.REQUEST,
            listOf(
                Slot.write(ParamType.F, FlashParam.FINGERPRINT_WRITE_A, first),
                Slot.write(ParamType.F, FlashParam.FINGERPRINT_WRITE_B, second),
            ),
        )
    }

    /**
     * Control command frame: one setter slot of type C, `numParam` = the command, value zero.
     *
     * This is the only frame family that makes the heater *do* something. It is still sent
     * through the same single write queue as everything else, so it never overlaps with a poll
     * frame in flight.
     */
    fun setCommand(command: ControlCommand): ByteArray = FrameCodec.buildFrame(
        FrameType.REQUEST,
        listOf(Slot.write(ParamType.C, command.numParam, 0)),
    )

    fun getSerialNumberHeater(): ByteArray = FrameCodec.buildFrame(
        FrameType.REQUEST,
        listOf(
            Slot.read(ParamType.F, 59),
            Slot.read(ParamType.F, 60),
            Slot.read(ParamType.F, 61),
        ),
    )

    fun getSerialNumberAdapter(): ByteArray = FrameCodec.buildFrame(
        FrameType.REQUEST,
        listOf(
            Slot.read(ParamType.F, 57),
            Slot.read(ParamType.F, 58),
            Slot.read(ParamType.F, 0),
        ),
    )

    fun getSetup(a: Int, b: Int, c: Int): ByteArray = FrameCodec.buildFrame(
        FrameType.REQUEST,
        listOf(
            Slot.readOrBlank(ParamType.F, a),
            Slot.readOrBlank(ParamType.F, b),
            Slot.readOrBlank(ParamType.F, c),
        ),
    )

    fun getTimers(a: Int, b: Int, c: Int): ByteArray = FrameCodec.buildFrame(
        FrameType.REQUEST,
        listOf(
            Slot.readOrBlank(ParamType.F, a),
            Slot.readOrBlank(ParamType.F, b),
            Slot.readOrBlank(ParamType.F, c),
        ),
    )

    fun getParameters(a: Int, b: Int, c: Int): ByteArray = FrameCodec.buildFrame(
        FrameType.REQUEST,
        listOf(
            Slot.readOrBlank(ParamType.R, a),
            Slot.readOrBlank(ParamType.R, b),
            Slot.readOrBlank(ParamType.R, c),
        ),
    )

    fun getFlags(a: Int, b: Int, c: Int): ByteArray = FrameCodec.buildFrame(
        FrameType.REQUEST,
        listOf(
            Slot.readOrBlank(ParamType.G, a),
            Slot.readOrBlank(ParamType.G, b),
            Slot.readOrBlank(ParamType.G, c),
        ),
    )

    /**
     * Builds read requests covering every number in [range], at most three per frame.
     *
     * Used by the parameter sweep, which walks all numbers instead of guessing the layout.
     * Read-only by construction: only read slots are produced.
     */
    fun readRange(range: IntRange, typeParam: Int): List<ByteArray> =
        range.chunked(SLOT_COUNT).map { chunk ->
            FrameCodec.buildFrame(
                FrameType.REQUEST,
                chunk.map { Slot.readOrBlank(typeParam, it) },
            )
        }

    /**
     * Handshake frame: `[0] = 5`, `[1..16]` = 16 byte device_ID, `[17..18] = 0`, `[19] = 0`.
     * CRC is deliberately not computed for this frame.
     */
    fun hello(deviceId: ByteArray): ByteArray {
        val packet = ByteArray(FRAME_SIZE)
        packet[0] = FrameType.HELLO.toByte()
        for (i in 0 until 16) {
            packet[1 + i] = if (i < deviceId.size) deviceId[i] else 0
        }
        packet[17] = 0
        packet[18] = 0
        packet[FRAME_SIZE - 1] = 0
        return packet
    }

    /**
     * Decodes a frame into a compact, semantically meaningful single line.
     *
     * This text is what ends up in the persistent journal, and it is the main artifact analysed
     * after a remote field test, so it spells out the *meaning* of a frame (parsed temperatures,
     * firmware versions, setup fields) instead of only echoing the raw slots.
     *
     * Frame type 1 is ambiguous on the wire: outgoing frames are read requests, incoming ones
     * carry setup data. [fromDevice] selects the interpretation.
     */
    fun describe(frame: ParsedFrame, fromDevice: Boolean = false): String {
        val body = when (frame.frameType) {
            FrameType.STATE -> describeResponse(frame)
            FrameType.ARRAYS -> describeArray(frame)
            FrameType.REQUEST -> if (fromDevice) describeSetup(frame) else describeRequest(frame)
            FrameType.HELLO -> describeHello(frame)
            else -> "type=${frame.frameType} " + describeSlots(frame)
        }
        return if (frame.crcValid) body else "$body | CRC=BAD"
    }

    /**
     * Incoming type 2: a slot based answer, one entry per requested parameter.
     * Slots the device marks empty / wait / setter carry no value and are shown as markers.
     */
    private fun describeResponse(frame: ParsedFrame): String {
        val slots = frame.readableSlots()
        if (slots.isEmpty()) return "resp (no slots)"
        return slots.joinToString(prefix = "resp ", separator = " ") { slot ->
            buildString {
                append(typeLetter(slot.typeParam))
                append(slot.numParam)
                append('/')
                append(paramName(slot.typeParam, slot.numParam))
                if (slot.isUsable) append('=').append(slot.value)
                if (slot.markers.isNotEmpty()) append('(').append(slot.markers).append(')')
            }
        }
    }

    /** Outgoing type 2 / 1: the read requests that were sent. */
    private fun describeRequest(frame: ParsedFrame): String {
        val slots = frame.readableSlots()
        if (slots.isEmpty()) return "req (no slots)"
        // Make a write unmistakable in the journal: this application writes only when registering
        // a pairing or when the user presses one of the control buttons.
        val prefix = if (slots.any { it.isSetter }) "WRITE" else "req"
        return slots.joinToString(prefix = "$prefix ", separator = " ") { slot ->
            typeLetter(slot.typeParam) + slot.numParam + '/' +
                paramName(slot.typeParam, slot.numParam) + if (slot.isSetter) "*" else ""
        }
    }

    private fun describeArray(frame: ParsedFrame): String {
        frame.graphPoint()?.let { point ->
            return "graph A${ArrayParam.GRAPH} idx=${point.index} t=${point.timeSeconds}s " +
                "U=${point.voltage}V t1=${point.temp1} t2=${point.temp2}"
        }
        frame.storyPoint()?.let { point ->
            return "story A${ArrayParam.STORY} idx=${point.index} unix=${point.timeUnix} " +
                "code=${point.code}"
        }
        return "array " + describeSlots(frame)
    }

    private fun describeHello(frame: ParsedFrame): String {
        val count = frame.raw[1].toInt() and 0xFF
        val values = (1..count.coerceAtMost(FRAME_SIZE - 1)).map { frame.raw[it].toInt() and 0xFF }
        return "hello answer count=$count values=$values"
    }

    private fun describeSetup(frame: ParsedFrame): String {
        val setup = SetupData.parse(frame.raw)
            ?: return "setup (unparsable) " + describeSlots(frame)
        return "setup type=${setup.deviceType} work=${setup.workDays}d" +
            "${setup.workHours}h${setup.workMinutes}m noLimit=${setup.noTimeLimit} " +
            "warmAuto=${setup.warmAuto} warmManual=${setup.warmManual} " +
            "warmSet=${setup.warmSetpoint} preheatSet=${setup.preheatSetpoint} " +
            "pumpIdle=${setup.pumpIdle} pumpEngine=${setup.pumpEngine} " +
            "boiler=${setup.boilerEnabled} boilerSet=${setup.boilerSetpoint} " +
            "external=${setup.externalControl} celsius=${setup.celsius} hour12=${setup.hour12}"
    }

    /** Fallback rendering for frames that carry no known structure. */
    private fun describeSlots(frame: ParsedFrame): String {
        val slots = frame.readableSlots()
        if (slots.isEmpty()) return "(no slots)"
        return slots.joinToString(separator = " ") { slot ->
            typeLetter(slot.typeParam) + slot.numParam + "=" + slot.value +
                if (slot.markers.isNotEmpty()) "(" + slot.markers + ")" else ""
        }
    }

    private fun typeLetter(typeParam: Int): String = when (typeParam) {
        ParamType.F -> "F"
        ParamType.R -> "R"
        ParamType.A -> "A"
        ParamType.C -> "C"
        ParamType.G -> "G"
        ParamType.ANSWER -> "?"
        else -> "_"
    }

    fun toHex(bytes: ByteArray): String = bytes.joinToString(separator = " ") {
        "%02X".format(it.toInt() and 0xFF)
    }
}
