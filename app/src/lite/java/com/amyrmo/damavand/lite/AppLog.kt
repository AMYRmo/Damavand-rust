package com.amyrmo.damavand.lite

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Log lines (3.1.0, PattNG log viewer): a 300-line in-memory ring
 * buffer with timestamps. The VPN service and the core feed it through
 * [addLine]; the Logs tab reads [lines] live.
 *
 * 1.0.33 (crash logging): every line is also appended to
 * filesDir/logs/app.log (rotated at 512 KB, one backup copy), so the
 * log survives a process death — the in-memory log used to vanish
 * with the very crash it described. [init] reloads the tail of the
 * file on start, so the Logs tab still shows what happened before
 * the last crash. All file I/O is best-effort and never throws.
 */
object AppLog {
    // 1.0.7 (U-13): was "Khazar" (a copy-paste) — logcat filters for
    // Damavand never caught these lines.
    private const val TAG = "Damavand"
    private const val MAX_LINES = 300

    // File persistence (1.0.33).
    private const val LOG_DIR_NAME = "logs"
    private const val LOG_FILE_NAME = "app.log"
    private const val LOG_FILE_BACKUP = "app.log.1"
    private const val MAX_FILE_BYTES = 512L * 1024L
    private const val RESTORE_LINES = 100

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    // 1.0.7 (U-13): SimpleDateFormat is not thread-safe, and addLine
    // is called from the service thread and the UI thread alike —
    // a shared formatter could corrupt a timestamp or throw.
    // DateTimeFormatter is immutable and thread-safe (API 26+).
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    // Guard for the file append + rotation: addLine is called from
    // the service thread, the poller, the UI thread, ... — and the
    // rotation (rename) must not interleave with an append.
    private val fileLock = Any()

    @Volatile
    private var logFile: File? = null

    /**
     * Point the file sink at filesDir/logs/app.log and restore the
     * tail of the previous session into the buffer. Call once from
     * Application.onCreate, before anything else logs. Safe to call
     * more than once; a failure leaves memory-only logging.
     */
    fun init(context: Context) {
        runCatching {
            val dir = File(context.filesDir, LOG_DIR_NAME).apply { mkdirs() }
            val file = File(dir, LOG_FILE_NAME)
            logFile = file
            if (file.exists()) {
                val tail = file.readLines().takeLast(RESTORE_LINES)
                if (tail.isNotEmpty()) _lines.value = tail
            }
        }
    }

    fun addLine(text: String) {
        val stamped = "${timeFormat.format(LocalTime.now())} $text"
        // 1.0.7 (U-13): update() is atomic — two threads appending
        // at once used to read the same list and drop each other's line.
        _lines.update { (it + stamped).takeLast(MAX_LINES) }
        appendToFile(stamped)
    }

    private fun appendToFile(stamped: String) {
        val file = logFile ?: return
        synchronized(fileLock) {
            runCatching {
                if (file.exists() && file.length() > MAX_FILE_BYTES) {
                    val backup = File(file.parentFile, LOG_FILE_BACKUP)
                    runCatching { backup.delete() }
                    runCatching { file.renameTo(backup) }
                }
                // Open-append-close per line: the lines written just
                // before a crash must already be on disk when the
                // process dies — a buffered writer would lose them.
                file.appendText(stamped + "\n")
            }
        }
    }

    fun clear() {
        _lines.value = emptyList()
        // The persisted log is cleared with the visible one, or the
        // next launch would restore the lines just cleared.
        synchronized(fileLock) {
            runCatching { logFile?.writeText("") }
        }
    }

    fun i(tag: String, msg: String) {
        Log.i(TAG, "$tag: $msg")
        addLine("$tag: $msg")
    }

    fun w(tag: String, msg: String) {
        Log.w(TAG, "$tag: $msg")
        addLine("$tag: $msg")
    }

    fun e(tag: String, msg: String, e: Throwable? = null) {
        Log.e(TAG, "$tag: $msg", e)
        // 1.0.35: the file-backed log is the only log Amir can share
        // from the phone — a bare message never showed WHY the core
        // failed to create (1.0.33: only the exception class name
        // survived, no cause chain). Write the full stack trace,
        // including every "Caused by", into the file line.
        val detail = if (e != null) "\n" + Log.getStackTraceString(e) else ""
        addLine("$tag: $msg$detail")
    }
}
