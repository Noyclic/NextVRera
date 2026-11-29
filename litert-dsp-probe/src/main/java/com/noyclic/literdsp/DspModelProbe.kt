package com.noyclic.literdsp

import android.content.Context
import android.os.SystemClock
import com.qualcomm.qti.QnnDelegate
import org.tensorflow.lite.Delegate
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
    private var delegate: Delegate? = null
    private var closed = false

    fun run(iterations: Int = DiagnosticLimits.DEFAULT_ITERATIONS): ProbeModelResult {
        check(!closed) { "Probe is already closed." }
        require(iterations in 1..DiagnosticLimits.MAX_ITERATIONS) {
            "Iterations must be in 1..${DiagnosticLimits.MAX_ITERATIONS}."
        }

        var stage = ProbeStage.SESSION_STARTED
        var qnnLogCapture: QnnLogCapture? = null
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

            stage = ProbeStage.MODEL_TENSOR_PREFLIGHT
            machine.advance(stage, "inspect model input/output types with a temporary no-delegate Interpreter; no inference is run")
            val tensorCompatibility = inspectModelTensorCompatibility(modelBuffer)
            journal.appendBlock("MODEL_TENSOR_COMPATIBILITY", tensorCompatibility.summary())
            machine.advance(
                ProbeStage.MODEL_TENSOR_PREFLIGHT_COMPLETE,
                tensorCompatibility.summary()
            )
            stage = ProbeStage.MODEL_TENSOR_PREFLIGHT_COMPLETE
            check(tensorCompatibility.isCompatible) {
                "This model is not compatible with QNN DSP_BACKEND's quantized UINT8 I/O contract. " +
                    tensorCompatibility.summary() +
                    ". The pinned Qualcomm hand models are FLOAT32; use a fully UINT8-quantized model. " +
                    "No QNN delegate was created and no CPU inference fallback was run."
            }

            stage = ProbeStage.QNN_OPTIONS_PREPARING
            machine.advance(stage, "backend=DSP_BACKEND; NNAPI=false; XNNPACK=false; threads=runtime-default; profiling=per-op-if-exported")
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

            qnnLogCapture = QnnLogCapture(file.name)
            journal.info("qnn.logcat.capture", qnnLogCapture.start())

            // Keep the Interpreter defaults used by the known-working DSP integration.
            // NNAPI and XNNPACK remain explicitly disabled; the thread count is not forced.
            val interpreterOptions = Interpreter.Options().apply {
                setUseNNAPI(false)
                setUseXNNPACK(false)
            }

            stage = ProbeStage.QNN_DELEGATE_CONSTRUCTING
            machine.advance(stage, "attempt QNN DSP external delegate with profiling=2 (Per Op)")

            // Only fall back to the existing Java QnnDelegate when the external profiling
            // entry points are absent. A real delegate/backend creation error remains fatal.
            val activeProfilerDelegate = try {
                NativeQnnExternalDelegate.create(
                    File(nativeDir, "libQnnTFLiteDelegate.so"),
                    dspHostLibrary,
                    skeletonDirectory,
                    NativeQnnExternalDelegate.PROFILING_PER_OP
                )
            } catch (error: IllegalStateException) {
                val detail = error.message.orEmpty()
                if (detail.startsWith("QNN per-op profiling symbols are incomplete.")) {
                    journal.info("qnn.profiler.mode", "unavailable; external symbols missing; retaining Java QnnDelegate DSP path")
                    journal.info("qnn.profiler.unavailableReason", detail)
                    null
                } else {
                    throw error
                }
            }

            val activeDelegate: Delegate = activeProfilerDelegate ?: run {
                val qnnOptions = QnnDelegate.Options().apply {
                    setBackendType(QnnDelegate.Options.BackendType.DSP_BACKEND)
                    setSkelLibraryDir(skeletonDirectory)
                }
                QnnDelegate(qnnOptions)
            }
            delegate = activeDelegate
            machine.advance(
                ProbeStage.QNN_DELEGATE_CREATED,
                if (activeProfilerDelegate != null) {
                    "external QNN delegate created; Per Op Profiling enabled"
                } else {
                    "QnnDelegate Java wrapper constructor returned; profiler unavailable"
                }
            )

            // Inspect symbols only after the QNN delegate has been constructed, matching
            // the previously validated load order and avoiding a premature backend dlopen.
            val nativeSymbolReport = NativeQnnSymbolProbe.inspect(nativeDir.orEmpty())
            journal.appendBlock("QNN_NATIVE_PROFILER_SYMBOLS", nativeSymbolReport)
            journal.appendBlock(
                "QNN_JAVA_API_SURFACE",
                runCatching { QnnProfilerApiSurface.capture() }
                    .getOrElse { "QNN Java API reflection unavailable: ${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
            )
            if (activeProfilerDelegate != null) {
                journal.info("qnn.profiler.mode", "PER_OP (profiling=2) via Qualcomm external delegate API")
                if (!NativeQnnSymbolProbe.hasPerOpProfiler(nativeSymbolReport)) {
                    journal.info("qnn.profiler.warning", "delegate was created but post-create symbol inventory was incomplete")
                }
            }

            stage = ProbeStage.DELEGATE_REGISTERING
            machine.advance(stage, "about to add QNN DSP delegate to Interpreter.Options")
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

            // Exclude warm-up from the captured per-op profile. The viewer must skip
            // zero warm-up executions only when this clear succeeded; otherwise it skips one.
            var profileWarmupExcluded = false
            if (activeProfilerDelegate != null) {
                val clearWarmup = runCatching { activeProfilerDelegate.clearProfilingResult() }
                    .onFailure { journal.failure("QNN_PROFILE_CLEAR_BEFORE_MEASUREMENT", it) }
                profileWarmupExcluded = clearWarmup.isSuccess
                journal.info("qnn.profile.warmupExcluded", profileWarmupExcluded.toString())
                journal.info("qnn.latency.includesProfilerOverhead", "true")
            } else {
                journal.info("qnn.latency.includesProfilerOverhead", "false")
            }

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

            var profileStatus = "not captured; per-op profiler API unavailable in this delegate package"
            if (activeProfilerDelegate != null) {
                val profileBytes = runCatching { activeProfilerDelegate.readProfilingResult() }
                    .onFailure { journal.failure("QNN_PROFILE_READ", it) }
                    .getOrNull()
                if (profileBytes != null && profileBytes.isNotEmpty()) {
                    val saved = runCatching {
                        QnnProfileArtifactStore.save(appContext, file.name, profileBytes)
                    }.onFailure { journal.failure("QNN_PROFILE_SAVE", it) }.getOrNull()
                    if (saved != null) {
                        profileStatus = "PER_OP profile captured"
                        journal.info("qnn.profile.file", saved.file.name)
                        journal.info("qnn.profile.bytes", saved.byteCount.toString())
                        journal.info("qnn.profile.sha256", saved.sha256)
                        journal.info(
                            "qnn.profile.viewerCommand",
                            "qtld-profile-viewer --input_profile_data qnn-profiles/${saved.file.name} --topK 20 --output profiling_output.txt --num_warmup ${if (profileWarmupExcluded) 0 else 1}"
                        )
                    } else {
                        profileStatus = "profile buffer returned but exceeded storage limits or could not be saved"
                    }
                } else {
                    profileStatus = "profiling=2 enabled but QNN returned an empty profile buffer"
                }
                runCatching { activeProfilerDelegate.clearProfilingResult() }
                    .onFailure { journal.failure("QNN_PROFILE_CLEAR_AFTER_READ", it) }
            }

            val logAssessment = storeQnnLogs(qnnLogCapture)
            qnnLogCapture = null

            machine.advance(
                ProbeStage.MODEL_COMPLETE,
                "invocation returned; profile=$profileStatus; operator placement remains NOT_VERIFIED until profile decoding"
            )

            val result = ProbeModelResult(
                modelName = file.name,
                mode = ProbeMode.STRICT_QNN_DSP,
                verdict = if (logAssessment?.isCleanInvocation == true) ProbeVerdict.PASS else ProbeVerdict.INCOMPLETE,
                input = inputInfo,
                outputs = outputInfo,
                latency = latency,
                detail = "QNN DSP delegate was requested and model invocation returned. $profileStatus. " +
                    "Native log assessment: ${logAssessment?.compact() ?: "UNAVAILABLE"}. " +
                    (if (logAssessment?.isCleanInvocation == true) "No QNN datatype/backend/skeleton errors were observed and delegated-node coverage was captured. "
                     else "The run is INCOMPLETE: native diagnostics contain errors, delegated-node coverage is missing, or fresh log capture was unavailable. ") +
                    "Per Op profiling overhead is included in this run's latency when enabled. " +
                    "Operator placement is not independently verified.",
                backendEvidence = BackendEvidence.INVOCATION_COMPLETED
            )
            journal.appendBlock("STRICT_QNN_DSP_RESULT", ProbeResultFormatter.format(result, warmupMs))
            return result
        } catch (error: Throwable) {
            storeQnnLogs(qnnLogCapture)
            qnnLogCapture = null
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

        runCatching { delegate?.close() }
            .onFailure { journal.failure("DELEGATE_CLOSE", it) }
        delegate = null

        if (current == ProbeStage.MODEL_COMPLETE) {
            runCatching { machine.advance(ProbeStage.CLOSED, "native resources released") }
        }
        journal.stage("PROBE_RESOURCES_CLOSED")
    }

    private fun inspectModelTensorCompatibility(modelBuffer: ByteBuffer): QnnDspTensorCompatibility {
        val options = Interpreter.Options().apply {
            setUseNNAPI(false)
            setUseXNNPACK(false)
            setNumThreads(1)
        }
        val metadataInterpreter = Interpreter(modelBuffer.duplicate().apply { rewind() }, options)
        return try {
            check(metadataInterpreter.inputTensorCount > 0) { "Model exposes no input tensors." }
            check(metadataInterpreter.outputTensorCount > 0) { "Model exposes no output tensors." }
            val inputs = (0 until metadataInterpreter.inputTensorCount)
                .map { metadataInterpreter.getInputTensor(it).toSnapshot(it) }
            val outputs = (0 until metadataInterpreter.outputTensorCount)
                .map { metadataInterpreter.getOutputTensor(it).toSnapshot(it) }
            QnnDspTensorCompatibility(inputs, outputs)
        } finally {
            metadataInterpreter.close()
        }
    }

    private fun storeQnnLogs(capture: QnnLogCapture?): QnnLogAssessment? {
        if (capture == null) return null
        val lines = runCatching { capture.stop() }
            .getOrElse { listOf("LOGCAT_STOP_ERROR: ${it.javaClass.simpleName}: ${it.message.orEmpty()}") }
        val label = "QNN_NATIVE_LOGCAT_${QnnProfileArtifactStore.safeStem(capture.modelName)}"
        journal.appendBlock(label, lines.joinToString("\n"))
        val assessment = QnnLogCapture.assess(lines)
        journal.info("qnn.logcat.model", capture.modelName)
        journal.info("qnn.logcat.datatypeErrors", assessment.datatypeErrorCount.toString())
        journal.info("qnn.logcat.datatypeCodes", assessment.datatypeCounts.entries.joinToString { "0x${it.key}=${it.value}" }.ifBlank { "NONE" })
        journal.info("qnn.logcat.backendInitializationFailures", assessment.backendInitializationFailures.toString())
        journal.info("qnn.logcat.skeletonLoadFailures", assessment.skeletonLoadFailures.toString())
        journal.info("qnn.logcat.skeletonLoadSuccesses", assessment.skeletonLoadSuccesses.toString())
        journal.info("qnn.logcat.assessment", assessment.compact())
        val summary = assessment.delegationSummary
        if (summary != null) {
            journal.info(
                "qnn.delegate.coverage",
                "${summary.delegatedNodes}/${summary.totalNodes} nodes; partitions=${summary.partitions}"
            )
        } else {
            journal.info("qnn.delegate.coverage", "node delegation summary not found in fresh PID-scoped logcat")
        }
        return assessment
    }

    private fun org.tensorflow.lite.Tensor.toSnapshot(index: Int) =
        TensorSnapshot(index, name(), shape().toList(), dataType().name, numBytes())

    companion object {
        private const val NANOS_PER_MS = 1_000_000.0
    }
}
