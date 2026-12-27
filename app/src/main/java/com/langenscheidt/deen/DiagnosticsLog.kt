package com.langenscheidt.deen

import android.util.Log
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CancellationException

/**
 * The only crash reporting this app has. A sideloaded build has no logcat, so
 * an uncaught exception is written to private storage here and the next launch
 * points the user at it.
 *
 * Every write swallows IO errors: logging must never be what breaks the app,
 * and a full disk is exactly when it will be asked to.
 */
class DiagnosticsLog(private val dir: File, private val maxLogBytes: Long = 64 * 1024) {
    private val logFile = File(dir, "app.log")
    private val crashFile = File(dir, "last_crash.txt")

    @Synchronized
    fun log(message: String) {
        runCatching {
            dir.mkdirs()
            logFile.appendText("${Instant.now()} $message\n")
            if (logFile.length() > maxLogBytes) {
                val lines = logFile.readLines()
                logFile.writeText(lines.drop(lines.size / 2).joinToString("\n", postfix = "\n"))
            }
        }
    }

    @Synchronized
    fun recentLog(lines: Int = 100): String =
        runCatching { logFile.readLines().takeLast(lines).joinToString("\n") }.getOrDefault("")

    @Synchronized
    fun recordCrash(thread: Thread, error: Throwable) {
        runCatching {
            dir.mkdirs()
            crashFile.writeText("${Instant.now()} on thread ${thread.name}\n${error.stackTraceToString()}")
        }
        log("CRASH ${error.javaClass.name}: ${error.message}")
    }

    /** The last crash, until the user clears it. */
    @Synchronized
    fun lastCrash(): String? = runCatching { crashFile.readText() }.getOrNull()

    @Synchronized
    fun clearCrash() {
        crashFile.delete()
    }

    /** Records uncaught exceptions, then hands over to Android's own handler. */
    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            recordCrash(thread, error)
            previous?.uncaughtException(thread, error)
        }
    }
}

/** Runs [block], logging a failure instead of crashing. True when it worked. */
suspend fun DiagnosticsLog.guard(failure: String, block: suspend () -> Unit): Boolean = try {
    block()
    true
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    error(failure, e)
    false
}

/** Logs to logcat (for development) and to the on-device log (for everything else). */
fun DiagnosticsLog.error(message: String, error: Throwable) {
    Log.e("Dictionary", message, error)
    log("$message: ${error.stackTraceToString()}")
}
