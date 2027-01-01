package dev.offlinescan.camera

import dev.offlinescan.core.Detection
import dev.offlinescan.core.Point
import dev.offlinescan.core.Quad
import org.junit.Assert.*
import org.junit.Test

class CaptureQualityPolicyTest {
    private val preview = Detection(Quad.FULL, .9, .6, 150.0, List(64) { .5 }, 7)

    @Test fun reusedDetectorSamplesCannotMakeAnotherPageMatchTheShutterReference() {
        val buffer = MutableList(64) { .5 }
        val detection = preview.copy(sceneSignature = buffer)
        val reference = detection.snapshotScene()
        buffer.fill(.85)
        val other = detection.snapshotScene()
        assertNull(CaptureQualityPolicy.region(other, reference, automatic = true))
        buffer.fill(.5)
        assertNull(CaptureQualityPolicy.region(other, reference, automatic = true))
        assertNotNull(CaptureQualityPolicy.region(detection, reference, automatic = true))
    }

    @Test fun mismatchedAutomaticPhotoNeedsNoMeasurementAndNextPhotoCanQualify() {
        val first = preview.copy(documentDetailTiles = null)
        val moved = Quad(Point(.1,.1), Point(.9,.1), Point(.9,.9), Point(.1,.9))
        for (unusable in listOf(first.copy(corners = null), first.copy(corners = moved),
            first.copy(confidence = .59), first.copy(confidence = Double.NaN),
            first.copy(sceneSignature = List(64) { .8 }), first.copy(sceneSignature = emptyList()))) {
            assertNull(CaptureQualityPolicy.region(unusable, preview, automatic = true))
        }
        assertNull(CaptureQualityPolicy.region(first, null, automatic = true))
        val second = first.copy(confidence = .60)
        val region = requireNotNull(CaptureQualityPolicy.region(second, preview, automatic = true))
        assertEquals(second.corners, region.corners)
        assertTrue(region.referenceComparable)
    }

    @Test fun manualBlurCheckOnlyBorrowsPreviewCornersForTheSameScene() {
        val lost = preview.copy(corners = null, confidence = 0.0, documentDetailTiles = null)
        val matched = requireNotNull(CaptureQualityPolicy.region(lost, preview, automatic = false))
        assertTrue(matched.referenceComparable)
        assertEquals(preview.corners, matched.corners)
        assertNull(CaptureQualityPolicy.region(lost.copy(sceneSignature = List(64) { .8 }), preview, false))
        assertNull(CaptureQualityPolicy.region(lost.copy(sceneSignature = emptyList()), preview, false))
        assertNull(CaptureQualityPolicy.region(lost, null, false))
    }

    @Test fun manualPhotoWithItsOwnOutlineStillGetsAnAbsoluteBlurCheck() {
        val other = preview.copy(confidence = .50, sceneSignature = List(64) { .8 })
        val region = requireNotNull(CaptureQualityPolicy.region(other, preview, automatic = false))
        assertFalse(region.referenceComparable)
        assertEquals(other.corners, region.corners)
        assertTrue(CaptureQualityPolicy.shouldWarnManual(sample(30.0), preview.sharpness, 7, true,
            region.referenceComparable))
    }

    private fun sample(sharpness: Double = 140.0, brightness: Double = 0.55,
        tiles: Int = 6, sameDocument: Boolean = true) =
        CaptureQualityPolicy.Sample(sharpness, brightness, tiles, sameDocument)

    @Test fun detailedStillMustMeetAbsoluteAndRelativeSharpness() {
        assertFalse(CaptureQualityPolicy.acceptable(sample(59.0), 60.0, 6))
        assertFalse(CaptureQualityPolicy.acceptable(sample(80.0), 140.0, 6))
        assertTrue(CaptureQualityPolicy.acceptable(sample(100.0), 140.0, 6))
        assertTrue(CaptureQualityPolicy.acceptable(sample(180.0), 140.0, 6))
    }

    @Test fun vanishedTextCannotBecomeABlankPaperException() {
        for (tiles in 0..1) {
            assertFalse("Lost text must fail even if residual edges score well",
                CaptureQualityPolicy.acceptable(sample(200.0, tiles = tiles), 140.0, 6))
            assertFalse(CaptureQualityPolicy.acceptable(sample(0.0, tiles = tiles), 140.0, 6))
            assertFalse("Unknown preview texture cannot authorize blank-paper bypass",
                CaptureQualityPolicy.acceptable(sample(0.0, tiles = tiles), 140.0, null))
        }
    }

    @Test fun genuinelyBlankReferenceDoesNotRequirePrintedDetail() {
        for (referenceTiles in 0..1) for (stillTiles in 0..1) {
            assertTrue(CaptureQualityPolicy.acceptable(sample(0.0, tiles = stillTiles), 0.0, referenceTiles))
        }
        assertFalse(CaptureQualityPolicy.acceptable(sample(0.0, tiles = 0, sameDocument = false), 0.0, 0))
    }

    @Test fun invalidOrUnusableMeasurementsNeverPublishAStill() {
        val invalid = listOf(sample(Double.NaN), sample(Double.POSITIVE_INFINITY),
            sample(Double.NEGATIVE_INFINITY), sample(-1.0, tiles = 0),
            sample(brightness = Double.NaN), sample(brightness = Double.POSITIVE_INFINITY),
            sample(brightness = 0.17), sample(brightness = 0.99),
            sample(tiles = -1), sample(tiles = 10), sample(sameDocument = false))
        for (candidate in invalid) {
            assertFalse("Invalid still $candidate must fail", CaptureQualityPolicy.acceptable(candidate, 0.0, 0))
        }
    }

    @Test fun sharperDifferentDocumentCannotReplaceAnAcceptedFirstStill() {
        val candidates = listOf(sample(110.0), sample(240.0, sameDocument = false), sample(150.0))
        var best: CaptureQualityPolicy.Sample? = null
        for (candidate in candidates) {
            if (CaptureQualityPolicy.acceptable(candidate, 140.0, 6) && CaptureQualityPolicy.better(candidate, best)) {
                best = candidate
            }
        }
        assertEquals(candidates[2], best)
    }

    @Test fun twoStillSelectionPreservesSharperFirstAndRejectsBlurrySecond() {
        val first = sample(180.0)
        val slightlySofter = sample(150.0)
        val blurred = sample(30.0)
        assertTrue(CaptureQualityPolicy.acceptable(first, 140.0, 6))
        assertTrue(CaptureQualityPolicy.better(first, null))
        assertFalse(CaptureQualityPolicy.better(slightlySofter, first))
        assertFalse(CaptureQualityPolicy.acceptable(blurred, 140.0, 6))
        assertFalse(CaptureQualityPolicy.better(first, first))
        assertTrue(CaptureQualityPolicy.better(sample(200.0), first))
    }

    @Test fun manualCaptureWarnsFromMeasuredSoftnessButNeverRejectsTheImage() {
        val blurry = sample(85.0)
        assertTrue(CaptureQualityPolicy.shouldWarnManual(blurry, 140.0, 6, focusSucceeded = false))
        assertTrue("A confirmed focus does not hide clearly soft pixels",
            CaptureQualityPolicy.shouldWarnManual(sample(50.0), 0.0, 0, focusSucceeded = true))
        assertFalse("A sharp still remains acceptable when autofocus reports failure",
            CaptureQualityPolicy.shouldWarnManual(sample(120.0), 140.0, 6, focusSucceeded = false))
        assertFalse("Unsupported focus and blank pages do not produce speculative warnings",
            CaptureQualityPolicy.shouldWarnManual(sample(0.0, tiles = 0), 0.0, 0, focusSucceeded = null))
        assertFalse("Unmeasurable stills remain usable",
            CaptureQualityPolicy.shouldWarnManual(null, 140.0, 6, focusSucceeded = false))
    }

    @Test fun manualCaptureWarnsWhenTextDetailVanishesOnlyForTheSameDetailedPage() {
        val lostText = sample(sharpness = 0.0, tiles = 0)
        assertTrue(CaptureQualityPolicy.shouldWarnManual(lostText, 140.0, 6,
            focusSucceeded = false, referenceComparable = true))
        assertFalse("A different page must not be compared with the preview's text detail",
            CaptureQualityPolicy.shouldWarnManual(lostText, 140.0, 6,
                focusSucceeded = false, referenceComparable = false))
        assertFalse("A genuinely low-detail preview cannot establish that text vanished",
            CaptureQualityPolicy.shouldWarnManual(lostText, 0.0, 1,
                focusSucceeded = false, referenceComparable = true))
        assertFalse("Invalid document evidence cannot trigger a false warning",
            CaptureQualityPolicy.shouldWarnManual(lostText.copy(consistentDocument = false), 140.0, 6,
                focusSucceeded = false, referenceComparable = true))
    }
}
