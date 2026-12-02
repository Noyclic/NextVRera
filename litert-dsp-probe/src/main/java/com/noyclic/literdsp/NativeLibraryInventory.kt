package com.noyclic.literdsp

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import java.io.File
import java.util.Locale

data class NativeLibraryRecord(
    val name: String,
    val absolutePath: String,
    val length: Long,
    val readable: Boolean,
    val elf: ElfHeaderSummary
) {
    fun toLine(): String = buildString {
        append(name)
        append(" bytes=").append(length)
        append(" readable=").append(readable)
        append(" path=").append(absolutePath)
        append(" format=").append(elf.asLine())
    }
}

data class NativeLibraryInventoryReport(
    val nativeLibraryDir: String,
    val sourceApk: String,
    val primaryAbi: String,
    val records: List<NativeLibraryRecord>,
    val directoryExists: Boolean,
    val truncated: Boolean,
    val warnings: List<String>
) {
    fun toLines(): List<String> = buildList {
        add("NATIVE_LIBRARY_INVENTORY")
        add("nativeLibraryDir=$nativeLibraryDir exists=$directoryExists")
        add("sourceApk=$sourceApk")
        add("primaryAbi=$primaryAbi")
        add("records=${records.size} truncated=$truncated")
        warnings.forEach { add("WARNING $it") }
        records.forEach { add("LIB ${it.toLine()}") }
        add("IMPORTANT: ELF class/machine describes file format only; it does not prove QNN compatibility or DSP operator placement.")
    }
}

/**
 * Captures files actually visible in nativeLibraryDir and the app APK. It does not recursively
 * inspect arbitrary system folders or claim that a host ARM library is a Hexagon skeleton.
 */
object NativeLibraryInventory {
    private val interesting = listOf("qnn", "skel", "htp", "cdsprpc", "tensorflow", "litert")

    fun capture(context: Context, maxEntries: Int = DiagnosticLimits.MAX_LIBRARY_ENTRIES): NativeLibraryInventoryReport {
        require(maxEntries in 1..DiagnosticLimits.MAX_LIBRARY_ENTRIES)
        val app = context.applicationContext
        val appInfo = app.applicationInfo
        val nativeDirPath = appInfo.nativeLibraryDir.orEmpty()
        val nativeDir = File(nativeDirPath)
        val candidates = nativeDir.listFiles()
            ?.filter { it.isFile && isInteresting(it.name) }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
            .orEmpty()
        val truncated = candidates.size > maxEntries
        val records = candidates.take(maxEntries).map { file ->
            NativeLibraryRecord(
                name = file.name,
                absolutePath = file.absolutePath,
                length = file.length(),
                readable = file.canRead(),
                elf = ElfHeaderInspector.inspect(file)
            )
        }
        val warnings = buildList {
            if (!nativeDir.isDirectory) add("nativeLibraryDir is not a readable directory.")
            if (records.isEmpty()) add("No matching QNN/TFLite native file was found in nativeLibraryDir.")
            if (truncated) add("Native library list was truncated at $maxEntries entries.")
            if (appInfo.flags and ApplicationInfo.FLAG_EXTRACT_NATIVE_LIBS == 0) {
                add("FLAG_EXTRACT_NATIVE_LIBS is clear; libraries may be loaded directly from the APK.")
            }
            if (Build.SUPPORTED_ABIS.none { it.contains("arm64") }) {
                add("This device does not advertise arm64 in SUPPORTED_ABIS.")
            }
        }
        return NativeLibraryInventoryReport(
            nativeLibraryDir = nativeDirPath,
            sourceApk = appInfo.sourceDir.orEmpty(),
            primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            records = records,
            directoryExists = nativeDir.isDirectory,
            truncated = truncated,
            warnings = warnings
        )
    }

    private fun isInteresting(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".so") && interesting.any(lower::contains)
    }
}
