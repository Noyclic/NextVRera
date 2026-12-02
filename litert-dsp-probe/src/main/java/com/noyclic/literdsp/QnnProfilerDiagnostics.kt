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
internal data class QnnLogAssessment(
    val datatypeCounts: Map<String, Int>,
    val backendInitializationFailures: Int,
    val skeletonLoadFailures: Int,
    val skeletonLoadSuccesses: Int,
    val delegationSummary: QnnDelegationSummary?
) {
    val datatypeErrorCount: Int get() = datatypeCounts.values.sum()
    val hasDelegatedNodes: Boolean get() = (delegationSummary?.delegatedNodes ?: 0) > 0
    val hasFullDelegation: Boolean get() = delegationSummary?.let {
        it.totalNodes > 0 && it.delegatedNodes == it.totalNodes
    } == true
    val isCleanInvocation: Boolean get() = datatypeErrorCount == 0 &&
        backendInitializationFailures == 0 && skeletonLoadFailures == 0 && hasFullDelegation

    fun compact(): String = buildString {
        append("datatypeErrors=").append(datatypeErrorCount)
        if (datatypeCounts.isNotEmpty()) {
            append(" [").append(datatypeCounts.entries.joinToString {
                val typeName = QnnDataTypeNames.fromHex(it.key)?.let { name -> "($name)" }.orEmpty()
                "0x${it.key}$typeName=${it.value}"
            }).append(']')
        }
        append("; backendInitFailures=").append(backendInitializationFailures)
        append("; skeletonLoadFailures=").append(skeletonLoadFailures)
        append("; skeletonLoadSuccesses=").append(skeletonLoadSuccesses)
        append("; delegation=").append(
            delegationSummary?.let { "${it.delegatedNodes}/${it.totalNodes} nodes, ${it.partitions} partitions" }
                ?: "NOT_REPORTED"
        )
    }
}
internal data class SavedQnnProfile(val file: File, val byteCount: Int, val sha256: String)

/** Captures only this probe process' logcat lines around QNN graph preparation and inference. */
internal class QnnLogCapture(val modelName: String) {
    private val lines = Collections.synchronizedList(mutableListOf<String>())
    private val stopping = AtomicBoolean(false)
    private var process: java.lang.Process? = null
    private var readerThread: Thread? = null
    private var startupError: String? = null

    fun start(): String = try {
        val pid = AndroidProcess.myPid()
        val child = ProcessBuilder(*commandFor(pid).toTypedArray())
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
        "started fresh PID-scoped logcat capture for model $modelName (PID $pid; pre-existing buffer lines skipped)"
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
        // Qualcomm/TFLite versions emit two equivalent summaries. The device report
        // uses "Replacing 31 out of 31 node(s) ... yielding 1 partitions", not the
        // older "31 nodes delegated out of 31 nodes with 1 partitions" wording.
        private val DELEGATION_PATTERNS = listOf(
            Regex(
                "(\\d+)\\s+nodes delegated out of\\s+(\\d+)\\s+nodes with\\s+(\\d+)\\s+partitions",
                RegexOption.IGNORE_CASE
            ),
            Regex(
                "Replacing\\s+(\\d+)\\s+out of\\s+(\\d+)\\s+node\\(s\\)\\s+with delegate.*?yielding\\s+(\\d+)\\s+partitions?",
                RegexOption.IGNORE_CASE
            )
        )
        private val DATATYPE_PATTERN = Regex("incorrect\\s+Datatype\\s+0x([0-9a-f]+)", RegexOption.IGNORE_CASE)
        private val BACKEND_INIT_PATTERN = Regex(
            "(?:Error from rpc for backend initialization|exits with \\d+,\\s*fail to initialize)",
            RegexOption.IGNORE_CASE
        )
        private val SKELETON_FAILURE_PATTERN = Regex(
            "(?:dynamic loading failed.*libQnnDspV66Skel\\.so|remote_handle64_open failed.*libQnnDspV66Skel\\.so)",
            RegexOption.IGNORE_CASE
        )
        private val SKELETON_SUCCESS_PATTERN = Regex(
            "remote_handle64_open: Successfully opened.*libQnnDspV66Skel\\.so",
            RegexOption.IGNORE_CASE
        )

        internal fun commandFor(pid: Int): List<String> = listOf(
            "/system/bin/logcat", "-v", "threadtime", "-T", "1", "--pid=$pid"
        )

        fun assess(lines: List<String>): QnnLogAssessment {
            val datatypeCounts = linkedMapOf<String, Int>()
            var backendFailures = 0
            var skeletonFailures = 0
            var skeletonSuccesses = 0
            lines.forEach { line ->
                DATATYPE_PATTERN.find(line)?.groupValues?.getOrNull(1)?.lowercase()?.let { code ->
                    datatypeCounts[code] = (datatypeCounts[code] ?: 0) + 1
                }
                if (BACKEND_INIT_PATTERN.containsMatchIn(line)) backendFailures++
                if (SKELETON_FAILURE_PATTERN.containsMatchIn(line)) skeletonFailures++
                if (SKELETON_SUCCESS_PATTERN.containsMatchIn(line)) skeletonSuccesses++
            }
            return QnnLogAssessment(
                datatypeCounts = datatypeCounts,
                backendInitializationFailures = backendFailures,
                skeletonLoadFailures = skeletonFailures,
                skeletonLoadSuccesses = skeletonSuccesses,
                delegationSummary = parseDelegationSummary(lines)
            )
        }

        fun parseDelegationSummary(lines: List<String>): QnnDelegationSummary? =
            lines.mapNotNull { line ->
                val match = DELEGATION_PATTERNS.firstNotNullOfOrNull { it.find(line) } ?: return@mapNotNull null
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
