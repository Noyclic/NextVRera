package com.noyclic.literdsp

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder

enum class ElfClass(val label: String) {
    ELF32("ELF32"),
    ELF64("ELF64"),
    UNKNOWN("UNKNOWN")
}

enum class ElfMachine(val label: String) {
    ARM("ARM"),
    AARCH64("AArch64"),
    HEXAGON("Hexagon"),
    X86("x86"),
    X86_64("x86_64"),
    UNKNOWN("UNKNOWN")
}

data class ElfHeaderSummary(
    val isElf: Boolean,
    val elfClass: ElfClass,
    val byteOrder: ByteOrder?,
    val machineId: Int?,
    val machine: ElfMachine,
    val version: Long?,
    val fileLength: Long,
    val error: String? = null
) {
    fun asLine(): String {
        if (!isElf) return "not-elf bytes=$fileLength error=${error.orEmpty()}"
        return "${elfClass.label} machine=${machine.label} machineId=${machineId ?: "?"} " +
            "endianness=${byteOrder ?: "?"} version=${version ?: "?"} bytes=$fileLength"
    }
}

/**
 * Reads only the ELF identification and fixed header fields. It intentionally does not attempt to
 * load, validate relocations, or infer QNN compatibility from the architecture field.
 */
object ElfHeaderInspector {
    private const val ELF_MAGIC_0 = 0x7f
    private const val ELF_MAGIC_1 = 'E'.code
    private const val ELF_MAGIC_2 = 'L'.code
    private const val ELF_MAGIC_3 = 'F'.code
    private const val ELF_HEADER_MIN = 24
    private const val EI_CLASS = 4
    private const val EI_DATA = 5
    private const val EI_VERSION = 6
    private const val E_MACHINE_OFFSET = 18
    private const val E_VERSION_OFFSET = 20

    fun inspect(file: File): ElfHeaderSummary {
        val length = runCatching { file.length() }.getOrDefault(0L)
        if (!file.isFile || !file.canRead()) {
            return unknown(length, "file is not readable")
        }
        return try {
            RandomAccessFile(file, "r").use { input ->
                if (input.length() < ELF_HEADER_MIN) return unknown(length, "header is too short")
                val header = ByteArray(64)
                val count = input.read(header)
                if (count < ELF_HEADER_MIN) return unknown(length, "short read")
                if ((header[0].toInt() and 0xff) != ELF_MAGIC_0 ||
                    (header[1].toInt() and 0xff) != ELF_MAGIC_1 ||
                    (header[2].toInt() and 0xff) != ELF_MAGIC_2 ||
                    (header[3].toInt() and 0xff) != ELF_MAGIC_3
                ) {
                    return ElfHeaderSummary(false, ElfClass.UNKNOWN, null, null, ElfMachine.UNKNOWN, null, length)
                }
                val klass = when (header[EI_CLASS].toInt() and 0xff) {
                    1 -> ElfClass.ELF32
                    2 -> ElfClass.ELF64
                    else -> ElfClass.UNKNOWN
                }
                val order = when (header[EI_DATA].toInt() and 0xff) {
                    1 -> ByteOrder.LITTLE_ENDIAN
                    2 -> ByteOrder.BIG_ENDIAN
                    else -> null
                }
                if (order == null) {
                    return ElfHeaderSummary(true, klass, null, null, ElfMachine.UNKNOWN, null, length, "unknown byte order")
                }
                val machineId = unsignedShort(header, E_MACHINE_OFFSET, order)
                val version = unsignedInt(header, E_VERSION_OFFSET, order)
                ElfHeaderSummary(
                    isElf = true,
                    elfClass = klass,
                    byteOrder = order,
                    machineId = machineId,
                    machine = machineFor(machineId),
                    version = version,
                    fileLength = length
                )
            }
        } catch (error: Exception) {
            unknown(length, "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
        }
    }

    fun inspectHeader(bytes: ByteArray): ElfHeaderSummary {
        if (bytes.size < ELF_HEADER_MIN) return unknown(bytes.size.toLong(), "header is too short")
        val temp = File.createTempFile("nextvrera-elf-", ".bin")
        return try {
            temp.writeBytes(bytes)
            inspect(temp)
        } finally {
            temp.delete()
        }
    }

    private fun unsignedShort(bytes: ByteArray, offset: Int, order: ByteOrder): Int {
        val a = bytes[offset].toInt() and 0xff
        val b = bytes[offset + 1].toInt() and 0xff
        return if (order == ByteOrder.LITTLE_ENDIAN) a or (b shl 8) else (a shl 8) or b
    }

    private fun unsignedInt(bytes: ByteArray, offset: Int, order: ByteOrder): Long {
        val a = bytes[offset].toLong() and 0xff
        val b = bytes[offset + 1].toLong() and 0xff
        val c = bytes[offset + 2].toLong() and 0xff
        val d = bytes[offset + 3].toLong() and 0xff
        return if (order == ByteOrder.LITTLE_ENDIAN) {
            a or (b shl 8) or (c shl 16) or (d shl 24)
        } else {
            (a shl 24) or (b shl 16) or (c shl 8) or d
        }
    }

    private fun machineFor(id: Int): ElfMachine = when (id) {
        40 -> ElfMachine.ARM
        183 -> ElfMachine.AARCH64
        164 -> ElfMachine.HEXAGON
        3 -> ElfMachine.X86
        62 -> ElfMachine.X86_64
        else -> ElfMachine.UNKNOWN
    }

    private fun unknown(length: Long, error: String) = ElfHeaderSummary(
        false, ElfClass.UNKNOWN, null, null, ElfMachine.UNKNOWN, null, length, error
    )
}
