package com.noyclic.questphonexr.catalog

/**
 * One successful startActivity dispatch. Only observes the APK manager's own callbacks;
 * it cannot tell whether the other package started, crashed or finished normally.
 */
internal class AndroidLaunchObservation(private val acceptedAtMs: Long) {
    enum class Stage {
        ACCEPTED_ONLY,
        RESUMED_AFTER_PAUSE,
        RESUMED_AFTER_STOP
    }

    data class Evidence(
        val stage: Stage,
        val backgroundMs: Long?,
        val pauseDelayMs: Long?,
        val stopDelayMs: Long?
    ) {
        fun toReportText(): String = buildString {
            appendLine()
            appendLine("[ANDROID ACTIVITY OBSERVATION]")
            appendLine("android_start_activity=ACCEPTED")
            appendLine("android_launcher_observation=${stage.name}")
            appendLine("android_launcher_pause_after_accept_ms=${pauseDelayMs ?: "unknown"}")
            appendLine("android_launcher_stop_after_accept_ms=${stopDelayMs ?: "unknown"}")
            appendLine("android_launcher_pause_to_resume_ms=${backgroundMs ?: "unknown"}")
            appendLine("android_game_exit_reason=NOT_OBSERVED")
            appendLine("These are NextVRera's own callbacks. They do not prove the target was visible or why Android returned.")
        }

        fun displayText(): String = when (stage) {
            Stage.ACCEPTED_ONLY ->
                "Android принял запуск. Уход с экрана NextVRera и возврат не подтверждены."
            Stage.RESUMED_AFTER_PAUSE, Stage.RESUMED_AFTER_STOP ->
                "Android принял запуск. Экран NextVRera снова активен через $backgroundMs мс после паузы. " +
                    "Это не подтверждает, что игра успела открыться, и не объясняет причину возврата."
        }
    }

    private var pausedAtMs: Long? = null
    private var stoppedAtMs: Long? = null

    fun onPause(nowMs: Long) {
        if (pausedAtMs == null) pausedAtMs = nowMs
    }

    fun onStop(nowMs: Long) {
        if (stoppedAtMs == null) stoppedAtMs = nowMs
    }

    fun onResume(nowMs: Long): Evidence {
        val pause = pausedAtMs
        val stop = stoppedAtMs
        val stage = when {
            pause == null -> Stage.ACCEPTED_ONLY
            stop != null -> Stage.RESUMED_AFTER_STOP
            else -> Stage.RESUMED_AFTER_PAUSE
        }
        return Evidence(
            stage,
            pause?.let { nowMs - it },
            pause?.let { it - acceptedAtMs },
            stop?.let { it - acceptedAtMs }
        )
    }
}
