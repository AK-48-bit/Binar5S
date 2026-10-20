package com.example.binar5s.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The connection history is stored as one line per device, so the codec has to survive a
 * round-trip and reject anything it did not write.
 */
class SavedDeviceTest {

    private val device = SavedDevice(
        name = "Autoterm",
        address = "FC:99:D2:99:3F:86",
        binar = true,
        lastConnectedMs = 1791966062806L,
    )

    @Test
    fun `a device survives a round trip`() {
        assertEquals(device, SavedDevice.decode(device.encode()))
    }

    @Test
    fun `the encoded form is four fields joined by a unit separator`() {
        val encoded = device.encode()
        assertEquals(3, encoded.count { it == '\u001F' })
        assertEquals(
            listOf("Autoterm", "FC:99:D2:99:3F:86", "true", "1791966062806"),
            encoded.split('\u001F'),
        )
    }

    @Test
    fun `a separator inside the name cannot break the format`() {
        val awkward = device.copy(name = "Weird\u001FName")
        val decoded = SavedDevice.decode(awkward.encode())
        assertEquals(3, decoded?.encode()?.count { c -> c == '\u001F' })
        assertEquals("FC:99:D2:99:3F:86", decoded?.address)
    }

    @Test
    fun `a malformed line is rejected instead of throwing`() {
        assertNull(SavedDevice.decode(""))
        assertNull(SavedDevice.decode("Autoterm"))
        assertNull(SavedDevice.decode("Autoterm\u001FFC:99:D2:99:3F:86"))
    }

    @Test
    fun `an unknown flag or timestamp falls back to a safe default`() {
        val decoded = SavedDevice.decode("Autoterm\u001FFC:99:D2:99:3F:86\u001Fmaybe\u001Fnotanumber")
        assertEquals(false, decoded?.binar)
        assertEquals(0L, decoded?.lastConnectedMs)
    }

    @Test
    fun `a list of devices survives a round trip through the stored form`() {
        val devices = listOf(device, device.copy(address = "AA:BB:CC:11:22:33", binar = false, lastConnectedMs = 1L))
        val stored = devices.joinToString("\n") { it.encode() }
        val restored = stored.lineSequence().mapNotNull(SavedDevice::decode).toList()
        assertEquals(devices, restored)
        assertTrue(restored[1].encode().contains("AA:BB:CC:11:22:33"))
    }
}
