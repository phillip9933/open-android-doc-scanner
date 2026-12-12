package dev.offlinescan.processing

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import dev.offlinescan.core.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.*

/** Offline, single-document DocQuadNet inference. Call on a worker thread; inputs remain caller-owned.
 * RGB/255, black letterbox and peak coordinates follow MakeACopy's Apache-2 reference decoder.
 * Learned evidence alone selects the quad; Standard remains a separate detector.
 */
class LearnedDocumentDetector(context: Context) : AutoCloseable {
    private val assets = context.applicationContext.assets
    private val quality = OpenCvProcessor()
    private var session: OrtSession? = null
    private var preprocessing: ModelInput? = null
    private var closed = false
    internal data class ModelEvidence(val corners: Quad, val minimumPeak: Double, val maskFraction: Double?, val agreement: Double?, val rejection: String?)
    internal var lastEvidence: ModelEvidence? = null
        private set

    @Synchronized
    fun detectBitmap(bitmap: Bitmap, cancellation: Cancellation = NeverCancelled): Detection {
        val (corners, confidence) = predict(bitmap, cancellation)
        return quality.measureDetectionBitmap(bitmap, corners, confidence, cancellation)
    }

    @Synchronized
    private fun predict(bitmap: Bitmap, cancellation: Cancellation): Pair<Quad?, Double> {
        check(!closed) { "Learned detector has been closed" }
        lastEvidence = null
        cancellation.check()
        if (bitmap.isRecycled || bitmap.width < 2 || bitmap.height < 2)
            throw ScanException(ScanError(ErrorCode.INVALID_IMAGE, "Camera image is unavailable"))
        val geometry = Letterbox(bitmap.width, bitmap.height)
        val decoded = try {
            val input = preprocessing ?: ModelInput().also { preprocessing = it }
            input.update(bitmap, geometry)
            val environment = OrtEnvironment.getEnvironment()
            val active = session ?: loadSession(environment).also { session = it }
            cancellation.check()
            OnnxTensor.createTensor(environment, input.buffer, longArrayOf(1, 3, 256, 256)).use { tensor ->
                active.run(mapOf("input" to tensor)).use { result ->
                    val corners = result.get("corner_heatmaps").orElseThrow() as OnnxTensor
                    val mask = result.get("mask_logits").orElseThrow() as OnnxTensor
                    require(corners.info.shape.contentEquals(longArrayOf(1, 4, 64, 64)))
                    require(mask.info.shape.contentEquals(longArrayOf(1, 1, 64, 64)))
                    decode(corners.floatBuffer, mask.floatBuffer, geometry)
                }
            }
        } catch (error: LinkageError) {
            throw ScanException(ScanError(ErrorCode.PROCESSING, "Offline AI runtime is unavailable"), error)
        } catch (error: OutOfMemoryError) {
            throw ScanException(ScanError(ErrorCode.RESOURCE_LIMIT, "Insufficient memory for offline detection"), error)
        } catch (error: Exception) {
            cancellation.check()
            throw ScanException(ScanError(ErrorCode.PROCESSING, "Offline AI document detection could not run"), error)
        }
        cancellation.check()
        return decoded
    }

    /** Uses the same upright coordinate convention and resource bounds as Standard. */
    fun detect(source: File, config: ScanConfig, cancellation: Cancellation = NeverCancelled): Detection =
        withUpright(source, config, cancellation) { detectBitmap(it, cancellation) }

    /** Match the Compose document path. Photo mode keeps its original selection policy. */
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    fun detectDocument(source: File, config: ScanConfig, cancellation: Cancellation): Detection =
        withUpright(source, config, cancellation) { upright ->
            quality.detectStillBitmap(upright, predict(upright, cancellation), cancellation)
        }

    private inline fun withUpright(source: File, config: ScanConfig, cancellation: Cancellation,
                                   detect: (Bitmap) -> Detection): Detection {
        cancellation.check()
        val (width, height) = quality.inspect(source, config)
        var sample = 1
        while (maxOf(width, height) / sample > 960) sample *= 2
        val decoded = BitmapFactory.decodeFile(source.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: throw ScanException(ScanError(ErrorCode.INVALID_IMAGE, "Image cannot be decoded"))
        var upright: Bitmap? = null
        try {
            cancellation.check()
            val matrix = uprightExifMatrix(source)
            upright = if (matrix.isIdentity) decoded else Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            return detect(upright)
        } finally {
            upright?.takeIf { it !== decoded }?.recycle()
            decoded.recycle()
        }
    }

    private fun loadSession(environment: OrtEnvironment): OrtSession {
        val bytes = assets.open(MODEL_ASSET).use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(digest == MODEL_SHA256) { "Bundled document model integrity check failed" }
        return OrtSession.SessionOptions().use { options ->
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.setIntraOpNumThreads(minOf(2, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1))
            options.setInterOpNumThreads(1)
            environment.createSession(bytes, options)
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        preprocessing?.close()
        preprocessing = null
        session?.close()
        session = null
        // OrtEnvironment is shared across the application; do not close it here.
    }

    private data class Letterbox(val width: Int, val height: Int) {
        val scale = minOf(256.0 / width, 256.0 / height)
        val left = (256 - width * scale) / 2
        val top = (256 - height * scale) / 2
        fun normalized(x: Double, y: Double) = Point((x-left)/(width*scale), (y-top)/(height*scale))
    }

    // predict and close are synchronized; each detector owns one reusable workspace.
    private class ModelInput : AutoCloseable {
        private val pixels = IntArray(256 * 256)
        private val channels = FloatArray(3 * pixels.size)
        val buffer: FloatBuffer = ByteBuffer.allocateDirect(channels.size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        private val letterbox = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        private val canvas = Canvas(letterbox)
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG or Paint.ANTI_ALIAS_FLAG)

        fun update(bitmap: Bitmap, geometry: Letterbox) {
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(bitmap, null, RectF(geometry.left.toFloat(), geometry.top.toFloat(),
                (geometry.left + geometry.width * geometry.scale).toFloat(),
                (geometry.top + geometry.height * geometry.scale).toFloat()), paint)
            letterbox.getPixels(pixels, 0, 256, 0, 0, 256, 256)
            for (i in pixels.indices) {
                val rgb = pixels[i]
                channels[i] = ((rgb ushr 16) and 255) / 255f
                channels[pixels.size + i] = ((rgb ushr 8) and 255) / 255f
                channels[2 * pixels.size + i] = (rgb and 255) / 255f
            }
            buffer.clear()
            buffer.put(channels)
            buffer.flip()
        }

        override fun close() = letterbox.recycle()
    }

    /** No background rectangle fallback: uncertain/non-finite masks and unsupported quads are rejected. */
    private fun decode(corners: FloatBuffer, mask: FloatBuffer, geometry: Letterbox): Pair<Quad?, Double> {
        var minimumPeak = 1.0
        val points = (0..3).map { channel ->
            val offset = channel * 4096
            var peak = -Float.MAX_VALUE
            var peakIndex = 0
            for (index in 0 until 4096) {
                val value = corners[offset + index]
                if (!value.isFinite()) return null to 0.0
                if (value > peak) {
                    peak = value
                    peakIndex = index
                }
            }
            val px = peakIndex % 64
            val py = peakIndex / 64
            minimumPeak = minOf(minimumPeak, sigmoid(peak.toDouble()))
            // Local softmax centroid refines the 4px output grid without inventing a missing corner.
            var total = 0.0; var weightedX = 0.0; var weightedY = 0.0
            for (y in maxOf(0, py-1)..minOf(63, py+1)) for (x in maxOf(0, px-1)..minOf(63, px+1)) {
                val weight = exp((corners[offset + y * 64 + x] - peak).toDouble())
                total += weight; weightedX += weight*(x+.5); weightedY += weight*(y+.5)
            }
            geometry.normalized(weightedX/total*4, weightedY/total*4)
        }
        val quad = Quad(points[0], points[1], points[2], points[3])
        if (!Geometry.valid(quad, .015) || Geometry.area(quad) > .95) {
            lastEvidence = ModelEvidence(quad,minimumPeak,null,null,"geometry")
            return null to 0.0
        }
        var foreground = 0; var intersection = 0; var union = 0; var imageCells = 0
        val polygon = quad.points
        for (y in 0..63) for (x in 0..63) {
            val logit = mask[y * 64 + x]
            if (!logit.isFinite()) return null to 0.0
            val nx = ((x + .5) * 4 - geometry.left) / (geometry.width * geometry.scale)
            val ny = ((y + .5) * 4 - geometry.top) / (geometry.height * geometry.scale)
            if (nx !in 0.0..1.0 || ny !in 0.0..1.0) continue
            imageCells++
            val positive = logit > 0
            val inside = polygon.indices.all { i ->
                val a=polygon[i]; val b=polygon[(i+1)%4]
                (b.x-a.x)*(ny-a.y)-(b.y-a.y)*(nx-a.x) >= 0
            }
            if (positive) foreground++
            if (positive && inside) intersection++
            if (positive || inside) union++
        }
        val fraction = foreground.toDouble()/imageCells
        val agreement = if (union > 0) intersection.toDouble()/union else 0.0
        val rejection = when { minimumPeak < .55 -> "corner-evidence"; fraction !in .015.. .95 -> "mask-area"; agreement < .55 -> "mask-agreement"; else -> null }
        lastEvidence = ModelEvidence(quad,minimumPeak,fraction,agreement,rejection)
        if (rejection != null) return null to 0.0
        return quad to (minimumPeak*agreement).coerceIn(0.0, .94)
    }

    private fun sigmoid(value: Double) = if (value >= 0) 1/(1+exp(-value)) else exp(value)/(1+exp(value))

    companion object {
        const val MODEL_ASSET = "docquad/docquadnet256.ort"
        const val MODEL_SHA256 = "f0f2f52d7d79ff02d346c8f9d0c9e903407366aeea1747cdcff160c401e3e72a"
    }
}
