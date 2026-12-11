package com.noyclic.questphonexr.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class EndXrLaunchCaptureTest {
    @Test
    fun newTraceCannotPromoteFramesFromBeforeLaunch() {
        assertEquals(EndXrLaunchCapture.TRACE_ONLY, classify(lifecycle = 10, trace = true, frames = 36))
        assertEquals(EndXrLaunchCapture.NO_AUTHORIZED_EVENT, classify(lifecycle = 10, frames = 36))
    }

    @Test
    fun freshLifecycleForAnExistingInstanceDoesNotVerifyANewLaunch() {
        assertEquals(
            EndXrLaunchCapture.EXISTING_INSTANCE_ACTIVITY,
            classify(lifecycle = 14, instance = 8, frames = 36)
        )
    }

    @Test
    fun freshInstanceTracksSessionAndFirstProjectionSeparately() {
        assertEquals(
            EndXrLaunchCapture.INSTANCE_CREATED,
            classify(lifecycle = 11, instance = 11, session = false, running = false)
        )
        assertEquals(
            EndXrLaunchCapture.SESSION_CREATED,
            classify(lifecycle = 12, instance = 11, running = false)
        )
        assertEquals(EndXrLaunchCapture.SESSION_RUNNING, classify(lifecycle = 13, instance = 11))
        assertEquals(
            EndXrLaunchCapture.PROJECTION_COMPOSITED,
            classify(lifecycle = 14, instance = 11, frames = 1)
        )
    }

    @Test
    fun failedReadIsDistinguishedFromAnEmptyJournal() {
        assertEquals(EndXrLaunchCapture.BASELINE_UNAVAILABLE, classify(baseline = null))
        assertEquals(EndXrLaunchCapture.TELEMETRY_UNAVAILABLE, classify(available = false))
        assertEquals(EndXrLaunchCapture.NO_AUTHORIZED_EVENT, classify())
    }

    private fun classify(
        baseline: Long? = 10,
        available: Boolean = true,
        trace: Boolean = false,
        lifecycle: Long = 0,
        instance: Long = 9,
        session: Boolean = true,
        running: Boolean = true,
        frames: Long = 0
    ) = EndXrLaunchCapture.classify(
        baseline, available, trace, lifecycle, instance, session, running, frames
    )
}
