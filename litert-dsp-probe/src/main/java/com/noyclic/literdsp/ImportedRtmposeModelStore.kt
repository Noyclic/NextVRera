package com.noyclic.literdsp

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal data class ImportedRtmposeModel(val file: File, val sha256: String)

/**
 * Private, size-bounded staging. The selected digest is replaced only after the new
 * content is durable; cancelling or failing an import leaves the prior selection intact.
 */
internal class ImportedRtmposeModelStore(
    private val directory: File,
    private val maxBytes: Long = DiagnosticLimits.MAX_MODEL_BYTES
) {
    private val selection = File(directory, "selected-sha256")
    private val digestPattern = Regex("[0-9a-f]{64}")

    init {
        require(maxBytes in HEADER_BYTES.toLong()..DiagnosticLimits.MAX_MODEL_BYTES)
    }

    fun importModel(input: InputStream): ImportedRtmposeModel {
        check(directory.isDirectory || directory.mkdirs()) { "Could not create private model directory." }
        val modelTemp = File.createTempFile("rtmpose-model-", ".part", directory)
        val pointerTemp = File.createTempFile("rtmpose-select-", ".part", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            val header = ByteArray(HEADER_BYTES)
            val chunk = ByteArray(COPY_BUFFER_BYTES)
            FileOutputStream(modelTemp).use { output ->
                while (true) {
                    check(!Thread.currentThread().isInterrupted) { "RTMPose import interrupted." }
                    val read = input.read(chunk)
                    if (read < 0) break
                    check(read > 0) { "Could not read the selected model." }
                    require(read <= maxBytes - count) { "RTMPose file exceeds the model size limit." }
                    if (count < HEADER_BYTES) {
                        chunk.copyInto(header, count.toInt(), 0, minOf(read, HEADER_BYTES - count.toInt()))
                    }
                    output.write(chunk, 0, read)
                    digest.update(chunk, 0, read)
                    count += read
                }
                check(count == modelTemp.length()) { "RTMPose model was not fully staged." }
                requireTfliteHeader(header, count)
                output.fd.sync()
            }
            val sha256 = digest.digest().toLowerHex()
            val destination = modelFile(sha256)
            move(modelTemp, destination)
            FileOutputStream(pointerTemp).use {
                it.write(sha256.toByteArray(Charsets.US_ASCII))
                it.fd.sync()
            }
            move(pointerTemp, selection)
            directory.listFiles().orEmpty().filter {
                it.name != destination.name && it.name.endsWith(".tflite") &&
                    digestPattern.matches(it.nameWithoutExtension)
            }.forEach { it.delete() }
            return ImportedRtmposeModel(destination, sha256)
        } finally {
            modelTemp.delete()
            pointerTemp.delete()
        }
    }

    fun verifiedSelection(): ImportedRtmposeModel? {
        if (!selection.isFile) return null
        require(selection.length() == 64L) { "Invalid RTMPose model selection." }
        val expected = selection.readText(Charsets.US_ASCII)
        require(digestPattern.matches(expected)) { "Invalid RTMPose model digest." }
        val file = modelFile(expected)
        require(file.isFile && file.length() in HEADER_BYTES.toLong()..maxBytes) {
            "Imported RTMPose model is missing or has an invalid size."
        }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val chunk = ByteArray(COPY_BUFFER_BYTES)
            var count = 0L
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                require(n > 0 && n <= maxBytes - count) { "Model exceeded the size limit during verification." }
                digest.update(chunk, 0, n)
                count += n
            }
        }
        require(digest.digest().toLowerHex() == expected) { "Imported RTMPose SHA-256 mismatch; re-import the file." }
        return ImportedRtmposeModel(file, expected)
    }

    fun hasSelection(): Boolean = selection.isFile

    /** Remove the private selection, not the user's source document or bundled models. */
    fun clearSelection() {
        Files.deleteIfExists(selection.toPath())
        directory.listFiles().orEmpty().filter {
            it.isFile && it.name.endsWith(".tflite") && digestPattern.matches(it.nameWithoutExtension)
        }.forEach { Files.deleteIfExists(it.toPath()) }
    }

    private fun modelFile(sha256: String) = File(directory, "$sha256.tflite")
    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun requireTfliteHeader(header: ByteArray, length: Long) {
        require(length >= HEADER_BYTES && header.copyOfRange(4, 8).contentEquals(TFLITE_MAGIC)) {
            "The selected file is not a TFLite FlatBuffer (TFL3)."
        }
        val offset = (0..3).sumOf { (header[it].toLong() and 255L) shl (8 * it) }
        require(offset >= HEADER_BYTES && offset <= length - 4L && offset % 4L == 0L) {
            "TFLite FlatBuffer root offset is invalid."
        }
    }

    private fun ByteArray.toLowerHex() = joinToString("") { "%02x".format(it.toInt() and 255) }

    private companion object {
        const val HEADER_BYTES = 8
        const val COPY_BUFFER_BYTES = 64 * 1024
        val TFLITE_MAGIC = byteArrayOf(84, 70, 76, 51)
    }
}

/** Metadata contract, not proof of graph identity, accuracy, DSP coverage or real-time tracking. */
internal object RtmposeDspModelContract {
    fun validate(inputs: List<TensorSnapshot>, outputs: List<TensorSnapshot>) {
        require(inputs.size == 1 && inputs.single().shape == listOf(1, 3, 256, 256) &&
            inputs.single().bytes == 3 * 256 * 256) {
            "RTMPose-M Hand expects one [1,3,256,256] 8-bit NCHW input."
        }
        require(outputs.size == 2 && outputs.all {
            it.shape == listOf(1, 21, 512) && it.bytes == 21 * 512
        }) { "RTMPose-M Hand expects two [1,21,512] 8-bit SimCC outputs." }
        val io = QnnDspTensorCompatibility(inputs, outputs)
        require(io.isCompatible) { "Invalid RTMPose INT8/UINT8 quantization. ${io.summary()}" }
    }
}


internal fun rtmposeComparisonReport(
    sha256: String,
    cpu: ProbeModelResult?,
    dsp: ProbeModelResult?
): String = buildString {
    fun fmt(ms: Double) = String.format(java.util.Locale.ROOT, "%.3f", ms)
    fun summary(key: String, result: ProbeModelResult?) {
        appendLine("$key=${result?.verdict?.name ?: "NOT_COMPLETED"}")
        appendLine("${key}_evidence=${result?.backendEvidence?.name ?: "NONE"}")
        result?.latency?.let {
            appendLine("${key}_samples=${it.sampleCount}")
            appendLine("${key}_median_ms=${fmt(it.medianMs)}")
            appendLine("${key}_p95_ms=${fmt(it.p95Ms)}")
        }
    }

    appendLine("model_sha256=$sha256")
    appendLine("input=IDENTICAL_DETERMINISTIC_TENSOR")
    appendLine("scope=SYNTHETIC_TENSOR_ONLY; camera=false; accuracy=NOT_TESTED")
    appendLine("automatic_cpu_fallback=false")
    summary("cpu", cpu)
    summary("dsp", dsp)
    val placed = dsp?.mode == ProbeMode.STRICT_QNN_DSP &&
        dsp.verdict == ProbeVerdict.PASS && dsp.backendEvidence == BackendEvidence.PLACEMENT_VERIFIED
    appendLine("dsp_placement_verified=$placed")
    val cpuLatency = cpu?.latency
    val dspLatency = dsp?.latency
    if (placed && cpu?.mode == ProbeMode.CPU_REFERENCE_CONTROL && cpu.verdict == ProbeVerdict.PASS &&
        cpuLatency != null && dspLatency != null && cpuLatency.sampleCount == dspLatency.sampleCount &&
        dspLatency.medianMs > 0.0
    ) {
        appendLine("speedup_cpu_over_dsp=${fmt(cpuLatency.medianMs / dspLatency.medianMs)}")
    } else {
        appendLine("speedup=NOT_REPORTED")
    }
}
