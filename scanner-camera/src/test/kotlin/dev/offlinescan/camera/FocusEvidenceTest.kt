package dev.offlinescan.camera

import dev.offlinescan.core.Detection
import dev.offlinescan.core.Point
import dev.offlinescan.core.Quad
import org.junit.Assert.*
import org.junit.Test

class FocusEvidenceTest {
    private val frame = Detection(Quad.FULL, .90, .65, 200.0, List(64) { .5 }, 7)

    @Test fun needsMultipleRecentSharpFrames() {
        val evidence = FocusEvidence(frame)
        evidence.observe(frame, 200)
        assertFalse(evidence.ready(400))
        evidence.observe(frame, 400)
        assertTrue(evidence.ready(650))
        assertFalse(evidence.ready(700))
        evidence.observe(frame, 900)
        assertFalse(evidence.ready(901))
    }

    @Test fun motionExposureAndDetailLossRestoreTheLongWait() {
        val moved = Quad(Point(.1,.1), Point(.9,.1), Point(.9,.9), Point(.1,.9))
        for (bad in listOf(frame.copy(corners = null), frame.copy(corners = moved),
            frame.copy(sharpness = 150.0), frame.copy(documentDetailTiles = 1),
            frame.copy(confidence = .7), frame.copy(brightness = .75),
            frame.copy(sceneSignature = List(64) { .25 }))) {
            val evidence = FocusEvidence(frame)
            evidence.observe(frame, 100)
            evidence.observe(frame, 300)
            evidence.observe(bad, 480)
            assertFalse(evidence.ready(500))
        }
    }
}
