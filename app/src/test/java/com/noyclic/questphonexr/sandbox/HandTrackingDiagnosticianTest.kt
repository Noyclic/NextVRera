package com.noyclic.questphonexr.sandbox

import com.noyclic.questphonexr.tracking.HandTrackingMetricsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandTrackingDiagnosticianTest {
    private fun metrics(
        received: Long, submitted: Long, completed: Long, busy: Long = 0L,
        luma: Float = 120f, stddev: Float = 40f
    ) = HandTrackingMetricsSnapshot(
        receivedFrames = received,
        submittedFrames = submitted,
        completedFrames = completed,
        droppedBusyFrames = busy,
        droppedIntervalFrames = 0L,
        lastPreprocessingMs = 3L,
        averagePreprocessingMs = 3f,
        lastFrameWidthPx = 640,
        lastFrameHeightPx = 480,
        lastFrameLumaMean = luma,
        lastFrameLumaStdDev = stddev
    )

    private fun input(
        permission: Boolean = true,
        model: Long = 8_000_000L,
        anyCamera: Boolean = true,
        frontCamera: Boolean = true,
        owner: HandTrackingOwner = HandTrackingOwner.SANDBOX,
        before: HandTrackingMetricsSnapshot? = metrics(0, 0, 0),
        after: HandTrackingMetricsSnapshot? = metrics(120, 40, 40),
        hands: Int = 1,
        interval: Long = 0L,
        frontEnabled: Boolean = false
    ) = HandDiagnosisInput(
        cameraPermissionGranted = permission,
        modelAssetBytes = model,
        hasAnyCamera = anyCamera,
        hasFrontCamera = frontCamera,
        owner = owner,
        windowMs = 4_000L,
        before = before,
        after = after,
        maxHandsSeen = hands,
        lastPipelineLatencyMs = 40L,
        inferenceIntervalMs = interval,
        frontCameraEnabled = frontEnabled
    )

    @Test fun healthyPipelineReportsAllGood() {
        assertEquals("всё работает", HandTrackingDiagnostician.diagnose(input()).verdict)
    }

    @Test fun missingPermissionIsTheVerdict() {
        val result = HandTrackingDiagnostician.diagnose(
            input(permission = false, owner = HandTrackingOwner.NONE, before = null, after = null)
        )
        assertEquals("Нет разрешения на камеру", result.verdict)
    }

    @Test fun missingModelIsReported() {
        val result = HandTrackingDiagnostician.diagnose(input(model = -1L))
        assertTrue(result.verdict.contains("hand_landmarker.task"))
    }

    @Test fun missingCameraIsReported() {
        val result = HandTrackingDiagnostician.diagnose(input(anyCamera = false))
        assertEquals("Android не сообщает о наличии камеры", result.verdict)
    }

    @Test fun noCameraFramesIsFail() {
        val result = HandTrackingDiagnostician.diagnose(input(after = metrics(0, 0, 0)))
        assertTrue(result.verdict.startsWith("Камера не передала"))
    }

    @Test fun stuckModelIsDetected() {
        val result = HandTrackingDiagnostician.diagnose(
            input(after = metrics(120, 40, 0, busy = 80))
        )
        assertTrue(result.verdict.contains("не вернул ни одного результата"))
    }

    @Test fun blackFrameIsFail() {
        val result = HandTrackingDiagnostician.diagnose(
            input(after = metrics(120, 40, 40, luma = 2f, stddev = 0f))
        )
        assertTrue(result.verdict.startsWith("Кадр почти чёрный"))
    }

    @Test fun workingModelWithoutHandsWarns() {
        val result = HandTrackingDiagnostician.diagnose(input(hands = 0))
        assertEquals("MediaPipe работает, но руки не найдены", result.verdict)
    }

    @Test fun noHandsHintNamesTheCameraSelectedByTheUser() {
        val rearCameraReport = HandTrackingDiagnostician.diagnose(input(hands = 0)).render()
        assertTrue(rearCameraReport.contains("перед задней камерой"))

        val frontCameraReport = HandTrackingDiagnostician.diagnose(
            input(hands = 0, frontEnabled = true)
        ).render()
        assertTrue(frontCameraReport.contains("перед фронтальной камерой"))
        assertFalse(frontCameraReport.contains("перед задней камерой"))
    }


    @Test fun frontCameraIsReportedOnlyAsManuallyEnabled() {
        val report = HandTrackingDiagnostician.diagnose(input(frontEnabled = true))
        assertTrue(report.findings.any {
            it.title.contains("включена вручную через тумблер")
        })
    }

    @Test fun economyIntervalWarns() {
        val result = HandTrackingDiagnostician.diagnose(input(interval = 140L))
        assertTrue(result.verdict.startsWith("Интервал обработки увеличен"))
    }
    @Test fun reportSeparatesSceneFpsFromHandResultsAndModelCost() {
        val report = HandTrackingDiagnostician.diagnose(input().copy(
            sceneFramesRendered = 76L,
            before = metrics(100, 50, 50).copy(totalInferenceNanos = 4_000_000_000L),
            after = metrics(220, 90, 90).copy(totalInferenceNanos = 5_200_000_000L)
        )).render()
        assertTrue(report, report.contains("Сцена: 19.0 FPS"))
        assertTrue(report, report.contains("10.0 результата/с"))
        assertTrue(report, report.contains("Модель MediaPipe: 30.0 мс"))
    }

    @Test fun distinguishesOneHandLimitFromTwoHandDetectionFrequency() {
        val oneHand = HandTrackingDiagnostician.diagnose(input(after =
            metrics(120, 40, 40).copy(configuredMaxHands = 1))).render()
        assertTrue(oneHand, oneHand.contains("Профиль ограничен одной рукой"))

        val twoHands = HandTrackingDiagnostician.diagnose(input(
            before = metrics(100, 50, 50).copy(rawTwoHandResults = 6L, trackedTwoHandResults = 3L),
            after = metrics(220, 90, 90).copy(configuredMaxHands = 2,
                rawTwoHandResults = 30L, trackedTwoHandResults = 19L),
            hands = 2
        )).render()
        assertTrue(twoHands, twoHands.contains("Две руки: модель 24/40 · трекер 16/40"))
        assertFalse(twoHands.contains("Профиль ограничен одной рукой"))
    }
}
