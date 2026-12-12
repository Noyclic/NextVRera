package com.noyclic.questphonexr

import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Environment
import android.provider.MediaStore
import com.noyclic.questphonexr.runtime.AndroidRuntimeBrokerProbe
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.junit.FixMethodOrder
import java.io.File
import java.util.regex.Pattern

/**
 * End-to-end smoke test for the app entry flow.
 *
 * Device artifacts are copied to shared Downloads while the target APK is still
 * installed. The emulator runner uninstalls instrumentation packages afterwards,
 * which otherwise removes app-specific external storage before the CI script can
 * collect it.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class AppNavigationSmokeTest {

    @Test
    fun aLaunchLibraryAndReturnToModeSelection() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)

        // Google APIs emulators can leave a system ANR sheet from the launcher
        // over the app task. Clear it before launching the application under test.
        device.pressHome()
        dismissSystemNotRespondingDialog(device)

        val launchIntent = context.packageManager
            .getLaunchIntentForPackage(context.packageName)
        assertTrue("Launcher intent must be present", launchIntent != null)

        launchIntent!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        context.startActivity(launchIntent)

        device.waitForIdle()
        // A pending crash-report dialog from an earlier emulator test can appear
        // before the mode selector. Dismiss it, then wait for the real mode action.
        if (device.wait(Until.hasObject(By.text("Предыдущий запуск завершился с ошибкой")), 1_000)) {
            device.findObject(By.text("Закрыть"))?.click()
        }

        assertTrue(
            "XR Shell did not render its home title",
            device.wait(Until.hasObject(By.textContains("XR SHELL")), 20_000)
        )
        saveScreenshot(context, device, "xr-shell-home.png")
        assertTrue(
            "XR Shell did not expose the Game Library action",
            device.wait(Until.hasObject(By.text("Открыть библиотеку")), 10_000)
        )
        assertTrue(
            "XR Shell did not expose the APK manager shortcut",
            device.wait(Until.hasObject(By.text("Импорт / управление APK")), 5_000)
        )
        device.findObject(By.text("Импорт / управление APK")).click()
        assertTrue(
            "APK manager did not open from the Shell",
            device.wait(Until.hasObject(By.text("Импорт APK")), 10_000)
        )
        assertTrue(
            "APK manager did not retain the Shell return route",
            device.wait(Until.hasObject(By.text("← XR Shell")), 5_000)
        )
        device.pressBack()
        assertTrue(
            "Leaving APK manager did not return to XR Shell",
            device.wait(Until.hasObject(By.textContains("XR SHELL")), 5_000)
        )
        device.findObject(By.text("Открыть библиотеку")).click()

        assertTrue(
            "Game library did not open; check the emulator logcat artifact",
            device.wait(Until.hasObject(By.text("VR-игры")), 20_000)
        )
        saveScreenshot(context, device, "game-library.png")

        // The readiness panel is near the top; the APK import button is intentionally
        // lower in the scrollable library. Exercise both locations instead of assuming
        // every action is visible on the first screen.
        val readinessAction = UiScrollable(UiSelector().scrollable(true))
            .scrollIntoView(UiSelector().text("Показать возможности EndXR"))
        assertTrue(
            "EndXR readiness details button is missing from the scrollable game library",
            readinessAction
        )
        device.findObject(By.text("Показать возможности EndXR")).click()

        // The capability list is longer than the dialog viewport on a phone-sized
        // display. Scroll inside the active dialog before asserting the Actions row.
        val actionCapability = UiScrollable(UiSelector().scrollable(true))
            .scrollIntoView(UiSelector().textContains("OpenXR Action / Input API"))
        assertTrue(
            "OpenXR Action API limitation is missing from the readiness report",
            actionCapability
        )
        assertTrue(
            "OpenXR Action / Input API capability did not become visible",
            device.wait(Until.hasObject(By.textContains("OpenXR Action / Input API")), 5_000)
        )
        val inputAccessAction = UiScrollable(UiSelector().scrollable(true))
            .scrollIntoView(UiSelector().text("Управление доступом к вводу"))
        assertTrue(
            "Package-scoped EndXR input authorization control is missing",
            inputAccessAction
        )
        saveScreenshot(context, device, "runtime-readiness.png")
        device.pressBack()

        val importAction = UiScrollable(UiSelector().scrollable(true))
            .scrollIntoView(UiSelector().description("nextvrera:quest-apk-import"))
        assertTrue(
            "APK import action semantic target is missing from the scrollable library",
            importAction
        )

        device.pressBack()
        device.waitForIdle()
        assertTrue(
            "Back navigation did not return to the XR Shell home action",
            device.wait(Until.hasObject(By.text("Открыть библиотеку")), 10_000)
        )
        assertTrue(
            "XR Shell home title was not restored after leaving the library",
            device.wait(Until.hasObject(By.textContains("XR SHELL")), 5_000)
        )
        val modeSelectorAction = UiScrollable(UiSelector().scrollable(true))
            .scrollIntoView(UiSelector().text("Выбор режима"))
        assertTrue(
            "The secondary mode selector action is missing from the XR Shell scroll view",
            modeSelectorAction
        )
        val modeSelectorButton = device.findObject(By.text("Выбор режима"))
        assertTrue(
            "The secondary mode selector action is not visible after scrolling",
            modeSelectorButton != null && !modeSelectorButton.visibleBounds.isEmpty
        )
        modeSelectorButton!!.click()
        assertTrue(
            "The secondary mode selector could not be opened from XR Shell",
            device.wait(Until.hasObject(By.text("Выбери режим")), 5_000)
        )
        saveScreenshot(context, device, "mode-selection.png")
        device.pressBack()
        assertTrue(
            "Returning from the mode selector did not restore XR Shell",
            device.wait(Until.hasObject(By.textContains("XR SHELL")), 5_000)
        )
    }

    @Test
    fun bRuntimeServiceIsDiscoverableAndItsNativePayloadExists() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val packageManager = context.packageManager
        val runtimeServiceInfo = packageManager.getServiceInfo(
            ComponentName(
                context,
                com.noyclic.questphonexr.runtime.EndXrRuntimeService::class.java
            ),
            PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong())
        )
        assertEquals(
            "OpenXR runtime service must expose its own display name",
            context.getString(R.string.openxr_runtime_name),
            runtimeServiceInfo.loadLabel(packageManager).toString()
        )
        assertEquals(
            "OpenXR runtime service must expose the EndXR icon resource",
            R.drawable.ic_endxr_runtime,
            runtimeServiceInfo.icon
        )

        val report = AndroidRuntimeBrokerProbe.inspect(context)
        assertEquals(
            "Broker diagnostics must report the runtime service display name",
            context.getString(R.string.openxr_runtime_name),
            report.serviceLabel
        )
        assertTrue(
            "Broker diagnostics must detect the runtime service icon",
            report.serviceIconDeclared
        )
        val reportFile = File(context.cacheDir, "runtime-broker-probe.txt")
        reportFile.writeText(report.toDisplayText())
        publishCiArtifact(context, reportFile, "runtime-broker-probe.txt", "text/plain")

        assertTrue(
            "PackageManager did not discover the exported EndXR OpenXR Runtime Service:\n" +
                report.toDisplayText(),
            report.ownRuntimeServiceFound
        )
        assertTrue(
            "EndXR OpenXR Runtime Service is not exported:\n" + report.toDisplayText(),
            report.ownRuntimeServiceExported
        )
        assertTrue(
            "EndXR Runtime Service does not advertise OpenXR major version 1:\n" +
                report.toDisplayText(),
            report.majorVersion == 1
        )
        assertTrue(
            "EndXR Runtime Service metadata does not point to libendxr_openxr.so:\n" +
                report.toDisplayText(),
            report.soFilename == "libendxr_openxr.so"
        )
        assertTrue(
            "EndXR runtime native library is not present at the ServiceInfo nativeLibraryDir:\n" +
                report.toDisplayText(),
            report.nativeLibraryExists
        )
    }

    @Test
    fun zSandboxRunsLoaderFacingOpenXrProbeOnCurrentGlesContext() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)

        // Avoid the camera permission prompt obscuring the in-scene diagnostic label.
        device.executeShellCommand(
            "pm grant ${context.packageName} android.permission.CAMERA"
        )

        val sandboxIntent = Intent().setClassName(
            context.packageName,
            "${context.packageName}.sandbox.SandboxActivity"
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        context.startActivity(sandboxIntent)

        // Android 15 may show this education overlay on every transition into
        // immersive mode, including when the OpenXR diagnostic returns to Sandbox.
        dismissImmersiveModePrompt(device, 5_000)

        // The status label includes a human-readable summary after the PASS prefix.
        // Match the prefix rather than requiring the whole TextView to equal it.
        val probePassed = device.wait(
            Until.hasObject(By.textContains("OpenXR probe: PASS")),
            45_000
        )
        val diagnosticFile = File(
            requireNotNull(context.getExternalFilesDir(null)),
            "ci-diagnostics/endxr-openxr-latest.log"
        )
        val report = if (diagnosticFile.isFile) diagnosticFile.readText() else
            "Diagnostic report file was not written: " + diagnosticFile.absolutePath

        // Export before assertions and before the test runner uninstalls the app.
        // This preserves failure reports as well as passing reports for later CI collection.
        if (diagnosticFile.isFile) {
            publishCiArtifact(context, diagnosticFile, "endxr-openxr-latest.log", "text/plain")
        }

        assertTrue(
            "Sandbox did not pass the OpenXR runtime probe. Full diagnostic:\n" + report,
            probePassed
        )
        // Re-entering Sandbox after the loader-facing probe can trigger Android's
        // fullscreen education sheet again. Clear the system window before querying UI.
        dismissImmersiveModePrompt(device)

        assertTrue(
            "OpenXR probe did not persist a schema-v4 30-frame projection-layer report:\n" + report,
            report.contains("diagnostic_schema=4") &&
                report.contains("projection_layer_composition=PASS") &&
                report.contains("check_7=stereo projection layer composition + GLES backbuffer readback | PASS") &&
                report.contains("projection_layer_frames_submitted=30") &&
                report.contains("projection_layer_swapchain_images_seen=3") &&
                report.contains("check_8=30 consecutive OpenXR frames + triple-buffer rotation | PASS") &&
                report.contains("projection_layer_left_pixel_rgba=") &&
                report.contains("projection_layer_right_pixel_rgba=") &&
                report.contains("gl_renderer=") &&
                report.contains("gles_last_texture_allocation_error=")
        )

        assertTrue(
            "Capability report did not preserve independent hardware and runtime observations:\n" + report,
            report.contains("capability_evidence_scope=sandbox_openxr_self_test") &&
                report.contains("capability_evidence.vulkan.hardware_probe=") &&
                report.contains("capability_evidence.vulkan.runtime_enumeration=unavailable;reason=not_advertised") &&
                report.contains("capability_evidence.opengles.runtime_enumeration=advertised") &&
                report.contains("capability_evidence.opengles.runtime_instance=enabled") &&
                report.contains("capability_evidence.opengles.runtime_session=available") &&
                report.contains("capability_evidence.stereo_projection.graphics_backend=active")
        )

        assertTrue(
            "OpenXR probe did not verify config recovery, GLES texture binding and teardown:\n" + report,
            report.contains("gles_missing_egl_config_recovered=PASS") &&
                report.contains("gles_swapchain_preserves_client_texture_binding=PASS") &&
                report.contains("gles_teardown_without_current_context=PASS")
        )

        val trackingSourceLabel = "Источник трекинга · AUTO / ручной"
        val trackingSourceButton = By.text(trackingSourceLabel)

        // Use stable accessibility descriptions rather than translated button text.
        // The immersive-mode education sheet and activity recreation can delay the first
        // accessibility snapshot even after the GLES probe has completed.
        val settingsPanel = By.desc("Sandbox settings panel")
        val showSettingsButton = By.desc("Show sandbox settings")
        val hideSettingsButton = By.desc("Hide sandbox settings")
        var settingsReady = device.wait(Until.hasObject(settingsPanel), 5_000)
        if (!settingsReady && device.wait(Until.hasObject(showSettingsButton), 2_000)) {
            device.findObject(showSettingsButton).click()
            settingsReady = device.wait(Until.hasObject(settingsPanel), 3_000)
        }
        if (settingsReady && device.wait(Until.hasObject(showSettingsButton), 500)) {
            device.findObject(showSettingsButton).click()
            settingsReady = device.wait(Until.hasObject(hideSettingsButton), 3_000)
        }
        if (!settingsReady) {
            saveScreenshot(context, device, "sandbox-settings-panel-missing.png")
            val hierarchy = File(context.cacheDir, "sandbox-settings-hierarchy.xml")
            hierarchy.parentFile?.mkdirs()
            device.dumpWindowHierarchy(hierarchy)
            publishCiArtifact(context, hierarchy, "sandbox-settings-hierarchy.xml", "application/xml")
        }
        assertTrue(
            "Sandbox settings panel did not become visible (panel=" +
                device.hasObject(settingsPanel) + ", show=" +
                device.hasObject(showSettingsButton) + ", hide=" +
                device.hasObject(hideSettingsButton) + ", package=" +
                device.currentPackageName + ")",
            settingsReady && device.wait(Until.hasObject(hideSettingsButton), 3_000)
        )

        val gamesButton = By.text("Игры")
        for (attempt in 0 until 5) {
            val node = device.findObject(gamesButton)
            if (node != null && !node.visibleBounds.isEmpty) break
            device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4,
                device.displayWidth / 2, device.displayHeight / 3, 24)
            device.waitForIdle()
        }
        assertTrue("Sandbox games menu button is missing", device.hasObject(gamesButton))
        device.findObject(gamesButton).click()
        val orbitMode = By.text("Орбиты · пять доставок")
        val orbitMenuOpened = device.wait(Until.hasObject(orbitMode), 10_000)
        if (!orbitMenuOpened) {
            saveScreenshot(context, device, "sandbox-orbits-menu-missing.png")
            val hierarchy = File(context.cacheDir, "sandbox-orbits-menu-hierarchy.xml")
            device.dumpWindowHierarchy(hierarchy)
            publishCiArtifact(context, hierarchy, "sandbox-orbits-menu-hierarchy.xml", "application/xml")
        }
        assertTrue("Playable Orbits entry is missing after tapping Games", orbitMenuOpened)
        device.findObject(orbitMode).click()
        val playOrbits = By.desc("Начать игру Орбиты")
        val backToGames = By.desc("Вернуться к выбору игры")
        val instructionsReady = device.wait(Until.hasObject(playOrbits), 10_000)
        if (!instructionsReady) {
            saveScreenshot(context, device, "sandbox-orbits-instructions-missing.png")
            val hierarchy = File(context.cacheDir, "sandbox-orbits-instructions-hierarchy.xml")
            device.dumpWindowHierarchy(hierarchy)
            publishCiArtifact(context, hierarchy, "sandbox-orbits-instructions-hierarchy.xml", "application/xml")
        }
        assertTrue("Orbits instructions are missing a Play action", instructionsReady)
        assertTrue("Orbits instructions are missing a Back action", device.hasObject(backToGames))
        device.findObject(backToGames).click()
        assertTrue("Orbits instructions did not return to game selection",
            device.wait(Until.hasObject(By.text("Игры в песочнице")), 5_000))
        device.findObject(orbitMode).click()
        assertTrue("Orbits instructions could not be reopened", device.wait(Until.hasObject(playOrbits), 5_000))
        device.findObject(playOrbits).click()
        val orbitHud = By.textContains("ОРБИТЫ · 0/5")
        assertTrue("Orbits did not start or show its score", device.wait(Until.hasObject(orbitHud), 5_000))
        saveScreenshot(context, device, "sandbox-orbits.png")
        val inputHelp = By.desc("Источники ввода и помощь с камерой")
        val inputDialog = By.text("Ввод песочницы")
        assertTrue("Orbits input help is missing", device.wait(Until.hasObject(inputHelp), 5_000))
        device.findObject(inputHelp).click()
        assertTrue("Orbits input help did not open", device.wait(Until.hasObject(inputDialog), 5_000))
        device.pressBack()
        assertTrue("Orbits input help did not close", device.wait(Until.gone(inputDialog), 5_000))
        val pauseOrbits = By.desc("Поставить Орбиты на паузу")
        val resumeOrbits = By.desc("Продолжить Орбиты")
        val pausedHud = By.textContains("На паузе · прогресс сохранён")
        assertTrue("Orbits pause action is missing", device.wait(Until.hasObject(pauseOrbits), 5_000))
        device.findObject(pauseOrbits).click()
        assertTrue("Orbits did not report a paused round", device.wait(Until.hasObject(pausedHud), 5_000))
        assertTrue("Orbits resume action is missing", device.wait(Until.hasObject(resumeOrbits), 5_000))
        device.findObject(resumeOrbits).click()
        assertTrue("Orbits did not resume", device.wait(Until.gone(pausedHud), 5_000))
        assertTrue("Orbits resume did not restore the Pause action", device.hasObject(pauseOrbits))
        val restartOrbits = By.desc("Начать Орбиты заново")
        assertTrue("Orbits restart is missing", device.wait(Until.hasObject(restartOrbits), 5_000))
        device.findObject(restartOrbits).click()
        assertTrue("Orbits restart did not leave an active round",
            device.wait(Until.hasObject(orbitHud), 5_000) && device.hasObject(pauseOrbits))
        val returnToPhysics = By.desc("Вернуться к свободной физике и настройкам")
        assertTrue("Orbits exit is missing", device.wait(Until.hasObject(returnToPhysics), 5_000))
        device.findObject(returnToPhysics).click()
        assertTrue("Leaving Orbits did not reset its HUD", device.wait(Until.gone(orbitHud), 5_000))
        assertTrue("Settings did not return after Orbits", device.wait(Until.hasObject(hideSettingsButton), 3_000))

        // UiScrollable.scrollIntoView() first calls scrollToBeginning(), which throws
        // UiObjectNotFoundException when Android does not expose this ScrollView as a
        // SCROLLABLE accessibility node (for example when its content currently fits).
        // Use actual upward gestures within the visible settings panel instead. This
        // works whether the panel is already at the top or has a short/non-scrollable
        // content layout, and keeps the assertion focused on the real provider button.
        val displayWidth = device.displayWidth
        val displayHeight = device.displayHeight
        var trackingSourceVisible = false
        for (attempt in 0 until 10) {
            val node = device.findObject(trackingSourceButton)
            if (node != null && !node.visibleBounds.isEmpty) {
                trackingSourceVisible = true
                break
            }
            device.swipe(
                displayWidth / 2,
                (displayHeight * 0.72f).toInt(),
                displayWidth / 2,
                (displayHeight * 0.25f).toInt(),
                24
            )
            device.waitForIdle()
        }
        val finalTrackingSourceNode = device.findObject(trackingSourceButton)
        trackingSourceVisible = trackingSourceVisible ||
            (finalTrackingSourceNode != null && !finalTrackingSourceNode.visibleBounds.isEmpty)
        assertTrue(
            "Tracking provider selector is missing or could not be scrolled into view in Sandbox settings",
            trackingSourceVisible
        )
        // Re-check immediately before tapping: Android may recreate the overlay
        // after a fullscreen surface resumes or its first accessibility snapshot.
        dismissImmersiveModePrompt(device)
        assertTrue(
            "Sandbox was not restored after dismissing Android's fullscreen education overlay",
            device.wait(Until.hasObject(hideSettingsButton), 3_000)
        )
        device.findObject(trackingSourceButton).click()
        // The title includes the active selection mode (AUTO or MANUAL). Do not bind
        // this smoke test to one mode's suffix: the process/provider manager may have
        // been initialized by an earlier test or restored by Android. The actionable
        // AUTO row is the stronger signal that the choice dialog itself is open.
        device.waitForIdle()
        val providerDialogTitle = By.textContains("Источник отслеживания рук")
        val providerDialogTitleVisible = device.wait(
            Until.hasObject(providerDialogTitle),
            10_000
        )
        val autoProviderChoice = By.text("AUTO — выбирать по качеству и задержке")
        val autoProviderChoiceVisible = device.wait(
            Until.hasObject(autoProviderChoice),
            10_000
        )
        // Capture the actual selector before assertions so a future UI/accessibility
        // regression leaves the on-screen state in the CI diagnostics artifact.
        saveScreenshot(context, device, "sandbox-tracking-provider-selector.png")
        assertTrue(
            "Tracking provider selector did not open (titleVisible=" + providerDialogTitleVisible +
                ", autoChoiceVisible=" + autoProviderChoiceVisible +
                ", package=" + device.currentPackageName + ")",
            providerDialogTitleVisible || autoProviderChoiceVisible
        )
        // The choices must be actual list rows, not text hidden in an explanatory message.
        assertTrue(
            "AUTO provider choice is missing",
            device.wait(Until.hasObject(autoProviderChoice), 5_000)
        )
        assertTrue(
            "MediaPipe provider choice is missing",
            device.wait(Until.hasObject(By.text("MediaPipe — подключён")), 5_000)
        )
        assertTrue(
            "Hybrid MediaPipe + LiteRT provider is not marked as disabled by default",
            device.wait(Until.hasObject(By.text("MediaPipe + LiteRT — выключен")), 5_000)
        )
        assertTrue(
            "Standalone LiteRT is not clearly marked as unavailable until its model adapters are connected",
            device.wait(Until.hasObject(By.text("LiteRT Standalone — пока не подключён")), 5_000)
        )
        assertTrue(
            "GVXRS Dock is not clearly marked as unavailable",
            device.wait(Until.hasObject(By.text("GVXRS Dock Station — пока не подключён")), 5_000)
        )
        device.findObject(By.text("MediaPipe — подключён")).click()
        assertTrue(
            "Selecting MediaPipe did not close the provider selector",
            device.wait(Until.gone(By.text("MediaPipe — подключён")), 2_000)
        )
        assertTrue(
            "Tracking provider selector did not return after closing the selection dialog",
            device.wait(Until.hasObject(trackingSourceButton), 5_000)
        )
        device.findObject(trackingSourceButton).click()
        assertTrue(
            "AUTO choice did not reappear after reopening provider selector",
            device.wait(Until.hasObject(autoProviderChoice), 5_000)
        )
        device.findObject(autoProviderChoice).click()
        assertTrue(
            "Returning to AUTO did not close the provider selector",
            device.wait(Until.gone(autoProviderChoice), 2_000)
        )

        assertTrue(
            "Settings panel toggle did not appear",
            device.wait(Until.hasObject(By.text("Скрыть настройки")), 5_000)
        )
        device.findObject(By.text("Скрыть настройки")).click()
        assertTrue(
            "Settings panel did not hide",
            device.wait(Until.hasObject(By.text("Показать настройки")), 5_000)
        )

        val diagnosticsButton = By.text("Диагностика EndXR")
        assertTrue(
            "Always-visible EndXR diagnostics button is missing while settings are hidden",
            device.wait(Until.hasObject(diagnosticsButton), 5_000)
        )
        saveScreenshot(context, device, "sandbox-diagnostics-button.png")

        // Android 15 can show an immersive full-screen education sheet the first
        // time Sandbox hides system bars. It blocks taps on the app underneath.
        val immersiveConfirmation = By.text("Got it")
        if (device.wait(Until.hasObject(immersiveConfirmation), 1_000)) {
            device.findObject(immersiveConfirmation).click()
            assertTrue(
                "Android immersive-mode confirmation did not close",
                device.wait(Until.gone(immersiveConfirmation), 2_000)
            )
        }

        val externalProbeButton = By.text("Внешний OpenXR тест")
        assertTrue(
            "External OpenXR probe launcher is missing from Sandbox",
            device.wait(Until.hasObject(externalProbeButton), 5_000)
        )
        device.findObject(externalProbeButton).click()

        // The probe may already be installed on a developer/emulator image. In that
        // case the correct behavior is to open its separate APK, not show the
        // missing-APK dialog. Accept and verify either valid branch.
        val missingProbeDialog = By.textContains("Внешний OpenXR тест не установлен")
        val externalProbeReport = By.textContains("Khronos OpenXR Android Loader probe")
        val launchDeadline = android.os.SystemClock.uptimeMillis() + 8_000
        var missingProbeShown = false
        var externalProbeOpened = false
        while (
            android.os.SystemClock.uptimeMillis() < launchDeadline &&
            !missingProbeShown &&
            !externalProbeOpened
        ) {
            missingProbeShown = device.wait(Until.hasObject(missingProbeDialog), 250)
            externalProbeOpened = device.currentPackageName == "com.noyclic.xrclientprobe" ||
                device.wait(Until.hasObject(externalProbeReport), 250)
            if (!missingProbeShown && !externalProbeOpened) {
                android.os.SystemClock.sleep(100)
            }
        }
        assertTrue(
            "External probe tap produced neither the missing-APK explanation nor the separate probe UI. " +
                "Current package: ${device.currentPackageName}",
            missingProbeShown || externalProbeOpened
        )
        if (missingProbeShown) {
            // AlertDialog buttons may be exposed in uppercase by the active Android theme.
            // Match the visible close action case-insensitively instead of assuming title case.
            val closeAction = By.text(Pattern.compile("(?i)^закрыть$"))
            assertTrue(
                "Missing external probe dialog has no close action",
                device.wait(Until.hasObject(closeAction), 2_000)
            )
            val closeActionNode = requireNotNull(device.findObject(closeAction)) {
                "Missing-probe dialog close action disappeared after its visibility wait"
            }
            closeActionNode.click()
            device.waitForIdle()
            if (!device.wait(Until.gone(missingProbeDialog), 2_000)) {
                // A modal AlertDialog can remain the active accessibility window on Android 15
                // even after UiAutomator reports the negative-button tap. Back is a safe,
                // deterministic dismissal fallback; never continue while the modal is present.
                device.pressBack()
            }
            assertTrue(
                "Missing-probe dialog remained open after the close action",
                device.wait(Until.gone(missingProbeDialog), 2_000)
            )
            if (!device.wait(Until.hasObject(diagnosticsButton), 2_000)) {
                // A missing accessibility root can make Until.gone report a dialog as absent
                // while the modal window still blocks Sandbox controls. Probe the actual
                // underlying action before deciding that the screen has been restored.
                device.pressBack()
            }
            assertTrue(
                "Sandbox diagnostics action remained blocked after dismissing the missing-probe dialog",
                device.wait(Until.hasObject(diagnosticsButton), 5_000)
            )
            assertTrue(
                "Closing the missing-probe dialog did not restore Sandbox",
                device.wait(Until.hasObject(By.text("Показать настройки")), 5_000)
            )
        } else {
            device.pressBack()
            assertTrue(
                "Returning from the external probe did not restore Sandbox",
                device.wait(Until.hasObject(By.text("Показать настройки")), 5_000)
            )
        }

        // Android 15 may suppress or expose toast overlays inconsistently to UiAutomator.
        // Verify the app's own post-setPrimaryClip log instead of reading another process's clipboard.
        device.waitForIdle()
        val diagnosticsReturned = device.wait(Until.hasObject(diagnosticsButton), 5_000)
        saveScreenshot(context, device, "sandbox-diagnostics-after-external-probe.png")
        assertTrue(
            "Returning from the external OpenXR probe did not restore the always-visible EndXR diagnostics action. " +
                "Current package: ${device.currentPackageName}",
            diagnosticsReturned
        )
        val restoredDiagnosticsButton = requireNotNull(device.findObject(diagnosticsButton)) {
            "EndXR diagnostics button disappeared after its visibility wait"
        }
        device.executeShellCommand("logcat -c")
        restoredDiagnosticsButton.click()
        val copyDeadline = android.os.SystemClock.uptimeMillis() + 5_000
        var copyLog = ""
        while (
            android.os.SystemClock.uptimeMillis() < copyDeadline &&
            !copyLog.contains("Clipboard setPrimaryClip completed")
        ) {
            copyLog = device.executeShellCommand("logcat -d -s EndXR-DIAG:I")
            if (!copyLog.contains("Clipboard setPrimaryClip completed")) {
                android.os.SystemClock.sleep(100)
            }
        }
        assertTrue(
            "EndXR diagnostics action did not complete setPrimaryClip. Log:\n" + copyLog,
            copyLog.contains("Clipboard setPrimaryClip completed")
        )
    }

    private fun dismissImmersiveModePrompt(
        device: UiDevice,
        waitForPromptMs: Long = 1_000
    ) {
        val prompt = By.text("Got it")
        if (!device.wait(Until.hasObject(prompt), waitForPromptMs)) return

        device.findObject(prompt)?.click()
        assertTrue(
            "Android immersive-mode education overlay did not dismiss",
            device.wait(Until.gone(prompt), 3_000)
        )
        device.waitForIdle()
    }

    private fun dismissSystemNotRespondingDialog(device: UiDevice) {
        val anrTitle = By.textContains("isn't responding")
        if (!device.wait(Until.hasObject(anrTitle), 1_000)) return

        // Closing the unresponsive system launcher is safer than waiting on an
        // overlay that can steal accessibility focus from the app under test.
        val closeApp = By.text("Close app")
        if (device.wait(Until.hasObject(closeApp), 2_000)) {
            device.findObject(closeApp)?.click()
            device.waitForIdle()
        }
    }

    private fun saveScreenshot(context: Context, device: UiDevice, fileName: String) {
        val root = requireNotNull(context.getExternalFilesDir(null)) {
            "External app storage is unavailable in the emulator"
        }
        val directory = File(root, "ci-screenshots")
        check(directory.exists() || directory.mkdirs()) {
            "Could not create screenshot directory: ${directory.absolutePath}"
        }
        val screenshot = File(directory, fileName)
        assertTrue(
            "Could not save emulator screenshot: $fileName",
            device.takeScreenshot(screenshot)
        )
        publishCiArtifact(context, screenshot, fileName, "image/png")
    }

    /**
     * Publish a durable CI copy under Downloads/QuestPhoneXR-CI.
     * MediaStore avoids legacy storage permissions and survives package uninstall.
     */
    private fun publishCiArtifact(
        context: Context,
        source: File,
        displayName: String,
        mimeType: String
    ) {
        check(source.isFile && source.length() > 0L) {
            "CI artifact source is missing or empty: ${source.absolutePath}"
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/QuestPhoneXR-CI/"
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = requireNotNull(
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ) { "Could not create Downloads entry for $displayName" }

        try {
            val output = requireNotNull(resolver.openOutputStream(uri, "w")) {
                "Could not open Downloads output stream for $displayName"
            }
            source.inputStream().use { input ->
                output.use { input.copyTo(it) }
            }
            val ready = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            check(resolver.update(uri, ready, null, null) == 1) {
                "Could not finalize Downloads entry for $displayName"
            }
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }
}
