package com.example.binar5s.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Control commands, checked against the vendor application and the recorded reference frames.
 *
 * The numbers come from `com.ddinform.advers.bluetooth.Terminal`: every `setCommand…()` there
 * builds one setter slot with `typeParam = C`, its own `numParam` and a zero value. Two of those
 * frames were captured from the link and are pinned down in the documentation, which is what
 * makes the rest of the table trustworthy — if the shape ever drifts, these tests fail.
 */
class ControlCommandTest {

    private fun hexOf(bytes: ByteArray): String =
        bytes.joinToString(separator = " ") { "%02X".format(it.toInt() and 0xFF) }

    private fun parse(frame: ByteArray): ParsedFrame = FrameCodec.parseFrame(frame)

    @Test
    fun `start matches the recorded reference frame`() {
        assertEquals(
            "01 84 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 09",
            hexOf(Commands.setCommand(ControlCommand.START)),
        )
    }

    @Test
    fun `the command numbers are the ones the vendor application uses`() {
        assertEquals(1, ControlCommand.START.numParam)
        assertEquals(3, ControlCommand.PUMP.numParam)
        assertEquals(4, ControlCommand.STOP.numParam)
    }

    @Test
    fun `every command is one C setter slot carrying a zero value`() {
        ControlCommand.entries.forEach { command ->
            val raw = Commands.setCommand(command)
            val frame = parse(raw)

            assertTrue("${command.name}: CRC must be valid", frame.crcValid)
            assertEquals("${command.name}: frame type", FrameType.REQUEST, frame.frameType)

            val slot = frame.slots[0]
            assertTrue("${command.name}: slot 0 must be a setter", slot.isSetter)
            assertEquals("${command.name}: typeParam", ParamType.C, slot.typeParam)
            assertEquals("${command.name}: numParam", command.numParam, slot.numParam)
            assertEquals("${command.name}: value must be zero", 0L, slot.value)

            // Two frames in flight are impossible, so a command never carries a read alongside.
            assertEquals("${command.name}: unused slot 1", Slot.blank(), frame.slots[1])
            assertEquals("${command.name}: unused slot 2", Slot.blank(), frame.slots[2])
            assertEquals(
                "${command.name}: flags byte is isSetter | C",
                0x84,
                raw[1].toInt() and 0xFF,
            )
        }
    }

    @Test
    fun `leaving out a digit changes the CRC, not just the number`() {
        val start = Commands.setCommand(ControlCommand.START)
        val stop = Commands.setCommand(ControlCommand.STOP)
        assertEquals(1, start[2].toInt() and 0xFF)
        assertEquals(4, stop[2].toInt() and 0xFF)
        assertNotEquals(start[19], stop[19])
    }

    @Test
    fun `the journal names a command instead of only its number`() {
        val description = Commands.describe(
            parse(Commands.setCommand(ControlCommand.START)),
            fromDevice = false,
        )
        assertEquals("WRITE C1/start*", description)
    }

    /**
     * The heater's configuration and its firmware loader are deliberately out of reach: the
     * payload of a setup write is not verified, and a stray bootloader command would leave the
     * user with a heater that has to be power cycled.
     */
    @Test
    fun `this build exposes no command that rewrites the heater`() {
        val forbidden = setOf(
            CommandParam.BOOTLOADER,
            CommandParam.WRITE_SETUP,
            CommandParam.ERASE_STORY,
            CommandParam.ERASE_GRAPH,
        )
        val exposed = ControlCommand.entries.map { it.numParam }.toSet()
        assertTrue("exposed commands: $exposed", exposed.intersect(forbidden).isEmpty())
    }

    /**
     * C2 is a heater-internal step, not a user action: the vendor interface has no button for it
     * and the owner of the heater does not need one. Kept in [CommandParam] as documentation of
     * the protocol, but never offered as a button and never reachable from the enum.
     */
    @Test
    fun `the blow-out command is documented but not exposed`() {
        assertEquals(2, CommandParam.VENTILATION)
        assertFalse(ControlCommand.entries.any { it.numParam == CommandParam.VENTILATION })
    }
}
