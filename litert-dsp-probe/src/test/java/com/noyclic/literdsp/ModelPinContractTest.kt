package com.noyclic.literdsp

import org.junit.Assert.assertEquals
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
    fun bothModelsArePinnedToOneImmutableSourceRevision() {
        assertEquals(40, ModelStore.REVISION.length)
        assertTrue(ModelStore.REVISION.matches(Regex("[0-9a-f]{40}")))
        assertTrue(ModelStore.DETECTOR_SHA256 != ModelStore.LANDMARK_SHA256)
    }
}
