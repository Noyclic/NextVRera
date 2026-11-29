package com.noyclic.literdsp

import org.junit.Assert.assertTrue
import org.junit.Test

class QnnProfilerApiSurfaceTest {
    @Test
    fun capturesPinnedJavaDelegateAndInterpreterApiSurface() {
        val report = QnnProfilerApiSurface.capture()
        assertTrue(report.contains("com.qualcomm.qti.QnnDelegate"))
        assertTrue(report.contains("com.qualcomm.qti.QnnDelegate\$Options"))
        assertTrue(report.contains("org.tensorflow.lite.Delegate"))
        assertTrue(report.contains("api.profilingCandidates="))
    }
}
