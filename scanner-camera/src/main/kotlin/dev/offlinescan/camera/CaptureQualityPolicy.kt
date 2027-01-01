package dev.offlinescan.camera

import dev.offlinescan.core.Detection
import dev.offlinescan.core.Geometry
import dev.offlinescan.core.Quad

/** Decision only; values come from the shared, fixed-resolution document-interior metric. */
internal object CaptureQualityPolicy {
    data class Sample(val sharpness: Double, val brightness: Double, val detailTiles: Int,
        val consistentDocument: Boolean)

    data class Region(val corners: Quad, val referenceComparable: Boolean)

    /** Only measure a region that can affect automatic selection or a manual blur warning. */
    fun region(still: Detection, reference: Detection?, automatic: Boolean): Region? {
        val minimumConfidence = if (automatic) 0.60 else 0.50
        val detected = still.corners?.takeIf { still.confidence >= minimumConfidence && Geometry.valid(it, 0.03) }
        if (automatic && detected == null) return null
        val preview = reference?.corners
        val sameScene = reference != null && still.sceneSignature.sceneDistance(reference.sceneSignature) < 0.12
        if (detected != null) {
            val comparable = sameScene && preview != null && Geometry.distance(preview, detected) <= 0.075
            if (automatic && !comparable) return null
            return Region(detected, comparable)
        }
        // Blur can hide the outline of a manual shot. Only borrow corners from the same scene.
        if (!sameScene || preview == null || !Geometry.valid(preview, 0.03)) return null
        return Region(preview, referenceComparable = true)
    }

    fun acceptable(sample: Sample, referenceSharpness: Double, referenceDetailTiles: Int?): Boolean {
        if (!sample.consistentDocument || !sample.sharpness.isFinite() || sample.sharpness < 0.0 || !sample.brightness.isFinite() ||
            sample.brightness !in 0.18..0.98 || sample.detailTiles !in 0..9) return false
        // Low-detail paper has too little texture for a blur score. Do not mistake vanished text for blank paper.
        if (sample.detailTiles < 2) return referenceDetailTiles in 0..1
        return sample.sharpness >= 60.0 && (!referenceSharpness.isFinite() || sample.sharpness >= referenceSharpness * 0.70)
    }

    fun better(candidate: Sample, incumbent: Sample?): Boolean =
        incumbent == null || candidate.sharpness > incumbent.sharpness

    /** Manual captures are always kept; warn only when the still itself provides blur evidence. */
    fun shouldWarnManual(sample: Sample?, referenceSharpness: Double, referenceDetailTiles: Int?,
        focusSucceeded: Boolean?, referenceComparable: Boolean = true): Boolean {
        if (sample == null || !sample.consistentDocument || sample.detailTiles !in 0..9 ||
            !sample.sharpness.isFinite() || sample.sharpness < 0.0) return false
        // Losing nearly all detected text detail is useful evidence only when the still matches a detailed preview.
        if (sample.detailTiles < 2) return referenceComparable && referenceDetailTiles != null && referenceDetailTiles >= 2
        val relativeFloor = if (focusSucceeded == false) 0.85 else 0.70
        val threshold = maxOf(60.0, if (referenceComparable && referenceDetailTiles != null && referenceDetailTiles >= 2 && referenceSharpness.isFinite())
            referenceSharpness * relativeFloor else 60.0)
        // A failed AF result makes the comparison more cautious, but the still metric decides whether to warn.
        return sample.sharpness < threshold
    }
}
