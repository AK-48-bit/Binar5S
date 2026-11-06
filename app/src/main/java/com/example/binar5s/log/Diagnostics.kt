package com.example.binar5s.log

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.example.binar5s.protocol.Commands
import com.example.binar5s.protocol.FRAME_SIZE
import com.example.binar5s.protocol.FrameCodec
import java.io.File

/**
 * Single entry point for diagnostics.
 *
 * Every event goes to two places at once:
 *  * [exchange] — in-memory ring buffer rendered by the "Журнал" screen,
 *  * [FileLog] — the persistent file analysed after a field test.
 *
 * The log file is meant to be the *only* thing needed to diagnose a remote test run, so it
 * records the raw bytes as well as the decoded meaning of every frame.
 */
class Diagnostics(private val context: Context) {

    val exchange = ExchangeLog()

    private val fileLog = FileLog(context)

    /** Authoritative journal: internal storage, out of reach of the system storage cleaner. */
    val currentFile: File get() = fileLog.currentFile

    /**
     * The same journal on shared storage, so it can be pulled without root (`adb pull`).
     *
     * `null` when external storage is unavailable; the primary copy is unaffected by that and the
     * journal keeps working.
     */
    val mirrorFile: File? get() = fileLog.mirrorFile

    fun files(): List<File> = fileLog.files()

    /**
     * Total size of every log file. Shown in the UI because the in-memory list is per-process
     * while the file survives restarts: an empty list must not look like "nothing was recorded".
     */
    fun totalSizeBytes(): Long = files().sumOf { it.length() }

    /** Free-form event line (scan results, GATT discovery, state machine transitions, errors). */
    fun event(category: String, message: String) = fileLog.append(category, message)

    /** Writes a banner with build information so separate field runs can be told apart. */
    fun banner(title: String) = fileLog.banner(title, buildInfo())

    /** Records an outgoing frame. [description] overrides the automatic decoding (hello frame). */
    fun tx(frame: ByteArray, description: String? = null) {
        val parsed = FrameCodec.parseFrame(frame)
        val text = description ?: Commands.describe(parsed, fromDevice = false)
        val hex = Commands.toHex(frame)
        exchange.record(System.currentTimeMillis(), Direction.TX, hex, text, crcError = false)
        fileLog.append(TAG_TX, "$hex | $text")
    }

    /** Records an incoming frame. Frames with a bad CRC are still written to the journal. */
    fun rx(frame: ByteArray) {
        val parsed = FrameCodec.parseFrame(frame)
        val crcError = !parsed.crcValid
        val text = Commands.describe(parsed, fromDevice = true)
        val hex = Commands.toHex(frame)
        exchange.record(System.currentTimeMillis(), Direction.RX, hex, text, crcError)
        fileLog.append(if (crcError) TAG_RX_BAD_CRC else TAG_RX, "$hex | $text")
    }

    /**
     * Records a raw notification exactly as it arrived. Written only when the chunk is not a
     * clean 20 byte frame, i.e. when the framing or the negotiated MTU is not what we assume.
     */
    fun rawChunk(payloadSize: Int, value: ByteArray) {
        if (value.size == FRAME_SIZE) return
        fileLog.append(
            TAG_RX_CHUNK,
            "payload=$payloadSize received=${value.size} bytes: ${Commands.toHex(value)}",
        )
    }

    fun clear() {
        exchange.clear()
        fileLog.clear()
    }

    /** Releases the log file handle. Every line is already flushed, so nothing is lost. */
    fun close() = fileLog.close()

    /**
     * Copies every log file into the public Downloads collection so it is reachable from a file
     * manager without a cable. Returns the resulting display name, or `null` on failure.
     */
    fun exportToDownloads(): String? {
        val name = "binar5s-log-${System.currentTimeMillis()}.txt"
        return runCatching {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return@runCatching null
            resolver.openOutputStream(uri)?.use { output ->
                files().forEach { file -> file.inputStream().use { it.copyTo(output) } }
            } ?: return@runCatching null
            name
        }.getOrNull()
    }

    private fun buildInfo(): String {
        val versionName = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "?"
        return buildString {
            append("app=").append(versionName)
            append("  android=").append(Build.VERSION.RELEASE)
            append(" (API ").append(Build.VERSION.SDK_INT).append(")")
            append("  device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
        }
    }

    companion object {
        private const val TAG_TX = "TX"
        private const val TAG_RX = "RX"
        private const val TAG_RX_BAD_CRC = "RX-CRC-ERROR"
        private const val TAG_RX_CHUNK = "RX-CHUNK"
    }
}
