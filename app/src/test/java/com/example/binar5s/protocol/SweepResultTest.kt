package com.example.binar5s.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sweep result drives the parameter map, so its three buckets have to
 * stay distinct: a number with a value, a number that exists but has no data, and a number the
 * device never echoes at all mean very different things.
 *
 * The frames below are real answers recorded from the heater.
 */
class SweepResultTest {

    private fun frame(text: String): ByteArray =
        text.trim().split(" ").map { it.toInt(16).toByte() }.toByteArray()

    private fun slots(text: String): List<SlotValue> =
        FrameCodec.parseFrame(frame(text)).readableSlots()

    @Test
    fun `a slot with a value lands in the value bucket`() {
        // Real answer to getSetup(1,2,3): F1 and F2 empty, F3 carries data.
        val result = SweepResult()
        result.record(ParamType.F, slots("02 51 01 00 00 00 00 51 02 00 00 00 00 11 03 97 98 5E F9 D2"))

        assertEquals(mapOf(3 to 2543345401L), result.valuesWithData)
        assertEquals(setOf(1, 2), result.echoedWithoutData)
        assertEquals(emptyList<Int>(), result.notEchoed(1..3))
    }

    @Test
    fun `a number the device never echoes is reported as absent`() {
        // Real answer to getSetup(7,8,9): only F7 comes back, F8 and F9 are not echoed at all.
        val result = SweepResult()
        result.record(ParamType.F, slots("02 51 07 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 86"))

        assertEquals(emptyMap<Int, Long>(), result.valuesWithData)
        assertEquals(setOf(7), result.echoedWithoutData)
        assertEquals(listOf(8, 9), result.notEchoed(7..9))
    }

    @Test
    fun `a later empty answer cannot demote a number that had a value`() {
        val result = SweepResult()
        result.record(ParamType.F, slots("02 11 29 0A 01 1E 04 11 2A FF 1C 00 1E 11 2B 00 00 0E 09 FD"))
        assertEquals(setOf(41, 42, 43), result.valuesWithData.keys)

        // The poll cycle keeps asking for the same numbers and they come back empty.
        result.record(ParamType.F, slots("02 51 29 00 00 00 00 51 2A 00 00 00 00 51 2B 00 00 00 00 00"))

        assertEquals(setOf(41, 42, 43), result.valuesWithData.keys)
        assertTrue(result.echoedWithoutData.isEmpty())
    }

    @Test
    fun `ram and flash parameters are tracked independently`() {
        val flash = SweepResult()
        val ram = SweepResult()
        val all = slots("02 12 03 00 00 00 7B 00 00 00 00 00 00 00 00 00 00 00 00 00")
        flash.record(ParamType.F, all)
        ram.record(ParamType.R, all)

        // A type R slot must not appear in the flash bucket, and the other way round.
        assertTrue(flash.valuesWithData.isEmpty())
        assertTrue(flash.echoedWithoutData.isEmpty())
        assertEquals(mapOf(3 to 123L), ram.valuesWithData)
    }

    @Test
    fun `command and answer slots are ignored`() {
        val result = SweepResult()
        val command = FrameCodec.buildFrame(
            FrameType.REQUEST,
            listOf(Slot.write(ParamType.C, 7, 0)),
        )
        result.record(ParamType.C, FrameCodec.parseFrame(command).readableSlots())
        assertTrue(result.isEmpty)
    }
}
