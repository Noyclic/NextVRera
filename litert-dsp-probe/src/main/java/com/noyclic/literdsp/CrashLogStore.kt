package com.noyclic.literdsp

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant

/**
 * Durable, app-private crash log. Java/Kotlin uncaught exceptions are recorded immediately.
 * Native fatal signals cannot be intercepted in-process; Android ApplicationExitInfo is recorded
 * after the next launch by [recordProcessExit].
 */
class CrashLogStore(context: Context) {
    private val app = context.applicationContext
    private val file = File(app.noBackupFilesDir, FILE_NAME)
    private val lock = Any()

    fun installUncaughtExceptionHandler(journal: ProbeJournal) {
        synchronized(INSTALL_LOCK) {
            if (installedPackages.contains(app.packageName)) return
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                runCatching { recordJavaCrash(thread.name, error, journal.snapshot()) }
                runCatching { journal.failure("UNCAUGHT_EXCEPTION", error) }
                previous?.uncaughtException(thread, error)
            }
            installedPackages.add(app.packageName)
        }
    }

    fun recordJavaCrash(threadName: String, error: Throwable, lastJournal: String) {
        val stack = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        append(buildString {
            appendLine("=== JAVA/KOTLIN UNCAUGHT CRASH ===")
            appendLine("time=${Instant.now()}")
            appendLine("thread=$threadName")
            appendLine("exception=${error.javaClass.name}")
            appendLine("message=${error.message.orEmpty()}")
            appendLine("--- stacktrace ---")
            appendLine(stack.take(MAX_STACK_CHARS))
            appendLine("--- last diagnostic journal ---")
            appendLine(lastJournal.takeLast(MAX_JOURNAL_CONTEXT_CHARS))
            appendLine("=== END CRASH ===")
        })
    }

    fun recordProcessExit(record: ProcessExitRecord) {
        append(buildString {
            appendLine("=== ANDROID PROCESS EXIT ===")
            record.toLines().forEach(::appendLine)
            appendLine("Native tombstone is raw protobuf; see native-tombstones/ in ZIP export.")
            appendLine("=== END PROCESS EXIT ===")
        })
    }

    fun snapshot(): String = synchronized(lock) {
        runCatching { if (file.isFile) file.readText() else null }.getOrNull()
            ?: "No crash records have been captured yet."
    }

    fun file(): File = file

    private fun append(value: String) = synchronized(lock) {
        val parent = file.parentFile ?: return@synchronized
        if (!parent.exists() && !parent.mkdirs()) return@synchronized
        runCatching {
            val existing = if (file.isFile) file.readText().takeLast(MAX_FILE_CHARS) else ""
            val combined = joinRecords(existing, value).takeLast(MAX_FILE_CHARS)
            val temp = File(parent, "$FILE_NAME.tmp")
            FileOutputStream(temp, false).use { output ->
                output.write(combined.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            if (!temp.renameTo(file)) {
                FileOutputStream(file, false).use { output ->
                    output.write(combined.toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
                temp.delete()
            }
        }
    }

    companion object {
        internal fun joinRecords(existing: String, value: String): String = when {
            existing.isEmpty() -> value
            existing.endsWith('\n') -> existing + value
            else -> "$existing\n$value"
        }

        const val FILE_NAME = "dsp-probe-crash-log.txt"
        private const val MAX_FILE_CHARS = 256 * 1024
        private const val MAX_STACK_CHARS = 64 * 1024
        private const val MAX_JOURNAL_CONTEXT_CHARS = 32 * 1024
        private val INSTALL_LOCK = Any()
        private val installedPackages = mutableSetOf<String>()
    }
}
