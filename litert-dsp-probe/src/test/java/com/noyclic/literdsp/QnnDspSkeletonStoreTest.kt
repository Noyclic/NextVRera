package com.noyclic.literdsp

import java.nio.ByteOrder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QnnDspSkeletonStoreTest {
    @Test
    fun acceptsLittleEndianElf32HexagonSkeleton() {
        val header = elfHeader(elfClass = 1, data = 1, machine = 164)
        assertTrue(QnnDspSkeletonStore.isCompatibleSkeleton(ElfHeaderInspector.inspectHeader(header)))
    }

    @Test
    fun rejectsArm64HostLibraryAsDspSkeleton() {
        val header = elfHeader(elfClass = 2, data = 1, machine = 183)
        assertFalse(QnnDspSkeletonStore.isCompatibleSkeleton(ElfHeaderInspector.inspectHeader(header)))
    }

    @Test
    fun rejectsWrongHexagonElfClassOrEndianness() {
        assertFalse(QnnDspSkeletonStore.isCompatibleSkeleton(
            ElfHeaderInspector.inspectHeader(elfHeader(elfClass = 2, data = 1, machine = 164))
        ))
        assertFalse(QnnDspSkeletonStore.isCompatibleSkeleton(
            ElfHeaderInspector.inspectHeader(elfHeader(elfClass = 1, data = 2, machine = 164))
        ))
    }

    private fun elfHeader(elfClass: Int, data: Int, machine: Int): ByteArray =
        ByteArray(64).apply {
            this[0] = 0x7f.toByte()
            this[1] = 'E'.code.toByte()
            this[2] = 'L'.code.toByte()
            this[3] = 'F'.code.toByte()
            this[4] = elfClass.toByte()
            this[5] = data.toByte()
            this[6] = 1
            if (data == 1) {
                this[18] = (machine and 0xff).toByte()
                this[19] = ((machine ushr 8) and 0xff).toByte()
            } else {
                this[18] = ((machine ushr 8) and 0xff).toByte()
                this[19] = (machine and 0xff).toByte()
            }
            this[20] = 1
        }
}
