package com.noyclic.questphonexr.catalog

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Exports the same captured launch shown in the diagnostic dialog. */
internal data class LaunchDiagnosticArchive(
    val report: String,
    val traceJsonLines: String = ""
) {
    fun writeTo(output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            zip.writeText("launch-report.txt", report)
            if (traceJsonLines.isNotBlank()) {
                zip.writeText("openxr-trace.jsonl", traceJsonLines)
            }
        }
    }

    private fun ZipOutputStream.writeText(name: String, contents: String) {
        putNextEntry(ZipEntry(name))
        write(contents.toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}
