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
    fun parsesObservedQualcommReplacingNodeSummaryAsFullDelegation() {
        val line = "I tflite: Replacing 31 out of 31 node(s) with delegate (TfLiteQnnDelegate) node, yielding 1 partitions for the whole graph"
        val summary = QnnLogCapture.parseDelegationSummary(listOf(line))
        assertEquals(31, summary?.delegatedNodes)
        assertEquals(31, summary?.totalNodes)
        assertEquals(1, summary?.partitions)

        val assessment = QnnLogCapture.assess(
            listOf(
                "I adsprpc: remote_handle64_open: Successfully opened handle for libQnnDspV66Skel.so",
                line
            )
        )
        assertTrue(assessment.hasFullDelegation)
        assertTrue(assessment.isCleanInvocation)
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
        assertFalse(QnnLogCapture.assess(emptyList()).isCleanInvocation)
    }

    @Test
    fun mapsQnnDatatype232ToFloat32() {
        assertEquals("FLOAT32", QnnDataTypeNames.fromHex("232"))
        assertEquals("FLOAT32", QnnDataTypeNames.fromHex("0x0232"))
        assertNull(QnnDataTypeNames.fromHex("ffff"))
    }

    @Test
    fun qnnDspModelContractRejectsFloatModelsAndAcceptsUint8Io() {
        fun tensor(index: Int, name: String, type: String) =
            TensorSnapshot(
                index,
                name,
                listOf(1, 256, 256, 3),
                type,
                1,
                quantizationScale = if (type == "UINT8" || type == "INT8") 0.0078f else 0f,
                quantizationZeroPoint = if (type == "UINT8") 128 else 0
            )
        val floatContract = QnnDspTensorCompatibility(
            inputs = listOf(tensor(0, "image", "FLOAT32")),
            outputs = listOf(tensor(0, "scores", "FLOAT32"))
        )
        assertFalse(floatContract.isCompatible)
        assertEquals(2, floatContract.unsupportedTensors.size)
        val uint8Contract = QnnDspTensorCompatibility(
            inputs = listOf(tensor(0, "image", "UINT8")),
            outputs = listOf(tensor(0, "scores", "UINT8"))
        )
        assertTrue(uint8Contract.isCompatible)
        assertTrue(uint8Contract.unsupportedTensors.isEmpty())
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
