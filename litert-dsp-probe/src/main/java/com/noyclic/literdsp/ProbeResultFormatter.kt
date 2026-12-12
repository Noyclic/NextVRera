package com.noyclic.literdsp

import java.time.Instant
import java.util.Locale

object ProbeResultFormatter {
    fun format(result: ProbeModelResult, warmupMs: Double? = null): String = buildString {
        appendLine("MODEL_RESULT")
        appendLine("model=${safe(result.modelName)}")
        appendLine("mode=${result.mode.name}")
        appendLine("verdict=${result.verdict.name}")
        appendLine("detail=${safe(result.detail)}")
        appendLine("backendEvidence=${result.backendEvidence.name}")
        appendLine("operatorPlacement=${if (result.backendEvidence == BackendEvidence.PLACEMENT_VERIFIED) "VERIFIED" else "NOT_VERIFIED"}")
        result.rtmposeIdentity?.let {
            appendLine("loadedModelSha256=${it.modelSha256}")
            appendLine("syntheticInputSha256=${it.inputSha256}")
            appendLine("tensorContractSha256=${it.tensorSha256}")
            appendLine("warmupInvocations=${it.warmupInvocations}")
        }
        appendLine("recordedAt=${Instant.now()}")
        warmupMs?.let { appendLine("warmupMs=${formatNumber(it)}") }
        result.input?.let { appendLine("input=${safe(it.compact())}") } ?: appendLine("input=UNAVAILABLE")
        result.outputs.forEach { appendLine("output=${safe(it.compact())}") }
        result.latency?.toLines()?.forEach { appendLine("latency.$it") }
    }.trimEnd()

    fun formatEnvironment(device: DeviceDescriptor, inventory: NativeLibraryInventoryReport): String =
        buildString {
            appendLine("DEVICE_ENVIRONMENT")
            device.toLines().forEach(::appendLine)
            appendLine()
            inventory.toLines().forEach(::appendLine)
        }.trimEnd()

    private fun formatNumber(value: Double): String = "%.3f".format(Locale.ROOT, value)

    private fun safe(value: String): String =
        value.replace(Regex("[\\r\\n\\t]"), " ").take(2_000)
}
