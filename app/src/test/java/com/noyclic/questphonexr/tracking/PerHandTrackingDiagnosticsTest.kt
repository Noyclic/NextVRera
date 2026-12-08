package com.noyclic.questphonexr.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PerHandTrackingDiagnosticsTest {
    @Test
    fun leftAndRightFreshnessAdvanceIndependently() {
        val diagnostics = PerHandTrackingDiagnostics(graceWindowMs = 140L)
        diagnostics.onFrame(frame(1_000L, hand(HandSide.LEFT, 11L, 1_000L)))
        diagnostics.onFrame(frame(1_050L, hand(HandSide.RIGHT, 22L, 1_050L)))
        diagnostics.tick(1_141L)
        val snapshot = diagnostics.snapshot(1_141L)
        assertEquals(PerHandTrackingDiagnostics.State.LOST, snapshot.left.state)
        assertEquals(PerHandTrackingDiagnostics.State.GRACE, snapshot.right.state)
        assertEquals(1L, snapshot.left.lostEvents)
        assertEquals(0L, snapshot.right.lostEvents)
        assertEquals(22L, snapshot.right.trackingId)
    }

    @Test
    fun briefDropoutCanReacquireWithoutCountingAsFullLoss() {
        val diagnostics = PerHandTrackingDiagnostics(graceWindowMs = 140L)
        diagnostics.onFrame(frame(1_000L, hand(HandSide.LEFT, 5L, 1_000L)))
        diagnostics.onFrame(frame(1_050L))
        assertEquals(PerHandTrackingDiagnostics.State.GRACE, diagnostics.snapshot(1_050L).left.state)
        diagnostics.onFrame(frame(1_080L, hand(HandSide.LEFT, 5L, 1_080L)))
        val left = diagnostics.snapshot(1_080L).left
        assertEquals(PerHandTrackingDiagnostics.State.TRACKING, left.state)
        assertEquals(1L, left.reacquisitionsAfterGrace)
        assertEquals(0L, left.recoveriesAfterLoss)
        assertEquals(0L, left.lostEvents)
    }

    @Test
    fun watchdogMarksLossOnceWhenNoMoreFramesArrive() {
        val diagnostics = PerHandTrackingDiagnostics(graceWindowMs = 140L)
        diagnostics.onFrame(frame(2_000L, hand(HandSide.RIGHT, 8L, 2_000L)))
        diagnostics.tick(2_141L)
        diagnostics.tick(2_400L)
        val right = diagnostics.snapshot(2_400L).right
        assertEquals(PerHandTrackingDiagnostics.State.LOST, right.state)
        assertEquals(1L, right.lostEvents)
        assertEquals(8L, right.trackingId)
        assertEquals(400L, right.sampleAgeMs)
    }

    @Test
    fun recoveryAfterFullLossAndIdentityChangeAreCountedSeparately() {
        val diagnostics = PerHandTrackingDiagnostics(graceWindowMs = 140L)
        diagnostics.onFrame(frame(3_000L, hand(HandSide.LEFT, 10L, 3_000L)))
        diagnostics.tick(3_141L)
        diagnostics.onFrame(frame(3_160L, hand(HandSide.LEFT, 11L, 3_160L)))
        val left = diagnostics.snapshot(3_160L).left
        assertEquals(PerHandTrackingDiagnostics.State.TRACKING, left.state)
        assertEquals(1L, left.recoveriesAfterLoss)
        assertEquals(1L, left.identityChanges)
        assertEquals(11L, left.trackingId)
    }

    @Test
    fun staleSampleCannotResurrectLostTrack() {
        val diagnostics = PerHandTrackingDiagnostics(graceWindowMs = 140L)
        diagnostics.onFrame(frame(4_000L, hand(HandSide.LEFT, 12L, 4_000L)))
        diagnostics.tick(4_141L)
        diagnostics.onFrame(frame(4_150L, hand(HandSide.LEFT, 12L, 4_000L)))
        val left = diagnostics.snapshot(4_150L).left
        assertEquals(PerHandTrackingDiagnostics.State.LOST, left.state)
        assertEquals(0L, left.recoveriesAfterLoss)
    }

    @Test
    fun duplicateSidesAreCountedAsAmbiguousWithoutChoosingOneHand() {
        val diagnostics = PerHandTrackingDiagnostics(graceWindowMs = 140L)
        diagnostics.onFrame(frame(5_000L, hand(HandSide.LEFT, 1L, 5_000L)))
        diagnostics.onFrame(frame(5_016L, hand(HandSide.LEFT, 1L, 5_016L), hand(HandSide.LEFT, 2L, 5_016L)))
        val left = diagnostics.snapshot(5_016L).left
        assertEquals(PerHandTrackingDiagnostics.State.GRACE, left.state)
        assertEquals(1L, left.ambiguousFrames)
        assertEquals(1L, left.trackingId)
    }

    @Test
    fun unknownSideAndOutOfOrderFramesAreVisibleButDoNotCorruptSides() {
        val diagnostics = PerHandTrackingDiagnostics()
        diagnostics.onFrame(frame(6_000L, hand(HandSide.UNKNOWN, 0L, 6_000L)))
        diagnostics.onFrame(frame(5_999L, hand(HandSide.RIGHT, 4L, 5_999L)))
        val snapshot = diagnostics.snapshot(6_000L)
        assertEquals(1L, snapshot.unknownSideFrames)
        assertEquals(1L, snapshot.outOfOrderFrames)
        assertEquals(PerHandTrackingDiagnostics.State.NEVER_SEEN, snapshot.right.state)
    }

    @Test
    fun futureOrMalformedSamplesAreRejectedAndReported() {
        val diagnostics = PerHandTrackingDiagnostics()
        val future = hand(HandSide.LEFT, 7L, 7_001L)
        val malformed = hand(HandSide.RIGHT, 8L, 7_000L).copy(rawPoints = emptyList())
        diagnostics.onFrame(frame(7_000L, future, malformed))
        val snapshot = diagnostics.snapshot(7_000L)
        assertEquals(1L, snapshot.left.invalidSamples)
        assertEquals(1L, snapshot.right.invalidSamples)
        assertEquals(PerHandTrackingDiagnostics.State.NEVER_SEEN, snapshot.left.state)
        assertEquals(PerHandTrackingDiagnostics.State.NEVER_SEEN, snapshot.right.state)
    }

    @Test
    fun nonFinitePinchStrengthIsNeverCopiedToDiagnostics() {
        val diagnostics = PerHandTrackingDiagnostics()
        diagnostics.onFrame(frame(8_000L, hand(HandSide.LEFT, 3L, 8_000L).copy(
            pinchStrength = Float.NaN,
            isPinching = true
        )))
        val left = diagnostics.snapshot(8_000L).left
        assertTrue(left.pinchStrength == 0f)
        assertTrue(left.pinchActive)
    }

    @Test
    fun watchdogTickDoesNotRejectAnOrderedFrameDeliveredAfterTheTick() {
        val diagnostics = PerHandTrackingDiagnostics(graceWindowMs = 140L)
        diagnostics.onFrame(frame(9_000L, hand(HandSide.LEFT, 3L, 9_000L)))
        diagnostics.tick(9_010L)
        diagnostics.onFrame(
            frame(9_016L, hand(HandSide.LEFT, 3L, 9_016L)),
            receivedAtMs = 9_020L
        )
        val snapshot = diagnostics.snapshot(9_020L)
        assertEquals(2L, snapshot.frameCount)
        assertEquals(0L, snapshot.outOfOrderFrames)
        assertEquals(PerHandTrackingDiagnostics.State.TRACKING, snapshot.left.state)
        assertEquals(2L, snapshot.left.freshFrames)
    }

    @Test
    fun delayedCallbackCannotReportAnOldSampleAsCurrentlyTracking() {
        val diagnostics = PerHandTrackingDiagnostics(graceWindowMs = 140L)
        diagnostics.onFrame(
            frame(10_000L, hand(HandSide.RIGHT, 9L, 10_000L)),
            receivedAtMs = 10_150L
        )
        val right = diagnostics.snapshot(10_150L).right
        assertEquals(PerHandTrackingDiagnostics.State.LOST, right.state)
        assertEquals(1L, right.lostEvents)
        assertEquals(150L, right.sampleAgeMs)
    }

    private fun frame(timestampMs: Long, vararg hands: TrackedHand) =
        HandTrackingFrame(timestampMs = timestampMs, hands = hands.toList())

    private fun hand(side: HandSide, id: Long, timestampMs: Long) = TrackedHand(
        points = List(21) { HandPoint(0.5f, 0.5f, 0f) },
        side = side,
        trackingId = id,
        rawPoints = List(21) { HandPoint(0.5f, 0.5f, 0f) },
        rawTimestampMs = timestampMs
    )
}
