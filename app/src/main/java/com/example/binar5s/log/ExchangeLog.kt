package com.example.binar5s.log

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class Direction { TX, RX }

data class LogEntry(
    val timeMs: Long,
    val direction: Direction,
    val hex: String,
    val description: String,
    val crcError: Boolean,
)

data class LogStats(
    val sent: Int = 0,
    val received: Int = 0,
    val crcErrors: Int = 0,
)

/**
 * Ring buffer of exchange records (at least 2000 entries).
 *
 * Every received frame is recorded, including the ones with a bad CRC (0 % of CRC
 * errors may be skipped in the journal).
 */
class ExchangeLog(private val capacity: Int = DEFAULT_CAPACITY) {

    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(capacity)

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    private val _stats = MutableStateFlow(LogStats())
    val stats: StateFlow<LogStats> = _stats.asStateFlow()

    var sent: Int = 0
        private set
    var received: Int = 0
        private set
    var crcErrors: Int = 0
        private set

    fun record(
        timeMs: Long,
        direction: Direction,
        hex: String,
        description: String,
        crcError: Boolean = false,
    ) {
        val entry = LogEntry(timeMs, direction, hex, description, crcError)
        val snapshot: List<LogEntry>
        val stats: LogStats
        synchronized(lock) {
            if (direction == Direction.TX) sent++ else received++
            if (crcError) crcErrors++
            buffer.addLast(entry)
            while (buffer.size > capacity) buffer.removeFirst()
            snapshot = buffer.toList()
            stats = LogStats(sent, received, crcErrors)
        }
        _entries.value = snapshot
        _stats.value = stats
    }

    fun clear() {
        val snapshot: List<LogEntry>
        synchronized(lock) {
            buffer.clear()
            sent = 0
            received = 0
            crcErrors = 0
            snapshot = emptyList()
        }
        _entries.value = snapshot
        _stats.value = LogStats()
    }

    companion object {
        const val DEFAULT_CAPACITY = 2000
    }
}
