package com.example.binar5s.log

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Persistent, human readable log of everything that happens on the BLE link.
 *
 * The heater is normally tested away from a development machine, so the log has to survive the
 * process: every line is flushed to the file system immediately and rotation keeps the most
 * recent history instead of growing without bound.
 *
 * Default location:
 * `/sdcard/Android/data/<applicationId>/files/logs/binar5s.log`
 *
 * No storage permission is required on API 29+. The files can be retrieved with
 * `adb pull /sdcard/Android/data/<applicationId>/files/logs/` or from the log screen, which
 * offers "share" and "copy to Downloads".
 */
class FileLog(
    private val context: Context,
    private val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) {

    private val lock = Any()
    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private var stream: FileOutputStream? = null

    /** Resolved lazily: touching external storage in `Application.onCreate` would block startup. */
    val directory: File by lazy {
        (context.getExternalFilesDir(LOG_DIR_NAME) ?: File(context.filesDir, LOG_DIR_NAME))
            .also { it.mkdirs() }
    }

    val currentFile: File
        get() = File(directory, LOG_FILE_NAME)

    /** Existing log files, newest first. */
    fun files(): List<File> {
        val candidates = buildList {
            add(currentFile)
            for (i in 1 until maxFiles) add(File(directory, "$LOG_FILE_NAME.$i"))
        }
        return candidates.filter { it.exists() && (it.length() > 0) }
    }

    fun append(category: String, message: String) {
        appendRaw("${timestamp()} [$category] ${sanitize(message)}")
    }

    /** Appends [line] verbatim, prefixed with a timestamp. */
    fun appendRaw(line: String) {
        synchronized(lock) {
            runCatching {
                rotateIfNeededLocked()
                val out = openLocked()
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
    }

    /** Writes a banner so several test runs can be told apart in one file. */
    fun banner(title: String, details: String) {
        appendRaw("")
        appendRaw(SEPARATOR)
        appendRaw("$title    ${timestamp()}")
        details.lineSequence().forEach { appendRaw(it) }
        appendRaw(SEPARATOR)
    }

    fun clear() {
        synchronized(lock) {
            runCatching { stream?.close() }
            stream = null
            files().forEach { runCatching { it.delete() } }
            // Rotation leftovers may be empty but still present.
            File(directory, "$LOG_FILE_NAME.${maxFiles - 1}").delete()
        }
    }

    fun close() {
        synchronized(lock) {
            runCatching { stream?.close() }
            stream = null
        }
    }

    private fun openLocked(): FileOutputStream {
        stream?.let { return it }
        currentFile.parentFile?.mkdirs()
        val opened = FileOutputStream(currentFile, true)
        stream = opened
        return opened
    }

    private fun rotateIfNeededLocked() {
        if (!currentFile.exists()) return
        if (currentFile.length() < maxFileSizeBytes) return

        runCatching { stream?.close() }
        stream = null

        // Shift: oldest is dropped, each file moves one slot down, the active file becomes .1
        File(directory, "$LOG_FILE_NAME.${maxFiles - 1}").delete()
        for (i in (maxFiles - 2) downTo 1) {
            val from = File(directory, "$LOG_FILE_NAME.$i")
            if (from.exists()) from.renameTo(File(directory, "$LOG_FILE_NAME.${i + 1}"))
        }
        currentFile.renameTo(File(directory, "$LOG_FILE_NAME.1"))
    }

    private fun timestamp(): String = LocalDateTime.now().format(formatter)

    /** Keeps one log record on one line. */
    private fun sanitize(message: String): String =
        message.replace('\r', ' ').replace('\n', ' ')

    companion object {
        const val LOG_DIR_NAME = "logs"
        const val LOG_FILE_NAME = "binar5s.log"
        const val DEFAULT_MAX_FILE_SIZE_BYTES = 8L * 1024 * 1024
        const val DEFAULT_MAX_FILES = 4
        private const val SEPARATOR =
            "=============================================================================="
    }
}
