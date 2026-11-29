package com.noyclic.literdsp

import android.content.Context
import android.os.SystemClock
import com.qualcomm.qti.QnnDelegate
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil

data class TensorSnapshot(
    val index: Int,
    val name: String,
    val shape: List<Int>,
    val type: String,
    val bytes: Int
)

data class DspReport(
    val model: String,
    val input: TensorSnapshot,
    val outputs: List<TensorSnapshot>,
    val warmupMs: Double,
    val medianMs: Double,
    val p95Ms: Double,
    val delegate: String = "QNN DSP requested",
    val invocation: String = "PASS",
    val operatorPlacement: String = "NOT_VERIFIED"
)

/**
 * Strict DSP-only probe. No CPU/GPU/NNAPI fallback is attempted.
 *
 * The journal is updated before each native boundary because native fatal signals cannot be
 * caught by Kotlin. A returned PASS means the interpreter invocation completed, not that every
 * operator was proven to execute on the DSP.
 */
class DspModelProbe(
    context: Context,
    private val file: File,
    private val journal: ProbeJournal
) : Closeable {
    private val appContext = context.applicationContext
    private var interpreter: Interpreter? = null
    private var delegate: QnnDelegate? = null
    private var closed = false

    fun run(iterations: Int = DEFAULT_ITERATIONS): DspReport {
        check(!closed) { "Probe is already closed." }
        require(iterations in 1..MAX_ITERATIONS) { "Iterations must be in 1..$MAX_ITERATIONS." }

        var stage = "MODEL_PREFLIGHT"
        try {
            journal.stage(stage, "model=${file.name}")
            check(file.isFile) { "Model file does not exist: ${file.name}" }
            val modelLength = file.length()
            check(modelLength in 1..MAX_MODEL_BYTES) { "Invalid model size: $modelLength bytes." }
            journal.info("model.bytes", modelLength.toString())

            stage = "MODEL_READ"
            journal.stage(stage)
            val bytes = file.readBytes()
            check(bytes.size.toLong() == modelLength) { "Model changed while being read." }
            val modelBuffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
            modelBuffer.put(bytes)
            modelBuffer.rewind()

            stage = "QNN_NATIVE_DIRECTORY_PREFLIGHT"
            val nativeDir = appContext.applicationInfo.nativeLibraryDir
            journal.stage(stage, "path=$nativeDir")
            journal.nativeDirectory(nativeDir)

            stage = "QNN_DELEGATE_OPTIONS"
            journal.stage(stage, "backend=DSP_BACKEND; NNAPI=false; XNNPACK=false")
            val qnnOptions = QnnDelegate.Options().apply {
                setBackendType(QnnDelegate.Options.BackendType.DSP_BACKEND)
                setSkelLibraryDir(nativeDir)
            }

            val options = Interpreter.Options().apply {
                setUseNNAPI(false)
                setUseXNNPACK(false)
                setNumThreads(1)
            }

            // This constructor may cross JNI and may terminate the process on a native fault.
            // Persist the breadcrumb first; a Kotlin catch cannot intercept SIGABRT/SIGSEGV.
            stage = "QNN_DELEGATE_CONSTRUCTOR"
            journal.stage(stage, "about to construct QnnDelegate")
            val activeDelegate = QnnDelegate(qnnOptions)
            delegate = activeDelegate
            journal.stage("QNN_DELEGATE_CREATED")

            stage = "TFLITE_ADD_DELEGATE"
            journal.stage(stage, "about to call Interpreter.Options.addDelegate")
            options.addDelegate(activeDelegate)
            journal.stage("TFLITE_DELEGATE_ADDED")

            // Keep this boundary separate: delegate registration and interpreter graph
            // construction execute different native code paths and need distinct breadcrumbs.
            stage = "INTERPRETER_CONSTRUCTOR"
            journal.stage(stage, "about to construct Interpreter and apply delegate to model graph")
            val active = Interpreter(modelBuffer, options)
            interpreter = active
            journal.stage("INTERPRETER_CREATED")

            stage = "TENSOR_VALIDATION"
            journal.stage(stage)
            check(active.inputTensorCount == 1) {
                "Expected exactly one input tensor, got ${active.inputTensorCount}."
            }
            check(active.outputTensorCount > 0) { "Model exposes no output tensors." }
            val inputTensor = active.getInputTensor(0)
            val inputInfo = inputTensor.snapshot(0)
            val outputInfo = (0 until active.outputTensorCount)
                .map { active.getOutputTensor(it).snapshot(it) }

            check(inputInfo.bytes > 0) { "Input tensor has no storage." }
            check(outputInfo.all { it.bytes > 0 }) { "At least one output tensor has no storage." }
            journal.info("input.tensor", "${inputInfo.name} ${inputInfo.shape} ${inputInfo.type} ${inputInfo.bytes}B")
            outputInfo.forEach {
                journal.info("output.tensor.${it.index}", "${it.name} ${it.shape} ${it.type} ${it.bytes}B")
            }

            val input = ByteBuffer.allocateDirect(inputInfo.bytes).order(ByteOrder.nativeOrder())
            val outputBuffers = LinkedHashMap<Int, ByteBuffer>()
            val outputs = LinkedHashMap<Int, Any>()
            outputInfo.forEach { info ->
                val buffer = ByteBuffer.allocateDirect(info.bytes).order(ByteOrder.nativeOrder())
                outputBuffers[info.index] = buffer
                outputs[info.index] = buffer
            }

            fun invoke(label: String): Long {
                input.clear()
                outputBuffers.values.forEach { it.clear() }
                journal.stage(label)
                val started = SystemClock.elapsedRealtimeNanos()
                active.runForMultipleInputsOutputs(arrayOf(input), outputs)
                return (SystemClock.elapsedRealtimeNanos() - started).coerceAtLeast(1L)
            }

            stage = "WARMUP_INVOKE"
            val warmupMs = invoke(stage).toDouble() / NANOS_PER_MS

            stage = "MEASURED_INVOKES"
            journal.stage(stage, "iterations=$iterations")
            val samples = LongArray(iterations) { invoke("MODEL_INVOKE_${it + 1}_OF_$iterations") }.sorted()
            val report = DspReport(
                model = file.name,
                input = inputInfo,
                outputs = outputInfo,
                warmupMs = warmupMs,
                medianMs = percentile(samples, 0.50),
                p95Ms = percentile(samples, 0.95)
            )
            journal.stage("MODEL_COMPLETE", "model=${file.name}; invocation=PASS; placement=NOT_VERIFIED")
            return report
        } catch (error: Throwable) {
            journal.failure(stage, error)
            close()
            throw IllegalStateException(
                "QNN DSP failed at $stage for ${file.name}: ${error.javaClass.simpleName}: ${error.message}",
                error
            )
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        // Interpreter owns the native execution plan; close it before releasing the delegate.
        runCatching { interpreter?.close() }
            .onFailure { journal.failure("INTERPRETER_CLOSE", it) }
        interpreter = null
        runCatching {
            val current = delegate
            if (current != null) {
                val closeMethod = current.javaClass.methods.firstOrNull {
                    it.name == "close" && it.parameterCount == 0
                }
                closeMethod?.invoke(current)
            }
        }.onFailure { journal.failure("DELEGATE_CLOSE", it) }
        delegate = null
    }

    private fun org.tensorflow.lite.Tensor.snapshot(index: Int) =
        TensorSnapshot(index, name(), shape().toList(), dataType().name, numBytes())

    private fun percentile(sorted: List<Long>, fraction: Double): Double {
        val index = (ceil(fraction * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[index].toDouble() / NANOS_PER_MS
    }

    companion object {
        private const val DEFAULT_ITERATIONS = 20
        private const val MAX_ITERATIONS = 100
        private const val MAX_MODEL_BYTES = 64L * 1024L * 1024L
        private const val NANOS_PER_MS = 1_000_000.0
    }
}
