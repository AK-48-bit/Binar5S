package com.example.binar5s.storage

import android.content.Context
import kotlin.random.Random

/**
 * Plain (unencrypted) storage. Encryption is deliberately *not* used: the heater
 * does not support pairing, PIN or a protected channel, so the same bytes are readable from the
 * air with a BLE sniffer.
 *
 * Nothing stored here is ever written to Logcat.
 */
class AppPrefs(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ---- device_ID -------------------------------------------------------

    /**
     * 16 byte device identifier sent in the `hello` frame.
     *
     * It is **not** 16 random bytes. The reference application fills offsets 0..7 randomly and
     * then overwrites offsets 8..15 with a *separate, non-random* pairing key (see
     * [pairingKey]). Reproducing that split is what makes pairing work: with random bytes in
     * 8..15 the heater answers the registration write with the empty flag and never releases its
     * values, which is exactly what was observed on the real device.
     */
    fun deviceId(): ByteArray = deviceId(pairingKey())

    /** The identifier built around a specific pairing key, for the `hello` frame. */
    fun deviceId(pairingKey: ByteArray): ByteArray = appBytes() + pairingKey

    /**
     * The eight bytes the heater is given during pairing, for [address].
     *
     * Looked up in this order:
     *
     *  1. **A key learned for this specific heater.** The vendor application keeps one key per
     *     device and reuses it on every connection, which is why it needs the adapter button only
     *     once. A key read back from F3/F4 is stored here.
     *  2. **A key learned in the field**, see [LEARNED_KEYS].
     *  3. **A manually set key** (the `pairing_key` preference).
     *  4. **The vendor default**, `09 0A 0B 0C 0D 0E 0F 10`.
     */
    fun pairingKey(address: String? = null): ByteArray {
        val perDevice = address?.let {
            prefs.getString(KEY_PAIRING_KEY_PREFIX + it.uppercase(), null)
        }
        perDevice?.let { stored ->
            runCatching { parseHex(stored) }.getOrNull()
                ?.takeIf { it.size == PAIRING_KEY_SIZE }
                ?.let { return it }
        }

        address?.uppercase()?.let { LEARNED_KEYS[it] }?.let { learned ->
            runCatching { parseHex(learned) }.getOrNull()
                ?.takeIf { it.size == PAIRING_KEY_SIZE }
                ?.let { return it }
        }

        val manual = prefs.getString(KEY_PAIRING_KEY, null)
        if (manual != null) {
            runCatching { parseHex(manual) }.getOrNull()
                ?.takeIf { it.size == PAIRING_KEY_SIZE }
                ?.let { return it }
        }

        return DEFAULT_PAIRING_KEY.copyOf()
    }

    /** Remembers a key read back from a heater, so later connections reuse it. */
    fun savePairingKey(address: String, key: ByteArray) {
        if (key.size != PAIRING_KEY_SIZE) return
        prefs.edit().putString(KEY_PAIRING_KEY_PREFIX + address.uppercase(), toHex(key)).apply()
    }

    /** device_ID as hex, for the "About" screen. */
    fun deviceIdHex(): String = toHex(deviceId())

    /**
     * The eight non-key bytes of the identifier. Random on first run, in 1..255 like the
     * reference, and reused afterwards.
     */
    @Synchronized
    private fun appBytes(): ByteArray {
        val stored = prefs.getString(KEY_APP_BYTES, null)
        if (stored != null) {
            val parsed = runCatching { parseHex(stored) }.getOrNull()
            if (parsed != null && parsed.size == APP_BYTES_SIZE) return parsed
        }
        val generated = ByteArray(APP_BYTES_SIZE) { Random.nextInt(1, 256).toByte() }
        prefs.edit().putString(KEY_APP_BYTES, toHex(generated)).apply()
        return generated
    }

    // ---- heater key ------------------------------------------------------

    /** The 8 byte heater key, or `null` when it was never read. Never shown in the UI. */
    fun heaterKey(): ByteArray? =
        prefs.getString(KEY_HEATER_KEY, null)?.let { runCatching { parseHex(it) }.getOrNull() }

    fun saveHeaterKey(key: ByteArray) {
        prefs.edit().putString(KEY_HEATER_KEY, toHex(key)).apply()
    }

    // ---- connection history ---------------------------------------------

    fun savedDevices(): List<SavedDevice> =
        prefs.getString(KEY_SAVED_DEVICES, null)
            ?.lineSequence()
            ?.mapNotNull(SavedDevice::decode)
            ?.sortedByDescending { it.lastConnectedMs }
            ?.toList()
            .orEmpty()

    /** Raw stored history, for diagnostics only. */
    fun savedDevicesRaw(): String? = prefs.getString(KEY_SAVED_DEVICES, null)

    /** Saves / refreshes a device and keeps at most [MAX_SAVED_DEVICES] entries. */
    @Synchronized
    fun rememberDevice(device: SavedDevice) {
        val updated = (savedDevices().filterNot { it.address == device.address } + device)
            .sortedByDescending { it.lastConnectedMs }
            .take(MAX_SAVED_DEVICES)
        prefs.edit()
            .putString(KEY_SAVED_DEVICES, updated.joinToString("\n") { it.encode() })
            .apply()
    }

    fun forgetAllDevices() {
        prefs.edit().remove(KEY_SAVED_DEVICES).apply()
    }

    // ---- auto-connect ----------------------------------------------------

    /**
     * Address of the heater to connect to on start-up.
     *
     * Only set once a device has actually **delivered live readings**. A device that merely
     * connected but never released its values (wrong pairing key, button not pressed) is not worth
     * reconnecting to automatically, and doing so would make the app look broken on every launch.
     */
    fun autoConnectAddress(): String? = prefs.getString(KEY_AUTO_CONNECT, null)

    fun rememberAutoConnect(address: String) {
        prefs.edit().putString(KEY_AUTO_CONNECT, address).apply()
    }

    fun forgetAutoConnect() {
        prefs.edit().remove(KEY_AUTO_CONNECT).apply()
    }

    // ---- helpers ---------------------------------------------------------

    companion object {
        private const val PREFS_NAME = "binar5s_prefs"
        private const val KEY_APP_BYTES = "app_bytes"
        private const val KEY_PAIRING_KEY = "pairing_key"
        private const val KEY_PAIRING_KEY_PREFIX = "pairing_key_"
        private const val KEY_HEATER_KEY = "heater_key"
        private const val KEY_SAVED_DEVICES = "saved_devices"
        private const val KEY_AUTO_CONNECT = "auto_connect_address"
        private const val MAX_SAVED_DEVICES = 10

        /** Offsets 0..7 of the identifier. */
        private const val APP_BYTES_SIZE = 8

        /** Offsets 8..15: the pairing key handed to the heater. */
        const val PAIRING_KEY_SIZE = 8

        /**
         * What the reference application uses for its very first pairing.
         * See [pairingKey].
         */
        val DEFAULT_PAIRING_KEY: ByteArray =
            byteArrayOf(9, 10, 11, 12, 13, 14, 15, 16)

        /**
         * Pairing keys learned on real hardware, keyed by the heater's address.
         *
         * Obtained from the vendor application's own log on a real Binar-5S: it keeps one key per
         * device (its `devicesKey[]` array) and sends that instead of the library default. The
         * heater only releases its values for a known key.
         *
         * These are device-specific by nature. A key can also be learned automatically by reading
         * it back from the heater, or set by hand; this table just saves the first manual step.
         */
        private val LEARNED_KEYS: Map<String, String> = mapOf(
            "FC:99:D2:99:3F:86" to "97985ef91409475c",
        )

        fun toHex(bytes: ByteArray): String =
            bytes.joinToString(separator = "") { "%02x".format(it.toInt() and 0xFF) }

        fun parseHex(hex: String): ByteArray =
            ByteArray(hex.length / 2) { ((hex[it * 2].digitToInt(16) shl 4) or hex[it * 2 + 1].digitToInt(16)).toByte() }
    }
}

data class SavedDevice(
    val name: String,
    val address: String,
    val binar: Boolean,
    val lastConnectedMs: Long,
) {

    /** One stored line, always with the same four fields. */
    fun encode(): String = listOf(
        name.replace(SEPARATOR, ' '),
        address.replace(SEPARATOR, ' '),
        binar.toString(),
        lastConnectedMs.toString(),
    ).joinToString(SEPARATOR.toString())

    companion object {
        private const val SEPARATOR = '\u001F'

        /**
         * Decodes one stored line, or returns `null` when it is not a device record.
         *
         * Never throws: a hand-edited or truncated file must not take the app down.
         */
        fun decode(line: String): SavedDevice? {
            val parts = line.split(SEPARATOR)
            if (parts.size != 4) return null
            if (parts[0].isEmpty() && parts[1].isEmpty()) return null
            return SavedDevice(
                name = parts[0].ifEmpty { "(без имени)" },
                address = parts[1],
                binar = parts[2].toBooleanStrictOrNull() ?: false,
                lastConnectedMs = parts[3].toLongOrNull() ?: 0L,
            )
        }
    }
}
