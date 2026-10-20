package com.example.binar5s.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The registration write is the only write this application performs, so its shape is pinned down
 * here: which parameters it targets, which eight bytes it carries, and that "already paired" is
 * decided by reading the register back rather than by assuming.
 *
 * The single most important fact encoded in this file: the key is **not random**. The vendor
 * application overwrites offsets 8..15 of its identifier with a stored key whose default is the
 * fixed sequence `9, 10, 11, 12, 13, 14, 15, 16`. Sending random bytes is answered with the empty
 * flag and the heater never releases its values.
 */
class PairingTest {

    /** The key a fresh install of the vendor application would send. */
    private val defaultKey = byteArrayOf(9, 10, 11, 12, 13, 14, 15, 16)

    private fun hexOf(bytes: ByteArray): String =
        bytes.joinToString(separator = " ") { "%02X".format(it.toInt() and 0xFF) }

    private fun parse(text: String) = FrameCodec.parseFrame(
        text.trim().split(" ").map { it.toInt(16).toByte() }.toByteArray(),
    )

    // ---- the default key ---------------------------------------------------

    /**
     * Pins the default key to the values lifted from the vendor application's preferences.
     *
     * These eight numbers are the whole reason pairing works: the reference overwrites offsets
     * 8..15 of its identifier with them on a first pairing. If this sequence ever changes, the
     * heater answers the registration write with the empty flag.
     */
    @Test
    fun `the default pairing key is the fixed reference sequence`() {
        assertEquals(
            listOf(9, 10, 11, 12, 13, 14, 15, 16),
            com.example.binar5s.storage.AppPrefs.DEFAULT_PAIRING_KEY.map { it.toInt() },
        )
        assertEquals(
            com.example.binar5s.storage.AppPrefs.PAIRING_KEY_SIZE,
            com.example.binar5s.storage.AppPrefs.DEFAULT_PAIRING_KEY.size,
        )
    }

    private fun valuesFromKey(key: ByteArray): Map<Int, Long> = mapOf(
        FlashParam.FINGERPRINT_A to
            ((key[0].toLong() shl 24) or (key[1].toLong() shl 16) or (key[2].toLong() shl 8) or key[3].toLong()),
        FlashParam.FINGERPRINT_B to
            ((key[4].toLong() shl 24) or (key[5].toLong() shl 16) or (key[6].toLong() shl 8) or key[7].toLong()),
    )

    // ---- write frame ------------------------------------------------------

    @Test
    fun `the registration write targets only F8 and F9`() {
        val frame = Commands.setKey(defaultKey)
        val slots = FrameCodec.parseFrame(frame).readableSlots()

        assertEquals(2, slots.size)
        assertEquals(listOf(8, 9), slots.map { it.numParam })
        assertTrue("every registration slot must be a setter", slots.all { it.isSetter })
        assertTrue("the write must use flash parameters", slots.all { it.typeParam == ParamType.F })
        assertTrue("the frame must carry a valid CRC", FrameCodec.parseFrame(frame).crcValid)
    }

    /** The exact frame a first pairing sends, as two big endian words. */
    @Test
    fun `the default key is written big endian`() {
        val frame = Commands.setKey(defaultKey)
        assertEquals(0x090A0B0CL, FrameCodec.parseFrame(frame).readableSlots()[0].value)
        assertEquals(0x0D0E0F10L, FrameCodec.parseFrame(frame).readableSlots()[1].value)
    }

    /**
     * The frame must carry exactly the eight key bytes and nothing else. Rebuilding the payload
     * from the decoded slots has to reproduce the key byte for byte.
     */
    @Test
    fun `the write carries exactly the eight key bytes`() {
        val slots = FrameCodec.parseFrame(Commands.setKey(defaultKey)).readableSlots()
        val rebuilt = slots.flatMap { slot ->
            listOf(
                ((slot.value shr 24) and 0xFF).toInt(),
                ((slot.value shr 16) and 0xFF).toInt(),
                ((slot.value shr 8) and 0xFF).toInt(),
                (slot.value and 0xFF).toInt(),
            )
        }
        assertEquals(defaultKey.map { it.toInt() and 0xFF }, rebuilt)
    }

    @Test
    fun `the frame has no spare payload beyond the two values`() {
        val raw = Commands.setKey(defaultKey)
        assertEquals(FRAME_SIZE, raw.size)
        (13 until 19).forEach { index ->
            assertEquals("byte $index must stay zero: ${hexOf(raw)}", 0, raw[index].toInt())
        }
    }

    @Test
    fun `the write is described as a write in the journal`() {
        val write = Commands.describe(FrameCodec.parseFrame(Commands.setKey(defaultKey)), fromDevice = false)
        val read = Commands.describe(FrameCodec.parseFrame(Commands.getKey()), fromDevice = false)
        assertTrue(write, write.startsWith("WRITE"))
        assertTrue(read, read.startsWith("req"))
    }

    @Test
    fun `the write and the read address different parameters of the same register`() {
        val readNumbers = FrameCodec.parseFrame(Commands.getKey()).readableSlots()
            .map { it.numParam }.filter { it != 0 }
        val writeNumbers = FrameCodec.parseFrame(Commands.setKey(defaultKey)).readableSlots()
            .map { it.numParam }
        assertEquals(listOf(3, 4), readNumbers)
        assertEquals(listOf(8, 9), writeNumbers)
        assertTrue(writeNumbers.none { it in readNumbers })
    }

    // ---- match verdict ----------------------------------------------------

    @Test
    fun `the heater is recognised when its register holds our key`() {
        val stored = HeaterFingerprint.from(valuesFromKey(defaultKey))
        assertTrue(stored!!.matches(defaultKey))
        assertTrue(stored.isPresent)
    }

    @Test
    fun `the heater is not recognised when its register holds another key`() {
        val other = defaultKey.copyOf().also { it[0] = 0x77 }
        val stored = HeaterFingerprint.from(valuesFromKey(other))
        assertFalse(stored!!.matches(defaultKey))
    }

    @Test
    fun `a stored key can be recovered so it can be reused`() {
        val stored = HeaterFingerprint.from(valuesFromKey(defaultKey))!!.storedKey()
        assertEquals(defaultKey.toList(), stored!!.toList())
    }

    @Test
    fun `an empty register never matches and yields no key`() {
        val empty = HeaterFingerprint.from(
            mapOf(FlashParam.FINGERPRINT_A to 0L, FlashParam.FINGERPRINT_B to 0L),
        )!!
        assertFalse(empty.matches(defaultKey))
        assertFalse(empty.isPresent)
        assertNull(empty.storedKey())
    }

    @Test
    fun `an erased register never matches`() {
        val erased = HeaterFingerprint.from(
            mapOf(
                FlashParam.FINGERPRINT_A to 0xFFFFFFFFL,
                FlashParam.FINGERPRINT_B to 0xFFFFFFFFL,
            ),
        )!!
        assertFalse(erased.matches(defaultKey))
        assertNull(erased.storedKey())
    }

    @Test
    fun `a half known register cannot be compared`() {
        assertNull(HeaterFingerprint.from(mapOf(FlashParam.FINGERPRINT_A to 1L)))
    }

    @Test
    fun `a key of the wrong length is never treated as a match`() {
        val stored = HeaterFingerprint(listOf(9, 10, 11, 12, 13, 14, 15, 16))
        assertFalse(stored.matches(ByteArray(16) { 9 }))
        assertFalse(stored.matches(ByteArray(4)))
    }

    // ---- PAIRING STATES ---------------------------------------------------

    /**
     * Real answers to getKey() while the heater waits for the adapter button.
     *
     * Flags `0x31` and `0x71` both carry `isWait`. Recognising this as an answer rather than as
     * silence is what makes the handshake keep polling instead of timing out.
     */
    @Test
    fun `a wait answer on F3 and F4 is recognised as waiting, not as silence`() {
        val frames = listOf(
            "02 51 00 00 00 00 00 31 03 00 00 00 00 31 04 00 00 00 00 58",
            "02 31 03 00 00 00 00 31 04 00 00 00 00 51 00 00 00 00 00 D6",
            "02 71 03 00 00 00 00 71 04 00 00 00 00 00 00 00 00 00 00 5A",
        )
        frames.forEach { raw ->
            val verdict = parse(raw).pairingVerdict(defaultKey)
            assertEquals(raw, PairingState.WAITING, verdict.state)
            assertFalse(raw, verdict.recognised)
        }
    }

    @Test
    fun `a programmed register is reported as values`() {
        // Real answer: F3 = 97 98 5E F9, F4 = 14 09 47 5C — another application's key.
        val frame = parse("02 51 00 00 00 00 00 11 03 97 98 5E F9 11 04 14 09 47 5C 06")
        assertEquals(PairingState.VALUES, frame.pairingState())
        assertFalse(frame.pairingVerdict(defaultKey).recognised)
        assertNotNull(frame.pairingVerdict(defaultKey))
    }

    @Test
    fun `a blank register is reported as empty`() {
        val frame = parse("02 51 00 00 00 00 00 51 03 00 00 00 00 51 04 00 00 00 00 00")
        assertEquals(PairingState.EMPTY, frame.pairingState())
    }

    @Test
    fun `a frame without F3 or F4 is reported as absent`() {
        val frame = parse("02 51 07 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 86")
        assertEquals(PairingState.ABSENT, frame.pairingState())
    }

    // ---- the write echo: the signal that really decides acceptance ---------

    /**
     * THE acceptance signal, copied from the field log at the exact moment the data started
     * flowing. Flags `0x91` = `isSetter` without `isEmpty`, and the body carries the stored key.
     *
     * The old parser read this as a state frame and threw it away, so the app never learned that
     * the pairing had been authorised.
     */
    @Test
    fun `the real acceptance frame is recognised`() {
        val frame = parse("02 91 08 97 98 5E F9 91 09 14 09 47 5C 00 00 00 00 00 00 A7")
        assertEquals(SetterEcho.ACCEPTED, frame.setterEcho())
    }

    @Test
    fun `an empty echo of the write means still waiting`() {
        val frame = parse("02 D1 08 00 00 00 00 D1 09 00 00 00 00 00 00 00 00 00 00 71")
        assertEquals(SetterEcho.WAITING, frame.setterEcho())
    }

    @Test
    fun `a wait echo of the write means still waiting`() {
        val frame = parse("02 B1 08 00 00 00 00 B1 09 00 00 00 00 00 00 00 00 00 00 00")
        assertEquals(SetterEcho.WAITING, frame.setterEcho())
    }

    @Test
    fun `a read answer is not mistaken for a write echo`() {
        val read = parse("02 51 00 00 00 00 00 31 03 00 00 00 00 31 04 00 00 00 00 58")
        assertNull("a read must not count as a write echo", read.setterEcho())
    }

    @Test
    fun `an unrelated frame carries no write echo`() {
        val other = parse("02 12 03 00 00 00 7B 12 08 00 00 00 4C 12 09 00 00 00 50 2F")
        assertNull(other.setterEcho())
    }

    /**
     * The authorisation frame is **unsolicited**: in the field log it arrived right after an
     * ordinary state poll, not as an answer to anything pairing related. It must therefore be
     * recognised wherever it appears.
     */
    @Test
    fun `the authorisation frame is unrelated to the request that preceded it`() {
        val request = FrameCodec.parseFrame(Commands.getParameters(10, 11, 6))
        val authorisation = parse("02 91 08 97 98 5E F9 91 09 14 09 47 5C 00 00 00 00 00 00 A7")

        assertNull("a pure read request must not look like an authorisation", request.setterEcho())
        assertEquals(SetterEcho.ACCEPTED, authorisation.setterEcho())
    }
}
