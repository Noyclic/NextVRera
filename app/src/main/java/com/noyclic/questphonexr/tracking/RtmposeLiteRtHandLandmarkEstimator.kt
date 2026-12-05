package com.noyclic.questphonexr.tracking

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil

/**
 * Synchronous camera-worker adapter from the standalone palm detector to the asynchronous
 * RTMPose LiteRT engine. One detected palm produces one RTMPose call and one 21-point result.
 *
 * LiteRtStandaloneTracker owns two-hand association, stable IDs, missed-frame handling and
 * pinch state. No MediaPipe observations enter this adapter. Never call estimate() on the UI
 * thread: it waits briefly for the LiteRT worker to finish.
 *
 * A timeout drops this observation but does not cancel queued inference. The engine retains
 * its input lease until its callback completes, preventing scratch-buffer reuse races.
 */
class RtmposeLiteRtHandLandmarkEstimator(
    private val engine: RtmposeHandInferenceEngine,
    private val sourceRotationDegrees: Int = 0,
    private val cropPaddingFactor: Float = DEFAULT_CROP_PADDING_FACTOR,
    private val minimumCropPx: Int = HandRoiCrop.DEFAULT_MINIMUM_CROP_PX,
    private val inferenceTimeoutMs: Long = DEFAULT_INFERENCE_TIMEOUT_MS
) : LiteRtHandLandmarkEstimator {

    private val closed = AtomicBoolean(false)

    init {
        require(cropPaddingFactor.isFinite() && cropPaddingFactor in 1f..3f)
        require(minimumCropPx > 0)
        require(inferenceTimeoutMs in 1L..5_000L)
        require(normalizeRightAngleRotation(sourceRotationDegrees) != null) {
            "RTMPose source rotation must be a right angle."
        }
    }

    override fun estimate(
        frame: LiteRtCameraFrame,
        region: LiteRtPalmRegion
    ): LiteRtHandLandmarkPrediction? {
        if (closed.get()) return null
        val rotation = normalizeRightAngleRotation(sourceRotationDegrees) ?: return null
        val rotatedWidth = if (rotation == 90 || rotation == 270) frame.heightPx else frame.widthPx
        val rotatedHeight = if (rotation == 90 || rotation == 270) frame.widthPx else frame.heightPx
        val crop = createCrop(region, rotatedWidth, rotatedHeight) ?: return null
        val input = engine.acquireInputBuffer() ?: return null
        val preprocessingStarted = System.nanoTime()
        val prepared = HandRoiRgbPreprocessor.writeRtmposeImageNetNchwFloat(
            sourceArgb = frame.argbPixels,
            crop = crop,
            outputSizePx = RtmposeLiteRtRunner.INPUT_SIZE_PX,
            destinationNchw = input,
            sourceRotationDegrees = rotation
        )
        val preprocessingLatencyMs =
            ((System.nanoTime() - preprocessingStarted) / NANOS_PER_MILLISECOND)
                .coerceAtLeast(0L)
        if (!prepared) {
            engine.discardInputBuffer()
            return null
        }

        val completed = CountDownLatch(1)
        val result = AtomicReference<Result<RtmposeInferenceResult>?>(null)
        try {
            engine.submit(
                crop = crop,
                frameTimestampMs = frame.timestampMs,
                roiConfidence = region.confidence
            ) {
                result.set(it)
                completed.countDown()
            }
        } catch (_: Exception) {
            engine.discardInputBuffer()
            return null
        }

        try {
            if (!completed.await(inferenceTimeoutMs, TimeUnit.MILLISECONDS)) return null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        if (closed.get()) return null
        val inference = result.get()?.getOrNull() ?: return null
        val decoded = inference.decoded as? RtmposeHandDecodeResult.Success ?: return null
        val points = decoded.frame.hands.singleOrNull()?.points ?: return null
        if (points.size != LiteRtStandaloneTracker.LANDMARK_COUNT ||
            points.any {
                !it.x.isFinite() || !it.y.isFinite() || !it.z.isFinite() ||
                    it.x !in 0f..1f || it.y !in 0f..1f
            }
        ) return null

        return LiteRtHandLandmarkPrediction(
            points = points,
            presenceScore = decoded.qualityScore,
            side = HandSide.UNKNOWN,
            worldPoints = emptyList(),
            preprocessingLatencyMs = preprocessingLatencyMs,
            inferenceLatencyMs = inference.endToEndInferenceLatencyMs
        )
    }

    fun close() {
        closed.set(true)
    }

    private fun createCrop(
        region: LiteRtPalmRegion,
        sourceWidthPx: Int,
        sourceHeightPx: Int
    ): HandRoiCrop? {
        if (sourceWidthPx <= 0 || sourceHeightPx <= 0 ||
            !region.centerX.isFinite() || !region.centerY.isFinite() ||
            !region.width.isFinite() || !region.height.isFinite() ||
            region.centerX !in 0f..1f || region.centerY !in 0f..1f ||
            region.width <= 0f || region.height <= 0f
        ) return null

        val requestedSize = ceil(
            maxOf(region.width * sourceWidthPx, region.height * sourceHeightPx) *
                cropPaddingFactor
        ).toInt()
        val maximumSize = minOf(sourceWidthPx, sourceHeightPx)
        val size = requestedSize.coerceAtLeast(minimumCropPx).coerceAtMost(maximumSize)
        if (size <= 0) return null
        val centerX = region.centerX * sourceWidthPx
        val centerY = region.centerY * sourceHeightPx
        val left = (centerX - size * 0.5f).toInt().coerceIn(0, sourceWidthPx - size)
        val top = (centerY - size * 0.5f).toInt().coerceIn(0, sourceHeightPx - size)
        return HandRoiCrop(left, top, size, sourceWidthPx, sourceHeightPx)
    }

    companion object {
        const val DEFAULT_CROP_PADDING_FACTOR = 1.6f
        const val DEFAULT_INFERENCE_TIMEOUT_MS = 250L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
