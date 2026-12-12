package com.noyclic.questphonexr.catalog

import com.noyclic.questphonexr.runtime.EndXrLaunchCapture
import org.junit.Assert.*
import org.junit.Test

class ApkLaunchCardResultTest {
    @Test
    fun matchingVersionWithoutLauncherRecommendsCompleteApkSet() {
        assertEquals(
            ApkLaunchAvailability.NO_LAUNCHER,
            ApkLaunchAvailability.evaluate(ImportedApkInstallMatch.MATCHES_IMPORTED_VERSION, false, true)
        )
        assertEquals(
            ApkLaunchAvailability.NEEDS_MATCHING_VERSION,
            ApkLaunchAvailability.evaluate(ImportedApkInstallMatch.DIFFERENT_VERSION, true, true)
        )
    }

    @Test
    fun matchedImportWithAuditReadyCanSendAndroidRequestButDoesNotProveXr() {
        assertEquals(
            ApkLaunchAvailability.READY,
            ApkLaunchAvailability.evaluate(ImportedApkInstallMatch.MATCHES_IMPORTED_VERSION, true, true)
        )
        assertEquals(
            ApkLaunchAvailability.AUDIT_PENDING,
            ApkLaunchAvailability.evaluate(ImportedApkInstallMatch.MATCHES_IMPORTED_VERSION, true, false)
        )
    }

    @Test
    fun baldiAcceptedWithInputGrantAndNoEventConfirmsNeitherXrNorInputUse() {
        val result = ApkLaunchCardResult(true, true, true, EndXrLaunchCapture.NO_AUTHORIZED_EVENT)
        val lines = result.lines()
        assertTrue(lines.any { it.contains("Android принял") })
        assertTrue(lines.any { it.contains("XR-сессия: не подтверждена") })
        assertTrue(lines.any { it.contains("Ввод: разрешён") && it.contains("не подтверждено") })
        assertTrue(lines.any { it.contains("видимое стерео не проверено") })
    }

    @Test
    fun boredSaberProjectionDoesNotAutomaticallyProveOnScreenStereoOrResponsiveHands() {
        val result = ApkLaunchCardResult(true, true, true, EndXrLaunchCapture.PROJECTION_COMPOSITED)
        val lines = result.lines()
        assertTrue(lines.any { it.contains("XR-сессия: подтверждена") })
        assertTrue(lines.any { it.contains("EndXR скомпозировал") && it.contains("видимое стерео не проверено") })
        assertTrue(lines.any { it.contains("использование игрой не подтверждено") })
        assertEquals(result, ApkLaunchCardResult.decode(result.encode()))
    }

    @Test
    fun failedDispatchDoesNotExposeAStaleSessionOrRawDiagnosticContent() {
        val result = ApkLaunchCardResult(true, false, true, EndXrLaunchCapture.PROJECTION_COMPOSITED)
        assertTrue(result.lines().any { it.contains("Android отклонил") })
        assertFalse(result.lines().any { it.contains("скомпозировал") })
        assertNull(ApkLaunchCardResult.decode("true|true|true|arbitrary raw log"))
        assertNull(ApkLaunchCardResult.decode("false|true|true|PROJECTION_COMPOSITED"))
    }
}
