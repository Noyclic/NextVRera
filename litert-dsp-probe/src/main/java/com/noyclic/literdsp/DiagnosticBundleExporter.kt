package com.noyclic.literdsp

import android.content.Context
import java.io.BufferedInputStream
import java.io.OutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports a bounded, user-requested support bundle. Native tombstones are preserved as raw .pb
 * files; they are not decoded or transformed. Previous diagnostic sessions are included so that
 * starting a new run does not erase the evidence from the crash which triggered the investigation.
 */
object DiagnosticBundleExporter {
    private const val MAX_TRACE_FILES = 12
    private const val MAX_ARCHIVED_REPORTS = 3
    private const val MAX_PROFILE_FILES = 4

    fun writeZip(
        context: Context,
        destination: OutputStream,
        journal: ProbeJournal
    ) {
        val app = context.applicationContext
        ZipOutputStream(destination.buffered()).use { zip ->
            writeText(zip, "report/dsp-probe-last-report.txt", journal.snapshot())
            writeText(zip, "report/dsp-probe-crash-log.txt", CrashLogStore(app).snapshot())
            val descriptor = DeviceDescriptorFactory.from(
                nativeLibraryDir = app.applicationInfo.nativeLibraryDir.orEmpty(),
                dataDirectory = app.applicationInfo.dataDir.orEmpty()
            )
            val inventory = NativeLibraryInventory.capture(app)
            writeText(
                zip,
                "report/environment.txt",
                ProbeResultFormatter.formatEnvironment(descriptor, inventory)
            )
            val profiles = QnnProfileArtifactStore.recentFiles(app, MAX_PROFILE_FILES)
            writeText(zip, "report/export-manifest.txt", buildString {
                appendLine("format=NextVRera DSP diagnostic bundle")
                appendLine("version=3")
                appendLine("containsRawNativeTombstones=true")
                appendLine("containsPreviousSessions=true")
                appendLine("containsQnnPerOpProfilerOutput=${profiles.isNotEmpty()}")
                appendLine("operatorPlacementIsNotVerifiedUnlessExplicitlyRecorded=true")
                appendLine("exportedAt=${java.time.Instant.now()}")
            })

            val archiveDirectory = File(app.noBackupFilesDir, ProbeJournal.ARCHIVE_DIRECTORY)
            val archivedReports = archiveDirectory.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".txt") && it.length() <= DiagnosticLimits.MAX_JOURNAL_BYTES }
                ?.sortedByDescending { it.lastModified() }
                ?.take(MAX_ARCHIVED_REPORTS)
                .orEmpty()
            archivedReports.forEach { report ->
                zip.putNextEntry(ZipEntry("report/previous-sessions/${report.name}"))
                BufferedInputStream(report.inputStream()).use { input -> input.copyTo(zip) }
                zip.closeEntry()
            }

            val traceDirectory = File(app.noBackupFilesDir, "native-tombstones")
            val traces = traceDirectory.listFiles()
                ?.filter { it.isFile && it.extension == "pb" && it.length() <= DiagnosticLimits.MAX_NATIVE_TRACE_BYTES }
                ?.sortedByDescending { it.lastModified() }
                ?.take(MAX_TRACE_FILES)
                .orEmpty()

            traces.forEach { file ->
                zip.putNextEntry(ZipEntry("native-tombstones/${file.name}"))
                BufferedInputStream(file.inputStream()).use { input -> input.copyTo(zip) }
                zip.closeEntry()
            }
            profiles.forEach { file ->
                zip.putNextEntry(ZipEntry("qnn-profiles/${file.name}"))
                BufferedInputStream(file.inputStream()).use { input -> input.copyTo(zip) }
                zip.closeEntry()
            }
            zip.finish()
        }
    }

    private fun writeText(zip: ZipOutputStream, path: String, value: String) {
        zip.putNextEntry(ZipEntry(path))
        zip.write(value.take(DiagnosticLimits.MAX_REPORT_TEXT_CHARS).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}
