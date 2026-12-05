package com.noyclic.questphonexr.runtime

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.SystemClock

/**
 * Read-only view of the latest authorized third-party OpenXR lifecycle event.
 *
 * The provider is owned by this app and exposes only the last reduced lifecycle
 * row to its own UID. No permission is granted to the game by reading it.
 */
internal object EndXrGameSessionMonitor {
    private val PROJECTION = arrayOf(
        "sequence", "event_name", "event_elapsed_realtime_nanos", "caller_package",
        "runtime_pid", "instance_id", "session_id", "instance_created",
        "session_created", "session_running", "instance_seen", "session_seen",
        "session_ever_running", "frame_count", "trace_count",
        "trace_first_failure_stage", "trace_last_successful_stage"
    )

    fun read(
        context: Context,
        nowElapsedRealtimeNanos: Long = SystemClock.elapsedRealtimeNanos()
    ): EndXrGameSessionReadResult = try {
        // Keep Android framework calls out of object initialization: the pure state
        // classifier is also exercised by local JVM tests without Android stubs.
        val cursor = context.contentResolver.query(
            Uri.parse(EndXrRuntimeEventContentProvider.CONTENT_URI),
            PROJECTION,
            null,
            null,
            null
        )
            ?: return EndXrGameSessionReadResult.Unavailable("ContentProvider вернул null cursor.")
        cursor.use {
            if (!it.moveToFirst()) return EndXrGameSessionReadResult.NoEvents
            EndXrGameSessionReadResult.Available(parse(it, nowElapsedRealtimeNanos))
        }
    } catch (error: SecurityException) {
        EndXrGameSessionReadResult.Unavailable(error.message ?: "Нет доступа к локальным событиям EndXR.")
    } catch (error: IllegalArgumentException) {
        EndXrGameSessionReadResult.Unavailable(error.message ?: "Контракт EndXR telemetry не совпадает с приложением.")
    } catch (error: RuntimeException) {
        EndXrGameSessionReadResult.Unavailable(error.message ?: error.javaClass.simpleName)
    }

    internal fun parse(cursor: Cursor, nowElapsedRealtimeNanos: Long): EndXrGameSessionSnapshot {
        val eventTime = cursor.getLong(cursor.getColumnIndexOrThrow("event_elapsed_realtime_nanos"))
        val ageMillis = ((nowElapsedRealtimeNanos - eventTime).coerceAtLeast(0L)) / 1_000_000L
        val snapshot = EndXrGameSessionSnapshot(
            sequence = cursor.getLong(cursor.getColumnIndexOrThrow("sequence")),
            lastEvent = cursor.getString(cursor.getColumnIndexOrThrow("event_name")),
            eventAgeMillis = ageMillis,
            callerPackage = cursor.getString(cursor.getColumnIndexOrThrow("caller_package")),
            runtimePid = cursor.getInt(cursor.getColumnIndexOrThrow("runtime_pid")),
            instanceId = cursor.getString(cursor.getColumnIndexOrThrow("instance_id")),
            sessionId = cursor.getString(cursor.getColumnIndexOrThrow("session_id")),
            instanceCreated = cursor.getInt(cursor.getColumnIndexOrThrow("instance_created")) != 0,
            sessionCreated = cursor.getInt(cursor.getColumnIndexOrThrow("session_created")) != 0,
            sessionRunning = cursor.getInt(cursor.getColumnIndexOrThrow("session_running")) != 0,
            instanceSeen = cursor.getInt(cursor.getColumnIndexOrThrow("instance_seen")) != 0,
            sessionSeen = cursor.getInt(cursor.getColumnIndexOrThrow("session_seen")) != 0,
            sessionEverRunning = cursor.getInt(cursor.getColumnIndexOrThrow("session_ever_running")) != 0,
            compositedFrameCount = cursor.getLong(cursor.getColumnIndexOrThrow("frame_count")),
            traceCount = cursor.getInt(cursor.getColumnIndexOrThrow("trace_count")),
            firstFailureStage = cursor.getString(cursor.getColumnIndexOrThrow("trace_first_failure_stage")),
            lastSuccessfulStage = cursor.getString(cursor.getColumnIndexOrThrow("trace_last_successful_stage"))
        )
        return snapshot.copy(phase = classify(snapshot))
    }

    internal fun classify(snapshot: EndXrGameSessionSnapshot): EndXrGameSessionPhase = when {
        !snapshot.instanceSeen -> EndXrGameSessionPhase.NO_GAME_EVENTS
        snapshot.sessionRunning && snapshot.eventAgeMillis > STALE_AFTER_MILLIS &&
            snapshot.compositedFrameCount > 0L -> EndXrGameSessionPhase.FRAME_FLOW_STALE
        snapshot.sessionRunning && snapshot.eventAgeMillis > STALE_AFTER_MILLIS ->
            EndXrGameSessionPhase.WAITING_FOR_FIRST_FRAME_STALE
        snapshot.sessionRunning && snapshot.compositedFrameCount > 0L ->
            EndXrGameSessionPhase.FRAMES_COMPOSITED
        snapshot.sessionRunning -> EndXrGameSessionPhase.WAITING_FOR_FIRST_FRAME
        snapshot.sessionCreated -> EndXrGameSessionPhase.SESSION_READY
        snapshot.instanceCreated -> EndXrGameSessionPhase.INSTANCE_ACTIVE
        else -> EndXrGameSessionPhase.SESSION_STOPPED
    }

    const val STALE_AFTER_MILLIS = 10_000L
}

internal sealed interface EndXrGameSessionReadResult {
    data object NoEvents : EndXrGameSessionReadResult
    data class Available(val snapshot: EndXrGameSessionSnapshot) : EndXrGameSessionReadResult
    data class Unavailable(val reason: String) : EndXrGameSessionReadResult
}

internal enum class EndXrGameSessionPhase(val label: String) {
    NO_GAME_EVENTS("ОЖИДАЕМ СОБЫТИЯ ОТ ИГРЫ"),
    INSTANCE_ACTIVE("OPENXR INSTANCE СОЗДАН"),
    SESSION_READY("OPENXR SESSION СОЗДАНА"),
    WAITING_FOR_FIRST_FRAME("SESSION RUNNING · ОЖИДАЕМ ПЕРВЫЙ КАДР"),
    WAITING_FOR_FIRST_FRAME_STALE("SESSION RUNNING · КАДР НЕ ПОЯВИЛСЯ"),
    FRAMES_COMPOSITED("XR-КОМПОЗИЦИЯ КАДРОВ ПОДТВЕРЖДЕНА"),
    FRAME_FLOW_STALE("ПОТОК XR-КАДРОВ ПРИОСТАНОВИЛСЯ"),
    SESSION_STOPPED("XR SESSION ОСТАНОВЛЕНА")
}

internal data class EndXrGameSessionSnapshot(
    val sequence: Long,
    val lastEvent: String?,
    val eventAgeMillis: Long,
    val callerPackage: String?,
    val runtimePid: Int,
    val instanceId: String?,
    val sessionId: String?,
    val instanceCreated: Boolean,
    val sessionCreated: Boolean,
    val sessionRunning: Boolean,
    val instanceSeen: Boolean,
    val sessionSeen: Boolean,
    val sessionEverRunning: Boolean,
    val compositedFrameCount: Long,
    val traceCount: Int,
    val firstFailureStage: String?,
    val lastSuccessfulStage: String?,
    val phase: EndXrGameSessionPhase = EndXrGameSessionPhase.NO_GAME_EVENTS
)
