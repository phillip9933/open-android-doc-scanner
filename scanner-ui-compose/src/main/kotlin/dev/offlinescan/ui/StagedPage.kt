package dev.offlinescan.ui

import dev.offlinescan.core.Cancellation
import dev.offlinescan.core.Detection
import dev.offlinescan.core.Geometry
import dev.offlinescan.core.Quad
import dev.offlinescan.core.ScanConfig
import dev.offlinescan.core.ScanMode
import dev.offlinescan.core.ScanPage
import dev.offlinescan.core.ScanSession
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The camera has already delivered the file. Disposal can cancel the job before its body runs. */
internal fun CoroutineScope.launchCaptureImport(staged: File, block: suspend () -> Unit): Job {
    val job = launch { block() }
    job.invokeOnCompletion { staged.delete() }
    return job
}

/** Consume only a finished scanner capture or provider copy in the app's private cache. */
internal fun importStagedPage(
    session: ScanSession,
    config: ScanConfig,
    staged: File,
    cancellation: Cancellation,
    stillDetection: Detection?,
    detect: (File) -> Detection
): ScanPage {
    cancellation.check()
    val page = session.createPage { destination -> Files.move(staged.toPath(), destination.toPath()) }
    try {
        cancellation.check()
        val detected = try {
            if (config.mode == ScanMode.PHOTO) null else stillDetection ?: detect(page.original)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        cancellation.check()
        val corners = detected?.corners?.takeIf { detected.confidence >= 0.6 && Geometry.valid(it) }
        return page.copy(edits = page.edits.copy(preset = config.defaultPreset, corners = corners ?: Quad.FULL))
    } catch (failure: Throwable) {
        session.remove(page.id)
        throw failure
    }
}
