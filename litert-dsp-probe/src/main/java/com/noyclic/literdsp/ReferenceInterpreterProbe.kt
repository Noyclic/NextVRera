package com.noyclic.literdsp

import android.content.Context
import android.os.SystemClock
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * CPU-only reference control used only when the user explicitly selects the separate control
 * action. It is never invoked by Strict QNN DSP and must never be treated as an automatic fallback.
 */
class ReferenceInterpreterProbe(
    context: Context,
    private val modelFile: File,
    private val journal: ProbeJournal,
    private val expectedRtmposeSha256: String? = null
) : Closeable {
    private val appContext = context.applicationContext
    private var interpreter: Interpreter? = null
    private var closed = false

    fun run(iterations: Int = DiagnosticLimits.DEFAULT_ITERATIONS): ProbeModelResult {
        check(!closed) { "Reference probe has already been closed." }
        require(iterations in 1..DiagnosticLimits.MAX_ITERATIONS)
        val machine = ProbeStageMachine(ProbeMode.CPU_REFERENCE_CONTROL) { journal.event(it) }
        var stage = ProbeStage.SESSION_STARTED
        try {
            machine.advance(ProbeStage.SESSION_STARTED, "mode=CPU_REFERENCE_CONTROL; explicit user action")
            stage = ProbeStage.PREFLIGHT
            machine.advance(stage, "model=${modelFile.name}")
            check(modelFile.isFile) { "Model file is missing." }
            val modelLength = modelFile.length()
            check(modelLength in 1..DiagnosticLimits.MAX_MODEL_BYTES) { "Invalid model size." }

            val bytes = modelFile.readBytes()
            check(bytes.size.toLong() == modelLength) { "Model changed while being read." }
            val rtmposeSha256 = expectedRtmposeSha256?.let { requireRtmposeModelDigest(bytes, it) }
            machine.advance(ProbeStage.MODEL_VERIFIED,
                "size=$modelLength; loadedRTMPoseSha256=${rtmposeSha256 ?: "NOT_APPLICABLE"}")
            stage = ProbeStage.ENVIRONMENT_CAPTURED
            machine.advance(stage, "runtime=TensorFlow Lite Interpreter; delegate=NONE; NNAPI=false; XNNPACK=false")
            journal.nativeDirectory(appContext.applicationInfo.nativeLibraryDir)
            val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
            buffer.put(bytes)
            buffer.rewind()

            stage = ProbeStage.REFERENCE_INTERPRETER_CONSTRUCTING
            machine.advance(stage, "about to construct reference Interpreter without any delegate")
            val options = Interpreter.Options()
                .setUseNNAPI(false)
                .setUseXNNPACK(false)
                .setNumThreads(1)
            val active = Interpreter(buffer, options)
            interpreter = active
            machine.advance(ProbeStage.REFERENCE_INTERPRETER_CREATED)

            stage = ProbeStage.TENSOR_VALIDATION
            machine.advance(stage)
            check(active.inputTensorCount == 1) {
                "Reference control expects one input tensor; got ${active.inputTensorCount}."
            }
            check(active.outputTensorCount > 0) { "Model has no output tensors." }
            val inputInfo = active.getInputTensor(0).toSnapshot(0)
            val outputs = (0 until active.outputTensorCount)
                .map { active.getOutputTensor(it).toSnapshot(it) }
            check(inputInfo.bytes > 0 && outputs.all { it.bytes > 0 })
            if (rtmposeSha256 != null) RtmposeDspModelContract.validate(listOf(inputInfo), outputs)

            machine.advance(ProbeStage.INPUT_PREPARATION, "deterministic synthetic byte pattern matching the legacy Hardware Probe; runtime control only")
            val input = ByteBuffer.allocateDirect(inputInfo.bytes).order(ByteOrder.nativeOrder())
            val inputBytes = syntheticProbeInput(inputInfo.bytes)
            input.put(inputBytes)
            val identity = rtmposeSha256?.let {
                rtmposeRunIdentity(it, inputBytes, inputInfo, outputs)
            }
            val outputBuffers = outputs.associate { it.index to ByteBuffer.allocateDirect(it.bytes).order(ByteOrder.nativeOrder()) }
            val outputMap = outputBuffers.mapValues { it.value as Any }.toMutableMap()

            machine.advance(ProbeStage.WARMUP, "delegate=NONE")
            input.clear()
            outputBuffers.values.forEach { it.clear() }
            var started = SystemClock.elapsedRealtimeNanos()
            active.runForMultipleInputsOutputs(arrayOf(input), outputMap)
            val warmupMs = (SystemClock.elapsedRealtimeNanos() - started).coerceAtLeast(1L) / 1_000_000.0

            machine.advance(ProbeStage.MEASUREMENT, "iterations=$iterations")
            val samples = LongArray(iterations) {
                input.clear()
                outputBuffers.values.forEach { it.clear() }
                started = SystemClock.elapsedRealtimeNanos()
                active.runForMultipleInputsOutputs(arrayOf(input), outputMap)
                (SystemClock.elapsedRealtimeNanos() - started).coerceAtLeast(1L)
            }
            LatencySampleValidator.validate(samples, iterations, DiagnosticLimits.MAX_ITERATIONS)
            val statistics = LatencyStatistics.fromNanos(samples)
            machine.advance(ProbeStage.MODEL_COMPLETE, "reference invocation completed; no QNN delegate used")
            val result = ProbeModelResult(
                modelName = modelFile.name,
                mode = ProbeMode.CPU_REFERENCE_CONTROL,
                verdict = ProbeVerdict.PASS,
                input = inputInfo,
                outputs = outputs,
                latency = statistics,
                detail = "Reference Interpreter invocation completed without a delegate. This is not a fallback or DSP result.",
                backendEvidence = BackendEvidence.NOT_VERIFIED,
                rtmposeIdentity = identity
            )
            journal.appendBlock("REFERENCE_CONTROL_RESULT", ProbeResultFormatter.format(result, warmupMs))
            return result
        } catch (error: Throwable) {
            machine.fail("${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            journal.failure(stage.name, error)
            throw IllegalStateException(
                "CPU reference control failed at ${stage.name}: ${error.javaClass.simpleName}: ${error.message}",
                error
            )
        } finally {
            close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { interpreter?.close() }
            .onFailure { journal.failure("REFERENCE_INTERPRETER_CLOSE", it) }
        interpreter = null
    }

    private fun org.tensorflow.lite.Tensor.toSnapshot(index: Int): TensorSnapshot {
        val quantization = quantizationParams()
        return TensorSnapshot(
            index = index,
            name = name(),
            shape = shape().toList(),
            type = dataType().name,
            bytes = numBytes(),
            quantizationScale = quantization.scale,
            quantizationZeroPoint = quantization.zeroPoint
        )
    }
}
