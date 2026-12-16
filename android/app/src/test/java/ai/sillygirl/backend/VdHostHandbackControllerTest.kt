package ai.sillygirl.backend

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VdHostHandbackControllerTest {

    private class Harness {
        var nowMs: Long = 10_000L
        val movedToDefault = mutableListOf<Int>()
        val vdTasksByPackage = mutableMapOf<String, Int>()
        var registeredCount = 0
        var unregisteredCount = 0

        val controller = VdHostHandbackController(
            findTaskOnVd = { _, pkg -> vdTasksByPackage[pkg] },
            moveTaskToDefaultDisplay = { taskId ->
                movedToDefault.add(taskId)
                true
            },
            registerListener = {
                registeredCount++
                true
            },
            unregisterListener = {
                unregisteredCount++
            },
            clock = { nowMs },
            runAsync = { block -> block() }
        )
    }

    @Test
    fun `hands VD task back to host when restart attempt fires on VD`() {
        val h = Harness()
        h.controller.start(vdDisplayId = 7)

        val handled = h.controller.handleActivityRestartAttempt(
            taskId = 42,
            displayId = 7,
            packageName = "com.tencent.mm",
            isHome = false,
            homeTaskVisible = true
        )

        assertTrue(handled)
        assertEquals(listOf(42), h.movedToDefault)
    }

    @Test
    fun `suppresses handback during Silly Girl own VD launch window`() {
        val h = Harness()
        h.controller.start(vdDisplayId = 7)
        h.controller.noteVdLaunch("com.tencent.mm")

        val restartHandled = h.controller.handleActivityRestartAttempt(
            taskId = 42,
            displayId = 7,
            packageName = "com.tencent.mm",
            isHome = false,
            homeTaskVisible = true
        )
        val frontHandled = h.controller.handleTaskMovedToFront(
            taskId = 42,
            displayId = 7,
            packageName = "com.tencent.mm",
            isHome = false
        )

        assertFalse(restartHandled)
        assertFalse(frontHandled)
        assertTrue(h.movedToDefault.isEmpty())

        // After launch window expires, user opening it on host triggers handback
        h.nowMs += VdHostHandbackController.VD_LAUNCH_SUPPRESS_MS + 100
        assertTrue(
            h.controller.handleActivityRestartAttempt(
                taskId = 42,
                displayId = 7,
                packageName = "com.tencent.mm",
                isHome = false,
                homeTaskVisible = true
            )
        )
        assertEquals(listOf(42), h.movedToDefault)
    }

    @Test
    fun `suppresses VD task front event right after VD touch input`() {
        val h = Harness()
        h.controller.start(vdDisplayId = 7)
        h.controller.noteVdInput()

        val handled = h.controller.handleTaskMovedToFront(
            taskId = 55,
            displayId = 7,
            packageName = "com.example.shop",
            isHome = false
        )

        assertFalse(handled)
        assertTrue(h.movedToDefault.isEmpty())

        // Once input window expires, an external move-to-front on VD hands back to host
        h.nowMs += VdHostHandbackController.VD_INPUT_SUPPRESS_MS + 100
        assertTrue(
            h.controller.handleTaskMovedToFront(
                taskId = 55,
                displayId = 7,
                packageName = "com.example.shop",
                isHome = false
            )
        )
        assertEquals(listOf(55), h.movedToDefault)
    }

    @Test
    fun `hands VD task back when host screen opens same package in another task`() {
        val h = Harness()
        h.controller.start(vdDisplayId = 7)
        h.vdTasksByPackage["com.android.chrome"] = 88

        val handled = h.controller.handleTaskMovedToFront(
            taskId = 99,
            displayId = Display.DEFAULT_DISPLAY,
            packageName = "com.android.chrome",
            isHome = false
        )

        assertTrue(handled)
        assertEquals(listOf(88), h.movedToDefault)
    }

    @Test
    fun `ignores home, systemui, and Silly Girl packages`() {
        val h = Harness()
        h.controller.start(vdDisplayId = 7)

        assertFalse(h.controller.handleActivityRestartAttempt(1, 7, "com.android.launcher3", isHome = true, homeTaskVisible = true))
        assertFalse(h.controller.handleActivityRestartAttempt(2, 7, "ai.sillygirl.standard", isHome = false, homeTaskVisible = true))
        assertFalse(h.controller.handleActivityRestartAttempt(3, 7, "com.android.systemui", isHome = false, homeTaskVisible = true))
        assertTrue(h.movedToDefault.isEmpty())
    }

    @Test
    fun `cooldown prevents duplicate handback for same task`() {
        val h = Harness()
        h.controller.start(vdDisplayId = 7)

        assertTrue(h.controller.handleActivityRestartAttempt(42, 7, "com.tencent.mm", false, true))
        // Immediately followed by onTaskMovedToFront for the same task
        assertFalse(h.controller.handleTaskMovedToFront(42, 7, "com.tencent.mm", false))
        assertEquals(listOf(42), h.movedToDefault)

        // After cooldown expires, handback can fire again
        h.nowMs += VdHostHandbackController.HANDBACK_COOLDOWN_MS + 10
        assertTrue(h.controller.handleTaskMovedToFront(42, 7, "com.tencent.mm", false))
        assertEquals(listOf(42, 42), h.movedToDefault)
    }

    @Test
    fun `stop unregisters listener and disables handback`() {
        val h = Harness()
        h.controller.start(vdDisplayId = 7)
        assertEquals(1, h.registeredCount)

        h.controller.stop()
        assertEquals(1, h.unregisteredCount)
        assertFalse(h.controller.handleActivityRestartAttempt(42, 7, "com.tencent.mm", false, true))
        assertTrue(h.movedToDefault.isEmpty())
    }
}
