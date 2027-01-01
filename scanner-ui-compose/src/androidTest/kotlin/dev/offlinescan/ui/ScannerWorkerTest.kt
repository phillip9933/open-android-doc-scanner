package dev.offlinescan.ui

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.offlinescan.core.Cancellation
import dev.offlinescan.core.Detection
import dev.offlinescan.core.NeverCancelled
import dev.offlinescan.core.Point
import dev.offlinescan.core.Quad
import dev.offlinescan.core.ScanConfig
import dev.offlinescan.core.ScanSession
import dev.offlinescan.processing.OpenCvProcessor
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScannerWorkerTest {
    private fun withStagedImage(test: (ScanSession, File) -> Unit) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("staged", ".jpg", cache)
        try {
            val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
            try {
                file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
            } finally { bitmap.recycle() }
            ScanSession(ScanConfig(), cache, OpenCvProcessor()).use { test(it, file) }
        } finally { file.delete() }
    }

    @Test fun cancellationBeforeImportStartsDiscardsTheDeliveredCapture() = withStagedImage { session, file ->
        runBlocking {
            val job = launchCaptureImport(file) { fail("Canceled import ran") }
            job.cancelAndJoin()
        }
        assertFalse(file.exists())
        assertTrue(session.pages.isEmpty())
    }

    @Test fun stagedCaptureKeepsOriginalAndReusesStillDetection() = withStagedImage { session, file ->
        val bytes = file.readBytes()
        val corners = Quad(Point(0.1, 0.1), Point(0.9, 0.1), Point(0.9, 0.9), Point(0.1, 0.9))
        val detected = Detection(corners, 0.9, 0.5, 1.0, emptyList())
        val page = importStagedPage(session, session.config, file, NeverCancelled, detected) {
            error("Checked the same still twice")
        }
        assertFalse(file.exists())
        assertArrayEquals(bytes, page.original.readBytes())
        assertEquals(corners, page.edits.corners)
    }

    @Test fun cancellationAfterDetectionRemovesStagedPage() = withStagedImage { session, file ->
        var cancelled = false
        val token = Cancellation { if (cancelled) throw CancellationException() }
        try {
            importStagedPage(session, session.config, file, token, null) {
                cancelled = true
                Detection(null, 0.0, 0.5, 1.0, emptyList())
            }
            fail("Canceled import succeeded")
        } catch (_: CancellationException) { }
        assertTrue(cancelled)
        assertFalse(file.exists())
        assertTrue(session.pages.isEmpty())
        assertTrue(session.directory.listFiles()!!.isEmpty())
    }

    @Test fun disposalWaitsForLastCameraCallbackAndRejectsNewWork() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val session = ScanSession(ScanConfig(), cache, OpenCvProcessor())
        val closed = CountDownLatch(1)
        val closeCount = AtomicInteger()
        val lifetime = SessionLifetime(session) {
            closeCount.incrementAndGet()
            closed.countDown()
        }
        lifetime.whileOpen {
            lifetime.closeWhenIdle()
            assertEquals(0, closeCount.get())
            assertTrue(session.directory.exists())
            try {
                lifetime.whileOpen { fail("New work started after disposal") }
            } catch (_: CancellationException) { }
        }
        lifetime.closeWhenIdle()
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertEquals(1, closeCount.get())
    }

    @Test fun socketTransferPreservesAllBytesAcrossPartialWrites() {
        val (sender, receiver) = ParcelFileDescriptor.createSocketPair()
        val bytes = ByteArray(1024 * 1024) { it.toByte() }
        val read = FutureTask {
            ParcelFileDescriptor.AutoCloseInputStream(receiver).use { it.readBytes() }
        }
        Thread(read).start()
        sender.use {
            val fd = it.fileDescriptor
            assertTrue(ProviderTransfers.configurePipe(fd))
            ProviderTransfers.writePipe(fd, bytes, bytes.size) {}
        }
        assertArrayEquals(bytes, read.get(5, TimeUnit.SECONDS))
    }

    @SdkSuppress(minSdkVersion = 30)
    @Test fun stalledSocketStillObservesCancellation() {
        val (sender, receiver) = ParcelFileDescriptor.createSocketPair()
        sender.use {
            receiver.use {
                val fd = sender.fileDescriptor
                assertTrue(ProviderTransfers.configurePipe(fd))
                val bytes = ByteArray(4 * 1024 * 1024)
                var checks = 0
                try {
                    ProviderTransfers.writePipe(fd, bytes, bytes.size) {
                        if (++checks > 4) throw CancellationException()
                    }
                    fail("Stalled write completed")
                } catch (_: CancellationException) { }
            }
        }
    }
}
