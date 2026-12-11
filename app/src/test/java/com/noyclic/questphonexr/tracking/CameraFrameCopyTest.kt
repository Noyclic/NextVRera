package com.noyclic.questphonexr.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CameraFrameCopyTest {
    @Test
    fun releasesCameraFrameBeforeProcessingOwnedPixels() {
        val events = mutableListOf<String>()
        val pixels = copyAndReleaseCameraFrame(release = { events += "release" }) {
            events += "copy"
            7
        }
        events += "process:$pixels"

        assertEquals(listOf("copy", "release", "process:7"), events)
    }

    @Test
    fun failureStillReleasesExactlyOnce() {
        var releases = 0
        val error = IllegalStateException("copy failed")
        val failure = runCatching {
            copyAndReleaseCameraFrame(release = { releases++ }) { throw error }
        }.exceptionOrNull()

        assertSame(error, failure)
        assertEquals(1, releases)
    }
}
