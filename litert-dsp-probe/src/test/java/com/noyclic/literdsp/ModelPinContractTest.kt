package com.noyclic.literdsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelPinContractTest {
    @Test
    fun detectorPinIsACompleteSha256AndPositiveLength() {
        assertEquals(64, ModelStore.DETECTOR_SHA256.length)
        assertTrue(ModelStore.DETECTOR_SHA256.matches(Regex("[0-9a-f]{64}")))
        assertTrue(ModelStore.DETECTOR_SIZE > 0)
    }

    @Test
    fun landmarkPinIsACompleteSha256AndPositiveLength() {
        assertEquals(64, ModelStore.LANDMARK_SHA256.length)
        assertTrue(ModelStore.LANDMARK_SHA256.matches(Regex("[0-9a-f]{64}")))
        assertTrue(ModelStore.LANDMARK_SIZE > 0)
    }

    @Test
    fun bothHandModelsArePinnedToOneImmutableSourceRevision() {
        assertEquals(40, ModelStore.REVISION.length)
        assertTrue(ModelStore.REVISION.matches(Regex("[0-9a-f]{40}")))
        assertTrue(ModelStore.DETECTOR_SHA256 != ModelStore.LANDMARK_SHA256)
    }

    @Test
    fun mobileNetControlIsPinnedToAnImmutableGitBlob() {
        assertEquals(40, ModelStore.MOBILENET_REVISION.length)
        assertTrue(ModelStore.MOBILENET_REVISION.matches(Regex("[0-9a-f]{40}")))
        assertEquals(4_276_352L, ModelStore.MOBILENET_SIZE)
        assertEquals(40, ModelStore.MOBILENET_GIT_BLOB_SHA1.length)
        assertTrue(ModelStore.MOBILENET_GIT_BLOB_SHA1.matches(Regex("[0-9a-f]{40}")))
    }

    @Test
    fun gitBlobSha1MatchesKnownGitObject() {
        assertEquals(
            "ce013625030ba8dba906f756967f9e9ca394464a",
            ModelStore.gitBlobSha1("hello\n".toByteArray(Charsets.UTF_8))
        )
    }

    @Test
    fun dspCompatibilityAcceptsSignedAndUnsignedQuantizedEightBitTensors() {
        val input = TensorSnapshot(0, "input", listOf(1, 224, 224, 3), "UINT8", 150_528, 0.0078f, 128)
        val output = TensorSnapshot(0, "output", listOf(1, 1001), "INT8", 1_001, 0.0039f, 0)
        assertTrue(QnnDspTensorCompatibility(listOf(input), listOf(output)).isCompatible)
    }

    @Test
    fun dspCompatibilityRejectsFloatAndInvalidQuantizationMetadata() {
        val floatInput = TensorSnapshot(0, "float", listOf(1, 224, 224, 3), "FLOAT32", 602_112)
        val unquantizedInt8 = TensorSnapshot(0, "int8", listOf(1, 10), "INT8", 10, 0f, 0)
        assertFalse(QnnDspTensorCompatibility(listOf(floatInput), listOf(unquantizedInt8)).isCompatible)
    }
}
