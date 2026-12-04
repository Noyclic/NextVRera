package com.noyclic.questphonexr.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtmposeLiteRtHandLandmarkEstimatorTest {

    @Test
    fun connectsIndependentPalmDetectorToTwoSequentialRtmposeHandPasses() {
        val engine = FakeEngine()
        val estimator = RtmposeLiteRtHandLandmarkEstimator(engine)
        val detections = listOf(
            LiteRtPalmRegion(0.25f, 0.50f, 0.18f, 0.30f, confidence = 0.91f),
            LiteRtPalmRegion(0.75f, 0.50f, 0.18f, 0.30f, confidence = 0.88f)
        )
        val tracker = LiteRtStandaloneTracker(
            palmDetector = LiteRtPalmDetector {
                LiteRtPalmDetectionBatch(detections, inferenceLatencyMs = 4L)
            },
            landmarkEstimator = estimator,
            detectorIntervalFrames = 1
        )
        val pixels = IntArray(640 * 480) { 0xff778899.toInt() }

        val first = tracker.process(LiteRtCameraFrame(100L, 640, 480, pixels))
        assertEquals(2, first.hands.size)
        assertEquals(2, engine.submissions)
        assertEquals(21, first.hands[0].points.size)
        assertEquals(21, first.hands[1].points.size)
        assertTrue(first.hands.all { it.trackingId > 0L })
        assertTrue(first.hands.all { it.side == HandSide.UNKNOWN })
        assertTrue(first.hands.all { it.worldPoints.isEmpty() })
        assertEquals(0.91f, engine.confidences[0], 0.0001f)
        assertEquals(0.88f, engine.confidences[1], 0.0001f)

        val idsBefore = first.hands.map { it.trackingId }
        val second = tracker.process(LiteRtCameraFrame(116L, 640, 480, pixels))
        assertEquals(2, second.hands.size)
        assertEquals(idsBefore, second.hands.map { it.trackingId })
        assertEquals(4, engine.submissions)
    }

    @Test
    fun rejectsInvalidRegionAndMalformedOrFailedInferenceWithoutFabricatingHand() {
        val engine = FakeEngine(failInference = true)
        val estimator = RtmposeLiteRtHandLandmarkEstimator(engine)
        val frame = LiteRtCameraFrame(10L, 640, 480, IntArray(640 * 480))
        assertNull(estimator.estimate(
            frame,
            LiteRtPalmRegion(0.5f, 0.5f, 0.2f, 0.2f, confidence = 0.9f)
        ))
        assertEquals(1, engine.submissions)

        // LiteRtPalmRegion validates its own invariants at construction, so malformed
        // detector output cannot reach the estimator as an invalid region instance.
        var invalidRegionRejected = false
        try {
            LiteRtPalmRegion(Float.NaN, 0.5f, 0.2f, 0.2f, confidence = 0.9f)
        } catch (_: IllegalArgumentException) {
            invalidRegionRejected = true
        }
        assertTrue(invalidRegionRejected)
    }

    @Test
    fun returnsNullWhenInferenceDoesNotCompleteBeforeDeadline() {
        val engine = FakeEngine(holdCallback = true)
        val estimator = RtmposeLiteRtHandLandmarkEstimator(
            engine = engine,
            inferenceTimeoutMs = 5L
        )
        val result = estimator.estimate(
            LiteRtCameraFrame(20L, 320, 240, IntArray(320 * 240)),
            LiteRtPalmRegion(0.5f, 0.5f, 0.25f, 0.35f, confidence = 0.9f)
        )
        assertNull(result)
        assertEquals(1, engine.submissions)
        // The outstanding engine lease is deliberately not discarded on timeout:
        // its eventual callback remains responsible for releasing it.
        assertEquals(0, engine.discardedLeases)
    }

    @Test
    fun appliesCameraRotationAndKeepsCropInsideRotatedFrame() {
        val engine = FakeEngine()
        val estimator = RtmposeLiteRtHandLandmarkEstimator(
            engine = engine,
            sourceRotationDegrees = 90
        )
        val prediction = estimator.estimate(
            LiteRtCameraFrame(30L, 640, 480, IntArray(640 * 480) { 0xff102030.toInt() }),
            LiteRtPalmRegion(0.5f, 0.5f, 0.20f, 0.30f, confidence = 0.95f)
        )
        assertNotNull(prediction)
        val crop = engine.lastCrop!!
        assertEquals(480, crop.sourceWidthPx)
        assertEquals(640, crop.sourceHeightPx)
        assertTrue(crop.leftPx >= 0 && crop.topPx >= 0)
        assertTrue(crop.leftPx + crop.sizePx <= 480)
        assertTrue(crop.topPx + crop.sizePx <= 640)
    }

    private class FakeEngine(
        private val failInference: Boolean = false,
        private val holdCallback: Boolean = false
    ) : RtmposeHandInferenceEngine {
        private var leased = false
        var submissions = 0
        var discardedLeases = 0
        val confidences = mutableListOf<Float>()
        var lastCrop: HandRoiCrop? = null

        override fun acquireInputBuffer(): FloatArray? {
            if (leased) return null
            leased = true
            return FloatArray(RtmposeLiteRtRunner.INPUT_ELEMENT_COUNT)
        }

        override fun discardInputBuffer() {
            if (leased) discardedLeases += 1
            leased = false
        }

        override fun submit(
            crop: HandRoiCrop,
            frameTimestampMs: Long,
            roiConfidence: Float,
            callback: (Result<RtmposeInferenceResult>) -> Unit
        ) {
            submissions += 1
            lastCrop = crop
            confidences += roiConfidence
            if (holdCallback) return
            leased = false
            if (failInference) {
                callback(Result.failure(IllegalStateException("synthetic inference failure")))
                return
            }
            val values = FloatArray(21 * 512)
            val decoded = RtmposeHandOutputDecoder.decode(
                outputs = RtmposeHandSimccTensors(
                    LiteRtFloatTensor(intArrayOf(1, 21, 512), values),
                    LiteRtFloatTensor(intArrayOf(1, 21, 512), values.copyOf())
                ),
                crop = crop,
                frameTimestampMs = frameTimestampMs,
                roiConfidence = roiConfidence
            )
            callback(Result.success(RtmposeInferenceResult(decoded, 7L)))
        }
    }
}
