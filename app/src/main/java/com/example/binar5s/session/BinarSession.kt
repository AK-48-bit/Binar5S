package com.example.binar5s.session

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.SystemClock
import com.example.binar5s.ble.BleScanner
import com.example.binar5s.ble.GattTransport
import com.example.binar5s.ble.TransportEvent
import com.example.binar5s.log.Diagnostics
import com.example.binar5s.log.StageJournal
import com.example.binar5s.protocol.Commands
import com.example.binar5s.protocol.ControlCommand
import com.example.binar5s.protocol.DeviceState
import com.example.binar5s.protocol.FlashParam
import com.example.binar5s.protocol.FrameCodec
import com.example.binar5s.protocol.HeaterFingerprint
import com.example.binar5s.protocol.ParamType
import com.example.binar5s.protocol.PairingState
import com.example.binar5s.protocol.ParsedFrame
import com.example.binar5s.protocol.SerialNumbers
import com.example.binar5s.protocol.SetterEcho
import com.example.binar5s.protocol.SetupData
import com.example.binar5s.protocol.SweepResult
import com.example.binar5s.protocol.VersionAccumulator
import com.example.binar5s.protocol.VersionInfo
import com.example.binar5s.protocol.commandName
import com.example.binar5s.protocol.pairingVerdict
import com.example.binar5s.protocol.readableSlots
import com.example.binar5s.protocol.setterEcho
import com.example.binar5s.protocol.usableValues
import com.example.binar5s.storage.AppPrefs
import com.example.binar5s.storage.SavedDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The session layer: finite state machine, handshake, timeouts, reconnection and the poll loop.
 *
 * ## Handshake, corrected against real hardware
 *
 * Identification was originally expected to be an `[0]==8` answer to `getVersion`, but the
 * hardware never produces that frame: the version arrives as flash slots **F41/F42/F43**, the
 * pairing fingerprint as **F3/F4** and the serial numbers as **F59/F60** and **F57/F58**. The
 * `hello` frame is never answered at all. Identification therefore watches the *slots*, not the
 * frame type.
 *
 * ## Read only
 *
 * This build never sends a command frame (typeParam 4) and never writes to flash; [Commands]
 * has no builders for those. It was confirmed on the heater that live values arrive without any
 * write, so nothing has to be written to read.
 */
@SuppressLint("MissingPermission")
class BinarSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: AppPrefs,
    val diagnostics: Diagnostics,
    val stageJournal: StageJournal,
) {

    val scanner = BleScanner(context, diagnostics)

    private val transport = GattTransport(context, diagnostics)

    private val _ui = MutableStateFlow(SessionUiState())
    val ui: StateFlow<SessionUiState> = _ui.asStateFlow()

    /**
     * The only blocking step is pairing.
     *
     * Reading the serial numbers was removed: the heater answers those parameters with the empty
     * flag, so the app spent about 18 seconds waiting for answers that never come. The firmware
     * version is still requested, but as a fire-and-forget on the way to polling — it costs no
     * wait and is only used to fill in the "About" screen.
     */
    private enum class Step { PAIRING, DONE }

    /**
     * Sub-state of [Step.PAIRING].
     *
     * `READ` first, to learn whether the heater already holds a key — the reference application
     * reuses a stored key and falls back to a fixed default when the register is blank. Then
     * `WRITE`, and the two alternate while the heater waits for the adapter button.
     */
    private enum class PairPhase { READ, WRITE }

    private var step = Step.PAIRING
    private var pairPhase = PairPhase.READ
    private var pairCycles = 0
    private var pairingConfirmed = false
    private var stepAttempts = 0
    private var ticksInStep = 0

    /**
     * The eight bytes actually sent to the heater.
     *
     * Starts as the fixed default and is replaced by whatever the heater already stores once
     * F3/F4 have been read back.
     */
    private var activePairingKey: ByteArray = AppPrefs.DEFAULT_PAIRING_KEY.copyOf()

    private var eventJob: Job? = null
    private var loopJob: Job? = null
    private var reconnectJob: Job? = null
    private var currentDeviceAddress: String? = null
    private var userRequestedDisconnect = false

    /** Guards against starting a second reconnect cycle while one is still running. */
    private val isReconnecting: Boolean get() = reconnectJob?.isActive == true

    /**
     * Set once the reconnect budget is used up. The session must stay in ERROR and
     * wait for the user, so the automatic cycle must not restart itself — otherwise a heater that
     * is out of range produces an endless connect storm that drains the battery.
     */
    private var reconnectExhausted = false

    /** Accumulated device description, fed from flash slots. */
    private var versionAccumulator = VersionAccumulator()
    private var serialNumbers = SerialNumbers()

    // ---- read-only parameter sweep ----------------------

    /**
     * Frames still to send. The sweep walks every parameter number instead of guessing the setup
     * layout, so the journal reveals the real mapping that otherwise requires an HCI
     * snoop of the vendor application to obtain.
     *
     * Strictly read-only: only `getSetup` / `getParameters` frames are built.
     */
    private val sweepQueue = ArrayDeque<ByteArray>()
    private var sweepFramesSent = 0
    private var sweepTargetFrames = 0
    private var sweepDrainTicks = 0
    private var isSweeping = false
    private var sweepFlash = SweepResult()
    private var sweepRam = SweepResult()

    // ---- control commands ------------------------------------------------

    /**
     * Control frames waiting for the write queue.
     *
     * Deliberately tiny: a command is a one-shot user action, not a stream. If the user taps
     * twice faster than the 100 ms loop can write, the second tap is dropped rather than queued
     * up behind the first — replaying a stale START a second later would be worse than ignoring
     * it. Commands take precedence over the parameter sweep, but never over a frame in flight.
     */
    private val commandQueue = ArrayDeque<ControlCommand>()

    /**
     * The command that was sent and what the heater looked like at that moment.
     *
     * A command has no acknowledgement of its own, so the only honest proof that it was accepted
     * is the stage and mode moving afterwards. Recording the "before" values at send time turns a
     * field log into a verdict: either `took effect after N ms: stage 1->2` or
     * `no stage change within 15 s`.
     */
    private class CommandWatch(
        val command: ControlCommand,
        val startedAtMs: Long,
        val stageBefore: Int?,
        val modeBefore: Int?,
    )

    private var commandWatch: CommandWatch? = null

    /** Position in the rotating poll sequence. */
    private var pollIndex = 0

    /** Counts poll steps so the registration write can be re-offered periodically. */
    private var pairRetryTick = 0

    /**
     * When the last CRC-valid frame arrived. This is the liveness signal: "no answer from the
     * device" for 5 s is treated as a lost link, and every valid frame is an answer —
     * including the ones whose slots are flagged as having no value yet.
     */
    @Volatile
    private var lastFrameElapsedMs = 0L

    /** Counts poll ticks so the decoded state is written to the journal about once a second. */
    private var stateLogTick = 0

    // ---- public API ------------------------------------------------------

    fun start() {
        if (eventJob != null) return
        eventJob = scope.launch {
            transport.events.collect(::onTransportEvent)
        }
        loopJob = scope.launch { sessionLoop() }
    }

    /**
     * Reconnects to the heater that last delivered live readings, if there is one.
     *
     * Called once on start-up. It is deliberately silent about failure: Bluetooth may be off, the
     * heater may be out of range, and a launch that does not connect is a normal situation — the
     * user can pick a device on the connection screen.
     */
    fun autoConnectIfAvailable() {
        val address = prefs.autoConnectAddress()
        if (address == null) {
            diagnostics.event("SESSION", "auto-connect: no device has delivered data yet")
            return
        }
        if (_ui.value.phase != SessionPhase.IDLE) return

        val manager = context.getSystemService(BluetoothManager::class.java)
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            diagnostics.event("SESSION", "auto-connect skipped: Bluetooth is off")
            return
        }

        diagnostics.event("SESSION", "auto-connect to $address (last device with live data)")
        connect(address)
    }

    fun shutdown() {
        eventJob?.cancel()
        loopJob?.cancel()
        reconnectJob?.cancel()
        scanner.stop()
        transport.close()
        diagnostics.close()
    }

    fun startScan() {
        scanner.clearError()
        if (scanner.start()) {
            setPhase(SessionPhase.SCANNING, "Поиск…")
        } else {
            _ui.update {
                it.copy(
                    phase = SessionPhase.IDLE,
                    phaseText = "Ожидание",
                    errorMessage = scanner.error.value,
                )
            }
        }
    }

    fun stopScan() {
        scanner.stop()
        if (_ui.value.phase == SessionPhase.SCANNING) {
            setPhase(SessionPhase.IDLE, "Ожидание")
        }
    }

    fun connect(address: String) {
        val manager = context.getSystemService(BluetoothManager::class.java)
        val device = try {
            manager?.adapter?.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (device == null) {
            _ui.update { it.copy(errorMessage = "Некорректный адрес прибора: $address") }
            return
        }
        userRequestedDisconnect = false
        currentDeviceAddress = address
        scanner.stop()
        reconnectJob?.cancel()
        reconnectJob = null
        // An explicit connect clears a previously exhausted budget.
        reconnectExhausted = false
        resetSessionData()
        diagnostics.event("SESSION", "connect requested to $address")
        _ui.update {
            it.copy(
                phase = SessionPhase.CONNECTING,
                phaseText = "Подключение…",
                deviceAddress = address,
                reconnectAttempt = 0,
            )
        }
        transport.connect(device)
    }

    fun disconnect() {
        userRequestedDisconnect = true
        reconnectJob?.cancel()
        reconnectJob = null
        cancelSweep()
        commandQueue.clear()
        commandWatch = null
        stageJournal.onLinkDown(System.currentTimeMillis())
        // The user asked to stop; do not silently reconnect on the next launch either.
        prefs.forgetAutoConnect()
        diagnostics.event("SESSION", "disconnect requested by user; auto-connect cleared")
        transport.close()
        lastFrameElapsedMs = 0L
        _ui.update {
            it.copy(
                phase = SessionPhase.DISCONNECTED,
                phaseText = "Соединение закрыто",
                linkLost = false,
                reconnectAttempt = 0,
            )
        }
    }

    /** Manual retry after [SessionPhase.ERROR]. */
    fun retryNow() {
        val address = currentDeviceAddress ?: return
        connect(address)
    }

    /** Connection history, newest first. */
    fun savedDevices(): List<SavedDevice> {
        val devices = prefs.savedDevices()
        diagnostics.event(
            "PREFS",
            "saved devices: ${devices.size}; raw length ${prefs.savedDevicesRaw()?.length ?: -1}",
        )
        return devices
    }

    /** device_ID as hex; the UI masks it before showing it. */
    fun deviceIdHex(): String = prefs.deviceIdHex()

    /**
     * Queues a control command (start / stop / pump).
     *
     * Refused unless the link is up, fresh data is arriving and the heater has acknowledged the
     * pairing: while it withholds values it rejects writes as well, so sending anyway would only
     * fill the journal with refusals. Returns `true` when the frame was accepted for sending.
     */
    fun sendCommand(command: ControlCommand): Boolean {
        val ui = _ui.value
        if (!ui.controlsEnabled) {
            diagnostics.event(
                "CONTROL",
                "${command.name} refused: phase=${ui.phase} linkLost=${ui.linkLost} " +
                    "awaitingConfirmation=${ui.awaitingConfirmation}",
            )
            return false
        }
        if (commandQueue.isNotEmpty()) {
            diagnostics.event("CONTROL", "${command.name} ignored: previous command still queued")
            return false
        }
        commandQueue.addLast(command)
        diagnostics.event("CONTROL", "${command.name} queued (C${command.numParam})")
        _ui.update { it.copy(commandOutcome = CommandOutcome(command, CommandStatus.QUEUED)) }
        return true
    }

    /**
     * Sends the queued command and starts watching for its effect.
     *
     * The "before" stage and mode go into the journal at this instant, *not* at the instant of the
     * tap: between the two the poll may well have delivered a fresh reading, and a stale "before"
     * would make the verdict below lie.
     */
    private fun sendQueuedCommand() {
        val command = commandQueue.removeFirst()
        val state = _ui.value.state
        commandWatch = CommandWatch(
            command = command,
            startedAtMs = SystemClock.elapsedRealtime(),
            stageBefore = state.stage,
            modeBefore = state.mode,
        )
        _ui.update {
            it.copy(
                commandOutcome = CommandOutcome(
                    command = command,
                    status = CommandStatus.QUEUED,
                    sentAtMs = System.currentTimeMillis(),
                    stageBefore = state.stage,
                    modeBefore = state.mode,
                ),
            )
        }
        diagnostics.event(
            "CONTROL",
            "${command.name} sent as C${command.numParam}; before: stage=${state.stage} " +
                "mode=${state.mode} U=${state.voltage}V",
        )
        transmit(Commands.setCommand(command))
    }

    /**
     * Looks for the heater moving on after a command, which is the only acknowledgement it gives.
     *
     * Called on every accepted frame: the answer to the next poll is normally the first place the
     * stage changes, so the verdict lands within a few hundred milliseconds of the reaction.
     */
    private fun checkCommandEffect() {
        val watch = commandWatch ?: return
        val state = _ui.value.state
        if (!commandMovedTheHeater(watch.stageBefore, state.stage, watch.modeBefore, state.mode)) {
            return
        }
        val stage = state.stage ?: return

        val elapsed = SystemClock.elapsedRealtime() - watch.startedAtMs
        diagnostics.event(
            "CONTROL",
            "${watch.command.name} TOOK EFFECT after $elapsed ms: " +
                "stage ${watch.stageBefore} -> $stage, mode ${watch.modeBefore} -> ${state.mode}",
        )
        _ui.update {
            it.copy(
                commandOutcome = CommandOutcome(
                    command = watch.command,
                    status = CommandStatus.TOOK_EFFECT,
                    sentAtMs = it.commandOutcome?.sentAtMs ?: 0L,
                    stageBefore = watch.stageBefore,
                    stageAfter = stage,
                    modeBefore = watch.modeBefore,
                    modeAfter = state.mode,
                    elapsedMs = elapsed,
                ),
            )
        }
        commandWatch = null
    }

    /** Reports the command as unanswered once the effect window has passed with no change. */
    private fun checkCommandTimeout() {
        val watch = commandWatch ?: return
        val elapsed = SystemClock.elapsedRealtime() - watch.startedAtMs
        if (elapsed < COMMAND_EFFECT_WINDOW_MS) return
        diagnostics.event(
            "CONTROL",
            "${watch.command.name}: NO stage/mode change within $elapsed ms " +
                "(still stage=${watch.stageBefore} mode=${watch.modeBefore})",
        )
        _ui.update { ui ->
            val outcome = ui.commandOutcome ?: return@update ui
            ui.copy(
                commandOutcome = outcome.copy(
                    status = CommandStatus.NO_EFFECT,
                    stageAfter = ui.state.stage,
                    modeAfter = ui.state.mode,
                    elapsedMs = elapsed,
                ),
            )
        }
        commandWatch = null
    }

    /**
     * Records an echo of a command slot, if the heater produces one.
     *
     * The registration write is echoed with the setter flag (`0x91` = accepted, `0xD1` = refused),
     * and commands are written the same way, so an echo here is the strongest possible evidence
     * that the frame was received. Whether the heater actually emits it is unknown — that is
     * exactly what this line is meant to establish.
     */
    private fun logCommandEcho(frame: ParsedFrame) {
        val echoes = frame.readableSlots().filter {
            it.typeParam == ParamType.C && it.isSetter
        }
        if (echoes.isEmpty()) return
        val text = echoes.joinToString(separator = ", ") { slot ->
            val verdict = if (slot.isEmpty || slot.isWait) "REFUSED (E/W)" else "ACCEPTED"
            "C${slot.numParam} ${commandName(slot.numParam)} $verdict"
        }
        diagnostics.event("CONTROL", "echo of our command: $text")
    }

    /**
     * The setup layout was never observed from the hardware, so this only sends the
     * request in order to capture the answer in the journal.
     */
    fun requestSetup() {
        if (_ui.value.phase != SessionPhase.ONLINE) return
        transmit(Commands.getSetup(SETUP_READ_A, SETUP_READ_B, SETUP_READ_C))
    }

    /** The timers layout is unknown, so the answer is captured in the journal only. */
    fun requestTimers() {
        if (_ui.value.phase != SessionPhase.ONLINE) return
        transmit(Commands.getTimers(27, 28, 29))
    }

    /**
     * Reads every documented and undocumented parameter number once.
     *
     * Read-only and safe for the heater: it only asks, never writes. The decoded answers are
     * written to the journal both per frame and as one consolidated block at the end, so the
     * whole setup/RAM layout can be read off a single field log.
     */
    fun startParameterSweep() {
        if (_ui.value.phase != SessionPhase.ONLINE) return
        if (isSweeping) return

        sweepQueue.clear()
        sweepFlash = SweepResult()
        sweepRam = SweepResult()
        sweepQueue.addAll(Commands.readRange(F_SWEEP_RANGE, ParamType.F))
        sweepQueue.addAll(Commands.readRange(R_SWEEP_RANGE, ParamType.R))
        sweepFramesSent = 0
        sweepTargetFrames = sweepQueue.size
        sweepDrainTicks = 0
        isSweeping = true
        diagnostics.event(
            "SWEEP",
            "start: $sweepTargetFrames read-only frames (F $F_SWEEP_RANGE, R $R_SWEEP_RANGE)",
        )
        _ui.update { it.copy(sweepProgress = "0 / $sweepTargetFrames", sweepRunning = true) }
    }

    private fun cancelSweep() {
        sweepQueue.clear()
        sweepDrainTicks = 0
        if (isSweeping) {
            isSweeping = false
            diagnostics.event("SWEEP", "cancelled")
        }
        _ui.update { it.copy(sweepProgress = null, sweepRunning = false) }
    }

    // ---- transport events ------------------------------------------------

    private fun onTransportEvent(event: TransportEvent) {
        when (event) {
            is TransportEvent.Connected -> {
                diagnostics.event("SESSION", "connected as '${event.name}' ${event.address}")
                _ui.update {
                    it.copy(
                        deviceName = event.name ?: it.deviceName,
                        deviceAddress = event.address,
                        phase = SessionPhase.DISCOVERING,
                        phaseText = "Обнаружение сервисов…",
                        errorMessage = null,
                    )
                }
            }

            is TransportEvent.ModuleFound -> {
                diagnostics.event(
                    "SESSION",
                    "BLE module resolved: ${event.module.name} service=${event.module.serviceString}",
                )
                _ui.update {
                    it.copy(
                        moduleName = event.module.name,
                        moduleServiceUuid = event.module.serviceString,
                        phase = SessionPhase.REVERSING,
                        phaseText = "Определение типа BLE-модуля…",
                    )
                }
            }

            is TransportEvent.Ready -> {
                diagnostics.event(
                    "SESSION",
                    "RX notifications enabled, payload=${event.payloadSize} bytes",
                )
                onLinkUp()
                _ui.update { it.copy(payloadSize = event.payloadSize) }
                startHandshake()
            }

            is TransportEvent.FrameReceived -> handleIncomingFrame(event.frame)

            is TransportEvent.Disconnected -> onDisconnected()

            is TransportEvent.Failed -> onFailure(event.message)
        }
    }

    private fun startHandshake() {
        step = Step.PAIRING
        // The very first frame is the write, not a read. The adapter's pairing window opens the
        // moment the connection is up and closes within seconds, so nothing may be read first.
        pairPhase = PairPhase.WRITE
        pairCycles = 0
        pairingConfirmed = false
        // Use the key this heater is known by, if any; otherwise the vendor default.
        activePairingKey = prefs.pairingKey(_ui.value.deviceAddress)
        stepAttempts = 0
        ticksInStep = 0
        lastFrameElapsedMs = 0L
        reconnectJob?.cancel()
        reconnectJob = null
        diagnostics.event(
            "HANDSHAKE",
            "start; sending hello and the registration write at once — the adapter pairing " +
                "window is open now",
        )
        // The reference application sends exactly this frame in onSerialConnect(), i.e. the
        // instant notifications are enabled, and it never waits for an answer.
        transmit(
            Commands.hello(prefs.deviceId(activePairingKey)),
            description = "hello (device_ID, no answer expected)",
        )
        diagnostics.event(
            "PAIRING",
            "registration key for ${_ui.value.deviceAddress ?: "(no address)"}: " +
                Commands.toHex(activePairingKey),
        )
        updatePhaseForCurrentStep()
    }

    private fun onDisconnected() {
        diagnostics.event("SESSION", "disconnected (userRequested=$userRequestedDisconnect)")
        lastFrameElapsedMs = 0L
        if (userRequestedDisconnect) {
            setPhase(SessionPhase.DISCONNECTED, "Соединение закрыто")
            _ui.update { it.copy(linkLost = false) }
        } else {
            startReconnect()
        }
    }

    private fun onFailure(message: String) {
        diagnostics.event("ERROR", message)
        _ui.update { it.copy(errorMessage = message) }
        if (_ui.value.phase != SessionPhase.ONLINE) {
            setPhase(SessionPhase.ERROR, message)
        }
    }

    /** Called once a link is up again; clears the exhausted reconnect budget. */
    private fun onLinkUp() {
        reconnectExhausted = false
    }

    // ---- frame handling --------------------------------------------------

    private fun handleIncomingFrame(raw: ByteArray) {
        // The journal records every received frame, including the ones with a bad CRC.
        diagnostics.rx(raw)
        val parsed = FrameCodec.parseFrame(raw)
        if (!parsed.crcValid) return

        // Any valid frame proves the device is alive, even when it withholds values.
        lastFrameElapsedMs = SystemClock.elapsedRealtime()
        if (_ui.value.linkLost) {
            diagnostics.event("LINK", "frames resumed -> link restored")
            _ui.update { it.copy(linkLost = false) }
        }

        watchForAuthorisation(parsed)
        logCommandEcho(parsed)
        applyRamSlots(parsed)
        applyFlashSlots(parsed)
        recordSweepSlots(parsed)
        checkCommandEffect()

        if (_ui.value.phase.isHandshake) {
            matchHandshakeFrame(parsed)
        }
    }

    /**
     * Watches for the authorisation frame in **any** phase.
     *
     * Field evidence: the frame that releases the values is pushed by the adapter when its button
     * is pressed, and it is **unsolicited** — in the successful run it arrived shortly after an
     * ordinary state poll for R10/R11/R6, not as an answer to a pairing exchange. Recognition must
     * therefore not be tied to the pairing step, or the authorisation would be missed whenever the
     * button is pressed after the app has moved on.
     */
    private fun watchForAuthorisation(frame: ParsedFrame) {
        if (_ui.value.paired) return
        if (frame.setterEcho() != SetterEcho.ACCEPTED) return
        diagnostics.event(
            "PAIRING",
            "PAIRING ACCEPTED: the adapter pushed a clean echo of the registration write — " +
                "the values will start arriving now",
        )
        pairingConfirmed = true
        _ui.update { it.copy(paired = true, errorMessage = null) }
    }

    /**
     * Captures every identified `F` / `R` slot while a sweep is running, so the journal ends up
     * holding the whole layout instead of just the parameters the poll cycle happens to ask for.
     */
    private fun recordSweepSlots(frame: ParsedFrame) {
        if (!isSweeping) return
        val slots = frame.readableSlots()
        sweepFlash.record(ParamType.F, slots)
        sweepRam.record(ParamType.R, slots)
    }

    /**
     * Writes the consolidated sweep result, which is the artifact the field log is read for.
     *
     * The three buckets are reported separately on purpose: "has a value" and "exists but has no
     * data" are very different findings, and a number that is never echoed at all is a third one.
     */
    private fun finishSweep() {
        isSweeping = false
        sweepDrainTicks = 0

        reportSweep("flash / settings", sweepFlash, F_SWEEP_RANGE)
        reportSweep("ram", sweepRam, R_SWEEP_RANGE)

        diagnostics.event(
            "SWEEP",
            "complete: F ${sweepFlash.valuesWithData.size} with values, " +
                "R ${sweepRam.valuesWithData.size} with values",
        )
        _ui.update {
            it.copy(
                sweepProgress = "готово: F ${sweepFlash.valuesWithData.size}, " +
                    "R ${sweepRam.valuesWithData.size}",
                sweepRunning = false,
            )
        }
    }

    private fun reportSweep(label: String, result: SweepResult, range: IntRange) {
        diagnostics.event("SWEEP", "-- $label --")
        if (result.valuesWithData.isEmpty()) {
            diagnostics.event("SWEEP", "  (nothing returned a value)")
        } else {
            result.valuesWithData.forEach { (number, value) ->
                diagnostics.event("SWEEP", "  * $number = $value")
            }
        }
        result.echoedWithoutData.takeIf { it.isNotEmpty() }?.let { empty ->
            diagnostics.event("SWEEP", "  exists but empty: $empty")
        }
        result.notEchoed(range).takeIf { it.isNotEmpty() }?.let { absent ->
            diagnostics.event("SWEEP", "  never echoed (unknown or write-only): $absent")
        }
    }

    /**
     * Applies the live state carried by RAM slots.
     *
     * Only params the device actually returned with usable flags are touched, so a partial answer
     * can never wipe the rest. Any usable RAM slot also proves the link is alive.
     */
    private fun applyRamSlots(frame: ParsedFrame) {
        val values = frame.usableValues(ParamType.R)
        val ramSlots = frame.readableSlots().filter { it.typeParam == ParamType.R }

        // The heater answers, but marks the requested RAM values as unavailable until the user
        // confirms the connection on its own panel. Recognising this keeps a device that is
        // actively replying from being reported as "no link".
        //
        // Skipped during a sweep: the sweep asks for flash numbers too, and a flash answer that
        // carries values would otherwise keep flipping this flag off and on.
        if (isSweeping) {
            if (values.isEmpty()) return
            _ui.update {
                it.copy(state = it.state.applyRamSlots(values), lastStatusWallClockMs = System.currentTimeMillis())
            }
            return
        }

        val withheld = ramSlots.isNotEmpty() && ramSlots.none { it.isUsable }
        if (withheld != _ui.value.awaitingConfirmation) {
            diagnostics.event(
                "DEVICE",
                if (withheld) {
                    "device withholds RAM values (slots flagged empty/wait) — " +
                        "confirmation on the heater panel is probably required"
                } else {
                    "device started returning usable RAM values"
                },
            )
            _ui.update { it.copy(awaitingConfirmation = withheld) }
        }

        if (values.isEmpty()) return

        val merged = _ui.value.state.applyRamSlots(values)
        // The first usable reading is what marks this heater as "worth reconnecting to".
        val isFirstLiveData = _ui.value.liveDataStartedAt == 0L

        _ui.update {
            it.copy(
                state = merged,
                lastStatusWallClockMs = System.currentTimeMillis(),
                // Stamped once per session: this is what makes the UI jump to the live panel.
                liveDataStartedAt = if (it.liveDataStartedAt == 0L) {
                    System.currentTimeMillis()
                } else {
                    it.liveDataStartedAt
                },
            )
        }
        // Feed the operating history; it writes a record whenever the stage changes.
        stageJournal.onState(merged, linkLost = false, nowMs = System.currentTimeMillis())

        if (isFirstLiveData) {
            _ui.value.deviceAddress?.let { address ->
                prefs.rememberAutoConnect(address)
                diagnostics.event(
                    "SESSION",
                    "live data received from $address; it will be used for auto-connect",
                )
            }
        }
    }

    /** Applies the device description carried by flash slots: version, serials, fingerprint. */
    private fun applyFlashSlots(frame: ParsedFrame) {
        val values = frame.usableValues(ParamType.F)
        if (values.isEmpty()) return

        versionAccumulator = versionAccumulator.accept(values)
        versionAccumulator.toVersionInfo()?.let { info -> publishVersion(info) }

        val mergedSerials = serialNumbers.applyFlashValues(values)
        if (mergedSerials != serialNumbers) {
            serialNumbers = mergedSerials
            diagnostics.event(
                "SERIAL",
                "heaterId=${mergedSerials.heaterId} adapterId=${mergedSerials.adapterId}",
            )
            _ui.update { it.copy(serials = mergedSerials) }
        }

        HeaterFingerprint.from(values)?.let { fingerprint ->
            if (fingerprint.isPresent != _ui.value.fingerprintPresent) {
                diagnostics.event(
                    "DEVICE",
                    "pairing register F3/F4 is ${if (fingerprint.isPresent) "programmed" else "empty"}",
                )
                _ui.update { it.copy(fingerprintPresent = fingerprint.isPresent) }
            }
        }

        SetupData.parse(frame.raw)?.let { setup ->
            diagnostics.event("DEVICE", "setup frame received, deviceType=${setup.deviceType}")
            _ui.update { it.copy(setup = setup) }
        }
    }

    private fun publishVersion(info: VersionInfo) {
        if (_ui.value.version == info) return
        diagnostics.event(
            "DEVICE",
            "firmware heater=${info.heaterVersion} panel=${info.panelVersion} " +
                "motohours=${info.motohours} binar5s=${info.isBinar5s}",
        )
        _ui.update {
            it.copy(
                version = info,
                firmwareWarning = if (info.isBinar5s) {
                    null
                } else {
                    "Прошивка ${info.heaterVersion}: тип прибора не подтверждён как Binar-5S, " +
                        "приложение работает в режиме чтения"
                },
            )
        }
        // The connection history entry was written before the version was known, so refresh it now
        // that the device can be classified.
        refreshSavedDeviceFlag(info.isBinar5s)
    }

    /**
     * Rewrites the stored history entry for the current device once its type is known.
     * The entry is created on connect, but the firmware version only arrives afterwards.
     */
    private fun refreshSavedDeviceFlag(isBinar5s: Boolean) {
        val address = _ui.value.deviceAddress ?: return
        val stored = prefs.savedDevices().firstOrNull { it.address == address } ?: return
        if (stored.binar == isBinar5s) return
        prefs.rememberDevice(stored.copy(binar = isBinar5s))
    }

    // ---- handshake -------------------------------------------------------

    private fun updatePhaseForCurrentStep() {
        val (phase, text) = when (step) {
            Step.PAIRING -> SessionPhase.HANDSHAKE_KEY to when (pairPhase) {
                PairPhase.READ -> "Ожидание подтверждения (кнопка на адаптере)…"
                PairPhase.WRITE -> "Нажмите кнопку на жгуте адаптера, пока мигает светодиод…"
            }

            Step.DONE -> SessionPhase.ONLINE to "Готов"
        }
        setPhase(phase, text)
    }

    /** Updates the phase and writes every transition to the journal. */
    private fun setPhase(phase: SessionPhase, text: String) {
        val previous = _ui.value.phase
        _ui.update { it.copy(phase = phase, phaseText = text) }
        if (previous != phase) {
            diagnostics.event("PHASE", "${previous.name} -> ${phase.name} ($text)")
        }
    }

    private fun matchHandshakeFrame(frame: ParsedFrame) {
        // Pairing is the only step, and its echo carries a setter slot rather than a value, so it
        // has to be examined on its own terms.
        if (step == Step.PAIRING) onPairingAnswer(frame)
    }

    /**
     * Reads whatever the current answer says about pairing.
     *
     * This never drives the write/read alternation — [tickPairing] owns that, because the
     * exchange is time-critical and must keep its rhythm regardless of what comes back.
     */
    private fun onPairingAnswer(frame: ParsedFrame) {
        // A clean echo of our write settles it; the empty echo means "not authorised yet" and is
        // logged once per cycle rather than acted upon.
        when (frame.setterEcho()) {
            SetterEcho.ACCEPTED -> {
                markPaired("the heater echoed the registration write cleanly")
                return
            }

            SetterEcho.WAITING -> Unit

            null -> Unit
        }

        if (pairPhase != PairPhase.READ) return

        val verdict = frame.pairingVerdict(activePairingKey)

        // Adopt a key the heater already holds, so subsequent writes carry the right bytes. The
        // vendor application does the same and it is what makes a repeat connection automatic.
        if (verdict.state == PairingState.VALUES) {
            val stored = HeaterFingerprint.from(frame.usableValues(ParamType.F))?.storedKey()
            if (stored != null && (!stored.contentEquals(activePairingKey))) {
                activePairingKey = stored
                _ui.value.deviceAddress?.let { prefs.savePairingKey(it, stored) }
                diagnostics.event(
                    "PAIRING",
                    "heater holds a key already; reusing it (bytes not logged)",
                )
            }
        }

        if (verdict.recognised) {
            markPaired("the register read back holds the key we sent")
        }
    }

    private fun markPaired(reason: String) {
        if (pairingConfirmed) return
        pairingConfirmed = true
        diagnostics.event(
            "PAIRING",
            "PAIRING ACCEPTED after ${pairCycles + 1} cycle(s): $reason",
        )
        _ui.update { it.copy(paired = true, errorMessage = null) }
        advanceStep()
    }

    private fun nextPairCycleOrGiveUp() {
        if (pairCycles < MAX_PAIR_CYCLES) {
            // Alternate write / read so the button press is caught in either half of the exchange.
            pairPhase = if (pairPhase == PairPhase.WRITE) PairPhase.READ else PairPhase.WRITE
            ticksInStep = 0
            stepAttempts = 0
            updatePhaseForCurrentStep()
        } else {
            diagnostics.event(
                "PAIRING",
                "not authorised yet; continuing to poll — press the button on the adapter " +
                    "while its LED blinks, the authorisation will be picked up automatically",
            )
            _ui.update {
                it.copy(
                    awaitingConfirmation = true,
                    errorMessage = null,
                )
            }
            advanceStep()
        }
    }

    private fun advanceStep() {
        stepAttempts = 0
        ticksInStep = 0
        pairPhase = PairPhase.WRITE
        pairCycles = 0
        step = Step.DONE
        onOnline()
    }

    private fun onOnline() {
        diagnostics.event("SESSION", "handshake complete, entering ONLINE")
        // Start the watchdog now, so a heater that never answers is reported as "no link".
        lastFrameElapsedMs = SystemClock.elapsedRealtime()
        updatePhaseForCurrentStep()
        // Asked once on the way in, but not waited on: the answer, if any, is picked up during
        // normal polling and only fills in the "About" screen.
        transmit(Commands.getSetup(F41, F42, F43))
        val address = _ui.value.deviceAddress ?: return
        prefs.rememberDevice(
            SavedDevice(
                name = _ui.value.deviceName ?: "(без имени)",
                address = address,
                binar = _ui.value.version?.isBinar5s == true,
                lastConnectedMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun sendCurrentStepFrame() {
        when (step) {
            Step.PAIRING -> when (pairPhase) {
                PairPhase.READ -> transmit(Commands.getKey())

                PairPhase.WRITE -> {
                    diagnostics.event(
                        "PAIRING",
                        "registration write F8/F9 sent (cycle ${pairCycles + 1} of $MAX_PAIR_CYCLES); " +
                            "press the button on the adapter now if its LED is blinking",
                    )
                    transmit(Commands.setKey(activePairingKey))
                }
            }

            Step.DONE -> Unit
        }
    }

    // ---- main loop -------------------------------------------------------

    /**
     * One step of the normal poll.
     *
     * While the pairing has not been confirmed, every [PAIR_RETRY_TICKS] steps is replaced by the
     * registration write. The adapter's authorisation window is short and reopens on each blink,
     * so the app has to be writing at the moment the button is pressed, which may well be after
     * the handshake has already moved on to reading. The reference application likewise repeats
     * this exchange for as long as it is connected and unpaired.
     */
    private fun pollOnce() {
        if (!_ui.value.paired) {
            pairRetryTick++
            if (pairRetryTick % PAIR_RETRY_TICKS == 0) {
                transmit(Commands.setKey(activePairingKey))
                return
            }
        }
        transmit(POLL_REQUESTS[pollIndex % POLL_REQUESTS.size]())
        pollIndex++
    }

    private suspend fun sessionLoop() {
        while (scope.isActive) {
            when (_ui.value.phase) {
                SessionPhase.HANDSHAKE_HELLO,
                SessionPhase.HANDSHAKE_VERSION,
                SessionPhase.HANDSHAKE_KEY,
                SessionPhase.HANDSHAKE_SERIAL,
                -> tickHandshake()

                SessionPhase.ONLINE -> {
                    // Never start a frame while the previous one is still being sent.
                    if (transport.isWriteIdle) {
                        if (commandQueue.isNotEmpty()) {
                            // A control command goes first: it was queued by a tap and the user
                            // is watching the heater, so it must not wait behind 31 sweep frames.
                            sendQueuedCommand()
                        } else if (sweepQueue.isNotEmpty()) {
                            transmit(sweepQueue.removeFirst())
                            sweepFramesSent++
                            _ui.update {
                                it.copy(sweepProgress = "$sweepFramesSent / $sweepTargetFrames")
                            }
                            // Give the answers of the last frames time to land before summarising.
                            if (sweepQueue.isEmpty()) sweepDrainTicks = SWEEP_DRAIN_TICKS
                        } else if (isSweeping) {
                            if (sweepDrainTicks > 0) sweepDrainTicks-- else finishSweep()
                        } else {
                            pollOnce()
                        }
                    }
                    checkLink()
                    checkCommandTimeout()
                    stateLogTick++
                    if (stateLogTick >= STATE_LOG_EVERY_TICKS) {
                        stateLogTick = 0
                        logCurrentState()
                    }
                }

                else -> stateLogTick = 0
            }
            delay(TICK_MS)
        }
    }

    /** Pairing is the only step left, so the handshake tick is just the pairing tick. */
    private fun tickHandshake() = tickPairing()

    /**
     * The pairing exchange, run as a fast alternation of write and read.
     *
     * Timing is the whole point here. On the real device the adapter's pairing LED starts
     * blinking almost immediately after the connection is established and has already stopped by
     * the time a slower sequence would get around to asking the user to press the button. The
     * reference application therefore writes in `onSerialConnect()`, the instant notifications
     * come up, and its handler repeats the exchange continuously while unpaired.
     *
     * This loop does the same: one frame every [PAIR_CYCLE_TICKS], alternating between the write
     * and the read-back, for [MAX_PAIR_CYCLES] frames.
     */
    private fun tickPairing() {
        if (ticksInStep == 0) {
            if (!transport.isWriteIdle) return
            sendCurrentStepFrame()
        }
        ticksInStep++
        if (ticksInStep < PAIR_CYCLE_TICKS) return

        ticksInStep = 0
        pairCycles++
        pairPhase = if (pairPhase == PairPhase.WRITE) PairPhase.READ else PairPhase.WRITE

        if (pairCycles >= MAX_PAIR_CYCLES) {
            nextPairCycleOrGiveUp()
            return
        }
        updatePhaseForCurrentStep()
    }

    /**
     * Writes the decoded state to the journal about once a second, so that a field test can be
     * read back as a time series of temperatures, voltage and stage.
     */
    private fun logCurrentState() {
        val state = _ui.value.state
        if (state.isEmpty) {
            diagnostics.event(
                "STATE",
                "no usable state yet (awaitingConfirmation=${_ui.value.awaitingConfirmation}, " +
                    "linkLost=${_ui.value.linkLost}, voltage=${state.voltage}, stage=${state.stage})",
            )
            return
        }
        diagnostics.event(
            "STATE",
            "U=${state.voltage}V air=${state.tempAir} liquid=${state.tempLiquid} " +
                "work=${state.workTimeMinutes}min fault=${state.faultCode} " +
                "stage=${state.stage} mode=${state.mode} warm=${state.warmingUp}",
        )
    }

    private fun checkLink() {
        val last = lastFrameElapsedMs
        if (last == 0L) return
        val lost = SystemClock.elapsedRealtime() - last > LINK_TIMEOUT_MS
        if (lost != _ui.value.linkLost) {
            diagnostics.event(
                "LINK",
                if (lost) {
                    "no frame from the device for more than $LINK_TIMEOUT_MS ms -> NO LINK"
                } else {
                    "frames resumed -> link restored"
                },
            )
            // The stage in progress cannot be observed any more, so close it where the data ended.
            if (lost) stageJournal.onLinkDown(System.currentTimeMillis())
            _ui.update { it.copy(linkLost = lost) }
        }
    }

    // ---- reconnect -------------------------------------------------------

    /**
     * Starts one reconnect cycle with a single, monotonic attempt counter.
     *
     * Guarded by [isReconnecting]: a failed attempt raises `onDisconnected`, which must not
     * restart the cycle and reset the counter — that bug made the 15 attempt budget loop forever.
     */
    private fun startReconnect() {
        if (isReconnecting) return
        if (reconnectExhausted) {
            diagnostics.event("RECONNECT", "budget already exhausted, waiting for the user")
            return
        }

        val address = currentDeviceAddress
        if (address == null) {
            setPhase(SessionPhase.ERROR, "Прибор не выбран")
            return
        }
        val manager = context.getSystemService(BluetoothManager::class.java)
        val device = try {
            manager?.adapter?.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (device == null) {
            setPhase(SessionPhase.ERROR, "Некорректный адрес прибора")
            return
        }

        reconnectJob = scope.launch {
            for (attempt in 1..MAX_RECONNECT_ATTEMPTS) {
                diagnostics.event("RECONNECT", "attempt $attempt of $MAX_RECONNECT_ATTEMPTS to $address")
                _ui.update {
                    it.copy(
                        phase = SessionPhase.RECONNECTING,
                        phaseText = "Переподключение: попытка $attempt из $MAX_RECONNECT_ATTEMPTS",
                        reconnectAttempt = attempt,
                        linkLost = false,
                    )
                }
                transport.connect(device)
                delay(CONNECT_TIMEOUT_MS)
                if (transport.isReady) {
                    diagnostics.event("RECONNECT", "link up on attempt $attempt")
                    _ui.update { it.copy(reconnectAttempt = 0) }
                    return@launch
                }
            }
            diagnostics.event("RECONNECT", "gave up after $MAX_RECONNECT_ATTEMPTS attempts")
            reconnectExhausted = true
            _ui.update {
                it.copy(
                    reconnectAttempt = 0,
                    errorMessage = "Превышено число попыток переподключения ($MAX_RECONNECT_ATTEMPTS)",
                )
            }
            setPhase(SessionPhase.ERROR, "Не удалось восстановить связь")
        }
    }

    // ---- helpers ---------------------------------------------------------

    private fun transmit(frame: ByteArray, description: String? = null) {
        diagnostics.tx(frame, description)
        transport.write(frame)
    }

    private fun resetSessionData() {
        lastFrameElapsedMs = 0L
        stateLogTick = 0
        versionAccumulator = VersionAccumulator()
        serialNumbers = SerialNumbers()
        cancelSweep()
        commandQueue.clear()
        commandWatch = null
        _ui.update {
            it.copy(
                state = DeviceState(),
                version = null,
                setup = null,
                serials = SerialNumbers(),
                linkLost = false,
                errorMessage = null,
                firmwareWarning = null,
                lastStatusWallClockMs = 0L,
                liveDataStartedAt = 0L,
                moduleName = null,
                moduleServiceUuid = null,
                fingerprintPresent = false,
                paired = false,
                awaitingConfirmation = false,
                commandOutcome = null,
            )
        }
    }

    companion object {
        /** Poll period confirmed against the heater; do not change. */
        const val TICK_MS = 100L

        /** No usable value for 5 s means "no link". */
        const val LINK_TIMEOUT_MS = 5_000L

        /**
         * How long a control command gets to show an effect before the journal calls it unanswered.
         *
         * Generous on purpose: STOP has to run the cool-down before the stage moves, and the
         * report must not call a slow but healthy reaction a failure.
         */
        private const val COMMAND_EFFECT_WINDOW_MS = 15_000L

        /** At most 15 reconnect attempts, 1 s apart. */
        const val MAX_RECONNECT_ATTEMPTS = 15
        const val CONNECT_TIMEOUT_MS = 5_000L

        /** The decoded state is written to the journal once a second (10 ticks of 100 ms). */
        private const val STATE_LOG_EVERY_TICKS = 10

        /** Ticks to wait after the last sweep frame so its answers can arrive before summarising. */
        private const val SWEEP_DRAIN_TICKS = 15

        /**
         * Ticks per frame of the pairing exchange (100 ms each).
         *
         * Kept short: the adapter's pairing window is only open for a few seconds right after the
         * connection, so the write has to go out immediately and then be repeated, not waited on.
         */
        private const val PAIR_CYCLE_TICKS = 3

        /**
         * Poll steps between registration writes while the pairing is still unconfirmed
         * (100 ms each). About twice a second: frequent enough to catch the adapter's window,
         * sparse enough not to hammer the register.
         */
        private const val PAIR_RETRY_TICKS = 5

        /**
         * Frames in one pairing attempt. At [PAIR_CYCLE_TICKS] each this is about 9 seconds of
         * continuous write/read alternation — long enough to cover the whole time the adapter LED
         * blinks, and short enough to reach the normal poll before the watchdog fires.
         */
        private const val MAX_PAIR_CYCLES = 15

        private val F_SWEEP_RANGE = 1..70
        private val R_SWEEP_RANGE = 1..20

        /**
         * The state poll of the reference implementation: three rotating RAM requests, one frame
         * per pass. The triples are confirmed correct for the hardware.
         */
        private val POLL_REQUESTS: List<() -> ByteArray> = listOf(
            { Commands.getParameters(3, 8, 9) },
            { Commands.getParameters(10, 11, 6) },
            { Commands.getParameters(5, 7, 4) },
        )

        private const val F41 = FlashParam.VERSION_HEATER
        private const val F42 = FlashParam.VERSION_PANEL
        private const val F43 = FlashParam.MOTO_HOURS

        /**
         * Setup read, never confirmed against hardware, so it is only used
         * to try to capture an answer in the journal.
         */
        private const val SETUP_READ_A = 13
        private const val SETUP_READ_B = 11
        private const val SETUP_READ_C = 12
    }
}
