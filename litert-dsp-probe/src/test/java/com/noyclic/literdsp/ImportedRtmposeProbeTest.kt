package com.noyclic.literdsp

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImportedRtmposeProbeTest {
    @get:Rule val folder = TemporaryFolder()

    private fun payload(): ByteArray =
        byteArrayOf(12, 0, 0, 0, 84, 70, 76, 51, 0, 0, 0, 0, 1, 2, 3, 4)

    @Test fun importKeepsLastVerifiedModelWhenReplacementIsInvalid() {
        val store = ImportedRtmposeModelStore(folder.newFolder(), maxBytes = 32)
        val first = store.importModel(ByteArrayInputStream(payload()))
        assertArrayEquals(payload(), first.file.readBytes())
        assertEquals(64, first.sha256.length)
        assertEquals(first, store.verifiedSelection())
        assertThrows(IllegalArgumentException::class.java) {
            store.importModel(ByteArrayInputStream(ByteArray(16)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.importModel(ByteArrayInputStream(payload() + ByteArray(32)))
        }
        assertEquals(first, store.verifiedSelection())
    }

    @Test fun importsNewBytesAndRejectsSelectionTampering() {
        val store = ImportedRtmposeModelStore(folder.newFolder())
        val first = store.importModel(ByteArrayInputStream(payload()))
        val next = store.importModel(ByteArrayInputStream(payload() + byteArrayOf(9)))
        assertNotEquals(first.sha256, next.sha256)
        assertFalse(first.file.exists())
        assertEquals(next, store.verifiedSelection())
        next.file.writeBytes(payload())
        assertThrows(IllegalArgumentException::class.java) { store.verifiedSelection() }
    }

    @Test fun preflightRejectsUnrelatedQuantizedModelsAndBadScales() {
        val input = TensorSnapshot(0, "input", listOf(1, 3, 256, 256), "INT8", 196608, 0.02f)
        val x = TensorSnapshot(0, "simcc_x", listOf(1, 21, 512), "INT8", 10752, 0.02f)
        val y = x.copy(index = 1, name = "simcc_y")
        RtmposeDspModelContract.validate(listOf(input), listOf(x, y))
        assertThrows(IllegalArgumentException::class.java) {
            RtmposeDspModelContract.validate(listOf(input.copy(shape = listOf(1, 224, 224, 3))), listOf(x, y))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RtmposeDspModelContract.validate(listOf(input), listOf(x.copy(bytes = 1), y))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RtmposeDspModelContract.validate(listOf(input), listOf(x, y.copy(quantizationScale = Float.NaN)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RtmposeDspModelContract.validate(listOf(input), listOf(x))
        }
    }
}
