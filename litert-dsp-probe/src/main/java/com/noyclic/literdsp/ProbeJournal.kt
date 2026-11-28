package com.noyclic.literdsp

import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant

/** App-private, synchronously flushed breadcrumbs for native DSP diagnostics. */
class ProbeJournal(context: Context) {
    private val file = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
    private val lock = Any()

    fun begin() = synchronized(lock) {
        writeLocked(buildString {
            appendLine("NextVRera Qualcomm DSP probe")
            appendLine("Started: ${Instant.now()}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Backend requested: QNN DSP_BACKEND")
            appendLine("NNAPI: disabled")
            appendLine("XNNPACK: disabled")
            appendLine("Operator placement: NOT_VERIFIED")
            appendLine()
        })
    }

    fun stage(name: String, detail: String = "") = synchronized(lock) {
        appendLocked("[${Instant.now()}] STAGE ${safe(name)} ${safe(detail)}")
    }

    fun info(name: String, value: String) = synchronized(lock) {
        appendLocked("[${Instant.now()}] INFO ${safe(name)}=${safe(value)}")
    }

    fun failure(stage: String, error: Throwable) = synchronized(lock) {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        appendLocked("[${Instant.now()}] FAILURE stage=${safe(stage)}")
        appendLocked(trace)
    }

    fun nativeDirectory(path: String) = synchronized(lock) {
        val dir = File(path)
        appendLocked("[${Instant.now()}] NATIVE_LIBRARY_DIR=${dir.absolutePath} exists=${dir.isDirectory}")
        val entries = dir.listFiles()?.sortedBy { it.name }
        if (entries == null) appendLocked("NATIVE_LIBRARY_DIR_LISTING=UNAVAILABLE")
        else entries.forEach { appendLocked("NATIVE_FILE ${it.name} bytes=${it.length()}") }
        val candidates = entries.orEmpty().filter {
            it.name.contains("Qnn", ignoreCase = true) ||
                it.name.contains("Skel", ignoreCase = true) ||
                it.name.contains("Htp", ignoreCase = true) ||
                it.name.contains("cdsprpc", ignoreCase = true)
        }
        appendLocked("QNN_RELATED_NATIVE_FILES=${candidates.joinToString { it.name }.ifEmpty { "NONE" }}")
    }

    fun snapshot(): String = synchronized(lock) {
        runCatching { if (file.isFile) file.readText() else null }.getOrNull()
            ?: "No diagnostic report has been written yet."
    }

    private fun appendLocked(line: String) {
        val parent = file.parentFile ?: return
        if (!parent.exists() && !parent.mkdirs()) return
        runCatching {
            FileOutputStream(file, true).use { output ->
                output.write((line + "\n").toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
        }
    }

    private fun writeLocked(value: String) {
        val parent = file.parentFile ?: return
        if (!parent.exists() && !parent.mkdirs()) return
        val temp = File(parent, "${file.name}.tmp")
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

    private fun safe(value: String) = value.replace(Regex("[\\r\\n\\t]"), " ").take(1000)

    companion object {
        const val FILE_NAME = "dsp-probe-last-report.txt"
    }
}
