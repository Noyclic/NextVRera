package com.noyclic.literthtpprobe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

class TfliteModelFileValidatorTest {
    @Test fun acceptsValidTfliteIdentifierAndComputesSha256() {
        val file = validModel()
        try {
            val info = TfliteModelFileValidator.inspect(file)
            assertEquals(file.length(), info.byteSize)
            assertEquals(expectedSha256(file.readBytes()), info.sha256)
        } finally { file.delete() }
    }
    @Test fun rejectsWrongFlatbufferIdentifier() {
        val file = File.createTempFile("bad-model", ".tflite")
        try {
            file.writeBytes(ByteArray(32))
            val error = runCatching { TfliteModelFileValidator.inspect(file) }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("TFL3"))
        } finally { file.delete() }
    }
    @Test fun rejectsFilesAboveConfiguredSizeLimitBeforeReading() {
        val file = File.createTempFile("oversized-model", ".tflite")
        try {
            RandomAccessFile(file, "rw").use { it.setLength(TfliteModelFileValidator.MAX_MODEL_BYTES + 1L) }
            val error = runCatching { TfliteModelFileValidator.inspect(file) }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("safety limit"))
        } finally { file.delete() }
    }
    @Test fun streamingCopyVerifiesHeaderAndReturnsDigest() {
        val bytes = validBytes()
        val destination = File.createTempFile("copied-model", ".part")
        try {
            val info = TfliteModelFileValidator.copyAndInspect(ByteArrayInputStream(bytes), destination)
            assertEquals(bytes.size.toLong(), info.byteSize)
            assertEquals(expectedSha256(bytes), info.sha256)
            assertEquals(bytes.toList(), destination.readBytes().toList())
        } finally { destination.delete() }
    }
    @Test fun streamingCopyRejectsNonTflite() {
        val destination = File.createTempFile("invalid-model", ".part")
        try {
            val error = runCatching {
                TfliteModelFileValidator.copyAndInspect(ByteArrayInputStream(ByteArray(24)), destination)
            }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("TFL3"))
        } finally { destination.delete() }
    }
    private fun validModel(): File = File.createTempFile("valid-model", ".tflite").also { it.writeBytes(validBytes()) }
    private fun validBytes(): ByteArray = ByteArray(64).also {
        it[4] = 'T'.code.toByte(); it[5] = 'F'.code.toByte()
        it[6] = 'L'.code.toByte(); it[7] = '3'.code.toByte()
    }
    private fun expectedSha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
