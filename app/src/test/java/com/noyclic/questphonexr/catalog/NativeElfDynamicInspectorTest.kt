package com.noyclic.questphonexr.catalog

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeElfDynamicInspectorTest {

    @Test
    fun parsesArm64NeededLibrariesAndUndefinedOvrSymbols() {
        val report = NativeElfDynamicInspector.inspect(
            "lib/arm64-v8a/libOVRPlugin.so",
            arm64ElfFixture()
        )

        assertTrue(report != null)
        assertEquals(64, report!!.elfClassBits)
        assertEquals("arm64-v8a", report.abi)
        assertEquals(
            listOf("libandroid.so", "libvrapi.so"),
            report.neededLibraries
        )
        assertEquals(
            listOf("ovrp_Initialize2", "vrapi_Initialize"),
            report.importedLegacySymbols
        )
        assertEquals(listOf("xrCreateInstance"), report.importedOpenXrSymbols)
        assertEquals(3, report.dynamicSymbolCount)
        assertFalse(report.hasLegacyOvrEvidence.not())
    }

    @Test
    fun truncatedElfStillReportsItsHeaderButDoesNotInventDependencies() {
        val fixture = arm64ElfFixture()
        val truncated = fixture.copyOf(90)
        val report = NativeElfDynamicInspector.inspect(
            "lib/arm64-v8a/libunity.so",
            truncated,
            inputTruncated = true
        )

        assertTrue(report != null)
        assertEquals("arm64-v8a", report!!.abi)
        assertTrue(report.inputTruncated)
        assertTrue(report.neededLibraries.isEmpty())
        assertTrue(report.importedLegacySymbols.isEmpty())
    }

    @Test
    fun rejectsNonElfAndInvalidProgramHeaderRanges() {
        assertNull(
            NativeElfDynamicInspector.inspect(
                "lib/arm64-v8a/libnot-elf.so",
                byteArrayOf(1, 2, 3, 4, 5)
            )
        )

        val malformed = arm64ElfFixture()
        ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN).putLong(32, Long.MAX_VALUE)
        assertNull(
            NativeElfDynamicInspector.inspect(
                "lib/arm64-v8a/libbad.so",
                malformed
            )
        )
    }

    private fun arm64ElfFixture(): ByteArray {
        val neededNames = listOf(
            "" to 0,
            "libvrapi.so" to 0,
            "libandroid.so" to 0,
            "vrapi_Initialize" to 0,
            "ovrp_Initialize2" to 0,
            "xrCreateInstance" to 0
        )
        val stringTable = ByteArray(1) + buildString {
            neededNames.drop(1).forEach { append(it.first).append('\u0000') }
        }.toByteArray(Charsets.ISO_8859_1)
        val nameOffsets = mutableMapOf<String, Int>()
        var offset = 1
        neededNames.drop(1).forEach { (name, _) ->
            nameOffsets[name] = offset
            offset += name.length + 1
        }

        val headerSize = 64
        val programHeaderSize = 56
        val programHeaderCount = 2
        val dynamicOffset = headerSize + programHeaderSize * programHeaderCount
        val dynamicEntries = listOf(
            1L to nameOffsets.getValue("libvrapi.so").toLong(),
            1L to nameOffsets.getValue("libandroid.so").toLong(),
            5L to 0L,
            10L to stringTable.size.toLong(),
            6L to 0L,
            11L to 24L,
            4L to 0L,
            0L to 0L
        )
        val dynamicSize = dynamicEntries.size * 16
        val stringTableOffset = dynamicOffset + dynamicSize
        val symbolTableOffset = (stringTableOffset + stringTable.size + 7) and -8
        val symbolTableSize = 3 * 24
        val hashOffset = (symbolTableOffset + symbolTableSize + 3) and -4
        val hashSize = 6 * 4
        val fileSize = hashOffset + hashSize
        val bytes = ByteArray(fileSize)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        bytes[0] = 0x7f
        bytes[1] = 'E'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        bytes[4] = 2
        bytes[5] = 1
        bytes[6] = 1
        buffer.putShort(18, 183.toShort())
        buffer.putInt(20, 1)
        buffer.putLong(32, 64L)
        buffer.putShort(52, 64.toShort())
        buffer.putShort(54, 56.toShort())
        buffer.putShort(56, programHeaderCount.toShort())

        // A single PT_LOAD maps the whole object into one virtual address range.
        buffer.putInt(64, 1)
        buffer.putInt(68, 7)
        buffer.putLong(72, 0L)
        buffer.putLong(80, 0x1000L)
        buffer.putLong(88, 0x1000L)
        buffer.putLong(96, fileSize.toLong())
        buffer.putLong(104, fileSize.toLong())
        buffer.putLong(112, 4096L)

        // PT_DYNAMIC points at the dynamic tags immediately after the headers.
        buffer.putInt(120, 2)
        buffer.putInt(124, 6)
        buffer.putLong(128, dynamicOffset.toLong())
        buffer.putLong(136, 0x1000L + dynamicOffset)
        buffer.putLong(144, 0x1000L + dynamicOffset)
        buffer.putLong(152, dynamicSize.toLong())
        buffer.putLong(160, dynamicSize.toLong())
        buffer.putLong(168, 8L)

        val dynamicWithAddresses = dynamicEntries.mapIndexed { index, entry ->
            when (index) {
                2 -> entry.first to (0x1000L + stringTableOffset)
                4 -> entry.first to (0x1000L + symbolTableOffset)
                6 -> entry.first to (0x1000L + hashOffset)
                else -> entry
            }
        }
        dynamicWithAddresses.forEachIndexed { index, entry ->
            buffer.putLong(dynamicOffset + index * 16, entry.first)
            buffer.putLong(dynamicOffset + index * 16 + 8, entry.second)
        }

        stringTable.copyInto(bytes, stringTableOffset)

        fun putSymbol(index: Int, name: String) {
            val symbol = symbolTableOffset + index * 24
            buffer.putInt(symbol, nameOffsets.getValue(name))
            buffer.put( symbol + 4, 0x12.toByte())
            buffer.put( symbol + 5, 0)
            buffer.putShort(symbol + 6, 0)
        }
        putSymbol(1, "vrapi_Initialize")
        putSymbol(2, "ovrp_Initialize2")
        // The small table exposes a 3rd undefined symbol with an OpenXR entrypoint name.
        val xrName = "xrCreateInstance"
        val xrNameOffset = nameOffsets.getValue(xrName)
        buffer.putInt(symbolTableOffset + 2 * 24, xrNameOffset)

        buffer.putInt(hashOffset, 1)
        buffer.putInt(hashOffset + 4, 3)
        buffer.putInt(hashOffset + 8, 1)
        buffer.putInt(hashOffset + 12, 0)
        buffer.putInt(hashOffset + 16, 0)
        buffer.putInt(hashOffset + 20, 0)
        return bytes
    }
}
