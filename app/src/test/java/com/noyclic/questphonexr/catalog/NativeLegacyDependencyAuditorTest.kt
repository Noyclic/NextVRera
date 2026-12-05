package com.noyclic.questphonexr.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeLegacyDependencyAuditorTest {

    @Test
    fun resolvesVrapiImportsAgainstSameAbiBundledCompanionExports() {
        val consumer = report(
            path = "lib/arm64-v8a/libOVRPlugin.so",
            abi = "arm64-v8a",
            needed = listOf("libvrapi.so"),
            imports = listOf("vrapi_Initialize", "vrapi_EnterVrMode")
        )
        val provider = report(
            path = "lib/arm64-v8a/libvrapi.so",
            abi = "arm64-v8a",
            needed = emptyList(),
            exports = listOf("vrapi_Initialize", "vrapi_EnterVrMode")
        )

        val check = NativeLegacyDependencyAuditor.inspect(listOf(consumer, provider)).single()

        assertEquals(NativeLegacyDependencyState.RESOLVED_IN_APK, check.state)
        assertEquals(2, check.importedSymbols.size)
        assertEquals(2, check.exportedSymbols.size)
        assertTrue(check.unresolvedSymbols.isEmpty())
        assertEquals(provider.archivePath, check.providerPath)
    }

    @Test
    fun companionFromAnotherAbiDoesNotResolveConsumerDependency() {
        val consumer = report(
            path = "lib/arm64-v8a/libOVRPlugin.so",
            abi = "arm64-v8a",
            needed = listOf("libvrapi.so"),
            imports = listOf("vrapi_Initialize")
        )
        val otherAbiProvider = report(
            path = "lib/armeabi-v7a/libvrapi.so",
            abi = "armeabi-v7a",
            needed = emptyList(),
            exports = listOf("vrapi_Initialize")
        )

        val check = NativeLegacyDependencyAuditor.inspect(
            listOf(consumer, otherAbiProvider)
        ).single()

        assertEquals(NativeLegacyDependencyState.MISSING_BUNDLED_COMPANION, check.state)
        assertTrue(check.providerPath == null)
    }

    @Test
    fun companionOutsideRecognizedAbiDirectoryDoesNotResolveConsumerDependency() {
        val consumer = report(
            path = "lib/arm64-v8a/libOVRPlugin.so",
            abi = "arm64-v8a",
            needed = listOf("libvrapi.so"),
            imports = listOf("vrapi_Initialize")
        )
        val assetProvider = report(
            path = "assets/native/libvrapi.so",
            abi = "arm64-v8a",
            needed = emptyList(),
            exports = listOf("vrapi_Initialize")
        )

        val check = NativeLegacyDependencyAuditor.inspect(
            listOf(consumer, assetProvider)
        ).single()

        assertEquals(NativeLegacyDependencyState.MISSING_BUNDLED_COMPANION, check.state)
        assertTrue(check.providerPath == null)
    }

    @Test
    fun consumerOutsideRecognizedAbiDirectoryCannotClaimPackageLocalResolution() {
        val consumer = report(
            path = "assets/native/libOVRPlugin.so",
            abi = "arm64-v8a",
            needed = listOf("libvrapi.so"),
            imports = listOf("vrapi_Initialize")
        )
        val provider = report(
            path = "lib/arm64-v8a/libvrapi.so",
            abi = "arm64-v8a",
            needed = emptyList(),
            exports = listOf("vrapi_Initialize")
        )

        val check = NativeLegacyDependencyAuditor.inspect(
            listOf(consumer, provider)
        ).single()

        assertEquals(NativeLegacyDependencyState.MISSING_BUNDLED_COMPANION, check.state)
        assertTrue(check.providerPath == null)
    }

    @Test
    fun reportsUnresolvedImportsWithoutCallingItAProvenRuntimeFailure() {
        val consumer = report(
            path = "lib/arm64-v8a/libOVRPlugin.so",
            abi = "arm64-v8a",
            needed = listOf("libvrapi.so"),
            imports = listOf("vrapi_Initialize", "vrapi_SubmitFrame2")
        )
        val provider = report(
            path = "lib/arm64-v8a/libvrapi.so",
            abi = "arm64-v8a",
            needed = emptyList(),
            exports = listOf("vrapi_Initialize")
        )

        val check = NativeLegacyDependencyAuditor.inspect(listOf(consumer, provider)).single()

        assertEquals(NativeLegacyDependencyState.UNRESOLVED_IMPORTS, check.state)
        assertEquals(listOf("vrapi_SubmitFrame2"), check.unresolvedSymbols)
    }

    @Test
    fun doesNotClaimResolutionWhenCompanionDynamicTableWasNotInspected() {
        val consumer = report(
            path = "lib/arm64-v8a/libOVRPlugin.so",
            abi = "arm64-v8a",
            needed = listOf("libvrapi.so"),
            imports = listOf("vrapi_Initialize")
        )
        val provider = report(
            path = "lib/arm64-v8a/libvrapi.so",
            abi = "arm64-v8a",
            needed = emptyList(),
            exports = listOf("vrapi_Initialize"),
            symbolsInspected = false
        )

        val check = NativeLegacyDependencyAuditor.inspect(listOf(consumer, provider)).single()

        assertEquals(NativeLegacyDependencyState.EXPORT_TABLE_UNVERIFIED, check.state)
        assertTrue(check.unresolvedSymbols.isEmpty())
    }

    private fun report(
        path: String,
        abi: String,
        needed: List<String>,
        imports: List<String> = emptyList(),
        exports: List<String> = emptyList(),
        symbolsInspected: Boolean = true
    ) = NativeElfDynamicReport(
        archivePath = path,
        elfClassBits = if (abi == "arm64-v8a") 64 else 32,
        machine = if (abi == "arm64-v8a") 183 else 40,
        abi = abi,
        neededLibraries = needed,
        importedLegacySymbols = imports,
        importedOpenXrSymbols = emptyList(),
        dynamicSymbolCount = (imports.size + exports.size + 1).takeIf { symbolsInspected },
        inputTruncated = false,
        exportedLegacySymbols = exports,
        dynamicSymbolsInspected = symbolsInspected
    )
}
