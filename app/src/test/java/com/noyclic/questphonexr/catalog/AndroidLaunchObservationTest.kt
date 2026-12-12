package com.noyclic.questphonexr.catalog

import com.noyclic.questphonexr.runtime.EndXrLaunchCapture
import org.junit.Assert.*
import org.junit.Test

class AndroidLaunchObservationTest {
    @Test
    fun acceptanceWithoutPauseIsNotAConfirmedReturn() {
        val observation = AndroidLaunchObservation(acceptedAtMs = 100L)
        val evidence = observation.onResume(120L)
        assertEquals(AndroidLaunchObservation.Stage.ACCEPTED_ONLY, evidence.stage)
        assertNull(evidence.backgroundMs)
        assertNull(evidence.pauseDelayMs)
        assertTrue(evidence.toReportText().contains("android_start_activity=ACCEPTED"))
    }

    @Test
    fun observesQuickReturnEvenWithoutStopAndDoesNotCallItACrash() {
        val observation = AndroidLaunchObservation(acceptedAtMs = 100L)
        observation.onPause(115L)
        val evidence = observation.onResume(885L)
        assertEquals(AndroidLaunchObservation.Stage.RESUMED_AFTER_PAUSE, evidence.stage)
        assertEquals(770L, evidence.backgroundMs)
        assertEquals(15L, evidence.pauseDelayMs)
        assertNull(evidence.stopDelayMs)
        assertTrue(evidence.toReportText().contains("android_game_exit_reason=NOT_OBSERVED"))
        assertTrue(evidence.displayText().contains("770"))
    }

    @Test
    fun stopIsStrongerEvidenceOfOurScreenLeavingButDoesNotConfirmXr() {
        val observation = AndroidLaunchObservation(acceptedAtMs = 100L)
        observation.onPause(120L)
        observation.onStop(150L)
        val evidence = observation.onResume(1100L)
        assertEquals(AndroidLaunchObservation.Stage.RESUMED_AFTER_STOP, evidence.stage)
        assertEquals(50L, evidence.stopDelayMs)
        assertEquals(980L, evidence.backgroundMs)
        assertEquals(EndXrLaunchCapture.NO_AUTHORIZED_EVENT, xrCapture(sequence = 0L))
        assertEquals(EndXrLaunchCapture.SESSION_CREATED, xrCapture(sequence = 2L))
    }

    private fun xrCapture(sequence: Long): EndXrLaunchCapture = EndXrLaunchCapture.classify(
        baselineSequence = 1L, telemetryAvailable = true, hasNewTrace = false,
        matchingLifecycleSequence = sequence, instanceCreationSequence = sequence,
        sessionSeen = true, sessionEverRunning = false, frameCount = 0L
    )
}
