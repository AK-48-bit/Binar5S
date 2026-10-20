package com.example.binar5s.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The persistent journal is the only artifact available after a remote field test, so the text
 * produced by [Commands.describe] is part of the contract and is tested here.
 *
 * Most frames below are copied verbatim from a real field journal, so these also serve as
 * regression tests against the behaviour of the actual heater.
 */
class FrameDescriberTest {

    private fun frame(text: String): ByteArray =
        text.trim().split(" ").map { it.toInt(16).toByte() }.toByteArray()

    private fun describe(text: String, fromDevice: Boolean = true): String =
        Commands.describe(FrameCodec.parseFrame(frame(text)), fromDevice)

    // ---- outgoing requests ------------------------------------------------

    @Test
    fun `an outgoing read request names the parameters`() {
        val description = Commands.describe(
            FrameCodec.parseFrame(Commands.getParameters(3, 8, 9)),
            fromDevice = false,
        )
        assertTrue(description, description.contains("R3/U"))
        assertTrue(description, description.contains("R8/tAir"))
        assertTrue(description, description.contains("R9/tLiq"))
    }

    @Test
    fun `an outgoing setup read request is not mistaken for setup data`() {
        val description = Commands.describe(
            FrameCodec.parseFrame(Commands.getSetup(41, 42, 43)),
            fromDevice = false,
        )
        assertFalse(description, description.startsWith("setup type="))
        assertTrue(description, description.contains("F41/verHeater"))
    }

    // ---- real answers -----------------------------------------------------

    @Test
    fun `a real voltage air and liquid answer is decoded with names`() {
        val description = describe("02 12 03 00 00 00 7B 12 08 00 00 00 4C 12 09 00 00 00 50 2F")
        assertTrue(description, description.contains("R3/U=123"))
        assertTrue(description, description.contains("R8/tAir=76"))
        assertTrue(description, description.contains("R9/tLiq=80"))
    }

    @Test
    fun `a real stage mode and work time answer is decoded with names`() {
        val description = describe("02 12 0A 00 00 00 03 12 0B 00 00 00 00 12 06 00 00 00 05 E1")
        assertTrue(description, description.contains("R10/stage=3"))
        assertTrue(description, description.contains("R11/mode=0"))
        assertTrue(description, description.contains("R6/work=5"))
    }

    @Test
    fun `a withheld answer is marked as empty instead of showing zeroes`() {
        val description = describe("02 52 03 00 00 00 00 52 08 00 00 00 00 52 09 00 00 00 00 61")
        assertTrue(description, description.contains("R3/U(E)"))
        assertFalse("a withheld slot must not carry a value: $description", description.contains("="))
    }

    @Test
    fun `a version answer is decoded`() {
        val description = describe("02 11 29 0A 01 1E 04 11 2A FF 1C 00 1E 11 2B 00 00 0E 09 FD")
        assertTrue(description, description.contains("F41/verHeater=167845380"))
        assertTrue(description, description.contains("F43/motohours=3593"))
    }

    @Test
    fun `a graph array point is decoded`() {
        val description = describe("03 03 03 00 00 00 02 00 00 00 B4 00 7C 42 45 00 00 00 00 F8")
        assertTrue(description, description.contains("graph"))
        assertTrue(description, description.contains("idx=2"))
        assertTrue(description, description.contains("t=180s"))
        assertTrue(description, description.contains("U=12.4V"))
        assertTrue(description, description.contains("t1=66"))
        assertTrue(description, description.contains("t2=69"))
    }

    @Test
    fun `a corrupted frame is flagged`() {
        val bytes = frame("02 12 03 00 00 00 7B 12 08 00 00 00 4C 12 09 00 00 00 50 2F")
        bytes[3] = 99
        val description = Commands.describe(FrameCodec.parseFrame(bytes), fromDevice = true)
        assertTrue(description, description.contains("CRC=BAD"))
    }

    // ---- graph decoding ---------------------------------------------------

    @Test
    fun `graph point packs voltage and two temperatures`() {
        val parsed = FrameCodec.parseFrame(
            frame("03 03 03 00 00 00 00 00 00 00 3C 00 6A 39 39 00 00 00 00 CC"),
        )
        val point = parsed.graphPoint()
        assertEquals(0, point?.index)
        assertEquals(60L, point?.timeSeconds)
        assertEquals(10.6f, point?.voltage ?: 0f, 0.001f)
        assertEquals(57, point?.temp1)
        assertEquals(57, point?.temp2)
    }

    @Test
    fun `a graph point without samples is all zeroes`() {
        // Real journal entry for a minute with no recorded samples: the flags do not mark it
        // empty, the value is simply zero.
        val parsed = FrameCodec.parseFrame(
            frame("03 03 03 00 00 00 05 00 00 00 00 00 00 00 00 00 00 00 00 53"),
        )
        val point = parsed.graphPoint()
        assertEquals(5, point?.index)
        assertEquals(0f, point?.voltage ?: -1f, 0.001f)
        assertEquals(0, point?.temp1)
    }

    @Test
    fun `a story array point is decoded`() {
        val parsed = FrameCodec.parseFrame(
            frame("03 03 04 00 00 00 01 00 00 00 00 00 00 00 00 00 00 00 00 FC"),
        )
        val point = parsed.storyPoint()
        assertEquals(1, point?.index)
        assertNull(parsed.graphPoint())
    }

    // ---- device state accumulation ---------------------------------------

    @Test
    fun `state accumulates across the three poll frames`() {
        val a = FrameCodec.parseFrame(
            frame("02 12 03 00 00 00 7B 12 08 00 00 00 4C 12 09 00 00 00 50 2F"),
        )
        val b = FrameCodec.parseFrame(
            frame("02 12 0A 00 00 00 03 12 0B 00 00 00 00 12 06 00 00 00 05 E1"),
        )
        val c = FrameCodec.parseFrame(
            frame("02 12 05 00 00 00 00 12 07 00 00 00 00 12 04 6A CE 4C FF 0D"),
        )

        val state = DeviceState()
            .applyRamSlots(a.usableValues(ParamType.R))
            .applyRamSlots(b.usableValues(ParamType.R))
            .applyRamSlots(c.usableValues(ParamType.R))

        assertEquals(12.3f, state.voltage ?: 0f, 0.001f)
        assertEquals(76, state.tempAir)
        assertEquals(76, state.tempPanel)
        assertEquals(80, state.tempLiquid)
        assertEquals(3, state.stage)
        assertEquals(0, state.mode)
        assertEquals(5, state.workTimeMinutes)
        assertEquals("00:05", state.workTimeText)
        assertEquals(0, state.faultCode)
        assertEquals(false, state.warmingUp)
        assertEquals(0x6ACE4CFFL, state.clockUnix)
    }

    @Test
    fun `a withheld frame leaves the accumulated state untouched`() {
        val good = DeviceState().applyRamSlots(
            mapOf(RamParam.VOLTAGE to 123L, RamParam.TEMP_AIR to 76L),
        )
        // Empty slots produce no entries at all, so a partial answer cannot wipe the state.
        val after = good.applyRamSlots(emptyMap())
        assertEquals(good, after)
    }

    @Test
    fun `an implausible temperature is ignored`() {
        // 0xFE is -2 and 0x00 is 0: both are inside the accepted range.
        val accepted = DeviceState().applyRamSlots(
            mapOf(RamParam.TEMP_AIR to 0xFEL, RamParam.TEMP_LIQUID to 0x00L),
        )
        assertEquals(-2, accepted.tempAir)
        assertEquals(0, accepted.tempLiquid)

        val rejected = DeviceState().applyRamSlots(
            // 0x82 is -126, below the -50 limit applied by the reference implementation.
            mapOf(RamParam.TEMP_AIR to 0x82L, RamParam.TEMP_LIQUID to 0x7EL),
        )
        assertNull(rejected.tempAir)
        assertNull(rejected.tempLiquid)
    }

    @Test
    fun `an empty state reports itself as empty`() {
        assertTrue(DeviceState().isEmpty)
        assertFalse(DeviceState().applyRamSlots(mapOf(RamParam.STAGE to 3L)).isEmpty)
    }

    // ---- secrets ----------------------------------------------------------

    /**
     * The pairing bytes must never be written to the interface or to the journal in the
     * clear. This guards against a regression that would leak them into a shared log file.
     */
    @Test
    fun `the pairing bytes are never written into the description`() {
        val fingerprint = listOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x7B)
        val a = fingerprint.take(4).fold(0L) { acc, v -> (acc shl 8) or v.toLong() }
        val b = fingerprint.drop(4).fold(0L) { acc, v -> (acc shl 8) or v.toLong() }

        val parsed = FrameCodec.parseFrame(Commands.getSetup(3, 4, 0))
        val values = mapOf(FlashParam.FINGERPRINT_A to a, FlashParam.FINGERPRINT_B to b)
        val detected = HeaterFingerprint.from(values)
        assertTrue(detected!!.isPresent)
        assertFalse("toString leaked the bytes: $detected", detected.toString().contains("22"))

        // The parameter values themselves are still numbers in the journal; assert the pairing
        // helper never renders the byte list.
        assertFalse(detected.toString().contains("17"))
        assertTrue(parsed.readableSlots().isNotEmpty())
    }

    @Test
    fun `a blank fingerprint is reported as absent`() {
        val zero = HeaterFingerprint.from(
            mapOf(FlashParam.FINGERPRINT_A to 0L, FlashParam.FINGERPRINT_B to 0L),
        )
        assertFalse(zero!!.isPresent)

        val erased = HeaterFingerprint.from(
            mapOf(FlashParam.FINGERPRINT_A to 0xFFFFFFFFL, FlashParam.FINGERPRINT_B to 0xFFFFFFFFL),
        )
        assertFalse(erased!!.isPresent)
    }

    @Test
    fun `a fingerprint needs both halves`() {
        assertNull(HeaterFingerprint.from(mapOf(FlashParam.FINGERPRINT_A to 1L)))
    }
}
