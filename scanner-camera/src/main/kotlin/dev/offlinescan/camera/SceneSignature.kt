package dev.offlinescan.camera

import dev.offlinescan.core.Detection
import java.util.Collections
import kotlin.math.abs

/** A custom detector can reuse its buffer as soon as the next preview or still starts. */
internal fun Detection.snapshotScene(): Detection =
    copy(sceneSignature = Collections.unmodifiableList(ArrayList(sceneSignature)))

/** Incomparable signatures prove neither a match nor a scene change. */
internal fun List<Double>.sceneDistance(other: List<Double>): Double {
    if (isEmpty() || size != other.size) return Double.NaN
    return indices.sumOf { abs(this[it] - other[it]) } / size
}
