package io.github.lionelsy.zoteroreader.ui.pdf

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for the bitmap reference owned by [PdfPageRenderSession]: releasing a page
 * session cancels its attached render and prefetch jobs and drops the strong bitmap reference
 * while keeping the layout-only state (aspect ratio, failure marker and retry counter), and
 * clearing a bitmap is guarded by the renderer instance and page index.
 */
class PdfPageRenderSessionBitmapReleaseTest {

    @Test
    fun releaseClearsStrongBitmapReferenceAndKeepsLayoutState() {
        val session = PdfPageRenderSession<Any, String>()
        val renderer = Any()
        session.bind(renderer, pageIndex = 0, aspectRatio = 1.5f, bitmap = "high-res-bitmap")
        session.update(renderer, pageIndex = 0) {
            it.copy(aspectRatio = 1.4f, renderFailed = true, retryNonce = 3)
        }

        session.release()

        val state = session.state.value
        assertNull("release drops the strong bitmap reference", state.bitmap)
        assertEquals("release keeps the measured aspect ratio", 1.4f, state.aspectRatio, 0.0f)
        assertTrue("release keeps the failed marker", state.renderFailed)
        assertEquals("release keeps the retry counter", 3, state.retryNonce)
    }

    @Test
    fun releaseCancelsAttachedRenderAndPrefetchJobs() {
        val session = PdfPageRenderSession<Any, String>()
        val renderer = Any()
        session.bind(renderer, pageIndex = 0, aspectRatio = 1.5f, bitmap = "bitmap")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val renderJob = scope.launch { awaitCancellation() }
            val prefetchJob = scope.launch { awaitCancellation() }
            session.attachRenderJob(renderer, pageIndex = 0, job = renderJob)
            session.attachPrefetchJob(renderer, pageIndex = 0, job = prefetchJob)
            assertTrue("the render job stays attached while the session is bound", renderJob.isActive)
            assertTrue("the prefetch job stays attached while the session is bound", prefetchJob.isActive)

            session.release()

            assertTrue("release cancels the attached render job", renderJob.isCancelled)
            assertTrue("release cancels the attached prefetch job", prefetchJob.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun clearBitmapIsGuardedByRendererAndPageIdentity() {
        val session = PdfPageRenderSession<Any, String>()
        val rendererA = Any()
        val rendererB = Any()
        session.bind(rendererA, pageIndex = 0, aspectRatio = 1.5f, bitmap = "high-res-bitmap")
        session.update(rendererA, pageIndex = 0) {
            it.copy(aspectRatio = 1.4f, renderFailed = true, retryNonce = 3)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val renderJob = scope.launch { awaitCancellation() }
            val prefetchJob = scope.launch { awaitCancellation() }
            session.attachRenderJob(rendererA, pageIndex = 0, job = renderJob)
            session.attachPrefetchJob(rendererA, pageIndex = 0, job = prefetchJob)

            session.clearBitmap(rendererB, pageIndex = 0)
            assertBoundStateKept(session, renderJob, prefetchJob, "another renderer")

            session.clearBitmap(rendererA, pageIndex = 1)
            assertBoundStateKept(session, renderJob, prefetchJob, "another page")

            session.clearBitmap(rendererA, pageIndex = 0)

            val state = session.state.value
            assertNull("clearBitmap drops the guarded session's bitmap", state.bitmap)
            assertEquals("clearBitmap keeps the measured aspect ratio", 1.4f, state.aspectRatio, 0.0f)
            assertTrue("clearBitmap keeps the failed marker", state.renderFailed)
            assertEquals("clearBitmap keeps the retry counter", 3, state.retryNonce)
            assertTrue("clearBitmap cancels the attached render job", renderJob.isCancelled)
            assertTrue("clearBitmap cancels the attached prefetch job", prefetchJob.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    private fun assertBoundStateKept(
        session: PdfPageRenderSession<Any, String>,
        renderJob: Job,
        prefetchJob: Job,
        reason: String
    ) {
        val state = session.state.value
        assertEquals("clearBitmap from $reason keeps the bitmap", "high-res-bitmap", state.bitmap)
        assertEquals("clearBitmap from $reason keeps the aspect ratio", 1.4f, state.aspectRatio, 0.0f)
        assertTrue("clearBitmap from $reason keeps the failed marker", state.renderFailed)
        assertEquals("clearBitmap from $reason keeps the retry counter", 3, state.retryNonce)
        assertTrue("clearBitmap from $reason keeps the render job active", renderJob.isActive)
        assertTrue("clearBitmap from $reason keeps the prefetch job active", prefetchJob.isActive)
    }
}
