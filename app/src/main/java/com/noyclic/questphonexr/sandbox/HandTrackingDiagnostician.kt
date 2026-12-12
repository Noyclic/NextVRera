package com.noyclic.questphonexr.sandbox

import com.noyclic.questphonexr.tracking.HandTrackingMetricsSnapshot
import java.util.Locale

internal enum class DiagnosisLevel(val marker: String) {
    OK("✅"), INFO("ℹ️"), WARN("⚠️"), FAIL("❌")
}

internal data class DiagnosisFinding(
    val level: DiagnosisLevel,
    val title: String,
    val hint: String = ""
)

internal enum class HandTrackingOwner(val label: String) {
    SERVICE("фоновая служба"), SANDBOX("Sandbox"), NONE("никто")
}

internal data class HandDiagnosisInput(
    val cameraPermissionGranted: Boolean,
    val modelAssetBytes: Long,
    val hasAnyCamera: Boolean,
    val hasFrontCamera: Boolean,
    val owner: HandTrackingOwner,
    val windowMs: Long,
    val before: HandTrackingMetricsSnapshot?,
    val after: HandTrackingMetricsSnapshot?,
    val maxHandsSeen: Int,
    val lastPipelineLatencyMs: Long,
    val inferenceIntervalMs: Long,
    val lastError: String = "",
    val frontCameraEnabled: Boolean = false,
    val sceneFramesRendered: Long? = null
)

internal data class HandDiagnosisReport(
    val findings: List<DiagnosisFinding>,
    val verdict: String
) {
    fun render(): String = buildString {
        append("ИТОГ: ").append(verdict).append("\n\n")
        findings.forEach { finding ->
            append(finding.level.marker).append(' ').append(finding.title).append('\n')
            if (finding.hint.isNotBlank()) append("    → ").append(finding.hint).append('\n')
        }
    }
}

internal object HandTrackingDiagnostician {
    private const val MIN_MODEL_BYTES = 1_000_000L
    private const val SLOW_RESULT_FPS = 8f
    private const val HIGH_LATENCY_MS = 150L
    private const val ECONOMY_INTERVAL_MS = 100L
    private const val BLACK_FRAME_LUMA = 8f
    private const val FLAT_FRAME_STDDEV = 4f
    private const val DARK_FRAME_LUMA = 40f

    fun diagnose(input: HandDiagnosisInput): HandDiagnosisReport {
        val findings = mutableListOf<DiagnosisFinding>()

        findings += if (input.cameraPermissionGranted) {
            DiagnosisFinding(DiagnosisLevel.OK, "Разрешение на камеру выдано")
        } else {
            DiagnosisFinding(
                DiagnosisLevel.FAIL,
                "Нет разрешения на камеру",
                "Открой настройки Android → Приложения → QuestPhoneXR → Разрешения → Камера."
            )
        }

        findings += when {
            input.modelAssetBytes >= MIN_MODEL_BYTES -> DiagnosisFinding(
                DiagnosisLevel.OK,
                "Модель hand_landmarker.task загружена (" + input.modelAssetBytes / 1024 + " КБ)"
            )
            input.modelAssetBytes < 0L -> DiagnosisFinding(
                DiagnosisLevel.FAIL,
                "Модель hand_landmarker.task отсутствует в APK",
                "Пересобери приложение с доступом к интернету: задача downloadHandLandmarkerModel."
            )
            else -> DiagnosisFinding(
                DiagnosisLevel.FAIL,
                "Модель hand_landmarker.task слишком мала (" + input.modelAssetBytes + " Б)",
                "Файл модели мог загрузиться не полностью; пересобери APK."
            )
        }

        findings += when {
            !input.hasAnyCamera -> DiagnosisFinding(
                DiagnosisLevel.FAIL,
                "Android не сообщает о наличии камеры"
            )
            input.frontCameraEnabled && input.hasFrontCamera -> DiagnosisFinding(
                DiagnosisLevel.INFO,
                "Фронтальная камера включена вручную через тумблер"
            )
            input.frontCameraEnabled && !input.hasFrontCamera -> DiagnosisFinding(
                DiagnosisLevel.WARN,
                "Фронталка разрешена в настройке, но не обнаружена; задняя камера не заменяется автоматически"
            )
            input.hasFrontCamera -> DiagnosisFinding(
                DiagnosisLevel.INFO,
                "Фронтальная камера найдена, но выключена; по умолчанию используется задняя"
            )
            else -> DiagnosisFinding(
                DiagnosisLevel.INFO,
                "Фронтальная камера не обнаружена; используется задняя"
            )
        }

        findings += DiagnosisFinding(DiagnosisLevel.INFO, "Камерой владеет: " + input.owner.label)
        if (input.lastError.isNotBlank()) {
            findings += DiagnosisFinding(DiagnosisLevel.FAIL, "Ошибка трекера: " + input.lastError)
        }

        val before = input.before
        val after = input.after
        if (input.owner == HandTrackingOwner.NONE || before == null || after == null) {
            if (input.cameraPermissionGranted && input.lastError.isBlank()) {
                findings += DiagnosisFinding(
                    DiagnosisLevel.FAIL,
                    "Трекер рук не запущен",
                    "Запусти отслеживание в Sandbox и повтори диагностику."
                )
            }
            return finish(findings)
        }

        val seconds = (input.windowMs / 1000f).coerceAtLeast(0.1f)
        input.sceneFramesRendered?.takeIf { it >= 0L }?.let { frames ->
            findings += DiagnosisFinding(DiagnosisLevel.INFO,
                "Сцена: " + String.format(Locale.US, "%.1f FPS", frames / seconds))
        }
        if (after.configuredMaxHands == 1) {
            findings += DiagnosisFinding(DiagnosisLevel.INFO,
                "Профиль ограничен одной рукой", "Для двух рук выбери «Баланс» или «Плавность».")
        }

        val received = (after.receivedFrames - before.receivedFrames).coerceAtLeast(0L)
        val submitted = (after.submittedFrames - before.submittedFrames).coerceAtLeast(0L)
        val completed = (after.completedFrames - before.completedFrames).coerceAtLeast(0L)
        val droppedBusy = (after.droppedBusyFrames - before.droppedBusyFrames).coerceAtLeast(0L)

        if (received == 0L) {
            findings += DiagnosisFinding(
                DiagnosisLevel.FAIL,
                "Камера не передала ни одного кадра за " + String.format(Locale.US, "%.1f", seconds) + " с",
                "Проверь разрешение камеры, системный переключатель приватности и не занята ли камера другим приложением."
            )
            return finish(findings)
        }

        findings += DiagnosisFinding(
            DiagnosisLevel.OK,
            "Камера передаёт " + String.format(Locale.US, "%.1f", received / seconds) +
                " кадр/с (" + after.lastFrameWidthPx + "×" + after.lastFrameHeightPx +
                ", поворот " + after.lastFrameRotationDegrees + "°)"
        )

        val luma = after.lastFrameLumaMean
        val contrast = after.lastFrameLumaStdDev
        findings += when {
            luma < BLACK_FRAME_LUMA -> DiagnosisFinding(
                DiagnosisLevel.FAIL,
                "Кадр почти чёрный (яркость " + String.format(Locale.US, "%.1f", luma) + ")",
                "Проверь, не закрыт ли объектив пальцем, держателем или очками."
            )
            contrast < FLAT_FRAME_STDDEV -> DiagnosisFinding(
                DiagnosisLevel.WARN,
                "Кадр почти однотонный (контраст " + String.format(Locale.US, "%.1f", contrast) + ")",
                "Камера могла смотреть в стену или внутрь VR-держателя."
            )
            luma < DARK_FRAME_LUMA -> DiagnosisFinding(
                DiagnosisLevel.WARN,
                "Кадр слишком тёмный (яркость " + String.format(Locale.US, "%.1f", luma) + ")",
                "Добавь освещение: при слабом свете MediaPipe чаще теряет руки."
            )
            else -> DiagnosisFinding(
                DiagnosisLevel.OK,
                "Яркость и контраст изображения выглядят нормально"
            )
        }

        if (submitted > 0L && completed == 0L) {
            findings += DiagnosisFinding(
                DiagnosisLevel.FAIL,
                "MediaPipe получил кадры, но не вернул ни одного результата",
                "Проверь профиль MediaPipe; при повторении перезапусти отслеживание."
            )
        } else if (submitted == 0L) {
            findings += DiagnosisFinding(
                DiagnosisLevel.WARN,
                "Ни один кадр не отправлен в MediaPipe",
                "Проверь интервал обработки и не занят ли трекер."
            )
        } else {
            val resultFps = completed / seconds
            findings += if (resultFps < SLOW_RESULT_FPS) {
                DiagnosisFinding(
                    DiagnosisLevel.WARN,
                    "MediaPipe обрабатывает медленно: " + String.format(Locale.US, "%.1f", resultFps) + " кадр/с",
                    "Попробуй быстрый профиль и небольшое разрешение камеры."
                )
            } else {
                DiagnosisFinding(
                    DiagnosisLevel.OK,
                    "MediaPipe возвращает " + String.format(Locale.US, "%.1f", resultFps) + " результата/с"
                )
            }
            if (droppedBusy > submitted) {
                findings += DiagnosisFinding(
                    DiagnosisLevel.INFO,
                    "Много кадров пропущено, пока модель была занята (" + droppedBusy + ")"
                )
            }
        }

        if (input.inferenceIntervalMs >= ECONOMY_INTERVAL_MS) {
            findings += DiagnosisFinding(
                DiagnosisLevel.WARN,
                "Интервал обработки увеличен до " + input.inferenceIntervalMs + " мс",
                "Автоэкономия снижает частоту трекинга, чтобы разгрузить телефон."
            )
        }
        if (input.lastPipelineLatencyMs > HIGH_LATENCY_MS) {
            findings += DiagnosisFinding(
                DiagnosisLevel.WARN,
                "Высокая задержка от камеры до результата: " + input.lastPipelineLatencyMs + " мс"
            )
        }

        if (completed > 0L) {
            val inferenceNanos = after.totalInferenceNanos - before.totalInferenceNanos
            if (inferenceNanos > 0L) {
                val averageInferenceMs = inferenceNanos.toDouble() / completed / 1_000_000.0
                findings += DiagnosisFinding(DiagnosisLevel.INFO,
                    "Модель MediaPipe: " + String.format(Locale.US, "%.1f мс", averageInferenceMs) +
                        " в среднем · " + after.delegateName)
            }
            if (after.configuredMaxHands == 2) {
                val raw = after.rawTwoHandResults - before.rawTwoHandResults
                val tracked = after.trackedTwoHandResults - before.trackedTwoHandResults
                if (raw in 0L..completed && tracked in 0L..completed) {
                    findings += DiagnosisFinding(DiagnosisLevel.INFO,
                        "Две руки: модель $raw/$completed · трекер $tracked/$completed")
                }
            }
            findings += if (input.maxHandsSeen > 0) {
                DiagnosisFinding(DiagnosisLevel.OK, "Найдено рук за проверку: " + input.maxHandsSeen)
            } else {
                DiagnosisFinding(
                    DiagnosisLevel.WARN,
                    "MediaPipe работает, но руки не найдены",
                    "Покажи ладонь целиком на расстоянии 30–50 см перед " +
                        (if (input.frontCameraEnabled) "фронтальной" else "задней") +
                        " камерой при хорошем свете."
                )
            }
        }

        return finish(findings)
    }

    private fun finish(findings: List<DiagnosisFinding>): HandDiagnosisReport {
        val verdict = findings.firstOrNull { it.level == DiagnosisLevel.FAIL }?.title
            ?: findings.firstOrNull { it.level == DiagnosisLevel.WARN }?.title
            ?: "всё работает"
        return HandDiagnosisReport(findings, verdict)
    }
}


/** Two windows from the same live MediaPipe configuration, with different hands held in view. */
internal data class HandLoadWindow(
    val before: HandTrackingMetricsSnapshot,
    val after: HandTrackingMetricsSnapshot,
    val owner: HandTrackingOwner,
    val frontCamera: Boolean,
    val elapsedMs: Long,
    val renderFrames: Long,
    val renderCap: Int = 0
)

private data class HandLoadConfig(
    val generation: Long,
    val maxHands: Int,
    val delegate: String,
    val intervalMs: Long,
    val cameraWidth: Int,
    val cameraHeight: Int,
    val modelWidth: Int,
    val modelHeight: Int
)

internal fun sameHandLoadConfig(a: HandTrackingMetricsSnapshot, b: HandTrackingMetricsSnapshot) =
    a.controllerGeneration > 0L && a.loadConfig() == b.loadConfig()

private fun HandTrackingMetricsSnapshot.loadConfig() = HandLoadConfig(
    controllerGeneration, configuredMaxHands, delegateName, effectiveIntervalMs,
    lastFrameWidthPx, lastFrameHeightPx, modelWidthPx, modelHeightPx
)

private data class HandLoadDelta(
    val camera: Long, val completed: Long, val busy: Long, val interval: Long,
    val inferenceNs: Long, val processingNs: Long, val rawOne: Long,
    val rawTwo: Long, val trackedTwo: Long
)

private fun HandLoadWindow.delta() = HandLoadDelta(
    after.receivedFrames - before.receivedFrames,
    after.completedFrames - before.completedFrames,
    after.droppedBusyFrames - before.droppedBusyFrames,
    after.droppedIntervalFrames - before.droppedIntervalFrames,
    after.totalInferenceNanos - before.totalInferenceNanos,
    after.totalResultProcessingNanos - before.totalResultProcessingNanos,
    after.rawOneHandResults - before.rawOneHandResults,
    after.rawTwoHandResults - before.rawTwoHandResults,
    after.trackedTwoHandResults - before.trackedTwoHandResults
)

internal fun renderHandLoadComparison(one: HandLoadWindow, two: HandLoadWindow): String {
    val config = one.before.loadConfig()
    if (one.owner == HandTrackingOwner.NONE || one.owner != two.owner ||
        one.frontCamera != two.frontCamera || one.renderCap != two.renderCap ||
        config.generation == 0L ||
        listOf(one.after, two.before, two.after).any { it.loadConfig() != config }
    ) return "Сравнение отменено: в ходе замера изменился трекер, камера, профиль или рендер."
    if (config.maxHands < 2) {
        return "Выбран профиль для одной руки. Для сравнения выбери двухручный профиль вручную."
    }

    val a = one.delta()
    val b = two.delta()
    fun HandLoadDelta.valid() = camera > 0 && completed > 0 && busy >= 0 && interval >= 0 &&
        inferenceNs >= 0 && processingNs >= 0 && rawTwo in 0..completed &&
        rawOne in 0..(completed - rawTwo) && trackedTwo in 0..completed
    if (!a.valid() || !b.valid() || one.elapsedMs <= 0 || two.elapsedMs <= 0 ||
        one.renderFrames < 0 || two.renderFrames < 0
    ) return "Сравнение недоступно: в одном из замеров нет сопоставимых кадров и результатов."

    fun rate(value: Long, window: HandLoadWindow) =
        String.format(Locale.US, "%.1f", value * 1000.0 / window.elapsedMs)
    fun mean(ns: Long, n: Long) = String.format(Locale.US, "%.1f", ns / 1_000_000.0 / n)
    return buildString {
        appendLine("MediaPipe: " + config.delegate + " · " +
            "камера ${config.cameraWidth}×${config.cameraHeight} → " +
            "модель ${config.modelWidth}×${config.modelHeight} · интервал ${config.intervalMs} мс")
        appendLine("Камера / результаты модели / сцена, кадры/с")
        appendLine("1 ладонь: ${rate(a.camera, one)} / ${rate(a.completed, one)} / ${rate(one.renderFrames, one)}")
        appendLine("2 ладони: ${rate(b.camera, two)} / ${rate(b.completed, two)} / ${rate(two.renderFrames, two)}")
        appendLine("Модель, среднее (мс): ${mean(a.inferenceNs, a.completed)} / ${mean(b.inferenceNs, b.completed)}")
        appendLine("Обработка результата (мс): ${mean(a.processingNs, a.completed)} / ${mean(b.processingNs, b.completed)}")
        appendLine("Пропуски: занято ${a.busy}/${b.busy}, интервал ${a.interval}/${b.interval} (1/2 ладони)")
        appendLine("Одна рука на первом этапе: модель ${a.rawOne}/${a.completed}.")
        appendLine("Две руки на втором этапе: модель ${b.rawTwo}/${b.completed}, трекер ${b.trackedTwo}/${b.completed}.")
        if (b.rawTwo < b.completed - b.rawTwo) {
            appendLine("Внимание: модель редко видела две руки; стоимость обработки двух рук не измерена.")
        }
        if (a.rawOne < a.completed - a.rawOne) {
            appendLine("Модель редко видела ровно одну руку на первом этапе.")
        }
        appendLine("Замер из Sandbox; не измеряет задержку меча в игре.")
    }
}
