package dev.offlinescan.camera

import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/** CameraX delivers preview frames on the same single worker used for JPEG checks and saving. */
internal class StillTasks(private val worker: Executor) : Executor {
    private val waiting = AtomicInteger()

    val queued: Boolean get() = waiting.get() > 0

    fun checkPreview() {
        if (queued) throw CancellationException()
    }

    override fun execute(command: Runnable) {
        waiting.incrementAndGet()
        try {
            worker.execute {
                waiting.decrementAndGet()
                command.run()
            }
        } catch (error: RejectedExecutionException) {
            waiting.decrementAndGet()
            throw error
        }
    }
}
