package com.noyclic.literdsp

import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.time.Instant
import java.util.Locale

/**
 * App-private journal for process-crash diagnosis.
 *
 * Every breadcrumb is flushed before the caller crosses a JNI/native boundary. A native fatal
 * signal does not unwind through Kotlin, so the last fully flushed stage is the most reliable
 * breadcrumb available after restart.
 */
class ProbeJournal(context: Context) {
    private val appContext = context.applicationContext
    private val file = File(appContext.noBackupFilesDir, FILE_NAME)
    private val lock = Any()
    private var sequence = 0L

    fun begin() = synchronized(lock) {
        archivePreviousReportLocked()
        sequence = 0L
        writeLocked(buildString {
            appendLine("NextVRera Qualcomm DSP probe")
            appendLine("Format: $FORMAT_VERSION")
            appendLine("Started: ${Instant.now()}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Device code: ${Build.DEVICE} / ${Build.BOARD}")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Backend requested by strict mode: QNN DSP_BACKEND")
            appendLine("NNAPI: disabled")
            appendLine("XNNPACK: disabled")
            appendLine("CPU reference mode: separate explicit action; never auto-selected")
            appendLine("Operator placement: NOT_VERIFIED")
            appendLine()
        })
        appendLocked("SESSION_BEGIN")
    }

    fun stage(name: String, detail: String = "") = synchronized(lock) {
        appendLocked("STAGE ${safe(name)} ${safe(detail)}")
    }

    fun info(name: String, value: String) = synchronized(lock) {
        appendLocked("INFO ${safe(name)}=${safe(value)}")
    }

    fun event(event: ProbeEvent) = synchronized(lock) {
        val elapsedMs = event.elapsedRealtimeNanos / 1_000_000.0
        appendLocked(
            "EVENT seq=${event.sequence} wall=${event.timestamp} elapsedMs=" +
                String.format(Locale.ROOT, "%.3f", elapsedMs) +
                " mode=${event.mode.name} stage=${event.stage.name} detail=${safe(event.message)}"
        )
    }

    fun failure(stage: String, error: Throwable) = synchronized(lock) {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        appendLocked("FAILURE stage=${safe(stage)} type=${safe(error.javaClass.name)} message=${safe(error.message.orEmpty())}")
        trace.lineSequence().forEach { appendLocked("STACK $it") }
    }

    fun appendBlock(label: String, content: String) = synchronized(lock) {
        appendLocked("BLOCK_BEGIN ${safe(label)}")
        content.lineSequence().forEach { line ->
            appendLocked("BLOCK ${safe(line)}")
        }
        appendLocked("BLOCK_END ${safe(label)}")
    }

    fun nativeDirectory(path: String) = synchronized(lock) {
        val dir = File(path)
        appendLocked("NATIVE_LIBRARY_DIR=${dir.absolutePath} exists=${dir.isDirectory} readable=${dir.canRead()}")
        val entries = dir.listFiles()?.sortedBy { it.name }
        if (entries == null) {
            appendLocked("NATIVE_LIBRARY_DIR_LISTING=UNAVAILABLE")
        } else {
            entries.take(DiagnosticLimits.MAX_LIBRARY_ENTRIES).forEach { entry ->
                val elf = if (entry.isFile) ElfHeaderInspector.inspect(entry).asLine() else "directory"
                appendLocked("NATIVE_ENTRY name=${safe(entry.name)} bytes=${entry.length()} format=${safe(elf)}")
            }
            if (entries.size > DiagnosticLimits.MAX_LIBRARY_ENTRIES) {
                appendLocked("NATIVE_ENTRY_LIST_TRUNCATED total=${entries.size}")
            }
        }
        val candidates = entries.orEmpty().filter {
            it.name.contains("Qnn", ignoreCase = true) ||
                it.name.contains("Skel", ignoreCase = true) ||
                it.name.contains("Htp", ignoreCase = true) ||
                it.name.contains("cdsprpc", ignoreCase = true)
        }
        appendLocked("QNN_RELATED_NATIVE_FILES=${candidates.joinToString { it.name }.ifEmpty { "NONE" }}")
        appendLocked("NOTE QNN_RELATED_NATIVE_FILES=NONE is not proof that no DSP skeleton is available outside this directory or inside an APK.")
    }

    fun snapshot(): String = synchronized(lock) {
        runCatching { if (file.isFile) file.readText() else null }.getOrNull()
            ?: "No diagnostic report has been written yet."
    }

    fun reportFile(): File = file

    private fun appendLocked(value: String) {
        val line = value.take(DiagnosticLimits.MAX_JOURNAL_LINE_CHARS)
        val encoded = (line + "\n").toByteArray(Charsets.UTF_8)
        val parent = file.parentFile ?: return
        if (!parent.exists() && !parent.mkdirs()) return

        runCatching {
            if (file.exists() && file.length() + encoded.size > DiagnosticLimits.MAX_JOURNAL_BYTES) {
                trimLocked()
            }
            FileOutputStream(file, true).use { output ->
                output.write(encoded)
                output.fd.sync()
            }
            sequence += 1
        }
    }

    private fun trimLocked() {
        val source = file
        if (!source.isFile || source.length() <= DiagnosticLimits.MAX_JOURNAL_BYTES) return
        val keepBytes = (DiagnosticLimits.MAX_JOURNAL_BYTES * 3 / 4).toInt()
        val buffer = ByteArray(keepBytes)
        val read = RandomAccessFile(source, "r").use { input ->
            val start = (input.length() - keepBytes).coerceAtLeast(0L)
            input.seek(start)
            input.read(buffer)
        }
        if (read <= 0) return
        val retained = buffer.copyOf(read).toString(Charsets.UTF_8)
        val firstLineEnd = retained.indexOf('\n')
        val aligned = if (firstLineEnd >= 0) retained.substring(firstLineEnd + 1) else retained
        val temp = File(source.parentFile, "$FILE_NAME.trim.tmp")
        FileOutputStream(temp, false).use { output ->
            output.write("[JOURNAL_TRIMMED older events omitted to stay within safety limit]\n".toByteArray())
            output.write(aligned.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        if (temp.renameTo(source)) return
        runCatching {
            FileOutputStream(source, false).use { output ->
                temp.inputStream().use { it.copyTo(output) }
                output.fd.sync()
            }
            temp.delete()
        }
    }

    private fun writeLocked(value: String) {
        val parent = file.parentFile ?: return
        if (!parent.exists() && !parent.mkdirs()) return
        val temp = File(parent, "$FILE_NAME.tmp")
        runCatching {
            FileOutputStream(temp, false).use { output ->
                output.write(value.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            if (!temp.renameTo(file)) {
                FileOutputStream(file, false).use { output ->
                    output.write(value.toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
                temp.delete()
            }
        }
    }

    private fun archivePreviousReportLocked() {
        if (!file.isFile || file.length() == 0L) return
        val timestamp = System.currentTimeMillis()
        val archiveDirectory = File(appContext.noBackupFilesDir, ARCHIVE_DIRECTORY)
        if (!archiveDirectory.exists() && !archiveDirectory.mkdirs()) return
        val archive = File(archiveDirectory, "dsp-report-$timestamp.txt")
        runCatching { file.copyTo(archive, overwrite = true) }
        archiveDirectory.listFiles()
            ?.filter { it.isFile && it.name.startsWith("dsp-report-") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_ARCHIVES)
            ?.forEach { runCatching { it.delete() } }
    }

    private fun safe(value: String): String =
        value.replace(Regex("[\\r\\n\\t]"), " ").take(2_000)

    companion object {
        const val FILE_NAME = "dsp-probe-last-report.txt"
        const val FORMAT_VERSION = 2
        const val ARCHIVE_DIRECTORY = "dsp-probe-archives"
        private const val MAX_ARCHIVES = 3
    }
}
