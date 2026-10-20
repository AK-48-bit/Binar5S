package com.example.binar5s.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Codec tests on recorded reference frames and on boundary values.
 * These run without a live heater.
 */
class FrameCodecTest {

    private fun hex(text: String): ByteArray =
        text.trim().split(" ").map { it.toInt(16).toByte() }.toByteArray()

    private fun hexOf(bytes: ByteArray): String =
        bytes.joinToString(separator = " ") { "%02X".format(it.toInt() and 0xFF) }

    // ---- reference frames -------------------------------------------------

    @Test
    fun `getVersion matches the reference frame and CRC is 0xC9`() {
        val frame = Commands.getVersion()
        assertEquals(
            "01 01 29 00 00 00 00 01 2A 00 00 00 00 01 2B 00 00 00 00 C9",
            hexOf(frame),
        )
        assertEquals(0xC9.toByte(), frame[19])
    }

    @Test
    fun `getKey matches the reference frame and CRC is 0x9E`() {
        val frame = Commands.getKey()
        assertEquals(
            "01 01 03 00 00 00 00 01 04 00 00 00 00 01 00 00 00 00 00 9E",
            hexOf(frame),
        )
        assertEquals(0x9E.toByte(), frame[19])
    }

    @Test
    fun `getParameters 1 2 3 matches the reference frame and CRC is 0x22`() {
        val frame = Commands.getParameters(1, 2, 3)
        assertEquals(
            "01 02 01 00 00 00 00 02 02 00 00 00 00 02 03 00 00 00 00 22",
            hexOf(frame),
        )
    }

    @Test
    fun `command start frame matches the reference frame and CRC is 0x09`() {
        val frame = FrameCodec.buildFrame(
            FrameType.REQUEST,
            listOf(Slot.write(ParamType.C, 1, 0)),
        )
        assertEquals(
            "01 84 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 09",
            hexOf(frame),
        )
    }

    @Test
    fun `write setup command frame matches the reference frame and CRC is 0x74`() {
        val frame = FrameCodec.buildFrame(
            FrameType.REQUEST,
            listOf(Slot.write(ParamType.C, 7, 0)),
        )
        assertEquals(
            "01 84 07 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 74",
            hexOf(frame),
        )
    }

    @Test
    fun `setUnixTime encodes the timestamp big endian and CRC is 0xEC`() {
        val frame = FrameCodec.buildFrame(
            FrameType.REQUEST,
            listOf(Slot.write(ParamType.R, 4, 1_700_000_000L)),
        )
        assertEquals(
            "01 82 04 65 53 F1 00 00 00 00 00 00 00 00 00 00 00 00 00 EC",
            hexOf(frame),
        )
    }

    @Test
    fun `hello frame carries the device id and has no CRC`() {
        val deviceId = hex("01 02 03 04 05 06 07 08 09 0A 0B 0C 0D 0E 0F 10")
        val frame = Commands.hello(deviceId)
        assertEquals(
            "05 01 02 03 04 05 06 07 08 09 0A 0B 0C 0D 0E 0F 10 00 00 00",
            hexOf(frame),
        )
    }

    // ---- CRC --------------------------------------------------------------

    @Test
    fun `crc8 is computed over the first nineteen bytes`() {
        val frame = hex("01 01 29 00 00 00 00 01 2A 00 00 00 00 01 2B 00 00 00 00 00")
        assertEquals(0xC9.toByte(), Crc8.compute(frame))
    }

    @Test
    fun `parseFrame flags a corrupted CRC`() {
        val good = Commands.getVersion()
        val corrupted = good.copyOf()
        corrupted[5] = (corrupted[5] + 1).toByte()

        assertTrue(FrameCodec.parseFrame(good).crcValid)
        assertFalse(FrameCodec.parseFrame(corrupted).crcValid)
    }

    // ---- slot decoding ----------------------------------------------------

    @Test
    fun `parseFrame decodes the flags numParam and value of every slot`() {
        val frame = hex(
            "01 84 01 00 00 00 00 41 02 00 00 01 2C 01 00 00 00 00 00 00",
        )
        val parsed = FrameCodec.parseFrame(frame)

        assertEquals(1, parsed.frameType)
        assertEquals(3, parsed.slots.size)

        val first = parsed.slots[0]
        assertTrue(first.isSetter)
        assertEquals(ParamType.C, first.typeParam)
        assertEquals(1, first.numParam)
        assertEquals(0L, first.value)

        val second = parsed.slots[1]
        assertFalse(second.isSetter)
        assertEquals(ParamType.F, second.typeParam)
        assertEquals(2, second.numParam)
        assertEquals(300L, second.value)
    }

    /**
     * Real slot flags from the field journal. `0x12` means "usable RAM value", `0x52` means
     * "usable type but no value", `0x71` combines `empty` and `wait`. Getting these wrong is what
     * previously fed garbage onto the screen.
     */
    @Test
    fun `real slot flags are decoded correctly`() {
        val usable = hex("02 12 03 00 00 00 7B 00 00 00 00 00 00 00 00 00 00 00 00 00")
        val usableSlot = FrameCodec.parseFrame(usable).slots[0]
        assertEquals(ParamType.R, usableSlot.typeParam)
        assertEquals(3, usableSlot.numParam)
        assertEquals(123L, usableSlot.value)
        assertTrue(usableSlot.isUsable)

        val empty = hex("02 52 03 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00")
        val emptySlot = FrameCodec.parseFrame(empty).slots[0]
        assertFalse(emptySlot.isUsable)
        assertTrue(emptySlot.isEmpty)

        val wait = hex("02 71 03 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00")
        val waitSlot = FrameCodec.parseFrame(wait).slots[0]
        assertFalse(waitSlot.isUsable)
        assertTrue(waitSlot.isEmpty && waitSlot.isWait)
    }

    // ---- version ----------------------------------------------------------

    @Test
    fun `version is assembled from F41 F42 F43 as extreme bytes`() {
        // Real frame from the field journal: F41=0A011E04, F42=FF1C001E, F43=00000E09
        val frame = hex("02 11 29 0A 01 1E 04 11 2A FF 1C 00 1E 11 2B 00 00 0E 09 FD")
        val parsed = FrameCodec.parseFrame(frame)
        val accumulator = VersionAccumulator().accept(parsed.usableValues(ParamType.F))

        val info = accumulator.toVersionInfo()
        assertNotNull(info)
        assertEquals("10.1.30.4", info!!.heaterVersion)
        assertEquals("255.28.0.30", info.panelVersion)
        assertEquals(0x0E09, info.motohours)
        assertTrue(info.isBinar5s)
    }

    @Test
    fun `a version accumulator without a heater version stays unknown`() {
        assertNull(VersionAccumulator().toVersionInfo())
        val info = VersionAccumulator().accept(mapOf(FlashParam.VERSION_PANEL to 1L))
        assertNull(info.toVersionInfo())
        assertFalse(info.isKnown)
    }

    // ---- setup frame ------------------------------------------------------

    @Test
    fun `setup frame of Binar-5S is decoded`() {
        val bytes = ByteArray(FRAME_SIZE)
        bytes[0] = 1
        bytes[2] = 0 // device type: Binar-5S
        bytes[3] = 1 // days
        bytes[4] = 2 // hours
        bytes[5] = 30 // minutes
        bytes[6] = 1 // no time limit
        bytes[7] = 1 // warm auto
        bytes[8] = 0 // warm manual
        bytes[9] = 25 // warm setpoint
        bytes[10] = 10 // preheat setpoint
        bytes[11] = 1 // pump idle
        bytes[12] = 0 // pump engine
        bytes[13] = 1 // boiler enabled
        bytes[14] = 80 // boiler setpoint
        bytes[15] = 0 // external control
        bytes[16] = 1 // celsius
        bytes[17] = 0 // 12h

        val setup = SetupData.parse(bytes)
        assertNotNull(setup)
        setup!!
        assertEquals(SetupData.DEVICE_TYPE_BINAR_5S, setup.deviceType)
        assertTrue(setup.isBinar5s)
        assertEquals(1, setup.workDays)
        assertEquals(2, setup.workHours)
        assertEquals(30, setup.workMinutes)
        assertTrue(setup.noTimeLimit)
        assertTrue(setup.warmAuto)
        assertFalse(setup.warmManual)
        assertEquals(25, setup.warmSetpoint)
        assertEquals(10, setup.preheatSetpoint)
        assertTrue(setup.pumpIdle)
        assertFalse(setup.pumpEngine)
        assertTrue(setup.boilerEnabled)
        assertEquals(80, setup.boilerSetpoint)
        assertFalse(setup.externalControl)
        assertTrue(setup.celsius)
        assertFalse(setup.hour12)
    }

    // ---- serial numbers ---------------------------------------------------

    @Test
    fun `serial numbers are packed the same way as in the original application`() {
        // assembly 1001 (0x03E9), serial 1234567 (0x12D687)
        val param59 = ((1001L shl 16) or ((1234567L shr 8) and 0xFFFF))
        val param60 = ((1234567L and 0xFF) shl 24)

        val serials = SerialNumbers().applyFlashValues(
            mapOf(FlashParam.HEATER_ASSEMBLY to param59, FlashParam.HEATER_SERIAL to param60),
        )
        assertEquals(1001, serials.heaterAssembly)
        assertEquals(1234567, serials.heaterSerial)
        assertEquals("10011234567", serials.heaterId)
    }

    @Test
    fun `a blank serial number is reported as unknown`() {
        // Real field case: the heater returned zeroed F59/F60, i.e. not programmed.
        val serials = SerialNumbers().applyFlashValues(
            mapOf(FlashParam.HEATER_ASSEMBLY to 0L, FlashParam.HEATER_SERIAL to 0L),
        )
        assertEquals(0, serials.heaterAssembly)
        assertNull(serials.heaterId)
    }

    @Test
    fun `serial numbers are only built once both halves arrived`() {
        val serials = SerialNumbers().applyFlashValues(mapOf(FlashParam.HEATER_ASSEMBLY to 0x03E9_1200L))
        assertNull(serials.heaterId)
    }

    // ---- slot filtering ---------------------------------------------------

    @Test
    fun `usableValues drops empty wait and setter slots`() {
        val frame = hex(
            "02 52 03 00 00 00 00 12 08 00 00 00 4C 12 09 00 00 00 50 00",
        )
        val values = FrameCodec.parseFrame(frame).usableValues(ParamType.R)
        assertEquals(setOf(8, 9), values.keys)
        assertEquals(76L, values[8])
        assertEquals(80L, values[9])
    }
}
