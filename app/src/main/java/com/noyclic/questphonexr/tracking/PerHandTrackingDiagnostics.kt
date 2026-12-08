package com.noyclic.questphonexr.tracking

/**
 * Read-only per-hand freshness telemetry.
 *
 * The tracker mirrors the existing HandTrackManager output-hold window. It never keeps or
 * republishes a pose and never changes controller input; it only classifies the freshness
 * of samples that already reached the shared EndXR frame path.
 *
 * Frame ordering and watchdog time are deliberately tracked independently: a MediaPipe
 * callback can arrive after the watchdog has ticked past its capture timestamp.
 */
internal class PerHandTrackingDiagnostics(
    private val graceWindowMs: Long = HAND_TRACK_OUTPUT_HOLD_MS,
    private val freshSampleWindowMs: Long = minOf(100L, graceWindowMs)
) {
    enum class State { NEVER_SEEN, TRACKING, GRACE, LOST }

    data class SideSnapshot(
        val state: State,
        val trackingId: Long,
        val hasSample: Boolean,
        val lastSeenAtMs: Long,
        val sampleAgeMs: Long,
        val freshFrames: Long,
        val graceEvents: Long,
        val lostEvents: Long,
        val reacquisitionsAfterGrace: Long,
        val recoveriesAfterLoss: Long,
        val identityChanges: Long,
        val invalidSamples: Long,
        val ambiguousFrames: Long,
        val pinchActive: Boolean,
        val pinchStrength: Float
    )

    data class Snapshot(
        val left: SideSnapshot,
        val right: SideSnapshot,
        val frameCount: Long,
        val unknownSideFrames: Long,
        val outOfOrderFrames: Long,
        val lastAdvancedAtMs: Long
    )

    private class MutableSide {
        var state = State.NEVER_SEEN
        var trackingId = 0L
        var hasSample = false
        var lastSeenAtMs = 0L
        var freshFrames = 0L
        var graceEvents = 0L
        var lostEvents = 0L
        var reacquisitionsAfterGrace = 0L
        var recoveriesAfterLoss = 0L
        var identityChanges = 0L
        var invalidSamples = 0L
        var ambiguousFrames = 0L
        var pinchActive = false
        var pinchStrength = 0f

        fun snapshot(nowMs: Long) = SideSnapshot(
            state = state,
            trackingId = trackingId,
            hasSample = hasSample,
            lastSeenAtMs = if (hasSample) lastSeenAtMs else -1L,
            sampleAgeMs = if (hasSample && nowMs >= lastSeenAtMs) nowMs - lastSeenAtMs else -1L,
            freshFrames = freshFrames,
            graceEvents = graceEvents,
            lostEvents = lostEvents,
            reacquisitionsAfterGrace = reacquisitionsAfterGrace,
            recoveriesAfterLoss = recoveriesAfterLoss,
            identityChanges = identityChanges,
            invalidSamples = invalidSamples,
            ambiguousFrames = ambiguousFrames,
            pinchActive = pinchActive,
            pinchStrength = pinchStrength
        )

        fun reset() {
            state = State.NEVER_SEEN
            trackingId = 0L
            hasSample = false
            lastSeenAtMs = 0L
            freshFrames = 0L
            graceEvents = 0L
            lostEvents = 0L
            reacquisitionsAfterGrace = 0L
            recoveriesAfterLoss = 0L
            identityChanges = 0L
            invalidSamples = 0L
            ambiguousFrames = 0L
            pinchActive = false
            pinchStrength = 0f
        }
    }

    private val left = MutableSide()
    private val right = MutableSide()
    private var frameCount = 0L
    private var unknownSideFrames = 0L
    private var outOfOrderFrames = 0L
    private var lastFrameTimestampMs = -1L
    private var lastTickAtMs = -1L

    init {
        require(graceWindowMs > 0L) { "graceWindowMs must be positive." }
        require(freshSampleWindowMs in 0L..graceWindowMs) {
            "freshSampleWindowMs must be between zero and graceWindowMs."
        }
    }

    /**
     * Frame timestamp orders source frames; receipt time measures callback freshness.
     * Watchdog ticks must never make an otherwise ordered frame look out of order.
     */
    @Synchronized
    fun onFrame(frame: HandTrackingFrame, receivedAtMs: Long = frame.timestampMs) {
        val frameTimestampMs = frame.timestampMs
        if (frameTimestampMs < 0L || frameTimestampMs <= lastFrameTimestampMs) {
            outOfOrderFrames++
            return
        }
        lastFrameTimestampMs = frameTimestampMs
        frameCount++
        val nowMs = receivedAtMs.coerceAtLeast(frameTimestampMs)

        var leftHand: TrackedHand? = null
        var rightHand: TrackedHand? = null
        var leftCount = 0
        var rightCount = 0
        for (hand in frame.hands) {
            when (hand.side) {
                HandSide.LEFT -> { leftHand = hand; leftCount++ }
                HandSide.RIGHT -> { rightHand = hand; rightCount++ }
                HandSide.UNKNOWN -> unknownSideFrames++
            }
        }
        updateSide(left, leftHand, leftCount, frameTimestampMs, nowMs)
        updateSide(right, rightHand, rightCount, frameTimestampMs, nowMs)
    }

    /** Advance freshness even when the camera/provider has stopped producing frames. */
    @Synchronized
    fun tick(nowMs: Long) {
        if (nowMs < 0L || nowMs <= lastTickAtMs) return
        lastTickAtMs = nowMs
        advanceMissing(left, nowMs)
        advanceMissing(right, nowMs)
    }

    @Synchronized
    fun snapshot(nowMs: Long) = Snapshot(
        left = left.snapshot(nowMs),
        right = right.snapshot(nowMs),
        frameCount = frameCount,
        unknownSideFrames = unknownSideFrames,
        outOfOrderFrames = outOfOrderFrames,
        lastAdvancedAtMs = maxOf(lastFrameTimestampMs, lastTickAtMs)
    )

    @Synchronized
    fun reset() {
        left.reset()
        right.reset()
        frameCount = 0L
        unknownSideFrames = 0L
        outOfOrderFrames = 0L
        lastFrameTimestampMs = -1L
        lastTickAtMs = -1L
    }

    fun format(nowMs: Long): String {
        val snapshot = snapshot(nowMs)
        return buildString {
            appendSide("left", snapshot.left)
            appendSide("right", snapshot.right)
            appendLine("service_per_hand_frame_count=${snapshot.frameCount}")
            appendLine("service_per_hand_unknown_side_frames=${snapshot.unknownSideFrames}")
            appendLine("service_per_hand_out_of_order_frames=${snapshot.outOfOrderFrames}")
            appendLine("service_per_hand_grace_window_ms=${graceWindowMs}")
            appendLine("service_per_hand_fresh_sample_window_ms=${freshSampleWindowMs}")
            appendLine("service_per_hand_last_advanced_at_ms=${snapshot.lastAdvancedAtMs}")
        }
    }

    private fun StringBuilder.appendSide(name: String, side: SideSnapshot) {
        appendLine("service_${name}_hand_state=${side.state.name.lowercase()}")
        appendLine("service_${name}_hand_tracking_id=${side.trackingId}")
        appendLine("service_${name}_hand_last_seen_ms=${side.lastSeenAtMs}")
        appendLine("service_${name}_hand_sample_age_ms=${side.sampleAgeMs}")
        appendLine("service_${name}_hand_fresh_frames=${side.freshFrames}")
        appendLine("service_${name}_hand_grace_events=${side.graceEvents}")
        appendLine("service_${name}_hand_lost_events=${side.lostEvents}")
        appendLine("service_${name}_hand_reacquisitions_after_grace=${side.reacquisitionsAfterGrace}")
        appendLine("service_${name}_hand_recoveries_after_loss=${side.recoveriesAfterLoss}")
        appendLine("service_${name}_hand_identity_changes=${side.identityChanges}")
        appendLine("service_${name}_hand_invalid_samples=${side.invalidSamples}")
        appendLine("service_${name}_hand_ambiguous_frames=${side.ambiguousFrames}")
        appendLine("service_${name}_hand_pinch_active=${side.pinchActive}")
        appendLine("service_${name}_hand_pinch_strength=${side.pinchStrength}")
    }

    private fun updateSide(
        side: MutableSide,
        hand: TrackedHand?,
        candidateCount: Int,
        frameTimestampMs: Long,
        receivedAtMs: Long
    ) {
        if (candidateCount > 1) {
            side.ambiguousFrames++
            advanceMissing(side, receivedAtMs)
            return
        }
        if (hand == null) {
            advanceMissing(side, receivedAtMs)
            return
        }

        val rawTimestampMs = when {
            hand.rawTimestampMs == -1L -> frameTimestampMs
            hand.rawTimestampMs >= 0L -> hand.rawTimestampMs
            else -> -1L
        }
        val pointsValid = hand.rawPoints.size >= LANDMARK_COUNT &&
            hand.rawPoints.take(LANDMARK_COUNT).all { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() } &&
            hand.points.size >= LANDMARK_COUNT &&
            hand.points.take(LANDMARK_COUNT).all { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() }
        if (rawTimestampMs < 0L || rawTimestampMs > frameTimestampMs ||
            rawTimestampMs > receivedAtMs || !pointsValid
        ) {
            side.invalidSamples++
            advanceMissing(side, receivedAtMs)
            return
        }

        val ageMs = receivedAtMs - rawTimestampMs
        val isNewerSample = !side.hasSample || rawTimestampMs > side.lastSeenAtMs
        when {
            ageMs > graceWindowMs -> {
                if (isNewerSample) {
                    side.hasSample = true
                    side.lastSeenAtMs = rawTimestampMs
                }
                markLost(side)
            }
            ageMs <= freshSampleWindowMs && isNewerSample -> acceptFresh(side, hand, rawTimestampMs)
            else -> {
                if (isNewerSample) {
                    side.hasSample = true
                    side.lastSeenAtMs = rawTimestampMs
                }
                if (side.state == State.LOST) markLost(side) else enterGrace(side)
            }
        }
    }

    private fun acceptFresh(side: MutableSide, hand: TrackedHand, timestampMs: Long) {
        when (side.state) {
            State.GRACE -> side.reacquisitionsAfterGrace++
            State.LOST -> side.recoveriesAfterLoss++
            State.NEVER_SEEN, State.TRACKING -> Unit
        }
        if (side.hasSample && side.trackingId != 0L &&
            hand.trackingId != 0L && side.trackingId != hand.trackingId
        ) side.identityChanges++
        if (hand.trackingId != 0L) side.trackingId = hand.trackingId
        side.hasSample = true
        side.lastSeenAtMs = timestampMs
        side.freshFrames++
        side.state = State.TRACKING
        side.pinchActive = hand.isPinching
        side.pinchStrength = hand.pinchStrength.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    }

    private fun advanceMissing(side: MutableSide, nowMs: Long) {
        if (!side.hasSample) return
        val ageMs = (nowMs - side.lastSeenAtMs).coerceAtLeast(0L)
        if (ageMs > graceWindowMs) markLost(side) else enterGrace(side)
    }

    private fun enterGrace(side: MutableSide) {
        if (side.state == State.TRACKING) side.graceEvents++
        if (side.state != State.LOST) side.state = State.GRACE
        side.pinchActive = false
        side.pinchStrength = 0f
    }

    private fun markLost(side: MutableSide) {
        if (!side.hasSample) return
        if (side.state != State.LOST) side.lostEvents++
        side.state = State.LOST
        side.pinchActive = false
        side.pinchStrength = 0f
    }

    private companion object { const val LANDMARK_COUNT = 21 }
}
