package dev.offlinescan.camera

import dev.offlinescan.core.Detection
import dev.offlinescan.core.Point
import dev.offlinescan.core.Quad
import org.junit.Assert.*
import org.junit.Test

class FocusEvidenceTest {
    private val frame = Detection(Quad.FULL, .90, .65, 200.0, List(64) { .5 }, 7)

    private fun page(x: Double = 0.0) = frame.copy(corners = Quad(
        Point(.1 + x, .1), Point(.9 + x, .1), Point(.9 + x, .9), Point(.1 + x, .9)
    ))

    @Test fun sharpPrintThatSettlesAtASmallOffsetCanFinishFocusBeforeTimeout() {
        val settling = FocusSettlement()
        val deadlines = mutableListOf<Long>()
        val evidence = FocusEvidence(page(), 0) {
            settling.sharpFramesReady(540)?.let(deadlines::add)
        }
        evidence.observe(page(.012), 180)
        evidence.observe(page(.013), 360)
        assertTrue(deadlines.isEmpty())
        evidence.observe(page(.011), 540)
        assertEquals(listOf(620L), deadlines)
        assertEquals(ShutterDecision.CAPTURE, automaticShutterDecision(page(), page(.011), 540, 620, true))
        evidence.observe(page(.012), 720)
        assertEquals(1, deadlines.size)
    }

    @Test fun theSameWobbleThatQualifiedThePageCanReturnToTheFocusPoint() {
        val gate = AutoCaptureGate()
        for (i in 0..3) {
            assertEquals(i == 3, gate.observe(page(if (i % 2 == 0) -.006 else .006), i * 180L))
        }
        assertTrue(gate.captureStarted())
        val evidence = FocusEvidence(page(.006), 540)
        evidence.observe(page(-.006), 720)
        evidence.observe(page(.006), 900)
        evidence.observe(page(-.006), 1080)
        assertFalse(evidence.ready(1080))
        evidence.observe(page(.006), 1260)
        assertTrue(evidence.ready(1260))
        gate.captureFinished(true)
        for (i in 8..20) assertFalse(gate.observe(page(), i * 180L))
    }

    @Test fun isolatedBadFramesDiscardEarlierMovementEvidence() {
        val offset = page(.012)
        val badCorner = offset.corners!!.copy(topLeft = Point(.14, .1))
        for (bad in listOf(offset.copy(corners = null), offset.copy(corners = badCorner),
            offset.copy(sharpness = 185.0), offset.copy(brightness = .73), offset.copy(confidence = .79),
            offset.copy(documentDetailTiles = 3), offset.copy(sceneSignature = List(64) { .7 }))) {
            val evidence = FocusEvidence(page(), 0)
            evidence.observe(offset, 180)
            evidence.observe(bad, 360)
            evidence.observe(offset, 540)
            evidence.observe(offset, 720)
            assertFalse(evidence.ready(720))
            evidence.observe(offset, 900)
            assertTrue(evidence.ready(900))
        }
    }

    @Test fun continuingMotionOrUnreliableTimingCannotConfirmAnOffset() {
        for (positions in listOf(listOf(.009, .012, .015), listOf(.009, .015, .009),
            listOf(.012, -.012, .012), listOf(.017, .017, .017))) {
            val evidence = FocusEvidence(page(), 0)
            positions.forEachIndexed { index, x -> evidence.observe(page(x), 180L * (index + 1)) }
            assertFalse(evidence.ready(540))
        }
        for (times in listOf(listOf(0L, 180, 360), listOf(180L, 180, 360),
            listOf(180L, 431, 611), listOf(180L, 340, 499), listOf(360L, 180, 360))) {
            val evidence = FocusEvidence(page(), 0)
            for (t in times) evidence.observe(page(.012), t)
            assertFalse(evidence.ready(times.last()))
        }
        val delayed = FocusEvidence(page(), 0)
        delayed.observe(page(.012), 180)
        delayed.observe(page(.012), 360)
        delayed.observe(page(.012), 540, 791)
        assertFalse(delayed.ready(791))
    }

    @Test fun aReusedSignatureBufferCannotMakeANewPageLookInFocus() {
        val pixels = MutableList(64) { .5 }
        val first = page().copy(sceneSignature = pixels)
        val evidence = FocusEvidence(first, 0)
        pixels.fill(.8)
        evidence.observe(first, 180)
        evidence.observe(first, 360)
        assertFalse(evidence.ready(360))
    }

    @Test fun movementRecoveryNeedsReliableSceneValuesAndRetainedSharpness() {
        val offset = page(.012)
        val invalid = offset.sceneSignature.toMutableList().apply { this[0] = 1.2 }
        val peak = offset.copy(sharpness = 260.0)
        for (middle in listOf(offset.copy(sceneSignature = invalid), peak)) {
            val evidence = FocusEvidence(page(), 0)
            evidence.observe(offset, 180)
            evidence.observe(middle, 360)
            evidence.observe(offset, 540)
            assertFalse(evidence.ready(540))
        }
    }

    @Test fun successfulFocusJustBeforeTheSecondSharpFrameDoesNotDelayCapture() {
        val settling = FocusSettlement()
        val deadlines = mutableListOf<Long>()
        val evidence = FocusEvidence(frame, requestedAt = 0) {
            settling.sharpFramesReady(360)?.let(deadlines::add)
        }
        evidence.observe(frame, 180)
        settling.providerFinished(350, true)?.let(deadlines::add)
        evidence.observe(frame, 360)
        assertEquals(listOf(600L, 440L), deadlines)
        assertEquals(true, settling.succeeded)
    }

    @Test fun sharpFramesCannotExtendTheWaitOrOverrideFailureOrTimeout() {
        for (success in listOf(true, false, null)) {
            val settling = FocusSettlement()
            assertEquals(450L, settling.providerFinished(200, success))
            if (success != true) assertNull(settling.sharpFramesReady(250))
            assertNull(settling.sharpFramesReady(370))
            assertNull(settling.sharpFramesReady(400))
            assertNull(settling.providerFinished(500, true))
            assertEquals(success, settling.succeeded)
        }
    }

    @Test fun aLateProviderCannotScheduleAnotherShotAfterSharpFrames() {
        val settling = FocusSettlement()
        assertEquals(440L, settling.sharpFramesReady(360))
        assertNull(settling.providerFinished(365, true))
        assertNull(settling.providerFinished(1500, null))
        assertNull(settling.sharpFramesReady(540))
        assertNull(settling.succeeded)
    }

    @Test fun autofocusAndProcessingDelaysShareTheSameFreshnessLimit() {
        val frameTime = 1000L
        val deliveryTime = frameTime + 480
        assertTrue(freshForCapture(frameTime, deliveryTime))
        assertTrue(freshForCapture(frameTime, deliveryTime + 120))
        assertFalse(freshForCapture(frameTime, deliveryTime + 121))
        assertFalse(freshForCapture(frameTime, frameTime - 1))
    }

    @Test fun slowProcessingCanUseOneNewFrameWithoutRestartingFocus() {
        // 400 ms to analyze, followed by 250 ms for focus. The next result arrives at 800 ms.
        assertEquals(ShutterDecision.WAIT_FOR_FRAME, automaticShutterDecision(frame, frame, 0, 650, true))
        assertEquals(ShutterDecision.CAPTURE, automaticShutterDecision(frame, frame, 400, 800, false))
        assertEquals(ShutterDecision.REJECT, automaticShutterDecision(frame, frame, 400, 1001, false))
        assertEquals(ShutterDecision.CAPTURE, automaticShutterDecision(frame, frame, 400, 1000, true))
    }

    @Test fun lostOrMovedPageAndBackwardsClockNeverAuthorizeTheShutter() {
        val moved = frame.copy(corners = Quad(Point(.1,.1), Point(.9,.1), Point(.9,.9), Point(.1,.9)))
        val invalid = frame.copy(corners = Quad.FULL.copy(topLeft = Point(Double.NaN, 0.0)))
        for (refresh in listOf(true, false)) {
            for (bad in listOf(null, moved, invalid, frame.copy(corners = null))) {
                assertEquals(ShutterDecision.REJECT, automaticShutterDecision(frame, bad, 0, 650, refresh))
                assertEquals(ShutterDecision.REJECT, automaticShutterDecision(frame, bad, 400, 800, refresh))
            }
            assertEquals(ShutterDecision.REJECT, automaticShutterDecision(frame, frame, 400, 390, refresh))
        }
    }

    @Test fun mismatchedOrEmptySignaturesProveNeitherMatchNorReplacement() {
        for (signature in listOf(emptyList(), listOf(0.1), List(64) { Double.NaN })) {
            val distance = frame.sceneSignature.sceneDistance(signature)
            assertFalse(distance < 0.12)
            assertFalse(distance >= 0.12)
        }
        assertFalse(emptyList<Double>().sceneDistance(emptyList()) < 0.12)
    }

    @Test fun needsMultipleRecentSharpFrames() {
        val evidence = FocusEvidence(frame, requestedAt = 0)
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
            val evidence = FocusEvidence(frame, requestedAt = 0)
            evidence.observe(frame, 100)
            evidence.observe(frame, 300)
            evidence.observe(bad, 480)
            assertFalse(evidence.ready(500))
        }
    }

    @Test fun sharpFramesCanFinishFocusEarlyOrAfterABriefShakeWithoutWaitingForTimeout() {
        for (shake in listOf(false, true)) {
            var signals = 0
            val evidence = FocusEvidence(frame, requestedAt = 0) { signals++ }
            val soft = frame.copy(sharpness = 80.0)
            if (shake) {
                evidence.observe(frame, 180)
                evidence.observe(soft, 360)
                evidence.observe(soft, 540)
            }
            val first = if (shake) 720L else 180L
            evidence.observe(frame, first)
            assertEquals(0, signals)
            evidence.observe(frame, first + 180)
            assertEquals(1, signals)
            evidence.observe(frame, first + 360)
            assertEquals(1, signals)
        }
    }

    @Test fun processingDelayCannotTurnAnOldFrameIntoFreshFocusEvidence() {
        var signals = 0
        val evidence = FocusEvidence(frame, requestedAt = 100) { signals++ }
        evidence.observe(frame, frameTime = 90, now = 130)
        evidence.observe(frame, frameTime = 270, now = 300)
        assertEquals(0, signals)
        evidence.observe(frame, frameTime = 450, now = 710)
        evidence.observe(frame, frameTime = 720, now = 730)
        assertEquals(0, signals)
        evidence.observe(frame, frameTime = 900, now = 930)
        assertEquals(1, signals)
    }
}
