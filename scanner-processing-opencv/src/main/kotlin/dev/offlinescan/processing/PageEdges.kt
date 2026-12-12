package dev.offlinescan.processing

import dev.offlinescan.core.Detection
import dev.offlinescan.core.DocumentOutlineFallback
import dev.offlinescan.core.Geometry
import dev.offlinescan.core.Point
import dev.offlinescan.core.Quad
import org.opencv.core.Point as Pixel
import kotlin.math.*

/** Fits and selects page outlines using the original, uncorrected pixels. */
internal object PageEdges {
    private const val SAMPLES = 40
    private const val MIN_GRADIENT = 18

    fun select(
        prediction: Pair<Quad?, Double>?, candidate: Quad?, confidence: Double,
        gray: ByteArray, width: Int, height: Int
    ): Pair<Quad?, Double> {
        if (prediction == null) return candidate to confidence
        if (candidate == null) return prediction
        val inner = prediction.first
        if (inner != null && confidence >= 0.75 && confidence > prediction.second &&
            surroundsText(candidate, inner, gray, width, height)) return candidate to confidence

        // The shared selection policy uses only geometry and confidence. These
        // provisional outlines stay local until the selected crop is measured.
        val ai = Detection(inner, prediction.second, 0.0, 0.0, emptyList())
        val chosen = DocumentOutlineFallback.refineStill(ai) {
            Detection(candidate, confidence, 0.0, 0.0, emptyList())
        }
        return chosen.corners to chosen.confidence
    }

    /** A text block on pale paper can look like a small page to the model.
     * Require clear margins, faint paper edges and no measured inner boundary.
     */
    private fun surroundsText(outer: Quad, inner: Quad, gray: ByteArray, width: Int, height: Int): Boolean {
        if (Geometry.area(outer) < 2 * Geometry.area(inner)) return false
        val page = outer.points
        val text = inner.points
        for (i in page.indices) {
            val a = page[i]
            val b = page[(i+1)%4]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val margin = 0.04 * hypot(dx, dy)
            if (text.any { dx * (it.y - a.y) - dy * (it.x - a.x) < margin }) return false
        }
        fun level(x: Double, y: Double): Int? {
            val col = x.roundToInt()
            val row = y.roundToInt()
            if (col !in 0 until width || row !in 0 until height) return null
            return gray[row * width + col].toInt() and 255
        }
        for (points in listOf(page, text)) {
            for (i in points.indices) {
                val a = points[i]
                val b = points[(i+1)%4]
                val dx = (b.x - a.x) * (width - 1)
                val dy = (b.y - a.y) * (height - 1)
                val length = hypot(dx, dy)
                if (length < 18) return false
                val nx = -dy * 5 / length
                val ny = dx * 5 / length
                var matches = 0
                var darkLine = 0
                for (j in 0 until SAMPLES) {
                    val t = (j + 0.5) / SAMPLES
                    val x = a.x * (width - 1) + t * dx
                    val y = a.y * (height - 1) + t * dy
                    val inside = level(x + nx, y + ny) ?: return false
                    val outside = level(x - nx, y - ny) ?: return false
                    if (points === page) {
                        if (inside >= 170 && inside - outside in 5..30) matches++
                    } else {
                        // A printed stroke may coincide with one sample. A true paper
                        // boundary separates the two regions at both distances.
                        val onEdge = level(x, y) ?: return false
                        if (onEdge < minOf(inside, outside) - 12) darkLine++
                        val fartherIn = level(x + 2 * nx, y + 2 * ny) ?: return false
                        val fartherOut = level(x - 2 * nx, y - 2 * ny) ?: return false
                        if ((inside >= 170 && abs(inside - outside) < 4) ||
                            (fartherIn >= 170 && abs(fartherIn - fartherOut) < 4)) matches++
                    }
                }
                if (matches < SAMPLES * 0.75 || darkLine > SAMPLES * 0.5) return false
            }
        }
        return true
    }

    private class Line(val x: Double, val y: Double, val dx: Double, val dy: Double) {
        fun intersect(other: Line): Pixel? {
            val det = dx * other.dy - dy * other.dx
            if (abs(det) < 0.15 * hypot(dx, dy) * hypot(other.dx, other.dy)) return null
            val t = ((other.x - x) * other.dy - (other.y - y) * other.dx) / det
            return Pixel(x + t * dx, y + t * dy)
        }
    }

    // An occluded corner can leave a short diagonal on the convex hull. Extend the
    // neighboring sides only when the missing part is short relative to both.
    fun completeCorner(p: Array<Pixel>): Array<Pixel>? {
        fun length(i: Int) = hypot(p[i].x - p[(i+1)%5].x, p[i].y - p[(i+1)%5].y)
        val i = p.indices.minBy { length(it) }
        val a = p[(i+4)%5]
        val b = p[i]
        val c = p[(i+1)%5]
        val d = p[(i+2)%5]
        val left = Line(a.x, a.y, b.x - a.x, b.y - a.y)
        val right = Line(d.x, d.y, c.x - d.x, c.y - d.y)
        val corner = left.intersect(right) ?: return null
        fun extension(line: Line): Double =
            ((corner.x - line.x) * line.dx + (corner.y - line.y) * line.dy) /
                (line.dx * line.dx + line.dy * line.dy)
        if (extension(left) !in 1.0..1.35 || extension(right) !in 1.0..1.35) return null
        return arrayOf(a, corner, d, p[(i+3)%5])
    }

    fun snap(seed: Quad, gray: ByteArray, width: Int, height: Int): Quad? {
        val points = seed.points.map { Pixel(it.x * (width - 1), it.y * (height - 1)) }
        val radius = (min(width, height) * 0.025).roundToInt().coerceIn(4, 20)
        val lines = points.indices.map { index ->
            fit(points[index], points[(index+1)%4], gray, width, height, radius) ?: return null
        }
        val corners = points.indices.map { i ->
            val p = lines[(i+3)%4].intersect(lines[i]) ?: return null
            if (p.x !in 2.0..(width - 3.0) || p.y !in 2.0..(height - 3.0) ||
                hypot(p.x - points[i].x, p.y - points[i].y) > radius * 1.6) return null
            Point(p.x / (width - 1), p.y / (height - 1))
        }
        return Quad(corners[0], corners[1], corners[2], corners[3]).takeIf { Geometry.valid(it, 0.015) }
    }

    // Search along normals, then fit the offset as a linear function of distance
    // along the predicted edge. A second fit discards local marks and shadows.
    private fun fit(a: Pixel, b: Pixel, gray: ByteArray, width: Int, height: Int, radius: Int): Line? {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val length = hypot(dx, dy)
        if (length < 60) return null
        val nx = -dy / length
        val ny = dx / length
        val offsets = DoubleArray(SAMPLES) { Double.NaN }
        fun along(i: Int) = ((i + 0.5) / SAMPLES - 0.5) * 0.72
        for (i in offsets.indices) {
            val x = a.x + (0.5 + along(i)) * dx
            val y = a.y + (0.5 + along(i)) * dy
            var previous = -1
            var strongest = MIN_GRADIENT
            for (k in -radius..radius) {
                val u = (x + k * nx).roundToInt()
                val v = (y + k * ny).roundToInt()
                if (u !in 0 until width || v !in 0 until height) continue
                val level = gray[v * width + u].toInt() and 255
                if (previous >= 0 && abs(level - previous) > strongest) {
                    strongest = abs(level - previous)
                    offsets[i] = k - 0.5
                }
                previous = level
            }
        }
        var intercept = 0.0
        var slope = 0.0
        repeat(2) { pass ->
            var count = 0
            var sx = 0.0
            var sy = 0.0
            var xx = 0.0
            var xy = 0.0
            for (i in offsets.indices) {
                val x = along(i)
                val y = offsets[i]
                if (!y.isFinite() || (pass > 0 && abs(y - intercept - slope * x) > 1.8)) continue
                count++
                sx += x
                sy += y
                xx += x*x
                xy += x*y
            }
            if (count < SAMPLES * 0.75) return null
            slope = (count * xy - sx * sy) / (count * xx - sx * sx)
            intercept = (sy - slope * sx) / count
        }
        return Line((a.x+b.x)/2 + nx*intercept, (a.y+b.y)/2 + ny*intercept, dx + nx*slope, dy + ny*slope)
    }
}
