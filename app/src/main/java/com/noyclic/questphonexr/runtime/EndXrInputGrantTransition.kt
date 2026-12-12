package com.noyclic.questphonexr.runtime

/** First deny at the provider; then try both independent Android permission removals. */
internal fun revokeEndXrAccess(
    forgetApproval: () -> Unit,
    revokeRead: () -> Unit,
    revokeTelemetry: () -> Unit
): Exception? {
    forgetApproval()
    return revokeEndXrUriScopes(revokeRead, revokeTelemetry)
}

internal fun revokeEndXrUriScopes(
    revokeRead: () -> Unit,
    revokeTelemetry: () -> Unit
): Exception? {
    var failure: Exception? = null
    try {
        revokeRead()
    } catch (error: Exception) {
        failure = error
    }
    try {
        revokeTelemetry()
    } catch (error: Exception) {
        val firstFailure = failure
        if (firstFailure == null) failure = error
        else if (firstFailure !== error) firstFailure.addSuppressed(error)
    }
    return failure
}

/**
 * Cache per package/UID/scope. Keep slow PackageManager work outside the lock,
 * but reject a result computed against an older revision of the consent policy.
 */
internal class EndXrCallerAccessCache {
    private data class Entry(val allowed: Boolean, val checkedAtMs: Long)

    private val entries = mutableMapOf<String, Entry>()
    private var revision = 0L

    @Synchronized
    fun updatePolicy(write: () -> Unit) {
        revision++
        entries.clear()
        write()
    }

    fun check(key: String, nowMs: Long, compute: () -> Boolean): Boolean {
        val startRevision = synchronized(this) {
            entries[key]?.let { cached ->
                val maxAgeMs = if (cached.allowed) 5_000L else 1_000L
                if (nowMs - cached.checkedAtMs in 0L..maxAgeMs) return cached.allowed
            }
            revision
        }

        val allowed = compute()
        return synchronized(this) {
            if (startRevision != revision) return@synchronized false
            entries[key] = Entry(allowed, nowMs)
            allowed
        }
    }
}
