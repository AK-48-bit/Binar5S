package com.example.binar5s.protocol

/**
 * What the heater reported about its pairing register (read as F3/F4).
 *
 * The distinction between [WAITING] and [EMPTY] / [ABSENT] is the crux of pairing and was got
 * wrong once already: the heater answers `isWait` on F3/F4 while it is waiting for the button on
 * the BLE adapter to be pressed, and the reference implementation maps exactly that flag to its
 * "waiting for authorisation" state (`setTextNameDeviceOnlineWait()`). Treating an `isWait` slot
 * as "no answer" made the handshake time out without ever sending the registration write.
 */
enum class PairingState {
    /** Both halves came back with usable values: the register is programmed. */
    VALUES,

    /** The heater is waiting for the adapter button. An explicit answer, not silence. */
    WAITING,

    /** The register exists but is blank: never programmed. */
    EMPTY,

    /** The heater did not echo F3/F4 at all. */
    ABSENT,
}

/**
 * The verdict carried by the echo of our own registration write.
 *
 * This is the signal the heater actually uses to accept a pairing. The reference implementation
 * sets its accept flag from the **setter** slots, not from the register read:
 *
 *  * `case 8: if (!isSetter) ... else if (isEmpty) accepted = 0; else accepted = 1;`
 *  * `case 9:` does the same for the second half.
 *  * the two flags are then combined: both `1` means accepted, either `0` means still waiting.
 *
 * So a clean echo of the write means "authorised", and an echo flagged empty means "not yet".
 */
enum class SetterEcho {
    /** The write was echoed cleanly: the heater accepted the pairing. */
    ACCEPTED,

    /** The write was echoed but flagged empty/wait: not authorised yet. */
    WAITING,
}

/** Parameters carrying the pairing register on read. */
private val PAIRING_READ_PARAMS = setOf(FlashParam.FINGERPRINT_A, FlashParam.FINGERPRINT_B)

/** Parameters carrying the pairing register on write. */
private val PAIRING_WRITE_PARAMS = setOf(FlashParam.FINGERPRINT_WRITE_A, FlashParam.FINGERPRINT_WRITE_B)

fun ParsedFrame.pairingState(): PairingState {
    val slots = readableSlots().filter {
        it.typeParam == ParamType.F && it.numParam in PAIRING_READ_PARAMS
    }
    if (slots.isEmpty()) return PairingState.ABSENT
    if (slots.any { it.isWait }) return PairingState.WAITING
    return if (slots.count { it.isUsable } == 2) PairingState.VALUES else PairingState.EMPTY
}

/**
 * Verdict from the echo of the registration write, or `null` when this frame is not such an echo.
 *
 * Both halves must be present and clean for [SetterEcho.ACCEPTED]; an empty or wait flag on either
 * means the heater is still waiting for the adapter button.
 */
fun ParsedFrame.setterEcho(): SetterEcho? {
    val slots = readableSlots().filter {
        it.typeParam == ParamType.F && it.isSetter && it.numParam in PAIRING_WRITE_PARAMS
    }
    if (slots.isEmpty()) return null
    return if (slots.any { it.isEmpty || it.isWait }) SetterEcho.WAITING else SetterEcho.ACCEPTED
}

/**
 * Verdict on the pairing register.
 *
 * [matches] compares the stored bytes with the eight this application writes, so a heater that
 * already knows the application needs no further writes.
 */
fun ParsedFrame.pairingVerdict(deviceId: ByteArray): PairingVerdict {
    val state = pairingState()
    val stored = if (state == PairingState.VALUES) {
        HeaterFingerprint.from(usableValues(ParamType.F))
    } else {
        null
    }
    return PairingVerdict(state, stored?.matches(deviceId) == true)
}

/** Number of bytes in the pairing key. */
const val PAIRING_KEY_LENGTH = 8

data class PairingVerdict(
    val state: PairingState,
    /** True when the register already holds this application's bytes. */
    val recognised: Boolean,
)
