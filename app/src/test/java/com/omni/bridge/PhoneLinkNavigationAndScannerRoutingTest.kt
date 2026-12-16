package com.omni.bridge

import com.omni.bridge.remote.TouchpadInertiaEngine
import com.omni.bridge.ui.shell.AppNavEntry
import com.omni.bridge.ui.shell.AppNavigationBackStack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PhoneLinkNavigationAndScannerRoutingTest {

    @Test
    fun `AppNavigationBackStack manages Phone Link sections detail breadcrumbs and pop`() {
        val backStack = AppNavigationBackStack(
            initialEntry = AppNavEntry(sectionId = "MESSAGES", label = "Messages")
        )
        assertFalse(backStack.canGoBack)
        assertEquals("Messages", backStack.breadcrumbText())
        assertNull(backStack.pop())

        // Push SMS thread detail inside Messages
        backStack.pushDetail(sectionId = "MESSAGES", label = "Alex", detailKey = "thread:+15551234567")
        assertTrue(backStack.canGoBack)
        assertEquals("Messages › Alex", backStack.breadcrumbText())

        // Duplicate detail push is ignored
        backStack.pushDetail(sectionId = "MESSAGES", label = "Alex", detailKey = "thread:+15551234567")
        assertEquals(2, backStack.entries.value.size)

        // Switching to Files collapses Messages detail and records Files as current section
        backStack.switchSection(sectionId = "FILES", label = "Files")
        assertTrue(backStack.canGoBack)
        assertEquals("FILES", backStack.current.sectionId)
        assertEquals("Messages › Files", backStack.breadcrumbText())

        // Push folder + live file viewer inside Files
        backStack.pushDetail(sectionId = "FILES", label = "Documents", detailKey = "/sdcard/Documents")
        backStack.pushDetail(sectionId = "FILES", label = "Spec.pdf", detailKey = "/sdcard/Documents/Spec.pdf")
        assertEquals("Files › Documents › Spec.pdf", backStack.breadcrumbText())

        // Pop live viewer -> returns to Documents
        val poppedViewer = backStack.pop()
        assertNotNull(poppedViewer)
        assertEquals("Spec.pdf", poppedViewer!!.label)
        assertEquals("Documents", backStack.current.label)

        // Pop Documents -> returns to Files root
        val poppedFolder = backStack.pop()
        assertEquals("Documents", poppedFolder!!.label)
        assertEquals("FILES", backStack.current.sectionId)
        assertNull(backStack.current.detailKey)

        // Pop Files -> returns to Messages root
        val poppedSection = backStack.pop()
        assertEquals("FILES", poppedSection!!.sectionId)
        assertEquals("MESSAGES", backStack.current.sectionId)
        assertFalse(backStack.canGoBack)
        assertNull(backStack.pop())

        // clearTo resets stack to single root entry
        backStack.switchSection("STUDIO", "Studio")
        backStack.clearTo(AppNavEntry("CALLS", "Calls"))
        assertFalse(backStack.canGoBack)
        assertEquals("Calls", backStack.breadcrumbText())
    }

    @Test
    fun `TouchpadInertiaEngine decays velocity exponentially and stops cleanly below threshold`() {
        val step1 = TouchpadInertiaEngine.stepVelocity(vx = 20f, vy = -10f)
        assertTrue(step1.shouldContinue)
        assertEquals(18f, step1.nextVx, 1e-3f)
        assertEquals(-9f, step1.nextVy, 1e-3f)

        // Sub-threshold initial velocity stops immediately
        val dead = TouchpadInertiaEngine.stepVelocity(vx = 0.2f, vy = -0.3f)
        assertFalse(dead.shouldContinue)
        assertEquals(0f, dead.nextVx, 1e-5f)
        assertEquals(0f, dead.nextVy, 1e-5f)

        // Simulating frames from high speed converges to stop in bounded steps
        var vx = 30f
        var vy = -15f
        var frames = 0
        while (frames < 120) {
            val step = TouchpadInertiaEngine.stepVelocity(vx, vy)
            frames++
            if (!step.shouldContinue) {
                assertEquals(0f, step.nextVx, 1e-5f)
                assertEquals(0f, step.nextVy, 1e-5f)
                break
            }
            assertTrue(abs(step.nextVx) < abs(vx) || vx == 0f)
            assertTrue(abs(step.nextVy) < abs(vy) || vy == 0f)
            vx = step.nextVx
            vy = step.nextVy
        }
        assertTrue("Expected inertia to stop cleanly in < 60 frames, took $frames", frames in 10..60)
    }
}
