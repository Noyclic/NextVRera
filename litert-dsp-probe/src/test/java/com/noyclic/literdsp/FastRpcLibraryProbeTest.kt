package com.noyclic.literdsp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FastRpcLibraryProbeTest {
    @Test
    fun reportsLoadableWhenSystemLoaderSucceeds() {
        val result = FastRpcLibraryProbe.inspect { name ->
            require(name == "cdsprpc")
        }

        assertTrue(result.loadable)
        assertTrue(result.detail.contains("libcdsprpc.so"))
    }

    @Test
    fun reportsLinkerNamespaceFailureWithoutCrashingTheProbe() {
        val result = FastRpcLibraryProbe.inspect {
            throw UnsatisfiedLinkError("library libcdsprpc.so not found: needed by namespace clns-7")
        }

        assertFalse(result.loadable)
        assertTrue(result.detail.contains("namespace clns-7"))
    }
}
