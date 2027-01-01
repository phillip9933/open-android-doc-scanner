package dev.offlinescan.camera

import dev.offlinescan.core.Detection
import dev.offlinescan.core.Point
import dev.offlinescan.core.Quad
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettledPageTest {
    private fun page(dx: Double, tone: Double = 0.5) = Detection(
        Quad(Point(0.1 + dx, 0.1), Point(0.8 + dx, 0.1), Point(0.8 + dx, 0.9), Point(0.1 + dx, 0.9)),
        0.9, 0.55, 200.0, List(64) { tone }, 6
    )

    @Test fun fourSharpFramesAtTheNewPositionCanQualifyAfterASmallShift() {
        val gate = AutoCaptureGate()
        assertFalse(gate.observe(page(0.0), 0))
        assertFalse(gate.observe(page(0.016), 180))
        assertFalse(gate.observe(page(0.015), 360))
        assertFalse(gate.observe(page(0.017), 540))
        assertTrue(gate.observe(page(0.016), 720))
        assertTrue(gate.captureStarted())
        gate.captureFinished(true)
        for (time in 900L..2700L step 180) assertFalse(gate.observe(page(0.016), time))
    }

    @Test fun settlingCanContinueJustOutsideTheFirstOutlinesMotionLimit() {
        val gate = AutoCaptureGate()
        assertFalse(gate.observe(page(0.0), 0))
        assertFalse(gate.observe(page(0.016), 180))
        assertFalse(gate.observe(page(0.016), 360))
        assertFalse(gate.observe(page(0.019), 540))
        assertTrue(gate.observe(page(0.019), 720))
    }

    @Test fun newPositionRequiresItsOwnConsistentLightSceneAndCorners() {
        val shifted = page(0.016)
        val outline = requireNotNull(shifted.corners)
        val changes = listOf(
            shifted.copy(brightness = 0.52) to shifted.copy(brightness = 0.58),
            page(0.016, 0.41) to page(0.016, 0.59),
            shifted to shifted.copy(corners = outline.copy(topLeft = Point(0.11, 0.1))),
            shifted to shifted.copy(sharpness = 139.0),
            shifted to shifted.copy(corners = null)
        )
        for ((first, changed) in changes) {
            val gate = AutoCaptureGate()
            assertFalse(gate.observe(page(0.0), 0))
            assertFalse(gate.observe(first, 180))
            assertFalse(gate.observe(shifted, 360))
            assertFalse(gate.observe(shifted, 540))
            assertFalse("Unexpected early request for $changed", gate.observe(changed, 720))
        }
    }

    @Test fun shiftedEvidenceCannotOutliveAPauseOrBorrowTimeAcrossAPageTurn() {
        for (pause in listOf(false, true)) {
            val gate = AutoCaptureGate()
            assertTrue(gate.captureStarted(page(0.0, 0.37).sceneSignature))
            gate.captureFinished(true)
            assertFalse(gate.observe(page(0.0), 0))
            for (time in 180L..540L step 180) assertFalse(gate.observe(page(0.016), time))
            if (pause) gate.pause()
            // Without the pause the last image resembles both the previous and the new page.
            assertFalse(gate.observe(page(0.016, if (pause) 0.5 else 0.46), 720))
        }
    }
}
