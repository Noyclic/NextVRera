package com.noyclic.questphonexr.catalog

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class LaunchDiagnosticArchiveTest {
    @Test
    fun storesTheWholeUnicodeReportAndTraceWithoutTruncation() {
        val trace = (1..192).joinToString("\n") { """{"sequence":$it,"details":"BoredSaber · кадр"}""" }
        val report = "Диагностика запуска\n[ENDXR LOW-LEVEL TRACE]\n$trace\nКонец отчёта\n"

        assertEquals(
            mapOf("launch-report.txt" to report, "openxr-trace.jsonl" to trace),
            readEntries(LaunchDiagnosticArchive(report, trace))
        )
    }

    @Test
    fun includesTheReportEvenIfDetailedTraceWasNotCaptured() {
        assertEquals(
            mapOf("launch-report.txt" to "Status: NOT ENABLED (separate opt-in)\n"),
            readEntries(LaunchDiagnosticArchive("Status: NOT ENABLED (separate opt-in)\n"))
        )
    }

    private fun readEntries(archive: LaunchDiagnosticArchive): Map<String, String> {
        val bytes = ByteArrayOutputStream()
        archive.writeTo(bytes)
        return buildMap {
            ZipInputStream(ByteArrayInputStream(bytes.toByteArray())).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes().toString(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }
    }
}
