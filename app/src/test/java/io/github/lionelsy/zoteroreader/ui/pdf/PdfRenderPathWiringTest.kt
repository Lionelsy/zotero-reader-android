package io.github.lionelsy.zoteroreader.ui.pdf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level wiring tests for the PDF open, metric-probe, prefetch and render-cache path: the
 * viewer probes the restore page before publishing Ready, the background probe follows the
 * current page, prefetch is cache-budgeted and touches the visible pages first, and the renderer
 * never caches a cancelled render.
 *
 * The pure planning logic is covered behaviourally by:
 * - `PdfReaderLogicTest.planPageMetricProbeOrder_*` (restore page first, bounded probes)
 * - `PdfReaderLogicTest.visiblePageIndicesForPrefetch_*`
 * - `PdfReaderLogicTest.planPrefetchPageCount_*` / `planPrefetchPagesWithinBudget_*`
 *
 * These tests only pin that the viewer/open path actually consumes that logic, so a later
 * refactor cannot silently restore the old cover-page scan or a one-visible-page prefetch budget.
 */
class PdfRenderPathWiringTest {

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = source.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return source.substring(start, end)
    }

    @Test
    fun openProbesTheRestorePageBeforePublishingReady() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")
        val open = blockBetween(
            viewer,
            "LaunchedEffect(pdfFile.absolutePath, currentAttachment.key, retryNonce, reloadToken) {",
            "DisposableEffect(activeRenderer, context)"
        )

        val probe = open.indexOf("opened.probeInitialPageMetrics(initialPage)")
        val ready = open.indexOf("loadState = PdfDocumentLoadState.Ready(opened)")
        assertTrue("the restore/visible page must be probed while opening", probe >= 0)
        assertTrue("Ready must only be published after the initial probe", ready > probe)
        assertFalse(
            "the open path must not hard-code the old cover-page probe",
            open.contains("probeInitialPageMetrics(0)")
        )
        assertTrue(
            "an open that loses ownership must close the renderer it just created",
            open.contains("opened.close()")
        )
    }

    @Test
    fun backgroundProbeTracksTheVisiblePageInsteadOfSweepingTheDocument() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")
        val block = blockBetween(
            viewer,
            "LaunchedEffect(activeRenderer, currentPageIndex) {",
            "// Scroll to initial or transferred page"
        )

        assertTrue(
            "background probing must start at the current reading position",
            block.contains("renderer.probeNearbyPageMetrics(startPageIndex = currentPageIndex)")
        )
        assertFalse(
            "background probing must not restart from page 0",
            block.contains("probeNearbyPageMetrics(startPageIndex = 0)")
        )
    }

    @Test
    fun prefetchReservesVisiblePagesAndTouchesThemBeforeWarmingNeighbours() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")
        val block = blockBetween(
            viewer,
            "val visiblePages = visiblePageIndicesForPrefetch(",
            "val rowCount ="
        )

        assertTrue("the prefetch window must be cache-budgeted", block.contains("planPrefetchPageCount("))
        assertTrue(
            "the largest visible page must drive the per-page estimate",
            block.contains("visiblePageBytes = perPageBytes")
        )
        assertTrue(
            "mixed-size pages must be trimmed per candidate",
            block.contains("planPrefetchPagesWithinBudget(")
        )

        val touch = block.indexOf("visiblePages.forEach(renderer::touchPage)")
        val prefetch = block.indexOf("renderer.prefetchPage(")
        assertTrue("visible pages must be touched before prefetch inserts", touch >= 0)
        assertTrue("the visible-page touch must precede every prefetch", prefetch > touch)
    }

    @Test
    fun rendererOpenStaysCheapAndCancelledRendersAreNeverCached() {
        val renderer = source("ui/pdf/PdfPageRenderer.kt")

        val open = blockBetween(
            renderer,
            "suspend fun open(file: File, strings: AppStrings): Result<PdfPageRenderer> {",
            "private fun computeCacheCapacityKb()"
        )
        assertFalse("open must not scan pages", open.contains("openPage("))
        assertFalse("open must not probe metrics", open.contains("probeInitialPageMetrics"))
        assertTrue(
            "pageCount still comes from the native renderer",
            open.contains("nativeRenderer.pageCount")
        )

        val render = blockBetween(renderer, "suspend fun renderPage(", "fun touchPage(")
        assertTrue(
            "a cancelled render must not run the fallback trim",
            render.contains("if (!currentCoroutineContext().isActive) return@withContext null")
        )
        assertTrue(
            "only an active render may insert into the LRU",
            render.contains("if (currentCoroutineContext().isActive) {")
        )
        assertTrue(render.contains("bitmapCache.put(cacheKey, rendered)"))
    }
}
