package com.noyclic.literdsp

import android.content.Context
import android.os.Process as AndroidProcess
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class QnnDelegationSummary(val delegatedNodes: Int, val totalNodes: Int, val partitions: Int)
internal data class SavedQnnProfile(val file: File, val byteCount: Int, val sha256: String)

/** Captures only this probe process' logcat lines around QNN graph preparation and inference. */
internal class QnnLogCapture {
    private val lines = Collections.synchronizedList(mutableListOf<String>())
    private val stopping = AtomicBoolean(false)
    private var process: java.lang.Process? = null
    private var readerThread: Thread? = null
    private var startupError: String? = null

    fun start(): String = try {
        val pid = AndroidProcess.myPid()
        val child = ProcessBuilder("/system/bin/logcat", "-v", "threadtime", "--pid=$pid")
            .redirectErrorStream(true).start()
        process = child
        readerThread = Thread({
            try {
                BufferedReader(InputStreamReader(child.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        synchronized(lines) {
                            if (lines.size < MAX_LINES) lines.add(line)
                        }
                    }
                }
            } catch (error: Throwable) {
                if (!stopping.get()) synchronized(lines) {
                    if (lines.size < MAX_LINES) {
                        lines.add("LOGCAT_READER_ERROR: ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                    }
                }
            }
        }, "NextVRera-QNN-logcat").apply {
            isDaemon = true
            start()
        }
        "started PID-scoped logcat capture for app PID $pid"
    } catch (error: Throwable) {
        startupError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
        "logcat capture unavailable: $startupError"
    }

    fun stop(): List<String> {
        stopping.set(true)
        process?.let { child ->
            runCatching {
                child.destroy()
                if (!child.waitFor(600, TimeUnit.MILLISECONDS)) child.destroyForcibly()
            }
        }
        runCatching { readerThread?.join(900) }
        val result = synchronized(lines) { lines.toList() }.toMutableList()
        startupError?.let { result.add("LOGCAT_START_ERROR: $it") }
        if (result.isEmpty()) result += "No PID-scoped logcat lines captured. QNN logging may be disabled or restricted."
        return result
    }

    companion object {
        private const val MAX_LINES = 1_500
        private val DELEGATION_PATTERN = Regex(
            "(\\d+)\\s+nodes delegated out of\\s+(\\d+)\\s+nodes with\\s+(\\d+)\\s+partitions",
            RegexOption.IGNORE_CASE
        )

        fun parseDelegationSummary(lines: List<String>): QnnDelegationSummary? =
            lines.mapNotNull { line ->
                val match = DELEGATION_PATTERN.find(line) ?: return@mapNotNull null
                val delegated = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val total = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                val partitions = match.groupValues[3].toIntOrNull() ?: return@mapNotNull null
                if (delegated > total || partitions < 0) null
                else QnnDelegationSummary(delegated, total, partitions)
            }.lastOrNull()
    }
}

/** Stores bounded raw qtld/QNN profile buffers for explicit ZIP export. */
internal object QnnProfileArtifactStore {
    const val DIRECTORY_NAME = "qnn-profiles"
    const val MAX_PROFILE_BYTES = 32 * 1024 * 1024
    const val MAX_PROFILE_FILES = 6

    fun save(context: Context, modelName: String, bytes: ByteArray): SavedQnnProfile? {
        if (bytes.isEmpty() || !isAllowedSize(bytes.size.toLong())) return null
        val directory = File(context.applicationContext.noBackupFilesDir, DIRECTORY_NAME)
        if (!directory.exists() && !directory.mkdirs()) return null
        val destination = File(directory, "${safeStem(modelName)}-${System.currentTimeMillis()}.bin")
        val temporary = File(directory, destination.name + ".part")
        return try {
            FileOutputStream(temporary, false).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            if (destination.exists()) destination.delete()
            check(temporary.renameTo(destination)) { "Could not atomically install QNN profile artifact." }
            prune(directory)
            SavedQnnProfile(destination, bytes.size, sha256(bytes))
        } catch (error: Throwable) {
            temporary.delete()
            destination.delete()
            throw error
        }
    }

    fun recentFiles(context: Context, maxCount: Int = 4): List<File> {
        require(maxCount >= 0)
        val directory = File(context.applicationContext.noBackupFilesDir, DIRECTORY_NAME)
        return directory.listFiles()
            ?.filter { it.isFile && it.extension == "bin" && isAllowedSize(it.length()) }
            ?.sortedByDescending { it.lastModified() }
            ?.take(maxCount)
            .orEmpty()
    }

    internal fun safeStem(value: String): String =
        value.substringBeforeLast('.', value)
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
            .take(64)
            .ifBlank { "model" }

    internal fun isAllowedSize(size: Long): Boolean =
        size in 1..MAX_PROFILE_BYTES.toLong()

    internal fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun prune(directory: File) {
        directory.listFiles()
            ?.filter { it.isFile && it.extension == "bin" }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_PROFILE_FILES)
            ?.forEach { runCatching { it.delete() } }
    }
}
