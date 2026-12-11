package com.noyclic.questphonexr.catalog

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstalledApkIdentityTest {
    @Test
    fun matchingBaseIsDetectedEvenForAnOldImportWithoutAStoredHash() {
        withApks("same", "same") { imported, installed ->
            val identity = InstalledApkIdentity.compare(imported, "", installed)
            assertEquals(InstalledApkIdentityStatus.BASE_MATCH, identity.status)
            assertEquals(identity.importedSha256, identity.installedBaseSha256)
        }
    }

    @Test
    fun differentFilesWithTheSameVersionAreNotTheImportedBuild() {
        withApks("imported", "installed") { imported, installed ->
            val hash = ApkArchiveFingerprint.sha256(imported)
            val identity = InstalledApkIdentity.compare(imported, hash, installed)
            assertEquals(InstalledApkIdentityStatus.DIFFERENT_BASE, identity.status)
            assertEquals(hash, identity.importedSha256)
            assertNotEquals(hash, identity.installedBaseSha256)
            assertTrue(buildString { identity.appendReport(this) }.contains("installed_apk_identity=DIFFERENT_BASE"))
        }
    }

    @Test
    fun matchingBaseDoesNotVerifyTheInstalledSplits() {
        withApks("same", "same") { imported, installed ->
            val identity = InstalledApkIdentity.compare(
                imported, "", installed.copy(splitPaths = listOf("split_config.arm64_v8a.apk"))
            )
            assertEquals(InstalledApkIdentityStatus.BASE_MATCH_WITH_SPLITS, identity.status)
            assertEquals(1, identity.splitCount)
        }
    }

    @Test
    fun missingInstalledArchiveLeavesTheDigestUnavailable() {
        withApks("same", "same") { imported, installed ->
            val identity = InstalledApkIdentity.compare(
                imported, "", installed.copy(basePath = installed.basePath + ".missing")
            )
            assertEquals(InstalledApkIdentityStatus.DIGEST_UNAVAILABLE, identity.status)
        }
    }

    @Test
    fun replacingThePackageDuringTheReadInvalidatesTheComparison() {
        withApks("same", "same") { imported, installed ->
            val identity = InstalledApkIdentity.compare(imported, "", installed)
            assertEquals(identity, identity.afterInstallationCheck(installed, installed))
            assertEquals(
                InstalledApkIdentityStatus.INSTALLATION_CHANGED,
                identity.afterInstallationCheck(installed, installed.copy(lastUpdateTime = 3)).status
            )
            assertEquals(
                InstalledApkIdentityStatus.INSTALLATION_CHANGED,
                identity.afterInstallationCheck(installed, null).status
            )
        }
    }

    private fun withApks(
        importedContents: String,
        installedContents: String,
        block: (File, InstalledApkFiles) -> Unit
    ) {
        val directory = Files.createTempDirectory("endxr-installed-apk").toFile()
        try {
            val imported = directory.resolve("imported.apk").apply { writeText(importedContents) }
            val installed = directory.resolve("base.apk").apply { writeText(installedContents) }
            block(imported, InstalledApkFiles(1, 2, installed.absolutePath, emptyList()))
        } finally {
            directory.deleteRecursively()
        }
    }
}
