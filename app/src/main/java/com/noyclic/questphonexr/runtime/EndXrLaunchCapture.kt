package com.noyclic.questphonexr.runtime

internal enum class EndXrLaunchCapture(val level: Int = 0) {
    BASELINE_UNAVAILABLE,
    TELEMETRY_UNAVAILABLE,
    NO_AUTHORIZED_EVENT,
    TRACE_ONLY,
    EXISTING_INSTANCE_ACTIVITY,
    INSTANCE_CREATED(1),
    SESSION_CREATED(2),
    SESSION_RUNNING(2),
    PROJECTION_COMPOSITED(3);

    companion object {
        fun classify(
            baselineSequence: Long?,
            telemetryAvailable: Boolean,
            hasNewTrace: Boolean,
            matchingLifecycleSequence: Long,
            instanceCreationSequence: Long,
            sessionSeen: Boolean,
            sessionEverRunning: Boolean,
            frameCount: Long
        ): EndXrLaunchCapture = when {
            baselineSequence == null -> BASELINE_UNAVAILABLE
            !telemetryAvailable -> TELEMETRY_UNAVAILABLE
            matchingLifecycleSequence <= baselineSequence ->
                if (hasNewTrace) TRACE_ONLY else NO_AUTHORIZED_EVENT
            instanceCreationSequence <= baselineSequence -> EXISTING_INSTANCE_ACTIVITY
            sessionSeen && frameCount > 0L -> PROJECTION_COMPOSITED
            sessionEverRunning -> SESSION_RUNNING
            sessionSeen -> SESSION_CREATED
            else -> INSTANCE_CREATED
        }
    }
}
