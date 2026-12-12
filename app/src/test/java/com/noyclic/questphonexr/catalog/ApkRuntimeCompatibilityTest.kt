package com.noyclic.questphonexr.catalog

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkRuntimeCompatibilityTest {
    private fun sample(
        packageName: String = "com.example.game",
        minSdk: Int = 29,
        nativeAbis: List<String> = listOf("arm64-v8a"),
        requiredFeatures: List<String> = emptyList(),
        vrMetadataKeys: List<String> = emptyList(),
        vrMetadataValues: Map<String, String> = emptyMap()
    ) = ImportedApkInfo(
        id = "test",
        fileName = "test.apk",
        originalName = "test.apk",
        displayName = "Test",
        packageName = packageName,
        versionName = "1.0",
        versionCode = 1L,
        minSdk = minSdk,
        targetSdk = 35,
        nativeAbis = nativeAbis,
        requiredFeatures = requiredFeatures,
        vrMetadataKeys = vrMetadataKeys,
        vrMetadataValues = vrMetadataValues,
        sizeBytes = 1L,
        importedAtEpochMs = 1L
    )

    @Test
    fun capturesGearVrMarkerStoredAsValueUnderGenericMetadataKey() {
        val collected = VrManifestMetadataFilter.collect(
            mapOf(
                "mode" to "com.samsung.android.hmt.vrsvc",
                "com.oculus.vr.application.mode" to "quest",
                "analytics.enabled" to true
            )
        )

        assertEquals("com.samsung.android.hmt.vrsvc", collected["mode"])
        assertEquals("quest", collected["com.oculus.vr.application.mode"])
        assertEquals(setOf("mode", "com.oculus.vr.application.mode"), collected.keys)
    }

    @Test
    fun preservesVrMetadataKeyValuesAndIgnoresUnrelatedEntries() {
        val collected = VrManifestMetadataFilter.collect(
            mapOf(
                "com.example.vr.mode" to "immersive",
                "ordinary.setting" to "enabled",
                "com.example.xr.runtime" to "openxr"
            )
        )

        assertEquals("immersive", collected["com.example.vr.mode"])
        assertEquals("openxr", collected["com.example.xr.runtime"])
        assertTrue("ordinary.setting" !in collected)
    }

    @Test
    fun apkFingerprintIsStableAndChangesWhenBytesChange() {
        val first = File.createTempFile("endgvr-first-", ".apk")
        val second = File.createTempFile("endgvr-second-", ".apk")
        try {
            first.writeBytes("gear-vr-apk-fixture".toByteArray())
            second.writeBytes("gear-vr-apk-fixture".toByteArray())

            val firstHash = ApkArchiveFingerprint.sha256(first)
            assertEquals(firstHash, ApkArchiveFingerprint.sha256(second))
            assertTrue(firstHash.matches(Regex("[0-9a-f]{64}")))

            second.appendText("-changed")
            assertNotEquals(firstHash, ApkArchiveFingerprint.sha256(second))
        } finally {
            first.delete()
            second.delete()
        }
    }

    @Test
    fun routesOculusUnityXrPluginToLegacyBridgeInsteadOfOpenXrRuntime() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(),
            archiveEntries = listOf("lib/arm64-v8a/libunity.so", "lib/arm64-v8a/libOVRPlugin.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.LEGACY_OCULUS_MOBILE_CANDIDATE, result.route)
        assertEquals("Unity", result.engine)
        assertTrue(result.xrTechnologies.contains("Meta/Oculus XR"))
        assertTrue(result.xrTechnologies.contains("Legacy Oculus Mobile SDK"))
        assertTrue(result.xrTechnologies.contains("Oculus Unity XR (legacy)"))
        assertTrue(result.details.any { it.contains("не Khronos OpenXR-клиент") })
        assertTrue(result.findings.any { it.id == "legacy-oculus-runtime" })
    }

    @Test
    fun surfacesOvrElfDynamicDependenciesInLegacyApkAssessment() {
        val elfReport = NativeElfDynamicReport(
            archivePath = "lib/arm64-v8a/libOVRPlugin.so",
            elfClassBits = 64,
            machine = 183,
            abi = "arm64-v8a",
            neededLibraries = listOf("libvrapi.so", "libandroid.so"),
            importedLegacySymbols = listOf("vrapi_Initialize"),
            importedOpenXrSymbols = emptyList(),
            dynamicSymbolCount = 128,
            inputTruncated = false
        )
        val result = ApkRuntimeCompatibility.assess(
            info = sample(),
            archiveEntries = listOf(
                "lib/arm64-v8a/libunity.so",
                "lib/arm64-v8a/libOVRPlugin.so"
            ),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet(),
            nativeElfReports = listOf(elfReport)
        )

        assertEquals(ApkLaunchRoute.LEGACY_OCULUS_MOBILE_CANDIDATE, result.route)
        assertTrue(result.audit.nativeElfReports.single().hasLegacyOvrEvidence)
        assertTrue(result.details.any { it.contains("ELF dynamic-link evidence") })
        assertTrue(result.details.any { it.contains("linker namespace") })
        assertTrue(result.findings.any { it.id == "legacy-native-elf-contract" })
    }

    @Test
    fun blocksMalformedNativePackageWhenElfAbiDisagreesWithItsLibDirectory() {
        val mismatch = NativeElfDynamicReport(
            archivePath = "lib/armeabi-v7a/libOVRPlugin.so",
            elfClassBits = 64,
            machine = 183,
            abi = "arm64-v8a",
            neededLibraries = listOf("libvrapi.so"),
            importedLegacySymbols = listOf("vrapi_Initialize"),
            importedOpenXrSymbols = emptyList(),
            dynamicSymbolCount = 128,
            inputTruncated = false
        )
        val result = ApkRuntimeCompatibility.assess(
            info = sample(nativeAbis = listOf("armeabi-v7a")),
            archiveEntries = listOf("lib/armeabi-v7a/libOVRPlugin.so", "lib/armeabi-v7a/libunity.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            missingRequiredFeatures = emptySet(),
            nativeElfReports = listOf(mismatch)
        )

        assertEquals(ApkLaunchRoute.DEVICE_REQUIREMENTS_BLOCKED, result.route)
        assertTrue(result.details.any { it.contains("ELF ABI mismatch") })
        assertTrue(result.findings.any { it.id == "native-elf-abi-directory-mismatch" })
    }

    @Test
    fun routesExplicitGearVrApkMarkersToEndGvrInsteadOfQuestRuntime() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(vrMetadataKeys = listOf("com.samsung.android.vr.application.mode")),
            archiveEntries = listOf("lib/armeabi-v7a/libvrapi.so", "lib/armeabi-v7a/libunity.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.GEAR_VR_LEGACY_CANDIDATE, result.route)
        assertTrue(result.xrTechnologies.contains("Gear VR (legacy)"))
        assertTrue(result.details.any { it.contains("EndGVR") })
    }

    @Test
    fun metadataValuesAreIncludedInTheStaticAudit() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(
                nativeAbis = listOf("armeabi-v7a"),
                vrMetadataKeys = listOf("com.example.vr.mode"),
                vrMetadataValues = mapOf("com.example.vr.mode" to "com.samsung.android.hmt.vrsvc")
            ),
            archiveEntries = listOf("lib/armeabi-v7a/libvrapi.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("armeabi-v7a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.GEAR_VR_LEGACY_CANDIDATE, result.route)
        assertTrue(result.audit.metadataValues.contains("com.samsung.android.hmt.vrsvc"))
    }

    @Test
    fun keepsGenericVrApiEvidenceSeparateFromDefiniteGearVr() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(nativeAbis = listOf("armeabi-v7a")),
            archiveEntries = listOf("lib/armeabi-v7a/libvrapi.so", "lib/armeabi-v7a/libunity.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("armeabi-v7a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.LEGACY_OCULUS_MOBILE_CANDIDATE, result.route)
        assertTrue(result.xrTechnologies.contains("Legacy Oculus Mobile SDK"))
        assertTrue(result.xrTechnologies.none { it == "Gear VR (legacy)" })
    }

    @Test
    fun routesApkWithGearVrManifestServiceToEndGvr() {
        val info = sample().copy(
            serviceNames = listOf("com.samsung.android.hmt.vrsvc.system.SystemService"),
            requestedPermissions = listOf("com.samsung.android.hmt.vrsvc.permission.READ")
        )
        val result = ApkRuntimeCompatibility.assess(
            info = info,
            archiveEntries = listOf("lib/armeabi-v7a/libvrapi.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.GEAR_VR_LEGACY_CANDIDATE, result.route)
        assertTrue(result.details.any { it.contains("manifest component") })
    }

    @Test
    fun buildsStaticAuditForLegacyGearVrSdkAndManifestReferences() {
        val info = sample().copy(
            vrMetadataKeys = listOf("com.samsung.android.vr.application.mode"),
            requestedPermissions = listOf("com.samsung.android.hmt.vrsvc.permission.READ"),
            serviceNames = listOf("com.samsung.android.hmt.vrsvc.system.SystemService")
        )
        val result = ApkRuntimeCompatibility.assess(
            info = info,
            archiveEntries = listOf(
                "lib/armeabi-v7a/libvrapi.so",
                "lib/armeabi-v7a/libunity.so"
            ),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.GEAR_VR_LEGACY_CANDIDATE, result.route)
        assertTrue(result.audit.nativeLibraries.contains("libvrapi.so"))
        assertTrue(result.audit.nativeLibraries.contains("libunity.so"))
        assertTrue(result.audit.sdkRuntimeMarkers.contains("libvrapi.so"))
        assertTrue(result.audit.manifestReferences.any { it.contains("samsung.android.hmt") })
        assertTrue(result.audit.componentReferences.any { it.contains("SystemService") })
        assertTrue(result.audit.abiSummary.contains("armeabi-v7a"))
    }

    @Test
    fun openXrLoaderIsReportedWithoutBeingMislabelledAsLegacyOculusRuntime() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(),
            archiveEntries = listOf(
                "lib/arm64-v8a/libopenxr_loader.so",
                "lib/arm64-v8a/libunity.so"
            ),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet()
        )

        assertTrue(result.audit.nativeLibraries.contains("libopenxr_loader.so"))
        assertTrue(result.audit.sdkRuntimeMarkers.contains("libopenxr_loader.so"))
        assertTrue(result.audit.openXrEntryPointReferences.isEmpty())
        assertTrue(result.details.any { it.contains("клиентские вызовы не обнаружены") })
        assertTrue(result.audit.sdkRuntimeMarkers.none { it == "libvrapi.so" })
    }

    @Test
    fun identifiesOpenXrProjectAsNeedingActiveRuntime() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(),
            archiveEntries = listOf("lib/arm64-v8a/libopenxr_loader.so", "lib/arm64-v8a/libunity.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE, result.route)
        assertTrue(result.xrTechnologies.contains("OpenXR"))
        assertTrue(result.details.any { it.contains("camera foreground service") })
        assertTrue(result.details.any { it.contains("Android gamepad capture") })
        assertTrue(result.details.any { it.contains("haptics") })
    }

    @Test
    fun missingVrHeadtrackingDoesNotHideOpenXrEndXrPreflight() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(requiredFeatures = listOf("android.hardware.vr.headtracking")),
            archiveEntries = listOf(
                "lib/arm64-v8a/libopenxr_loader.so",
                "lib/arm64-v8a/libgodot_android.so"
            ),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = setOf("android.hardware.vr.headtracking")
        )

        assertEquals(ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE, result.route)
        assertTrue(result.details.any { it.contains("android.hardware.vr.headtracking") })
        assertTrue(result.details.any { it.contains("EndXR preflight") })
    }

    @Test
    fun missingRequiredFeatureWarnsWithoutClaimingSideloadInstallIsBlocked() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(requiredFeatures = listOf("android.hardware.vr.headtracking")),
            archiveEntries = listOf("lib/arm64-v8a/libexample.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = setOf("android.hardware.vr.headtracking")
        )

        assertEquals(ApkLaunchRoute.XR_SOURCE_ADAPTATION_REQUIRED, result.route)
        assertTrue(result.details.any { it.contains("не доказывает запрет sideload") })
        assertTrue(result.findings.any { it.id == "missing-uses-feature" })
        assertTrue(result.findings.none { it.severity == ApkCompatibilityFindingSeverity.BLOCKER })
    }

    @Test
    fun detectsMetaRuntimeFromManifestPermissionsAndServicesWithoutOvrLibraries() {
        val info = sample().copy(
            requestedPermissions = listOf("com.oculus.permission.USE_SCENE"),
            serviceNames = listOf("com.oculus.vr.OVRService")
        )
        val result = ApkRuntimeCompatibility.assess(
            info = info,
            archiveEntries = listOf("lib/arm64-v8a/libunity.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.QUEST_RUNTIME_REQUIRED, result.route)
        assertTrue(result.xrTechnologies.contains("Meta/Oculus XR"))
        assertTrue(result.audit.vendorRuntimeReferences.contains("com.oculus.permission.USE_SCENE"))
        assertTrue(result.audit.vendorRuntimeReferences.contains("com.oculus.vr.OVRService"))
        assertTrue(result.findings.any { it.id == "meta-runtime-dependency" })
    }

    @Test
    fun keepsOpenXrPreflightButReportsMetaDependenciesWhenBothAppear() {
        val info = sample().copy(
            requestedPermissions = listOf("com.oculus.permission.HAND_TRACKING")
        )
        val result = ApkRuntimeCompatibility.assess(
            info = info,
            archiveEntries = listOf(
                "lib/arm64-v8a/libopenxr_loader.so",
                "lib/arm64-v8a/libunity.so"
            ),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE, result.route)
        assertTrue(result.findings.any { it.id == "meta-runtime-dependency" })
        assertTrue(result.findings.any { it.id == "external-runtime-unverified" })
    }

    @Test
    fun keepsPlainAndroidApkAsLaunchCandidateWithoutClaimingVrSupport() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(),
            archiveEntries = listOf("lib/arm64-v8a/libexample.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.ANDROID_APP_CANDIDATE, result.route)
        assertTrue(result.details.any { it.contains("не подтверждаются") })
    }

    @Test
    fun importedApkInstallStateDistinguishesNotInstalledFromImportedOnly() {
        assertEquals(
            ImportedApkInstallMatch.NOT_INSTALLED,
            classifyImportedApkInstall(importedVersionCode = 12L, installedVersionCode = null)
        )
    }

    @Test
    fun importedApkInstallStateAcceptsOnlyTheExactInstalledVersion() {
        assertEquals(
            ImportedApkInstallMatch.MATCHES_IMPORTED_VERSION,
            classifyImportedApkInstall(importedVersionCode = 12L, installedVersionCode = 12L)
        )
        assertEquals(
            ImportedApkInstallMatch.DIFFERENT_VERSION,
            classifyImportedApkInstall(importedVersionCode = 12L, installedVersionCode = 11L)
        )
        assertEquals(
            ImportedApkInstallMatch.DIFFERENT_VERSION,
            classifyImportedApkInstall(importedVersionCode = 12L, installedVersionCode = 13L)
        )
    }

    @Test
    fun blocksApkWhenNativeAbiDoesNotMatch() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(nativeAbis = listOf("x86_64")),
            archiveEntries = listOf("lib/x86_64/libexample.so"),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.DEVICE_REQUIREMENTS_BLOCKED, result.route)
    }
    @Test
    fun routesMetaMarkedAppsThroughEndXrWhenTheyAlsoBundleOpenXrLoader() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(),
            archiveEntries = listOf(
                "lib/arm64-v8a/libunity.so",
                "lib/arm64-v8a/libOVRPlugin.so",
                "lib/arm64-v8a/libopenxr_loader.so"
            ),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE, result.route)
        assertTrue(result.xrTechnologies.contains("OpenXR"))
        assertTrue(result.xrTechnologies.contains("Meta/Oculus XR"))
        assertTrue(result.details.any { it.contains("отдельные Meta Runtime API") })
    }

    
    @Test
    fun scansAppNativeLibrariesForVulkanAndOpenXrExtensionMarkers() {
        val apk = File.createTempFile("endxr-native-audit-", ".apk")
        try {
            ZipOutputStream(apk.outputStream().buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("lib/arm64-v8a/libopenxr_loader.so"))
                zip.write("XR_LOADER_ONLY_EXTENSION".toByteArray())
                zip.closeEntry()

                zip.putNextEntry(ZipEntry("lib/arm64-v8a/libgame.so"))
                zip.write(
                    "XR_KHR_vulkan_enable XR_EXT_hand_tracking XR_EXT_hand_interaction xrCreateInstance xrCreateSession xrEndFrame vkCreateInstance libvulkan.so eglCreateContext"
                        .toByteArray()
                )
                zip.closeEntry()
            }

            val result = ApkRuntimeCompatibility.inspect(
                info = sample(),
                archive = apk,
                deviceApiLevel = 35,
                supportedAbis = listOf("arm64-v8a"),
                missingRequiredFeatures = emptySet()
            )

            assertTrue(result.audit.openXrExtensionReferences.contains("XR_KHR_vulkan_enable"))
            assertTrue(result.audit.openXrExtensionReferences.contains("XR_EXT_hand_tracking"))
            assertTrue(result.audit.openXrExtensionReferences.contains("XR_EXT_hand_interaction"))
            assertTrue(result.details.none {
                it.contains("не рекламирует") && it.contains("XR_EXT_hand_interaction")
            })
            assertTrue("XR_LOADER_ONLY_EXTENSION" !in result.audit.openXrExtensionReferences)
            assertTrue(result.audit.openXrEntryPointReferences.contains("xrCreateInstance"))
            assertTrue(result.audit.openXrEntryPointReferences.contains("xrCreateSession"))
            assertTrue(result.audit.openXrEntryPointReferences.contains("xrEndFrame"))
            assertTrue(result.audit.graphicsApiMarkers.contains("vkCreateInstance"))
            assertTrue(result.audit.graphicsApiMarkers.contains("libvulkan.so"))
            assertTrue(result.audit.graphicsApiMarkers.contains("eglCreateContext"))
            assertTrue(result.details.any { it.contains("Vulkan-маркеры") })
            assertTrue(result.details.any { it.contains("не рекламирует") })
            assertTrue(result.findings.any { it.id == "vulkan-backend-risk" })
            assertTrue(result.findings.any {
                it.id == "unsupported-openxr-extension" && it.evidence == "XR_KHR_vulkan_enable"
            })
            assertTrue(result.findings.any {
                it.id == "partial-openxr-extension" && it.evidence == "XR_EXT_hand_interaction"
            })
        } finally {
            apk.delete()
        }
    }

    @Test
    fun reusesArchiveScanForRepeatedLibraryRendersAndInvalidatesChangedFile() {
        val apk = File.createTempFile("nextvrera-audit-cache-", ".apk")
        try {
            ZipOutputStream(apk.outputStream().buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("lib/arm64-v8a/libgame.so"))
                zip.write("xrCreateInstance XR_KHR_vulkan_enable".toByteArray())
                zip.closeEntry()
            }
            val info = sample()
            val abis = listOf("arm64-v8a")
            val missing = emptySet<String>()

            ApkRuntimeCompatibility.inspect(
                info = info,
                archive = apk,
                deviceApiLevel = 35,
                supportedAbis = abis,
                missingRequiredFeatures = missing
            )
            assertNotNull(
                "The completed scan should be available to the next library render without ZIP I/O",
                ApkRuntimeCompatibility.cachedAssessment(info, apk, 35, abis, missing)
            )

            assertTrue("Could not change the test archive timestamp", apk.setLastModified(apk.lastModified() + 5_000L))
            assertNull(
                "A changed archive must not reuse a stale static audit",
                ApkRuntimeCompatibility.cachedAssessment(info, apk, 35, abis, missing)
            )
        } finally {
            apk.delete()
        }
    }

    @Test
    fun unityClientWithGenericSamsungVrMetadataCanUseManagedOpenXrPreflight() {
        val metadata = mapOf("com.samsung.android.vr.application.mode" to "vr_only")
        val info = sample(vrMetadataKeys = metadata.keys.toList(),
            vrMetadataValues = metadata, requiredFeatures = listOf("android.hardware.vr.headtracking"))
        val entries = listOf("lib/arm64-v8a/libunity.so", "lib/arm64-v8a/libOVRPlugin.so",
            "lib/arm64-v8a/libopenxr_loader.so",
            "assets/bin/Data/UnitySubsystems/UnityOpenXR/UnitySubsystemsManifest.json")
        val missing = setOf("android.hardware.vr.headtracking")
        val result = ApkRuntimeCompatibility.assess(info, entries, 35, listOf("arm64-v8a"), missing,
            nativeOpenXrClientPaths = listOf("lib/arm64-v8a/libOVRPlugin.so"))
        assertEquals(ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE, result.route)
        assertTrue(result.xrTechnologies.contains("Gear VR (legacy)"))
        assertTrue(result.findings.any { it.id == "legacy-oculus-openxr-hybrid" })

        val noClient = ApkRuntimeCompatibility.assess(info, entries, 35, listOf("arm64-v8a"), missing)
        assertEquals(ApkLaunchRoute.GEAR_VR_LEGACY_CANDIDATE, noClient.route)
    }

    @Test
    fun hybridOpenXrAndLegacyVrApiApkPrioritizesOpenXrCandidateRoute() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(),
            archiveEntries = listOf(
                "lib/arm64-v8a/libopenxr_loader.so",
                "lib/arm64-v8a/libvrapi.so",
                "lib/arm64-v8a/libunity.so"
            ),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE, result.route)
        assertTrue(result.xrTechnologies.contains("OpenXR"))
        assertTrue(result.findings.any { it.id == "legacy-oculus-openxr-hybrid" })
    }

    @Test
    fun openXrLoaderForAnotherAbiDoesNotOfferManagedLaunch() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(nativeAbis = listOf("arm64-v8a", "x86")),
            archiveEntries = listOf(
                "lib/x86/libopenxr_loader.so",
                "lib/arm64-v8a/libOVRPlugin.so",
                "lib/arm64-v8a/libvrapi.so",
                "assets/openxr_settings.json"
            ),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a"),
            missingRequiredFeatures = emptySet()
        )

        assertEquals(ApkLaunchRoute.LEGACY_OCULUS_MOBILE_CANDIDATE, result.route)
        assertEquals("arm64-v8a", result.audit.targetNativeAbi)
        assertEquals(listOf("x86"), result.audit.openXrNativeEvidenceAbis)
        assertTrue(result.findings.any { it.id == "openxr-native-evidence-other-abi" })
        val copiedReport = buildString {
            ApkDevelopmentReportGenerator.appendLaunchRouteEvidence(this, result)
        }
        assertTrue(copiedReport.contains("endxr_preflight=OPENXR_EVIDENCE_OTHER_ABI"))
    }

    @Test
    fun installedArmAbiOverridesArchivePreferenceForOpenXrPreflight() {
        val result = ApkRuntimeCompatibility.assess(
            info = sample(nativeAbis = listOf("arm64-v8a", "armeabi-v7a")),
            archiveEntries = listOf(
                "lib/arm64-v8a/libopenxr_loader.so", "lib/armeabi-v7a/libvrapi.so"
            ),
            deviceApiLevel = 35,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            missingRequiredFeatures = emptySet(),
            installedNativeLibraryDir = "/data/app/test/lib/arm"
        )

        assertEquals("armeabi-v7a", result.audit.targetNativeAbi)
        assertEquals(ApkLaunchRoute.LEGACY_OCULUS_MOBILE_CANDIDATE, result.route)
    }

    @Test
    fun scanFindsOpenXrEntryPointsInClientLibraryOfSelectedAbi() {
        val apk = File.createTempFile("nextvrera-cross-abi", ".apk")
        try {
            ZipOutputStream(apk.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("lib/x86/libopenxr_loader.so"))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("lib/arm64-v8a/libclient.so"))
                zip.write("xrCreateInstance\u0000xrGetInstanceProcAddr".toByteArray())
                zip.closeEntry()
            }
            val result = ApkRuntimeCompatibility.inspect(
                info = sample(nativeAbis = listOf("arm64-v8a", "x86")),
                archive = apk,
                deviceApiLevel = 35,
                supportedAbis = listOf("arm64-v8a"),
                missingRequiredFeatures = emptySet()
            )

            assertEquals(ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE, result.route)
            assertEquals(listOf("arm64-v8a", "x86"), result.audit.openXrNativeEvidenceAbis)
        } finally {
            apk.delete()
        }
    }

}
