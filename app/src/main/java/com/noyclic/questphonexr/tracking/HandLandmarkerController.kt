package com.noyclic.questphonexr.tracking

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ExecutorService

/**
 * Phone-camera MediaPipe implementation with bounded LIVE_STREAM inference.
 *
 * CameraX supplies RGBA frames. Conversion buffers and bitmaps are reused between frames:
 * the one-frame-in-flight gate guarantees that the model bitmap is never modified while
 * MediaPipe is reading it.
 */
class HandLandmarkerController(
    context: Context,
    private val mirrorFrontCamera: Boolean,
    private val onFrame: (HandTrackingFrame) -> Unit,
    private val onError: (String) -> Unit,
    private val maxHands: Int = MAX_HANDS,
    minimumInferenceIntervalMs: Long = 0L,
    private val outputWidthPx: Int = DEFAULT_OUTPUT_WIDTH_PX,
    private val outputHeightPx: Int = DEFAULT_OUTPUT_HEIGHT_PX,
    private val onMetrics: ((HandTrackingMetricsSnapshot) -> Unit)? = null,
    /**
     * Optional raw-frame callback for top-down refinement. The reusable IntArray is borrowed
     * and must be copied synchronously before this callback returns.
     */
    private val onFrameWithSource: ((
        HandTrackingFrame,
        IntArray,
        rawWidthPx: Int,
        rawHeightPx: Int,
        rotationDegrees: Int
    ) -> Unit)? = null,
    /** Decide whether this completed frame needs raw-pixel extraction for refinement. */
    private val shouldCaptureSourceFrame: (HandTrackingFrame) -> Boolean = { true },
    private val preferredDelegate: Delegate = Delegate.CPU,
    /** The same single-thread executor used by CameraX analyzer; GPU delegates are thread-affine. */
    private val ownerExecutor: ExecutorService
) : AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val taskCreationThreadId = Thread.currentThread().id
    private val controllerGeneration = SystemClock.elapsedRealtimeNanos()
    private val lastAnalyzeThreadId = AtomicLong(0L)
    private val processing = AtomicBoolean(false)
    private val lastAcceptedFrameMs = AtomicLong(0L)
    private val lastSubmittedTimestampMs = AtomicLong(0L)
    private val minimumInferenceIntervalMs = AtomicLong(minimumInferenceIntervalMs)
    private val requestGate = InFlightFrameGate<MPImage>()
    // A MediaPipe task error may be followed by a delayed callback for the failed frame.
    // Fail closed until the controller is recreated instead of reusing a possibly poisoned task.
    private val taskFailed = AtomicBoolean(false)
    private val inFlightTransform = AtomicReference<HandFrameTransform?>(null)
    private val inFlightStartedAtNanos = AtomicLong(0L)
    private val inFlightSourceWidth = AtomicLong(0L)
    private val inFlightSourceHeight = AtomicLong(0L)
    private val inFlightRotationDegrees = AtomicLong(0L)
    private val inFlightPreprocessingMs = AtomicLong(0L)

    private val receivedFrames = AtomicLong(0L)
    private val submittedFrames = AtomicLong(0L)
    private val completedFrames = AtomicLong(0L)
    private val callbackCount = AtomicLong(0L)
    private val matchedCallbackCount = AtomicLong(0L)
    private val unmatchedCallbackCount = AtomicLong(0L)
    private val lastCallbackTimestampMs = AtomicLong(0L)
    private val lastCallbackImageWasSeparateWrapper = AtomicBoolean(false)
    private val droppedBusyFrames = AtomicLong(0L)
    private val droppedIntervalFrames = AtomicLong(0L)
    private val preprocessingSamples = AtomicLong(0L)
    private val totalPreprocessingNanos = AtomicLong(0L)
    private val lastPreprocessingMs = AtomicLong(0L)
    private val lastInferenceMs = AtomicLong(0L)
    private val inferenceSamples = AtomicLong(0L)
    private val totalInferenceNanos = AtomicLong(0L)
    private val lastResultProcessingMs = AtomicLong(0L)
    private val resultProcessingSamples = AtomicLong(0L)
    private val rawTwoHandResults = AtomicLong(0L)
    private val rawOneHandResults = AtomicLong(0L)
    private val trackedTwoHandResults = AtomicLong(0L)
    private val totalResultProcessingNanos = AtomicLong(0L)
    private val lastMetricsPublishedAtMs = AtomicLong(0L)
    // Analyzer-thread confined: this signal is diagnostic only, not part of the tracking path.
    private var lastFrameSignalSampleAtMs = 0L
    @Volatile private var lastFrameWidthPx = 0
    @Volatile private var lastFrameHeightPx = 0
    @Volatile private var lastFrameFormat = 0
    @Volatile private var lastFrameRotationDegrees = 0
    @Volatile private var lastFrameRowStride = 0
    @Volatile private var lastFramePixelStride = 0
    @Volatile private var lastFrameLumaMean = 0f
    @Volatile private var lastFrameLumaStdDev = 0f

    // Analyzer-thread confined. The processing gate permits only one frame to use these at once.
    private var sourceBitmap: Bitmap? = null
    private var sourceArgbSnapshot = IntArray(0)
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var packedPixels: ByteBuffer? = null
    private var modelBitmap: Bitmap? = null
    private var modelCanvas: Canvas? = null
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val handTrackManager = HandTrackManager(maxHands)
    private val landmarker: HandLandmarker
    @Volatile private var selectedDelegateName: String = Delegate.CPU.name

    init {
        require(maxHands in 1..MAX_HANDS) { "maxHands must be between 1 and $MAX_HANDS." }
        require(minimumInferenceIntervalMs >= 0L) { "Inference interval cannot be negative." }
        require(outputWidthPx in 1..MAX_OUTPUT_WIDTH_PX && outputHeightPx in 1..MAX_OUTPUT_HEIGHT_PX) {
            "Output dimensions are outside the supported range."
        }

        fun optionsFor(delegate: Delegate): HandLandmarker.HandLandmarkerOptions {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET)
                .setDelegate(delegate)
                .build()
            return HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(maxHands)
                .setMinHandDetectionConfidence(DETECTION_CONFIDENCE)
                .setMinHandPresenceConfidence(PRESENCE_CONFIDENCE)
                .setMinTrackingConfidence(TRACKING_CONFIDENCE)
                .setResultListener(::onResult)
                .setErrorListener(::onTaskError)
                .build()
        }

        // GPU is an optimization attempt, never a hard device requirement. If the
        // driver or MediaPipe delegate cannot initialize, retain the known CPU path.
        val requested = runCatching {
            HandLandmarker.createFromOptions(context, optionsFor(preferredDelegate))
        }
        if (requested.isSuccess) {
            selectedDelegateName = preferredDelegate.name
            landmarker = checkNotNull(requested.getOrNull())
        } else if (preferredDelegate != Delegate.CPU) {
            Log.w(TAG, "MediaPipe ${preferredDelegate.name} delegate unavailable; falling back to CPU",
                requested.exceptionOrNull())
            selectedDelegateName = Delegate.CPU.name
            landmarker = HandLandmarker.createFromOptions(context, optionsFor(Delegate.CPU))
        } else {
            throw requested.exceptionOrNull() ?: IllegalStateException("Could not create MediaPipe HandLandmarker.")
        }
    }

    /** Can be adjusted safely while CameraX is active; no model recreation is needed. */
    fun updateMinimumInferenceIntervalMs(intervalMs: Long) {
        require(intervalMs >= 0L) { "Inference interval cannot be negative." }
        if (!closed.get()) minimumInferenceIntervalMs.set(intervalMs)
    }

    fun metricsSnapshot(): HandTrackingMetricsSnapshot {
        val samples = preprocessingSamples.get()
        val averagePreprocessingMs = if (samples == 0L) {
            0f
        } else {
            totalPreprocessingNanos.get().toFloat() / samples.toFloat() / NANOS_PER_MILLISECOND
        }
        return HandTrackingMetricsSnapshot(
            receivedFrames = receivedFrames.get(),
            submittedFrames = submittedFrames.get(),
            completedFrames = completedFrames.get(),
            configuredMaxHands = maxHands,
            rawTwoHandResults = rawTwoHandResults.get(),
            rawOneHandResults = rawOneHandResults.get(),
            trackedTwoHandResults = trackedTwoHandResults.get(),
            totalInferenceNanos = totalInferenceNanos.get(),
            totalResultProcessingNanos = totalResultProcessingNanos.get(),
            controllerGeneration = controllerGeneration,
            effectiveIntervalMs = minimumInferenceIntervalMs.get(),
            modelWidthPx = outputWidthPx,
            modelHeightPx = outputHeightPx,
            droppedBusyFrames = droppedBusyFrames.get(),
            droppedIntervalFrames = droppedIntervalFrames.get(),
            lastPreprocessingMs = lastPreprocessingMs.get(),
            averagePreprocessingMs = averagePreprocessingMs,
            delegateName = selectedDelegateName,
            delegateInitThreadId = taskCreationThreadId,
            lastAnalyzeThreadId = lastAnalyzeThreadId.get(),
            delegateThreadMatchesAnalyzer = lastAnalyzeThreadId.get() > 0L &&
                lastAnalyzeThreadId.get() == taskCreationThreadId,
            lastInferenceMs = lastInferenceMs.get(),
            averageInferenceMs = if (inferenceSamples.get() == 0L) 0f else
                totalInferenceNanos.get().toFloat() / inferenceSamples.get().toFloat() /
                    NANOS_PER_MILLISECOND,
            lastResultProcessingMs = lastResultProcessingMs.get(),
            averageResultProcessingMs = if (resultProcessingSamples.get() == 0L) 0f else
                totalResultProcessingNanos.get().toFloat() /
                    resultProcessingSamples.get().toFloat() / NANOS_PER_MILLISECOND,
            lastFrameWidthPx = lastFrameWidthPx,
            lastFrameHeightPx = lastFrameHeightPx,
            lastFrameFormat = lastFrameFormat,
            lastFrameRotationDegrees = lastFrameRotationDegrees,
            lastFrameRowStride = lastFrameRowStride,
            lastFramePixelStride = lastFramePixelStride,
            lastFrameLumaMean = lastFrameLumaMean,
            lastFrameLumaStdDev = lastFrameLumaStdDev,
            callbackCount = callbackCount.get(),
            matchedCallbackCount = matchedCallbackCount.get(),
            unmatchedCallbackCount = unmatchedCallbackCount.get(),
            lastSubmittedTimestampMs = lastSubmittedTimestampMs.get(),
            lastCallbackTimestampMs = lastCallbackTimestampMs.get(),
            lastCallbackImageWasSeparateWrapper = lastCallbackImageWasSeparateWrapper.get()
        )
    }

    private fun publishMetrics(force: Boolean = false) {
        val callback = onMetrics ?: return
        val nowMs = SystemClock.uptimeMillis()
        while (true) {
            val previous = lastMetricsPublishedAtMs.get()
            if (!force && previous > 0L &&
                nowMs - previous < METRICS_PUBLISH_INTERVAL_MS
            ) return
            if (lastMetricsPublishedAtMs.compareAndSet(previous, nowMs)) break
        }
        runCatching { callback(metricsSnapshot()) }
    }

    fun analyze(imageProxy: ImageProxy) {
        receivedFrames.incrementAndGet()
        lastAnalyzeThreadId.set(Thread.currentThread().id)
        lastFrameWidthPx = imageProxy.width
        lastFrameHeightPx = imageProxy.height
        lastFrameFormat = imageProxy.format
        val rotationDegrees = imageProxy.imageInfo.rotationDegrees
        lastFrameRotationDegrees = rotationDegrees
        imageProxy.planes.firstOrNull()?.let { plane ->
            lastFrameRowStride = plane.rowStride
            lastFramePixelStride = plane.pixelStride
        }
        publishMetrics()
        if (closed.get() || taskFailed.get()) {
            imageProxy.close()
            return
        }

        val nowMs = SystemClock.uptimeMillis()
        val minimumIntervalMs = minimumInferenceIntervalMs.get()
        val lastAcceptedMs = lastAcceptedFrameMs.get()
        if (minimumIntervalMs > 0L && lastAcceptedMs > 0L &&
            nowMs - lastAcceptedMs < minimumIntervalMs
        ) {
            droppedIntervalFrames.incrementAndGet()
            publishMetrics()
            imageProxy.close()
            return
        }
        if (!processing.compareAndSet(false, true)) {
            droppedBusyFrames.incrementAndGet()
            publishMetrics()
            imageProxy.close()
            return
        }

        lastAcceptedFrameMs.set(nowMs)
        val startedAtNanos = SystemClock.elapsedRealtimeNanos()
        inFlightStartedAtNanos.set(startedAtNanos)
        inFlightSourceWidth.set(imageProxy.width.toLong())
        inFlightSourceHeight.set(imageProxy.height.toLong())
        inFlightRotationDegrees.set(rotationDegrees.toLong())

        var requestTicket: InFlightFrameGate.Ticket<MPImage>? = null
        try {
            val source = copyAndReleaseCameraFrame(release = { imageProxy.close() }) {
                copyRgbaFrame(imageProxy)
            }
            // Only our own bitmap is used past this point; let CameraX recycle its
            // source buffer while this thread prepares and submits inference.
            updateFrameSignalMetrics(source)
            val transform = drawModelInput(
                source = source,
                rotationDegrees = rotationDegrees,
                mirror = mirrorFrontCamera
            )
            inFlightTransform.set(transform)

            // This MPImage is a wrapper over the controller-owned, reusable modelBitmap.
            // MPImage.close() recycles its BitmapImageContainer's Bitmap, so the wrapper must
            // remain borrowed: closing it here would recycle the bitmap reused by later frames.
            val requestImage = BitmapImageBuilder(checkNotNull(modelBitmap)).build()
            val timestampMs = nextMonotonicTimestamp()
            requestTicket = requestGate.begin(requestImage, timestampMs)
            check(requestTicket != null) { "A previous MediaPipe frame is still active." }

            val preprocessingNanos =
                (SystemClock.elapsedRealtimeNanos() - startedAtNanos).coerceAtLeast(0L)
            val preprocessingMs = preprocessingNanos / NANOS_PER_MILLISECOND
            inFlightPreprocessingMs.set(preprocessingMs)
            lastPreprocessingMs.set(preprocessingMs)
            totalPreprocessingNanos.addAndGet(preprocessingNanos)
            preprocessingSamples.incrementAndGet()

            submittedFrames.incrementAndGet()
            publishMetrics()
            landmarker.detectAsync(requestImage, timestampMs)
        } catch (error: Exception) {
            val ticket = requestTicket
            if (ticket != null) {
                // A callback may already have completed the request while detectAsync returns.
                // Only its owner is allowed to release the shared processing state.
                if (requestGate.finish(ticket)) {
                    // The callback owns normal completion; this branch owns a synchronous
                    // detectAsync() failure before a callback took responsibility. Do not
                    // close the MPImage wrapper: it borrows the reusable modelBitmap.
                    resetInFlightState()
                }
            } else {
                // Preprocessing failed before this frame acquired a request ticket.
                // An unexpected occupied gate means the task cannot be safely reused.
                val unexpected = requestGate.cancel()
                // These tickets hold borrowed MPImage wrappers over modelBitmap. Never close
                // them individually; closing one recycles the bitmap shared by future frames.
                if (unexpected != null) taskFailed.set(true)
                resetInFlightState()
            }
            publishMetrics(force = true)
            Log.e(TAG, "Could not process camera frame", error)
            onError(error.message ?: "MediaPipe could not process the camera frame.")
        }
    }

    /**
     * Packs CameraX's possibly padded RGBA rows into a reusable direct buffer and copies them
     * into a persistent bitmap. No full-frame ByteArray or Bitmap is allocated per accepted frame.
     */
    private fun copyRgbaFrame(image: ImageProxy): Bitmap {
        require(image.planes.isNotEmpty()) { "CameraX returned a frame without image planes." }
        val plane = image.planes[0]
        require(plane.pixelStride == BYTES_PER_PIXEL) {
            "Expected RGBA_8888 frames; received pixel stride " + plane.pixelStride + "."
        }

        val width = image.width
        val height = image.height
        require(width > 0 && height > 0) { "CameraX returned an empty frame." }
        val rowBytes = width * BYTES_PER_PIXEL
        val requiredBytes = rowBytes * height

        if (sourceBitmap == null || sourceWidth != width || sourceHeight != height) {
            sourceBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            sourceWidth = width
            sourceHeight = height
            packedPixels = null
        }

        val bitmap = checkNotNull(sourceBitmap)
        val input = plane.buffer.duplicate()
        val initialPosition = input.position()
        if (plane.rowStride == rowBytes && input.remaining() >= requiredBytes) {
            // CameraX's common tightly packed RGBA path needs no intermediate row
            // buffer or direct-buffer repack. The duplicate keeps ImageProxy's buffer
            // position untouched while Bitmap copies the exact pixel payload.
            input.limit(initialPosition + requiredBytes)
            bitmap.copyPixelsFromBuffer(input)
        } else {
            // Bulk-copy directly from the duplicated plane into the reusable packed buffer.
            if (packedPixels == null || packedPixels?.capacity() != requiredBytes) {
                packedPixels = ByteBuffer.allocateDirect(requiredBytes)
            }
            val packed = checkNotNull(packedPixels)
            PaddedRgbaRows.pack(input, packed, rowBytes, plane.rowStride, height)
            bitmap.copyPixelsFromBuffer(packed)
        }
        return bitmap
    }


    /**
     * Samples a tiny fixed grid to distinguish a live camera image from a black/frozen feed.
     * This is diagnostic-only and avoids allocating a second full-resolution image.
     */
    private fun updateFrameSignalMetrics(bitmap: Bitmap) {
        val nowMs = SystemClock.uptimeMillis()
        if (lastFrameSignalSampleAtMs > 0L &&
            nowMs - lastFrameSignalSampleAtMs < FRAME_SIGNAL_SAMPLE_INTERVAL_MS
        ) return
        lastFrameSignalSampleAtMs = nowMs

        val columns = 8
        val rows = 6
        var sum = 0.0
        var sumSquares = 0.0
        var samples = 0
        for (row in 0 until rows) {
            val y = ((row + 0.5f) * bitmap.height / rows).toInt()
                .coerceIn(0, bitmap.height - 1)
            for (column in 0 until columns) {
                val x = ((column + 0.5f) * bitmap.width / columns).toInt()
                    .coerceIn(0, bitmap.width - 1)
                val pixel = bitmap.getPixel(x, y)
                val red = (pixel shr 16) and 0xff
                val green = (pixel shr 8) and 0xff
                val blue = pixel and 0xff
                val luma = (red + green + blue) / 3.0
                sum += luma
                sumSquares += luma * luma
                samples += 1
            }
        }
        val mean = sum / samples
        val variance = (sumSquares / samples - mean * mean).coerceAtLeast(0.0)
        lastFrameLumaMean = mean.toFloat()
        lastFrameLumaStdDev = kotlin.math.sqrt(variance).toFloat()
    }

    /**
     * Rotates, mirrors, scales and letterboxes directly into one reusable model bitmap.
     * No temporary rotated bitmap, Matrix or RectF is created for every frame.
     */
    private fun drawModelInput(
        source: Bitmap,
        rotationDegrees: Int,
        mirror: Boolean
    ): HandFrameTransform {
        if (modelBitmap == null) {
            modelBitmap = Bitmap.createBitmap(
                outputWidthPx,
                outputHeightPx,
                Bitmap.Config.ARGB_8888
            )
            modelCanvas = Canvas(checkNotNull(modelBitmap))
        }
        val canvas = checkNotNull(modelCanvas)
        val rotation = normalizeCameraRotationDegrees(rotationDegrees)
        val rotatedWidth = if (rotation == 90 || rotation == 270) source.height else source.width
        val rotatedHeight = if (rotation == 90 || rotation == 270) source.width else source.height
        val scale = minOf(
            outputWidthPx.toFloat() / rotatedWidth.toFloat(),
            outputHeightPx.toFloat() / rotatedHeight.toFloat()
        )
        val contentWidth = rotatedWidth * scale
        val contentHeight = rotatedHeight * scale
        val left = (outputWidthPx - contentWidth) / 2f
        val top = (outputHeightPx - contentHeight) / 2f

        canvas.drawColor(Color.BLACK)
        val saveCount = canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)

        if (mirror) {
            canvas.translate(rotatedWidth.toFloat(), 0f)
            canvas.scale(-1f, 1f)
        }

        when (rotation) {
            90 -> {
                canvas.translate(source.height.toFloat(), 0f)
                canvas.rotate(90f)
            }
            180 -> {
                canvas.translate(source.width.toFloat(), source.height.toFloat())
                canvas.rotate(180f)
            }
            270 -> {
                canvas.translate(0f, source.width.toFloat())
                canvas.rotate(270f)
            }
        }

        canvas.drawBitmap(source, 0f, 0f, bitmapPaint)
        canvas.restoreToCount(saveCount)

        return HandFrameTransform(
            leftPx = left,
            topPx = top,
            scale = scale,
            targetWidthPx = outputWidthPx,
            targetHeightPx = outputHeightPx,
            rotatedWidthPx = rotatedWidth,
            rotatedHeightPx = rotatedHeight,
            mirroredHorizontally = mirror
        )
    }

    private fun nextMonotonicTimestamp(): Long {
        while (true) {
            val previous = lastSubmittedTimestampMs.get()
            val next = maxOf(SystemClock.uptimeMillis(), previous + 1L)
            if (lastSubmittedTimestampMs.compareAndSet(previous, next)) return next
        }
    }

    private fun onResult(result: HandLandmarkerResult, input: MPImage) {
        callbackCount.incrementAndGet()
        val callbackTimestampMs = result.timestampMs()
        lastCallbackTimestampMs.set(callbackTimestampMs)
        val ticket = requestGate.currentForTimestamp(callbackTimestampMs) ?: run {
            // A cancelled/late callback must never touch metadata or the processing gate
            // belonging to a newer frame. The callback MPImage is a borrowed wrapper produced
            // from MediaPipe's IMAGE:image_out packet; do not close it because that packet can
            // wrap the same reusable Bitmap owned by this controller.
            unmatchedCallbackCount.incrementAndGet()
            publishMetrics(force = true)
            Log.w(TAG, "Ignoring unmatched MediaPipe callback timestamp=$callbackTimestampMs")
            return
        }
        matchedCallbackCount.incrementAndGet()
        lastCallbackImageWasSeparateWrapper.set(ticket.frame !== input)
        val callbackStartedNanos = SystemClock.elapsedRealtimeNanos()
        try {
            if (closed.get() || taskFailed.get() || !requestGate.isCurrent(ticket)) return
            val landmarkLists = result.landmarks()
            val handednessLists = result.handedness()
            val worldLandmarkLists = result.worldLandmarks()
            val transform = inFlightTransform.get()

            val observations = landmarkLists.mapIndexed { index, landmarks ->
                val points = landmarks.map { landmark ->
                    val mapped = transform?.toRotatedFrameNormalized(landmark.x(), landmark.y())
                    if (mapped == null) {
                        HandPoint(landmark.x(), landmark.y(), landmark.z())
                    } else {
                        HandPoint(mapped.first, mapped.second, landmark.z())
                    }
                }
                val category = handednessLists.getOrNull(index)?.firstOrNull()
                val label = category?.categoryName()?.lowercase()
                val detectedSide = when (label) {
                    "left" -> HandSide.LEFT
                    "right" -> HandSide.RIGHT
                    else -> HandSide.UNKNOWN
                }
                // Preserve the current front-camera convention after mirroring the input image.
                val side = if (mirrorFrontCamera) detectedSide.opposite() else detectedSide
                val worldPoints = worldLandmarkLists.getOrNull(index).orEmpty().map {
                    HandPoint(if (mirrorFrontCamera) -it.x() else it.x(), it.y(), it.z())
                }
                HandObservation(
                    points = points,
                    worldPoints = worldPoints,
                    observedSide = side,
                    handednessConfidence = category?.score() ?: 0f
                )
            }
            // Association happens before filtering, so result-list reordering cannot exchange
            // the two hands' filter history, stable IDs or pinch state.
            val hands = synchronized(handTrackManager) {
                handTrackManager.update(observations, callbackTimestampMs)
            }
            val resultProcessingNanos =
                (SystemClock.elapsedRealtimeNanos() - callbackStartedNanos).coerceAtLeast(0L)
            val resultProcessingMs = resultProcessingNanos / NANOS_PER_MILLISECOND
            lastResultProcessingMs.set(resultProcessingMs)
            totalResultProcessingNanos.addAndGet(resultProcessingNanos)
            resultProcessingSamples.incrementAndGet()

            val startedAtNanos = inFlightStartedAtNanos.getAndSet(0L)
            val latencyMs = if (startedAtNanos > 0L) {
                ((SystemClock.elapsedRealtimeNanos() - startedAtNanos).coerceAtLeast(0L) /
                    NANOS_PER_MILLISECOND)
            } else {
                0L
            }
            val preprocessingNanos = inFlightPreprocessingMs.getAndSet(0L) *
                NANOS_PER_MILLISECOND
            val inferenceNanos = (callbackStartedNanos - startedAtNanos - preprocessingNanos)
                .coerceAtLeast(0L)
            val inferenceMs = inferenceNanos / NANOS_PER_MILLISECOND
            lastInferenceMs.set(inferenceMs)
            totalInferenceNanos.addAndGet(inferenceNanos)
            inferenceSamples.incrementAndGet()
            val sourceWidth = inFlightSourceWidth.getAndSet(0L).toInt()
            val sourceHeight = inFlightSourceHeight.getAndSet(0L).toInt()
            val preprocessingMs = preprocessingNanos / NANOS_PER_MILLISECOND

            if (closed.get() || taskFailed.get() || !requestGate.isCurrent(ticket)) return
            if (landmarkLists.size >= 2) rawTwoHandResults.incrementAndGet()
            else if (landmarkLists.size == 1) rawOneHandResults.incrementAndGet()
            if (hands.size >= 2) trackedTwoHandResults.incrementAndGet()
            completedFrames.incrementAndGet()
            publishMetrics()
            val completedFrame = HandTrackingFrame(
                timestampMs = callbackTimestampMs,
                hands = hands,
                pipelineLatencyMs = latencyMs,
                sourceWidthPx = sourceWidth,
                sourceHeightPx = sourceHeight,
                inputWidthPx = outputWidthPx,
                inputHeightPx = outputHeightPx,
                preprocessingLatencyMs = preprocessingMs,
                analyzerIngressElapsedRealtimeNanos = startedAtNanos
            )
            val sourceCallback = onFrameWithSource
            if (sourceCallback == null || !shouldCaptureSourceFrame(completedFrame)) {
                onFrame(completedFrame)
            } else {
                // The analyzer is still gated while this callback runs. Snapshot into one
                // reusable ARGB array, then let the consumer copy it before returning.
                try {
                    val requiredPixels = sourceWidth.toLong() * sourceHeight.toLong()
                    check(requiredPixels in 1..Int.MAX_VALUE.toLong()) {
                        "Camera frame dimensions exceed the refinement buffer limit."
                    }
                    val pixelCount = requiredPixels.toInt()
                    if (sourceArgbSnapshot.size != pixelCount) {
                        sourceArgbSnapshot = IntArray(pixelCount)
                    }
                    checkNotNull(sourceBitmap).getPixels(
                        sourceArgbSnapshot, 0, sourceWidth, 0, 0, sourceWidth, sourceHeight
                    )
                    sourceCallback(
                        completedFrame,
                        sourceArgbSnapshot,
                        sourceWidth,
                        sourceHeight,
                        inFlightRotationDegrees.get().toInt()
                    )
                } catch (error: Exception) {
                    Log.w(TAG, "Could not expose source pixels for RTMPose; keeping MediaPipe frame", error)
                    onFrame(completedFrame)
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Could not convert MediaPipe landmarks", error)
            onError(error.message ?: "Could not read hand landmarks.")
        } finally {
            // Both `ticket.frame` and `input` are borrowed MPImage wrappers. MediaPipe's
            // HandLandmarker adapter creates `input` with BitmapImageBuilder around the
            // IMAGE:image_out packet bitmap; it may be the same Bitmap as modelBitmap.
            // MPImage.close() calls Bitmap.recycle(), so neither wrapper may be closed here.
            if (requestGate.finish(ticket)) {
                resetInFlightState()
                publishMetrics(force = true)
            }
        }
    }

    private fun onTaskError(error: RuntimeException) {
        if (!taskFailed.compareAndSet(false, true)) return
        // Retire the in-flight ticket without closing its borrowed MPImage wrapper. The
        // backing bitmap is controller-owned and remains reusable until the task is closed.
        requestGate.cancel()
        synchronized(handTrackManager) { handTrackManager.reset() }
        resetInFlightState()
        publishMetrics(force = true)
        if (!closed.get()) {
            Log.e(TAG, "MediaPipe task error", error)
            onError(error.message ?: "MediaPipe reported an unknown error.")
        }
    }

    private fun resetInFlightState() {
        inFlightTransform.set(null)
        inFlightStartedAtNanos.set(0L)
        inFlightSourceWidth.set(0L)
        inFlightSourceHeight.set(0L)
        inFlightRotationDegrees.set(0L)
        inFlightPreprocessingMs.set(0L)
        processing.set(false)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return

        val releaseResources = Runnable {
            // Cancel bookkeeping only. The ticket's MPImage wraps our reusable modelBitmap;
            // MPImage.close() would recycle it before all MediaPipe graph work has drained.
            requestGate.cancel()
            resetInFlightState()
            handTrackManager.reset()
            runCatching { landmarker.close() }
                .onFailure { Log.e(TAG, "Could not close MediaPipe task on its owner thread", it) }
            // Drop our references only after the graph has been closed on its owner thread.
            // Do not call MPImage.close(): its BitmapImageContainer recycles the shared bitmap.
            sourceBitmap = null
            sourceArgbSnapshot = IntArray(0)
            modelBitmap = null
            modelCanvas = null
            packedPixels = null
        }

        val executor = ownerExecutor
        if (Thread.currentThread().id == taskCreationThreadId) {
            releaseResources.run()
            return
        }

        // GPU delegates keep EGL resources bound to their creation thread. Close them
        // on the same CameraX executor as construction and detectAsync.
        val future = runCatching { executor.submit(releaseResources) }.getOrNull()
        if (future == null) {
            Log.w(TAG, "MediaPipe owner executor is unavailable; closing task on caller thread")
            releaseResources.run()
        } else {
            runCatching { future.get() }
                .onFailure { Log.e(TAG, "MediaPipe owner-thread cleanup failed", it) }
        }
    }

    private companion object {
        const val TAG = "QuestPhoneXR.Hands"
        const val DEFAULT_OUTPUT_WIDTH_PX = 480
        const val DEFAULT_OUTPUT_HEIGHT_PX = 360
        const val MAX_OUTPUT_WIDTH_PX = 1920
        const val MAX_OUTPUT_HEIGHT_PX = 1440
        const val MODEL_ASSET = "hand_landmarker.task"
        const val MAX_HANDS = 2
        // Slightly more permissive than the demo defaults: mobile front cameras,
        // partial hand rotation and lower light otherwise cause avoidable dropouts.
        const val DETECTION_CONFIDENCE = 0.40f
        const val PRESENCE_CONFIDENCE = 0.40f
        const val TRACKING_CONFIDENCE = 0.45f
        const val BYTES_PER_PIXEL = 4
        const val NANOS_PER_MILLISECOND = 1_000_000L
        const val METRICS_PUBLISH_INTERVAL_MS = 250L
        const val FRAME_SIGNAL_SAMPLE_INTERVAL_MS = 1_000L
    }
}
