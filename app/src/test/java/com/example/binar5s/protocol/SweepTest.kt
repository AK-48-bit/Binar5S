package com.example.binar5s.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The parameter sweep exists to discover the real parameter layout from a single field log.
 * These tests hold its two safety properties: it covers every number exactly once, and
 * it can never produce a write.
 */
class SweepTest {

    @Test
    fun `every requested number appears exactly once`() {
        val frames = Commands.readRange(1..70, ParamType.F)
        val numbers = frames.flatMap { frame ->
            FrameCodec.parseFrame(frame).readableSlots().map { it.numParam }
        }
        assertEquals((1..70).toList(), numbers)
    }

    @Test
    fun `a frame carries at most three numbers`() {
        Commands.readRange(1..70, ParamType.F).forEach { frame ->
            assertTrue(
                "a frame must not exceed $SLOT_COUNT slots",
                FrameCodec.parseFrame(frame).readableSlots().size <= SLOT_COUNT,
            )
        }
    }

    @Test
    fun `a range that is not a multiple of three is handled`() {
        val frames = Commands.readRange(1..20, ParamType.R)
        val numbers = frames.flatMap { frame ->
            FrameCodec.parseFrame(frame).readableSlots().map { it.numParam }
        }
        assertEquals((1..20).toList(), numbers)
        assertEquals(7, frames.size)
    }

    @Test
    fun `a single element range yields one frame`() {
        val frames = Commands.readRange(41..41, ParamType.F)
        assertEquals(1, frames.size)
        val slots = FrameCodec.parseFrame(frames.single()).readableSlots()
        assertEquals(1, slots.size)
        assertEquals(41, slots.single().numParam)
    }

    /** A sweep must never be able to write to the heater: no setter flag, no command type. */
    @Test
    fun `sweep frames are strictly read only`() {
        val frames = Commands.readRange(1..70, ParamType.F) +
            Commands.readRange(1..20, ParamType.R)

        frames.forEach { frame ->
            val parsed = FrameCodec.parseFrame(frame)
            val slots = parsed.readableSlots()
            assertEquals("a sweep frame must be a request", FrameType.REQUEST, parsed.frameType)
            assertTrue("a sweep frame must have at least one slot", slots.isNotEmpty())
            slots.forEach { slot ->
                assertFalse("a sweep slot must not be a setter", slot.isSetter)
                assertFalse("a sweep slot must not be a command", slot.typeParam == ParamType.C)
                assertTrue(
                    "a sweep slot must be a read of F or R",
                    slot.typeParam == ParamType.F || slot.typeParam == ParamType.R,
                )
            }
            assertTrue("a sweep frame must carry a valid CRC", parsed.crcValid)
        }
    }

    @Test
    fun `the sweep covers the parameter numbers that are actually used`() {
        val flashNumbers = Commands.readRange(1..70, ParamType.F)
            .flatMap { FrameCodec.parseFrame(it).readableSlots().map { s -> s.numParam } }
            .toSet()
        listOf(
            FlashParam.FINGERPRINT_A,
            FlashParam.FINGERPRINT_B,
            FlashParam.VERSION_HEATER,
            FlashParam.VERSION_PANEL,
            FlashParam.MOTO_HOURS,
            FlashParam.ADAPTER_ASSEMBLY,
            FlashParam.ADAPTER_SERIAL,
            FlashParam.HEATER_ASSEMBLY,
            FlashParam.HEATER_SERIAL,
        ).forEach { assertTrue("F$it must be swept", flashNumbers.contains(it)) }

        val ramNumbers = Commands.readRange(1..20, ParamType.R)
            .flatMap { FrameCodec.parseFrame(it).readableSlots().map { s -> s.numParam } }
            .toSet()
        listOf(
            RamParam.VOLTAGE,
            RamParam.CLOCK,
            RamParam.WARMING_UP,
            RamParam.WORK_TIME,
            RamParam.FAULT_CODE,
            RamParam.TEMP_AIR,
            RamParam.TEMP_LIQUID,
            RamParam.STAGE,
            RamParam.MODE,
        ).forEach { assertTrue("R$it must be swept", ramNumbers.contains(it)) }
    }
}
