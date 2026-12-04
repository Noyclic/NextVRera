package com.noyclic.literthtpprobe
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

data class TfliteModelFileInfo(val byteSize: Long, val sha256: String)

/** Bounded TFLite FlatBuffer file validation; this does not certify delegate/operator support. */
object TfliteModelFileValidator {
    const val MIN_MODEL_BYTES = 8L
    const val MAX_MODEL_BYTES = 128L * 1024L * 1024L
    private val identifier = byteArrayOf('T'.code.toByte(), 'F'.code.toByte(), 'L'.code.toByte(), '3'.code.toByte())
    private const val COPY_BUFFER_BYTES = 64 * 1024

    fun inspect(file: File): TfliteModelFileInfo {
        require(file.isFile) { "Selected model is not a regular file." }
        val size = file.length()
        require(size <= MAX_MODEL_BYTES) { "Model exceeds the 128 MiB safety limit." }
        require(size >= MIN_MODEL_BYTES) { "Selected model file is too small or empty." }
        verifyIdentifier(file)
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return TfliteModelFileInfo(size, digest.digest().toHex())
    }

    /** Copies a user stream to a private temporary file and enforces the size cap while streaming. */
    fun copyAndInspect(input: InputStream, destination: File): TfliteModelFileInfo {
        val parent = destination.parentFile ?: throw IllegalArgumentException("Temporary model file has no parent directory.")
        require(parent.exists() || parent.mkdirs()) { "Could not create the private model directory." }
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        FileOutputStream(destination, false).use { output ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Model import was interrupted.")
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                count += read
                require(count <= MAX_MODEL_BYTES) { "Selected model exceeds the 128 MiB safety limit." }
                digest.update(buffer, 0, read)
                output.write(buffer, 0, read)
            }
            output.fd.sync()
        }
        require(count >= MIN_MODEL_BYTES) { "Selected file is too small or empty to be a TFLite model." }
        verifyIdentifier(destination)
        return TfliteModelFileInfo(count, digest.digest().toHex())
    }

    private fun verifyIdentifier(file: File) {
        val signature = ByteArray(identifier.size)
        RandomAccessFile(file, "r").use { input -> input.seek(4L); input.readFully(signature) }
        require(signature.contentEquals(identifier)) {
            "Selected file is not a TFLite FlatBuffer (missing TFL3 identifier)."
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
