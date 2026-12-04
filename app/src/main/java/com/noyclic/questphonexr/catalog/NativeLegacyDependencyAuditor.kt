package com.noyclic.questphonexr.catalog

/**
 * Static package-local resolution check for a native library's DT_NEEDED VrApi dependency.
 *
 * It compares only ELF objects found in the same APK archive and ABI directory.
 * A missing packaged companion is a warning, not a hard blocker, because the
 * dependency could still be provided by the target device's system namespace.
 */
enum class NativeLegacyDependencyState(val label: String) {
    RESOLVED_IN_APK("Companion and imported symbols match inside this APK"),
    MISSING_BUNDLED_COMPANION("No same-ABI libvrapi.so found inside this APK"),
    EXPORT_TABLE_UNVERIFIED("Companion found, but its dynamic export table was not readable"),
    UNRESOLVED_IMPORTS("Some imported VrApi symbols are not exported by the bundled companion")
}

data class NativeLegacyDependencyCheck(
    val abi: String,
    val consumerPath: String,
    val dependencyName: String,
    val providerPath: String?,
    val importedSymbols: List<String>,
    val exportedSymbols: List<String>,
    val unresolvedSymbols: List<String>,
    val state: NativeLegacyDependencyState
)

internal object NativeLegacyDependencyAuditor {

    fun inspect(reports: List<NativeElfDynamicReport>): List<NativeLegacyDependencyCheck> {
        val consumers = reports.filter { report ->
            report.neededLibraries.any { it.equals("libvrapi.so", ignoreCase = true) }
        }
        return consumers.map { consumer ->
            // A package-local DT_NEEDED resolution claim is valid only when both
            // objects are in the same recognized lib/<abi>/ directory. A matching
            // ELF machine alone is insufficient: assets/ or an unknown archive path
            // is not a linker-visible ABI directory.
            val consumerAbiDirectory = consumer.packagedAbiDirectory
            val sameAbiProvider = consumerAbiDirectory?.let { expectedDirectory ->
                reports.firstOrNull { candidate ->
                    candidate.abi == consumer.abi &&
                        candidate.packagedAbiDirectory == expectedDirectory &&
                        candidate.archivePath.substringAfterLast('/')
                            .equals("libvrapi.so", ignoreCase = true)
                }
            }
            val imports = consumer.importedLegacySymbols
                .filter { it.startsWith("vrapi_") }
                .distinct()
                .sorted()
            val exports = sameAbiProvider?.exportedLegacySymbols
                ?.filter { it.startsWith("vrapi_") }
                ?.distinct()
                ?.sorted()
                .orEmpty()
            val unresolved = if (sameAbiProvider?.dynamicSymbolsInspected == true) {
                imports.filterNot { it in exports }
            } else {
                emptyList()
            }
            val state = when {
                sameAbiProvider == null -> NativeLegacyDependencyState.MISSING_BUNDLED_COMPANION
                !sameAbiProvider.dynamicSymbolsInspected ->
                    NativeLegacyDependencyState.EXPORT_TABLE_UNVERIFIED
                unresolved.isNotEmpty() -> NativeLegacyDependencyState.UNRESOLVED_IMPORTS
                else -> NativeLegacyDependencyState.RESOLVED_IN_APK
            }
            NativeLegacyDependencyCheck(
                abi = consumer.abi,
                consumerPath = consumer.archivePath,
                dependencyName = "libvrapi.so",
                providerPath = sameAbiProvider?.archivePath,
                importedSymbols = imports,
                exportedSymbols = exports,
                unresolvedSymbols = unresolved,
                state = state
            )
        }
    }
}
