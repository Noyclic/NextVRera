package com.noyclic.literdsp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QnnProfilerApiSurfaceTest {
    @Test
    fun capturesPinnedJavaDelegateAndInterpreterApiSurface() {
        val report = QnnProfilerApiSurface.capture()
        println("QNN_JAVA_API_SURFACE_BEGIN")
        println(report)
        println("QNN_JAVA_API_SURFACE_END")
        assertTrue(report.contains("com.qualcomm.qti.QnnDelegate"))
        assertTrue(report.contains("com.qualcomm.qti.QnnDelegate\$Options"))
        assertTrue(report.contains("org.tensorflow.lite.Delegate"))
        assertTrue(report.contains("api.profilingCandidates="))
    }

    @Test
    fun requiresAllExternalDelegateAndProfilerSymbols() {
        val report = listOf(
            "native.symbol=libQnnTFLiteDelegate.so:tflite_plugin_create_delegate; exported=true",
            "native.symbol=libQnnTFLiteDelegate.so:tflite_plugin_destroy_delegate; exported=true",
            "native.symbol=libQnnTFLiteDelegate.so:TfLiteQnnDelegateGetProfilingResult; exported=true",
            "native.symbol=libQnnTFLiteDelegate.so:TfLiteQnnDelegateClearProfilingResult; exported=true"
        ).joinToString("\n")
        assertTrue(NativeQnnSymbolProbe.hasPerOpProfiler(report))
        assertFalse(
            NativeQnnSymbolProbe.hasPerOpProfiler(
                report.replace("tflite_plugin_destroy_delegate; exported=true", "tflite_plugin_destroy_delegate; exported=false")
            )
        )
    }

    @Test
    fun parsesQualcommDelegatedNodeSummary() {
        val summary = QnnLogCapture.parseDelegationSummary(
            listOf("I/tflite: delegate: 38 nodes delegated out of 42 nodes with 2 partitions")
        )
        assertEquals(38, summary?.delegatedNodes)
        assertEquals(42, summary?.totalNodes)
        assertEquals(2, summary?.partitions)
        assertNull(QnnLogCapture.parseDelegationSummary(listOf("malformed line")))
    }

    @Test
    fun logcatStartsAtFreshTailAndRemainsPidScoped() {
        assertEquals(
            listOf("/system/bin/logcat", "-v", "threadtime", "-T", "1", "--pid=1234"),
            QnnLogCapture.commandFor(1234)
        )
    }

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
        assertTrue(report.compact().contains("0x232=2"))
    }

    @Test
    fun requiresDelegatedNodeEvidenceAndNoNativeWarningsForCleanAssessment() {
        val clean = QnnLogCapture.assess(
            listOf("I tflite: delegate: 38 nodes delegated out of 42 nodes with 2 partitions")
        )
        assertTrue(clean.hasDelegatedNodes)
        assertTrue(clean.isCleanInvocation)
        assertFalse(QnnLogCapture.assess(emptyList()).isCleanInvocation)
    }

    @Test
    fun profileArtifactStoreSanitizesNamesAndBoundsBuffers() {
        val stem = QnnProfileArtifactStore.safeStem("../Hand Detector.tflite")
        assertFalse(stem.contains('/'))
        assertFalse(stem.contains(' '))
        assertTrue(stem.endsWith("Hand_Detector"))
        assertTrue(QnnProfileArtifactStore.isAllowedSize(1))
        assertTrue(QnnProfileArtifactStore.isAllowedSize(QnnProfileArtifactStore.MAX_PROFILE_BYTES.toLong()))
        assertFalse(QnnProfileArtifactStore.isAllowedSize(0))
        assertFalse(QnnProfileArtifactStore.isAllowedSize(QnnProfileArtifactStore.MAX_PROFILE_BYTES.toLong() + 1))
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            QnnProfileArtifactStore.sha256("abc".toByteArray())
        )
    }
}
