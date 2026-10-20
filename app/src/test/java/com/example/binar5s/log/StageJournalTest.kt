package com.example.binar5s.log

import com.example.binar5s.protocol.DeviceState
import com.example.binar5s.protocol.StageKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The operating journal has to be continuous: a stage is closed with its duration and its closing
 * readings, and the result survives the app being restarted. These tests pin that down, including
 * the awkward cases of a stage interrupted by the app closing and of noisy flapping.
 */
class StageJournalTest {

    @get:Rule
    val folder = TemporaryFolder()

    private var clock = 1_700_000_000_000L

    private fun journal(dir: File = folder.root) = StageJournal(dir)

    /** A reading. `stage` and `mode` are the raw R10/R11 bytes. */
    private fun state(
        stage: Int?,
        mode: Int?,
        liquid: Int? = 40,
        voltage: Float? = 13.0f,
        fault: Int? = 0,
    ) = DeviceState(
        voltage = voltage,
        tempLiquid = liquid,
        faultCode = fault,
        stage = stage,
        mode = mode,
    )

    private fun advance(ms: Long): Long {
        clock += ms
        return clock
    }

    // ---- transitions -----------------------------------------------------

    @Test
    fun `a stage change closes the previous stay with its duration and end readings`() {
        val journal = journal()

        journal.onState(state(2, 3, liquid = 24, voltage = 12.6f), linkLost = false, nowMs = clock)
        val end = advance(5 * 60_000)
        journal.onState(state(3, 2, liquid = 50, voltage = 13.6f), linkLost = false, nowMs = end)

        val records = journal.records.value
        assertEquals(1, records.size)

        val closed = records.single()
        assertEquals(StageKind.IGNITION, closed.kind)
        assertEquals(13, closed.number)
        assertEquals(5 * 60_000L, closed.durationMs)
        assertEquals(50, closed.endLiquidTemp)
        assertEquals(13.6f, closed.endVoltage ?: 0f, 0.001f)
        // The new stage is already running.
        assertEquals(StageKind.RUNNING, journal.current.value?.kind)
    }

    @Test
    fun `repeated readings of the same stage produce no extra records`() {
        val journal = journal()
        repeat(50) {
            journal.onState(state(3, 2), linkLost = false, nowMs = advance(100))
        }
        assertTrue("no stage has ended yet", journal.records.value.isEmpty())
        assertEquals(StageKind.RUNNING, journal.current.value?.kind)
    }

    @Test
    fun `a power change is a transition of its own`() {
        val journal = journal()

        journal.onState(state(3, 0), linkLost = false, nowMs = clock)
        journal.onState(state(3, 2), linkLost = false, nowMs = advance(2_000))

        assertEquals(1, journal.records.value.size)
        // (3,0) is the low power wording, (3,2) the high one: both are stage 3 but read differently.
        assertEquals(1, journal.records.value.single().power)
        assertEquals(3, journal.current.value?.power)
    }

    @Test
    fun `a reading without stage or mode is ignored`() {
        val journal = journal()
        journal.onState(state(null, null), linkLost = false, nowMs = clock)
        assertNull(journal.current.value)
        assertTrue(journal.records.value.isEmpty())
    }

    @Test
    fun `very short stays are treated as noise and not recorded`() {
        val journal = journal()

        journal.onState(state(2, 3), linkLost = false, nowMs = clock)
        // 300 ms later the stage flips again: that is flapping, not an operating stage.
        journal.onState(state(3, 2), linkLost = false, nowMs = advance(300))

        assertTrue(journal.records.value.isEmpty())
    }

    // ---- closing ---------------------------------------------------------

    @Test
    fun `losing the link closes the running stage`() {
        val journal = journal()

        journal.onState(state(3, 2, liquid = 61, voltage = 13.4f), linkLost = false, nowMs = clock)
        journal.onState(state(null, null), linkLost = true, nowMs = advance(60_000))

        assertEquals(1, journal.records.value.size)
        val closed = journal.records.value.single()
        assertEquals(60_000L, closed.durationMs)
        assertEquals(61, closed.endLiquidTemp)
        assertNull(journal.current.value)
    }

    @Test
    fun `disconnecting closes the running stage`() {
        val journal = journal()

        journal.onState(state(4, 0), linkLost = false, nowMs = clock)
        journal.onLinkDown(advance(30_000))

        assertEquals(1, journal.records.value.size)
        assertEquals(StageKind.COMPLETION, journal.records.value.single().kind)
    }

    // ---- persistence -----------------------------------------------------

    @Test
    fun `records survive a restart`() {
        val dir = folder.root

        journal(dir).apply {
            onState(state(2, 3), linkLost = false, nowMs = clock)
            onState(state(3, 2), linkLost = false, nowMs = advance(90_000))
            onState(state(4, 0), linkLost = false, nowMs = advance(90_000))
            onLinkDown(advance(10_000))
        }

        // Fresh instance over the same directory, as after a restart. Three stays were closed:
        // ignition and running by the stage changes, completion by the link going down.
        val reloaded = journal(dir)
        assertEquals(3, reloaded.records.value.size)
        assertEquals(
            listOf(StageKind.COMPLETION, StageKind.RUNNING, StageKind.IGNITION),
            reloaded.records.value.map { it.kind },
        )
        assertNull("nothing is running after a restart", reloaded.current.value)
        assertTrue(reloaded.historyFile.exists())
    }

    @Test
    fun `a stage interrupted by the app closing is still recorded`() {
        val dir = folder.root

        // Stage starts, then the process disappears without a chance to close it.
        journal(dir).onState(state(2, 3, liquid = 33), linkLost = false, nowMs = clock)

        val reloaded = journal(dir)
        assertEquals(1, reloaded.records.value.size)
        assertEquals(StageKind.IGNITION, reloaded.records.value.single().kind)
        assertEquals(33, reloaded.records.value.single().endLiquidTemp)
        // Nothing is running after the restart until data arrives again.
        assertNull(reloaded.current.value)
    }

    @Test
    fun `clearing removes the history but keeps the running stage`() {
        val journal = journal()

        journal.onState(state(2, 3), linkLost = false, nowMs = clock)
        journal.onState(state(3, 2), linkLost = false, nowMs = advance(5_000))
        assertEquals(1, journal.records.value.size)

        journal.clear()

        assertTrue(journal.records.value.isEmpty())
        assertNotNull("the stage in progress is not history", journal.current.value)
    }

    @Test
    fun `a malformed line is skipped instead of breaking the load`() {
        val dir = folder.root
        val sep = '\u001F'
        val file = File(dir, "stage_history.log")
        file.writeText(
            listOf(
                "not a record",
                "1700000000000${sep}5000${sep}3${sep}RUNNING${sep}2${sep}50${sep}13.6${sep}0",
                "${sep}broken${sep}",
            ).joinToString("\n"),
        )

        val journal = journal(dir)
        assertEquals(1, journal.records.value.size)
        assertEquals(StageKind.RUNNING, journal.records.value.single().kind)
    }

    @Test
    fun `a record survives the text format round trip`() {
        val original = StageRecord(
            startedAtMs = 1_700_000_000_000L,
            durationMs = 123_456L,
            number = 13,
            kind = StageKind.IGNITION,
            power = 0,
            endLiquidTemp = -7,
            endVoltage = 12.4f,
            endFaultCode = 3,
        )
        assertEquals(original, StageJournal.decode(original.encode()))
    }

    @Test
    fun `a record with missing closing readings round trips too`() {
        val original = StageRecord(
            startedAtMs = 1L,
            durationMs = 2L,
            number = 0,
            kind = StageKind.READY,
            power = 0,
            endLiquidTemp = null,
            endVoltage = null,
            endFaultCode = null,
        )
        assertEquals(original, StageJournal.decode(original.encode()))
    }
}
