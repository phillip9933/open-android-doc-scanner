package dev.offlinescan.sample

import android.Manifest
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.activity.compose.setContent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.test.rule.GrantPermissionRule
import dev.offlinescan.camera.ScannerCamera
import dev.offlinescan.core.Detection
import dev.offlinescan.core.Quad
import dev.offlinescan.core.ScanConfig
import dev.offlinescan.core.ScanMode
import dev.offlinescan.core.ScanError
import dev.offlinescan.processing.DocumentQuality
import dev.offlinescan.processing.OpenCvProcessor
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain

/** Uses real emulator camera images and real QC; supplied corners isolate detector accuracy. */
class ScannerAutomaticCaptureTest {
    private val compose=createAndroidComposeRule<MainActivity>()
    @get:Rule val rules:RuleChain=RuleChain.outerRule(GrantPermissionRule.grant(Manifest.permission.CAMERA)).around(compose)
    private val config=ScanConfig(autoCapture=false)
    private val processor=OpenCvProcessor()
    private val fixedScene=List(64) { .5 }

    private data class Original(val sha256:String,val quality:DocumentQuality)
    private class Harness(val directory:File) {
        val camera=AtomicReference<ScannerCamera?>(null)
        val latest=AtomicReference<Detection?>(null)
        val frames=AtomicInteger()
        val errors=Collections.synchronizedList(mutableListOf<ScanError>())
        val originals=Collections.synchronizedList(mutableListOf<Original>())
    }

    /** Timings exclude camera startup and the stability gate. Fixed corners isolate shutter behavior. */
    @Test fun benchmarkAutomaticBurst() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("burstBenchmark") == "true")
        val harness = mount(rejectStills = false)
        try {
            awaitReady(harness)
            repeat(7) { index ->
                val target = File(harness.directory, "burst-$index.jpg")
                val result = AtomicReference<String?>()
                val priorFrames = harness.frames.get()
                compose.waitUntil(5000) { harness.frames.get() > priorFrames }
                val priorShots = harness.originals.size
                compose.runOnUiThread {
                    val start = SystemClock.elapsedRealtimeNanos()
                    fun complete(status: String) {
                        val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
                        result.set("burst $index $status $ms shots=${harness.originals.size - priorShots}")
                    }
                    requireNotNull(harness.camera.get()).capture(target, true,
                        { complete("rejected") }, { complete("saved") })
                }
                compose.waitUntil(20000) { result.get() != null || harness.errors.isNotEmpty() }
                assertTrue(harness.errors.isEmpty())
                val status = requireNotNull(result.get())
                InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                    putString("stream", "\n$status\n")
                })
                if (target.exists()) {
                    val best = harness.originals.drop(priorShots).maxBy { it.quality.sharpness }
                    assertEquals(best.sha256, sha256(target))
                }
            }
        } finally { dispose(harness) }
    }

    @Test fun automaticCapturePublishesSharpestOriginalOfTwoAndRemovesStagingFiles() {
        val harness=mount(rejectStills=false)
        val destination=File(harness.directory,"accepted.jpg")
        val saved=AtomicReference<File?>(null)
        val rejected=AtomicReference<String?>(null)
        val selectedDetection = AtomicReference<Detection?>()
        try {
            awaitReady(harness)
            compose.runOnUiThread {
                harness.camera.get()!!.captureWithDetection(destination, true, ScanMode.DOCUMENT, { rejected.set(it) }, {}) { file, detection ->
                    selectedDetection.set(detection)
                    saved.set(file)
                }
            }
            compose.waitUntil(20_000) { saved.get()!=null || rejected.get()!=null || harness.errors.isNotEmpty() }
            assertTrue("Camera errors: ${harness.errors}",harness.errors.isEmpty())
            assertNull("Automatic capture rejected real virtualscene pixels: ${harness.originals}",rejected.get())
            assertEquals(destination,saved.get())
            val originals=synchronized(harness.originals) { harness.originals.toList() }
            assertEquals("Automatic capture must compare exactly two encoded originals",2,originals.size)
            val best=originals.maxBy { it.quality.sharpness }
            assertEquals("Saved JPEG must be the chosen original, without recompression",best.sha256,sha256(destination))
            assertEquals(best.quality.sharpness, requireNotNull(selectedDetection.get()).sharpness, 0.0)
            assertOnly(harness.directory,destination)
            val image=BitmapFactory.decodeFile(destination.absolutePath)
            assertNotNull("Delivered file must decode as an image",image)
            image!!.let { try { assertTrue(it.width>1 && it.height>1) } finally { it.recycle() } }
        } finally { dispose(harness) }
    }

    @Test fun rejectedAutomaticBurstLeavesNoOutputAndManualCaptureStillWorks() {
        val harness=mount(rejectStills=true)
        val destination=File(harness.directory,"rejected.jpg")
        val saved=AtomicInteger()
        val rejected=AtomicInteger()
        try {
            awaitReady(harness)
            compose.runOnUiThread { harness.camera.get()!!.capture(destination,true,{rejected.incrementAndGet()},{saved.incrementAndGet()}) }
            compose.waitUntil(20_000) { rejected.get()>0 || saved.get()>0 || harness.errors.isNotEmpty() }
            assertTrue("Camera errors: ${harness.errors}",harness.errors.isEmpty())
            assertEquals(1,rejected.get()); assertEquals(0,saved.get())
            assertEquals("Both encoded originals must be assessed before rejecting",2,harness.originals.size)
            assertFalse(destination.exists()); assertOnly(harness.directory)
            val manual=File(harness.directory,"manual-after-rejection.jpg")
            val delivered=AtomicReference<File?>(null)
            compose.runOnUiThread { harness.camera.get()!!.capture(manual) { delivered.set(it) } }
            compose.waitUntil(15_000) { delivered.get()!=null || harness.errors.isNotEmpty() }
            assertEquals("A rejected burst must release the capture gate",manual,delivered.get())
            assertOnly(harness.directory,manual)
            assertTrue(harness.errors.isEmpty())
        } finally { dispose(harness) }
    }

    @Test fun concurrentShutterRejectsSecondRequestAndCompletesFirst() {
        val harness = mount(rejectStills = false)
        try {
            awaitReady(harness)
            val first = File(harness.directory, "first.jpg")
            val second = File(harness.directory, "second.jpg")
            val delivered = AtomicReference<File?>()
            val rejected = AtomicInteger()
            compose.runOnUiThread {
                val camera = requireNotNull(harness.camera.get())
                camera.capture(first) { delivered.set(it) }
                camera.capture(second, false, { rejected.incrementAndGet() }) { fail("Duplicate capture") }
            }
            compose.waitUntil(15_000) { delivered.get() != null || harness.errors.isNotEmpty() }
            assertEquals(first, delivered.get())
            assertEquals(1, rejected.get())
            assertOnly(harness.directory, first)
        } finally { dispose(harness) }
    }

    @Test fun stoppingDuringFocusRejectsOnceAndResumeAllowsAnotherCapture() {
        val harness=mount(rejectStills=false)
        val destination=File(harness.directory,"interrupted.jpg")
        val saved=AtomicInteger()
        val rejected=AtomicInteger()
        try {
            awaitReady(harness)
            compose.runOnUiThread { harness.camera.get()!!.capture(destination,true,{rejected.incrementAndGet()},{saved.incrementAndGet()}) }
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.waitUntil(5_000) { rejected.get()>0 }
            assertEquals(1,rejected.get()); assertEquals(0,saved.get())
            assertFalse(destination.exists()); assertOnly(harness.directory)
            val oldFrameCount=harness.frames.get()
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(15_000) { harness.frames.get()>oldFrameCount+2 || harness.errors.isNotEmpty() }
            assertTrue("Lifecycle resume camera errors: ${harness.errors}",harness.errors.isEmpty())
            val resumed=File(harness.directory,"manual-after-resume.jpg")
            val delivered=AtomicReference<File?>(null)
            compose.runOnUiThread { harness.camera.get()!!.capture(resumed) { delivered.set(it) } }
            compose.waitUntil(15_000) { delivered.get()!=null || harness.errors.isNotEmpty() }
            assertEquals("Interruption must release the capture gate",resumed,delivered.get())
            assertEquals("Interrupted automatic callbacks must not arrive after resume",1,rejected.get())
            assertEquals(0,saved.get()); assertFalse(destination.exists())
            assertOnly(harness.directory,resumed)
            assertTrue(harness.errors.isEmpty())
        } finally { dispose(harness) }
    }

    @Test fun cancelledStillCheckRejectsOnceAndReleasesTheShutter() {
        val harness = mount(rejectStills = false, cancelFirstCheck = true)
        val first = File(harness.directory, "cancelled.jpg")
        val retry = File(harness.directory, "retry.jpg")
        val rejected = AtomicInteger()
        val saved = AtomicReference<File?>()
        try {
            awaitReady(harness)
            compose.runOnUiThread {
                requireNotNull(harness.camera.get()).capture(first, true,
                    { rejected.incrementAndGet() }, { saved.set(it) })
            }
            compose.waitUntil(15_000) { rejected.get() > 0 || saved.get() != null || harness.errors.isNotEmpty() }
            assertEquals(1, rejected.get())
            assertNull(saved.get())
            assertOnly(harness.directory)
            compose.runOnUiThread { requireNotNull(harness.camera.get()).capture(retry) { saved.set(it) } }
            compose.waitUntil(15_000) { saved.get() != null || harness.errors.isNotEmpty() }
            assertTrue("Camera errors: ${harness.errors}", harness.errors.isEmpty())
            assertEquals(retry, saved.get())
            assertEquals(1, rejected.get())
            assertOnly(harness.directory, retry)
        } finally { dispose(harness) }
    }

    @Test fun manualQualityChecksFollowTheModeAtShutterTime() {
        val harness = mount(rejectStills = false)
        try {
            compose.waitUntil(15_000) { harness.frames.get() > 0 || harness.errors.isNotEmpty() }
            assertTrue("Camera errors: ${harness.errors}", harness.errors.isEmpty())
            for (mode in listOf(ScanMode.PHOTO, ScanMode.DOCUMENT)) {
                val destination = File(harness.directory, "${mode.name}.jpg")
                val delivered = AtomicReference<File?>()
                compose.runOnUiThread {
                    harness.camera.get()!!.capture(destination, false, mode, {}, {}) { delivered.set(it) }
                }
                compose.waitUntil(15_000) { delivered.get() != null || harness.errors.isNotEmpty() }
                assertEquals(destination, delivered.get())
                assertEquals(if (mode == ScanMode.PHOTO) 0 else 1, harness.originals.size)
            }
        } finally { dispose(harness) }
    }

    private fun mount(rejectStills: Boolean, cancelFirstCheck: Boolean = false): Harness {
        val cancelCheck = AtomicBoolean(cancelFirstCheck)
        val directory=File(compose.activity.cacheDir,"automatic-camera-${System.nanoTime()}").apply { check(mkdirs()) }
        val harness=Harness(directory)
        compose.runOnUiThread {
            compose.activity.setContent {
                val preview=remember { PreviewView(compose.activity).apply { scaleType=PreviewView.ScaleType.FILL_CENTER } }
                val camera=remember {
                    ScannerCamera(compose.activity,compose.activity,preview,config,
                        onAnalysis={ harness.latest.set(it); harness.frames.incrementAndGet() },
                        onAutoCapture={}, onError={ harness.errors.add(it) },
                        bitmapDetector={ bitmap,cancellation -> processor.measureDetectionBitmap(bitmap,Quad.FULL,.9,cancellation).copy(sceneSignature=fixedScene) },
                        stillDetector={ file,cancellation ->
                            if (cancelCheck.getAndSet(false)) throw CancellationException("Cancelled still check")
                            val quality=processor.assessQuality(file,Quad.FULL,config,cancellation)
                            harness.originals.add(Original(sha256(file),quality))
                            Detection(if(rejectStills) null else Quad.FULL,if(rejectStills) 0.0 else .9,
                                quality.brightness,quality.sharpness,fixedScene,quality.informativeTiles)
                        }).also { harness.camera.set(it) }
                }
                AndroidView(factory={preview},modifier=Modifier.fillMaxSize())
                DisposableEffect(camera) { camera.bind(); onDispose { camera.close() } }
            }
        }
        return harness
    }

    private fun awaitReady(harness:Harness) {
        compose.waitUntil(15_000) {
            val current=harness.latest.get()
            harness.errors.isNotEmpty() || (harness.frames.get()>=3 && current!=null &&
                current.brightness in .18.. .98 && (current.sharpness>=60 || current.documentDetailTiles in 0..1))
        }
        assertTrue("Binding/analysis errors: ${harness.errors}",harness.errors.isEmpty())
        assertNotNull(harness.latest.get())
    }

    private fun assertOnly(directory:File,vararg expected:File) {
        assertEquals("Capture directory must contain only delivered originals",expected.map { it.name }.sorted(),directory.listFiles()!!.map { it.name }.sorted())
    }

    private fun dispose(harness:Harness) {
        compose.runOnUiThread { harness.camera.get()?.close() }
        harness.directory.deleteRecursively()
    }

    private fun sha256(file:File)=MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
}
