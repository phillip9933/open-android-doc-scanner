package dev.offlinescan.camera

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class StillTasksTest {
    @Test fun onlyQueuedStillWorkInterruptsPreviewAndTheNextFrameCanRun() {
        val worker = Executors.newSingleThreadExecutor()
        val stills = StillTasks(worker)
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val events = mutableListOf<String>()
        try {
            val analyzing = worker.submit {
                stills.checkPreview()
                started.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                try {
                    stills.checkPreview()
                    events.add("finished obsolete preview")
                } catch (_: CancellationException) {
                    events.add("yielded")
                }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val queuedPreview = worker.submit { if (!stills.queued) events.add("converted obsolete frame") }
            stills.execute { events.add("scored") }
            stills.execute { events.add("saved") }
            val next = worker.submit {
                stills.checkPreview()
                events.add("resumed")
            }
            resume.countDown()
            for (task in listOf(analyzing, queuedPreview, next)) task.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("yielded", "scored", "saved", "resumed"), events)
        } finally {
            resume.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun aRejectedTaskDoesNotLeaveAFalsePriorityRequest() {
        val worker = Executors.newSingleThreadExecutor()
        val stills = StillTasks(worker)
        worker.shutdown()
        assertThrows(RejectedExecutionException::class.java) { stills.execute { fail("Worker closed") } }
        assertFalse(stills.queued)
    }
}
