package com.noyclic.questphonexr.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class EndXrGameSessionMonitorTest {
    private fun snapshot(
        running: Boolean = false,
        sessionCreated: Boolean = false,
        instanceCreated: Boolean = true,
        instanceSeen: Boolean = true,
        frames: Long = 0L,
        ageMillis: Long = 0L
    ) = EndXrGameSessionSnapshot(
        sequence = 4L,
        lastEvent = EndXrRuntimeEventContentProvider.EVENT_CREATE_INSTANCE,
        eventAgeMillis = ageMillis,
        callerPackage = "com.example.questgame",
        runtimePid = 1234,
        instanceId = "instance-1",
        sessionId = if (sessionCreated) "session-1" else null,
        instanceCreated = instanceCreated,
        sessionCreated = sessionCreated,
        sessionRunning = running,
        instanceSeen = instanceSeen,
        sessionSeen = sessionCreated,
        sessionEverRunning = running,
        compositedFrameCount = frames,
        traceCount = 0,
        firstFailureStage = null,
        lastSuccessfulStage = null
    )

    @Test fun noEventsIsNotPromotedToInstanceCreated() {
        assertEquals(EndXrGameSessionPhase.NO_GAME_EVENTS,
            EndXrGameSessionMonitor.classify(snapshot(instanceSeen = false)))
    }

    @Test fun instanceAndSessionReadinessAreDistinct() {
        assertEquals(EndXrGameSessionPhase.INSTANCE_ACTIVE,
            EndXrGameSessionMonitor.classify(snapshot()))
        assertEquals(EndXrGameSessionPhase.SESSION_READY,
            EndXrGameSessionMonitor.classify(snapshot(sessionCreated = true)))
    }

    @Test fun runningSessionWithoutFramesWaitsForFirstComposition() {
        assertEquals(EndXrGameSessionPhase.WAITING_FOR_FIRST_FRAME,
            EndXrGameSessionMonitor.classify(snapshot(running = true, sessionCreated = true)))
    }

    @Test fun runningSessionWithFramesReportsCompositionEvidence() {
        assertEquals(EndXrGameSessionPhase.FRAMES_COMPOSITED,
            EndXrGameSessionMonitor.classify(
                snapshot(running = true, sessionCreated = true, frames = 90L, ageMillis = 2_000L)))
    }

    @Test fun staleRunningSessionIsNotReportedAsActivelyRendering() {
        assertEquals(EndXrGameSessionPhase.FRAME_FLOW_STALE,
            EndXrGameSessionMonitor.classify(
                snapshot(running = true, sessionCreated = true, frames = 90L, ageMillis = 10_001L)))
    }

    @Test fun staleSessionWithoutAnyFrameHasSeparateDiagnosis() {
        assertEquals(EndXrGameSessionPhase.WAITING_FOR_FIRST_FRAME_STALE,
            EndXrGameSessionMonitor.classify(
                snapshot(running = true, sessionCreated = true, ageMillis = 10_001L)))
    }

    @Test fun stoppedSessionDoesNotLookLikeAWorkingFrameFlow() {
        assertEquals(EndXrGameSessionPhase.SESSION_STOPPED,
            EndXrGameSessionMonitor.classify(
                snapshot(running = false, sessionCreated = false, instanceCreated = false)))
    }

    @Test fun staleThresholdBoundaryRemainsActiveAtExactlyTenSeconds() {
        assertEquals(EndXrGameSessionPhase.FRAMES_COMPOSITED,
            EndXrGameSessionMonitor.classify(
                snapshot(running = true, sessionCreated = true, frames = 30L, ageMillis = 10_000L)))
    }
}
