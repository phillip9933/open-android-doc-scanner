package dev.offlinescan.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import dev.offlinescan.core.*
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvException
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point as CvPoint
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.*

/** Quality of untouched document pixels, sampled independently of the surrounding scene. */
data class DocumentQuality(val sharpness: Double, val brightness: Double, val informativeTiles: Int, val tileCount: Int = 9)

/** Stateless, synchronous processor. Call on a worker thread; callers retain camera bitmap ownership. */
class OpenCvProcessor : ImageProcessor {
    /** Uses only the upright cropped original. Call on a worker; originals are never modified. */
    fun recommendEnhancement(source: File, corners: Quad, config: ScanConfig, cancellation: Cancellation = NeverCancelled): EnhancementRecommendation = nativeWork(cancellation) { checked ->
        Geometry.requireValid(corners)
        val info=metadata(source,config)
        Mats().use { mats ->
            val upright=decode(source,info,960,960L*960,mats,checked)
            val crop=perspective(upright,corners,768,768L*768,mats)
            AutoEnhancement.recommend(crop,checked)
        }
    }
    /** Corners use the upright EXIF orientation. Blank paper has no reliable focus evidence. */
    fun assessQuality(source: File, corners: Quad, config: ScanConfig, cancellation: Cancellation = NeverCancelled): DocumentQuality = nativeWork(cancellation) { checked ->
        Geometry.requireValid(corners)
        val info = metadata(source, config)
        Mats().use { mats ->
            val upright = decode(source, info, DETECT_EDGE, DETECT_EDGE.toLong() * DETECT_EDGE, mats, checked)
            val gray = mats.mat(); Imgproc.cvtColor(upright, gray, Imgproc.COLOR_RGB2GRAY)
            documentQuality(gray, corners, mats, checked)
        }
    }

    /** Shares the still-image metric; caller retains ownership of the supplied bitmap. */
    fun assessQualityBitmap(bitmap: Bitmap, corners: Quad, cancellation: Cancellation = NeverCancelled): DocumentQuality = nativeWork(cancellation) { checked ->
        Geometry.requireValid(corners)
        if (bitmap.isRecycled || bitmap.width < 2 || bitmap.height < 2) fail(ErrorCode.INVALID_IMAGE, "Camera image is unavailable")
        Mats().use { mats ->
            checked.check()
            val scale = minOf(1.0, DETECT_EDGE.toDouble() / maxOf(bitmap.width, bitmap.height))
            var reduced: Bitmap? = null
            try {
                val input = if (scale < 1.0) Bitmap.createScaledBitmap(bitmap, maxOf(2,(bitmap.width*scale).roundToInt()), maxOf(2,(bitmap.height*scale).roundToInt()), true).also { reduced=it } else bitmap
                val rgba=mats.mat(); Utils.bitmapToMat(input,rgba)
                val gray=mats.mat(); Imgproc.cvtColor(rgba,gray,Imgproc.COLOR_RGBA2GRAY)
                documentQuality(gray,corners,mats,checked)
            } finally { reduced?.takeIf { it !== bitmap }?.recycle() }
        }
    }

    /** Attach shared untouched-pixel metrics to corners supplied by another offline detector. */
    fun measureDetectionBitmap(bitmap: Bitmap, corners: Quad?, confidence: Double, cancellation: Cancellation = NeverCancelled): Detection = nativeWork(cancellation) { checked ->
        corners?.let { Geometry.requireValid(it) }
        if (bitmap.isRecycled || bitmap.width < 2 || bitmap.height < 2) fail(ErrorCode.INVALID_IMAGE,"Camera image is unavailable")
        Mats().use { mats ->
            checked.check()
            val scale=minOf(1.0,DETECT_EDGE.toDouble()/maxOf(bitmap.width,bitmap.height))
            var reduced:Bitmap?=null
            try {
                val input=if(scale<1.0) Bitmap.createScaledBitmap(bitmap,maxOf(2,(bitmap.width*scale).roundToInt()),maxOf(2,(bitmap.height*scale).roundToInt()),true).also { reduced=it } else bitmap
                val rgba=mats.mat(); Utils.bitmapToMat(input,rgba)
                val gray=mats.mat(); Imgproc.cvtColor(rgba,gray,Imgproc.COLOR_RGBA2GRAY)
                val signature=mats.mat(); Imgproc.resize(gray,signature,Size(8.0,8.0),0.0,0.0,Imgproc.INTER_AREA)
                val bytes=ByteArray(64); signature.get(0,0,bytes)
                val quality=corners?.let { documentQuality(gray,it,mats,checked) }
                val sharpness=quality?.sharpness ?: wholeFrameSharpness(gray,mats)
                Detection(corners,if(corners==null) 0.0 else confidence.coerceIn(0.0,1.0),quality?.brightness ?: (Core.mean(gray).`val`[0]/255).coerceIn(0.0,1.0),sharpness,bytes.map { (it.toInt() and 255)/255.0 },quality?.informativeTiles)
            } finally { reduced?.takeIf { it !== bitmap }?.recycle() }
        }
    }

    override fun inspect(source: File, config: ScanConfig): Pair<Int, Int> {
        val info = metadata(source, config)
        return if (info.orientation in 5..8) info.height to info.width else info.width to info.height
    }

    override fun detect(source: File, config: ScanConfig, cancellation: Cancellation): Detection = nativeWork(cancellation) { checked ->
        checked.check()
        val info = metadata(source, config)
        Mats().use { mats ->
            val upright = decode(source, info, DETECT_EDGE, DETECT_EDGE.toLong() * DETECT_EDGE, mats, checked)
            detectMat(upright, mats, checked)
        }
    }

    /** Corners refer to the supplied bitmap's current visual orientation, without EXIF transforms. */
    fun detectBitmap(bitmap: Bitmap, cancellation: Cancellation = NeverCancelled): Detection =
        detectStillBitmap(bitmap, null, cancellation)

    internal fun detectStillBitmap(bitmap: Bitmap, prediction: Pair<Quad?, Double>?, cancellation: Cancellation): Detection = nativeWork(cancellation) { checked ->
        checked.check()
        if (bitmap.isRecycled || bitmap.width < 2 || bitmap.height < 2) fail(ErrorCode.INVALID_IMAGE, "Camera image is unavailable")
        Mats().use { mats ->
            val scale = minOf(1.0, DETECT_EDGE.toDouble() / maxOf(bitmap.width, bitmap.height))
            var reduced: Bitmap? = null
            try {
                val input = if (scale < 1.0) {
                    Bitmap.createScaledBitmap(bitmap, maxOf(2, (bitmap.width * scale).roundToInt()), maxOf(2, (bitmap.height * scale).roundToInt()), true).also { reduced = it }
                } else bitmap
                val rgba = mats.mat()
                Utils.bitmapToMat(input, rgba)
                detectMat(rgba, mats, checked, prediction)
            } finally { reduced?.takeIf { it !== bitmap }?.recycle() }
        }
    }

    override fun render(source: File, edits: Edits, destination: File, format: ExportFormat, config: ScanConfig, cancellation: Cancellation): ExportedPage = nativeWork(cancellation) { checked ->
        checked.check()
        if (format == ExportFormat.PDF) fail(ErrorCode.EXPORT, "Render pages as JPEG or PNG before PDF assembly")
        if (source.canonicalFile == destination.canonicalFile) fail(ErrorCode.STORAGE, "Output must not overwrite the original")
        val (bitmap, page) = renderPage(source, edits, config, checked)
        try {
            val temporary = File.createTempFile(".scan-render-", ".tmp", destination.absoluteFile.parentFile)
            try {
                temporary.outputStream().use { out ->
                    if (!bitmap.compress(if (format == ExportFormat.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, config.jpegQuality, out)) {
                        fail(ErrorCode.EXPORT, "Image encoder failed")
                    }
                }
                checked.check()
                Files.move(temporary.toPath(), destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temporary.delete()
            }
            page
        } finally {
            bitmap.recycle()
        }
    }

    /** The caller owns the returned bitmap. Uses the same pixels and limits as file export. */
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    fun renderPreview(source: File, edits: Edits, config: ScanConfig, cancellation: Cancellation): Bitmap =
        nativeWork(cancellation) { checked -> renderPage(source, edits, config, checked).first }

    private fun renderPage(source: File, edits: Edits, config: ScanConfig, checked: Cancellation): Pair<Bitmap, ExportedPage> {
        Geometry.requireValid(edits.corners)
        val info = metadata(source, config)
        Mats().use { mats ->
            // Small maxOutputDimension values are used for previews. Decode at up to 2x their
            // edge for crop headroom; full-size exports decode to their requested edge.
            val decodeEdge = if (config.maxOutputDimension <= PREVIEW_EDGE) {
                minOf(RENDER_EDGE, maxOf(1024, config.maxOutputDimension * 2))
            } else config.maxOutputDimension
            val memoryPixelLimit = config.maxWorkingBytes / ESTIMATED_WORKING_BYTES_PER_PIXEL
            val renderPixelLimit = minOf(config.maxRenderPixels, memoryPixelLimit)
            val decodePixelLimit = minOf(renderPixelLimit, decodeEdge.toLong() * decodeEdge)
            val upright = decode(source, info, decodeEdge, decodePixelLimit, mats, checked, exactSampling = true)
            checked.check()
            val warped = perspective(upright, edits.corners, config.maxOutputDimension, renderPixelLimit, mats)
            if (warped !== upright) upright.release()
            val automatic = if (edits.preset == Preset.AUTO) AutoEnhancement.recommend(warped, checked) else null
            val rotated = when (Math.floorMod(edits.rotationQuarterTurns, 4)) {
                1 -> mats.mat().also { Core.rotate(warped, it, Core.ROTATE_90_CLOCKWISE) }
                2 -> mats.mat().also { Core.rotate(warped, it, Core.ROTATE_180) }
                3 -> mats.mat().also { Core.rotate(warped, it, Core.ROTATE_90_COUNTERCLOCKWISE) }
                else -> warped
            }
            if (rotated !== warped) warped.release()
            checked.check()
            val result = enhance(rotated, edits, mats, checked, automatic)
            if (result !== rotated) rotated.release()
            checked.check()
            val bitmap = Bitmap.createBitmap(result.cols(), result.rows(), Bitmap.Config.ARGB_8888)
            try {
                Utils.matToBitmap(result, bitmap)
                checked.check()
                val sourceLimited = info.width.toLong() * info.height > decodePixelLimit || maxOf(info.width, info.height) > decodeEdge
                val outputLimited = maxOf(bitmap.width, bitmap.height) >= config.maxOutputDimension ||
                    bitmap.width.toLong() * bitmap.height >= (renderPixelLimit * .995).toLong()
                return bitmap to ExportedPage(bitmap.width, bitmap.height,
                    if (sourceLimited || outputLimited) listOf("Image resolution was limited by the preview or output size setting.") else emptyList())
            } catch (failure: Throwable) {
                bitmap.recycle()
                throw failure
            }
        }
    }

    private data class Metadata(val width: Int, val height: Int, val orientation: Int, val mimeType: String?)

    /** Rotation can swap the dimensions but leaves the longest edge unchanged. */
    internal fun inspectForDetection(file: File, config: ScanConfig): Pair<Int, Matrix> =
        readHeader(file, config) { bounds, exif ->
            maxOf(bounds.outWidth, bounds.outHeight) to exif.uprightMatrix()
        }

    private fun metadata(file: File, config: ScanConfig): Metadata =
        readHeader(file, config) { bounds, exif ->
            val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            Metadata(bounds.outWidth, bounds.outHeight, if (orientation in 1..8) orientation else 1, bounds.outMimeType)
        }

    private inline fun <T> readHeader(file: File, config: ScanConfig, read: (BitmapFactory.Options, ExifInterface) -> T): T {
        if (!file.isFile || !file.canRead()) fail(ErrorCode.INVALID_IMAGE, "Image cannot be read")
        if (file.length() > 128L * 1024 * 1024) fail(ErrorCode.RESOURCE_LIMIT, "Encoded image exceeds 128 MB")
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        val w = options.outWidth
        val h = options.outHeight
        if (w < 2 || h < 2) fail(ErrorCode.INVALID_IMAGE, "Unsupported or damaged image")
        if (w.toLong() * h > config.maxInputPixels || maxOf(w, h) > 100_000) fail(ErrorCode.RESOURCE_LIMIT, "Image exceeds the configured input pixel limit")
        return try {
            read(options, ExifInterface(file))
        } catch (e: IOException) { fail(ErrorCode.INVALID_IMAGE, "Image metadata cannot be read", e) }
    }

    /** Both dimensions and pixel count are bounded using metadata BEFORE pixel decoding. */
    private fun decode(file: File, info: Metadata, maxEdge: Int, maxPixels: Long, mats: Mats,
        cancellation: Cancellation, exactSampling: Boolean = false): Mat {
        val targetScale = minOf(1.0, maxEdge.toDouble() / maxOf(info.width, info.height),
            sqrt(maxPixels.toDouble() / (info.width.toLong() * info.height)))
        val targetWidth = maxOf(2, floor(info.width * targetScale).toInt())
        val targetHeight = maxOf(2, floor(info.height * targetScale).toInt())
        cancellation.check()
        // ImageDecoder provides exact target sizing for the camera's JPEG path. Other formats
        // retain BitmapFactory plus explicit EXIF transforms for consistent orientation behavior.
        val imageDecoderUsed = exactSampling && Build.VERSION.SDK_INT >= 28 &&
            info.mimeType.equals("image/jpeg", ignoreCase = true)
        val bitmap = if (imageDecoderUsed) {
            try {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = false
                    if (targetScale < 1.0) {
                        if (info.orientation in 5..8) decoder.setTargetSize(targetHeight, targetWidth)
                        else decoder.setTargetSize(targetWidth, targetHeight)
                    }
                }
            } catch (error: IOException) {
                fail(ErrorCode.INVALID_IMAGE, "Image decoding failed", error)
            } catch (error: IllegalArgumentException) {
                fail(ErrorCode.INVALID_IMAGE, "Image decoding failed", error)
            }
        } else {
            // Android 26-27 only offer power-of-two sampling. Round up the requested sample
            // factor conservatively; newer Android versions use ImageDecoder's exact target.
            var sample = 1
            while (ceil(info.width.toDouble() / sample) > maxEdge ||
                ceil(info.height.toDouble() / sample) > maxEdge ||
                ceil(info.width.toDouble() / sample) * ceil(info.height.toDouble() / sample) > maxPixels) sample *= 2
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }) ?: fail(ErrorCode.INVALID_IMAGE, "Image decoding failed")
        }
        try {
            if (maxOf(bitmap.width, bitmap.height) > maxEdge || bitmap.width.toLong() * bitmap.height > maxPixels) {
                fail(ErrorCode.RESOURCE_LIMIT, "Decoder returned an unexpectedly large image")
            }
            if (bitmap.width < 2 || bitmap.height < 2) fail(ErrorCode.INVALID_IMAGE, "Decoded image is too small")
            cancellation.check()
            val rgba = mats.mat()
            // Release the Java heap bitmap as soon as its pixels have crossed into native
            // memory. Holding both through color conversion and orientation needlessly raises
            // the peak for high-resolution camera captures.
            try { Utils.bitmapToMat(bitmap, rgba) } finally { bitmap.recycle() }
            val rgb = mats.mat()
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            if (imageDecoderUsed || info.orientation == ExifInterface.ORIENTATION_NORMAL) {
                rgba.release()
                return rgb
            }
            val upright = mats.mat()
            when (info.orientation) {
                2 -> Core.flip(rgb, upright, 1)
                3 -> Core.rotate(rgb, upright, Core.ROTATE_180)
                4 -> Core.flip(rgb, upright, 0)
                5 -> Core.transpose(rgb, upright)
                6 -> Core.rotate(rgb, upright, Core.ROTATE_90_CLOCKWISE)
                7 -> { Core.transpose(rgb, upright); Core.flip(upright, upright, -1) }
                8 -> Core.rotate(rgb, upright, Core.ROTATE_90_COUNTERCLOCKWISE)
                else -> rgb.copyTo(upright)
            }
            rgba.release()
            rgb.release()
            return upright
        } finally { if (!bitmap.isRecycled) bitmap.recycle() }
    }

    private fun perspective(source: Mat, quad: Quad, maxDimension: Int, maxPixels: Long, mats: Mats): Mat {
        if (quad == Quad.FULL) {
            val scale = minOf(1.0, maxDimension / maxOf(source.cols(), source.rows()).toDouble(),
                sqrt(maxPixels.toDouble() / source.total()))
            if (scale >= 1.0) return source
            val output = mats.mat()
            Imgproc.resize(source, output,
                Size(maxOf(2, floor(source.cols() * scale).toInt()).toDouble(), maxOf(2, floor(source.rows() * scale).toInt()).toDouble()),
                0.0, 0.0, Imgproc.INTER_AREA)
            return output
        }
        val p = quad.points.map { CvPoint(it.x * (source.cols() - 1), it.y * (source.rows() - 1)) }
        fun length(a: Int, b: Int) = hypot(p[a].x - p[b].x, p[a].y - p[b].y)
        for (i in p.indices) {
            val a = p[i]; val b = p[(i + 1) % 4]; val c = p[(i + 2) % 4]
            val ab = length(i, (i + 1) % 4); val bc = length((i + 1) % 4, (i + 2) % 4)
            val sine = abs((b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)) / (ab * bc)
            if (ab < 2 || !sine.isFinite() || sine < 0.015) fail(ErrorCode.INVALID_GEOMETRY, "Crop is too small or nearly degenerate")
        }
        var width = maxOf(length(0, 1), length(3, 2)) + 1
        var height = maxOf(length(0, 3), length(1, 2)) + 1
        val ratio = PageAspect.estimate(quad, source.cols(), source.rows())
        // Preserve sampled detail, limit enlargement and apply both resource caps afterwards.
        if (ratio != null && ratio * height / width in 0.70..1.43) {
            if (ratio * height > width) width = ratio * height else height = width / ratio
        }
        val scale = minOf(1.0, maxDimension / maxOf(width, height), sqrt(maxPixels / (width * height)))
        val w = maxOf(2, floor(width * scale).toInt())
        val h = maxOf(2, floor(height * scale).toInt())
        val from = mats.keep(MatOfPoint2f()).apply { fromArray(*p.toTypedArray()) }
        val to = mats.keep(MatOfPoint2f()).apply { fromArray(CvPoint(0.0, 0.0), CvPoint((w - 1).toDouble(), 0.0), CvPoint((w - 1).toDouble(), (h - 1).toDouble()), CvPoint(0.0, (h - 1).toDouble())) }
        val transform = mats.keep(Imgproc.getPerspectiveTransform(from, to))
        if (!Core.checkRange(transform) || abs(Core.determinant(transform)) < 1e-10) fail(ErrorCode.INVALID_GEOMETRY, "Crop transform is singular")
        val output = mats.mat()
        Imgproc.warpPerspective(source, output, transform, Size(w.toDouble(), h.toDouble()), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE, Scalar.all(255.0))
        return output
    }

    private fun enhance(original: Mat, requested: Edits, mats: Mats, cancellation: Cancellation, automatic: EnhancementRecommendation?): Mat {
        val automaticIsNeutral = automatic == null || (automatic.preset == Preset.ORIGINAL &&
            automatic.brightness == 0.0 && automatic.contrast == 1.0 && automatic.illumination == 0.0 && automatic.paperCleanup == 0.0)
        if (automaticIsNeutral && (requested.preset == Preset.ORIGINAL || requested.preset == Preset.AUTO) &&
            requested.brightness == 0.0 && requested.contrast == 1.0 && requested.illumination == 0.0) return original
        val input=if(automatic!=null && automatic.paperCleanup>0.0) cleanPaper(original,automatic.paperCleanup,mats,cancellation) else original
        val edits=if(automatic==null) requested else requested.copy(preset=automatic.preset,
            brightness=(requested.brightness+automatic.brightness).coerceIn(-.25,.25),
            contrast=(requested.contrast*automatic.contrast).coerceIn(.75,1.5),
            illumination=(requested.illumination+automatic.illumination).coerceIn(0.0,.5))
        var color = input
        if (edits.illumination > 0) {
            val gray = mats.mat(); Imgproc.cvtColor(input, gray, Imgproc.COLOR_RGB2GRAY)
            val small = mats.mat()
            val scale = minOf(1.0, 128.0 / maxOf(input.cols(), input.rows()))
            Imgproc.resize(gray, small, Size(maxOf(2.0, input.cols() * scale), maxOf(2.0, input.rows() * scale)), 0.0, 0.0, Imgproc.INTER_AREA)
            val smooth = mats.mat(); Imgproc.GaussianBlur(small, smooth, Size(0.0, 0.0), 12.0)
            val background = mats.mat(); Imgproc.resize(smooth, background, input.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
            val correction = mats.mat()
            // Add a restrained common luminance offset to all channels; preserve hue and texture.
            background.convertTo(correction, CvType.CV_32F, -edits.illumination, Core.mean(smooth).`val`[0] * edits.illumination)
            color = mats.keep(input.clone())
            val rgbRow = ByteArray(input.cols() * 3)
            val offsets = FloatArray(input.cols())
            for (y in 0 until input.rows()) {
                if (y % 32 == 0) cancellation.check()
                input.get(y, 0, rgbRow)
                correction.get(y, 0, offsets)
                for (x in offsets.indices) for (channel in 0..2) {
                    val index = x * 3 + channel
                    rgbRow[index] = ((rgbRow[index].toInt() and 255) + offsets[x]).roundToInt().coerceIn(0, 255).toByte()
                }
                color.put(y, 0, rgbRow)
            }
            gray.release(); small.release(); smooth.release(); background.release(); correction.release()
        }
        cancellation.check()
        val adjusted = mats.mat()
        val contrast = edits.contrast * if (edits.preset == Preset.COLOR_DOCUMENT) 1.04 else 1.0
        color.convertTo(adjusted, CvType.CV_8U, contrast, 128.0 * (1 - contrast) + 255.0 * edits.brightness)
        if (color !== input) color.release()
        if (edits.preset != Preset.GRAYSCALE && edits.preset != Preset.BLACK_WHITE) return adjusted
        val gray = mats.mat(); Imgproc.cvtColor(adjusted, gray, Imgproc.COLOR_RGB2GRAY)
        if (edits.preset == Preset.GRAYSCALE) return gray
        val bw = mats.mat()
        val corrected = normalizePaperForThreshold(gray, mats, cancellation)
        val minEdge = minOf(gray.cols(), gray.rows())
        // Scale the neighborhood with the rendered page: a 31px window is too local on a
        // 4k page, where it follows letters instead of the paper's illumination field.
        val requestedBlock = maxOf(31, (minEdge * 0.018).roundToInt())
        val block = minOf(151, if (requestedBlock % 2 == 0) requestedBlock + 1 else requestedBlock)
        if (minEdge < 3) Imgproc.threshold(corrected, bw, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
        else Imgproc.adaptiveThreshold(corrected, bw, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
            Imgproc.THRESH_BINARY, minOf(block, if (minEdge % 2 == 0) minEdge - 1 else minEdge), 7.0)
        corrected.release()
        return bw
    }

    /**
     * Flatten only broad paper shading before binarization. The bounded additive correction
     * preserves local ink contrast and avoids amplifying noise or clipping pale marks.
     */
    private fun normalizePaperForThreshold(gray: Mat, mats: Mats, cancellation: Cancellation): Mat {
        val scale = minOf(1.0, 256.0 / maxOf(gray.cols(), gray.rows()))
        val small = mats.mat()
        Imgproc.resize(gray, small, Size(maxOf(2.0, gray.cols() * scale), maxOf(2.0, gray.rows() * scale)),
            0.0, 0.0, Imgproc.INTER_AREA)
        Imgproc.GaussianBlur(small, small, Size(0.0, 0.0), 10.0)
        val background = mats.mat()
        Imgproc.resize(small, background, gray.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
        val normalized = mats.keep(Mat(gray.rows(), gray.cols(), CvType.CV_8UC1))
        val sourceRow = ByteArray(gray.cols())
        val backgroundRow = ByteArray(gray.cols())
        for (y in 0 until gray.rows()) {
            if (y % 32 == 0) cancellation.check()
            gray.get(y, 0, sourceRow)
            background.get(y, 0, backgroundRow)
            for (x in sourceRow.indices) {
                val source = sourceRow[x].toInt() and 255
                val paper = backgroundRow[x].toInt() and 255
                val lift = ((238 - paper) * 0.70).roundToInt().coerceIn(-8, 22)
                sourceRow[x] = (source + lift).coerceIn(0, 255).toByte()
            }
            normalized.put(y, 0, sourceRow)
        }
        small.release()
        background.release()
        return normalized
    }

    /** Estimate paper color at low resolution; normalize illumination while preserving dark ink. */
    private fun cleanPaper(input: Mat, strength: Double, mats: Mats, cancellation: Cancellation): Mat {
        val small=mats.mat(); val scale=minOf(1.0,192.0/maxOf(input.cols(),input.rows()))
        Imgproc.resize(input,small,Size(maxOf(2.0,floor(input.cols()*scale)),maxOf(2.0,floor(input.rows()*scale))),0.0,0.0,Imgproc.INTER_AREA)
        val kernel=mats.keep(Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE,Size(7.0,7.0)))
        val paper=mats.mat(); Imgproc.morphologyEx(small,paper,Imgproc.MORPH_CLOSE,kernel)
        Imgproc.GaussianBlur(paper,paper,Size(0.0,0.0),1.2)
        preserveColoredMarks(paper)
        val background=mats.mat(); Imgproc.resize(paper,background,input.size(),0.0,0.0,Imgproc.INTER_LINEAR)
        val result=mats.mat().apply { create(input.rows(), input.cols(), input.type()) }; val row=ByteArray(input.cols()*3); val levels=ByteArray(row.size)
        val corrected=DoubleArray(3)
        for(y in 0 until input.rows()) {
            if(y%32==0) cancellation.check()
            input.get(y,0,row); background.get(y,0,levels)
            for(x in 0 until input.cols()) {
                val offset=x*3
                // Divide by each local paper channel: illumination and paper cast are
                // corrected without adding the same brightness to dark ink.
                for(c in 0..2) {
                    val paperLevel=(levels[offset+c].toInt() and 255).coerceAtLeast(100)
                    corrected[c]=((row[offset+c].toInt() and 255)*252.0/paperLevel).coerceIn(0.0,255.0)
                }
                val luminance=corrected[0]*.299+corrected[1]*.587+corrected[2]*.114
                val deficit=(252.0-luminance).coerceAtLeast(0.0)
                val chroma = maxOf(corrected[0], corrected[1], corrected[2]) -
                    minOf(corrected[0], corrected[1], corrected[2])
                val neutralWeight=((24.0-chroma)/12.0).coerceIn(0.0,1.0)
                // A smaller paper neighborhood follows edge shadows and broad stains.
                // Smoothly suppress only near-paper neutral marks, fading out before
                // pale foreground writing; avoid a hard threshold around thin strokes.
                val paperDistance=((deficit-12.0)/28.0).coerceIn(0.0,1.0)
                val paperWeight=1.0-paperDistance*paperDistance*(3.0-2.0*paperDistance)
                val shoulder=deficit*paperWeight*neutralWeight*minOf(.99,strength+.32)
                // Darken clear ink gradually; near-paper tonal detail stays continuous.
                val inkGain = 1.0 - 0.55 * (deficit/252.0) * ((deficit-32.0)/46.0).coerceIn(0.0,1.0)
                for(c in 0..2) {
                    row[offset+c]=(corrected[c]*inkGain+shoulder)
                        .roundToInt().coerceIn(0,255).toByte()
                }
            }
            result.put(y,0,row)
        }
        small.release(); paper.release(); kernel.release(); background.release()
        return result
    }

    /** A highlighter can fill the local paper window. Keep its color out of the illumination
     * estimate when it differs markedly from the page's typical red/green and blue/green cast.
     */
    private fun preserveColoredMarks(field: Mat) {
        val pixels = ByteArray(field.rows() * field.cols() * 3)
        field.get(0, 0, pixels)
        fun medianDifference(channel: Int): Int {
            val histogram = IntArray(511)
            for (i in pixels.indices step 3) {
                val difference = (pixels[i+channel].toInt() and 255) - (pixels[i+1].toInt() and 255)
                histogram[255+difference]++
            }
            var sum = 0
            for (i in histogram.indices) {
                sum += histogram[i]
                if (sum*2 >= pixels.size/3) return i-255
            }
            return 0
        }
        val redCast = medianDifference(0)
        val blueCast = medianDifference(2)
        for (i in pixels.indices step 3) {
            val red = pixels[i].toInt() and 255
            val green = pixels[i+1].toInt() and 255
            val blue = pixels[i+2].toInt() and 255
            val departure = maxOf(abs(red-green-redCast), abs(blue-green-blueCast))
            val weight = ((departure-24)/24.0).coerceIn(0.0,1.0)
            if (weight == 0.0) continue
            val light = maxOf(red-redCast, green, blue-blueCast)
            pixels[i] = (red + weight*(light+redCast-red)).roundToInt().coerceIn(0,255).toByte()
            pixels[i+1] = (green + weight*(light-green)).roundToInt().coerceIn(0,255).toByte()
            pixels[i+2] = (blue + weight*(light+blueCast-blue)).roundToInt().coerceIn(0,255).toByte()
        }
        field.put(0, 0, pixels)
    }

    // Decoded files supply RGB. Bitmap frames can keep their fourth channel throughout detection.
    private fun detectMat(image: Mat, mats: Mats, cancellation: Cancellation, prediction: Pair<Quad?, Double>? = null): Detection {
        val gray = mats.mat()
        Imgproc.cvtColor(image, gray, if (image.channels() == 4) Imgproc.COLOR_RGBA2GRAY else Imgproc.COLOR_RGB2GRAY)
        val signature = mats.mat(); Imgproc.resize(gray, signature, Size(8.0, 8.0), 0.0, 0.0, Imgproc.INTER_AREA)
        val pixels = ByteArray(64); signature.get(0, 0, pixels)
        val scene = pixels.map { (it.toInt() and 255) / 255.0 }
        cancellation.check()
        val luminance = ByteArray(gray.rows() * gray.cols())
        gray.get(0, 0, luminance)
        // Only the chosen outline needs the expensive perspective warp and tile analysis.
        fun measure(candidate: Quad?, confidence: Double): Detection {
            val (outline, score) = PageEdges.select(prediction, candidate, confidence, luminance, gray.cols(), gray.rows())
            cancellation.check()
            val quality = outline?.let { documentQuality(gray, it, mats, cancellation) }
            return Detection(outline, score, quality?.brightness ?: (Core.mean(gray).`val`[0] / 255.0).coerceIn(0.0, 1.0),
                quality?.sharpness ?: wholeFrameSharpness(gray, mats), scene, quality?.informativeTiles)
        }
        val seed = prediction?.first
        if (seed != null) {
            val snapped = PageEdges.snap(seed, luminance, gray.cols(), gray.rows())
            if (snapped != null && sideEvidence(snapped, luminance, gray.cols(), gray.rows()) != null) {
                return measure(snapped, 0.86)
            }
        }
        val blurred = mats.mat(); Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
        val edges = mats.mat()
        val kernel = mats.keep(Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0)))
        // Only segmentation closes thin ink cuts; edge proposals retain the smaller kernel.
        val segmentationKernel = mats.keep(Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(7.0, 7.0)))
        val hierarchy = mats.mat()
        var best: Quad? = null
        var confidence = 0.0
        var localContrast: Mat? = null
        var localPixels: ByteArray? = null
        // Always compare both raw-edge thresholds before accepting an interior text box.
        // Normalized illumination proposals remain miss-only fallbacks.
        var recoveredPanel = false
        for (pass in OutlinePass.entries) {
            val panel = best
            var evidence = luminance
            cancellation.check()
            when (pass) {
                OutlinePass.EDGES -> Imgproc.Canny(blurred, edges, 35.0, 110.0)
                OutlinePass.FAINT_EDGES -> Imgproc.Canny(blurred, edges, 6.0, 20.0)
                OutlinePass.SATURATION -> {
                    val hsv = mats.mat()
                    val saturation = mats.mat()
                    // OpenCV accepts both RGB and RGBA here and ignores alpha.
                    Imgproc.cvtColor(image, hsv, Imgproc.COLOR_RGB2HSV)
                    Core.extractChannel(hsv, saturation, 1)
                    hsv.release()
                    // A channel with this little range cannot pass sideEvidence.
                    val range = Core.minMaxLoc(saturation)
                    if (range.maxVal - range.minVal < MIN_SIDE_CONTRAST) continue
                    evidence=ByteArray(gray.rows()*gray.cols()).also {saturation.get(0,0,it)}
                    val smooth = mats.mat()
                    Imgproc.GaussianBlur(saturation,smooth,Size(5.0,5.0),0.0)
                    Imgproc.Canny(smooth,edges,12.0,40.0)
                }
                OutlinePass.COLOR_PANEL -> {
                    if (panel == null) continue
                    val channel = panelColorChannel(image, panel, mats) ?: continue
                    evidence = ByteArray(luminance.size).also { channel.get(0, 0, it) }
                    Imgproc.GaussianBlur(channel, channel, Size(5.0, 5.0), 0.0)
                    Imgproc.threshold(channel, edges, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
                }
                OutlinePass.COLOR_BACKDROP -> {
                    if (panel == null) continue
                    if (recoveredPanel) break
                    val (distance, threshold) = backdropDifference(image, mats) ?: break
                    evidence = ByteArray(luminance.size).also { distance.get(0, 0, it) }
                    Imgproc.GaussianBlur(distance, distance, Size(5.0, 5.0), 0.0)
                    Imgproc.threshold(distance, edges, threshold, 255.0, Imgproc.THRESH_BINARY)
                }
                OutlinePass.THRESHOLD -> Imgproc.threshold(blurred, edges, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
                OutlinePass.LOCAL_EDGES, OutlinePass.SHADOW_EDGES -> {
                    // Keep the broad field first. The smaller field follows steeper
                    // shadows, but can also follow JPEG blocks near a weak edge.
                    val shadow = pass == OutlinePass.SHADOW_EDGES
                    val normalized = normalizeIllumination(gray, mats, if (shadow) 3.0 else 10.0)
                    localContrast = normalized
                    val samples = localPixels ?: ByteArray(luminance.size).also { localPixels = it }
                    normalized.get(0, 0, samples)
                    // Both passes still require a jump in the original pixels on every side.
                    if (shadow) Imgproc.Canny(normalized, edges, 5.0, 12.0, 3, true)
                    else Imgproc.Canny(normalized, edges, 4.0, 12.0)
                }
                OutlinePass.LOCAL_THRESHOLD -> Imgproc.threshold(localContrast!!,edges,0.0,255.0,Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
            }
            Imgproc.morphologyEx(edges, edges, Imgproc.MORPH_CLOSE, if (pass.segmented) segmentationKernel else kernel)
            val contours = ArrayList<MatOfPoint>()
            try {
                // Dense boundary points support fitting actual side lines instead of rounded corners.
                Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_NONE)
                // Cache area once: comparator callbacks otherwise repeatedly cross JNI in clutter.
                val proposals=contours.map { it to abs(Imgproc.contourArea(it)) }
                    .filter { it.second >= gray.total()*0.015 && it.second <= gray.total()*0.995 }
                    .sortedByDescending { it.second }.take(120)
                for ((contour,area) in proposals) {
                    cancellation.check()
                    val boundary = contour.toArray()
                    val curve = MatOfPoint2f()
                    var approximation: MatOfPoint2f? = null
                    var polygon: MatOfPoint? = null
                    var hullIndices: MatOfInt? = null
                    try {
                        val approx = MatOfPoint2f().also { approximation = it }
                        val poly = MatOfPoint().also { polygon = it }
                        val indices=MatOfInt().also { hullIndices=it }
                        Imgproc.convexHull(contour,indices)
                        // A hull bridges ink notches only as a proposal. Fitting and side evidence
                        // still use the original observed contour and untouched grayscale pixels.
                        val hull=indices.toArray().map { boundary[it] }.toTypedArray()
                        var supported=false
                        for (proposal in listOf(boundary,hull)) {
                            curve.fromArray(*proposal)
                            val perimeter = Imgproc.arcLength(curve, true)
                            for (tolerance in doubleArrayOf(0.012, 0.022, 0.035)) {
                                Imgproc.approxPolyDP(curve, approx, perimeter * tolerance, true)
                                val inferred = approx.total() == 5L && proposal === hull
                                val points = when {
                                    approx.total() == 4L -> approx.toArray()
                                    inferred -> PageEdges.completeCorner(approx.toArray()) ?: continue
                                    else -> continue
                                }
                                poly.fromArray(*points)
                                if (!Imgproc.isContourConvex(poly)) continue
                                val initial = ordered(points, gray.cols(), gray.rows())
                                if (!Geometry.valid(initial, 0.015)) continue
                                val quad = refineSides(initial, boundary, gray.cols(), gray.rows()) ?: continue
                                if (!Geometry.valid(quad, 0.015)) continue
                                // Clipped pages have no observed fourth edge and require manual corners.
                                if (quad.points.any { it.x * (gray.cols()-1) < 2 || it.y * (gray.rows()-1) < 2 ||
                                        it.x * (gray.cols()-1) > gray.cols()-3 || it.y * (gray.rows()-1) > gray.rows()-3 }) continue
                                val qArea = Geometry.area(quad)
                                val solidity = (area / (qArea * (gray.cols()-1) * (gray.rows()-1))).coerceIn(0.0, 1.0)
                                if (solidity < 0.86) continue
                                val edgeQuality = sideEvidence(quad, evidence, gray.cols(), gray.rows(),
                                    if (pass.normalized) localPixels else null) ?: continue
                                if ((inferred || qArea > 0.96) && edgeQuality < 0.80) continue
                                val angles = quad.points.indices.map { i ->
                                    val a = quad.points[(i+3)%4]; val b = quad.points[i]; val c = quad.points[(i+1)%4]
                                    val ux = (a.x-b.x)*gray.cols(); val uy = (a.y-b.y)*gray.rows()
                                    val vx = (c.x-b.x)*gray.cols(); val vy = (c.y-b.y)*gray.rows()
                                    1 - abs((ux*vx+uy*vy)/(hypot(ux,uy)*hypot(vx,vy))).coerceIn(0.0,1.0)
                                }
                                if (angles.min() < 0.12) continue
                                // Geometry alone never earns high confidence; all four measured sides matter.
                                val score = (0.25 + 0.20*solidity + 0.18*angles.average() +
                                    0.22*edgeQuality + 0.15*minOf(1.0,qArea/0.5)).coerceIn(0.0,if (pass == OutlinePass.EDGES || pass == OutlinePass.FAINT_EDGES) .94 else .86)
                                val previous=best
                                fun encloses(outer: Quad, inner: Quad): Boolean = inner.points.all { p ->
                                    outer.points.indices.all { i ->
                                        val a=outer.points[i]; val b=outer.points[(i+1)%4]
                                        (b.x-a.x)*(p.y-a.y)-(b.y-a.y)*(p.x-a.x) >= -0.001
                                    }
                                }
                                val preferOuter = !pass.segmented && !pass.normalized && previous != null && score >= .75 &&
                                    qArea > Geometry.area(previous)*1.5 && encloses(quad, previous)
                                val keepOuter = !pass.segmented && !pass.normalized && previous != null && confidence >= .75 &&
                                    Geometry.area(previous) > qArea*1.5 && encloses(previous, quad)
                                if (pass == OutlinePass.COLOR_PANEL || pass == OutlinePass.COLOR_BACKDROP) {
                                    // A panel that runs to the card edges shares part of its outline.
                                    // A larger rectangle surrounding the whole card could be the desk.
                                    if (panel == null || score < .75 || qArea <= Geometry.area(panel)*1.15 ||
                                        qArea <= Geometry.area(previous ?: panel)) continue
                                    // A neutral number field may sit entirely inside colored stock.
                                    // Only expand it on independent, uniform-backdrop evidence.
                                    if (!continuesPanel(quad, panel) &&
                                        !(pass == OutlinePass.COLOR_BACKDROP && encloses(quad, panel) &&
                                            cardWithInsetField(quad, panel, gray.cols(), gray.rows()))) continue
                                    confidence = score
                                    best = quad
                                    recoveredPanel = true
                                } else if (preferOuter || (!keepOuter && score > confidence)) {
                                    confidence = score
                                    best = quad
                                }
                                supported=true
                                break
                            }
                            if (supported) break
                        }
                    } finally { hullIndices?.release(); polygon?.release(); approximation?.release(); curve.release() }
                }
            } finally { contours.forEach { it.release() } }
            // Supported edge or threshold candidates stop before additional fallbacks, avoiding
            // corrected illumination fragments displacing an already accepted document.
            if (best != null && (pass == OutlinePass.COLOR_BACKDROP || pass == OutlinePass.THRESHOLD || pass.normalized)) break
        }
        cancellation.check()
        return measure(best, confidence)
    }

    private enum class OutlinePass(val segmented: Boolean = false, val normalized: Boolean = false) {
        EDGES, FAINT_EDGES, SATURATION, COLOR_PANEL(segmented = true), COLOR_BACKDROP(segmented = true), THRESHOLD(segmented = true),
        LOCAL_EDGES(normalized = true), LOCAL_THRESHOLD(segmented = true, normalized = true),
        SHADOW_EDGES(normalized = true)
    }

    private fun cardWithInsetField(outer: Quad, field: Quad, width: Int, height: Int): Boolean {
        fun side(q: Quad, i: Int): Double {
            val a = q.points[i]
            val b = q.points[(i + 1) % 4]
            return hypot((a.x - b.x) * width, (a.y - b.y) * height)
        }
        val long = if (side(outer, 0) > side(outer, 1)) 0 else 1
        val short = 1 - long
        if (side(outer, long) / side(outer, short) !in 1.35..1.85) return false
        for (i in 0..3) {
            val fraction = side(field, i) / side(outer, i)
            if (fraction !in (if (i % 2 == long) 0.65..0.95 else 0.1..0.4)) return false
            val a = outer.points[i]
            val b = outer.points[(i + 1) % 4]
            val c = field.points[i]
            val d = field.points[(i + 1) % 4]
            val cross = (b.x - a.x) * (d.y - c.y) - (b.y - a.y) * (d.x - c.x)
            if (abs(cross) * width * height > 0.15 * side(outer, i) * side(field, i)) return false
        }
        return true
    }

    private fun continuesPanel(outer: Quad, panel: Quad): Boolean {
        val sides = outer.points
        val panelCorners = panel.points
        var sharedSides = 0
        for (i in sides.indices) {
            val a = sides[i]
            val b = sides[(i+1)%4]
            val dx = b.x-a.x
            val dy = b.y-a.y
            val tolerance = 0.008 * hypot(dx, dy)
            var onSide = 0
            for (corner in panelCorners) {
                val cross = dx*(corner.y-a.y) - dy*(corner.x-a.x)
                if (cross < -tolerance) return false
                if (cross <= tolerance) onSide++
            }
            if (onSide >= 2) sharedSides++
        }
        return sharedSides >= 2
    }

    /** Project RGB onto the dominant color difference inside a potential printed panel.
     * A lighter stock of the same hue can then form one region with that panel.
     */
    private fun panelColorChannel(image: Mat, quad: Quad, mats: Mats): Mat? {
        val corners = quad.points
        val samples = Array(3) { IntArray(9) }
        for (i in 0 until 9) {
            val u = (i % 3 + 0.5) / 3
            val v = (i / 3 + 0.5) / 3
            val weights = doubleArrayOf((1-u)*(1-v), u*(1-v), u*v, (1-u)*v)
            val x = corners.indices.sumOf { corners[it].x * weights[it] }
            val y = corners.indices.sumOf { corners[it].y * weights[it] }
            val pixel = image.get((y*(image.rows()-1)).roundToInt(), (x*(image.cols()-1)).roundToInt())
            for (c in 0..2) samples[c][i] = pixel[c].toInt()
        }
        val median = samples.map { it.sort(); it[4] }
        val high = median.indices.maxBy { median[it] }
        val low = median.indices.minBy { median[it] }
        if (median[high] - median[low] < 28) return null
        val projection = mats.mat()
        val lower = mats.mat()
        Core.extractChannel(image, projection, high)
        Core.extractChannel(image, lower, low)
        Core.addWeighted(projection, 0.5, lower, -0.5, 128.0, projection)
        lower.release()
        return projection
    }

    /** A dark and a light panel can straddle the desk brightness while both differ from
     * the desk's color. Use the frame perimeter only when it gives a consistent background.
     */
    private fun backdropDifference(image: Mat, mats: Mats): Pair<Mat, Double>? {
        val thumbnail = mats.mat()
        Imgproc.resize(image, thumbnail, Size(32.0, 32.0), 0.0, 0.0, Imgproc.INTER_AREA)
        val channels = thumbnail.channels()
        val pixels = ByteArray(32*32*channels)
        thumbnail.get(0, 0, pixels)
        val border = (1..30).flatMap { i -> listOf(32+i, 30*32+i, i*32+1, i*32+30) }
        fun value(index: Int, channel: Int) = pixels[channels*index+channel].toInt() and 255
        val center = IntArray(3) { c -> border.map { value(it,c) }.sorted()[border.size/2] }
        val spread = border.map { i -> (0..2).maxOf { c -> abs(value(i,c)-center[c]) } }.sorted()
        val deviation = spread[spread.size*9/10]
        if (deviation > 24) return null
        // Accumulate only the three color distances, one plane at a time.
        val distance = mats.mat()
        val channel = mats.mat()
        for (c in 0..2) {
            val plane = if (c == 0) distance else channel
            Core.extractChannel(image, plane, c)
            Core.absdiff(plane, Scalar(center[c].toDouble()), plane)
            if (c > 0) Core.max(distance, plane, distance)
        }
        channel.release()
        return distance to maxOf(8.0, deviation + 6.0)
    }

    private fun wholeFrameSharpness(gray:Mat,mats:Mats):Double {
        val laplacian=mats.mat(); val mean=mats.keep(MatOfDouble()); val deviation=mats.keep(MatOfDouble())
        Imgproc.Laplacian(gray,laplacian,CvType.CV_16S)
        Core.meanStdDev(laplacian,mean,deviation)
        return deviation.toArray()[0].pow(2).coerceAtLeast(0.0).also { laplacian.release() }
    }

    /** Fixed 512px document sampling excludes paper edges, shadows outside it and background texture. */
    private fun documentQuality(gray: Mat, corners: Quad, mats: Mats, cancellation: Cancellation): DocumentQuality {
        cancellation.check()
        val p=corners.points.map { CvPoint(it.x*(gray.cols()-1),it.y*(gray.rows()-1)) }
        fun length(a:Int,b:Int)=hypot(p[a].x-p[b].x,p[a].y-p[b].y)
        val width=maxOf(length(0,1),length(3,2))
        val height=maxOf(length(0,3),length(1,2))
        if (minOf(width,height)<2) fail(ErrorCode.INVALID_GEOMETRY,"Document is too small to assess")
        val scale=512.0/maxOf(width,height)
        val w=maxOf(16,(width*scale).roundToInt()); val h=maxOf(16,(height*scale).roundToInt())
        val from=mats.keep(MatOfPoint2f(*p.toTypedArray()))
        val to=mats.keep(MatOfPoint2f(CvPoint(0.0,0.0),CvPoint((w-1).toDouble(),0.0),CvPoint((w-1).toDouble(),(h-1).toDouble()),CvPoint(0.0,(h-1).toDouble())))
        val transform=mats.keep(Imgproc.getPerspectiveTransform(from,to))
        if (!Core.checkRange(transform) || abs(Core.determinant(transform))<1e-10) fail(ErrorCode.INVALID_GEOMETRY,"Quality transform is singular")
        val document=mats.mat()
        Imgproc.warpPerspective(gray,document,transform,Size(w.toDouble(),h.toDouble()),Imgproc.INTER_LINEAR,Core.BORDER_REPLICATE)
        val marginX=maxOf(2,(w*.08).roundToInt()); val marginY=maxOf(2,(h*.08).roundToInt())
        val scores=ArrayList<Double>(9); val informative=ArrayList<Double>(9)
        var luminance=0.0
        val mean=mats.keep(MatOfDouble()); val deviation=mats.keep(MatOfDouble())
        // Filter the shared document ROI once. OpenCV reads the parent image at ROI edges,
        // just as it does for individual tiles. A 3x3 Laplacian of 8-bit pixels fits in 16 bits.
        val region = mats.keep(document.submat(marginY, h - marginY, marginX, w - marginX))
        val detailPixels = mats.mat()
        val laplacian = mats.mat()
        Imgproc.GaussianBlur(region, detailPixels, Size(0.0, 0.0), 10.0)
        Core.absdiff(region, detailPixels, detailPixels)
        cancellation.check()
        Imgproc.Laplacian(region, laplacian, CvType.CV_16S)
        val regionWidth = w - 2 * marginX
        val regionHeight = h - 2 * marginY
        for (row in 0..2) for (col in 0..2) {
            cancellation.check()
            val left = regionWidth * col / 3
            val right = regionWidth * (col + 1) / 3
            val top = regionHeight * row / 3
            val bottom = regionHeight * (row + 1) / 3
            val tile = mats.keep(region.submat(top, bottom, left, right))
            Core.meanStdDev(tile, mean, deviation)
            luminance += mean.toArray()[0] / 255.0
            val detail = deviation.toArray()[0]
            val residual = mats.keep(detailPixels.submat(top, bottom, left, right))
            val localDetail = Core.mean(residual).`val`[0]
            // Exclude each tile's one-pixel border from the sharpness score.
            val interior = mats.keep(laplacian.submat(top + 1, bottom - 1, left + 1, right - 1))
            Core.meanStdDev(interior, mean, deviation)
            val score = deviation.toArray()[0].pow(2).coerceAtLeast(0.0)
            scores.add(score)
            if (detail >= 8.0 && localDetail >= 3.0) informative.add(score)
        }
        // Ignore blank tiles rather than treating blank margins as blur; one detailed tile can
        // describe a sparse receipt, while informativeTiles lets callers avoid blank-paper rejection.
        val selected=if(informative.isEmpty()) scores else informative
        val sorted=selected.sorted()
        val score=sorted[((sorted.size-1)*.75).roundToInt()]
        return DocumentQuality(score,(luminance/9).coerceIn(0.0,1.0),informative.size)
    }

    /** Candidate-only shading correction. Never changes the original or scene-quality measures. */
    private fun normalizeIllumination(gray: Mat, mats: Mats, sigma: Double): Mat {
        val small=mats.mat(); val field=mats.mat()
        val output=mats.mat()
        try {
            val scale=minOf(1.0,160.0/maxOf(gray.cols(),gray.rows()))
            Imgproc.resize(gray,small,Size(maxOf(2.0,gray.cols()*scale),maxOf(2.0,gray.rows()*scale)),0.0,0.0,Imgproc.INTER_AREA)
            Imgproc.GaussianBlur(small, small, Size(0.0, 0.0), sigma)
            Imgproc.resize(small,field,gray.size(),0.0,0.0,Imgproc.INTER_LINEAR)
            // Bound amplification in near-black areas; darkness cannot create missing evidence.
            Core.max(field,Scalar(24.0),field)
            // Both inputs are 8-bit. OpenCV can scale and round directly into
            // the Canny input without three full-frame float buffers.
            Core.divide(gray, field, output, 128.0, CvType.CV_8U)
            Imgproc.GaussianBlur(output,output,Size(5.0,5.0),0.0)
            return output
        } finally { small.release(); field.release() }
    }

    /** Fit each observed straight side, excluding corner arcs, then intersect adjacent lines. */
    private fun refineSides(quad: Quad, boundary: Array<CvPoint>, width: Int, height: Int): Quad? {
        val p = quad.points.map { CvPoint(it.x*(width-1), it.y*(height-1)) }
        data class Line(val x: Double, val y: Double, val dx: Double, val dy: Double)
        val lines = p.indices.map { i ->
            val a=p[i]; val b=p[(i+1)%4]; val dx=b.x-a.x; val dy=b.y-a.y
            val length=hypot(dx,dy)
            if (length < 18) return null
            // Rounded ends of a narrow receipt can move by several pixels during
            // polygon approximation. Limit the extra search to the short ends.
            val adjacent = p[(i+2)%4]
            val nextLength = hypot(adjacent.x-b.x, adjacent.y-b.y)
            val window = if (nextLength > 5 * length) 7.0 else maxOf(3.0, length * 0.012)
            // Fit from moments relative to the first corner. This avoids allocating
            // a point list and rescanning it for every statistic on every proposal.
            var count = 0
            var sx = 0.0
            var sy = 0.0
            var sxx = 0.0
            var syy = 0.0
            var sxy = 0.0
            for (v in boundary) {
                val u = v.x - a.x
                val w = v.y - a.y
                val t = (u * dx + w * dy) / (length * length)
                if (t !in 0.08..0.92 || abs(u * dy - w * dx) > window * length) continue
                count++
                sx += u
                sy += w
                sxx += u * u
                syy += w * w
                sxy += u * w
            }
            if (count < maxOf(10, (length * 0.35).toInt())) return null
            val x = a.x + sx / count
            val y = a.y + sy / count
            val xx = sxx - sx * sx / count
            val yy = syy - sy * sy / count
            val xy = sxy - sx * sy / count
            val angle = 0.5 * atan2(2 * xy, xx - yy)
            val ux = cos(angle)
            val uy = sin(angle)
            val residual = sqrt(maxOf(0.0, (xx * uy * uy + yy * ux * ux - 2 * xy * ux * uy) / count))
            if (residual > 2.5) return null
            Line(x,y,ux,uy)
        }
        val refined=p.indices.map { i ->
            val a=lines[(i+3)%4]; val b=lines[i]
            val determinant=a.dx*b.dy-a.dy*b.dx
            if (abs(determinant)<0.08) return null
            val t=((b.x-a.x)*b.dy-(b.y-a.y)*b.dx)/determinant
            val x=a.x+t*a.dx; val y=a.y+t*a.dy
            if (!x.isFinite() || !y.isFinite() || hypot(x-p[i].x,y-p[i].y)>12 ||
                x !in 0.0..(width-1).toDouble() || y !in 0.0..(height-1).toDouble()) return null
            Point(x/(width-1),y/(height-1))
        }
        return Quad(refined[0],refined[1],refined[2],refined[3])
    }

    /** Reject polygons whose sides are merely implied by approximation, ink or image borders. */
    private fun sideEvidence(quad: Quad,pixels: ByteArray,width: Int,height: Int,normalized: ByteArray? = null): Double? {
        fun sample(x: Double,y: Double,data: ByteArray=pixels): Int? {
            val ix=x.roundToInt(); val iy=y.roundToInt()
            return if (ix in 0 until width && iy in 0 until height) data[iy*width+ix].toInt() and 255 else null
        }
        val qualities=quad.points.indices.map { i ->
            val a=quad.points[i]; val b=quad.points[(i+1)%4]
            val ax=a.x*(width-1); val ay=a.y*(height-1)
            val dx=(b.x-a.x)*(width-1); val dy=(b.y-a.y)*(height-1); val length=hypot(dx,dy)
            val nx=-dy/length; val ny=dx/length
            val rawJumps=ArrayList<Double>(32)
            val contrasts=(0 until 32).map { index ->
                val t=0.10+0.80*(index+0.5)/32; val x=ax+t*dx; val y=ay+t*dy
                val inside=sample(x+nx*5,y+ny*5) ?: return null
                val outside = sample(x-nx*5, y-ny*5)
                    ?: sample(x-nx*2, y-ny*2) ?: return null
                if (normalized==null) abs(inside-outside).toDouble() else {
                    val farInside=sample(x+nx*15,y+ny*15) ?: return null
                    val farOutside=sample(x-nx*15,y-ny*15) ?: return null
                    // Remove a local illumination slope using two outer intervals. A broad
                    // penumbra alone must not satisfy the contrast test for a sharp paper edge.
                    rawJumps.add(abs((inside-outside)-0.5*((farInside-inside)+(outside-farOutside))))
                    val correctedInside=sample(x+nx*5,y+ny*5,normalized) ?: return null
                    val correctedOutside=sample(x-nx*5,y-ny*5,normalized) ?: return null
                    abs(correctedInside-correctedOutside).toDouble()
                }
            }
            val coverage=contrasts.count { it>=4.0 }/32.0
            val strength=contrasts.sorted()[16]
            if (coverage<0.70 || strength<MIN_SIDE_CONTRAST) return null
            if (normalized==null) coverage*minOf(1.0,strength/20.0) else {
                val rawStrength=rawJumps.sorted()[16]
                if (rawJumps.count { it>=2.5 }/32.0 < 0.65 || rawStrength<2.5) return null
                // Confidence uses untouched-image edge strength; normalized gain earns no boost.
                coverage*minOf(1.0,rawStrength/20.0)
            }
        }
        return qualities.average()
    }

    private fun ordered(points: Array<CvPoint>, width: Int, height: Int): Quad {
        val cx = points.map { it.x }.average(); val cy = points.map { it.y }.average()
        val clockwise = points.sortedBy { atan2(it.y - cy, it.x - cx) }
        val start = clockwise.indices.minBy { clockwise[it].x + clockwise[it].y }
        val p = (0..3).map { clockwise[(start + it) % 4] }.map { Point((it.x / (width - 1)).coerceIn(0.0, 1.0), (it.y / (height - 1)).coerceIn(0.0, 1.0)) }
        return Quad(p[0], p[1], p[2], p[3])
    }

    private class Mats : AutoCloseable {
        private val all = ArrayList<Mat>()
        fun mat() = keep(Mat())
        fun <T : Mat> keep(mat: T): T {
            try { all.add(mat) } catch (failure: Throwable) { mat.release(); throw failure }
            return mat
        }
        override fun close() { all.asReversed().forEach { it.release() } }
    }

    private class CancellationSignal(val signal: Throwable) : RuntimeException(signal)

    private inline fun <T> nativeWork(cancellation: Cancellation, block: (Cancellation) -> T): T {
        // Preserve ANY exception raised by the caller's cancellation check, including IOException.
        val checked = Cancellation {
            try { cancellation.check() } catch (signal: Throwable) { throw CancellationSignal(signal) }
        }
        ensureInitialized()
        return try { block(checked) }
        catch (e: CancellationSignal) { throw e.signal }
        catch (e: CvException) { fail(ErrorCode.PROCESSING, "OpenCV could not process this image", e) }
        catch (e: OutOfMemoryError) { fail(ErrorCode.RESOURCE_LIMIT, "Not enough memory for this image", e) }
        catch (e: IOException) { fail(ErrorCode.STORAGE, "Image storage operation failed", e) }
    }

    companion object {
        private const val DETECT_EDGE = 960
        private const val MIN_SIDE_CONTRAST = 5.0
        private const val RENDER_EDGE = 8192
        private const val PREVIEW_EDGE = 2048
        // A conservative working-set estimate includes decoded RGB, perspective/rotation
        // buffers, enhancement output and the temporary ARGB bitmap used by the encoder.
        private const val ESTIMATED_WORKING_BYTES_PER_PIXEL = 16L
        @Volatile private var initialized = false
        @Synchronized private fun ensureInitialized() {
            if (!initialized) {
                val loaded = try { OpenCVLoader.initLocal() }
                catch (e: UnsatisfiedLinkError) { fail(ErrorCode.PROCESSING, "OpenCV native library is unavailable for this device", e) }
                if (!loaded) fail(ErrorCode.PROCESSING, "OpenCV native library could not be initialized")
                initialized = true
            }
        }
        private fun fail(code: ErrorCode, message: String, cause: Throwable? = null): Nothing = throw ScanException(ScanError(code, message), cause)
    }
}
