package com.example.binar5s.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stage table was recovered from the vendor application's APK, so it is pinned down here.
 *
 * The first test is the important one: a real recorded start-up cycle has to come out in the
 * physical order ignition → chamber heating → running → completion → ready. If the table were
 * wrong, that sequence would not make sense.
 */
class StageTest {

    @Test
    fun `a recorded start-up cycle reads in the physical order`() {
        // Real sequence from a field log, in order.
        val cycle = listOf(
            Triple(2 to 3, StageKind.IGNITION, 13),
            Triple(2 to 6, StageKind.HEATING, 14),
            Triple(3 to 2, StageKind.RUNNING, 3),
            Triple(4 to 0, StageKind.COMPLETION, 4),
            Triple(0 to 1, StageKind.READY, HeaterStage.READY_NUMBER),
        )

        cycle.forEach { (input, kind, number) ->
            val stage = HeaterStage.of(input.first, input.second)
            assertEquals("kind for $input", kind, stage.kind)
            assertEquals("number for $input", number, stage.number)
        }
    }

    @Test
    fun `stage 0 maps by mode`() {
        assertEquals(12, HeaterStage.of(0, 2).number)
        assertEquals(6, HeaterStage.of(0, 4).number)
        assertEquals(StageKind.REFILL, HeaterStage.of(0, 4).kind)
        assertEquals(1, HeaterStage.of(0, 0).number)
        assertEquals(1, HeaterStage.of(0, 3).number)
    }

    @Test
    fun `stage 1 maps by mode`() {
        assertEquals(11, HeaterStage.of(1, 0).number)
        assertEquals(StageKind.WAITING, HeaterStage.of(1, 0).kind)
        assertEquals(7, HeaterStage.of(1, 1).number)
        assertEquals(StageKind.BLOCKED, HeaterStage.of(1, 1).kind)
        assertEquals(1, HeaterStage.of(1, 2).number)
    }

    @Test
    fun `stage 2 is ignition unless the mode is six`() {
        listOf(0, 1, 2, 3, 4, 5, 7, 8).forEach { mode ->
            assertEquals("mode $mode", StageKind.IGNITION, HeaterStage.of(2, mode).kind)
        }
        assertEquals(StageKind.HEATING, HeaterStage.of(2, 6).kind)
    }

    @Test
    fun `stage 3 selects the power level`() {
        assertEquals(1, HeaterStage.of(3, 0).power)
        assertEquals(2, HeaterStage.of(3, 8).power)
        assertEquals(3, HeaterStage.of(3, 2).power)
        assertEquals(StageKind.RUNNING, HeaterStage.of(3, 0).kind)
        assertEquals(StageKind.RUNNING, HeaterStage.of(3, 8).kind)
    }

    @Test
    fun `stage 3 maps the specialised modes`() {
        assertEquals(12, HeaterStage.of(3, 4).number)
        assertEquals(12, HeaterStage.of(3, 6).number)
        assertEquals(StageKind.BLOWING, HeaterStage.of(3, 4).kind)
        assertEquals(11, HeaterStage.of(3, 5).number)
        assertEquals(10, HeaterStage.of(3, 7).number)
        assertEquals(StageKind.PUMP, HeaterStage.of(3, 7).kind)
    }

    @Test
    fun `stage 4 is completion`() {
        assertEquals(4, HeaterStage.of(4, 0).number)
        assertEquals(StageKind.COMPLETION, HeaterStage.of(4, 0).kind)
        assertEquals(4, HeaterStage.of(4, 9).number)
    }

    @Test
    fun `an unknown stage falls back to the unknown kind`() {
        assertEquals(1, HeaterStage.of(5, 0).number)
        assertEquals(StageKind.UNKNOWN, HeaterStage.of(5, 0).kind)
        assertEquals(StageKind.UNKNOWN, HeaterStage.of(99, 99).kind)
    }

    @Test
    fun `ready overrides the table`() {
        val stage = HeaterStage.of(0, 1)
        assertEquals(StageKind.READY, stage.kind)
        assertEquals(HeaterStage.READY_NUMBER, stage.number)
        assertEquals(0, stage.power)
    }

    @Test
    fun `the reachable kinds for stages 0 to 4 are exactly the expected ones`() {
        val reachable = buildSet {
            for (stage in 0..4) {
                for (mode in 0..9) add(HeaterStage.of(stage, mode).kind)
            }
        }
        val expected = setOf(
            StageKind.RUNNING,
            StageKind.COMPLETION,
            StageKind.PUMP,
            StageKind.REFILL,
            StageKind.BLOCKED,
            StageKind.WAITING,
            StageKind.BLOWING,
            StageKind.IGNITION,
            StageKind.HEATING,
            StageKind.READY,
            StageKind.UNKNOWN,
        )
        assertEquals(expected, reachable)
    }

    /**
     * Stages 5, 8 and 9 are never produced by the table for this device, even though the vendor
     * app has wording for them. Pinned down so a future "tidy-up" does not start inventing them.
     */
    @Test
    fun `numbers the table never produces are not invented`() {
        val produced = buildSet {
            for (stage in 0..4) {
                for (mode in 0..9) add(HeaterStage.of(stage, mode).number)
            }
        }
        assertTrue("2 must not be produced", 2 !in produced)
        assertTrue("5 must not be produced", 5 !in produced)
        assertTrue("8 must not be produced", 8 !in produced)
        assertTrue("9 must not be produced", 9 !in produced)
        assertEquals(setOf(0, 1, 3, 4, 6, 7, 10, 11, 12, 13, 14), produced)
    }

    @Test
    fun `the power level is only reported while running`() {
        for (stage in 0..4) {
            for (mode in 0..9) {
                val result = HeaterStage.of(stage, mode)
                if (result.kind != StageKind.RUNNING) {
                    assertEquals("power for $stage/$mode", 0, result.power)
                } else {
                    assertTrue("power for $stage/$mode", result.power in 0..3)
                }
            }
        }
    }
}
