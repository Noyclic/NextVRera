package com.noyclic.literdsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class QnnProfilerApiSurfaceTest {
    @Test
    fun assessesDatatypeAndBackendDiagnosticsWithoutGuessingDatatypeMeaning() {
        val report = QnnLogCapture.assess(
            listOf(
                "E QnnDsp: Input[0] has incorrect Datatype 0x232",
                "E QnnDsp: Output[0] has incorrect Datatype 0x232",
                "E QnnDsp: Error from rpc for backend initialization",
                "E adsprpc: dynamic loading failed for libQnnDspV66Skel.so",
                "I adsprpc: remote_handle64_open: Successfully opened handle for libQnnDspV66Skel.so",
                "I tflite: delegate: 3 nodes delegated out of 5 nodes with 1 partitions"
            )
        )
        assertEquals(2, report.datatypeErrorCount)
        assertEquals(2, report.datatypeCounts["232"])
        assertEquals(1, report.backendInitializationFailures)
        assertEquals(1, report.skeletonLoadFailures)
        assertEquals(1, report.skeletonLoadSuccesses)
        assertEquals(3, report.delegationSummary?.delegatedNodes)
        assertFalse(report.isCleanInvocation)
        assertTrue(report.compact().contains("0x232(FLOAT32)=2"))
    }

    @Test
    fun requiresDelegatedNodeEvidenceAndNoNativeWarningsForCleanAssessment() {
        val partial = QnnLogCapture.assess(
            listOf("I tflite: delegate: 38 nodes delegated out of 42 nodes with 2 partitions")
        )
        assertTrue(partial.hasDelegatedNodes)
        assertFalse(partial.hasFullDelegation)
        assertFalse(partial.isCleanInvocation)

        val clean = QnnLogCapture.assess(
            listOf("I tflite: delegate: 42 nodes delegated out of 42 nodes with 2 partitions")
        )
        assertTrue(clean.hasFullDelegation)
        assertTrue(clean.isCleanInvocation)
    }
}
