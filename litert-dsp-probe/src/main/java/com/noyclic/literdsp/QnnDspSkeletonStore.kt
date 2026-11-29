package com.noyclic.literdsp

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Extracts Hexagon DSP skeleton ELF images from the packaged APK into app-private storage.
 *
 * This deliberately mirrors the previously working Qualcomm DSP integration. Android's
 * nativeLibraryDir contains ARM64 host libraries; it is not used as the DSP skeleton directory.
 */
internal object QnnDspSkeletonStore {
    const val REQUIRED_V66_SKELETON = "libQnnDspV66Skel.so"
    private const val DIRECTORY_NAME = "qnn-dsp-skeletons"
    private val skeletonEntry = Regex("lib/arm64-v8a/(libQnn[A-Za-z0-9]*Skel\\.so)")

    fun prepare(context: Context): String {
        val app = context.applicationContext
        val directory = File(app.noBackupFilesDir, DIRECTORY_NAME)
        check(directory.exists() || directory.mkdirs()) {
            "Cannot create QNN DSP skeleton directory: ${directory.absolutePath}"
        }

        val apkFiles = linkedSetOf(app.applicationInfo.sourceDir)
        app.applicationInfo.splitSourceDirs?.forEach(apkFiles::add)
        var extractedCount = 0

        for (apkPath in apkFiles) {
            ZipFile(apkPath).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val match = skeletonEntry.matchEntire(entry.name) ?: continue
                    if (entry.isDirectory) continue

                    val name = match.groupValues[1]
                    val target = File(directory, name)
                    val temporary = File(directory, "$name.part")

                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(temporary, false).use { output ->
                            input.copyTo(output)
                            output.fd.sync()
                        }
                    }

                    val summary = ElfHeaderInspector.inspect(temporary)
                    check(isCompatibleSkeleton(summary)) {
                        "$name is not a little-endian ELF32 Hexagon image: ${summary.asLine()}"
                    }

                    try {
                        Files.move(
                            temporary.toPath(),
                            target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE
                        )
                    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                        Files.move(
                            temporary.toPath(),
                            target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING
                        )
                    }
                    check(target.setReadable(true, true)) {
                        "Could not make DSP skeleton readable: ${target.name}"
                    }
                    extractedCount++
                }
            }
        }

        val required = File(directory, REQUIRED_V66_SKELETON)
        val requiredSummary = ElfHeaderInspector.inspect(required)
        check(required.isFile && isCompatibleSkeleton(requiredSummary)) {
            "APK does not contain a valid $REQUIRED_V66_SKELETON under lib/arm64-v8a/. " +
                "Extracted=$extractedCount; directory=${directory.absolutePath}; " +
                requiredSummary.asLine()
        }
        return directory.absolutePath
    }

    internal fun isCompatibleSkeleton(summary: ElfHeaderSummary): Boolean =
        summary.isElf &&
            summary.elfClass == ElfClass.ELF32 &&
            summary.byteOrder == java.nio.ByteOrder.LITTLE_ENDIAN &&
            summary.machine == ElfMachine.HEXAGON &&
            summary.machineId == 164
}
