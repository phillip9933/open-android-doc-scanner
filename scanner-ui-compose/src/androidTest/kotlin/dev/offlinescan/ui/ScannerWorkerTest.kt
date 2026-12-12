package dev.offlinescan.ui

import android.os.ParcelFileDescriptor
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.offlinescan.core.ScanConfig
import dev.offlinescan.core.ScanSession
import dev.offlinescan.processing.OpenCvProcessor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ScannerWorkerTest {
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
