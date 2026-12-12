package com.noyclic.questphonexr.runtime

import org.junit.Assert.*
import org.junit.Test

class EndXrInputGrantTransitionTest {
    @Test
    fun revokeForgetsApprovalAndAttemptsBothUriScopesWhenTheFirstFails() {
        val calls = mutableListOf<String>()
        val failed = IllegalStateException("Android rejected read revoke")
        val result = revokeEndXrAccess(
            forgetApproval = { calls += "forget" },
            revokeRead = { calls += "read"; throw failed },
            revokeTelemetry = { calls += "telemetry" }
        )
        assertSame(failed, result)
        assertEquals(listOf("forget", "read", "telemetry"), calls)
    }

    @Test
    fun rollbackDoesNotKeepAnApprovalThatReconcileCouldRegrant() {
        val signer = "a".repeat(64)
        val revoked = EndXrInputClient("com.example.first", "First", signer)
        val other = EndXrInputClient("com.example.second", "Second", signer)
        val sameSignerUpdate = revoked.copy(label = "First updated")
        var saved = listOf(
            EndXrInputGrantRecord(revoked.packageName, signer, runtimeTelemetryGranted = true),
            EndXrInputGrantRecord(other.packageName, signer, runtimeTelemetryGranted = true)
        )
        assertTrue(saved.any { EndXrInputGrantCodec.matches(it, sameSignerUpdate) })
        assertFalse(saved.any { EndXrInputGrantCodec.matches(it, sameSignerUpdate.copy(
            signingCertificateSha256 = "b".repeat(64)
        )) })
        revokeEndXrAccess(
            forgetApproval = { saved = saved.filterNot { it.packageName == revoked.packageName } },
            revokeRead = {},
            revokeTelemetry = { throw IllegalStateException("telemetry scope already absent") }
        )
        assertFalse(saved.any { EndXrInputGrantCodec.matches(it, sameSignerUpdate) })
        assertTrue(saved.any { EndXrInputGrantCodec.matches(it, other) })
    }

    @Test
    fun anInFlightAuthorizationCannotRestoreRevokedCache() {
        val cache = EndXrCallerAccessCache()
        var allowed = true
        val racingRead = cache.check("game|101|input", 500L) {
            val resultReadBeforeRevoke = allowed
            cache.updatePolicy { allowed = false }
            resultReadBeforeRevoke
        }
        assertFalse(racingRead)
        assertFalse(cache.check("game|101|input", 505L) { allowed })
        cache.updatePolicy { allowed = true }
        assertTrue(cache.check("game|101|input", 510L) { allowed })
        assertFalse(cache.check("game|202|input", 511L) { false })
        assertFalse(cache.check("other|101|input", 512L) { false })
    }

    @Test
    fun cachedDenialAndApprovalExpireAndPolicyChangeIsImmediate() {
        val cache = EndXrCallerAccessCache()
        var checks = 0
        fun request(at: Long, allowed: Boolean) = cache.check("game|101|input", at) {
            checks++
            allowed
        }
        assertFalse(request(100L, false))
        assertFalse(request(1_100L, true))
        assertTrue(request(1_101L, true))
        assertTrue(request(6_101L, false))
        assertFalse(request(6_102L, false))
        assertEquals(3, checks)
        cache.updatePolicy {}
        assertTrue(request(6_103L, true))
    }
}
