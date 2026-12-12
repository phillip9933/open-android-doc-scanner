package dev.offlinescan.ui

import android.graphics.Bitmap
import dev.offlinescan.core.Edits
import dev.offlinescan.core.ScanConfig
import dev.offlinescan.core.ScanPage
import dev.offlinescan.core.ScanSession
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Camera callbacks and page jobs must both finish before native or file cleanup. */
internal class SessionLifetime(private val session: ScanSession, private val detector: AutoCloseable) {
    private val lock = Any()
    private var active = 0
    private var closeRequested = false
    private data class PreviewKey(val id: String, val original: File, val edits: Edits, val config: ScanConfig)
    private val previews = LinkedHashMap<PreviewKey, Bitmap>(16, .75f, true)
    private var previewBytes = 0L
    private val maximumPreviewBytes = minOf(48L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8)

    fun cachedPreview(page: ScanPage, config: ScanConfig): Bitmap? = synchronized(lock) {
        previews[PreviewKey(page.id, page.original, page.edits, config)]?.takeUnless { it.isRecycled }
    }

    fun cachePreview(page: ScanPage, bitmap: Bitmap, config: ScanConfig): Boolean = synchronized(lock) {
        if (closeRequested || bitmap.isRecycled) return@synchronized false
        val key = PreviewKey(page.id, page.original, page.edits, config)
        previews.put(key, bitmap)?.let { previewBytes -= it.allocationByteCount }
        previewBytes += bitmap.allocationByteCount
        while (previewBytes > maximumPreviewBytes && previews.isNotEmpty()) {
            previewBytes -= previews.remove(previews.keys.first())!!.allocationByteCount
        }
        // Evicted images may still be drawn by Compose: release cache references, never recycle them.
        true
    }

    fun retainPreviews(pages: List<ScanPage>) = synchronized(lock) {
        val retained = pages.map { it.id to it.edits }.toSet()
        previews.keys.filter { (it.id to it.edits) !in retained }.forEach { previewBytes -= previews.remove(it)!!.allocationByteCount }
    }

    suspend fun <T> run(block: () -> T): T = imageWork.withLock {
        withContext(Dispatchers.IO) { whileOpen(block) }
    }

    fun <T> whileOpen(block: () -> T): T {
        synchronized(lock) {
            if (closeRequested) throw CancellationException("Scan session is closing")
            active++
        }
        try {
            return block()
        } finally {
            synchronized(lock) {
                active--
                if (closeRequested && active == 0) scheduleCleanup()
            }
        }
    }

    fun closeWhenIdle() = synchronized(lock) {
        if (closeRequested) return@synchronized
        closeRequested = true
        previews.clear()
        previewBytes = 0
        if (active == 0) scheduleCleanup()
    }

    // Cleanup must outlive the composition and must never wait for native work on Main.
    private fun scheduleCleanup() {
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            try { detector.close() } finally { session.close() }
        }
    }

    companion object {
        // Allow only one SDK session render/import/export to reserve native image memory at once.
        private val imageWork = Mutex()
    }
}
