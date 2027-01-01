package dev.offlinescan.camera

import dev.offlinescan.core.Detection
import dev.offlinescan.core.Geometry
import dev.offlinescan.core.Quad
import kotlin.math.abs
import kotlin.math.hypot

private const val SHORT_HOLD_MS = 500L
private const val SHORT_HOLD_MAX_GAP_MS = 250L
private const val SHORT_HOLD_SHARPNESS_FRACTION = 0.70
private const val SETTLED_CORNER_MOTION = 0.004

/**
 * The default gate can shorten the hold for uninterrupted, sharp print. Pass explicit
 * [Settings] to enforce a fixed duration. Use monotonic timestamps in milliseconds.
 */
class AutoCaptureGate(settings: Settings? = null) {
    private val adaptiveHold = settings == null
    val settings = settings ?: Settings()

    data class Settings(
        val minimumConfidence: Double = 0.72,
        val minimumBrightness: Double = 0.18,
        val maximumBrightness: Double = 0.98,
        val minimumSharpness: Double = 60.0,
        val maximumCornerMotion: Double = 0.018,
        val stableDurationMs: Long = 900,
        val maximumFrameGapMs: Long = 600,
        val sceneChangeDistance: Double = 0.12,
        val sceneChangeDurationMs: Long = 400,
        val detectionInterruptionGraceMs: Long = 250,
        val minimumValidObservations: Int = 4,
        val minimumValidObservationFraction: Double = 0.80,
        val minimumObservedStableFraction: Double = 0.70
    ) {
        init {
            require(minimumConfidence in 0.0..1.0)
            require(minimumBrightness in 0.0..maximumBrightness && maximumBrightness <= 1.0)
            require(minimumSharpness >= 0.0 && maximumCornerMotion > 0.0)
            require(stableDurationMs > 0 && maximumFrameGapMs > 0)
            require(sceneChangeDistance > 0.0 && sceneChangeDurationMs > 0)
            require(detectionInterruptionGraceMs >= 0 && minimumValidObservations >= 2)
            require(minimumValidObservationFraction > 0.0 && minimumValidObservationFraction <= 1.0)
            require(minimumObservedStableFraction > 0.0 && minimumObservedStableFraction <= 1.0)
        }
    }

    private class ShortHold(
        first: Detection, private val anchor: Quad, private val scene: List<Double>, val start: Long,
        // Evidence collected during a page turn stays valid only while the new page is distinct.
        private val previousPage: List<Double>?
    ) {
        private val brightness = first.brightness
        private var peakSharpness = first.sharpness
        private var observations = 1
        var last = start
            private set
        var previousDisplacement = 0.0
        var peakDisplacement = 0.0
        var furthestOutline = anchor

        fun accepts(frame: Detection, signature: List<Double>, now: Long, settings: Settings): Boolean =
            now - last in 1..SHORT_HOLD_MAX_GAP_MS &&
                abs(frame.brightness - brightness) <= MAX_BRIGHTNESS_CHANGE &&
                frame.sharpness >= peakSharpness * SHORT_HOLD_SHARPNESS_FRACTION &&
                scene.sceneDistance(signature) < settings.sceneChangeDistance &&
                (previousPage == null || previousPage.sceneDistance(signature) >= settings.sceneChangeDistance)

        fun displacementWithin(quad: Quad, limit: Double): Double? {
            val initial = anchor.points
            val current = quad.points
            var displacement = 0.0
            for (i in initial.indices) {
                val distance = hypot(initial[i].x - current[i].x, initial[i].y - current[i].y)
                if (distance > limit) return null
                displacement += distance / 4
            }
            return displacement
        }

        fun recordAndCheckDuration(frame: Detection, now: Long, settings: Settings): Boolean {
            observations++
            last = now
            peakSharpness = maxOf(peakSharpness, frame.sharpness)
            return now - start >= SHORT_HOLD_MS && observations >= settings.minimumValidObservations
        }
    }

    private var knownDetailedScene: List<Double>? = null
    private var stableSince: Long? = null
    private var shortHold: ShortHold? = null
    private var shiftedHold: ShortHold? = null
    private var anchor: Quad? = null
    private var candidateSceneSignature: List<Double>? = null
    private var lastValidTime: Long? = null
    private var interruptionSince: Long? = null
    private var observedValidTimeMs = 0L
    private var validObservations = 0
    private var candidateObservations = 0
    private var lastTime: Long? = null
    private var changedSince: Long? = null
    private var lockedSignature: List<Double>? = null
    private var latestSignature: List<Double>? = null
    private var reservedSignature: List<Double>? = null
    private var captureSignature: List<Double>? = null
    private var capturing = false
    private var reservedAuto = false

    /** Returns true once when the host should invoke its auto-capture callback. */
    @Synchronized fun observe(detection: Detection, nowMs: Long): Boolean {
        val previousTime = lastTime
        if (previousTime != null && (nowMs < previousTime || nowMs - previousTime > settings.maximumFrameGapMs)) {
            clearStability()
            changedSince = null
        }
        lastTime = nowMs
        val signature = detection.sceneSignature.takeIf { it.isNotEmpty() && it.all { n -> n in 0.0..1.0 } }?.toList()
        latestSignature = signature
        val knownDetail = knownDetailedScene
        if (signature != null && knownDetail != null && (knownDetail.size != signature.size ||
                knownDetail.sceneDistance(signature) >= settings.sceneChangeDistance)) {
            knownDetailedScene = null
        }
        if (signature != null && detection.corners != null && detection.documentDetailTiles in 2..9) {
            knownDetailedScene = signature
        }
        val locked = if (reservedAuto) reservedSignature else lockedSignature
        if (signature == null) changedSince = null
        if (!capturing && locked != null && signature != null) {
            val distance = locked.sceneDistance(signature)
            if (distance >= settings.sceneChangeDistance) {
                val since = changedSince ?: nowMs.also { changedSince = it }
                if (nowMs - since >= settings.sceneChangeDurationMs) {
                    lockedSignature = null
                    reservedAuto = false
                    reservedSignature = null
                    changedSince = null
                }
            } else changedSince = null
        }
        // A distinctly different page can demonstrate sharpness while we confirm the
        // change. Never use frames from an outstanding request or an in-flight shot.
        if (capturing || reservedAuto || (lockedSignature != null && (!adaptiveHold || changedSince == null))) {
            clearStability()
            return false
        }
        val quad = detection.corners
        val imageQuality = signature != null && detection.brightness in settings.minimumBrightness..settings.maximumBrightness &&
            detection.sharpness.isFinite() && detection.sharpness >= 0.0 && (detection.sharpness >= settings.minimumSharpness ||
                (quad != null && detection.documentDetailTiles in 0..1 && knownDetailedScene == null))
        val sameScene = candidateSceneSignature?.let { candidate ->
            signature != null && candidate.sceneDistance(signature) < settings.sceneChangeDistance
        } ?: false
        val acceptable = quad != null && Geometry.valid(quad, 0.03) && imageQuality &&
            detection.confidence.isFinite() && detection.confidence >= settings.minimumConfidence
        if (!acceptable) {
            clearShortHolds()
            // A brief contour-only miss may keep evidence, but its frame never triggers a shutter.
            // Low-confidence/invalid candidate corners and image-quality failures clear immediately.
            if (quad == null && imageQuality && detection.confidence.isFinite() && sameScene && stableSince != null) {
                val since = interruptionSince ?: nowMs.also { interruptionSince = it }
                if (nowMs - since <= settings.detectionInterruptionGraceMs) {
                    candidateObservations++
                    return false
                }
            }
            clearStability()
            return false
        }
        val readyEarly = adaptiveHold && checkShortHold(detection, quad, signature, nowMs)
        if (lockedSignature != null) return false
        if (!readyEarly && !checkRegularHold(quad, signature, sameScene, nowMs)) return false
        reservedSignature = signature
        reservedAuto = true
        clearStability()
        return true
    }

    private fun checkRegularHold(quad: Quad, signature: List<Double>, sameScene: Boolean, nowMs: Long): Boolean {
        val oldAnchor = anchor
        val interruptionExpired = interruptionSince?.let { nowMs - it > settings.detectionInterruptionGraceMs } ?: false
        val displacement = oldAnchor?.let { Geometry.distance(it, quad) }
        if (displacement == null || !sameScene || interruptionExpired || displacement > settings.maximumCornerMotion) {
            anchor = quad
            candidateSceneSignature = signature
            stableSince = nowMs
            lastValidTime = nowMs
            interruptionSince = null
            observedValidTimeMs = 0
            validObservations = 1
            candidateObservations = 1
            return false
        }
        val elapsed = nowMs - requireNotNull(stableSince)
        candidateObservations++
        validObservations++
        if (interruptionSince == null) lastValidTime?.let { observedValidTimeMs += nowMs - it }
        // Do not credit the interval spanning missing corners as observed stable time.
        lastValidTime = nowMs
        interruptionSince = null
        return elapsed >= settings.stableDurationMs && validObservations >= settings.minimumValidObservations &&
            validObservations.toDouble() / candidateObservations >= settings.minimumValidObservationFraction &&
            observedValidTimeMs >= settings.stableDurationMs * settings.minimumObservedStableFraction
    }

    private fun checkShortHold(frame: Detection, quad: Quad, signature: List<Double>, now: Long): Boolean {
        if (!frame.hasSharpDetail()) {
            clearShortHolds()
            return false
        }
        val hold = shortHold
        if (hold == null || !hold.accepts(frame, signature, now, settings)) {
            shortHold = ShortHold(frame, quad, signature, now, lockedSignature)
            shiftedHold = null
            return false
        }
        val displacement = hold.displacementWithin(quad, settings.maximumCornerMotion)
        // A small step can leave a stationary page near the edge of the original motion
        // budget. Count a full hold at the new position without moving either anchor.
        val shifted = shiftedHold
        if (shifted != null && shifted.accepts(frame, signature, now, settings) &&
            shifted.displacementWithin(quad, SETTLED_CORNER_MOTION) != null) {
            if (shifted.recordAndCheckDuration(frame, now, settings)) return true
        } else {
            shiftedHold = if (displacement != null && displacement > SETTLED_CORNER_MOTION) {
                ShortHold(frame, quad, signature, now, lockedSignature)
            } else null
        }
        if (displacement == null) {
            shortHold = ShortHold(frame, quad, signature, now, lockedSignature)
            return false
        }
        // A steady pan exceeds the normal hold's motion budget. Allow a larger
        // oscillation only if the outline returns near its earlier extreme.
        val elapsed = now - hold.start
        val combinedElapsed = elapsed + (hold.last - hold.start)
        val rate = settings.maximumCornerMotion / settings.stableDurationMs
        val steady = displacement + hold.previousDisplacement <= rate * combinedElapsed &&
            (displacement <= rate * elapsed || (displacement <= hold.peakDisplacement &&
                Geometry.distance(hold.furthestOutline, quad) <= rate * elapsed))
        if (displacement > hold.peakDisplacement) {
            hold.peakDisplacement = displacement
            hold.furthestOutline = quad
        }
        hold.previousDisplacement = displacement
        return hold.recordAndCheckDuration(frame, now, settings) && steady
    }

    /** A manual shutter may capture the same page again; only concurrent captures are rejected. */
    @Synchronized fun captureStarted(sceneSignature: List<Double>? = null): Boolean {
        if (capturing) return false
        capturing = true
        // Reserve the scene at shutter request; later analysis may already show the next page.
        captureSignature = (if (reservedAuto) reservedSignature else
            sceneSignature?.takeIf { it.isNotEmpty() && it.all { value -> value.isFinite() } } ?: latestSignature)?.toList()
        reservedAuto = false
        reservedSignature = null
        clearStability()
        return true
    }

    @Synchronized fun captureFinished(success: Boolean) {
        if (!capturing) return
        capturing = false
        reservedAuto = false
        reservedSignature = null
        if (success) captureSignature?.let { lockedSignature = it.toList() }
        captureSignature = null
        clearStability()
        changedSince = null
    }

    /** Cancel an unconsumed auto reservation, keeping successful-page locks and in-flight captures. */
    @Synchronized fun pause() {
        clearStability(); lastTime = null; changedSince = null
        reservedAuto = false; reservedSignature = null; latestSignature = null
    }
    @Synchronized fun reset() {
        pause(); knownDetailedScene = null; lockedSignature = null; latestSignature = null; captureSignature = null; capturing = false
    }
    private fun clearShortHolds() {
        shortHold = null
        shiftedHold = null
    }
    private fun clearStability() {
        clearShortHolds()
        stableSince = null; anchor = null; candidateSceneSignature = null; lastValidTime = null; interruptionSince = null
        observedValidTimeMs = 0; validObservations = 0; candidateObservations = 0
    }
}

/** Skips work before bitmap conversion. The analyzer still closes every skipped frame. */
class AnalysisThrottle(private val intervalMs: Long = 180) {
    init { require(intervalMs > 0) }
    private var lastAccepted: Long? = null
    @Synchronized fun accept(nowMs: Long): Boolean {
        val previous = lastAccepted
        if (previous != null && nowMs >= previous && nowMs - previous < intervalMs) return false
        lastAccepted = nowMs
        return true
    }
    @Synchronized fun reset() { lastAccepted = null }
}
