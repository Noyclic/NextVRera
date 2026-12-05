package com.noyclic.literdsp

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ProcessExitRecord(
    val timestamp: Long,
    val processName: String,
    val reason: Int,
    val reasonLabel: String,
    val status: Int,
    val importance: Int,
    val pssKb: Long,
    val rssKb: Long,
    val description: String,
    val nativeTraceFile: String?,
    val traceBytes: Long,
    val traceTruncated: Boolean
) {
    fun toLines(): List<String> = listOf(
        "timestamp=${formatTimestamp(timestamp)}",
        "process=$processName",
        "reason=$reason ($reasonLabel)",
        "status=$status",
        "importance=$importance",
        "pssKb=$pssKb",
        "rssKb=$rssKb",
        "description=$description",
        "nativeTraceFile=${nativeTraceFile ?: "UNAVAILABLE"}",
        "nativeTraceBytes=$traceBytes",
        "nativeTraceTruncated=$traceTruncated"
    )

    companion object {
        private fun formatTimestamp(value: Long): String =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT).format(Date(value))
    }
}

/**
 * Imports Android's process-death metadata after the app has restarted. On Android 12+ the system
 * may expose a protobuf tombstone stream for native crashes; it may be absent or already rotated.
 * The raw bytes are saved without claiming to decode them into a human-readable stack.
 */
object ApplicationExitHistory {
    private const val PREFS = "qnn_exit_history"
    private const val KEY_LAST_IMPORTED = "last_imported_timestamp"
    private const val TRACE_DIRECTORY = "native-tombstones"

    fun collect(context: Context, journal: ProbeJournal): List<ProcessExitRecord> {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            journal.info("exit_history", "UNAVAILABLE_API_BELOW_30")
            return emptyList()
        }

        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (manager == null) {
            journal.info("exit_history", "UNAVAILABLE_ACTIVITY_MANAGER")
            return emptyList()
        }

        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lastImported = prefs.getLong(KEY_LAST_IMPORTED, 0L)
        val history = runCatching {
            manager.getHistoricalProcessExitReasons(app.packageName, 0, DiagnosticLimits.MAX_EXIT_RECORDS)
        }.onFailure {
            journal.failure("APPLICATION_EXIT_INFO_QUERY", it)
        }.getOrNull().orEmpty()

        val matching = history
            .filter { it.timestamp > lastImported && belongsToThisPackage(it.processName, app.packageName) }
            .sortedBy { it.timestamp }

        if (matching.isEmpty()) {
            journal.info("exit_history", "NO_NEW_RECORDS")
            return emptyList()
        }

        val results = matching.map { info ->
            val trace = if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                persistNativeTrace(app, info)
            } else {
                TraceResult(null, 0L, false)
            }
            ProcessExitRecord(
                timestamp = info.timestamp,
                processName = info.processName.orEmpty(),
                reason = info.reason,
                reasonLabel = reasonLabel(info.reason),
                status = info.status,
                importance = info.importance,
                pssKb = info.pss,
                rssKb = info.rss,
                description = sanitize(info.description.orEmpty()),
                nativeTraceFile = trace.path,
                traceBytes = trace.bytes,
                traceTruncated = trace.truncated
            )
        }

        results.forEachIndexed { index, record ->
            journal.stage("PREVIOUS_PROCESS_EXIT", "index=$index reason=${record.reasonLabel} status=${record.status}")
            record.toLines().forEachIndexed { lineIndex, line ->
                journal.info("exit.$index.$lineIndex", line)
            }
            if (record.nativeTraceFile == null && record.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                journal.info("exit.$index.trace", "TRACE_UNAVAILABLE_OR_NOT_RETAINED")
            }
        }

        val newest = matching.maxOfOrNull { it.timestamp } ?: lastImported
        prefs.edit().putLong(KEY_LAST_IMPORTED, newest).apply()
        journal.info("exit_history.imported", "${results.size} record(s); latestTimestamp=$newest")
        return results
    }

    private fun persistNativeTrace(context: Context, info: ApplicationExitInfo): TraceResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return TraceResult(null, 0L, false)
        }
        val stream = runCatching { info.traceInputStream }.getOrNull()
            ?: return TraceResult(null, 0L, false)
        val directory = File(context.noBackupFilesDir, TRACE_DIRECTORY)
        if (!directory.exists() && !directory.mkdirs()) {
            runCatching { stream.close() }
            return TraceResult(null, 0L, false)
        }
        val file = File(directory, "native-exit-${info.timestamp}.pb")
        val temp = File(directory, file.name + ".part")
        var count = 0L
        var truncated = false
        return try {
            stream.use { input ->
                FileOutputStream(temp, false).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (count < DiagnosticLimits.MAX_NATIVE_TRACE_BYTES) {
                        val allowed = minOf(buffer.size.toLong(), DiagnosticLimits.MAX_NATIVE_TRACE_BYTES - count).toInt()
                        val read = input.read(buffer, 0, allowed)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        count += read
                    }
                    truncated = input.read() >= 0
                    output.fd.sync()
                }
            }
            if (!temp.renameTo(file)) error("Could not atomically store native tombstone.")
            TraceResult(file.absolutePath, count, truncated)
        } catch (_: Exception) {
            temp.delete()
            TraceResult(null, count, truncated)
        }
    }

    private fun belongsToThisPackage(processName: String?, packageName: String): Boolean {
        val name = processName.orEmpty()
        return name == packageName || name.startsWith("$packageName:")
    }

    private fun reasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH_JAVA"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "UNRECOGNIZED_$reason"
    }

    private fun sanitize(value: String): String =
        value.replace(Regex("[\\r\\n\\t]"), " ").take(1_000)

    private data class TraceResult(val path: String?, val bytes: Long, val truncated: Boolean)
}
