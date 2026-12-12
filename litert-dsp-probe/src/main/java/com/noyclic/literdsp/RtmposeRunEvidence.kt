package com.noyclic.literdsp

import java.security.MessageDigest
import java.util.Locale

/** Identity of the bytes actually presented to one interpreter, not only the imported filename. */
data class RtmposeRunIdentity(
    val modelSha256: String,
    val inputSha256: String,
    val tensorSha256: String,
    val warmupInvocations: Int
)

internal fun sha256Of(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }

internal fun requireRtmposeModelDigest(bytes: ByteArray, expectedSha256: String): String {
    val actual = sha256Of(bytes)
    require(actual == expectedSha256) {
        "Байты модели больше не совпадают с SHA-256 импорта. Выбери исходный .tflite заново."
    }
    return actual
}

internal fun syntheticProbeInput(count: Int): ByteArray =
    ByteArray(count) { ((it * 31 + 17) and 255).toByte() }

internal fun rtmposeRunIdentity(
    modelSha256: String,
    inputBytes: ByteArray,
    input: TensorSnapshot,
    outputs: List<TensorSnapshot>
): RtmposeRunIdentity {
    fun TensorSnapshot.signature() =
        "$index,$type,${shape.joinToString("x")},$bytes,${quantizationScale.toRawBits()},$quantizationZeroPoint"
    // Names may be decorated by a delegate; index and quantization define byte interpretation.
    val contract = "nchw-simcc-v1;in=${input.signature()};out=" +
        outputs.sortedBy { it.index }.joinToString(";") { it.signature() }
    return RtmposeRunIdentity(modelSha256, sha256Of(inputBytes),
        sha256Of(contract.toByteArray(Charsets.UTF_8)), warmupInvocations = 1)
}

internal fun rtmposeComparisonReport(
    sha256: String,
    cpu: ProbeModelResult?,
    dsp: ProbeModelResult?
): String = buildString {
    fun fmt(ms: Double) = String.format(Locale.ROOT, "%.3f", ms)
    val cpuComplete = cpu?.mode == ProbeMode.CPU_REFERENCE_CONTROL &&
        cpu.verdict == ProbeVerdict.PASS && cpu.latency != null
    val dspComplete = dsp?.mode == ProbeMode.STRICT_QNN_DSP &&
        dsp.verdict in listOf(ProbeVerdict.PASS, ProbeVerdict.INCOMPLETE) &&
        dsp.backendEvidence in listOf(BackendEvidence.INVOCATION_COMPLETED, BackendEvidence.PLACEMENT_VERIFIED) &&
        dsp.latency != null
    val placed = dspComplete && dsp?.verdict == ProbeVerdict.PASS &&
        dsp.backendEvidence == BackendEvidence.PLACEMENT_VERIFIED
    val cpuId = cpu?.rtmposeIdentity
    val dspId = dsp?.rtmposeIdentity
    val timingPair = when {
        !cpuComplete -> "CPU_NOT_COMPLETED"
        !dspComplete -> "DSP_NOT_COMPLETED"
        cpuId == null || dspId == null -> "WORKLOAD_UNVERIFIED"
        cpuId != dspId || cpuId.modelSha256 != sha256 -> "WORKLOAD_MISMATCH"
        cpu.latency?.sampleCount != dsp.latency?.sampleCount -> "SAMPLE_COUNT_MISMATCH"
        else -> "COMPLETE"
    }
    fun summary(key: String, result: ProbeModelResult?, complete: Boolean, actual: String) {
        appendLine("$key=${result?.verdict?.name ?: "NOT_COMPLETED"}")
        appendLine("${key}_evidence=${result?.backendEvidence?.name ?: "NONE"}")
        appendLine("${key}_invocation_completed=$complete")
        appendLine("${key}_actual_delegate=$actual")
        appendLine("${key}_model_sha256=${result?.rtmposeIdentity?.modelSha256 ?: "UNAVAILABLE"}")
        appendLine("${key}_input_sha256=${result?.rtmposeIdentity?.inputSha256 ?: "UNAVAILABLE"}")
        appendLine("${key}_tensor_sha256=${result?.rtmposeIdentity?.tensorSha256 ?: "UNAVAILABLE"}")
        appendLine("${key}_warmups=${result?.rtmposeIdentity?.warmupInvocations ?: "UNAVAILABLE"}")
        if (complete) result?.latency?.let {
            appendLine("${key}_samples=${it.sampleCount}")
            appendLine("${key}_median_ms=${fmt(it.medianMs)}")
            appendLine("${key}_p95_ms=${fmt(it.p95Ms)}")
        }
    }

    appendLine("comparison_schema=2")
    appendLine("model_sha256=$sha256")
    appendLine("input=DETERMINISTIC_TENSOR_ONLY")
    appendLine("scope=SYNTHETIC_TENSOR_ONLY; camera=false; accuracy=NOT_TESTED")
    appendLine("automatic_cpu_fallback=false")
    appendLine("timing_pair=$timingPair")
    appendLine("dsp_requested_delegate=QNN_DSP")
    summary("cpu", cpu, cpuComplete, if (cpuComplete) "NONE" else "UNAVAILABLE")
    summary("dsp", dsp, dspComplete, when {
        placed -> "QNN_DSP"
        dspComplete -> "UNVERIFIED"
        else -> "UNAVAILABLE"
    })
    appendLine("dsp_placement_verified=$placed")
    val cpuLatency = cpu?.latency
    val dspLatency = dsp?.latency
    if (timingPair == "COMPLETE" && placed && cpuLatency != null &&
        cpuLatency.medianMs > 0.0 && dspLatency.medianMs > 0.0
    ) {
        appendLine("speedup_cpu_over_dsp=${fmt(cpuLatency.medianMs / dspLatency.medianMs)}")
    } else {
        appendLine("speedup=NOT_REPORTED")
        if (timingPair == "COMPLETE" && !placed) {
            appendLine("speedup_reason=DSP_PLACEMENT_UNVERIFIED")
        }
    }
}.trimEnd()
