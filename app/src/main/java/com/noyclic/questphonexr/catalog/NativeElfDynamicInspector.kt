package com.noyclic.questphonexr.catalog

import java.nio.ByteBuffer
import java.nio.ByteOrder

private val KNOWN_ANDROID_ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")

/**
 * Bounded, read-only view of one APK ELF object's dynamic-link contract.
 *
 * This parser never loads or executes native code. It reads PT_DYNAMIC,
 * DT_NEEDED and undefined symbols from .dynsym when the required hash table
 * is available. These are link-time declarations, not proof that a call runs.
 */
data class NativeElfDynamicReport(
    val archivePath: String,
    val elfClassBits: Int,
    val machine: Int,
    val abi: String,
    val neededLibraries: List<String>,
    val importedLegacySymbols: List<String>,
    val importedOpenXrSymbols: List<String>,
    val dynamicSymbolCount: Int?,
    val inputTruncated: Boolean,
    val exportedLegacySymbols: List<String> = emptyList(),
    val dynamicSymbolsInspected: Boolean = false,
    val soname: String? = null,
    val rpathEntries: List<String> = emptyList(),
    val runpathEntries: List<String> = emptyList()
) {
    val packagedAbiDirectory: String?
        get() {
            if (!archivePath.startsWith("lib/")) return null
            return archivePath.removePrefix("lib/").substringBefore('/').takeIf {
                it in KNOWN_ANDROID_ABIS
            }
        }

    val abiDirectoryMismatch: Boolean
        get() {
            val packaged = packagedAbiDirectory ?: return false
            return abi in KNOWN_ANDROID_ABIS && packaged != abi
        }

    val hasLegacyOvrEvidence: Boolean
        get() = neededLibraries.any {
            it.equals("libvrapi.so", true) ||
                it.equals("libvrintegrationloader.so", true) ||
                it.equals("libOVRPlugin.so", true)
        } || importedLegacySymbols.isNotEmpty() || exportedLegacySymbols.isNotEmpty()
}

internal object NativeElfDynamicInspector {
    private const val ELF_MAGIC_0 = 0x7f
    private const val ELF_MAGIC_1 = 0x45
    private const val ELF_MAGIC_2 = 0x4c
    private const val ELF_MAGIC_3 = 0x46
    private const val ELFCLASS32 = 1
    private const val ELFCLASS64 = 2
    private const val ELFDATA2LSB = 1
    private const val ELFDATA2MSB = 2
    private const val PT_LOAD = 1L
    private const val PT_DYNAMIC = 2L
    private const val DT_NULL = 0L
    private const val DT_NEEDED = 1L
    private const val DT_HASH = 4L
    private const val DT_STRTAB = 5L
    private const val DT_SYMTAB = 6L
    private const val DT_STRSZ = 10L
    private const val DT_SYMENT = 11L
    private const val DT_SONAME = 14L
    private const val DT_RPATH = 15L
    private const val DT_RUNPATH = 29L
    private const val DT_GNU_HASH = 0x6ffffef5L
    private const val MAX_PROGRAM_HEADERS = 4096
    private const val MAX_DYNAMIC_ENTRIES = 8192
    private const val MAX_DYNAMIC_SYMBOLS = 100_000
    private const val MAX_NEEDED_LIBRARIES = 128
    private const val MAX_IMPORTED_SYMBOLS = 512
    private const val MAX_STRING_LENGTH = 512

    private data class LoadSegment(
        val virtualAddress: Long,
        val fileOffset: Long,
        val fileSize: Long
    )

    private data class DynamicTable(
        val values: MutableMap<Long, Long> = mutableMapOf(),
        val neededOffsets: MutableList<Long> = mutableListOf()
    )

    private class Reader(
        private val bytes: ByteArray,
        private val order: ByteOrder
    ) {
        private val buffer = ByteBuffer.wrap(bytes).order(order)

        fun range(offset: Long, size: Long): Boolean =
            offset >= 0L && size >= 0L &&
                offset <= bytes.size.toLong() &&
                size <= bytes.size.toLong() - offset

        fun u8(offset: Long): Int? {
            if (!range(offset, 1L)) return null
            return bytes[offset.toInt()].toInt() and 0xff
        }

        fun u16(offset: Long): Int? {
            if (!range(offset, 2L)) return null
            return buffer.getShort(offset.toInt()).toInt() and 0xffff
        }

        fun u32(offset: Long): Long? {
            if (!range(offset, 4L)) return null
            return buffer.getInt(offset.toInt()).toLong() and 0xffffffffL
        }

        fun i32(offset: Long): Int? {
            if (!range(offset, 4L)) return null
            return buffer.getInt(offset.toInt())
        }

        fun u64(offset: Long): Long? {
            if (!range(offset, 8L)) return null
            val value = buffer.getLong(offset.toInt())
            return value.takeIf { it >= 0L }
        }

        fun word(offset: Long, bits: Int): Long? =
            if (bits == 64) u64(offset) else u32(offset)

        fun cString(offset: Long, maximumLength: Int = MAX_STRING_LENGTH): String? {
            if (!range(offset, 1L)) return null
            val available = minOf(
                maximumLength.toLong(),
                bytes.size.toLong() - offset
            ).toInt()
            var end = 0
            while (end < available && bytes[offset.toInt() + end].toInt() != 0) end++
            if (end == available) return null
            return String(bytes, offset.toInt(), end, Charsets.ISO_8859_1)
                .takeIf { it.isNotBlank() }
        }
    }

    fun inspect(
        archivePath: String,
        bytes: ByteArray,
        inputTruncated: Boolean = false
    ): NativeElfDynamicReport? {
        if (bytes.size < 52) return null
        if (
            (bytes[0].toInt() and 0xff) != ELF_MAGIC_0 ||
            (bytes[1].toInt() and 0xff) != ELF_MAGIC_1 ||
            (bytes[2].toInt() and 0xff) != ELF_MAGIC_2 ||
            (bytes[3].toInt() and 0xff) != ELF_MAGIC_3
        ) return null

        val elfClass = bytes[4].toInt() and 0xff
        val dataEncoding = bytes[5].toInt() and 0xff
        if (elfClass != ELFCLASS32 && elfClass != ELFCLASS64) return null
        if (dataEncoding != ELFDATA2LSB && dataEncoding != ELFDATA2MSB) return null
        val bits = if (elfClass == ELFCLASS64) 64 else 32
        val headerSize = if (bits == 64) 64L else 52L
        if (bytes.size.toLong() < headerSize) return null

        val reader = Reader(
            bytes,
            if (dataEncoding == ELFDATA2LSB) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        )
        val machine = reader.u16(18L) ?: return null
        val programHeaderOffset = reader.word(if (bits == 64) 32L else 28L, bits)
            ?: return null
        val programHeaderEntrySize = reader.u16(if (bits == 64) 54L else 42L) ?: return null
        val programHeaderCount = reader.u16(if (bits == 64) 56L else 44L) ?: return null
        if (
            programHeaderCount <= 0 ||
            programHeaderCount > MAX_PROGRAM_HEADERS ||
            programHeaderEntrySize < (if (bits == 64) 56 else 32)
        ) return null

        val minimumProgramTableSize =
            programHeaderEntrySize.toLong() * programHeaderCount.toLong()
        if (!reader.range(programHeaderOffset, minimumProgramTableSize)) return null

        val loadSegments = mutableListOf<LoadSegment>()
        var dynamicOffset: Long? = null
        var dynamicSize = 0L
        for (index in 0 until programHeaderCount) {
            val offset = programHeaderOffset +
                index.toLong() * programHeaderEntrySize.toLong()
            val type = reader.u32(offset) ?: return null
            val fileOffset: Long
            val virtualAddress: Long
            val fileSize: Long
            if (bits == 64) {
                fileOffset = reader.u64(offset + 8L) ?: continue
                virtualAddress = reader.u64(offset + 16L) ?: continue
                fileSize = reader.u64(offset + 32L) ?: continue
            } else {
                fileOffset = reader.u32(offset + 4L) ?: continue
                virtualAddress = reader.u32(offset + 8L) ?: continue
                fileSize = reader.u32(offset + 16L) ?: continue
            }
            if (type == PT_LOAD && fileSize > 0L) {
                if (reader.range(fileOffset, fileSize)) {
                    loadSegments += LoadSegment(virtualAddress, fileOffset, fileSize)
                }
            } else if (type == PT_DYNAMIC) {
                dynamicOffset = fileOffset
                dynamicSize = fileSize
            }
        }

        val abi = when (machine) {
            183 -> if (bits == 64) "arm64-v8a" else "arm64-class-mismatch"
            40 -> if (bits == 32) "armeabi-v7a" else "arm-class-mismatch"
            62 -> if (bits == 64) "x86_64" else "x86_64-class-mismatch"
            3 -> if (bits == 32) "x86" else "x86-class-mismatch"
            else -> "unknown"
        }

        if (dynamicOffset == null || dynamicSize <= 0L) {
            return NativeElfDynamicReport(
                archivePath, bits, machine, abi, emptyList(), emptyList(),
                emptyList(), null, inputTruncated
            )
        }

        val entrySize = if (bits == 64) 16L else 8L
        if (!reader.range(dynamicOffset, dynamicSize)) {
            return NativeElfDynamicReport(
                archivePath, bits, machine, abi, emptyList(), emptyList(),
                emptyList(), null, true
            )
        }

        val dynamic = DynamicTable()
        val entryCount = minOf(dynamicSize / entrySize, MAX_DYNAMIC_ENTRIES.toLong()).toInt()
        for (index in 0 until entryCount) {
            val offset = dynamicOffset + index.toLong() * entrySize
            val tag = if (bits == 64) reader.u64(offset) else reader.i32(offset)?.toLong()
            val value = reader.word(offset + if (bits == 64) 8L else 4L, bits)
            if (tag == null || value == null) break
            if (tag == DT_NULL) break
            if (tag == DT_NEEDED && dynamic.neededOffsets.size < MAX_NEEDED_LIBRARIES) {
                dynamic.neededOffsets += value
            } else {
                dynamic.values[tag] = value
            }
        }

        val stringTableAddress = dynamic.values[DT_STRTAB]
        val stringTableSize = dynamic.values[DT_STRSZ]
        val stringTableOffset = if (stringTableAddress != null && stringTableSize != null) {
            mapVirtualAddress(loadSegments, stringTableAddress, stringTableSize, reader)
        } else null

        fun dynamicString(tag: Long): String? {
            val relative = dynamic.values[tag] ?: return null
            val base = stringTableOffset ?: return null
            val size = stringTableSize ?: return null
            if (relative >= size) return null
            return reader.cString(base + relative)
        }

        fun dynamicPathEntries(tag: Long): List<String> =
            dynamicString(tag)
                ?.split(':')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()

        val needed = if (stringTableOffset == null) {
            emptyList()
        } else {
            dynamic.neededOffsets.mapNotNull { relative ->
                if (relative >= (stringTableSize ?: 0L)) null
                else reader.cString(stringTableOffset + relative)
            }.distinct().sorted()
        }
        val soname = dynamicString(DT_SONAME)
        val rpathEntries = dynamicPathEntries(DT_RPATH)
        val runpathEntries = dynamicPathEntries(DT_RUNPATH)

        val symbolTableAddress = dynamic.values[DT_SYMTAB]
        val symbolEntrySize = dynamic.values[DT_SYMENT]
            ?: if (bits == 64) 24L else 16L
        val symbolCount = if (
            symbolTableAddress != null &&
            symbolEntrySize >= (if (bits == 64) 24L else 16L)
        ) {
            val sysv = dynamic.values[DT_HASH]?.let {
                readSysvSymbolCount(reader, loadSegments, it)
            }
            val gnu = dynamic.values[DT_GNU_HASH]?.let {
                readGnuSymbolCount(reader, loadSegments, it, bits)
            }
            listOfNotNull(sysv, gnu).maxOrNull()
        } else null

        val legacyImports = mutableSetOf<String>()
        val legacyExports = mutableSetOf<String>()
        val openXrImports = mutableSetOf<String>()
        var dynamicSymbolsInspected = false
        if (
            stringTableOffset != null &&
            symbolTableAddress != null &&
            symbolCount != null &&
            symbolCount <= MAX_DYNAMIC_SYMBOLS
        ) {
            val symbolTableOffset = mapVirtualAddress(
                loadSegments,
                symbolTableAddress,
                symbolEntrySize * symbolCount.toLong(),
                reader
            )
            if (symbolTableOffset != null) {
                dynamicSymbolsInspected = true
                for (index in 1 until symbolCount) {
                    val symbolOffset = symbolTableOffset + index.toLong() * symbolEntrySize
                    val nameOffset = reader.u32(symbolOffset) ?: break
                    if (nameOffset == 0L || nameOffset >= (stringTableSize ?: 0L)) continue
                    val infoOffset = symbolOffset + if (bits == 64) 4L else 12L
                    val otherOffset = infoOffset + 1L
                    val sectionIndexOffset = symbolOffset + if (bits == 64) 6L else 14L
                    val info = reader.u8(infoOffset) ?: continue
                    val other = reader.u8(otherOffset) ?: continue
                    val sectionIndex = reader.u16(sectionIndexOffset) ?: continue
                    val binding = info ushr 4
                    val visibility = other and 0x3
                    if (binding == 0) continue
                    val name = reader.cString(stringTableOffset + nameOffset) ?: continue
                    val isLegacy = name.startsWith("vrapi_") || name.startsWith("ovrp_")
                    if (sectionIndex == 0) {
                        if (isLegacy && legacyImports.size < MAX_IMPORTED_SYMBOLS) {
                            legacyImports += name
                        }
                        if (name in OPENXR_DYNAMIC_IMPORTS && openXrImports.size < MAX_IMPORTED_SYMBOLS) {
                            openXrImports += name
                        }
                    } else if (
                        isLegacy &&
                        binding in setOf(1, 2) &&
                        visibility in setOf(0, 3) &&
                        legacyExports.size < MAX_IMPORTED_SYMBOLS
                    ) {
                        legacyExports += name
                    }
                }
            }
        }

        return NativeElfDynamicReport(
            archivePath = archivePath,
            elfClassBits = bits,
            machine = machine,
            abi = abi,
            neededLibraries = needed,
            importedLegacySymbols = legacyImports.sorted(),
            importedOpenXrSymbols = openXrImports.sorted(),
            dynamicSymbolCount = symbolCount?.toInt(),
            inputTruncated = inputTruncated,
            exportedLegacySymbols = legacyExports.sorted(),
            dynamicSymbolsInspected = dynamicSymbolsInspected,
            soname = soname,
            rpathEntries = rpathEntries,
            runpathEntries = runpathEntries
        )
    }

    private fun mapVirtualAddress(
        segments: List<LoadSegment>,
        address: Long,
        size: Long,
        reader: Reader
    ): Long? {
        if (size < 0L) return null
        for (segment in segments) {
            if (address < segment.virtualAddress) continue
            val delta = address - segment.virtualAddress
            if (delta > segment.fileSize || size > segment.fileSize - delta) continue
            val offset = segment.fileOffset + delta
            if (reader.range(offset, size)) return offset
        }
        return null
    }

    private fun readSysvSymbolCount(
        reader: Reader,
        segments: List<LoadSegment>,
        hashAddress: Long
    ): Long? {
        val offset = mapVirtualAddress(segments, hashAddress, 8L, reader) ?: return null
        val chainCount = reader.u32(offset + 4L) ?: return null
        return chainCount.takeIf { it in 1L..MAX_DYNAMIC_SYMBOLS.toLong() }
    }

    private fun readGnuSymbolCount(
        reader: Reader,
        segments: List<LoadSegment>,
        hashAddress: Long,
        bits: Int
    ): Long? {
        val offset = mapVirtualAddress(segments, hashAddress, 16L, reader) ?: return null
        val bucketCount = reader.u32(offset) ?: return null
        val symbolOffset = reader.u32(offset + 4L) ?: return null
        val bloomCount = reader.u32(offset + 8L) ?: return null
        if (
            bucketCount > MAX_DYNAMIC_SYMBOLS ||
            symbolOffset > MAX_DYNAMIC_SYMBOLS ||
            bloomCount > MAX_DYNAMIC_SYMBOLS
        ) return null
        val wordSize = if (bits == 64) 8L else 4L
        val bucketsOffset = offset + 16L + bloomCount * wordSize
        val chainsOffset = bucketsOffset + bucketCount * 4L
        if (!reader.range(bucketsOffset, bucketCount * 4L)) return null
        var maximumSymbol = if (symbolOffset > 0L) symbolOffset - 1L else 0L
        val maximumChainSteps = MAX_DYNAMIC_SYMBOLS
        for (bucketIndex in 0 until bucketCount.toInt()) {
            val bucket = reader.u32(bucketsOffset + bucketIndex.toLong() * 4L) ?: return null
            if (bucket < symbolOffset) continue
            var symbolIndex = bucket
            var steps = 0
            while (steps < maximumChainSteps) {
                val chainIndex = symbolIndex - symbolOffset
                val chainOffset = chainsOffset + chainIndex * 4L
                val chainHash = reader.u32(chainOffset) ?: return null
                maximumSymbol = maxOf(maximumSymbol, symbolIndex)
                steps++
                if ((chainHash and 1L) != 0L) break
                symbolIndex++
            }
            if (steps >= maximumChainSteps) return null
        }
        val count = maximumSymbol + 1L
        return count.takeIf { it in 1L..MAX_DYNAMIC_SYMBOLS.toLong() }
    }

    private val OPENXR_DYNAMIC_IMPORTS = setOf(
        "xrGetInstanceProcAddr",
        "xrCreateInstance",
        "xrDestroyInstance",
        "xrCreateSession",
        "xrBeginSession",
        "xrWaitFrame",
        "xrBeginFrame",
        "xrEndFrame",
        "xrLocateViews"
    )
}
