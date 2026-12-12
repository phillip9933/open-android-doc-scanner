package dev.offlinescan.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.offlinescan.core.*
import java.io.File
import kotlin.math.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt in with -e stillBenchmark tuning or held-out. Includes file decoding, excludes fixture creation. */
class StillBenchmarkTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val standard = OpenCvProcessor()
    private val config = ScanConfig()

    @Test fun coveredCornerAndCloseUpRequireVisiblePageEdges() {
        val dir = File(context.cacheDir, "page-edges-${System.nanoTime()}").apply { check(mkdirs()) }
        try {
            val inputs = projections(dir, "tuning")
            LearnedDocumentDetector(context).use { detector ->
                fun detect(input: Input) = detector.detectDocument(input.file, config, NeverCancelled)
                for (input in inputs.filter { it.category == "close" || it.category == "occluded" }) {
                    val result = detect(input)
                    assertTrue(input.file.name, result.confidence >= 0.60)
                    val outline = requireNotNull(result.corners)
                    assertTrue(input.file.name, intersectionOverUnion(requireNotNull(input.truth), outline) >= 0.80)
                }
                for (input in inputs.filter { it.category == "no-border" }) {
                    assertTrue(input.file.name, detect(input).confidence < 0.60)
                }
                for (input in inputs.filter { it.category == "angled" }) {
                    val ratio = renderedRatio(input.file, requireNotNull(input.truth))
                    assertEquals(input.file.name, requireNotNull(input.ratio), ratio, 0.01)
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun detectFaintEdgeThroughShadowWithoutSelectingShadowAlone() {
        val dir = File(context.cacheDir, "shadow-${System.nanoTime()}").apply { check(mkdirs()) }
        try {
            val tuning = fixtures(dir, "tuning")
            val page = tuning.single { it.file.name == "tuning-light-shadow-03.png" }
            val result = standard.detect(page.file, config, NeverCancelled)
            assertTrue(result.confidence >= 0.60)
            assertTrue(intersectionOverUnion(requireNotNull(page.truth), requireNotNull(result.corners)) > 0.95)
            val shadows = tuning.filter { it.category == "negative-shadow" }
            assertTrue(shadows.isNotEmpty())
            for (shadow in shadows) assertNull(standard.detect(shadow.file, config, NeverCancelled).corners)
        } finally { dir.deleteRecursively() }
    }

    @Test fun recoverFaintPaperAndNarrowReceiptsWithoutSelectingBackgrounds() {
        val dir = File(context.cacheDir, "recovery-${System.nanoTime()}").apply { check(mkdirs()) }
        try {
            val cases = fixtures(dir, "held-out").filter {
                it.category in setOf("light-shadow", "cross-shadow", "faint-light", "narrow-receipt") || it.truth == null
            }
            assertTrue(cases.count { it.truth != null } >= 18)
            assertTrue(cases.any { it.truth == null })
            val failures = mutableListOf<String>()
            LearnedDocumentDetector(context).use { detector ->
                for (input in cases) {
                    val result = detector.detectDocument(input.file, config, NeverCancelled)
                    val actual = result.corners?.takeIf { result.confidence >= 0.60 && Geometry.valid(it) }
                    val expected = input.truth
                    if (expected == null) {
                        if (actual != null) failures.add(input.file.name)
                    } else if (actual == null || intersectionOverUnion(expected, actual) < 0.90) {
                        failures.add(input.file.name)
                    }
                }
            }
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        } finally { dir.deleteRecursively() }
    }

    @Test fun preserveWeakEdgesAfterJpegCompression() {
        val dir = File(context.cacheDir, "compressed-${System.nanoTime()}").apply { check(mkdirs()) }
        try {
            val cases = fixtures(dir, "held-out").filter {
                it.category in setOf("moving-penumbra", "cross-shadow", "light-shadow", "textured-light", "negative-shadow")
            }
            assertTrue(cases.size >= 40)
            val file = File(dir, "compressed.jpg")
            for (input in cases) {
                val image = requireNotNull(BitmapFactory.decodeFile(input.file.absolutePath))
                try {
                    file.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
                } finally { image.recycle() }
                val result = standard.detect(file, config, NeverCancelled)
                val expected = input.truth
                if (expected == null) {
                    assertNull(input.file.name, result.corners)
                } else {
                    assertTrue(input.file.name, result.confidence >= 0.60)
                    assertTrue(input.file.name, intersectionOverUnion(expected, requireNotNull(result.corners)) >= 0.90)
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun preserveRealInsetBoundariesOnPalePaper() {
        val outer = Quad(Point(.1,.1), Point(.9,.1), Point(.9,.9), Point(.1,.9))
        val inner = Quad(Point(.3,.3), Point(.7,.3), Point(.7,.7), Point(.3,.7))
        val width = 201
        val gray = ByteArray(width * width) { 225.toByte() }
        fun fill(start: Int, end: Int, value: Int) {
            for (y in start..end) for (x in start..end) gray[y * width + x] = value.toByte()
        }
        fun selected() = PageEdges.select(inner to .72, outer, .82, gray, width, width).first
        fill(20, 180, 238)
        fill(60, 140, 210)
        assertEquals(inner, selected())
        fill(60, 140, 40)
        fill(62, 138, 238)
        assertEquals(inner, selected())
        fill(60, 140, 238)
        assertEquals(outer, selected())
        assertEquals(inner, PageEdges.select(inner to .85, outer, .82, gray, width, width).first)
    }

    @Test fun preserveMeasuredSidesWhenPerspectiveIsAmbiguous() {
        val trapezoid = Quad(Point(.25,.1), Point(.75,.1), Point(.9,.9), Point(.1,.9))
        assertNull(PageAspect.estimate(trapezoid, 1200, 900))
        assertNull(PageAspect.estimate(Quad.FULL, 1200, 900))
    }

    @Test fun measureStills() {
        val args = InstrumentationRegistry.getArguments()
        val split = args.getString("stillBenchmark")
        assumeTrue(split == "tuning" || split == "held-out")
        val dir = File(context.cacheDir, "stills-${System.nanoTime()}").apply { check(mkdirs()) }
        val rows = JSONArray()
        try {
            val inputs = fixtures(dir, requireNotNull(split)) + projections(dir, split)
            LearnedDocumentDetector(context).use { detector ->
                inputs.take(5).forEach { detector.detectDocument(it.file, config, NeverCancelled) }
                repeat(3) { run ->
                    for (input in inputs.shuffled(kotlin.random.Random(run))) {
                        val start = SystemClock.elapsedRealtimeNanos()
                        val result = detector.detectDocument(input.file, config, NeverCancelled)
                        val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
                        val actual = result.corners?.takeIf { result.confidence >= 0.60 && Geometry.valid(it) }
                        val truth = input.truth
                        val row = JSONObject().put("id", input.file.name).put("category", input.category)
                            .put("run", run).put("ms", ms).put("positive", truth != null)
                            .put("detected", actual != null).put("confidence", result.confidence)
                            .put("iou", if (truth != null && actual != null) intersectionOverUnion(truth, actual) else 0.0)
                        if (run == 0) {
                            row.put("aiRejection", detector.lastEvidence?.rejection ?: "none")
                            row.put("peak", detector.lastEvidence?.minimumPeak)
                            row.put("mask", detector.lastEvidence?.maskFraction)
                            if (input.ratio != null) {
                                row.put("ratio", input.ratio)
                                row.put("knownCropRatio", renderedRatio(input.file, requireNotNull(truth)))
                                if (actual != null) row.put("scanRatio", renderedRatio(input.file, actual))
                            }
                        }
                        rows.put(row)
                    }
                }
            }
            assertTrue(inputs.size >= 78)
            File(context.filesDir, "still-results.json").writeText(rows.toString())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun renderedRatio(file: File, quad: Quad): Double {
        val preview = standard.renderPreview(file, Edits(corners = quad, preset = Preset.ORIGINAL), config, NeverCancelled)
        return try { preview.width.toDouble() / preview.height } finally { preview.recycle() }
    }

    private data class Input(val file: File, val category: String, val truth: Quad?, val ratio: Double? = null)

    private fun fixtures(dir: File, split: String): List<Input> = buildList {
        val assets = instrumentation.context.assets
        for (cohort in listOf("benchmark", "challenge", "temporal-shadow")) {
            val cases = assets.open("$cohort/manifest.json").bufferedReader().use { JSONObject(it.readText()).getJSONArray("cases") }
            for (i in 0 until cases.length()) {
                val item = cases.getJSONObject(i)
                if (item.getString("split") != split) continue
                val file = File(dir, item.getString("file"))
                assets.open("$cohort/${file.name}").use { src -> file.outputStream().use { src.copyTo(it) } }
                val truth = if (item.getBoolean("expectedDetection")) {
                    val points = item.getJSONArray("corners")
                    fun point(j: Int) = points.getJSONArray(j).let { Point(it.getDouble(0), it.getDouble(1)) }
                    Quad(point(0), point(1), point(2), point(3))
                } else null
                add(Input(file, item.getString("category"), truth))
            }
        }
    }

    private fun projections(dir: File, split: String): List<Input> = buildList {
        val delta = if (split == "tuning") 0 else 3
        for (index in 0..11) {
            val ratio = if (index % 2 == 0) 1 / sqrt(2.0) else 1.586
            val yaw = Math.toRadians((19 + 5 * (index % 6) + delta).toDouble())
            val pitch = Math.toRadians((if (index < 6) 22.0 else -32.0) + delta)
            val focal = if (index % 3 == 0) 1040.0 else 1380.0
            fun project(u: Double, v: Double): Point {
                val x = (u - 0.5) * ratio / max(1.0, ratio)
                val y = (v - 0.5) / max(1.0, ratio)
                val scale = focal / (2.05 + y * sin(pitch) - x * sin(yaw) * cos(pitch))
                return Point(0.5 + x * cos(yaw) * scale / 1199,
                    0.5 + (y * cos(pitch) + x * sin(yaw) * sin(pitch)) * scale / 899)
            }
            val quad = Quad(project(0.0,0.0), project(1.0,0.0), project(1.0,1.0), project(0.0,1.0))
            for (kind in listOf("angled", "occluded")) {
                add(draw(dir, kind, index, quad, ratio))
            }
        }
        for (i in 0..3) {
            val margin = (5 + i * 2 + delta) / 1000.0
            val quad = Quad(Point(margin,margin), Point(1-margin,margin), Point(1-margin,1-margin), Point(margin,1-margin))
            add(draw(dir, "close", i, quad, null))
            add(draw(dir, "no-border", i, Quad.FULL, null))
        }
    }

    private fun draw(dir: File, kind: String, index: Int, q: Quad, ratio: Double?): Input {
        check(Geometry.valid(q))
        val file = File(dir, "$kind-$index.jpg")
        val image = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(image)
            canvas.drawColor(Color.rgb(65 + index, 83, 96))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val dst = q.points.flatMap { listOf((it.x * 1199).toFloat(), (it.y * 899).toFloat()) }.toFloatArray()
            val transform = Matrix()
            check(transform.setPolyToPoly(floatArrayOf(0f,0f,800f,0f,800f,800f,0f,800f), 0, dst, 0, 4))
            canvas.concat(transform)
            paint.color = Color.rgb(244, 241, 232)
            canvas.drawRect(0f, 0f, 802f, 802f, paint)
            paint.color = Color.DKGRAY
            paint.textSize = 36f
            canvas.drawText("Sample document $index", 78f, 114f, paint)
            for (i in 0 until 16) {
                val y = 178f + i * 34
                canvas.drawRect(80f, y, 560f + (i * 23 % 150), y + 5, paint)
            }
            if (kind == "occluded") {
                paint.color = Color.rgb(167, 114, 94)
                canvas.drawCircle(if (index % 2 == 0) 0f else 800f, if (index % 4 < 2) 0f else 800f, 95f, paint)
            }
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        } finally { image.recycle() }
        return Input(file, kind, q.takeUnless { kind == "no-border" }, ratio)
    }
}
