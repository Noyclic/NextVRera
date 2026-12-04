package com.noyclic.literthtpprobe
import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class ImportedTfliteModel(val file: File, val displayName: String, val byteSize: Long, val sha256: String)

/** Stores one user-selected model in this isolated APK's private no-backup directory. */
object ImportedTfliteModelStore {
    private const val DIRECTORY = "imported-model"
    private const val MODEL_NAME = "selected-model.tflite"
    private const val METADATA_NAME = "selected-model.meta"

    fun import(context: Context, uri: Uri, displayName: String?): ImportedTfliteModel {
        val directory = directory(context)
        check(directory.exists() || directory.mkdirs()) { "Could not create private imported-model storage." }
        val temporary = File(directory, "$MODEL_NAME.part")
        val destination = File(directory, MODEL_NAME)
        val metadataTemporary = File(directory, "$METADATA_NAME.part")
        val metadata = File(directory, METADATA_NAME)
        try {
            val info = context.contentResolver.openInputStream(uri)?.use { input ->
                TfliteModelFileValidator.copyAndInspect(input, temporary)
            } ?: throw IllegalStateException("Android could not open the selected model.")
            moveReplace(temporary, destination)
            val verified = TfliteModelFileValidator.inspect(destination)
            check(verified == info) { "Imported model changed during installation." }
            val safeName = sanitizeDisplayName(displayName)
            metadataTemporary.writeText(
                "${verified.sha256}\n${verified.byteSize}\n$safeName\n",
                Charsets.UTF_8
            )
            moveReplace(metadataTemporary, metadata)
            return ImportedTfliteModel(destination, safeName, verified.byteSize, verified.sha256)
        } finally {
            if (temporary.exists()) temporary.delete()
            if (metadataTemporary.exists()) metadataTemporary.delete()
        }
    }

    /** Re-checks the private file and its recorded digest before each run. */
    fun installed(context: Context): ImportedTfliteModel? {
        val directory = directory(context)
        val file = File(directory, MODEL_NAME)
        val metadata = File(directory, METADATA_NAME)
        if (!metadata.isFile || !file.isFile) return null
        return runCatching {
            val lines = metadata.readLines(Charsets.UTF_8)
            require(lines.size >= 3)
            val actual = TfliteModelFileValidator.inspect(file)
            require(actual.sha256.equals(lines[0], ignoreCase = true))
            require(actual.byteSize == lines[1].toLong())
            ImportedTfliteModel(file, sanitizeDisplayName(lines[2]), actual.byteSize, actual.sha256)
        }.getOrNull()
    }

    private fun directory(context: Context): File =
        File(context.applicationContext.noBackupFilesDir, DIRECTORY)

    private fun sanitizeDisplayName(value: String?): String {
        val cleaned = value.orEmpty().replace('\\', '/').substringAfterLast('/')
            .filterNot { it.isISOControl() }.trim().take(100)
        return cleaned.ifBlank { MODEL_NAME }
    }

    private fun moveReplace(source: File, destination: File) {
        try {
            Files.move(source.toPath(), destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
