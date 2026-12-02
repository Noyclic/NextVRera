package com.noyclic.questphonexr.gvr

enum class EndGvrClassification {
    NO_GEAR_VR_EVIDENCE,
    LEGACY_OCULUS_MOBILE_SDK,
    GEAR_VR_MARKED
}

data class EndGvrAssessment(
    val classification: EndGvrClassification,
    val gearVrMarkers: List<String>,
    val legacyOculusMarkers: List<String>
) {
    val isGearVrMarked: Boolean
        get() = classification == EndGvrClassification.GEAR_VR_MARKED

    val hasLegacyOculusEvidence: Boolean
        get() = classification != EndGvrClassification.NO_GEAR_VR_EVIDENCE
}

/**
 * Static first-pass classifier. It does not install, load or execute APK code.
 * Explicit Samsung Gear VR evidence is kept separate from generic Oculus Mobile
 * SDK evidence so Quest apps are not automatically labelled as Gear VR titles.
 */
object EndGvrCompatibility {
    private val gearVrMetadataMarkers = listOf(
        "com.samsung.android.vr.application",
        "com.samsung.android.hmt.vr",
        "gearvr",
        "gear_vr",
        "gear-vr"
    )

    fun inspect(
        packageName: String,
        metadataKeys: Collection<String>,
        metadataValues: Collection<String> = emptyList(),
        requiredFeatures: Collection<String>,
        archiveEntries: Collection<String>,
        requestedPermissions: Collection<String> = emptyList(),
        activityNames: Collection<String> = emptyList(),
        serviceNames: Collection<String> = emptyList(),
        providerNames: Collection<String> = emptyList(),
        nativeStringReferences: Collection<String> = emptyList()
    ): EndGvrAssessment {
        val normalizedPackage = packageName.lowercase()
        val normalizedMetadata = metadataKeys.map { it.lowercase() }
        val normalizedMetadataValues = metadataValues.map { it.lowercase() }
        val normalizedFeatures = requiredFeatures.map { it.lowercase() }
        val normalizedEntries = archiveEntries.map { it.lowercase() }
        val normalizedPermissions = requestedPermissions.map { it.lowercase() }
        val normalizedComponents = (activityNames + serviceNames + providerNames)
            .map { it.lowercase() }

        val gearMarkers = linkedSetOf<String>()
        if (
            normalizedPackage.startsWith("com.samsung.android.hmt.vr") ||
            normalizedPackage.startsWith("com.samsung.android.vr")
        ) {
            gearMarkers += "Samsung Gear VR package namespace"
        }

        normalizedMetadata
            .filter { key -> gearVrMetadataMarkers.any { marker -> key.contains(marker) } }
            .forEach { gearMarkers += "Gear VR manifest metadata key: $it" }

        normalizedMetadataValues
            .filter(::containsGearVrMarker)
            .forEach { gearMarkers += "Gear VR manifest metadata value: $it" }

        normalizedPermissions
            .filter(::containsGearVrMarker)
            .forEach { gearMarkers += "Gear VR manifest permission: $it" }

        normalizedComponents
            .filter(::containsGearVrMarker)
            .forEach { gearMarkers += "Gear VR manifest component: $it" }

        normalizedFeatures
            .filter { feature ->
                feature.contains("gearvr") || feature.contains("gear_vr") ||
                    feature.contains("samsung.android.vr")
            }
            .forEach { gearMarkers += "Gear VR required feature: $it" }

        normalizedEntries
            .filter { entry ->
                entry.contains("gearvr") || entry.contains("gear_vr") ||
                    entry.contains("gear-vr")
            }
            .forEach { gearMarkers += "Gear VR archive path: $it" }

        val legacyOculusMarkers = linkedSetOf<String>()
        normalizedEntries.forEach { entry ->
            when (entry.substringAfterLast('/')) {
                "libvrapi.so" ->
                    legacyOculusMarkers += "Legacy Oculus Mobile SDK library: libvrapi.so"
                "libovrplugin.so" ->
                    legacyOculusMarkers += "Legacy Oculus Unity XR plugin library: libOVRPlugin.so"
                "libvrintegrationloader.so" ->
                    legacyOculusMarkers += "Legacy Oculus Mobile integration library: libvrintegrationloader.so"
                "ovrplugin.aar", "ovrplugin.dll" ->
                    legacyOculusMarkers += "Legacy Oculus Unity XR plugin artifact: ${entry.substringAfterLast('/')}"
            }
        }
        nativeStringReferences
            .map { it.trim() }
            .filter { marker ->
                marker.equals("OVRPlugin", ignoreCase = true) ||
                    marker.equals("OVRManager", ignoreCase = true) ||
                    marker.equals("OVRCameraRig", ignoreCase = true) ||
                    marker.endsWith("libvrapi.so", ignoreCase = true) ||
                    marker.endsWith("libvrintegrationloader.so", ignoreCase = true) ||
                    marker.startsWith("ovrp_", ignoreCase = true)
            }
            .forEach { marker ->
                when {
                    marker.endsWith("libvrapi.so", ignoreCase = true) ->
                        legacyOculusMarkers += "Legacy Oculus Mobile SDK dependency: libvrapi.so"
                    marker.endsWith("libvrintegrationloader.so", ignoreCase = true) ->
                        legacyOculusMarkers += "Legacy Oculus Mobile integration dependency: libvrintegrationloader.so"
                    else ->
                        legacyOculusMarkers += "Legacy Oculus Unity XR native/wrapper marker: $marker"
                }
            }

        val classification = when {
            gearMarkers.isNotEmpty() -> EndGvrClassification.GEAR_VR_MARKED
            legacyOculusMarkers.isNotEmpty() -> EndGvrClassification.LEGACY_OCULUS_MOBILE_SDK
            else -> EndGvrClassification.NO_GEAR_VR_EVIDENCE
        }

        return EndGvrAssessment(
            classification = classification,
            gearVrMarkers = gearMarkers.toList(),
            legacyOculusMarkers = legacyOculusMarkers.toList()
        )
    }

    private fun containsGearVrMarker(value: String): Boolean =
        gearVrMetadataMarkers.any(value::contains)
}
