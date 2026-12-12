package com.noyclic.questphonexr.sandbox

import com.noyclic.questphonexr.input.PhysicalControllerSnapshot
import com.noyclic.questphonexr.tracking.HandSide
import org.junit.Assert.*
import org.junit.Test

class SandboxDockGameTest {
    @Test fun fiveDeliveriesAdvanceOnlyAfterIntentionalRelease() {
        val scene = SandboxSimulation()
        scene.startDockGame()
        assertEquals(2, scene.snapshot().objects.size)
        val oldTargets = mutableSetOf<SandboxVector3>()
        repeat(5) { score ->
            val target = scene.snapshot().objects.single { it.type == SandboxObjectType.TARGET }
            oldTargets += target.position
            scene.update(listOf(right(grip = true)), 0.02f)
            assertEquals(1, scene.snapshot().grabbedObjectCount)
            scene.update(listOf(right(grip = true, target.position)), 0.02f)
            assertEquals(score, scene.snapshot().score)
            // Even if the analog stick recenters while the trigger releases,
            // score at the orb's last genuinely held position, not the new cursor.
            scene.update(listOf(right(grip = false)), 0.02f)
            assertEquals(score + 1, scene.snapshot().score)
        }
        assertTrue(oldTargets.size >= 3)
        val finished = requireNotNull(scene.snapshot().dockGame)
        assertTrue(finished.completed)
        assertEquals(0, finished.misses)
        assertTrue(scene.snapshot().objects.isEmpty())
        scene.update(listOf(right(grip = true)), 0.02f)
        assertEquals(5, scene.snapshot().score)
        scene.reset()
        assertNull(scene.snapshot().dockGame)
        assertEquals(4, scene.snapshot().objects.size)
    }

    @Test fun missRespawnsOnSameDockWithoutDrifting() {
        val scene = SandboxSimulation()
        scene.startDockGame()
        val before = scene.snapshot()
        scene.update(listOf(right(grip = true)), 0.02f)
        scene.update(listOf(right(grip = false)), 0.02f)
        repeat(250) { scene.update(emptyList(), 0.02f) }
        val after = scene.snapshot()
        assertEquals(0, after.score)
        assertEquals(1, requireNotNull(after.dockGame).misses)
        assertEquals(before.objects.map { it.position }, after.objects.map { it.position })
    }

    @Test fun controllerDisconnectAndBrowserDoNotCountAsRelease() {
        val scene = SandboxSimulation()
        scene.startDockGame()
        val dock = scene.snapshot().objects.single { it.type == SandboxObjectType.TARGET }.position
        fun holdAtDock() {
            scene.update(listOf(right(grip = true)), 0.02f)
            scene.update(listOf(right(grip = true, dock)), 0.02f)
            assertEquals(1, scene.snapshot().grabbedObjectCount)
        }
        holdAtDock()
        scene.update(emptyList(), 0.02f)
        assertEquals(0, scene.snapshot().score)
        assertEquals(0, requireNotNull(scene.snapshot().dockGame).misses)
        holdAtDock()
        scene.setBrowserInteractionMode(true)
        scene.update(listOf(right(grip = false)), 0.02f)
        assertEquals(0, scene.snapshot().score)
        assertEquals(0, requireNotNull(scene.snapshot().dockGame).misses)
        assertEquals(0, scene.snapshot().grabbedObjectCount)
        assertEquals(0f, scene.snapshot().playerPosition.x, 0.01f)
    }

    @Test fun restartDoesNotCarryScoreOrSpawnFreePlayObjects() {
        val scene = SandboxSimulation()
        scene.startDockGame()
        scene.update(listOf(right(grip = true)), 0.02f)
        scene.update(listOf(right(grip = false)), 0.02f)
        scene.spawnCube()
        assertEquals(2, scene.snapshot().objects.size)
        scene.startDockGame()
        assertEquals(0, requireNotNull(scene.snapshot().dockGame).misses)
        assertEquals(0, scene.snapshot().score)
        assertEquals(2, scene.snapshot().objects.size)
    }

    @Test fun bestUsesOnlyCompleteRunsAndSurvivesRestartOrFreePlay() {
        val scene = SandboxSimulation()
        scene.startDockGame()
        deliverAtCurrentDock(scene)
        assertNull(scene.snapshot().dockGame!!.sessionBestMisses)

        // The abandoned zero-miss run isn't a record.
        scene.startDockGame()
        repeat(2) { missAtFirstDock(scene) }
        repeat(5) { deliverAtCurrentDock(scene) }
        assertEquals(2, scene.snapshot().dockGame!!.sessionBestMisses)

        scene.startDockGame()
        assertEquals(0, scene.snapshot().dockGame!!.delivered)
        assertEquals(0, scene.snapshot().dockGame!!.misses)
        assertEquals(2, scene.snapshot().dockGame!!.sessionBestMisses)
        repeat(3) { missAtFirstDock(scene) }
        repeat(5) { deliverAtCurrentDock(scene) }
        assertEquals(3, scene.snapshot().dockGame!!.misses)
        assertEquals(2, scene.snapshot().dockGame!!.sessionBestMisses)

        scene.reset()
        scene.startDockGame()
        assertEquals(2, scene.snapshot().dockGame!!.sessionBestMisses)
        repeat(5) { deliverAtCurrentDock(scene) }
        val finished = scene.snapshot().dockGame!!
        assertEquals(0, finished.sessionBestMisses)
        assertEquals(5, finished.delivered)
        assertNull(SandboxSimulation().apply { startDockGame() }.snapshot().dockGame!!.sessionBestMisses)
    }

    @Test fun pauseAndRestartCannotCreditOrCarryAnAlignedHeldOrb() {
        val scene = SandboxSimulation()
        scene.startDockGame()
        fun holdAligned() {
            val dock = scene.snapshot().objects.single { it.type == SandboxObjectType.TARGET }.position
            scene.update(listOf(right(grip = true)), 0.02f)
            scene.update(listOf(right(grip = true, dock)), 0.02f)
            assertTrue(scene.snapshot().dockGame!!.aligned)
        }
        holdAligned()
        scene.cancelDockGrab()
        scene.update(listOf(right(grip = false)), 0.02f)
        assertEquals(0, scene.snapshot().score)
        assertEquals(0, scene.snapshot().dockGame!!.misses)
        assertNull(scene.snapshot().dockGame!!.sessionBestMisses)
        holdAligned()
        scene.startDockGame()
        scene.update(emptyList(), 0.02f) // stale/unavailable input does not prove a release
        scene.startDockGame()
        scene.update(listOf(right(grip = true)), 0.02f)
        assertEquals(0, scene.snapshot().grabbedObjectCount)
        scene.update(listOf(right(grip = false)), 0.02f)
        assertEquals(0, scene.snapshot().score)
        assertEquals(0, scene.snapshot().dockGame!!.misses)
        deliverAtCurrentDock(scene)
        assertEquals(1, scene.snapshot().score)
    }

    @Test fun pauseCancelsAlignedGrabAndKeepsProgressUntilExplicitResume() {
        val scene = SandboxSimulation()
        scene.startDockGame()
        missAtFirstDock(scene)
        deliverAtCurrentDock(scene)
        val dock = scene.snapshot().objects.single { it.type == SandboxObjectType.TARGET }.position
        scene.update(listOf(right(grip = true)), 0.02f)
        scene.update(listOf(right(grip = true, dock)), 0.02f)
        assertTrue(scene.snapshot().dockGame!!.aligned)

        scene.setDockGamePaused(true)
        assertTrue(scene.snapshot().dockGame!!.paused)
        assertEquals(0, scene.snapshot().grabbedObjectCount)
        assertFalse(scene.snapshot().dockGame!!.aligned)
        scene.update(listOf(right(grip = true)), 0.02f)
        assertEquals(0, scene.snapshot().grabbedObjectCount)
        assertEquals(1, scene.snapshot().dockGame!!.delivered)
        assertEquals(1, scene.snapshot().dockGame!!.misses)

        scene.setDockGamePaused(false)
        assertFalse(scene.snapshot().dockGame!!.paused)
        scene.update(listOf(right(grip = true)), 0.02f)
        assertEquals(0, scene.snapshot().grabbedObjectCount)
        scene.update(listOf(right(grip = false)), 0.02f)
        deliverAtCurrentDock(scene)
        assertEquals(2, scene.snapshot().dockGame!!.delivered)
        assertEquals(1, scene.snapshot().dockGame!!.misses)
    }

    @Test fun inactiveOrFinishedGamesCannotEnterPause() {
        val scene = SandboxSimulation()
        scene.setDockGamePaused(true)
        assertNull(scene.snapshot().dockGame)
        scene.startDockGame()
        scene.setDockGamePaused(true)
        scene.startDockGame()
        assertFalse(scene.snapshot().dockGame!!.paused)
        repeat(5) { deliverAtCurrentDock(scene) }
        scene.setDockGamePaused(true)
        assertFalse(scene.snapshot().dockGame!!.paused)
        assertTrue(scene.snapshot().dockGame!!.completed)
        scene.reset()
        assertNull(scene.snapshot().dockGame)
    }

    private fun missAtFirstDock(scene: SandboxSimulation) {
        scene.update(listOf(right(grip = true)), 0.02f)
        scene.update(listOf(right(grip = false)), 0.02f)
    }

    private fun deliverAtCurrentDock(scene: SandboxSimulation) {
        val dock = scene.snapshot().objects.single { it.type == SandboxObjectType.TARGET }.position
        scene.update(listOf(right(grip = true)), 0.02f)
        scene.update(listOf(right(grip = true, dock)), 0.02f)
        scene.update(listOf(right(grip = false)), 0.02f)
    }

    private fun right(grip: Boolean, target: SandboxVector3? = null) =
        PhysicalControllerSnapshot(
            deviceId = 2,
            deviceName = "Right",
            hand = HandSide.RIGHT,
            stickX = (target?.x ?: 0f) / 3f,
            stickY = -(target?.y ?: 0f) / 2.15f,
            rightStickX = 0f,
            rightStickY = 0f,
            leftTrigger = 0f,
            rightTrigger = if (grip) 1f else 0f,
            pressedKeyCodes = emptySet(),
            updatedAtMs = 0L
        )
}
