package com.noyclic.questphonexr.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EndXrInputSnapshotTest {
    private class TestClock(var now: Long = 1_000_000_000L) {
        fun advance(nanos: Long) { now += nanos }
    }

    private val clock = TestClock()

    @Before
    fun resetStore() {
        EndXrInputSnapshotStore.clear(clock.now)
    }

    @Test
    fun publishSanitizesAndPreservesIndependentLeftAndRightSamples() {
        EndXrInputSnapshotStore.publish(
            floatArrayOf(1f, 1.4f, -0.2f, -1.5f, 0.25f, 5f),
            floatArrayOf(1f, Float.NaN, 0.75f, 0.4f, -0.6f, 10f),
            nowElapsedRealtimeNanos = clock.now
        )

        val snapshot = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertTrue(snapshot.left.active)
        assertEquals(1f, snapshot.left.trigger)
        assertEquals(0f, snapshot.left.grip)
        assertEquals(-1f, snapshot.left.stickX)
        assertEquals(0.25f, snapshot.left.stickY)
        assertEquals(5, snapshot.left.buttons)

        assertTrue(snapshot.right.active)
        assertEquals(0f, snapshot.right.trigger)
        assertEquals(0.75f, snapshot.right.grip)
        assertEquals(0.4f, snapshot.right.stickX)
        assertEquals(-0.6f, snapshot.right.stickY)
        assertEquals(10, snapshot.right.buttons)
        assertFalse(snapshot.stale)
        EndXrInputSnapshotStore.clear(clock.now)
    }

    @Test
    fun inactiveControllerCannotLeakNonZeroAxesOrButtons() {
        EndXrInputSnapshotStore.publish(
            floatArrayOf(0f, 0.9f, 0.8f, 0.7f, -0.7f, 31f),
            floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f),
            nowElapsedRealtimeNanos = clock.now
        )

        val snapshot = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertEquals(EndXrControllerSample.EMPTY, snapshot.left)
        assertEquals(EndXrControllerSample.EMPTY, snapshot.right)
    }

    @Test
    fun oldSnapshotsBecomeNeutralAfterTheThreeHundredMillisecondLease() {
        EndXrInputSnapshotStore.publish(
            floatArrayOf(1f, 1f, 1f, 0.5f, -0.5f, 1f),
            floatArrayOf(1f, 0.5f, 0.5f, -0.5f, 0.5f, 2f),
            nowElapsedRealtimeNanos = clock.now
        )
        val fresh = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        val stale = EndXrInputSnapshotStore.snapshotForIpc(
            fresh.updatedAtElapsedRealtimeNanos +
                EndXrInputSnapshotStore.MAX_SAMPLE_AGE_NANOS + 1L
        )

        assertTrue(stale.stale)
        assertEquals(EndXrControllerSample.EMPTY, stale.left)
        assertEquals(EndXrControllerSample.EMPTY, stale.right)
    }

    @Test
    fun headOrientationIsNormalizedAndSurvivesControllerSnapshotRefresh() {
        val half = 0.70710678f
        EndXrInputSnapshotStore.publishHeadOrientation(
            0f, 0f, half, half, nowElapsedRealtimeNanos = clock.now
        )
        clock.advance(10_000_000L)
        EndXrInputSnapshotStore.publish(
            floatArrayOf(1f, 0.5f, 0.25f, 0f, 0f, 0f),
            FloatArray(6),
            nowElapsedRealtimeNanos = clock.now
        )

        val snapshot = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertTrue(snapshot.left.active)
        assertTrue(snapshot.headOrientation.active)
        assertFalse(snapshot.headOrientationStale)
        assertEquals(half, snapshot.headOrientation.z, 0.0001f)
        assertEquals(half, snapshot.headOrientation.w, 0.0001f)
    }

    @Test
    fun headOrientationExpiresIndependentlyFromFreshControllerInput() {
        val half = 0.70710678f
        EndXrInputSnapshotStore.publishHeadOrientation(
            0f, half, 0f, half, nowElapsedRealtimeNanos = clock.now
        )
        clock.advance(EndXrInputSnapshotStore.MAX_HEAD_ORIENTATION_AGE_NANOS + 1L)
        EndXrInputSnapshotStore.publish(
            floatArrayOf(1f, 0.8f, 0.2f, 0f, 0f, 1f),
            FloatArray(6),
            nowElapsedRealtimeNanos = clock.now
        )

        val snapshot = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertFalse(snapshot.stale)
        assertTrue(snapshot.left.active)
        assertTrue(snapshot.headOrientationStale)
        assertFalse(snapshot.headOrientation.active)
        assertEquals(1f, snapshot.headOrientation.w)
    }

    @Test
    fun invalidHeadQuaternionClearsTrackedOrientation() {
        EndXrInputSnapshotStore.publishHeadOrientation(
            0f, 0f, 0f, 1f, nowElapsedRealtimeNanos = clock.now
        )
        assertTrue(EndXrInputSnapshotStore.snapshotForIpc(clock.now).headOrientation.active)

        clock.advance(1_000L)
        EndXrInputSnapshotStore.publishHeadOrientation(
            Float.NaN, 0f, 0f, 0f, nowElapsedRealtimeNanos = clock.now
        )
        val snapshot = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertTrue(snapshot.headOrientationStale)
        assertFalse(snapshot.headOrientation.active)
    }

    @Test
    fun handPosesExpireIndependentlyAndClearToNeutral() {
        val pose = EndXrHandPoseSample.fromCameraPose(
            x = 0.2f, y = -0.1f, z = -2.4f,
            qx = 0f, qy = 0f, qz = 0f, qw = 1f
        )
        assertTrue(pose.active)
        EndXrInputSnapshotStore.publishHandPoses(
            pose, EndXrHandPoseSample.EMPTY, nowElapsedRealtimeNanos = clock.now
        )
        val fresh = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertTrue(fresh.leftHandPose.active)
        assertFalse(fresh.handPoseStale)

        clock.advance(EndXrInputSnapshotStore.MAX_SAMPLE_AGE_NANOS + 1L)
        val stale = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertTrue(stale.handPoseStale)
        assertFalse(stale.leftHandPose.active)
        EndXrInputSnapshotStore.clear(clock.now)
        assertEquals(EndXrHandPoseSample.EMPTY, EndXrInputSnapshotStore.snapshotForIpc(clock.now).leftHandPose)
    }

    @Test
    fun serializedJointSampleIsStableAcrossReadsAndCannotBeChangedByCallers() {
        val raw = FloatArray(EndXrHandJointSample.FLOAT_COUNT)
        for (index in 0 until EndXrHandJointSample.JOINT_COUNT) {
            val offset = index * EndXrHandJointSample.FLOATS_PER_JOINT
            raw[offset] = 0.02f
            raw[offset + 3] = 0.009f
            raw[offset + 7] = 1.2f
        }
        val sample = EndXrHandJointSample.fromValues(raw)
        assertTrue(sample.active)
        assertEquals(1.2f, raw[7])
        val first = sample.toBlob()
        val expected = first.copyOf()
        raw.fill(0f)
        sample.values.fill(0f)
        first.fill(0)
        assertTrue(expected.contentEquals(sample.toBlob()))
        assertEquals(0.02f, sample.values[0])
        assertEquals(1f, sample.values[7])
        val neutral = EndXrHandJointSample.EMPTY.toBlob()
        neutral[0] = 1
        assertTrue(EndXrHandJointSample.EMPTY.toBlob().all { it == 0.toByte() })
    }

    @Test
    fun handJointBufferRoundTripsAndExpiresWithItsPalmPose() {
        val pose = EndXrHandPoseSample.fromCameraPose(
            x = 0.1f, y = 0.05f, z = -2.5f,
            qx = 0f, qy = 0f, qz = 0f, qw = 1f
        )
        val values = FloatArray(EndXrHandJointSample.FLOAT_COUNT)
        for (joint in 0 until EndXrHandJointSample.JOINT_COUNT) {
            val offset = joint * EndXrHandJointSample.FLOATS_PER_JOINT
            values[offset] = joint * 0.001f
            values[offset + 1] = 0.01f
            values[offset + 2] = -0.005f
            values[offset + 3] = 0.009f
            values[offset + 7] = 1f
        }
        val joints = EndXrHandJointSample.fromValues(values)
        assertTrue(joints.active)
        assertEquals(832, joints.toBlob().size)
        val decoded = EndXrHandJointSample.fromBlob(joints.toBlob())
        assertTrue(decoded.active)
        assertEquals(joints.values.toList(), decoded.values.toList())

        EndXrInputSnapshotStore.publishHandPoses(
            pose, EndXrHandPoseSample.EMPTY, joints, EndXrHandJointSample.EMPTY,
            nowElapsedRealtimeNanos = clock.now
        )
        val fresh = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertTrue(fresh.leftHandPose.active)
        assertTrue(fresh.leftHandJoints.active)
        assertFalse(fresh.rightHandJoints.active)

        clock.advance(EndXrInputSnapshotStore.MAX_SAMPLE_AGE_NANOS + 1L)
        val stale = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertFalse(stale.leftHandPose.active)
        assertFalse(stale.leftHandJoints.active)
    }

    @Test
    fun publishesControllerGesturePalmPoseAndJointsInOneSnapshot() {
        val pose = EndXrHandPoseSample.fromCameraPose(
            x = -0.1f, y = 0.05f, z = -2.4f, qx = 0f, qy = 0f, qz = 0f, qw = 1f
        )
        val values = FloatArray(EndXrHandJointSample.FLOAT_COUNT)
        for (joint in 0 until EndXrHandJointSample.JOINT_COUNT) {
            val offset = joint * EndXrHandJointSample.FLOATS_PER_JOINT
            values[offset + 3] = 0.009f
            values[offset + 7] = 1f
        }
        val joints = EndXrHandJointSample.fromValues(values)
        val beforeSequence = EndXrInputSnapshotStore.snapshotForIpc(clock.now).sequence

        EndXrInputSnapshotStore.publishTrackingFrame(
            leftRow = floatArrayOf(1f, 0.82f, 1f, 0f, 0f, 0f),
            rightRow = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f),
            leftPose = pose,
            rightPose = EndXrHandPoseSample.EMPTY,
            leftJoints = joints,
            rightJoints = EndXrHandJointSample.EMPTY,
            nowElapsedRealtimeNanos = clock.now,
            handPipelineLatencyMs = 37L,
            analyzerIngressElapsedRealtimeNanos = clock.now - 41_000_000L
        )

        val snapshot = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertEquals(beforeSequence + 1L, snapshot.sequence)
        assertEquals(0.82f, snapshot.left.trigger, 0.0001f)
        assertEquals(1f, snapshot.left.grip, 0f)
        assertTrue(snapshot.leftHandPose.active)
        assertTrue(snapshot.leftHandJoints.active)
        assertFalse(snapshot.right.active)
        assertFalse(snapshot.rightHandJoints.active)
        assertEquals(snapshot.updatedAtElapsedRealtimeNanos, snapshot.handPoseUpdatedAtElapsedRealtimeNanos)
        assertEquals(37L, snapshot.handPipelineLatencyMs)
        assertEquals(clock.now - 41_000_000L, snapshot.analyzerIngressElapsedRealtimeNanos)
        clock.advance(EndXrInputSnapshotStore.MAX_SAMPLE_AGE_NANOS + 1L)
        val stale = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        assertEquals(0L, stale.handPipelineLatencyMs)
        assertEquals(0L, stale.analyzerIngressElapsedRealtimeNanos)
    }

    @Test
    fun unknownAndFutureAnalyzerTimingDoesNotChangePoseEligibility() {
        val pose = EndXrHandPoseSample.fromCameraPose(0f, 0f, -2f, 0f, 0f, 0f, 1f)
        for (ingress in listOf(0L, -10L, clock.now + 1L)) {
            EndXrInputSnapshotStore.publishTrackingFrame(
                FloatArray(6), FloatArray(6), pose, EndXrHandPoseSample.EMPTY,
                EndXrHandJointSample.EMPTY, EndXrHandJointSample.EMPTY, clock.now,
                analyzerIngressElapsedRealtimeNanos = ingress
            )
            val snapshot = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
            assertTrue(snapshot.leftHandPose.active)
            assertEquals(0L, snapshot.analyzerIngressElapsedRealtimeNanos)
        }
        EndXrInputSnapshotStore.publishHandPoses(pose, EndXrHandPoseSample.EMPTY, nowElapsedRealtimeNanos = clock.now)
        assertEquals(0L, EndXrInputSnapshotStore.snapshotForIpc(clock.now).analyzerIngressElapsedRealtimeNanos)
    }

    @Test
    fun rejectsNonFiniteOrUnboundedEstimatedHandPose() {
        assertEquals(
            EndXrHandPoseSample.EMPTY,
            EndXrHandPoseSample.fromCameraPose(
                Float.NaN, 0f, -2f, 0f, 0f, 0f, 1f
            )
        )
        assertEquals(
            EndXrHandPoseSample.EMPTY,
            EndXrHandPoseSample.fromCameraPose(
                9f, 0f, -2f, 0f, 0f, 0f, 1f
            )
        )
    }

    @Test
    fun clearImmediatelyPublishesNeutralInput() {
        EndXrInputSnapshotStore.publish(
            floatArrayOf(1f, 1f, 1f, 1f, 1f, 31f),
            floatArrayOf(1f, 1f, 1f, 1f, 1f, 31f),
            nowElapsedRealtimeNanos = clock.now
        )
        val before = EndXrInputSnapshotStore.snapshotForIpc(clock.now)
        clock.advance(1_000L)
        EndXrInputSnapshotStore.clear(clock.now)
        val after = EndXrInputSnapshotStore.snapshotForIpc(clock.now)

        assertTrue(after.sequence > before.sequence)
        assertTrue(after.updatedAtElapsedRealtimeNanos >= before.updatedAtElapsedRealtimeNanos)
        assertEquals(EndXrControllerSample.EMPTY, after.left)
        assertEquals(EndXrControllerSample.EMPTY, after.right)
    }
}
