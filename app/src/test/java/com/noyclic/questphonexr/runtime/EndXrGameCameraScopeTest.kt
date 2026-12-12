package com.noyclic.questphonexr.runtime

import org.junit.Assert.*
import org.junit.Test

class EndXrGameCameraScopeTest {
    @Test
    fun previouslyEnabledBackgroundCameraIsNotOwnedByTheGame() {
        val scope = EndXrGameCameraScope()
        assertNull(scope.beginIfNeeded("game-a", serviceAlreadyActive = true))
        scope.gameDispatched()
        assertNull(scope.takeAfterReturn())
    }

    @Test
    fun unlaunchedGameReleasesItsCameraOnCancelButDispatchedGameKeepsItUntilReturn() {
        val scope = EndXrGameCameraScope()
        assertEquals("first", scope.beginIfNeeded("first", serviceAlreadyActive = false))
        assertNull(scope.takeAfterReturn())
        assertEquals("first", scope.takeOnCancel())
        assertEquals("second", scope.beginIfNeeded("second", serviceAlreadyActive = false))
        scope.gameDispatched()
        assertNull(scope.takeOnCancel())
        assertEquals("second", scope.takeAfterReturn())
        assertNull(scope.takeAfterReturn())
    }

    @Test
    fun aRecreatedLauncherStillReleasesTheGameCameraOnlyOnce() {
        val scope = EndXrGameCameraScope("restored", true)
        assertEquals("restored", scope.takeAfterReturn())
        assertNull(scope.takeAny())
    }

    @Test
    fun revokedCameraPermissionAndClosedServiceRejectUnsolicitedUpdates() {
        assertFalse(EndXrCameraCommandPolicy.acceptLiveUpdate(false, false, true))
        assertFalse(EndXrCameraCommandPolicy.acceptLiveUpdate(true, true, false))
        assertFalse(EndXrCameraCommandPolicy.acceptLiveUpdate(true, false, true))
        assertTrue(EndXrCameraCommandPolicy.acceptLiveUpdate(true, true, true))
        assertTrue(EndXrCameraCommandPolicy.shouldStopForRevocation(true, false))
        assertFalse(EndXrCameraCommandPolicy.shouldStopForRevocation(true, true))
    }
}
