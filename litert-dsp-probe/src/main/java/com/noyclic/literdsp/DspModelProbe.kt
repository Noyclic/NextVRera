package com.noyclic.literdsp

import android.content.Context
import android.os.SystemClock
import com.qualcomm.qti.QnnDelegate
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Strict QNN DSP execution path. It never falls back to CPU, GPU or NNAPI.
 *
 * Stages are persisted immediately before every operation which crosses a JNI/native boundary.
 * Native fatal signals (SIGSEGV/SIGABRT) cannot be caught here; Android process-exit metadata and
 * the native trace are imported on the next launch.
 */
class DspModelProbe(
    context: Context,
    private val file: File,
    private val journal: ProbeJournal
) : Closeable {
    private val appContext = context.applicationContext
    private val machine = ProbeStageMachine(ProbeMode.STRICT_QNN_DSP) { journal.event(it) }
    private var interpreter: Interpreter? = null
    private var delegate: QnnDelegate? = null
    private var closed = false

    fun run(iterations: Int = DiagnosticLimits.DEFAULT_ITERATIONS): ProbeModelResult {
        check(!closed) { "Probe is already closed." }
        require(iterations in 1..DiagnosticLimits.MAX_ITERATIONS) {
            "Iterations must be in 1..${DiagnosticLimits.MAX_ITERATIONS}."
        }

        var stage = ProbeStage.SESSION_STARTED
        try {
            machine.advance(ProbeStage.SESSION_STARTED, "mode=STRICT_QNN_DSP")
            stage = ProbeStage.PREFLIGHT
            machine.advance(stage, "model=${file.name}")
            check(file.isFile) { "Model file does not exist: ${file.name}" }
            val modelLength = file.length()
            check(modelLength in 1..DiagnosticLimits.MAX_MODEL_BYTES) {
                "Invalid model size: $modelLength bytes."
            }
            journal.info("model.bytes", modelLength.toString())

            val bytes = file.readBytes()
            check(bytes.size.toLong() == modelLength) { "Model changed while being read." }
            machine.advance(ProbeStage.MODEL_VERIFIED, "size=$modelLength; SHA256 was verified by ModelStore")

            stage = ProbeStage.ENVIRONMENT_CAPTURED
            machine.advance(stage, "nativeLibraryDir=${appContext.applicationInfo.nativeLibraryDir}")
            val descriptor = DeviceDescriptorFactory.from(
                nativeLibraryDir = appContext.applicationInfo.nativeLibraryDir.orEmpty(),
                dataDirectory = appContext.applicationInfo.dataDir.orEmpty()
            )
            val inventory = NativeLibraryInventory.capture(appContext)
            journal.appendBlock("DEVICE_AND_NATIVE_LIBRARY_INVENTORY", ProbeResultFormatter.formatEnvironment(descriptor, inventory))

            val modelBuffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
            modelBuffer.put(bytes)
            modelBuffer.rewind()

            stage = ProbeStage.QNN_OPTIONS_PREPARING
            machine.advance(stage, "backend=DSP_BACKEND; NNAPI=false; XNNPACK=false; threads=1")
            // Probe FastRPC visibility before constructing QNN. Android 12+ requires
            // an optional uses-native-library declaration for vendor-provided libcdsprpc.so.
            // If the app linker namespace cannot load it, stop here instead of entering
            // the QNN/TFLite native path that previously terminated with SIGSEGV.
            val fastRpc = FastRpcLibraryProbe.inspect()
            journal.info("qnn.fastrpc", "loadable=${fastRpc.loadable}; ${fastRpc.detail}")
            check(fastRpc.loadable) {
                "QNN DSP is blocked before delegate initialization: ${fastRpc.detail}. " +
                    "The OEM image must expose libcdsprpc.so to third-party apps."
            }

            val nativeDir = appContext.applicationInfo.nativeLibraryDir
            val nativeDirectory = File(nativeDir)
            val dspHostLibrary = File(nativeDirectory, "libQnnDsp.so")
            val hostElf = ElfHeaderInspector.inspect(dspHostLibrary)
            journal.info("qnn.hostLibrary", "${dspHostLibrary.name} exists=${dspHostLibrary.isFile} ${hostElf.asLine()}")
            check(hostElf.isElf && hostElf.machine == ElfMachine.AARCH64) {
                "QNN DSP host library is missing or not an AArch64 ELF in nativeLibraryDir: ${dspHostLibrary.absolutePath}. Check APK native-library extraction and qnn-runtime packaging."
            }

            // Match the previously working Qualcomm DSP integration: Hexagon skeletons are
            // extracted from the APK into app-private storage and that directory is passed to
            // QNN. nativeLibraryDir is for ARM64 host libraries, not our DSP skeleton search path.
            val skeletonDirectory = QnnDspSkeletonStore.prepare(appContext)
            val dspSkeleton = File(skeletonDirectory, QnnDspSkeletonStore.REQUIRED_V66_SKELETON)
            val skeletonElf = ElfHeaderInspector.inspect(dspSkeleton)
            check(QnnDspSkeletonStore.isCompatibleSkeleton(skeletonElf)) {
                "Extracted DSP skeleton is not a little-endian ELF32 Hexagon image: ${dspSkeleton.absolutePath}; ${skeletonElf.asLine()}"
            }
            journal.info("qnn.skeletonDirectory", skeletonDirectory)
            journal.info("qnn.dspSkeleton", "${dspSkeleton.name} exists=${dspSkeleton.isFile} ${skeletonElf.asLine()}")

            val qnnOptions = QnnDelegate.Options().apply {
                setBackendType(QnnDelegate.Options.BackendType.DSP_BACKEND)
                setSkelLibraryDir(skeletonDirectory)
            }
            // Keep the legacy Interpreter defaults used by the known-working DSP integration.
            // NNAPI and XNNPACK remain explicitly disabled; do not force a new thread policy here.
            val interpreterOptions = Interpreter.Options().apply {
                setUseNNAPI(false)
                setUseXNNPACK(false)
            }

            stage = ProbeStage.QNN_DELEGATE_CONSTRUCTING
            machine.advance(stage, "about to call QnnDelegate(options); native SIGSEGV is process-fatal")
            val activeDelegate = QnnDelegate(qnnOptions)
            delegate = activeDelegate
            machine.advance(ProbeStage.QNN_DELEGATE_CREATED, "QnnDelegate constructor returned")
            journal.appendBlock("QNN_JAVA_API_SURFACE", QnnProfilerApiSurface.capture())
            journal.appendBlock(
                "QNN_NATIVE_PROFILER_SYMBOLS",
                NativeQnnSymbolProbe.inspect(nativeDir.orEmpty())
            )

            stage = ProbeStage.DELEGATE_REGISTERING
            machine.advance(stage, "about to add QNN delegate to Interpreter.Options")
            interpreterOptions.addDelegate(activeDelegate)
            machine.advance(ProbeStage.DELEGATE_REGISTERED)

            stage = ProbeStage.INTERPRETER_CONSTRUCTING
            machine.advance(stage, "about to construct Interpreter and prepare delegated graph")
            val active = Interpreter(modelBuffer, interpreterOptions)
            interpreter = active
            machine.advance(ProbeStage.INTERPRETER_CREATED, "Interpreter constructor returned")

            stage = ProbeStage.TENSOR_VALIDATION
            machine.advance(stage)
            check(active.inputTensorCount == 1) {
                "Expected exactly one input tensor, got ${active.inputTensorCount}."
            }
            check(active.outputTensorCount > 0) { "Model exposes no output tensors." }
            val inputInfo = active.getInputTensor(0).toSnapshot(0)
            val outputInfo = (0 until active.outputTensorCount)
                .map { active.getOutputTensor(it).toSnapshot(it) }
            check(inputInfo.bytes > 0) { "Input tensor has no storage." }
            check(outputInfo.all { it.bytes > 0 }) { "At least one output tensor has no storage." }
            journal.info("input.tensor", inputInfo.compact())
            outputInfo.forEach { journal.info("output.tensor.${it.index}", it.compact()) }

            stage = ProbeStage.INPUT_PREPARATION
            machine.advance(stage, "zero-filled input; no camera or detection-quality claim")
            val input = ByteBuffer.allocateDirect(inputInfo.bytes).order(ByteOrder.nativeOrder())
            val outputBuffers = outputInfo.associate { it.index to ByteBuffer.allocateDirect(it.bytes).order(ByteOrder.nativeOrder()) }
            val outputs = outputBuffers.mapValues { it.value as Any }.toMutableMap()

            stage = ProbeStage.WARMUP
            machine.advance(stage, "single warm-up invocation")
            input.clear()
            outputBuffers.values.forEach { it.clear() }
            var started = SystemClock.elapsedRealtimeNanos()
            active.runForMultipleInputsOutputs(arrayOf(input), outputs)
            val warmupMs = (SystemClock.elapsedRealtimeNanos() - started)
                .coerceAtLeast(1L) / NANOS_PER_MS

            stage = ProbeStage.MEASUREMENT
            machine.advance(stage, "iterations=$iterations")
            val samples = LongArray(iterations) {
                input.clear()
                outputBuffers.values.forEach { it.clear() }
                started = SystemClock.elapsedRealtimeNanos()
                active.runForMultipleInputsOutputs(arrayOf(input), outputs)
                (SystemClock.elapsedRealtimeNanos() - started).coerceAtLeast(1L)
            }
            LatencySampleValidator.validate(samples, iterations, DiagnosticLimits.MAX_ITERATIONS)
            val latency = LatencyStatistics.fromNanos(samples)
            machine.advance(ProbeStage.MODEL_COMPLETE, "invocation returned; operator placement remains NOT_VERIFIED")

            val result = ProbeModelResult(
                modelName = file.name,
                mode = ProbeMode.STRICT_QNN_DSP,
                verdict = ProbeVerdict.PASS,
                input = inputInfo,
                outputs = outputInfo,
                latency = latency,
                detail = "QNN DSP delegate was requested and model invocation returned. Operator placement is not independently verified.",
                backendEvidence = BackendEvidence.INVOCATION_COMPLETED
            )
            journal.appendBlock("STRICT_QNN_DSP_RESULT", ProbeResultFormatter.format(result, warmupMs))
            return result
        } catch (error: Throwable) {
            machine.fail("stage=${stage.name}; ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            journal.failure(stage.name, error)
            throw IllegalStateException(
                "QNN DSP failed at ${stage.name} for ${file.name}: ${error.javaClass.simpleName}: ${error.message}",
                error
            )
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val current = machine.current()
        if (current == ProbeStage.MODEL_COMPLETE) {
            runCatching { machine.advance(ProbeStage.CLOSING, "release Interpreter and delegate") }
        }
        runCatching { interpreter?.close() }
            .onFailure { journal.failure("INTERPRETER_CLOSE", it) }
        interpreter = null

        runCatching {
            val currentDelegate = delegate
            if (currentDelegate != null) {
                val closeMethod = currentDelegate.javaClass.methods.firstOrNull {
                    it.name == "close" && it.parameterCount == 0
                }
                closeMethod?.invoke(currentDelegate)
            }
        }.onFailure { journal.failure("DELEGATE_CLOSE", it) }
        delegate = null

        if (current == ProbeStage.MODEL_COMPLETE) {
            runCatching { machine.advance(ProbeStage.CLOSED, "native resources released") }
        }
        journal.stage("PROBE_RESOURCES_CLOSED")
    }

    private fun org.tensorflow.lite.Tensor.toSnapshot(index: Int) =
        TensorSnapshot(index, name(), shape().toList(), dataType().name, numBytes())

    companion object {
        private const val NANOS_PER_MS = 1_000_000.0
    }
}
