package dev.offlinescan.processing

import android.graphics.Matrix
import androidx.annotation.RestrictTo
import androidx.exifinterface.media.ExifInterface
import java.io.File

/** Transform decoded pixels to the upright coordinate system used for detection and editing. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
fun uprightExifMatrix(source: File): Matrix = ExifInterface(source).uprightMatrix()

internal fun ExifInterface.uprightMatrix(): Matrix = Matrix().also { matrix ->
    if (isFlipped) matrix.postScale(-1f, 1f)
    matrix.postRotate(rotationDegrees.toFloat())
}
