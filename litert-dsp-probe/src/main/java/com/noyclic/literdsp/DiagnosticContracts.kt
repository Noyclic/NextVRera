package com.noyclic.literdsp

import android.os.Build
import java.time.Instant
import java.util.UUID

/**
 * Shared diagnostic vocabulary. These values are deliberately explicit so that a report cannot
 * accidentally turn a requested backend into a verified backend.
 */
enum class ProbeMode(val displayName: String) {
    STRICT_QNN_DSP("Strict Qualcomm QNN DSP"),
    CPU_REFERENCE_CONTROL("CPU reference control (not a fallback)")
}

enum class ProbeVerdict {
    PASS,
    FAIL,
    CRASHED_NATIVE,
    INCOMPLETE,
    NOT_RUN
}

enum class BackendEvidence {
    REQUESTED,
    DELEGATE_CREATED,
    INVOCATION_COMPLETED,
    PLACEMENT_VERIFIED,
    NOT_VERIFIED
}

enum class ProbeStage(val displayName: String) {
    IDLE("Idle"),
    SESSION_STARTED("Session started"),
    PREFLIGHT("Model preflight"),
    MODEL_VERIFIED("Model verified"),
    ENVIRONMENT_CAPTURED("Environment captured"),
    MODEL_TENSOR_PREFLIGHT("Model tensor compatibility preflight"),
    MODEL_TENSOR_PREFLIGHT_COMPLETE("Model tensor compatibility captured"),
    REFERENCE_INTERPRETER_CONSTRUCTING("Reference Interpreter construction"),
    REFERENCE_INTERPRETER_CREATED("Reference Interpreter created"),
    QNN_OPTIONS_PREPARING("QNN options preparation"),
    QNN_DELEGATE_CONSTRUCTING("QNN delegate construction"),
    QNN_DELEGATE_CREATED("QNN delegate created"),
    DELEGATE_REGISTERING("Delegate registration"),
    DELEGATE_REGISTERED("Delegate registered"),
    INTERPRETER_CONSTRUCTING("Interpreter graph construction"),
    INTERPRETER_CREATED("Interpreter created"),
    TENSOR_VALIDATION("Tensor validation"),
    INPUT_PREPARATION("Input preparation"),
    WARMUP("Warm-up invocation"),
    MEASUREMENT("Measured invocation"),
    MODEL_COMPLETE("Model complete"),
    RUN_COMPLETE("Run complete"),
    CLOSING("Closing native resources"),
    CLOSED("Closed"),
    FAILED("Failed")
}

data class ProbeEvent(
    val sequence: Long,
    val timestamp: Instant,
    val elapsedRealtimeNanos: Long,
    val stage: ProbeStage,
    val message: String,
    val mode: ProbeMode
)

data class DeviceDescriptor(
    val manufacturer: String,
    val model: String,
    val device: String,
    val product: String,
    val board: String,
    val hardware: String,
    val fingerprint: String,
    val androidRelease: String,
    val sdkInt: Int,
    val abiList: List<String>,
    val supported32BitAbis: List<String>,
    val supported64BitAbis: List<String>,
    val vmVersion: String,
    val nativeLibraryDir: String,
    val dataDirectory: String
) {
    fun toLines(): List<String> = listOf(
        "manufacturer=$manufacturer",
        "model=$model",
        "device=$device",
        "product=$product",
        "board=$board",
        "hardware=$hardware",
        "fingerprint=$fingerprint",
        "android=$androidRelease",
        "sdk=$sdkInt",
        "abis=${abiList.joinToString(",")}",
        "supported32BitAbis=${supported32BitAbis.joinToString(",")}",
        "supported64BitAbis=${supported64BitAbis.joinToString(",")}",
        "vm=$vmVersion",
        "nativeLibraryDir=$nativeLibraryDir",
        "dataDirectory=$dataDirectory"
    )
}

object DeviceDescriptorFactory {
    fun from(
        sdkInt: Int = Build.VERSION.SDK_INT,
        nativeLibraryDir: String = "",
        dataDirectory: String = ""
    ): DeviceDescriptor = DeviceDescriptor(
        manufacturer = Build.MANUFACTURER.orEmpty(),
        model = Build.MODEL.orEmpty(),
        device = Build.DEVICE.orEmpty(),
        product = Build.PRODUCT.orEmpty(),
        board = Build.BOARD.orEmpty(),
        hardware = Build.HARDWARE.orEmpty(),
        fingerprint = Build.FINGERPRINT.orEmpty(),
        androidRelease = Build.VERSION.RELEASE.orEmpty(),
        sdkInt = sdkInt,
        abiList = Build.SUPPORTED_ABIS.orEmpty().toList(),
        supported32BitAbis = Build.SUPPORTED_32_BIT_ABIS.orEmpty().toList(),
        supported64BitAbis = Build.SUPPORTED_64_BIT_ABIS.orEmpty().toList(),
        vmVersion = System.getProperty("java.vm.version").orEmpty(),
        nativeLibraryDir = nativeLibraryDir,
        dataDirectory = dataDirectory
    )
}

data class TensorSnapshot(
    val index: Int,
    val name: String,
    val shape: List<Int>,
    val type: String,
    val bytes: Int,
    val quantizationScale: Float = 0f,
    val quantizationZeroPoint: Int = 0
) {
    fun compact(): String =
        "#$index $name shape=${shape.joinToString("x")} type=$type bytes=$bytes " +
            "scale=$quantizationScale zeroPoint=$quantizationZeroPoint"
}

data class QnnDspTensorCompatibility(
    val inputs: List<TensorSnapshot>,
    val outputs: List<TensorSnapshot>
) {
    private fun TensorSnapshot.isValidQuantized8Bit(): Boolean {
        val typeValid = type.equals("UINT8", ignoreCase = true) || type.equals("INT8", ignoreCase = true)
        val zeroPointValid = when {
            type.equals("UINT8", ignoreCase = true) -> quantizationZeroPoint in 0..255
            type.equals("INT8", ignoreCase = true) -> quantizationZeroPoint in -128..127
            else -> false
        }
        return typeValid && quantizationScale.isFinite() && quantizationScale > 0f && zeroPointValid
    }

    val unsupportedTensors: List<TensorSnapshot>
        get() = (inputs + outputs).filterNot { it.isValidQuantized8Bit() }

    val isCompatible: Boolean
        get() = inputs.size == 1 && outputs.isNotEmpty() && unsupportedTensors.isEmpty()

    fun summary(): String = buildString {
        append("inputs=").append(inputs.joinToString { it.compact() }.ifBlank { "NONE" })
        append("; outputs=").append(outputs.joinToString { it.compact() }.ifBlank { "NONE" })
        append("; QNN_DSP_QUANTIZED_8BIT_IO=").append(isCompatible)
        if (unsupportedTensors.isNotEmpty()) {
            append("; unsupportedIO=").append(unsupportedTensors.joinToString { it.compact() })
        }
    }
}

object QnnDataTypeNames {
    /** Numeric values follow the QNN_DataType_t encoding used by Qualcomm QAIRT. */
    fun fromHex(code: String): String? = when (code.lowercase().removePrefix("0x").trimStart('0').ifEmpty { "0" }) {
        "232" -> "FLOAT32"
        "216" -> "FLOAT16"
        "108" -> "UINT8"
        "8" -> "INT8"
        "116" -> "UINT16"
        "16" -> "INT16"
        else -> null
    }
}

data class ProbeModelResult(
    val modelName: String,
    val mode: ProbeMode,
    val verdict: ProbeVerdict,
    val input: TensorSnapshot?,
    val outputs: List<TensorSnapshot>,
    val latency: LatencyStatistics?,
    val detail: String,
    val backendEvidence: BackendEvidence,
    val rtmposeIdentity: RtmposeRunIdentity? = null
)

object DiagnosticLimits {
    const val MAX_MODEL_BYTES = 64L * 1024L * 1024L
    const val MAX_ITERATIONS = 100
    const val DEFAULT_ITERATIONS = 20
    const val MAX_JOURNAL_BYTES = 1_500_000L
    const val MAX_JOURNAL_LINE_CHARS = 8_000
    const val MAX_EXIT_RECORDS = 12
    const val MAX_NATIVE_TRACE_BYTES = 512 * 1024
    const val MAX_LIBRARY_ENTRIES = 256
    const val MAX_REPORT_TEXT_CHARS = 1_000_000
}

object ProbeSessionIds {
    fun create(): String = UUID.randomUUID().toString()
}
