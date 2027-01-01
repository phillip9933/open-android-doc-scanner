package dev.offlinescan.camera

import dev.offlinescan.core.Detection
import dev.offlinescan.core.Geometry
import dev.offlinescan.core.Point
import dev.offlinescan.core.Quad
import kotlin.math.abs
import kotlin.math.hypot

private const val MAX_FOCUS_FRAME_AGE_MS = 250L
private const val MIN_FOCUS_SPAN_MS = 160L
private const val FOCUS_DISTANCE = 0.008
private const val MIN_FOCUS_SHARPNESS_FRACTION = 0.95
private const val NORMAL_SETTLE_MS = 250L
private const val SHARP_SETTLE_MS = 80L
internal const val MAX_ANALYSIS_AGE_MS = 600L
internal const val MAX_BRIGHTNESS_CHANGE = 0.04

/** Measure age from entry to analysis. A delayed result cannot refresh a stale frame. */
internal fun freshForCapture(frameTime: Long, now: Long) = now - frameTime in 0..MAX_ANALYSIS_AGE_MS

internal enum class ShutterDecision { CAPTURE, WAIT_FOR_FRAME, REJECT }

/** A slow analysis plus the focus delay can outlive a frame even when the page is stationary. */
internal fun automaticShutterDecision(
    reference: Detection?, current: Detection?, frameTime: Long, now: Long, allowRefresh: Boolean
): ShutterDecision {
    val initial = reference?.corners ?: return ShutterDecision.REJECT
    val latest = current?.corners ?: return ShutterDecision.REJECT
    if (now < frameTime || !Geometry.valid(latest, 0.03) ||
        Geometry.distance(initial, latest) !in 0.0..0.035) return ShutterDecision.REJECT
    if (freshForCapture(frameTime, now)) return ShutterDecision.CAPTURE
    return if (allowRefresh) ShutterDecision.WAIT_FOR_FRAME else ShutterDecision.REJECT
}

/** Stronger than the minimum for a normal automatic capture. */
internal fun Detection.hasSharpDetail(): Boolean =
    documentDetailTiles in 4..9 && confidence in 0.80..1.0 && brightness in 0.22..0.95 &&
        sharpness.isFinite() && sharpness >= 120.0

/** All events run on the main thread. Use uptime for deadlines posted to the main handler. */
internal class FocusSettlement {
    private var deadline: Long? = null
    var succeeded: Boolean? = null
        private set

    fun providerFinished(now: Long, success: Boolean?): Long? {
        if (deadline != null) return null
        succeeded = success
        return (now + NORMAL_SETTLE_MS).also { deadline = it }
    }

    fun sharpFramesReady(now: Long): Long? {
        val earlier = now + SHARP_SETTLE_MS
        val previous = deadline
        // Success can arrive just before the second qualifying frame. Use whichever
        // deadline comes first, preserving the full wait for failure or timeout.
        if (previous != null && (succeeded != true || earlier >= previous)) return null
        deadline = earlier
        return earlier
    }
}

/** Only frames admitted to analysis after the metering request can establish focus. */
internal class FocusEvidence(
    reference: Detection?,
    private val requestedAt: Long,
    private var onReady: (() -> Unit)? = null
) {
    private class Observation(val time: Long, val corners: Quad, val sharpness: Double, val near: Boolean)

    private val reference = reference?.snapshotScene()
    private var nearSince = 0L
    private var older: Observation? = null
    private var latest: Observation? = null
    private var settled = false

    fun observe(frame: Detection, frameTime: Long, now: Long = frameTime) {
        val origin = reference?.corners
        val corners = frame.corners
        if (frameTime <= requestedAt || now - frameTime !in 0..MAX_FOCUS_FRAME_AGE_MS ||
            origin == null || corners == null || !Geometry.valid(corners, 0.03) || !matches(reference, frame)) {
            older = null
            latest = null
            return
        }
        val previous = latest
        val current = Observation(frameTime, corners, frame.sharpness, Geometry.distance(origin, corners) <= FOCUS_DISTANCE)
        if (previous == null || !previous.near || frameTime - previous.time !in 1..350) nearSince = frameTime
        settled = (current.near && frameTime - nearSince >= MIN_FOCUS_SPAN_MS) ||
            (reference.hasSharpDetail() && recovered(origin, older, previous, current))
        older = previous
        latest = current
        if (ready(now)) {
            val notify = onReady
            onReady = null
            notify?.invoke()
        }
    }

    fun ready(now: Long): Boolean {
        val last = latest ?: return false
        return settled && now - last.time in 0..MAX_FOCUS_FRAME_AGE_MS
    }

    private fun matches(start: Detection, frame: Detection): Boolean {
        if (!frame.hasSharpDetail() || start.documentDetailTiles !in 4..9 ||
            start.confidence !in 0.80..1.0 || abs(frame.brightness - start.brightness) > MAX_BRIGHTNESS_CHANGE ||
            !start.sharpness.isFinite() || frame.sharpness < start.sharpness * MIN_FOCUS_SHARPNESS_FRACTION) return false
        return start.sceneSignature.all { it in 0.0..1.0 } && frame.sceneSignature.all { it in 0.0..1.0 } &&
            start.sceneSignature.sceneDistance(frame.sceneSignature) < 0.04
    }

    /** A small shift can leave a sharp page just outside the original focus tolerance. */
    private fun recovered(origin: Quad, first: Observation?, middle: Observation?, last: Observation): Boolean {
        if (first == null || middle == null ||
            middle.time - first.time !in MIN_FOCUS_SPAN_MS..MAX_FOCUS_FRAME_AGE_MS ||
            last.time - middle.time !in MIN_FOCUS_SPAN_MS..MAX_FOCUS_FRAME_AGE_MS ||
            last.sharpness < maxOf(first.sharpness, middle.sharpness) * MIN_FOCUS_SHARPNESS_FRACTION) return false

        // Bound every corner by the span of two opposite movements within the normal tolerance.
        val span = 2 * FOCUS_DISTANCE
        val tight = FOCUS_DISTANCE / 2
        if (!origin.within(first.corners, span) || !origin.within(middle.corners, span) ||
            !origin.within(last.corners, span) || !first.corners.within(last.corners, tight)) return false

        // Allow one wobble only on return to the original position. At a new position all
        // three outlines must agree closely, so a continuing pan cannot move the anchor.
        val limit = if (first.near && last.near) span else tight
        return middle.corners.within(first.corners, limit) && middle.corners.within(last.corners, limit)
    }

    private fun Quad.within(other: Quad, limit: Double): Boolean {
        fun close(a: Point, b: Point) = hypot(a.x - b.x, a.y - b.y) <= limit
        return close(topLeft, other.topLeft) && close(topRight, other.topRight) &&
            close(bottomLeft, other.bottomLeft) && close(bottomRight, other.bottomRight)
    }
}
