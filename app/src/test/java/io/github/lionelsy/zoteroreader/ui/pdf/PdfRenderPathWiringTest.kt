package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * JVM behaviour tests for the PDF open, metric-probe, prefetch and render-cache path:
 * the open lifecycle probes the restore page before publishing Ready and closes an open that
 * lost ownership; background probing follows the current page; prefetch is cache-budgeted and
 * touches visible pages before warming neighbours; and the renderer opens without scanning pages
 * while a cancelled render never trims or enters the cache.
 */
class PdfRenderPathWiringTest {

    private class FakeRenderer(
        val name: String = "renderer",
        private val events: MutableList<String>? = null
    ) : PdfMetricProbeHandle {
        val probedInitialPages = mutableListOf<Int>()
        val probedNearbyStartPages = mutableListOf<Int>()
        var closeCount = 0

        override suspend fun probeInitialPageMetrics(target: PdfInitialProbeTarget) {
            events?.add("probe")
            probedInitialPages += target.pageIndex
        }

        override suspend fun probeNearbyPageMetrics(start: PdfNearbyProbeStart) {
            probedNearbyStartPages += start.pageIndex
        }

        fun close() {
            closeCount++
        }
    }

    private class FakeListItemInfo(
        override val index: Int,
        override val offset: Int,
        override val size: Int
    ) : LazyListItemInfo {
        override val key: Any get() = index
    }

    private class FakeLayoutInfo(
        override val visibleItemsInfo: List<LazyListItemInfo>,
        override val viewportStartOffset: Int,
        override val viewportEndOffset: Int
    ) : LazyListLayoutInfo {
        override val totalItemsCount: Int get() = visibleItemsInfo.size
    }

    private class FakeNativeDocument(val pageCount: Int, val countFailure: Throwable? = null) {
        var openPageCalls = 0
        var probeCalls = 0
        var closeCalls = 0
        val pageCountReads = mutableListOf<Int>()

        fun readPageCount(): Int {
            pageCountReads += pageCount
            countFailure?.let { throw it }
            return pageCount
        }

        fun openPage(index: Int) {
            openPageCalls++
        }

        fun probeInitialPageMetrics() {
            probeCalls++
        }

        fun close() {
            closeCalls++
        }
    }

    @Test
    fun openProbesTheRestorePageBeforePublishingReady() {
        val events = mutableListOf<String>()
        val lifecycle = PdfDocumentRenderLifecycle<FakeRenderer> { it.close() }
        val scenarios = listOf(
            // Fresh open of an annotation jump: the session's saved page is 4, the jump is 39.
            resolvePdfLandingPage(initialPage = 39, latestSessionPage = 4, resumes = false) to 39,
            // A rebuilt reader resumes the page the session already reached, not its open page.
            resolvePdfLandingPage(initialPage = 0, latestSessionPage = 40, resumes = true) to 40,
            // An in-reader redownload reopens where the user read to.
            resolvePdfLandingPage(initialPage = 12, latestSessionPage = 55, resumes = true) to 55
        )
        for ((restorePage, expectedProbePage) in scenarios) {
            events.clear()
            val renderer = FakeRenderer(events = events)
            runBlocking {
                openPdfDocumentProbingInitialPage(
                    lifecycle = lifecycle,
                    initialPage = restorePage,
                    probeHandle = { it },
                    onLoading = { events += "loading" },
                    open = {
                        events += "open"
                        Result.success(renderer)
                    },
                    isActive = { true },
                    onError = { fail("unexpected open failure: $it") },
                    onReady = {
                        events += "ready:${it.name}"
                    }
                )
            }
            assertTrue("Loading must be published before the open starts", events.indexOf("loading") < events.indexOf("open"))
            val probe = events.indexOf("probe")
            val ready = events.indexOf("ready:renderer")
            assertTrue("the restore/visible page must be probed while opening", probe >= 0)
            assertTrue("Ready must only be published after the initial probe", ready > probe)
            assertEquals(
                "the restore/visible page is probed, not the cover",
                listOf(expectedProbePage),
                renderer.probedInitialPages
            )
            assertFalse(
                "the open path must not hard-code the old cover-page probe",
                renderer.probedInitialPages.contains(0)
            )
        }

        val stale = FakeRenderer("stale")
        var staleReady = false
        runBlocking {
            openPdfDocumentProbingInitialPage(
                lifecycle = lifecycle,
                initialPage = scenarios.last().first,
                probeHandle = { stale },
                onLoading = {},
                open = { Result.success(stale) },
                isActive = { false },
                onError = { fail("stale open is not an error") },
                onReady = { staleReady = true }
            )
        }
        assertEquals("an open that loses ownership closes the renderer it just created", 1, stale.closeCount)
        assertTrue("a stale open must not probe", stale.probedInitialPages.isEmpty())
        assertFalse(staleReady)
        assertNull(lifecycle.activeRenderer)
    }

    @Test
    fun backgroundProbeTracksTheVisiblePageInsteadOfSweepingTheDocument() {
        val renderer = FakeRenderer()
        val rowsAroundRow2 = listOf(
            FakeListItemInfo(index = 1, offset = -500, size = 1000),
            FakeListItemInfo(index = 2, offset = 500, size = 1000),
            FakeListItemInfo(index = 3, offset = 1500, size = 1000)
        )
        val rowsAroundRow3 = listOf(
            FakeListItemInfo(index = 2, offset = -500, size = 1000),
            FakeListItemInfo(index = 3, offset = 500, size = 1000),
            FakeListItemInfo(index = 4, offset = 1500, size = 1000)
        )
        val rowsAroundRow5 = listOf(
            FakeListItemInfo(index = 4, offset = -500, size = 1000),
            FakeListItemInfo(index = 5, offset = 500, size = 1000),
            FakeListItemInfo(index = 6, offset = 1500, size = 1000)
        )
        runBlocking {
            probeVisiblePage(renderer, rowsAroundRow2, pageCount = 10, isTwoPageSpread = false)
            probeVisiblePage(renderer, rowsAroundRow5, pageCount = 10, isTwoPageSpread = false)
            probeVisiblePage(renderer, rowsAroundRow2, pageCount = 20, isTwoPageSpread = true)
            // Spread row 3 on a 6-page document clamps to the last page (5).
            probeVisiblePage(renderer, rowsAroundRow3, pageCount = 6, isTwoPageSpread = true)
            // Before the list is laid out, the probe follows the first visible item index.
            probeNearbyMetricsForListState(
                listState = LazyListState(firstVisibleItemIndex = 3),
                pageCount = 10,
                isTwoPageSpread = false,
                probeHandle = renderer
            )
        }
        assertEquals(
            "background probing starts at the page under the viewport center",
            listOf(2, 5, 4, 5, 3),
            renderer.probedNearbyStartPages
        )
        assertFalse(
            "background probing must not restart from page 0",
            renderer.probedNearbyStartPages.contains(0)
        )
    }

    private suspend fun probeVisiblePage(
        renderer: FakeRenderer,
        visibleRows: List<LazyListItemInfo>,
        pageCount: Int,
        isTwoPageSpread: Boolean
    ) {
        probeNearbyMetricsForViewport(
            firstVisibleItemIndex = visibleRows.first().index,
            layoutInfo = FakeLayoutInfo(
                visibleItemsInfo = visibleRows,
                viewportStartOffset = 0,
                viewportEndOffset = 1500
            ),
            pageCount = pageCount,
            isTwoPageSpread = isTwoPageSpread,
            probeHandle = renderer
        )
    }

    @Test
    fun prefetchReservesVisiblePagesAndTouchesThemBeforeWarmingNeighbours() {
        val sizes = mapOf(
            2 to 100L,
            3 to 100L,
            4 to 300L,
            5 to 500L,
            6 to 100L,
            7 to 100L
        )
        val actions = planPrefetchActions(
            currentPageIndex = 4,
            pageCount = 20,
            isTwoPageSpread = true,
            cacheCapacityBytes = 1500L,
            estimatedBitmapBytes = { page -> sizes[page] ?: 100L }
        )
        assertEquals(
            "the largest visible page drives the estimate and the visible pages are touched first",
            listOf(
                PdfPrefetchAction.Touch(4),
                PdfPrefetchAction.Touch(5),
                PdfPrefetchAction.Prefetch(6)
            ),
            actions
        )

        val firstPrefetch = actions.indexOfFirst { it is PdfPrefetchAction.Prefetch }
        assertTrue("visible pages must be touched before any prefetch", firstPrefetch > 0)
        assertTrue(actions.take(firstPrefetch).all { it is PdfPrefetchAction.Touch })
        assertEquals(listOf(4, 5), actions.take(firstPrefetch).map { (it as PdfPrefetchAction.Touch).pageIndex })
        assertTrue(actions.drop(firstPrefetch).all { it is PdfPrefetchAction.Prefetch })

        val trimmed = planPrefetchActions(
            currentPageIndex = 4,
            pageCount = 20,
            isTwoPageSpread = true,
            cacheCapacityBytes = 2200L,
            estimatedBitmapBytes = { page ->
                when (page) {
                    4 -> 500L
                    5 -> 500L
                    6 -> 1500L
                    7 -> 200L
                    else -> 100L
                }
            }
        )
        assertEquals(
            "mixed-size candidates are trimmed individually within the cache budget",
            listOf(
                PdfPrefetchAction.Touch(4),
                PdfPrefetchAction.Touch(5),
                PdfPrefetchAction.Prefetch(7)
            ),
            trimmed
        )
        assertFalse(trimmed.contains(PdfPrefetchAction.Prefetch(6)))
    }

    @Test
    fun rendererOpenStaysCheapAndCancelledRendersAreNeverCached() {
        val document = FakeNativeDocument(pageCount = 7)
        val created = mutableListOf<Pair<FakeNativeDocument, Int>>()
        val renderer = openPdfRendererDocument<FakeNativeDocument, String>(
            openDocument = { document },
            readPageCount = { it.readPageCount() },
            closeDocument = { it.close() },
            pageCountFailure = { t -> IllegalStateException("page count failed", t) },
            emptyDocumentFailure = { IllegalStateException("no pages") },
            createRenderer = { native, count ->
                created += native to count
                "renderer:$count"
            }
        )
        assertEquals("renderer:7", renderer)
        assertEquals(listOf(document to 7), created)
        assertEquals("open must not scan pages", 0, document.openPageCalls)
        assertEquals("open must not probe metrics", 0, document.probeCalls)
        assertEquals("a successful open does not close the document", 0, document.closeCalls)
        assertEquals("pageCount still comes from the native document", listOf(7), document.pageCountReads)

        val empty = FakeNativeDocument(pageCount = 0)
        try {
            openPdfRendererDocument<FakeNativeDocument, String>(
                openDocument = { empty },
                readPageCount = { it.readPageCount() },
                closeDocument = { it.close() },
                pageCountFailure = { t -> IllegalStateException("page count failed", t) },
                emptyDocumentFailure = { IllegalStateException("no pages") },
                createRenderer = { _, _ -> throw AssertionError("an empty document must not create a renderer") }
            )
            fail("an empty document must fail")
        } catch (e: IllegalStateException) {
            assertEquals("no pages", e.message)
        }
        assertEquals("an empty document is closed before failing", 1, empty.closeCalls)

        val countFailure = IllegalArgumentException("bad page count")
        val broken = FakeNativeDocument(pageCount = 5, countFailure = countFailure)
        try {
            openPdfRendererDocument<FakeNativeDocument, String>(
                openDocument = { broken },
                readPageCount = { it.readPageCount() },
                closeDocument = { it.close() },
                pageCountFailure = { t -> IllegalStateException("page count failed", t) },
                emptyDocumentFailure = { IllegalStateException("no pages") },
                createRenderer = { _, _ -> throw AssertionError("a broken document must not create a renderer") }
            )
            fail("a page-count failure must fail")
        } catch (e: IllegalStateException) {
            assertSame(countFailure, e.cause)
        }
        assertEquals("a failed page count closes the document", 1, broken.closeCalls)

        assertEquals(
            PdfRenderFailureDecision.ABORT,
            PdfRenderCachePolicy.decideAfterRenderFailure(isActive = false)
        )
        assertEquals(
            PdfRenderFailureDecision.TRIM_AND_RETRY,
            PdfRenderCachePolicy.decideAfterRenderFailure(isActive = true)
        )
        assertTrue(
            PdfRenderCachePolicy.shouldCacheRendered(
                isActive = true,
                isRecycled = false,
                isClosed = false,
                isFullResolution = true
            )
        )
        assertFalse(
            "a cancelled render must not be cached",
            PdfRenderCachePolicy.shouldCacheRendered(
                isActive = false,
                isRecycled = false,
                isClosed = false,
                isFullResolution = true
            )
        )
        assertFalse(
            PdfRenderCachePolicy.shouldCacheRendered(
                isActive = true,
                isRecycled = true,
                isClosed = false,
                isFullResolution = true
            )
        )
        assertFalse(
            PdfRenderCachePolicy.shouldCacheRendered(
                isActive = true,
                isRecycled = false,
                isClosed = true,
                isFullResolution = true
            )
        )
        assertFalse(
            "only a full-resolution render may enter the LRU",
            PdfRenderCachePolicy.shouldCacheRendered(
                isActive = true,
                isRecycled = false,
                isClosed = false,
                isFullResolution = false
            )
        )
    }
}
