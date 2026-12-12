package dev.offlinescan.processing

import dev.offlinescan.core.Quad
import kotlin.math.abs
import kotlin.math.sqrt

/** Recover a rectangular page under perspective with square pixels and a centered principal point. */
internal object PageAspect {
    // Small depth changes are poorly constrained by ordinary corner localization errors.
    private const val MIN_DEPTH_CHANGE = 0.08

    fun estimate(quad: Quad, width: Int, height: Int): Double? {
        val points = quad.points
        val extent = maxOf(width, height) - 1.0
        // Normalize around the optical center so the focal length is in long-edge units.
        fun x(i: Int) = (points[i].x - 0.5) * (width - 1) / extent
        fun y(i: Int) = (points[i].y - 0.5) * (height - 1) / extent
        val ax = x(1) - x(2)
        val ay = y(1) - y(2)
        val bx = x(3) - x(2)
        val by = y(3) - y(2)
        val cx = x(0) - x(2)
        val cy = y(0) - y(2)
        val det = ax * by - ay * bx
        if (abs(det) < 1e-6) return null

        // Opposite corners of the physical parallelogram sum to the same point.
        val rightDepth = (cx * by - cy * bx) / det
        val bottomDepth = (ax * cy - ay * cx) / det
        val dz = rightDepth - 1
        val ez = bottomDepth - 1
        // With a nearly parallel pair of edges, corner noise dominates the focal estimate.
        if (abs(dz) < MIN_DEPTH_CHANGE || abs(ez) < MIN_DEPTH_CHANGE || rightDepth !in 0.4..2.5 ||
            bottomDepth !in 0.4..2.5 || rightDepth + bottomDepth - 1 !in 0.4..2.5) return null
        val dx = rightDepth * x(1) - x(0)
        val dy = rightDepth * y(1) - y(0)
        val ex = bottomDepth * x(3) - x(0)
        val ey = bottomDepth * y(3) - y(0)
        // Perpendicular page axes in camera space give a single constraint on focal length.
        val focalSquared = -(dx * ex + dy * ey) / (dz * ez)
        if (focalSquared !in 0.25..4.0) return null
        val w2 = dx * dx + dy * dy + focalSquared * dz * dz
        val h2 = ex * ex + ey * ey + focalSquared * ez * ez
        return sqrt(w2 / h2).takeIf { it.isFinite() && it > 0 }
    }
}
