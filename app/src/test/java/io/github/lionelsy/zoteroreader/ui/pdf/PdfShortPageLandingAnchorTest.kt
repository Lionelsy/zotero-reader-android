package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H3-01 red-newapi behaviour tests for short-page programmatic landing (DESIGN-A §5.1 file B):
 * programmatic landing/mode/jump targets hold their page through short-page viewports until a real
 * user scroll releases them, short rows are centred only when their centre is not already visible,
 * exit flushes and background probes read the same anchored page, and the list-move state machine
 * consumes programmatic settle positions without dropping the anchor.
 *
 * The fixtures below are private copies local to this file because
 * [PdfVisibleCenterPageTest]'s private fixtures are not visible here. No test reads source text;
 * the Compose screen wiring of the non-pointer release (`LaunchedEffect(listState)` +
 * `snapshotFlow` -> `resolveProgrammaticListMove`) is `NOT-RUN-DEVICE` and is covered here only
 * through the pure state machine it calls.
 */
class PdfShortPageLandingAnchorTest {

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

    private class RecordingProbeHandle : PdfMetricProbeHandle {
        val probedStartPages = mutableListOf<Int>()

        override suspend fun probeInitialPageMetrics(target: PdfInitialProbeTarget) = Unit

        override suspend fun probeNearbyPageMetrics(start: PdfNearbyProbeStart) {
            probedStartPages += start.pageIndex
        }
    }

    private fun shortSpreadLayout(): LazyListLayoutInfo = layoutOf(
        listOf(
            VisibleRow(index = 2, offset = 0, size = 191),
            VisibleRow(index = 3, offset = 205, size = 191),
            VisibleRow(index = 4, offset = 410, size = 191)
        ),
        viewportStartOffset = -100,
        viewportEndOffset = 700
    )

    private fun shortSingleLayout(): LazyListLayoutInfo = layoutOf(
        listOf(
            VisibleRow(index = 4, offset = 0, size = 191),
            VisibleRow(index = 5, offset = 203, size = 191),
            VisibleRow(index = 6, offset = 406, size = 191),
            VisibleRow(index = 7, offset = 609, size = 191)
        ),
        viewportStartOffset = -100,
        viewportEndOffset = 700
    )

    private fun assertFloatEquals(message: String, expected: Float, actual: Float) {
        assertEquals(message, expected, actual, 0.0f)
    }

    @Test
    fun programmaticAnchorWinsForSpreadShortPageLandingAndReleaseFallsBackToCenter() {
        val c = PdfViewerScrollCoordinator<String>(initialMode = true)
        val plan = c.onRendererReady("R", 4, 25, true)!!
        val layout = shortSpreadLayout()
        val centered = resolveCenteredRowIndex(2, layout)

        assertEquals("spread landing row for page 4", 2, plan.targetRow)
        assertEquals("spread landing anchor page", 4, plan.anchorPage)
        assertEquals("programmatic anchor records the landing page", 4, c.programmaticAnchorPageIndex())
        assertTrue("a fresh programmatic anchor is active", c.hasActiveAnchor())
        assertEquals("short spread viewport centre lands on row 3", 3, centered)
        assertEquals(
            "the programmatic anchor wins over the centred row's left page",
            4,
            c.currentPageIndex(centered, 25, true, anchorPageIndex = plan.anchorPage)
        )

        c.onUserScrollStarted()
        assertEquals("user scroll releases the programmatic anchor", -1, c.programmaticAnchorPageIndex())
        assertFalse("no anchor remains after release", c.hasActiveAnchor())
        assertEquals(
            "after release the centred spread row reports its left page",
            6,
            c.currentPageIndex(centered, 25, true, anchorPageIndex = -1)
        )

        c.onUserScrollStarted()
        assertEquals("release is idempotent", -1, c.programmaticAnchorPageIndex())
        assertFalse("release keeps the anchor inactive", c.hasActiveAnchor())

        // L2 odd-anchor addendum: page 5 lands on spread row 2 and reports page 5 until release.
        val cOdd = PdfViewerScrollCoordinator<String>(initialMode = true)
        val planOdd = cOdd.onRendererReady("R", 5, 25, true)!!
        assertEquals("odd spread landing row for page 5", 2, planOdd.targetRow)
        assertEquals("odd spread landing anchor page", 5, planOdd.anchorPage)
        assertEquals(
            "the odd page anchor wins inside its spread row",
            5,
            cOdd.currentPageIndex(2, 25, true, anchorPageIndex = planOdd.anchorPage)
        )
        cOdd.onUserScrollStarted()
        assertFalse("releasing the odd anchor deactivates it", cOdd.hasActiveAnchor())
        assertEquals(
            "released odd spread landing falls back to the row's left page",
            4,
            cOdd.currentPageIndex(2, 25, true, anchorPageIndex = -1)
        )
    }

    @Test
    fun singlePageShortPageLandingStaysOnTargetUntilUserScrolls() {
        val c = PdfViewerScrollCoordinator<String>(initialMode = false)
        val plan = c.onRendererReady("R", 4, 25, false)!!
        val layout = shortSingleLayout()
        val centered = resolveCenteredRowIndex(4, layout)

        assertEquals("short single viewport centre lands on row 5", 5, centered)
        assertTrue("single-page landing activates the programmatic anchor", c.hasActiveAnchor())
        assertEquals(
            "the programmatic anchor keeps the landing page on a short single page",
            4,
            c.currentPageIndex(centered, 25, false, plan.anchorPage)
        )

        c.onUserScrollStarted()
        assertEquals(-1, c.programmaticAnchorPageIndex())
        assertFalse(c.hasActiveAnchor())
        assertEquals(
            "after release the centred row reports its own page",
            5,
            c.currentPageIndex(centered, 25, false, anchorPageIndex = -1)
        )

        val jump = c.onJumpToPage(7, 25, false, "R")!!
        assertEquals("explicit jump records page 7", 7, c.programmaticAnchorPageIndex())
        assertEquals(
            "the jump anchor holds page 7 on a lower short row",
            7,
            c.currentPageIndex(8, 25, false, jump.anchorPage)
        )

        // L2 single-page-pageCount==1 addendum and proven-pair page transfer.
        val cOne = PdfViewerScrollCoordinator<String>(initialMode = false)
        val planOne = cOne.onRendererReady("R", 0, 1, false)!!
        assertEquals("one-page document anchors at cover", 0, planOne.anchorPage)
        assertEquals("one-page document lands on row 0", 0, planOne.targetRow)
        assertEquals(0, cOne.currentPageIndex(0, 1, false, 0))

        val renderer = "R"
        val switchPage = resolvePdfViewerSwitchPage(
            isProvenPair = true,
            sourcePageIndex = 4,
            sourceTotalPages = 25,
            activeRenderer = renderer,
            settledRenderer = renderer,
            targetSavedPage = 0
        )
        assertTrue("a proven pair carries the programmatic anchor page", switchPage.transfersPage)
        assertEquals("the target opens on the anchored page 4", 4, switchPage.targetPageIndex)
    }

    @Test
    fun resolveProgrammaticCenterScrollDeltaCentresShortRowsAndLeavesTallRowsAlone() {
        val shortSingle = layoutOf(
            List(4) { VisibleRow(4 + it, it * 203, 191) },
            viewportStartOffset = -100,
            viewportEndOffset = 700
        )
        val shortSpread = layoutOf(
            List(3) { VisibleRow(2 + it, it * 205, 191) },
            viewportStartOffset = -100,
            viewportEndOffset = 700
        )
        val centred = layoutOf(
            listOf(
                VisibleRow(4, 205, 191),
                VisibleRow(5, 408, 191),
                VisibleRow(6, 611, 191)
            ),
            viewportStartOffset = -100,
            viewportEndOffset = 700
        )
        val tallRow = layoutOf(
            listOf(VisibleRow(0, 0, 900)),
            viewportStartOffset = 0,
            viewportEndOffset = 800
        )
        val belowRow = layoutOf(
            listOf(VisibleRow(0, 420, 100)),
            viewportStartOffset = 0,
            viewportEndOffset = 800
        )
        val boundaryRow = layoutOf(
            listOf(VisibleRow(0, 0, 400)),
            viewportStartOffset = 0,
            viewportEndOffset = 800
        )
        val missingRowLayout = layoutOf(
            listOf(VisibleRow(0, 0, 100)),
            viewportStartOffset = 0,
            viewportEndOffset = 800
        )
        val zeroHeightRow = layoutOf(
            listOf(VisibleRow(0, 0, 0)),
            viewportStartOffset = 0,
            viewportEndOffset = 800
        )
        val degenerateViewport = layoutOf(
            listOf(VisibleRow(0, 420, 100)),
            viewportStartOffset = 0,
            viewportEndOffset = 0
        )

        assertFloatEquals(
            "short single row is centred by -204.5",
            -204.5f,
            resolveProgrammaticCenterScrollDelta(4, shortSingle)
        )
        assertFloatEquals(
            "short spread row is centred by -204.5",
            -204.5f,
            resolveProgrammaticCenterScrollDelta(2, shortSpread)
        )
        assertFloatEquals(
            "an already centred row needs no scroll",
            0f,
            resolveProgrammaticCenterScrollDelta(4, centred)
        )
        assertEquals(
            "the centred layout's viewport centre is on row 4",
            4,
            resolveCenteredRowIndex(4, centred)
        )
        assertFloatEquals(
            "a tall row already containing the centre needs no scroll",
            0f,
            resolveProgrammaticCenterScrollDelta(0, tallRow)
        )
        assertFloatEquals(
            "a row below the centre scrolls by +70",
            70f,
            resolveProgrammaticCenterScrollDelta(0, belowRow)
        )
        assertFloatEquals(
            "a row ending exactly at the centre is still above it",
            -200f,
            resolveProgrammaticCenterScrollDelta(0, boundaryRow)
        )
        assertFloatEquals(
            "a missing target row returns 0",
            0f,
            resolveProgrammaticCenterScrollDelta(9, missingRowLayout)
        )
        assertFloatEquals(
            "a zero-height row returns 0",
            0f,
            resolveProgrammaticCenterScrollDelta(0, zeroHeightRow)
        )
        assertFloatEquals(
            "a degenerate viewport returns 0",
            0f,
            resolveProgrammaticCenterScrollDelta(0, degenerateViewport)
        )

        // Zoom/pan layout uses explicit 0..1000 viewport offsets: centre 500, 350 at 2x/300.
        val zoomTall = layoutOf(
            listOf(VisibleRow(0, 0, 900)),
            viewportStartOffset = 0,
            viewportEndOffset = 1000
        )
        val zoomShort = layoutOf(
            listOf(VisibleRow(0, 0, 191)),
            viewportStartOffset = 0,
            viewportEndOffset = 1000
        )
        assertFloatEquals(
            "zoomed tall row contains the effective centre 350",
            0f,
            resolveProgrammaticCenterScrollDelta(0, zoomTall, zoomScale = 2f, zoomOffsetY = 300f)
        )
        assertFloatEquals(
            "zoomed short row is centred against 350",
            -254.5f,
            resolveProgrammaticCenterScrollDelta(0, zoomShort, zoomScale = 2f, zoomOffsetY = 300f)
        )

        // Illegal zoom inputs fall back to safeScale=1f / safeOffsetY=0f, equal to legal 1f/0f.
        val legalShort = resolveProgrammaticCenterScrollDelta(0, zoomShort, 1f, 0f)
        val legalTall = resolveProgrammaticCenterScrollDelta(0, zoomTall, 1f, 0f)
        assertFloatEquals("legal 1x short baseline", -404.5f, legalShort)
        assertFloatEquals("legal 1x tall baseline", 0f, legalTall)
        for (badScale in listOf(0f, -2f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertFloatEquals(
                "zoomScale=$badScale falls back to 1x for a short row",
                legalShort,
                resolveProgrammaticCenterScrollDelta(0, zoomShort, badScale, 0f)
            )
            assertFloatEquals(
                "zoomScale=$badScale falls back to 1x for a tall row",
                legalTall,
                resolveProgrammaticCenterScrollDelta(0, zoomTall, badScale, 0f)
            )
        }
        assertFloatEquals(
            "a NaN zoom offset falls back to 0",
            legalShort,
            resolveProgrammaticCenterScrollDelta(0, zoomShort, 1f, Float.NaN)
        )
        assertFloatEquals(
            "a NaN zoom offset falls back to 0 for a tall row",
            legalTall,
            resolveProgrammaticCenterScrollDelta(0, zoomTall, 1f, Float.NaN)
        )

        // Half-open coverage: centre == rowEnd is outside; centre == rowStart is inside.
        val rowEndCase = layoutOf(
            listOf(VisibleRow(0, 0, 191)),
            viewportStartOffset = 0,
            viewportEndOffset = 382
        )
        val rowStartCase = layoutOf(
            listOf(VisibleRow(0, 191, 191)),
            viewportStartOffset = 0,
            viewportEndOffset = 382
        )
        assertFloatEquals(
            "centre equal to rowEnd is not covered",
            -95.5f,
            resolveProgrammaticCenterScrollDelta(0, rowEndCase)
        )
        assertFloatEquals(
            "centre equal to rowStart is covered",
            0f,
            resolveProgrammaticCenterScrollDelta(0, rowStartCase)
        )

        // A2 layout-refresh addendum: a stale layout instance is never accepted, even if it
        // already contains the target row; only a new instance containing the row is refreshed.
        val before = layoutOf(
            listOf(VisibleRow(0, 0, 100), VisibleRow(1, 100, 100)),
            viewportStartOffset = 0,
            viewportEndOffset = 500
        )
        val layoutWithTargetAtNewOffset = layoutOf(
            listOf(VisibleRow(1, 300, 100)),
            viewportStartOffset = 0,
            viewportEndOffset = 500
        )
        val layoutWithoutTarget = layoutOf(
            listOf(VisibleRow(2, 300, 100)),
            viewportStartOffset = 0,
            viewportEndOffset = 500
        )
        assertFalse(
            "the same layout instance is stale even when it contains the target row",
            isProgrammaticLayoutRefreshed(before, before, 1)
        )
        assertTrue(
            "a new layout instance containing the target row is refreshed",
            isProgrammaticLayoutRefreshed(before, layoutWithTargetAtNewOffset, 1)
        )
        assertFalse(
            "a new layout instance without the target row is not refreshed",
            isProgrammaticLayoutRefreshed(before, layoutWithoutTarget, 1)
        )
        assertTrue(
            "with no captured layout, any layout containing the target row is refreshed",
            isProgrammaticLayoutRefreshed(null, layoutWithTargetAtNewOffset, 1)
        )
    }

    @Test
    fun modeSwitchKeepsAndReanchorsTheProgrammaticTarget() {
        val c = PdfViewerScrollCoordinator<String>(initialMode = false)
        val landing = c.onRendererReady("R", 4, 25, false)!!
        c.onLandingScrollCompleted(landing.attemptId)

        val flip = c.onModeChanged(newMode = true, centeredRowIndex = 4, pageCount = 25, anchorPage = 4)!!
        assertEquals("entering spread maps page 4 to spread row 2", 2, flip.targetRow)
        assertEquals("entering spread keeps the source page as anchor", 4, flip.anchorPage)
        assertEquals("the mode plan records the programmatic anchor", 4, c.programmaticAnchorPageIndex())
        assertEquals(4, c.currentPageIndex(3, 25, true, 4))

        c.onModeScrollCompleted(flip.requestId)
        assertNull(
            "a same-mode event after the completed flip is a no-op",
            c.onModeChanged(newMode = true, centeredRowIndex = 2, pageCount = 25, anchorPage = 4)
        )
        assertEquals("the same-mode no-op keeps the programmatic anchor", 4, c.programmaticAnchorPageIndex())

        c.onUserScrollStarted()
        val flipBack = c.onModeChanged(newMode = false, centeredRowIndex = 3, pageCount = 25, anchorPage = -1)!!
        assertEquals("leaving spread maps spread row 3 to single row 6", 6, flipBack.targetRow)
        assertEquals("leaving spread anchors the converted row", 6, flipBack.anchorPage)
        assertEquals("the fresh flip records its new anchor", 6, c.programmaticAnchorPageIndex())

        assertEquals(4, resolveProgrammaticModeCenteredRow(5, 4, 25, false))
        assertEquals(2, resolveProgrammaticModeCenteredRow(3, 4, 25, true))
        assertEquals(9, resolveProgrammaticModeCenteredRow(9, -1, 25, true))
        assertEquals(9, resolveProgrammaticModeCenteredRow(9, 30, 25, false))
    }

    @Test
    fun jumpReplacesTheAnchorAndClampsOutOfRangePages() {
        val renderer = "R"
        val c = PdfViewerScrollCoordinator<String>(initialMode = true)
        val landing = c.onRendererReady(renderer, 4, 25, true)!!
        c.onLandingScrollCompleted(landing.attemptId)

        val high = c.onJumpToPage(99, 25, true, renderer)!!
        assertEquals("99 clamps to spread row 12", 12, high.targetRow)
        assertEquals("99 clamps to page 24", 24, high.anchorPage)
        assertEquals("the jump replaces the programmatic anchor", 24, c.programmaticAnchorPageIndex())
        assertEquals(24, c.currentPageIndex(3, 25, true, 24))

        val low = c.onJumpToPage(-5, 25, false, renderer)!!
        assertEquals("-5 clamps to row 0", 0, low.targetRow)
        assertEquals("-5 clamps to page 0", 0, low.anchorPage)
        assertEquals("the jump replaced the anchor with page 0", 0, c.programmaticAnchorPageIndex())

        assertNull("a zero-page jump is ignored", c.onJumpToPage(0, 0, false, renderer))
        assertEquals("a zero-page jump leaves the anchor untouched", 0, c.programmaticAnchorPageIndex())
        assertEquals(0, c.currentPageIndex(3, 0, false, 0))
    }

    @Test
    fun previousAndNextNavigationFollowTheShortLandingPage() {
        val renderer = "R"
        val c = PdfViewerScrollCoordinator<String>(initialMode = false)
        val landing = c.onRendererReady(renderer, 4, 25, false)!!
        c.onLandingScrollCompleted(landing.attemptId)
        val centered = resolveCenteredRowIndex(4, shortSingleLayout())

        assertEquals(
            "the anchored page is the current page on a short single page",
            4,
            c.currentPageIndex(centered, 25, false, landing.anchorPage)
        )

        val nav = resolvePdfScrubberNavigation(4, 25, false)
        assertEquals(3, nav.previousTargetPage)
        assertEquals(5, nav.nextTargetPage)

        val nextJump = c.onJumpToPage(nav.nextTargetPage!!, 25, false, renderer)!!
        assertEquals("next navigation targets row 5", 5, nextJump.targetRow)
        assertEquals("next navigation anchors page 5", 5, nextJump.anchorPage)
        assertEquals(5, c.programmaticAnchorPageIndex())
        assertEquals(5, c.currentPageIndex(6, 25, false, nextJump.anchorPage))

        // Returning to the previous page of the landed page 5 re-anchors page 4 / row 4.
        val navAtNext = resolvePdfScrubberNavigation(5, 25, false)
        assertEquals(4, navAtNext.previousTargetPage)
        val backJump = c.onJumpToPage(navAtNext.previousTargetPage!!, 25, false, renderer)!!
        assertEquals("previous navigation targets row 4", 4, backJump.targetRow)
        assertEquals("previous navigation anchors page 4", 4, backJump.anchorPage)
        assertEquals(4, c.programmaticAnchorPageIndex())

        val spreadNav = resolvePdfScrubberNavigation(9, 25, true)
        assertEquals("spread page 9 is on row 4", 4, spreadNav.rowIndex)
        assertEquals(10, spreadNav.nextTargetPage)
        assertEquals(6, spreadNav.previousTargetPage)
    }

    @Test
    fun exitFlushWritesTheAnchoredPageAndRendererClearedKeepsItForTheOldAttachment() {
        val rendererA = "A"
        val c = PdfViewerScrollCoordinator<String>(initialMode = true)
        val plan = c.onRendererReady(rendererA, 4, 25, true)!!
        c.onLandingScrollCompleted(plan.attemptId)

        val layout = shortSpreadLayout()
        val centered = resolveCenteredRowIndex(2, layout)
        val livePage = c.currentPageIndex(centered, 25, true, anchorPageIndex = plan.anchorPage)
        assertEquals("the exit flush reads the anchored page 4", 4, livePage)

        val flushed = mutableListOf<Pair<String, Int>>()
        val settled = rendererA
        flushLivePdfPage(25, livePage, rendererA, settled, onPageChanged = { page, _ ->
            flushed += "A" to page
        })
        assertEquals(listOf("A" to 4), flushed)

        c.onRendererCleared()
        assertEquals("clearing the renderer keeps the old programmatic anchor", 4, c.programmaticAnchorPageIndex())
        assertEquals(4, c.currentPageIndex(3, 25, true, 4))
        flushLivePdfPage(25, livePage, rendererA, settled, onPageChanged = { page, _ ->
            flushed += "A" to page
        })
        assertEquals(listOf("A" to 4, "A" to 4), flushed)

        val nextPlan = c.onRendererReady("B", 3, 20, true)!!
        assertEquals("a new renderer anchors its own landing page", 3, nextPlan.anchorPage)
        assertEquals(3, c.programmaticAnchorPageIndex())
        assertEquals(3, c.currentPageIndex(1, 20, true, 3))

        val zero = PdfViewerScrollCoordinator<String>(initialMode = true)
        zero.onRendererReady("Zero", 4, 25, true)!!
        assertNull("a zero-page ready emits no landing plan", zero.onRendererReady("Zero", 0, 0, false))
        assertEquals("a zero-page ready keeps the previous anchor", 4, zero.programmaticAnchorPageIndex())
        assertEquals(0, zero.currentPageIndex(5, 0, false, 4))
    }

    @Test
    fun backgroundProbeUsesTheProgrammaticAnchorForShortSpreadPages() {
        val handle = RecordingProbeHandle()
        val spreadLayout = shortSpreadLayout()
        val singleLayout = shortSingleLayout()

        runBlocking {
            probeNearbyMetricsForViewport(
                firstVisibleItemIndex = 2,
                layoutInfo = spreadLayout,
                pageCount = 25,
                isTwoPageSpread = true,
                probeHandle = handle,
                zoomScale = 1f,
                zoomOffsetY = 0f,
                anchorPageIndex = 4,
                programmaticAnchorPageIndex = 4
            )
            probeNearbyMetricsForViewport(
                firstVisibleItemIndex = 2,
                layoutInfo = spreadLayout,
                pageCount = 25,
                isTwoPageSpread = true,
                probeHandle = handle,
                zoomScale = 1f,
                zoomOffsetY = 0f,
                anchorPageIndex = 4,
                programmaticAnchorPageIndex = -1
            )
            probeNearbyMetricsForViewport(
                firstVisibleItemIndex = 4,
                layoutInfo = singleLayout,
                pageCount = 25,
                isTwoPageSpread = false,
                probeHandle = handle,
                zoomScale = 1f,
                zoomOffsetY = 0f,
                anchorPageIndex = 4
            )
        }

        assertEquals(
            "the probe starts on the programmatic anchor, then the spread left page, then the short single page",
            listOf(4, 6, 4),
            handle.probedStartPages
        )

        val anchoredStart = PdfNearbyProbeStart.fromViewport(
            firstVisibleItemIndex = 2,
            layoutInfo = spreadLayout,
            pageCount = 25,
            isTwoPageSpread = true,
            zoomScale = 1f,
            zoomOffsetY = 0f,
            anchorPageIndex = 4,
            programmaticAnchorPageIndex = 4
        )
        assertEquals(4, anchoredStart.pageIndex)
        val defaultStart = PdfNearbyProbeStart.fromViewport(
            firstVisibleItemIndex = 2,
            layoutInfo = spreadLayout,
            pageCount = 25,
            isTwoPageSpread = true
        )
        assertEquals(6, defaultStart.pageIndex)
    }

    @Test
    fun programmaticAnchorBoundariesAndPriority() {
        assertEquals(
            "an out-of-range programmatic anchor yields to the spread row's left page",
            6,
            resolveCurrentPageIndex(3, 25, true, anchorPageIndex = 4, programmaticAnchorPageIndex = 30)
        )
        assertEquals(
            "an in-range programmatic anchor wins on a single short page",
            2,
            resolveCurrentPageIndex(5, 25, false, anchorPageIndex = 4, programmaticAnchorPageIndex = 2)
        )
        assertEquals(
            "without a programmatic anchor, the short-page anchor keeps the target",
            4,
            resolveCurrentPageIndex(5, 25, false, anchorPageIndex = 4)
        )
        assertEquals(
            "an empty document resolves to page 0 even with anchors",
            0,
            resolveCurrentPageIndex(3, 0, true, anchorPageIndex = 4, programmaticAnchorPageIndex = 4)
        )
        // L2 single-page boundary addenda with the default programmatic anchor.
        assertEquals(4, resolveCurrentPageIndex(4, 25, false, anchorPageIndex = 4))
        assertEquals(4, resolveCurrentPageIndex(4, 25, false))

        val fresh = PdfViewerScrollCoordinator<String>(initialMode = false)
        assertEquals(-1, fresh.programmaticAnchorPageIndex())
        assertFalse(fresh.hasActiveAnchor())
        assertEquals(6, fresh.currentPageIndex(3, 25, true, -1))

        val c = PdfViewerScrollCoordinator<String>(initialMode = false)
        val plan = c.onRendererReady("R", 4, 25, false)!!
        c.onLandingScrollAbandoned(999L)
        assertEquals("an unknown landing abandon does not release the anchor", 4, c.programmaticAnchorPageIndex())
        assertTrue("an unknown landing abandon keeps the anchor active", c.hasActiveAnchor())
        c.onLandingScrollAbandoned(plan.attemptId)
        assertEquals("a matching landing abandon does not release the anchor", 4, c.programmaticAnchorPageIndex())
        assertTrue("a matching landing abandon keeps the anchor active", c.hasActiveAnchor())

        c.onUserScrollStarted()
        assertEquals(-1, c.programmaticAnchorPageIndex())
        assertFalse(c.hasActiveAnchor())
        assertEquals(5, c.currentPageIndex(5, 25, false, -1))
    }

    @Test
    fun resolveProgrammaticListMoveCoversProgrammaticAndUserMoves() {
        // Old pure-function combinations stay covered by the renamed method.
        assertFalse(
            "in-flight programmatic scroll never releases the anchor",
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = true,
                anchorActive = true,
                oldIndex = 2,
                oldOffset = 0,
                newIndex = 3,
                newOffset = 0
            )
        )
        assertFalse(
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = true,
                anchorActive = true,
                oldIndex = 2,
                oldOffset = 0,
                newIndex = 2,
                newOffset = 40
            )
        )
        assertFalse(
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = true,
                anchorActive = true,
                oldIndex = 2,
                oldOffset = 0,
                newIndex = 3,
                newOffset = 40
            )
        )
        assertFalse(
            "no active anchor never releases",
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = false,
                anchorActive = false,
                oldIndex = 2,
                oldOffset = 0,
                newIndex = 3,
                newOffset = 0
            )
        )
        assertFalse(
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = false,
                anchorActive = false,
                oldIndex = 2,
                oldOffset = 0,
                newIndex = 2,
                newOffset = 40
            )
        )
        assertFalse(
            "an unchanged position never releases",
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = false,
                anchorActive = true,
                oldIndex = 2,
                oldOffset = 0,
                newIndex = 2,
                newOffset = 0
            )
        )
        assertTrue(
            "an index change releases while an anchor is active",
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = false,
                anchorActive = true,
                oldIndex = 2,
                oldOffset = 0,
                newIndex = 3,
                newOffset = 0
            )
        )
        assertTrue(
            "an offset change releases while an anchor is active",
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = false,
                anchorActive = true,
                oldIndex = 2,
                oldOffset = 0,
                newIndex = 2,
                newOffset = 40
            )
        )
        assertTrue(
            "a combined index and offset change releases while an anchor is active",
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = false,
                anchorActive = true,
                oldIndex = 2,
                oldOffset = 0,
                newIndex = 3,
                newOffset = 40
            )
        )

        val p1 = 1 to 0
        val p2 = 2 to 0
        val q = 9 to 80
        val pFinal = 4 to 0

        // Non-in-flight observations.
        val consumeP1 = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = listOf(p1, p2),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = p1.first,
            newOffset = p1.second
        )
        assertEquals(listOf(p2), consumeP1.pendingSettledPositions)
        assertFalse(consumeP1.releaseAnchor)

        val consumeP2 = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = listOf(p1, p2),
            anchorActive = true,
            oldIndex = p1.first,
            oldOffset = p1.second,
            newIndex = p2.first,
            newOffset = p2.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), consumeP2.pendingSettledPositions)
        assertFalse(consumeP2.releaseAnchor)

        val mismatchMoved = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = listOf(p2),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = p1.first,
            newOffset = p1.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), mismatchMoved.pendingSettledPositions)
        assertTrue(mismatchMoved.releaseAnchor)
        assertEquals(
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = false,
                anchorActive = true,
                oldIndex = p2.first,
                oldOffset = p2.second,
                newIndex = p1.first,
                newOffset = p1.second
            ),
            mismatchMoved.releaseAnchor
        )

        val mismatchSame = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = listOf(p2),
            anchorActive = true,
            oldIndex = p1.first,
            oldOffset = p1.second,
            newIndex = p1.first,
            newOffset = p1.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), mismatchSame.pendingSettledPositions)
        assertFalse(mismatchSame.releaseAnchor)
        assertEquals(
            shouldReleaseProgrammaticAnchorForListMove(
                programmaticScrollInFlight = false,
                anchorActive = true,
                oldIndex = p1.first,
                oldOffset = p1.second,
                newIndex = p1.first,
                newOffset = p1.second
            ),
            mismatchSame.releaseAnchor
        )

        val pendingP1MovedQ = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = listOf(p1),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = q.first,
            newOffset = q.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), pendingP1MovedQ.pendingSettledPositions)
        assertTrue(pendingP1MovedQ.releaseAnchor)

        val emptyInactiveMoved = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = emptyList(),
            anchorActive = false,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = q.first,
            newOffset = q.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), emptyInactiveMoved.pendingSettledPositions)
        assertFalse(emptyInactiveMoved.releaseAnchor)

        val emptySamePosition = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = emptyList(),
            anchorActive = true,
            oldIndex = q.first,
            oldOffset = q.second,
            newIndex = q.first,
            newOffset = q.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), emptySamePosition.pendingSettledPositions)
        assertFalse(emptySamePosition.releaseAnchor)

        val emptyActiveMoved = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = emptyList(),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = q.first,
            newOffset = q.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), emptyActiveMoved.pendingSettledPositions)
        assertTrue(emptyActiveMoved.releaseAnchor)

        // In-flight matching emission consumes the matched position and earlier pending ones.
        val inFlightMatchP1 = resolveProgrammaticListMove(
            programmaticScrollInFlight = true,
            pendingSettledPositions = listOf(p1, p2),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = p1.first,
            newOffset = p1.second
        )
        assertEquals(listOf(p2), inFlightMatchP1.pendingSettledPositions)
        assertFalse(inFlightMatchP1.releaseAnchor)

        val inFlightMatchP2 = resolveProgrammaticListMove(
            programmaticScrollInFlight = true,
            pendingSettledPositions = listOf(p1, p2),
            anchorActive = true,
            oldIndex = p1.first,
            oldOffset = p1.second,
            newIndex = p2.first,
            newOffset = p2.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), inFlightMatchP2.pendingSettledPositions)
        assertFalse(inFlightMatchP2.releaseAnchor)

        // In-flight unmatched emission keeps pending positions and never releases.
        val inFlightKeep = resolveProgrammaticListMove(
            programmaticScrollInFlight = true,
            pendingSettledPositions = listOf(p1),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = q.first,
            newOffset = q.second
        )
        assertEquals(listOf(p1), inFlightKeep.pendingSettledPositions)
        assertFalse(inFlightKeep.releaseAnchor)

        val inFlightEmpty = resolveProgrammaticListMove(
            programmaticScrollInFlight = true,
            pendingSettledPositions = emptyList(),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = q.first,
            newOffset = q.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), inFlightEmpty.pendingSettledPositions)
        assertFalse(inFlightEmpty.releaseAnchor)

        // No-dead-pending fold: an in-flight observed final position is not appended by the
        // effect (it equals lastObservedListPosition), so the later real move with old = P_final
        // must still release exactly once.
        val observedInFlight = resolveProgrammaticListMove(
            programmaticScrollInFlight = true,
            pendingSettledPositions = emptyList(),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = pFinal.first,
            newOffset = pFinal.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), observedInFlight.pendingSettledPositions)
        assertFalse(observedInFlight.releaseAnchor)
        val realMoveAfterObserved = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = emptyList(),
            anchorActive = true,
            oldIndex = pFinal.first,
            oldOffset = pFinal.second,
            newIndex = q.first,
            newOffset = q.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), realMoveAfterObserved.pendingSettledPositions)
        assertTrue(realMoveAfterObserved.releaseAnchor)

        // Normal delayed emission: the effect appended P_final while in flight (inFlight false,
        // pending [P_final]); the collector consumes it without releasing, then a real move releases.
        val delayedObserved = resolveProgrammaticListMove(
            programmaticScrollInFlight = true,
            pendingSettledPositions = emptyList(),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = pFinal.first,
            newOffset = pFinal.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), delayedObserved.pendingSettledPositions)
        assertFalse(delayedObserved.releaseAnchor)
        val delayedConsume = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = listOf(pFinal),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = pFinal.first,
            newOffset = pFinal.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), delayedConsume.pendingSettledPositions)
        assertFalse(delayedConsume.releaseAnchor)
        val delayedThenMove = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = emptyList(),
            anchorActive = true,
            oldIndex = pFinal.first,
            oldOffset = pFinal.second,
            newIndex = q.first,
            newOffset = q.second
        )
        assertTrue(delayedThenMove.releaseAnchor)

        // Late collector after an in-flight append: a pending position consumed out of flight.
        val lateCollector = resolveProgrammaticListMove(
            programmaticScrollInFlight = false,
            pendingSettledPositions = listOf(pFinal),
            anchorActive = true,
            oldIndex = p2.first,
            oldOffset = p2.second,
            newIndex = pFinal.first,
            newOffset = pFinal.second
        )
        assertEquals(emptyList<Pair<Int, Int>>(), lateCollector.pendingSettledPositions)
        assertFalse(lateCollector.releaseAnchor)
    }

    @Test
    fun abandonedModeSwitchIsClearedSoNextModeFlipUsesFreshTarget() {
        // Scenario A: a non-replacesLanding mode switch is cleared by abandon; a later mode flip
        // uses the fresh centred row instead of the abandoned plan's target.
        val c = PdfViewerScrollCoordinator<String>(initialMode = true)
        val landing = c.onRendererReady("R", 4, 25, true)!!
        c.onLandingScrollCompleted(landing.attemptId)
        val flip1 = c.onModeChanged(newMode = false, centeredRowIndex = 4, pageCount = 25, anchorPage = -1)!!
        assertEquals("leaving spread maps spread row 4 to single row 8", 8, flip1.targetRow)
        assertEquals("leaving spread anchors row 8", 8, flip1.anchorPage)

        c.onModeScrollAbandoned(999L)
        c.onModeScrollAbandoned(flip1.requestId)
        assertNull(
            "an abandoned mode switch cannot complete",
            c.onModeScrollCompleted(flip1.requestId)
        )
        c.onUserScrollStarted()
        assertEquals(-1, c.programmaticAnchorPageIndex())
        assertFalse(c.hasActiveAnchor())

        val flip2 = c.onModeChanged(newMode = true, centeredRowIndex = 10, pageCount = 25, anchorPage = -1)!!
        assertEquals("the next flip converts the fresh single row 10", 5, flip2.targetRow)
        assertEquals("the next flip anchors the fresh page 10", 10, flip2.anchorPage)
        assertEquals(10, c.programmaticAnchorPageIndex())

        // Scenario B: an unknown abandon leaves a replacesLanding plan intact; a matching abandon
        // clears both the mode switch and the landing it replaced.
        val renderer = "R"
        val cA = PdfViewerScrollCoordinator<String>(initialMode = false)
        cA.onRendererReady(renderer, 4, 25, false)
        val pA = cA.onModeChanged(newMode = true, centeredRowIndex = 4, pageCount = 25, anchorPage = 4)!!
        cA.onModeScrollAbandoned(999L)
        assertEquals(
            "an unknown abandon does not clear a replacesLanding plan",
            renderer,
            cA.onModeScrollCompleted(pA.requestId)
        )

        val cB = PdfViewerScrollCoordinator<String>(initialMode = false)
        cB.onRendererReady(renderer, 4, 25, false)
        val flipB = cB.onModeChanged(newMode = true, centeredRowIndex = 4, pageCount = 25, anchorPage = 4)!!
        cB.onModeScrollAbandoned(flipB.requestId)
        assertNull(cB.onModeScrollCompleted(flipB.requestId))
        assertNull(
            "abandoning a replacesLanding mode switch also clears the replaced landing",
            cB.onLandingScrollCompleted(flipB.requestId)
        )
    }
}
