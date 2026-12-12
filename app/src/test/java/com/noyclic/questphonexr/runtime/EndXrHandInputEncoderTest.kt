package com.noyclic.questphonexr.runtime

import com.noyclic.questphonexr.tracking.HandPoint
import com.noyclic.questphonexr.tracking.HandSide
import com.noyclic.questphonexr.tracking.HandTrackingFrame
import com.noyclic.questphonexr.tracking.TrackedHand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EndXrHandInputEncoderTest {
    @Before
    fun resetState() {
        EndXrHandInputEncoder.encode(HandTrackingFrame(0L, emptyList()))
    }

    @Test
    fun encodesIndependentLeftAndRightApproximatePalmPoses() {
        val left = trackedHand(HandSide.LEFT, centerX = 0.5f)
        val right = trackedHand(HandSide.RIGHT, centerX = 0.75f)

        val encoded = EndXrHandInputEncoder.encode(
            HandTrackingFrame(1L, listOf(left, right))
        )

        assertTrue(encoded.leftPose.active)
        assertTrue(encoded.rightPose.active)
        assertTrue(encoded.leftJoints.active)
        assertTrue(encoded.rightJoints.active)
        assertEquals(EndXrHandJointSample.FLOAT_COUNT, encoded.leftJoints.values.size)
        assertEquals(EndXrHandJointSample.BLOB_SIZE, encoded.leftJoints.toBlob().size)
        val restored = EndXrHandJointSample.fromBlob(encoded.leftJoints.toBlob())
        assertTrue(restored.active)
        assertEquals(encoded.leftJoints.values.toList(), restored.values.toList())
        val estimatedDistance = 2.55f * 0.18f / 0.20f
        val expectedLeftX = (0.4875f - 0.5f) * estimatedDistance * 2.4f
        assertEquals(expectedLeftX, encoded.leftPose.x, 0.002f)
        assertTrue(encoded.rightPose.x > encoded.leftPose.x)
        assertTrue(encoded.leftPose.z < -0.25f)
        assertTrue(encoded.leftPose.z >= -6f)
        assertQuaternionNormalized(encoded.leftPose)
        assertQuaternionNormalized(encoded.rightPose)
    }

    @Test
    fun smoothsEstimatedPalmTranslationWithoutChangingRawPinchInput() {
        val firstHand = trackedHand(HandSide.LEFT, centerX = 0.5f).copy(trackingId = 42L)
        val movedHand = trackedHand(HandSide.LEFT, centerX = 0.70f).copy(
            trackingId = 42L,
            pinchStrength = 0.91f,
            isPinching = true
        )

        EndXrHandInputEncoder.encode(HandTrackingFrame(100L, listOf(firstHand)))
        val moved = EndXrHandInputEncoder.encode(HandTrackingFrame(116L, listOf(movedHand)))

        val rawImageCenterX = 0.70f - 0.0125f
        val estimatedDistance = 2.55f * 0.18f / 0.20f
        val unsmoothedX = (rawImageCenterX - 0.5f) * estimatedDistance * 2.4f

        assertTrue("palm root should be smoothed on the camera plane", moved.leftPose.x < unsmoothedX)
        assertEquals("raw pinch strength must not be delayed by root smoothing",
            0.91f, moved.leftRow[1], 0.0001f)
        assertTrue(moved.leftRow[0] == 1f)
        assertTrue(moved.leftRow[1] > 0.8f)
    }

    @Test
    fun reusesEncodedPoseForDuplicateCameraSampleButKeepsGestureRowFresh() {
        val firstHand = trackedHand(HandSide.LEFT, 0.5f).copy(
            trackingId = 42L,
            rawTimestampMs = 100L,
            pinchStrength = 0.93f,
            isPinching = true
        )
        val first = EndXrHandInputEncoder.encode(
            HandTrackingFrame(100L, listOf(firstHand))
        )

        // A short detector miss may return the last raw landmark timestamp,
        // while the tracking manager has already released the pinch state.
        val repeatedHand = trackedHand(HandSide.LEFT, 0.78f).copy(
            trackingId = 42L,
            rawTimestampMs = 100L,
            pinchStrength = 0f,
            isPinching = false
        )
        val repeated = EndXrHandInputEncoder.encode(
            HandTrackingFrame(116L, listOf(repeatedHand))
        )

        assertEquals(first.leftPose, repeated.leftPose)
        assertEquals(first.leftJoints.values.toList(), repeated.leftJoints.values.toList())
        assertEquals(0f, repeated.leftRow[1], 0.0001f)
        assertFalse(repeated.leftRow[1] > 0f)
    }

    @Test
    fun expiresDuplicateCameraSampleAfterReacquisitionWindow() {
        val firstHand = trackedHand(HandSide.LEFT, 0.5f).copy(
            trackingId = 7L,
            rawTimestampMs = 100L
        )
        val first = EndXrHandInputEncoder.encode(
            HandTrackingFrame(100L, listOf(firstHand))
        )
        assertTrue(first.leftPose.active)

        val stale = EndXrHandInputEncoder.encode(
            HandTrackingFrame(241L, listOf(firstHand))
        )
        assertFalse(stale.leftPose.active)
        assertFalse(stale.leftJoints.active)

        // A repeated stale timestamp stays expired; it must not be reprocessed
        // merely because the first expiry cleared the active filter state.
        val stillStale = EndXrHandInputEncoder.encode(
            HandTrackingFrame(250L, listOf(firstHand))
        )
        assertFalse(stillStale.leftPose.active)
        assertFalse(stillStale.leftJoints.active)

        val reacquiredHand = firstHand.copy(rawTimestampMs = 260L)
        val reacquired = EndXrHandInputEncoder.encode(
            HandTrackingFrame(260L, listOf(reacquiredHand))
        )
        assertTrue(reacquired.leftPose.active)
        assertTrue(reacquired.leftJoints.active)
    }

    @Test
    fun endXrSkeletonUsesRawMediaPipeWorldLandmarksNotRenderSmoothedPoints() {
        val baseline = trackedHand(HandSide.LEFT, centerX = 0.5f)
        val shiftedRawWorld = baseline.worldPoints.toMutableList().also {
            it[8] = HandPoint(it[8].x + 0.018f, it[8].y, it[8].z)
        }
        val rawObservation = baseline.copy(
            rawWorldPoints = shiftedRawWorld,
            rawTimestampMs = 100L
        )

        val encoded = EndXrHandInputEncoder.encode(
            HandTrackingFrame(100L, listOf(rawObservation))
        )

        // OpenXR index fingertip is joint 10; X is the first local position value.
        val fingertipX = encoded.leftJoints.values[10 * EndXrHandJointSample.FLOATS_PER_JOINT]
        assertTrue("fresh raw tip observation must reach the kinematic filter", kotlin.math.abs(fingertipX) > 0.0001f)
    }

    @Test
    fun refusesPoseWhenMetricPalmBasisIsDegenerateOrWorldLandmarksAreMissing() {
        val missingWorld = trackedHand(HandSide.LEFT, centerX = 0.5f).copy(
            worldPoints = emptyList(),
            rawWorldPoints = emptyList()
        )
        val degenerateWorld = List(21) { HandPoint(0f, 0f, 0f) }
        val degenerate = trackedHand(HandSide.RIGHT, centerX = 0.5f).copy(
            worldPoints = degenerateWorld,
            rawWorldPoints = degenerateWorld
        )

        val encoded = EndXrHandInputEncoder.encode(
            HandTrackingFrame(2L, listOf(missingWorld, degenerate))
        )

        assertEquals(EndXrHandPoseSample.EMPTY, encoded.leftPose)
        assertEquals(EndXrHandPoseSample.EMPTY, encoded.rightPose)
    }

    @Test
    fun noTrackedHandsClearsBothEstimatedPoses() {
        val first = EndXrHandInputEncoder.encode(
            HandTrackingFrame(3L, listOf(trackedHand(HandSide.LEFT, 0.5f)))
        )
        assertTrue(first.leftPose.active)

        val lost = EndXrHandInputEncoder.encode(HandTrackingFrame(4L, emptyList()))
        assertFalse(lost.leftPose.active)
        assertFalse(lost.rightPose.active)
        assertFalse(lost.leftJoints.active)
        assertFalse(lost.rightJoints.active)
    }

    @Test
    fun mapsCameraPinchAndPowerGripIntoControllerActionRows() {
        val pinching = trackedHand(HandSide.LEFT, centerX = 0.5f).copy(
            pinchStrength = 0.83f,
            isPinching = true
        )
        val gripping = trackedHand(HandSide.RIGHT, centerX = 0.75f).copy(
            worldPoints = curledWorldPoints(3)
        )
        val encoded = EndXrHandInputEncoder.encode(HandTrackingFrame(5L, listOf(pinching, gripping)))

        assertEquals(6, encoded.leftRow.size)
        assertEquals(6, encoded.rightRow.size)
        assertEquals(1f, encoded.leftRow[0], 0f)
        assertEquals(0.83f, encoded.leftRow[1], 0.0001f)
        assertEquals(0f, encoded.leftRow[2], 0f)
        assertEquals(1f, encoded.rightRow[0], 0f)
        assertEquals(0f, encoded.rightRow[1], 0f)
        assertTrue("power grip must produce a strong but analog grasp value",
            encoded.rightRow[2] in 0.75f..0.90f)
        assertEquals(0f, encoded.leftRow[3], 0f)
        assertEquals(0f, encoded.leftRow[4], 0f)
        assertEquals(0f, encoded.leftRow[5], 0f)
    }

    @Test
    fun encodesContinuousGraspStrengthForOpenPartialAndClosedHands() {
        val openWorld = straightWorldPoints()
        val partialWorld = curledWorldPoints(2)
        val closedWorld = curledWorldPoints(4)

        val open = trackedHand(HandSide.LEFT, 0.5f).copy(
            worldPoints = openWorld,
            rawWorldPoints = openWorld
        )
        val partial = trackedHand(HandSide.LEFT, 0.5f).copy(
            worldPoints = partialWorld,
            rawWorldPoints = partialWorld
        )
        val closed = trackedHand(HandSide.LEFT, 0.5f).copy(
            worldPoints = closedWorld,
            rawWorldPoints = closedWorld
        )

        val openValue = EndXrHandInputEncoder.encode(
            HandTrackingFrame(10L, listOf(open))
        ).leftRow[2]
        val partialValue = EndXrHandInputEncoder.encode(
            HandTrackingFrame(20L, listOf(partial))
        ).leftRow[2]
        val closedValue = EndXrHandInputEncoder.encode(
            HandTrackingFrame(30L, listOf(closed))
        ).leftRow[2]

        assertTrue("an extended hand should have little grasp closure", openValue < 0.10f)
        assertTrue("a partially curled hand should have an intermediate grasp value",
            partialValue > openValue + 0.20f && partialValue < 0.95f)
        assertTrue("a closed fist should approach full grasp closure", closedValue > partialValue)
        assertTrue(closedValue <= 1.0f)
    }

    @Test
    fun duplicateSideDuringOcclusionCannotStealTheOtherHandsPoseOrTrigger() {
        val left = trackedHand(HandSide.LEFT, 0.30f).copy(
            trackingId = 11L, rawTimestampMs = 100L
        )
        val right = trackedHand(HandSide.RIGHT, 0.71f).copy(
            trackingId = 29L, rawTimestampMs = 100L,
            pinchStrength = 0.9f, isPinching = true
        )
        val initial = EndXrHandInputEncoder.encode(HandTrackingFrame(100L, listOf(left, right)))
        val wronglyLabeledRight = right.copy(side = HandSide.LEFT, rawTimestampMs = 155L)
        val occluded = EndXrHandInputEncoder.encode(
            HandTrackingFrame(155L, listOf(left, wronglyLabeledRight))
        )
        val reordered = EndXrHandInputEncoder.encode(
            HandTrackingFrame(170L, listOf(wronglyLabeledRight, left))
        )
        for (frame in listOf(occluded, reordered)) {
            assertEquals(initial.leftPose, frame.leftPose)
            assertEquals(0f, frame.leftRow[1], 0f)
            assertFalse(frame.rightPose.active)
            assertEquals(0f, frame.rightRow[0], 0f)
        }

        val recovered = EndXrHandInputEncoder.encode(HandTrackingFrame(185L, listOf(
            right.copy(rawTimestampMs = 185L), left.copy(rawTimestampMs = 185L)
        )))
        assertTrue(recovered.leftPose.active)
        assertTrue(recovered.rightPose.active)
        assertTrue(recovered.leftPose.x < recovered.rightPose.x)
        assertEquals(0.9f, recovered.rightRow[1], 0f)
    }

    @Test
    fun ambiguousSlotWithoutIncumbentStaysNeutralUntilItHasOneCandidate() {
        val first = trackedHand(HandSide.LEFT, 0.3f).copy(trackingId = 14L)
        val second = trackedHand(HandSide.LEFT, 0.7f).copy(trackingId = 15L)
        for ((time, hands) in listOf(100L to listOf(first, second), 120L to listOf(second, first))) {
            val encoded = EndXrHandInputEncoder.encode(HandTrackingFrame(time, hands))
            assertFalse(encoded.leftPose.active)
            assertEquals(0f, encoded.leftRow[0], 0f)
        }
        val alone = EndXrHandInputEncoder.encode(HandTrackingFrame(140L, listOf(second)))
        assertTrue(alone.leftPose.active)
        assertEquals(1f, alone.leftRow[0], 0f)
    }

    @Test
    fun expiredIncumbentCannotPassItsSideToAnAmbiguousFreshSample() {
        val left = trackedHand(HandSide.LEFT, 0.3f).copy(
            trackingId = 11L, rawTimestampMs = 100L, pinchStrength = 0.9f
        )
        val right = trackedHand(HandSide.RIGHT, 0.71f).copy(
            trackingId = 29L, rawTimestampMs = 100L
        )
        EndXrHandInputEncoder.encode(HandTrackingFrame(100L, listOf(left, right)))
        val expired = EndXrHandInputEncoder.encode(HandTrackingFrame(241L, listOf(
            left, right.copy(side = HandSide.LEFT, rawTimestampMs = 241L)
        )))
        assertFalse(expired.leftPose.active)
        assertFalse(expired.rightPose.active)
        assertEquals(0f, expired.leftRow[0], 0f)
        assertEquals(0f, expired.leftRow[1], 0f)
    }

    @Test
    fun replacementIdStartsWithItsOwnDepthEvenWhenSlotNeverWentMissing() {
        val near = trackedHand(HandSide.LEFT, 0.5f).copy(trackingId = 9L, rawTimestampMs = 100L)
        val farPoints = near.rawPoints.map { it.copy(x = 0.5f + (it.x - 0.5f) * 0.48f) }
        val far = near.copy(trackingId = 17L, rawTimestampMs = 116L, points = farPoints, rawPoints = farPoints)
        val nearPose = EndXrHandInputEncoder.encode(HandTrackingFrame(100L, listOf(near))).leftPose
        val replacement = EndXrHandInputEncoder.encode(HandTrackingFrame(116L, listOf(far))).leftPose

        EndXrHandInputEncoder.encode(HandTrackingFrame(117L, emptyList()))
        val withoutHistory = EndXrHandInputEncoder.encode(
            HandTrackingFrame(118L, listOf(far.copy(rawTimestampMs = 118L)))
        ).leftPose
        assertTrue(nearPose.active && replacement.active && withoutHistory.active)
        assertTrue("fixture must measure a clear depth difference", nearPose.z - withoutHistory.z > 0.6f)
        assertEquals("new identity must not inherit previous hand depth", withoutHistory.z, replacement.z, 0.0001f)
    }

    private fun trackedHand(side: HandSide, centerX: Float): TrackedHand {
        val points = MutableList(21) { HandPoint(centerX, 0.5f, 0f) }
        points[0] = HandPoint(centerX, 0.62f, 0f)
        points[5] = HandPoint(centerX + 0.10f, 0.44f, 0f)
        points[9] = HandPoint(centerX, 0.40f, 0f)
        points[13] = HandPoint(centerX - 0.05f, 0.43f, 0f)
        points[17] = HandPoint(centerX - 0.10f, 0.44f, 0f)
        points[4] = HandPoint(centerX - 0.02f, 0.52f, 0f)
        points[8] = HandPoint(centerX + 0.02f, 0.48f, 0f)

        val world = MutableList(21) { HandPoint(0f, 0f, 0f) }
        world[0] = HandPoint(0f, 0f, 0f)
        world[5] = HandPoint(0.04f, 0.02f, 0f)
        world[9] = HandPoint(0f, 0.05f, 0f)
        world[17] = HandPoint(-0.04f, 0.02f, 0f)
        return TrackedHand(
            points = points,
            side = side,
            worldPoints = world
        )
    }

    private fun straightWorldPoints(): List<HandPoint> {
        val points = MutableList(21) { HandPoint(0f, 0f, 0f) }
        points[0] = HandPoint(0f, 0f, 0f)
        val bases = listOf(
            HandPoint(0.035f, 0.030f, 0f),
            HandPoint(0f, 0.055f, 0f),
            HandPoint(-0.025f, 0.045f, 0f),
            HandPoint(-0.040f, 0.025f, 0f)
        )
        val mcps = intArrayOf(5, 9, 13, 17)
        for (finger in mcps.indices) {
            val mcp = bases[finger]
            points[mcps[finger]] = mcp
            points[mcps[finger] + 1] = HandPoint(mcp.x, mcp.y + 0.025f, 0f)
            points[mcps[finger] + 2] = HandPoint(mcp.x, mcp.y + 0.055f, 0f)
            points[mcps[finger] + 3] = HandPoint(mcp.x, mcp.y + 0.090f, 0f)
        }
        return points
    }

    private fun curledWorldPoints(curledCount: Int): List<HandPoint> {
        val wrist = HandPoint(0f, 0f, 0f)
        val points = MutableList(21) { wrist }
        val bases = listOf(
            HandPoint(0.035f, 0.030f, 0f), HandPoint(0f, 0.055f, 0f),
            HandPoint(-0.025f, 0.045f, 0f), HandPoint(-0.040f, 0.025f, 0f)
        )
        val mcps = intArrayOf(5, 9, 13, 17)
        for (finger in mcps.indices) {
            val mcp = bases[finger]
            points[mcps[finger]] = mcp
            points[mcps[finger] + 1] = HandPoint(mcp.x, mcp.y + 0.018f, 0f)
            points[mcps[finger] + 2] = if (finger < curledCount) HandPoint(mcp.x + 0.012f, mcp.y + 0.016f, 0f)
                else HandPoint(mcp.x, mcp.y + 0.036f, 0f)
            points[mcps[finger] + 3] = if (finger < curledCount) HandPoint(mcp.x + 0.006f, mcp.y + 0.006f, 0f)
                else HandPoint(mcp.x, mcp.y + 0.060f, 0f)
        }
        return points
    }

    private fun assertQuaternionNormalized(pose: EndXrHandPoseSample) {
        val norm = kotlin.math.sqrt(
            pose.qx * pose.qx + pose.qy * pose.qy +
                pose.qz * pose.qz + pose.qw * pose.qw
        )
        assertEquals(1f, norm, 0.001f)
    }
}
