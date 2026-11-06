package com.example.binar5s.log

import android.content.Context
import com.example.binar5s.protocol.DeviceState
import com.example.binar5s.protocol.HeaterStage
import com.example.binar5s.protocol.StageKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * One completed stay on a stage.
 *
 * A record is written when the stage *ends*, because only then are the duration and the closing
 * readings known. [endLiquidTemp] and [endVoltage] are what the heater reported on the last update
 * before the switch, i.e. the state the stage finished in.
 */
data class StageRecord(
    /** Local wall clock of the moment the stage began. */
    val startedAtMs: Long,
    val durationMs: Long,
    val number: Int,
    val kind: StageKind,
    val power: Int,
    val endLiquidTemp: Int?,
    val endVoltage: Float?,
    val endFaultCode: Int?,
) {
    /** Local wall clock of the moment the stage ended. */
    val endedAtMs: Long get() = startedAtMs + durationMs
}

/**
 * Continuous log of the heater's operating stages.
 *
 * Every time the reported stage changes, the previous stay is closed and appended to a file; the
 * log therefore accumulates across app runs and across heaters.
 *
 * Two files live side by side:
 *
 *  * `stage_history.log` — completed stays, appended one line at a time;
 *  * `stage_current.log` — the stage that is running right now, refreshed at most every
 *    [REFRESH_MS] so that a stage which is interrupted by the app being closed can still be
 *    closed off with a sensible duration and the last readings seen.
 *
 * Text format, `\u001F` separated, one record per line:
 * `startedAt | duration | number | kind | power | liquid | voltage | fault`
 */
class StageJournal(
    private val directory: File,
    private val maxRecords: Int = MAX_RECORDS,
    /**
     * Second copy on shared storage, so the history can be pulled with `adb pull`.
     *
     * Passing it is optional: without it the journal simply has one copy, which is what the tests
     * do. In the application the primary lives in internal storage, because the shared directory
     * `/sdcard/Android/data/<id>/` is emptied by system storage cleaners and by uninstalling an
     * older build — a field run of the exchange journal was lost exactly that way.
     */
    private val mirrorDirectory: File? = null,
) {

    private val lock = Any()

    init {
        directory.mkdirs()
        mirrorDirectory?.mkdirs()
    }

    val historyFile: File get() = File(directory, HISTORY_FILE_NAME)
    private val currentFile: File get() = File(directory, CURRENT_FILE_NAME)
    private val mirrorHistoryFile: File?
        get() = mirrorDirectory?.let { File(it, HISTORY_FILE_NAME) }
    private val mirrorCurrentFile: File?
        get() = mirrorDirectory?.let { File(it, CURRENT_FILE_NAME) }

    private val _records = MutableStateFlow<List<StageRecord>>(emptyList())
    /** Completed stays, newest first. */
    val records: StateFlow<List<StageRecord>> = _records.asStateFlow()

    private val _current = MutableStateFlow<StageRecord?>(null)
    /** The stage running right now, or `null`. Not yet part of [records]. */
    val current: StateFlow<StageRecord?> = _current.asStateFlow()

    // ---- live state ------------------------------------------------------

    private var stageKey: Pair<Int, Int>? = null
    private var startedAtMs = 0L
    private var lastSeenLiquid: Int? = null
    private var lastSeenVoltage: Float? = null
    private var lastSeenFault: Int? = null
    private var lastFileWriteMs = 0L

    init {
        load()
    }

    /**
     * Feeds a fresh reading in.
     *
     * [linkLost] closes the running stage: once the connection is gone the app can no longer
     * observe the heater, so the honest thing is to end the record where the data ended rather
     * than leave it open forever.
     */
    fun onState(state: DeviceState, linkLost: Boolean, nowMs: Long) {
        if (linkLost) {
            closeCurrent(nowMs)
            return
        }

        val rawStage = state.stage
        val rawMode = state.mode
        if (rawStage == null || rawMode == null) return

        val stage = HeaterStage.of(rawStage, rawMode)
        val key = stage.number to stage.power

        synchronized(lock) {
            lastSeenLiquid = state.tempLiquid ?: lastSeenLiquid
            lastSeenVoltage = state.voltage ?: lastSeenVoltage
            lastSeenFault = state.faultCode ?: lastSeenFault

            if (stageKey == null) {
                startStage(stage, nowMs)
                return
            }

            if (stageKey != key) {
                closeCurrentLocked(nowMs)
                startStage(stage, nowMs)
                return
            }

            // Same stage: only refresh the marker, and only occasionally, to keep flash writes low.
            if (nowMs - lastFileWriteMs >= REFRESH_MS) {
                writeCurrentLocked()
            }
            publishCurrent()
        }
    }

    /** Ends the running stage, e.g. when the user disconnects. */
    fun onLinkDown(nowMs: Long) = closeCurrent(nowMs)

    /** Removes every completed stay. The stage running right now is not affected. */
    fun clear() {
        synchronized(lock) {
            runCatching { historyFile.delete() }
            mirrorHistoryFile?.let { mirror -> runCatching { mirror.delete() } }
            _records.value = emptyList()
        }
    }

    // ---- internals -------------------------------------------------------

    private fun startStage(stage: HeaterStage, nowMs: Long) {
        stageKey = stage.number to stage.power
        startedAtMs = nowMs
        lastFileWriteMs = nowMs
        writeCurrentLocked()
        publishCurrent()
    }

    private fun closeCurrent(nowMs: Long) {
        synchronized(lock) {
            closeCurrentLocked(nowMs)
            publishCurrent()
        }
    }

    private fun closeCurrentLocked(nowMs: Long) {
        val key = stageKey ?: return
        val duration = (nowMs - startedAtMs).coerceAtLeast(0L)
        val record = StageRecord(
            startedAtMs = startedAtMs,
            durationMs = duration,
            number = key.first,
            kind = kindOfNumber(key.first),
            power = key.second,
            endLiquidTemp = lastSeenLiquid,
            endVoltage = lastSeenVoltage,
            endFaultCode = lastSeenFault,
        )

        // Drop stays that never really happened (a stage that lasted under a second is noise).
        if (duration >= MIN_DURATION_MS) {
            append(record)
            _records.value = listOf(record) + _records.value
        }

        stageKey = null
        lastSeenLiquid = null
        lastSeenVoltage = null
        lastSeenFault = null
        runCatching { currentFile.delete() }
    }

    private fun publishCurrent() {
        val key = stageKey
        _current.value = if (key == null) {
            null
        } else {
            StageRecord(
                startedAtMs = startedAtMs,
                durationMs = 0L,
                number = key.first,
                kind = kindOfNumber(key.first),
                power = key.second,
                endLiquidTemp = lastSeenLiquid,
                endVoltage = lastSeenVoltage,
                endFaultCode = lastSeenFault,
            )
        }
    }

    private fun append(record: StageRecord) {
        runCatching {
            historyFile.appendText(record.encode() + "\n")
        }
        mirrorHistoryFile?.let { mirror ->
            runCatching {
                // A missing mirror means it was wiped outside the application: rebuild it from the
                // authoritative copy rather than letting the pull target start mid-run.
                if (!mirror.exists()) {
                    if (historyFile.exists()) historyFile.copyTo(mirror, overwrite = true)
                } else {
                    mirror.appendText(record.encode() + "\n")
                }
            }
        }
    }

    private fun writeCurrentLocked() {
        val key = stageKey ?: return
        lastFileWriteMs = System.currentTimeMillis()
        val text = listOf(
            startedAtMs.toString(),
            key.first.toString(),
            kindOfNumber(key.first).name,
            key.second.toString(),
            lastFileWriteMs.toString(),
            lastSeenLiquid?.toString().orEmpty(),
            lastSeenVoltage?.toString().orEmpty(),
            lastSeenFault?.toString().orEmpty(),
        ).joinToString(SEPARATOR.toString())
        runCatching { currentFile.writeText(text) }
        mirrorCurrentFile?.let { mirror -> runCatching { mirror.writeText(text) } }
    }

    private fun load() {
        synchronized(lock) {
            // The previous version kept the only copy in the shared folder. If it survived but the
            // internal one is missing, adopt it before anything else so the history is not lost
            // on the very upgrade that was meant to protect it.
            mirrorHistoryFile?.let { mirror ->
                if (!historyFile.exists() && mirror.exists()) {
                    runCatching { mirror.copyTo(historyFile, overwrite = true) }
                }
            }
            val loaded = readHistory()
            _records.value = loaded.reversed()

            // Close a stage that was interrupted by the app being closed. Without this the stay
            // would be lost entirely, which is exactly what "continuous" is meant to prevent.
            readCurrent()?.let { interrupted ->
                if (interrupted.durationMs >= MIN_DURATION_MS) {
                    append(interrupted)
                    _records.value = listOf(interrupted) + _records.value
                }
                runCatching { currentFile.delete() }
            }
        }
    }

    private fun readHistory(): List<StageRecord> {
        if (!historyFile.exists()) return emptyList()
        val lines = runCatching { historyFile.readLines() }.getOrElse { return emptyList() }
        val parsed = lines.mapNotNull { decode(it) }
        if (parsed.size > maxRecords) {
            // Keep the newest entries and rewrite, so the file cannot grow without bound.
            val kept = parsed.takeLast(maxRecords)
            val text = kept.joinToString("\n", postfix = "\n") { it.encode() }
            runCatching { historyFile.writeText(text) }
            mirrorHistoryFile?.let { mirror -> runCatching { mirror.writeText(text) } }
            return kept
        }
        return parsed
    }

    private fun readCurrent(): StageRecord? {
        if (!currentFile.exists()) return null
        val line = runCatching { currentFile.readText().trim() }.getOrNull() ?: return null
        val parts = line.split(SEPARATOR)
        if (parts.size < 5) return null

        val startedAt = parts[0].toLongOrNull() ?: return null
        val number = parts[1].toIntOrNull() ?: return null
        val kind = runCatching { StageKind.valueOf(parts[2]) }.getOrNull() ?: return null
        val power = parts[3].toIntOrNull() ?: 0
        val lastSeen = parts[4].toLongOrNull() ?: startedAt

        return StageRecord(
            startedAtMs = startedAt,
            durationMs = (lastSeen - startedAt).coerceAtLeast(0L),
            number = number,
            kind = kind,
            power = power,
            endLiquidTemp = parts.getOrNull(5)?.toIntOrNull(),
            endVoltage = parts.getOrNull(6)?.toFloatOrNull(),
            endFaultCode = parts.getOrNull(7)?.toIntOrNull(),
        )
    }

    companion object {
        private const val LOG_DIR_NAME = "logs"
        private const val HISTORY_FILE_NAME = "stage_history.log"
        private const val CURRENT_FILE_NAME = "stage_current.log"
        private const val SEPARATOR = '\u001F'

        /**
         * Primary directory: internal storage, which a system storage cleaner cannot empty.
         */
        fun directoryFor(context: Context): File = File(context.filesDir, LOG_DIR_NAME)

        /** Second copy on shared storage, purely so a cable pull works. `null` when unavailable. */
        fun mirrorDirectoryFor(context: Context): File? =
            context.getExternalFilesDir(LOG_DIR_NAME)
                ?.takeIf { it.absolutePath != directoryFor(context).absolutePath }

        /** Exposed so the record codec in this file can use the same separator. */
        internal const val SEPARATOR_CHAR = '\u001F'

        /** How often the running stage is written to disk, in milliseconds. */
        private const val REFRESH_MS = 30_000L

        /** Stays shorter than this are flapping, not a real stage, and are not recorded. */
        private const val MIN_DURATION_MS = 1_000L

        /** Upper bound on stored stays; the oldest are dropped first. */
        private const val MAX_RECORDS = 2000

        /**
         * The stage number is what the log is keyed on, so the kind is re-derived from it rather
         * than trusted to round-trip through the file.
         */
        private fun kindOfNumber(number: Int): StageKind = when (number) {
            0 -> StageKind.READY
            2, 3 -> StageKind.RUNNING
            4 -> StageKind.COMPLETION
            5, 10 -> StageKind.PUMP
            6 -> StageKind.REFILL
            7 -> StageKind.BLOCKED
            8 -> StageKind.STOPPED
            9 -> StageKind.ECO
            11 -> StageKind.WAITING
            12 -> StageKind.BLOWING
            13 -> StageKind.IGNITION
            14 -> StageKind.HEATING
            else -> StageKind.UNKNOWN
        }

        /** One line, or `null` when the line is not a record. */
        internal fun decode(line: String): StageRecord? {
            val parts = line.split(SEPARATOR)
            if (parts.size < 8) return null
            val startedAt = parts[0].toLongOrNull() ?: return null
            val duration = parts[1].toLongOrNull() ?: return null
            val number = parts[2].toIntOrNull() ?: return null
            val kind = runCatching { StageKind.valueOf(parts[3]) }.getOrNull() ?: return null
            val power = parts[4].toIntOrNull() ?: 0
            return StageRecord(
                startedAtMs = startedAt,
                durationMs = duration,
                number = number,
                kind = kind,
                power = power,
                endLiquidTemp = parts[5].toIntOrNull(),
                endVoltage = parts[6].toFloatOrNull(),
                endFaultCode = parts[7].toIntOrNull(),
            )
        }
    }
}

/** One stored line. Public within the module so tests can exercise the format directly. */
internal fun StageRecord.encode(): String = listOf(
    startedAtMs.toString(),
    durationMs.toString(),
    number.toString(),
    kind.name,
    power.toString(),
    endLiquidTemp?.toString().orEmpty(),
    endVoltage?.toString().orEmpty(),
    endFaultCode?.toString().orEmpty(),
).joinToString(StageJournal.SEPARATOR_CHAR.toString())
