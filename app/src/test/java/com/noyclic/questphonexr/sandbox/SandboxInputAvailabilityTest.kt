package com.noyclic.questphonexr.sandbox

import org.junit.Assert.*
import org.junit.Test

class SandboxInputAvailabilityTest {
    @Test fun onlyRealSourcesMakeControlsAvailable() {
        val noInput = input().resolve()
        assertEquals(SandboxInputSource.NONE, noInput.source)
        assertEquals(SandboxInputStatus.SHOW_HANDS, noInput.status)

        assertEquals(SandboxInputSource.CAMERA_HANDS, input(hands = true).resolve().source)
        val withoutCameraPermission = input(hands = true, permission = false).resolve()
        assertEquals(SandboxInputSource.NONE, withoutCameraPermission.source)
        assertEquals(SandboxInputAction.REQUEST_PERMISSION, withoutCameraPermission.action)
        assertEquals(SandboxInputSource.GAMEPAD, input(pad = true, permission = false).resolve().source)
        assertEquals(SandboxInputSource.CAMERA_HANDS_AND_GAMEPAD,
            input(hands = true, pad = true).resolve().source)
    }

    @Test fun pendingForegroundAndPersistentCameraNeverRestartFromHud() {
        val pending = input(localStarting = true).resolve()
        assertEquals(SandboxInputStatus.CAMERA_STARTING, pending.status)
        assertEquals(SandboxInputAction.NONE, pending.action)
        val shared = input(background = true, localFailure = true).resolve()
        assertEquals(SandboxInputStatus.BACKGROUND_SHOW_HANDS, shared.status)
        assertEquals(SandboxInputAction.NONE, shared.action)
        val sharedStarting = input(background = true, backgroundStatus = "starting").resolve()
        assertEquals(SandboxInputStatus.BACKGROUND_STARTING, sharedStarting.status)
        assertEquals(SandboxInputAction.NONE, sharedStarting.action)
        val recovering = input(background = true, backgroundStatus = "recovering").resolve()
        assertEquals(SandboxInputStatus.BACKGROUND_STARTING, recovering.status)
        assertEquals(SandboxInputAction.NONE, recovering.action)
    }

    @Test fun anUnassignedGamepadOrBrokenCameraDoesNotMasqueradeAsReady() {
        assertEquals(SandboxInputStatus.ASSIGN_GAMEPAD, input(unassignedPad = true).resolve().status)
        val broken = input(localFailure = true).resolve()
        assertEquals(SandboxInputSource.NONE, broken.source)
        assertEquals(SandboxInputStatus.LOCAL_FAILURE, broken.status)
        assertEquals(SandboxInputAction.RETRY_LOCAL, broken.action)
        val unavailable = input(camera = false).resolve()
        assertEquals(SandboxInputStatus.NO_CAMERA, unavailable.status)
        assertEquals(SandboxInputAction.NONE, unavailable.action)
    }

    private fun input(
        hands: Boolean = false,
        pad: Boolean = false,
        unassignedPad: Boolean = false,
        permission: Boolean = true,
        camera: Boolean = true,
        localStarting: Boolean = false,
        localFailure: Boolean = false,
        background: Boolean = false,
        backgroundStatus: String = "running"
    ) = SandboxInputFacts(hands, pad, unassignedPad, permission, camera,
        localStarting, localFailure, background, backgroundStatus)
}
