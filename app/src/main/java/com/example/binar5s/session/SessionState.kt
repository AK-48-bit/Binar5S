package com.example.binar5s.session

import com.example.binar5s.protocol.ControlCommand
import com.example.binar5s.protocol.DeviceState
import com.example.binar5s.protocol.SerialNumbers
import com.example.binar5s.protocol.SetupData
import com.example.binar5s.protocol.VersionInfo

/** Session finite state machine. */
enum class SessionPhase {
    IDLE,
    SCANNING,
    CONNECTING,
    DISCOVERING,
    REVERSING,
    HANDSHAKE_HELLO,
    HANDSHAKE_VERSION,
    HANDSHAKE_KEY,
    HANDSHAKE_SERIAL,
    ONLINE,
    RECONNECTING,
    ERROR,
    DISCONNECTED;

    /** True while the identification sequence is still running. */
    val isHandshake: Boolean
        get() = this == HANDSHAKE_HELLO || this == HANDSHAKE_VERSION ||
            this == HANDSHAKE_KEY || this == HANDSHAKE_SERIAL
}

/** Where a control command stands. */
enum class CommandStatus {
    /** Handed to the write queue; the answer to the next poll decides what happens next. */
    QUEUED,

    /** The stage or the mode moved after the command: the heater acted on it. */
    TOOK_EFFECT,

    /** The effect window passed with the stage unchanged. */
    NO_EFFECT,
}

/**
 * Verdict on one control command.
 *
 * There is no acknowledgement frame for a command: the heater simply keeps reporting its stage.
 * So the only honest test of whether a command worked is whether the stage (or the mode, which
 * carries the power level) moved afterwards — exactly what [status] records, together with the
 * values on both sides of the change.
 */
data class CommandOutcome(
    val command: ControlCommand,
    val status: CommandStatus,
    /** Wall clock time the frame was handed to the transport. */
    val sentAtMs: Long = 0L,
    val stageBefore: Int? = null,
    val stageAfter: Int? = null,
    val modeBefore: Int? = null,
    val modeAfter: Int? = null,
    /** Latency from sending to the first frame showing the new stage. */
    val elapsedMs: Long = 0L,
)

/**
 * True when the heater moved on: either the stage or the mode (which carries the power level)
 * differs from what was recorded when the command was sent.
 *
 * Pure and top-level so it can be tested without a session or a device: this comparison is the
 * entire basis for claiming that a button worked, so it must not be guessed at inside the UI.
 * A `null` on either side means "never reported" and can never count as a change — otherwise the
 * first frame after connecting would look like the command had done something.
 */
fun commandMovedTheHeater(
    stageBefore: Int?,
    stageAfter: Int?,
    modeBefore: Int?,
    modeAfter: Int?,
): Boolean {
    if (stageAfter == null || modeAfter == null) return false
    if (stageBefore == null && modeBefore == null) return false
    return stageBefore != stageAfter || modeBefore != modeAfter
}

/** Everything the UI needs to render. Immutable. */
data class SessionUiState(
    val phase: SessionPhase = SessionPhase.IDLE,
    val phaseText: String = "Ожидание",
    val deviceName: String? = null,
    val deviceAddress: String? = null,
    val moduleName: String? = null,
    val moduleServiceUuid: String? = null,
    val payloadSize: Int = 20,
    /** Accumulated live values; every field is null until the device reports it. */
    val state: DeviceState = DeviceState(),
    val version: VersionInfo? = null,
    val setup: SetupData? = null,
    val serials: SerialNumbers = SerialNumbers(),
    /** True when the heater has a stored pairing fingerprint (F3/F4). Not a secret. */
    val fingerprintPresent: Boolean = false,
    /**
     * True once the heater recognises this application, i.e. F3/F4 match our identifier.
     * When set, no registration write is ever sent again for this device.
     */
    val paired: Boolean = false,
    /**
     * The heater answered, but flagged the requested values as unavailable.
     *
     * Observed on real hardware: live RAM values are withheld until the user confirms the
     * connection on the heater's own panel. Until then every requested slot comes back with the
     * `isEmpty` / `isWait` flags set. This is a normal waiting state, not a fault, and it must not
     * be reported as "no link" — the device is clearly answering.
     */
    val awaitingConfirmation: Boolean = false,
    /** Progress of the read-only parameter sweep, or `null` when there is nothing to show. */
    val sweepProgress: String? = null,
    /** True while the sweep is still sending frames; gates the button independently of the text. */
    val sweepRunning: Boolean = false,
    /**
     * What became of the last control command, or `null` while none has been sent.
     *
     * The heater sends no acknowledgement for a command, so this verdict is derived from the
     * stage and mode that follow it — see [CommandOutcome].
     */
    val commandOutcome: CommandOutcome? = null,
    /** Wall clock time of the last accepted state update. */
    val lastStatusWallClockMs: Long = 0L,
    /**
     * Wall clock of the first usable reading of this session, or 0 while none has arrived.
     *
     * The UI watches this to jump to the live panel as soon as real data starts flowing, rather
     * than showing an empty screen while the user wonders whether the connection worked.
     */
    val liveDataStartedAt: Long = 0L,
    /** No usable value for more than the link timeout. */
    val linkLost: Boolean = false,
    val reconnectAttempt: Int = 0,
    val errorMessage: String? = null,
    val firmwareWarning: String? = null,
) {

    val isLinkUp: Boolean get() = phase.isHandshake || phase == SessionPhase.ONLINE

    /** True when the session is in the normal polling state. */
    val isOnline: Boolean get() = phase == SessionPhase.ONLINE

    /** Controls are only enabled with a live link and fresh data. */
    val controlsEnabled: Boolean get() = isOnline && !linkLost && !awaitingConfirmation

    /**
     * True while the UI must show a dash instead of a number.
     * Silently substituting a stale value is never acceptable.
     */
    val showNoData: Boolean get() = state.isEmpty || linkLost
}
