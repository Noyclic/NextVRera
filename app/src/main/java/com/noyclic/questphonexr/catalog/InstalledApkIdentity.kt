package com.noyclic.questphonexr.catalog

import java.io.File

internal data class InstalledApkFiles(
    val versionCode: Long,
    val lastUpdateTime: Long,
    val basePath: String,
    val splitPaths: List<String>
)

internal enum class InstalledApkIdentityStatus {
    BASE_MATCH,
    BASE_MATCH_WITH_SPLITS,
    DIFFERENT_BASE,
    DIGEST_UNAVAILABLE,
    INSTALLATION_CHANGED
}

internal data class InstalledApkIdentity(
    val status: InstalledApkIdentityStatus,
    val importedSha256: String? = null,
    val installedBaseSha256: String? = null,
    val splitCount: Int? = null
) {
    fun afterInstallationCheck(before: InstalledApkFiles, after: InstalledApkFiles?): InstalledApkIdentity =
        if (before == after) this else InstalledApkIdentity(InstalledApkIdentityStatus.INSTALLATION_CHANGED)

    fun appendReport(out: StringBuilder) {
        out.appendLine("installed_apk_identity=" + status.name)
        out.appendLine("compared_imported_apk_sha256=" + (importedSha256 ?: "unknown"))
        out.appendLine("installed_base_apk_sha256=" + (installedBaseSha256 ?: "unknown"))
        out.appendLine("installed_split_apk_count=" + (splitCount ?: "unknown"))
    }

    companion object {
        private val SHA256 = Regex("[0-9a-fA-F]{64}")

        /** Compare only the imported archive and Android's installed base APK. */
        fun compare(importedApk: File, importedSha256: String, installed: InstalledApkFiles): InstalledApkIdentity {
            val importedHash = importedSha256.takeIf(SHA256::matches)?.lowercase()
                ?: readSha256(importedApk)
            val installedHash = readSha256(File(installed.basePath))
            val status = when {
                importedHash == null || installedHash == null -> InstalledApkIdentityStatus.DIGEST_UNAVAILABLE
                importedHash != installedHash -> InstalledApkIdentityStatus.DIFFERENT_BASE
                installed.splitPaths.isNotEmpty() -> InstalledApkIdentityStatus.BASE_MATCH_WITH_SPLITS
                else -> InstalledApkIdentityStatus.BASE_MATCH
            }
            return InstalledApkIdentity(status, importedHash, installedHash, installed.splitPaths.size)
        }

        private fun readSha256(file: File): String? = runCatching { ApkArchiveFingerprint.sha256(file) }.getOrNull()
    }
}
