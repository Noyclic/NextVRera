package com.noyclic.literdsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteOrder

class ElfHeaderInspectorTest {
    @Test
    fun recognizesHexagonElf32Header() {
        val result = ElfHeaderInspector.inspectHeader(
            elfHeader(elfClass = 1, dataEncoding = 1, machine = 164)
        )
        assertTrue(result.isElf)
        assertEquals(ElfClass.ELF32, result.elfClass)
        assertEquals(ElfMachine.HEXAGON, result.machine)
        assertEquals(164, result.machineId)
        assertEquals(ByteOrder.LITTLE_ENDIAN, result.byteOrder)
    }

    @Test
    fun recognizesAarch64Elf64Header() {
        val result = ElfHeaderInspector.inspectHeader(
            elfHeader(elfClass = 2, dataEncoding = 1, machine = 183)
        )
        assertTrue(result.isElf)
        assertEquals(ElfClass.ELF64, result.elfClass)
        assertEquals(ElfMachine.AARCH64, result.machine)
    }

    @Test
    fun recognizesArm32Header() {
        val result = ElfHeaderInspector.inspectHeader(
            elfHeader(elfClass = 1, dataEncoding = 1, machine = 40)
        )
        assertEquals(ElfMachine.ARM, result.machine)
    }

    @Test
    fun recognizesBigEndianHeaderWithoutAssumingItIsLoadable() {
        val result = ElfHeaderInspector.inspectHeader(
            elfHeader(elfClass = 1, dataEncoding = 2, machine = 164)
        )
        assertTrue(result.isElf)
        assertEquals(ByteOrder.BIG_ENDIAN, result.byteOrder)
        assertEquals(ElfMachine.HEXAGON, result.machine)
    }

    @Test
    fun rejectsBadMagic() {
        val bytes = elfHeader(1, 1, 164)
        bytes[1] = 'X'.code.toByte()
        val result = ElfHeaderInspector.inspectHeader(bytes)
        assertFalse(result.isElf)
        assertEquals(ElfMachine.UNKNOWN, result.machine)
    }

    @Test
    fun rejectsShortHeader() {
        val result = ElfHeaderInspector.inspectHeader(byteArrayOf(0x7f, 0x45, 0x4c))
        assertFalse(result.isElf)
        assertTrue(result.error.orEmpty().contains("short"))
    }

    @Test
    fun unknownMachineRemainsUnknown() {
        val result = ElfHeaderInspector.inspectHeader(elfHeader(2, 1, 0x7fff))
        assertEquals(ElfMachine.UNKNOWN, result.machine)
        assertEquals(0x7fff, result.machineId)
    }

    private fun elfHeader(elfClass: Int, dataEncoding: Int, machine: Int): ByteArray =
        ByteArray(64).apply {
            this[0] = 0x7f
            this[1] = 'E'.code.toByte()
            this[2] = 'L'.code.toByte()
            this[3] = 'F'.code.toByte()
            this[4] = elfClass.toByte()
            this[5] = dataEncoding.toByte()
            this[6] = 1
            if (dataEncoding == 1) {
                this[18] = (machine and 0xff).toByte()
                this[19] = ((machine ushr 8) and 0xff).toByte()
            } else {
                this[18] = ((machine ushr 8) and 0xff).toByte()
                this[19] = (machine and 0xff).toByte()
            }
            this[20] = 1
        }
}
