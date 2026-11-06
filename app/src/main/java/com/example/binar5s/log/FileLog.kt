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
 * ## Two copies, on purpose
 *
 * A field run was lost once because the only copy lived in
 * `/sdcard/Android/data/<applicationId>/files/logs/`, which is **not** protected storage: the
 * system's own storage cleaner (aggressive on EMUI and MIUI) is free to empty it, and so is an
 * uninstall of an older build. Nothing in the application had to do anything wrong for the file
 * to disappear.
 *
 * So there are now two copies of the same journal:
 *
 * | Copy | Where | Why |
 * |---|---|---|
 * | primary | `filesDir/logs/` (internal) | private, deleted only by uninstall or "clear data"; this one is authoritative |
 * | mirror | `getExternalFilesDir("logs")` | reachable with a plain `adb pull`, no root needed |
 *
 * Every line goes to both. If the mirror is missing when a line arrives — wiped by a cleaner —
 * it is rebuilt from the primary copy instead of silently starting over, so a pull still returns
 * the whole run.
 *
 * ## Clearing leaves a trace
 *
 * [clear] deletes the journal and then writes a single line saying so. Without it a deleted log
 * and a log that was never written look exactly the same from the outside, which is what made
 * "the journal was not saved" impossible to answer.
 */
class FileLog(
    private val context: Context,
    private val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) {

    private val lock = Any()
    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private var stream: FileOutputStream? = null

    /**
     * Authoritative copy: internal storage, not reachable by a storage cleaner.
     *
     * Resolved lazily because touching the file system in `Application.onCreate` would block
     * startup.
     */
    val directory: File by lazy {
        File(context.filesDir, LOG_DIR_NAME).also { it.mkdirs() }
    }

    /** Second copy on shared storage, so a field run can be pulled without root. */
    private val mirrorDirectory: File? by lazy {
        context.getExternalFilesDir(LOG_DIR_NAME)
            ?.takeIf { it.absolutePath != directory.absolutePath }
    }

    /** First (oldest) candidate used by [files]; the primary journal currently being written. */
    val currentFile: File
        get() = File(directory, LOG_FILE_NAME)

    /** The `adb pull`-able copy, or `null` when external storage is unavailable. */
    val mirrorFile: File?
        get() = mirrorDirectory?.let { File(it, LOG_FILE_NAME) }

    /**
     * Existing primary log files, newest first.
     *
     * Only the primary copy is listed: the mirror is a convenience for pulling, never a source of
     * truth, so a half-written mirror must not affect what gets shared or exported.
     */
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
                mirrorLocked(line)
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

    /**
     * Deletes both copies, then leaves a single line stating that it happened.
     *
     * The marker is the point: a journal that vanished on its own and a journal that the user
     * deleted must be distinguishable after the fact.
     */
    fun clear() {
        synchronized(lock) {
            runCatching { stream?.close() }
            stream = null
            files().forEach { runCatching { it.delete() } }
            // Rotation leftovers may be empty but still present.
            File(directory, "$LOG_FILE_NAME.${maxFiles - 1}").delete()
            mirrorDirectory?.let { dir ->
                runCatching { File(dir, LOG_FILE_NAME).delete() }
            }
            appendRaw("${timestamp()} [LOG] journal cleared by the user")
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

    /**
     * Mirrors [line] to shared storage, best effort.
     *
     * A missing mirror file means it was removed outside the application: the whole primary
     * journal — including [line], which was just flushed — is copied back, so the pull target is
     * never a truncated journal that starts in the middle of a run.
     */
    private fun mirrorLocked(line: String) {
        val dir = mirrorDirectory ?: return
        runCatching {
            val file = File(dir, LOG_FILE_NAME)
            if (!file.exists()) {
                dir.mkdirs()
                if (currentFile.exists()) currentFile.copyTo(file, overwrite = true)
                return@runCatching
            }
            file.appendText(line + "\n", Charsets.UTF_8)
        }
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

        // The mirror is a flat copy, so it is rebuilt from the fresh primary on the next line
        // rather than trying to keep a second rotation in step.
        mirrorDirectory?.let { dir -> runCatching { File(dir, LOG_FILE_NAME).delete() } }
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
