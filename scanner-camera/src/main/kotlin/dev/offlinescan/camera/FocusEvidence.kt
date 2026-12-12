package dev.offlinescan.camera

import dev.offlinescan.core.Detection
import dev.offlinescan.core.Geometry
import kotlin.math.abs

/** Main-thread evidence from the raw frames that arrived after focus was requested. */
internal class FocusEvidence(private val reference: Detection?) {
    private var first = 0L
    private var latest: Long? = null

    fun observe(frame: Detection, now: Long) {
        if (reference == null || !matches(reference, frame)) {
            latest = null
            return
        }
        val previous = latest
        if (previous == null || now - previous !in 1..350) first = now
        latest = now
    }

    fun ready(now: Long): Boolean {
        val last = latest ?: return false
        return now - last in 0..250 && last - first >= 160
    }

    private fun matches(start: Detection, frame: Detection): Boolean {
        val a = start.corners ?: return false
        val b = frame.corners ?: return false
        if (!Geometry.valid(b, 0.03) || Geometry.distance(a, b) > 0.008) return false
        if (start.documentDetailTiles !in 4..9 || frame.documentDetailTiles !in 4..9 ||
            frame.confidence !in 0.80..1.0 || start.confidence !in 0.80..1.0 ||
            frame.brightness !in 0.22..0.95 || abs(frame.brightness - start.brightness) > 0.04 ||
            !frame.sharpness.isFinite() || !start.sharpness.isFinite() ||
            frame.sharpness < maxOf(120.0, start.sharpness * 0.95)) return false
        val before = start.sceneSignature
        val after = frame.sceneSignature
        return before.isNotEmpty() && before.size == after.size &&
            before.indices.sumOf { abs(before[it] - after[it]) } / before.size < 0.04
    }
}
