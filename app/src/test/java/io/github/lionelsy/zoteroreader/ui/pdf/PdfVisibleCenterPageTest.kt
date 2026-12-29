package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for resolving the current page from the visible viewport center:
 * the row that actually contains the visible center wins over a shorter neighbouring row
 * whose center happens to be nearer, zoom/pan map the screen center back to layout coordinates,
 * and a spread anchor keeps an explicitly opened or jumped page inside its row.
 */
class PdfVisibleCenterPageTest {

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

    private data class VisibleRow(val index: Int, val offset: Int, val size: Int)

    private fun layoutOf(
        rows: List<VisibleRow>,
        viewportStartOffset: Int = 0,
        viewportEndOffset: Int = 1000
    ): LazyListLayoutInfo = FakeLayoutInfo(
        visibleItemsInfo = rows.map { FakeListItemInfo(it.index, it.offset, it.size) },
        viewportStartOffset = viewportStartOffset,
        viewportEndOffset = viewportEndOffset
    )

    private class FakeProbeHandle : PdfMetricProbeHandle {
        val probedNearbyStartPages = mutableListOf<Int>()

        override suspend fun probeInitialPageMetrics(target: PdfInitialProbeTarget) = Unit

        override suspend fun probeNearbyPageMetrics(start: PdfNearbyProbeStart) {
            probedNearbyStartPages += start.pageIndex
        }
    }

    @Test
    fun visibleCenterUsesTheRowContainingItInsteadOfTheNearestRowCenter() {
        val shortCoverThenTallPage = resolveCenteredRowIndex(
            firstVisibleItemIndex = 0,
            layoutInfo = FakeLayoutInfo(
                visibleItemsInfo = listOf(
                    FakeListItemInfo(index = 0, offset = 0, size = 80),
                    FakeListItemInfo(index = 1, offset = 80, size = 2000)
                ),
                viewportStartOffset = 0,
                viewportEndOffset = 300
            )
        )
        assertEquals(
            "the visible center 150 falls inside row 1 (80..2080), not row 0",
            1,
            shortCoverThenTallPage
        )

        val tallSecondRowAfterShortFirst = resolveCenteredRowIndex(
            firstVisibleItemIndex = 0,
            layoutInfo = FakeLayoutInfo(
                visibleItemsInfo = listOf(
                    FakeListItemInfo(index = 0, offset = 0, size = 100),
                    FakeListItemInfo(index = 1, offset = 100, size = 2000)
                ),
                viewportStartOffset = 0,
                viewportEndOffset = 400
            )
        )
        assertEquals(
            "the visible center 200 falls inside row 1 (100..2100), not row 0",
            1,
            tallSecondRowAfterShortFirst
        )
    }

    @Test
    fun zoomAndPanMapTheScreenCenterBackToLayoutCoordinates() {
        val layout = layoutOf(
            listOf(
                VisibleRow(index = 0, offset = 0, size = 400),
                VisibleRow(index = 1, offset = 400, size = 400),
                VisibleRow(index = 2, offset = 800, size = 400)
            ),
            viewportStartOffset = 0,
            viewportEndOffset = 1000
        )
        assertEquals(
            "2x zoom panned down by 300 maps the screen center to 500 - 300/2 = 350 (row 0)",
            0,
            resolveCenteredRowIndex(0, layout, zoomScale = 2f, zoomOffsetY = 300f)
        )
        assertEquals(
            "2x zoom panned up by 700 maps the screen center to 500 + 700/2 = 850 (row 2)",
            2,
            resolveCenteredRowIndex(0, layout, zoomScale = 2f, zoomOffsetY = -700f)
        )
        assertEquals(
            "the untransformed viewport center 500 lies in row 1",
            1,
            resolveCenteredRowIndex(0, layout)
        )

        val twoRows = layoutOf(
            listOf(
                VisibleRow(index = 0, offset = 0, size = 700),
                VisibleRow(index = 1, offset = 700, size = 700)
            ),
            viewportStartOffset = 0,
            viewportEndOffset = 700
        )
        assertEquals(
            "at the 3.5x ceiling 350 + 700/3.5 = 550 lies in row 0",
            0,
            resolveCenteredRowIndex(0, twoRows, zoomScale = 3.5f, zoomOffsetY = -700f)
        )
        assertEquals(
            "at the 3.5x ceiling 350 + 2100/3.5 = 950 lies in row 1",
            1,
            resolveCenteredRowIndex(0, twoRows, zoomScale = 3.5f, zoomOffsetY = -2100f)
        )
    }

    @Test
    fun zoomPannedPageMatchesTheVisibleCenterPage() {
        val layout = layoutOf(
            listOf(
                VisibleRow(index = 0, offset = 0, size = 400),
                VisibleRow(index = 1, offset = 400, size = 400),
                VisibleRow(index = 2, offset = 800, size = 400)
            ),
            viewportStartOffset = 0,
            viewportEndOffset = 1000
        )
        val pannedRow = resolveCenteredRowIndex(0, layout, zoomScale = 2f, zoomOffsetY = 300f)
        assertEquals(0, resolveCurrentPageIndex(pannedRow, pageCount = 20, isTwoPageSpread = false))
        val unzoomedRow = resolveCenteredRowIndex(0, layout)
        assertEquals(1, resolveCurrentPageIndex(unzoomedRow, pageCount = 20, isTwoPageSpread = false))
    }

    @Test
    fun invalidZoomValuesFallBackToAnUntransformedViewport() {
        val layout = layoutOf(
            listOf(
                VisibleRow(index = 0, offset = 0, size = 400),
                VisibleRow(index = 1, offset = 400, size = 400),
                VisibleRow(index = 2, offset = 800, size = 400)
            ),
            viewportStartOffset = 0,
            viewportEndOffset = 1000
        )
        assertEquals(
            "a non-positive scale falls back to 1x, so offset 500 maps the center to 0 (row 0)",
            0,
            resolveCenteredRowIndex(0, layout, zoomScale = 0f, zoomOffsetY = 500f)
        )
        assertEquals(0, resolveCenteredRowIndex(0, layout, zoomScale = -2f, zoomOffsetY = 500f))
        assertEquals(0, resolveCenteredRowIndex(0, layout, zoomScale = Float.NaN, zoomOffsetY = 500f))
        assertEquals(
            0,
            resolveCenteredRowIndex(0, layout, zoomScale = Float.POSITIVE_INFINITY, zoomOffsetY = 500f)
        )
        assertEquals(
            "a non-finite offset falls back to 0, leaving the center at 500 (row 1)",
            1,
            resolveCenteredRowIndex(0, layout, zoomScale = 2f, zoomOffsetY = Float.NaN)
        )
        assertEquals(
            1,
            resolveCenteredRowIndex(0, layout, zoomScale = 2f, zoomOffsetY = Float.POSITIVE_INFINITY)
        )
        assertEquals(
            1,
            resolveCenteredRowIndex(0, layout, zoomScale = 2f, zoomOffsetY = Float.NEGATIVE_INFINITY)
        )
    }

    @Test
    fun fallbackToNearestRowCenterOnlyWhenNoRowContainsTheVisibleCenter() {
        val rowsWithGap = layoutOf(
            listOf(
                VisibleRow(index = 0, offset = 0, size = 100),
                VisibleRow(index = 1, offset = 300, size = 100)
            ),
            viewportStartOffset = 0,
            viewportEndOffset = 200
        )
        assertEquals(
            "center 100 falls in the gap; the nearest row center is row 0's",
            0,
            resolveCenteredRowIndex(0, rowsWithGap)
        )

        val adjacent = layoutOf(
            listOf(
                VisibleRow(index = 0, offset = 0, size = 400),
                VisibleRow(index = 1, offset = 400, size = 400)
            ),
            viewportStartOffset = 0,
            viewportEndOffset = 800
        )
        assertEquals(
            "center 400 is the shared boundary and belongs to the row starting there",
            1,
            resolveCenteredRowIndex(0, adjacent)
        )

        val emptyRows = FakeLayoutInfo(emptyList(), 0, 800)
        assertEquals(
            "an unlaid-out list keeps the first visible item index",
            6,
            resolveCenteredRowIndex(6, emptyRows, zoomScale = 2f, zoomOffsetY = 123f)
        )
    }

    @Test
    fun spreadAnchorKeepsAnExplicitOddPageInsideItsRow() {
        assertEquals(8, resolveCurrentPageIndex(4, pageCount = 20, isTwoPageSpread = true))
        assertEquals(
            9,
            resolveCurrentPageIndex(4, pageCount = 20, isTwoPageSpread = true, anchorPageIndex = 9)
        )
        assertEquals(
            8,
            resolveCurrentPageIndex(4, pageCount = 20, isTwoPageSpread = true, anchorPageIndex = 8)
        )
        assertEquals(
            "the anchor only applies while it belongs to the centered row",
            8,
            resolveCurrentPageIndex(4, pageCount = 20, isTwoPageSpread = true, anchorPageIndex = 10)
        )
        assertEquals(
            8,
            resolveCurrentPageIndex(4, pageCount = 20, isTwoPageSpread = true, anchorPageIndex = 7)
        )
        assertEquals(
            "scrolling to another row reports that row's left page",
            4,
            resolveCurrentPageIndex(2, pageCount = 20, isTwoPageSpread = true, anchorPageIndex = 9)
        )
        assertEquals(
            "coming back to the anchored row reports the anchored page again",
            9,
            resolveCurrentPageIndex(4, pageCount = 20, isTwoPageSpread = true, anchorPageIndex = 9)
        )
    }

    @Test
    fun spreadAnchorAndBoundsHandleTheLastPageAndOutOfRangeValues() {
        assertEquals(
            0,
            resolveCurrentPageIndex(0, pageCount = 0, isTwoPageSpread = true, anchorPageIndex = 0)
        )
        assertEquals(
            0,
            resolveCurrentPageIndex(3, pageCount = -1, isTwoPageSpread = false, anchorPageIndex = 3)
        )
        assertEquals(
            "spread row 3 on a 6-page document clamps to the last page without a matching anchor",
            5,
            resolveCurrentPageIndex(3, pageCount = 6, isTwoPageSpread = true)
        )
        assertEquals(
            5,
            resolveCurrentPageIndex(3, pageCount = 6, isTwoPageSpread = true, anchorPageIndex = 5)
        )
        assertEquals(
            18,
            resolveCurrentPageIndex(9, pageCount = 19, isTwoPageSpread = true)
        )
        assertEquals(
            18,
            resolveCurrentPageIndex(9, pageCount = 19, isTwoPageSpread = true, anchorPageIndex = 18)
        )
        assertEquals(
            "an anchor outside the document never wins over the clamped row page",
            18,
            resolveCurrentPageIndex(9, pageCount = 19, isTwoPageSpread = true, anchorPageIndex = 19)
        )
        assertEquals(
            0,
            resolveCurrentPageIndex(0, pageCount = 2, isTwoPageSpread = true, anchorPageIndex = 5)
        )
        assertEquals(
            0,
            resolveCurrentPageIndex(0, pageCount = 1, isTwoPageSpread = true, anchorPageIndex = -2)
        )
        assertEquals(0, resolveCurrentPageIndex(-3, pageCount = 10, isTwoPageSpread = true))
        assertEquals(9, resolveCurrentPageIndex(99, pageCount = 10, isTwoPageSpread = true))
    }

    @Test
    fun singlePageResolutionIgnoresTheSpreadAnchorAndClampsTheRow() {
        assertEquals(
            3,
            resolveCurrentPageIndex(3, pageCount = 10, isTwoPageSpread = false, anchorPageIndex = 7)
        )
        assertEquals(0, resolveCurrentPageIndex(-2, pageCount = 10, isTwoPageSpread = false))
        assertEquals(9, resolveCurrentPageIndex(99, pageCount = 10, isTwoPageSpread = false))
        assertEquals(0, resolveCurrentPageIndex(0, pageCount = 0, isTwoPageSpread = false))
    }

    @Test
    fun leavingTheSpreadUsesTheAnchoredRightPageAsTheSinglePageRow() {
        val anchoredRight = PdfSplitLayoutPolicy.planModeSwitch(
            previousRowIndex = 4,
            wasTwoPageSpread = true,
            nowTwoPageSpread = false,
            totalPages = 20,
            anchorPageIndex = 9
        )
        assertEquals(9, anchoredRight.targetRow)
        assertEquals(9, anchoredRight.anchorPageIndex)

        val leftPage = PdfSplitLayoutPolicy.planModeSwitch(
            previousRowIndex = 4,
            wasTwoPageSpread = true,
            nowTwoPageSpread = false,
            totalPages = 20,
            anchorPageIndex = 8
        )
        assertEquals(8, leftPage.targetRow)
        assertEquals(8, leftPage.anchorPageIndex)

        val unanchored = PdfSplitLayoutPolicy.planModeSwitch(
            previousRowIndex = 4,
            wasTwoPageSpread = true,
            nowTwoPageSpread = false,
            totalPages = 20
        )
        assertEquals(8, unanchored.targetRow)
        assertEquals(8, unanchored.anchorPageIndex)

        val anchorFromAnotherRow = PdfSplitLayoutPolicy.planModeSwitch(
            previousRowIndex = 4,
            wasTwoPageSpread = true,
            nowTwoPageSpread = false,
            totalPages = 20,
            anchorPageIndex = 10
        )
        assertEquals(8, anchorFromAnotherRow.targetRow)
        assertEquals(8, anchorFromAnotherRow.anchorPageIndex)
    }

    @Test
    fun rowForModeSwitchHonoursTheAnchorOnlyWhenLeavingItsSpreadRow() {
        assertEquals(
            9,
            PdfSplitLayoutPolicy.rowForModeSwitch(4, true, false, 20, anchorPageIndex = 9)
        )
        assertEquals(
            8,
            PdfSplitLayoutPolicy.rowForModeSwitch(4, true, false, 20, anchorPageIndex = 8)
        )
        assertEquals(8, PdfSplitLayoutPolicy.rowForModeSwitch(4, true, false, 20))
        assertEquals(
            "entering a spread still converts the row, not an anchor page",
            5,
            PdfSplitLayoutPolicy.rowForModeSwitch(11, false, true, 20, anchorPageIndex = 0)
        )
        assertEquals(
            "staying in a spread still converts the row",
            4,
            PdfSplitLayoutPolicy.rowForModeSwitch(4, true, true, 20, anchorPageIndex = 9)
        )
        assertEquals(
            6,
            PdfSplitLayoutPolicy.rowForModeSwitch(99, true, false, 7, anchorPageIndex = 6)
        )
    }

    @Test
    fun enteringTheSpreadAnchorsTheCurrentSinglePageAndRoundTrips() {
        val enteringFromOdd = PdfSplitLayoutPolicy.planModeSwitch(
            previousRowIndex = 11,
            wasTwoPageSpread = false,
            nowTwoPageSpread = true,
            totalPages = 20
        )
        assertEquals(5, enteringFromOdd.targetRow)
        assertEquals(11, enteringFromOdd.anchorPageIndex)
        assertEquals(
            11,
            resolveCurrentPageIndex(
                centeredRowIndex = enteringFromOdd.targetRow,
                pageCount = 20,
                isTwoPageSpread = true,
                anchorPageIndex = enteringFromOdd.anchorPageIndex
            )
        )
        val leaving = PdfSplitLayoutPolicy.planModeSwitch(
            previousRowIndex = 5,
            wasTwoPageSpread = true,
            nowTwoPageSpread = false,
            totalPages = 20,
            anchorPageIndex = enteringFromOdd.anchorPageIndex
        )
        assertEquals(11, leaving.targetRow)
        assertEquals(11, leaving.anchorPageIndex)

        val enteringFromEven = PdfSplitLayoutPolicy.planModeSwitch(10, false, true, 20)
        assertEquals(5, enteringFromEven.targetRow)
        assertEquals(10, enteringFromEven.anchorPageIndex)

        val staying = PdfSplitLayoutPolicy.planModeSwitch(4, true, true, 20, anchorPageIndex = 9)
        assertEquals(4, staying.targetRow)
        assertEquals(9, staying.anchorPageIndex)

        val empty = PdfSplitLayoutPolicy.planModeSwitch(4, true, false, 0, anchorPageIndex = 9)
        assertEquals(0, empty.targetRow)
        assertEquals(-1, empty.anchorPageIndex)

        val clampedEntering = PdfSplitLayoutPolicy.planModeSwitch(99, false, true, 7)
        assertEquals(3, clampedEntering.targetRow)
        assertEquals(6, clampedEntering.anchorPageIndex)
        assertEquals(
            6,
            resolveCurrentPageIndex(3, pageCount = 7, isTwoPageSpread = true, anchorPageIndex = 6)
        )
    }

    @Test
    fun landingOnAnOddSpreadPageRecordsThatPageInsteadOfTheRowLeftPage() {
        val landing = resolvePdfViewerLanding(
            initialPage = 9,
            totalPages = 20,
            pendingTransfer = null,
            targetAttachmentKey = "A"
        )
        assertEquals(9, landing.pageIndex)
        val targetRow = landing.pageIndex / 2
        assertEquals(4, targetRow)
        assertEquals(
            "the debounced write after landing must persist page 9, not 8",
            9,
            resolveCurrentPageIndex(
                centeredRowIndex = targetRow,
                pageCount = 20,
                isTwoPageSpread = true,
                anchorPageIndex = landing.pageIndex
            )
        )
    }

    @Test
    fun attachmentSwitchFromAnchoredSpreadKeepsTheAnchoredPageForOldKeyFlush() {
        val oldRenderer = Any()
        val newRenderer = Any()

        // (a) Spread row 4 shows pages 8 and 9; page 9 was explicitly opened and is anchored.
        val anchoredPage = resolveCurrentPageIndex(
            centeredRowIndex = 4,
            pageCount = 20,
            isTwoPageSpread = true,
            anchorPageIndex = 9
        )
        assertEquals(9, anchoredPage)

        // (b) The old attachment's flush effect writes page 9 under the old attachment key.
        val flushed = mutableListOf<Pair<String, Int>>()
        flushLivePdfPage(
            pageCount = 20,
            currentPageIndex = anchoredPage,
            activeRenderer = oldRenderer,
            settledRenderer = oldRenderer,
            onPageChanged = { page, _ -> flushed += "A" to page }
        )
        assertEquals(listOf("A" to 9), flushed)

        // (c) While the new attachment is loading it has no pages, so neither the debounced
        // write nor the flush guard may write the old page under the new attachment.
        assertFalse(
            shouldPersistPdfProgress(
                pageCount = 0,
                activeRenderer = oldRenderer,
                settledRenderer = oldRenderer
            )
        )
        assertFalse(
            shouldPersistPdfProgress(
                pageCount = 0,
                activeRenderer = newRenderer,
                settledRenderer = oldRenderer
            )
        )
        flushed.clear()
        flushLivePdfPage(
            pageCount = 0,
            currentPageIndex = anchoredPage,
            activeRenderer = newRenderer,
            settledRenderer = oldRenderer,
            onPageChanged = { page, _ -> flushed += "B" to page }
        )
        assertTrue("a renderer with no pages must not flush progress", flushed.isEmpty())

        // (d) The new renderer lands on its own page 3 (row 1) and the anchor follows.
        val landing = resolvePdfViewerLanding(
            initialPage = 3,
            totalPages = 20,
            pendingTransfer = null,
            targetAttachmentKey = "B"
        )
        assertEquals(3, landing.pageIndex)
        val newRow = landing.pageIndex / 2
        assertEquals(1, newRow)
        assertEquals(
            3,
            resolveCurrentPageIndex(
                centeredRowIndex = newRow,
                pageCount = 20,
                isTwoPageSpread = true,
                anchorPageIndex = landing.pageIndex
            )
        )
    }

    @Test
    fun backgroundProbeUsesZoomPanAndSpreadAnchor() {
        val handle = FakeProbeHandle()
        val layout = layoutOf(
            listOf(
                VisibleRow(index = 0, offset = 0, size = 400),
                VisibleRow(index = 1, offset = 400, size = 400),
                VisibleRow(index = 2, offset = 800, size = 400)
            ),
            viewportStartOffset = 0,
            viewportEndOffset = 1000
        )
        runBlocking {
            probeNearbyMetricsForViewport(
                firstVisibleItemIndex = 0,
                layoutInfo = layout,
                pageCount = 20,
                isTwoPageSpread = true,
                probeHandle = handle
            )
            probeNearbyMetricsForViewport(
                firstVisibleItemIndex = 0,
                layoutInfo = layout,
                pageCount = 20,
                isTwoPageSpread = true,
                probeHandle = handle,
                zoomScale = 2f,
                zoomOffsetY = 300f
            )
            probeNearbyMetricsForViewport(
                firstVisibleItemIndex = 0,
                layoutInfo = layout,
                pageCount = 20,
                isTwoPageSpread = true,
                probeHandle = handle,
                zoomScale = 2f,
                zoomOffsetY = 300f,
                anchorPageIndex = 1
            )
            probeNearbyMetricsForViewport(
                firstVisibleItemIndex = 0,
                layoutInfo = layout,
                pageCount = 20,
                isTwoPageSpread = true,
                probeHandle = handle,
                anchorPageIndex = 3
            )
            probeNearbyMetricsForListState(
                listState = LazyListState(firstVisibleItemIndex = 4),
                pageCount = 20,
                isTwoPageSpread = true,
                probeHandle = handle,
                anchorPageIndex = 9
            )
            probeNearbyMetricsForListState(
                listState = LazyListState(firstVisibleItemIndex = 4),
                pageCount = 20,
                isTwoPageSpread = true,
                probeHandle = handle
            )
        }
        assertEquals(listOf(2, 0, 1, 3, 9, 8), handle.probedNearbyStartPages)
    }

    @Test
    fun healthShortPageLanding() {
        val target = 4
        val layout = layoutOf(List(4) { VisibleRow(target + it, it * 203, 191) }, -100, 700)
        val row = resolveCenteredRowIndex(target, layout)
        val result = resolveCurrentPageIndex(row, 25, false, target)
        assertEquals("current page after top-aligned jump", target, result)
    }

    @Test
    fun singlePageShortPageLandingAtCoverKeepsTheTargetPage() {
        val layout = layoutOf(List(4) { VisibleRow(it, it * 203, 191) }, -100, 700)
        val row = resolveCenteredRowIndex(0, layout)
        assertEquals("viewport center lands on row 1", 1, row)
        assertEquals(0, resolveCurrentPageIndex(row, 25, false, anchorPageIndex = 0))
    }

    @Test
    fun singlePageShortPageLandingShiftsByMoreThanOneRowWhenTheViewportIsTall() {
        val target = 4
        val layout = layoutOf(List(5) { VisibleRow(target + it, it * 203, 191) }, -100, 1100)
        val row = resolveCenteredRowIndex(target, layout)
        assertEquals(6, row)
        assertEquals(target, resolveCurrentPageIndex(row, 25, false, target))
    }
}
