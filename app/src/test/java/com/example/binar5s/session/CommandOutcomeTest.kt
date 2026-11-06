package com.example.binar5s.session

import com.example.binar5s.protocol.ControlCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The verdict on a control command.
 *
 * The heater gives no acknowledgement for a command, so "did the button work" is decided purely
 * by comparing the stage and mode on both sides of it. That comparison is the only thing standing
 * between an honest panel and one that claims success whenever a frame went out, so it is tested
 * on its own, without a session or a device.
 */
class CommandOutcomeTest {

    @Test
    fun `a moved stage counts as the command taking effect`() {
        assertTrue(
            commandMovedTheHeater(stageBefore = 1, stageAfter = 2, modeBefore = 0, modeAfter = 0),
        )
    }

    @Test
    fun `a moved mode alone also counts`() {
        // The power level travels in the mode byte: START on an already running heater changes
        // the mode and leaves the stage where it was.
        assertTrue(
            commandMovedTheHeater(stageBefore = 3, stageAfter = 3, modeBefore = 0, modeAfter = 2),
        )
    }

    @Test
    fun `identical readings mean the heater did nothing`() {
        assertFalse(
            commandMovedTheHeater(stageBefore = 3, stageAfter = 3, modeBefore = 2, modeAfter = 2),
        )
    }

    @Test
    fun `a missing reading never counts as a change`() {
        // The first frames after connecting may still be empty; treating that as a reaction would
        // report every command as accepted on a heater that has not said anything yet.
        assertFalse(
            commandMovedTheHeater(stageBefore = null, stageAfter = 3, modeBefore = null, modeAfter = 2),
        )
        assertFalse(
            commandMovedTheHeater(stageBefore = 3, stageAfter = null, modeBefore = 2, modeAfter = null),
        )
        assertFalse(
            commandMovedTheHeater(stageBefore = null, stageAfter = null, modeBefore = null, modeAfter = null),
        )
    }

    @Test
    fun `the outcome defaults describe a command that has only been queued`() {
        val outcome = CommandOutcome(ControlCommand.PUMP, CommandStatus.QUEUED)
        assertEquals(ControlCommand.PUMP, outcome.command)
        assertEquals(CommandStatus.QUEUED, outcome.status)
        assertEquals(0L, outcome.elapsedMs)
    }

    @Test
    fun `the exposed commands are the ones the panel has buttons for`() {
        // Guards the wiring: a button added to the panel without a command here would crash the
        // `when` in the UI, and a command added here without a button would be dead code.
        assertEquals(
            listOf(ControlCommand.START, ControlCommand.STOP, ControlCommand.PUMP),
            ControlCommand.entries,
        )
    }
}
