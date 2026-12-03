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
        assertEquals(4, report.dynamicSymbolCount)
        assertEquals("libOVRPlugin.so", report.soname)
        assertEquals(listOf("\$ORIGIN"), report.rpathEntries)
        assertEquals(listOf("\$ORIGIN/ovr"), report.runpathEntries)
        assertFalse(report.abiDirectoryMismatch)
        assertTrue(report.hasLegacyOvrEvidence)
    }

    @Test
    fun parsesOpenSaberQuestOvrPlugin141Arm64ImportBaseline() {
        val requiredVrApiImports = listOf(
            "vrapi_BeginFrame",
            "vrapi_CreateAndroidSurfaceSwapChain2",
            "vrapi_CreateSystemVulkan",
            "vrapi_CreateTextureSwapChain3",
            "vrapi_DestroyTextureSwapChain",
            "vrapi_EnterVrMode",
            "vrapi_EnumerateInputDevices",
            "vrapi_GetBoundaryGeometry",
            "vrapi_GetBoundaryOrientedBoundingBox",
            "vrapi_GetBoundaryTriggerState",
            "vrapi_GetBoundaryVisible",
            "vrapi_GetCurrentInputState",
            "vrapi_GetDeviceExtensionsVulkan",
            "vrapi_GetInputDeviceCapabilities",
            "vrapi_GetInputTrackingState",
            "vrapi_GetInstanceExtensionsVulkan",
            "vrapi_GetPredictedDisplayTime",
            "vrapi_GetPredictedTracking2",
            "vrapi_GetPropertyInt",
            "vrapi_GetSystemPropertyFloat",
            "vrapi_GetSystemPropertyFloatArray",
            "vrapi_GetSystemPropertyInt",
            "vrapi_GetSystemStatusFloat",
            "vrapi_GetSystemStatusInt",
            "vrapi_GetTextureSwapChainAndroidSurface",
            "vrapi_GetTextureSwapChainBufferFoveationVulkan",
            "vrapi_GetTextureSwapChainBufferVulkan",
            "vrapi_GetTextureSwapChainHandle",
            "vrapi_GetTextureSwapChainLength",
            "vrapi_GetTimeInSeconds",
            "vrapi_Initialize",
            "vrapi_LeaveVrMode",
            "vrapi_LocateTrackingSpace",
            "vrapi_RecenterPose",
            "vrapi_RequestBoundaryVisible",
            "vrapi_SetClockLevels",
            "vrapi_SetDisplayRefreshRate",
            "vrapi_SetExtraLatencyMode",
            "vrapi_SetHapticVibrationBuffer",
            "vrapi_SetHapticVibrationSimple",
            "vrapi_SetPerfThread",
            "vrapi_SetPropertyFloat",
            "vrapi_SetPropertyInt",
            "vrapi_SetRemoteEmulation",
            "vrapi_SetTextureSwapChainHandle",
            "vrapi_SetTrackingSpace",
            "vrapi_ShowSystemUI",
            "vrapi_Shutdown",
            "vrapi_SubmitFrame",
            "vrapi_SubmitFrame2",
            "vrapi_TestPointIsInBoundary",
            "vrapi_WaitFrame"
        )
        val requiredDependencies = listOf(
            "libvrapi.so",
            "libGLESv3.so",
            "libEGL.so",
            "liblog.so",
            "libandroid.so",
            "libmediandk.so",
            "libm.so",
            "libstdc++.so",
            "libdl.so",
            "libc.so"
        )
        val report = NativeElfDynamicInspector.inspect(
            "lib/arm64-v8a/libOVRPlugin.so",
            arm64ElfFixture(
                undefinedSymbols = requiredVrApiImports,
                neededLibraries = requiredDependencies,
                soname = "libOVRPlugin.so",
                rpath = "\$ORIGIN",
                runpath = "\$ORIGIN"
            )
        )

        assertTrue(report != null)
        assertEquals("arm64-v8a", report!!.abi)
        assertEquals(requiredDependencies.sorted(), report.neededLibraries)
        assertEquals(requiredVrApiImports.sorted(), report.importedLegacySymbols)
        assertEquals(53, report.dynamicSymbolCount)
        assertEquals("libOVRPlugin.so", report.soname)
        assertTrue(report.hasLegacyOvrEvidence)
        assertTrue(report.importedOpenXrSymbols.isEmpty())
    }

    @Test
    fun truncatedElfStillReportsItsHeaderButDoesNotInventDependencies() {
        val fixture = arm64ElfFixture()
        val truncated = fixture.copyOf(180)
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
    fun reportsArm32AbiWithoutAssumingArm64() {
        val report = NativeElfDynamicInspector.inspect(
            "lib/armeabi-v7a/libunity.so",
            arm32ElfFixture()
        )

        assertTrue(report != null)
        assertEquals(32, report!!.elfClassBits)
        assertEquals("armeabi-v7a", report.abi)
        assertTrue(report.neededLibraries.isEmpty())
    }

    @Test
    fun readsOnlyExternallyVisibleDefinedVrApiSymbolsAsExports() {
        val report = NativeElfDynamicInspector.inspect(
            "lib/arm64-v8a/libvrapi.so",
            arm64ElfFixture(
                undefinedSymbols = emptyList(),
                neededLibraries = listOf("liblog.so"),
                soname = "libvrapi.so",
                rpath = "",
                runpath = "",
                definedSymbols = listOf("vrapi_Initialize", "vrapi_EnterVrMode")
            )
        )

        assertTrue(report != null)
        assertTrue(report!!.dynamicSymbolsInspected)
        assertEquals(
            listOf("vrapi_EnterVrMode", "vrapi_Initialize"),
            report.exportedLegacySymbols
        )
        assertTrue(report.importedLegacySymbols.isEmpty())
    }

    @Test
    fun detectsMismatchBetweenAbiFolderAndElfMachine() {
        val report = NativeElfDynamicInspector.inspect(
            "lib/armeabi-v7a/libOVRPlugin.so",
            arm64ElfFixture()
        )

        assertTrue(report != null)
        assertEquals("arm64-v8a", report!!.abi)
        assertEquals("armeabi-v7a", report.packagedAbiDirectory)
        assertTrue(report.abiDirectoryMismatch)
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

    private fun arm32ElfFixture(): ByteArray {
        val headerSize = 52
        val programHeaderSize = 32
        val dynamicOffset = headerSize + programHeaderSize * 2
        val fileSize = dynamicOffset + 8
        val bytes = ByteArray(fileSize)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        bytes[0] = 0x7f
        bytes[1] = 'E'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        bytes[4] = 1
        bytes[5] = 1
        bytes[6] = 1
        buffer.putShort(18, 40.toShort())
        buffer.putInt(20, 1)
        buffer.putInt(28, headerSize)
        buffer.putShort(40, headerSize.toShort())
        buffer.putShort(42, programHeaderSize.toShort())
        buffer.putShort(44, 2.toShort())

        buffer.putInt(52, 1)
        buffer.putInt(56, 0)
        buffer.putInt(60, 0x1000)
        buffer.putInt(64, 0x1000)
        buffer.putInt(68, fileSize)
        buffer.putInt(72, fileSize)
        buffer.putInt(76, 7)
        buffer.putInt(80, 4096)

        buffer.putInt(84, 2)
        buffer.putInt(88, dynamicOffset)
        buffer.putInt(92, 0x1000 + dynamicOffset)
        buffer.putInt(96, 0x1000 + dynamicOffset)
        buffer.putInt(100, 8)
        buffer.putInt(104, 8)
        buffer.putInt(108, 6)
        buffer.putInt(112, 4)
        buffer.putInt(dynamicOffset, 0)
        buffer.putInt(dynamicOffset + 4, 0)
        return bytes
    }

    private fun arm64ElfFixture(
        undefinedSymbols: List<String> = listOf(
            "vrapi_Initialize",
            "ovrp_Initialize2",
            "xrCreateInstance"
        ),
        neededLibraries: List<String> = listOf("libvrapi.so", "libandroid.so"),
        soname: String = "libOVRPlugin.so",
        rpath: String = "\$ORIGIN",
        runpath: String = "\$ORIGIN/ovr",
        definedSymbols: List<String> = emptyList()
    ): ByteArray {
        val strings = (
            neededLibraries + undefinedSymbols + definedSymbols + listOf(soname, rpath, runpath)
        ).distinct()
        val stringTable = ByteArray(1) + strings.joinToString("\u0000", postfix = "\u0000")
            .toByteArray(Charsets.ISO_8859_1)
        val nameOffsets = mutableMapOf<String, Int>()
        var offset = 1
        strings.forEach { name ->
            nameOffsets[name] = offset
            offset += name.length + 1
        }

        val symbolCount = undefinedSymbols.size + definedSymbols.size + 1
        val headerSize = 64
        val programHeaderSize = 56
        val programHeaderCount = 2
        val dynamicOffset = headerSize + programHeaderSize * programHeaderCount
        val dynamicEntries = buildList {
            neededLibraries.forEach { add(1L to nameOffsets.getValue(it).toLong()) }
            add(5L to 0L)
            add(10L to stringTable.size.toLong())
            add(6L to 0L)
            add(11L to 24L)
            add(4L to 0L)
            add(14L to nameOffsets.getValue(soname).toLong())
            add(15L to nameOffsets.getValue(rpath).toLong())
            add(29L to nameOffsets.getValue(runpath).toLong())
            add(0L to 0L)
        }
        val dynamicSize = dynamicEntries.size * 16
        val stringTableOffset = dynamicOffset + dynamicSize
        val symbolTableOffset = (stringTableOffset + stringTable.size + 7) and -8
        val symbolTableSize = symbolCount * 24
        val hashOffset = (symbolTableOffset + symbolTableSize + 3) and -4
        val hashSize = (symbolCount + 3) * 4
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

        val dynamicWithAddresses = dynamicEntries.map { entry ->
            when (entry.first) {
                5L -> entry.first to (0x1000L + stringTableOffset)
                6L -> entry.first to (0x1000L + symbolTableOffset)
                4L -> entry.first to (0x1000L + hashOffset)
                else -> entry
            }
        }
        dynamicWithAddresses.forEachIndexed { index, entry ->
            buffer.putLong(dynamicOffset + index * 16, entry.first)
            buffer.putLong(dynamicOffset + index * 16 + 8, entry.second)
        }

        stringTable.copyInto(bytes, stringTableOffset)

        undefinedSymbols.forEachIndexed { index, name ->
            val symbol = symbolTableOffset + (index + 1) * 24
            buffer.putInt(symbol, nameOffsets.getValue(name))
            buffer.put(symbol + 4, 0x12.toByte())
            buffer.put(symbol + 5, 0.toByte())
            buffer.putShort(symbol + 6, 0)
        }
        definedSymbols.forEachIndexed { index, name ->
            val symbol = symbolTableOffset + (undefinedSymbols.size + index + 1) * 24
            buffer.putInt(symbol, nameOffsets.getValue(name))
            buffer.put(symbol + 4, 0x12.toByte())
            buffer.put(symbol + 5, 0.toByte())
            buffer.putShort(symbol + 6, 1)
        }

        buffer.putInt(hashOffset, 1)
        buffer.putInt(hashOffset + 4, symbolCount)
        buffer.putInt(hashOffset + 8, 0)
        repeat(symbolCount) { index ->
            buffer.putInt(hashOffset + 12 + index * 4, 0)
        }
        return bytes
    }
}
