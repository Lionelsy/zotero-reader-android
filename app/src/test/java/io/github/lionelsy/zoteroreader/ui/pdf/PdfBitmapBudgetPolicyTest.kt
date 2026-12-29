package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for the pure PDF bitmap-budget policy: transform-aware visibility matching
 * the centered-row formula, the 48 MiB high-resolution budget with the current page mandatory,
 * demotion/release against the composed layout snapshot, memory-pressure tiers with selective LRU
 * retention, trim-level mapping, anchor protection, prefetch gating and degenerate inputs.
 */
class PdfBitmapBudgetPolicyTest {

    private val pageAspect = 16f / 9f

    private val estimateByTier: (Int, PdfRenderTier) -> Long = { _, tier ->
        estimatePdfBitmapBytes(1024, tier, pageAspect)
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

    /** Short 191 px pages separated by a 12 px gap, laid out from [firstRow] downwards. */
    private fun shortRows(firstRow: Int, count: Int): List<PdfRowBounds> =
        (0 until count).map { index ->
            PdfRowBounds(rowIndex = firstRow + index, offsetY = index * 203, sizePx = 191)
        }

    private fun transform(
        scale: Float,
        viewportStartOffsetPx: Int,
        viewportEndOffsetPx: Int,
        offsetX: Float = 0f,
        offsetY: Float = 0f,
        viewportWidthPx: Int = 400
    ): PdfViewportTransform = PdfViewportTransform(
        scale = scale,
        offsetX = offsetX,
        offsetY = offsetY,
        viewportWidthPx = viewportWidthPx,
        viewportStartOffsetPx = viewportStartOffsetPx,
        viewportEndOffsetPx = viewportEndOffsetPx
    )

    @Test
    fun shortPagesAtUltraZoomOnlyPromoteTransformedVisiblePagesWithinBudget() {
        assertEquals(3072 to 1728, computePdfBitmapSize(1024, 3.0f, 16f / 9f))
        assertEquals(21_233_664L, estimatePdfBitmapBytes(1024, PdfRenderTier.ULTRA, 16f / 9f))
        assertEquals(84_934_656L, 4L * estimatePdfBitmapBytes(1024, PdfRenderTier.ULTRA, 16f / 9f))
        assertEquals(50_331_648L, PDF_HIGH_RES_BITMAP_BUDGET_BYTES)

        val plan = planPdfBitmapBudget(
            rowBounds = shortRows(firstRow = 0, count = 4),
            pageCount = 4,
            isTwoPageSpread = false,
            transform = transform(
                scale = 3f,
                viewportStartOffsetPx = 0,
                viewportEndOffsetPx = 800,
                offsetY = 100f
            ),
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier
        )

        assertEquals(listOf(1, 2), plan.visiblePages)
        assertEquals(listOf(1, 2), plan.highResPages)
        assertEquals(42_467_328L, plan.estimatedHighResBytes)
        assertTrue(
            "two promoted pages stay within the 48 MiB high-resolution budget",
            plan.estimatedHighResBytes <= PDF_HIGH_RES_BITMAP_BUDGET_BYTES
        )
        assertEquals(listOf(0, 3), plan.releasedPages)
        assertTrue("both transformed-visible pages remain high resolution", plan.demotedPages.isEmpty())
        assertEquals(PdfPageRenderMode.RELEASE, plan.renderModeFor(0))
        assertEquals(PdfPageRenderMode.RELEASE, plan.renderModeFor(3))
        assertEquals(PdfPageRenderMode.HIGH_RES, plan.renderModeFor(1))
        assertEquals(PdfPageRenderMode.HIGH_RES, plan.renderModeFor(2))
    }

    @Test
    fun onePageBudgetKeepsCurrentFirstAndDemotesOverflowingVisiblePage() {
        val rows = shortRows(firstRow = 0, count = 4)
        val ultraTransform = transform(
            scale = 3f,
            viewportStartOffsetPx = 0,
            viewportEndOffsetPx = 800,
            offsetY = 100f
        )

        val onePageBudget = planPdfBitmapBudget(
            rowBounds = rows,
            pageCount = 4,
            isTwoPageSpread = false,
            transform = ultraTransform,
            currentPageIndex = 2,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier,
            highResBudgetBytes = 21_233_664L,
            currentlyHighResPages = setOf(1, 2)
        )

        assertEquals(listOf(2, 1), onePageBudget.visiblePages)
        assertEquals(listOf(2), onePageBudget.highResPages)
        assertEquals(21_233_664L, onePageBudget.estimatedHighResBytes)
        assertEquals(listOf(1), onePageBudget.demotedPages)
        assertEquals(PdfPageRenderMode.STANDARD_ONLY, onePageBudget.renderModeFor(1))
        assertEquals(PdfPageRenderMode.HIGH_RES, onePageBudget.renderModeFor(2))
        assertEquals(listOf(0, 3), onePageBudget.releasedPages)

        val twoPageBudget = planPdfBitmapBudget(
            rowBounds = rows,
            pageCount = 4,
            isTwoPageSpread = false,
            transform = ultraTransform,
            currentPageIndex = 2,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier,
            highResBudgetBytes = 42_467_328L,
            currentlyHighResPages = setOf(1, 2)
        )

        assertEquals(listOf(2, 1), twoPageBudget.highResPages)
        assertEquals(42_467_328L, twoPageBudget.estimatedHighResBytes)
    }

    @Test
    fun currentPageIsMandatoryEvenWhenBudgetIsSmallerThanOnePage() {
        val plan = planPdfBitmapBudget(
            rowBounds = shortRows(firstRow = 0, count = 4),
            pageCount = 4,
            isTwoPageSpread = false,
            transform = transform(
                scale = 3f,
                viewportStartOffsetPx = 0,
                viewportEndOffsetPx = 800,
                offsetY = 100f
            ),
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier,
            highResBudgetBytes = 1L
        )

        assertEquals(listOf(1), plan.highResPages)
        assertEquals(1, plan.highResPages.first())
        assertEquals(21_233_664L, plan.estimatedHighResBytes)
        assertTrue(plan.estimatedHighResBytes > 1L)
    }

    @Test
    fun zoomOutToStandardDemotesVisiblePagesAndReleasesNonVisiblePages() {
        val plan = planPdfBitmapBudget(
            rowBounds = shortRows(firstRow = 0, count = 3),
            pageCount = 3,
            isTwoPageSpread = false,
            transform = transform(
                scale = 1f,
                viewportStartOffsetPx = 0,
                viewportEndOffsetPx = 600
            ),
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.STANDARD,
            estimatedBytes = estimateByTier,
            currentlyHighResPages = setOf(0, 1, 2)
        )

        assertTrue("zooming back to standard promotes no page to high resolution", plan.highResPages.isEmpty())
        assertEquals(0L, plan.estimatedHighResBytes)
        assertEquals(listOf(1, 2, 0), plan.visiblePages)
        assertEquals(setOf(0, 1, 2), plan.demotedPages.toSet())
        assertTrue("the current page is demoted with the other visible pages", 1 in plan.demotedPages)
        assertTrue("every composed page is visible at 1x, so none is released", plan.releasedPages.isEmpty())
        assertEquals(7_077_888L, plan.estimatedVisibleBytes)
        assertEquals(3L * 2_359_296L, plan.estimatedVisibleBytes)
        for (pageIndex in 0..2) {
            assertEquals(PdfPageRenderMode.STANDARD_ONLY, plan.renderModeFor(pageIndex))
        }
    }

    @Test
    fun scrollAwayImmediatelyReleasesComposedPagesOutsideTransformedWindow() {
        val plan = planPdfBitmapBudget(
            rowBounds = shortRows(firstRow = 0, count = 3),
            pageCount = 3,
            isTwoPageSpread = false,
            transform = transform(
                scale = 3f,
                viewportStartOffsetPx = 0,
                viewportEndOffsetPx = 600,
                offsetY = 0f
            ),
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier
        )

        assertEquals(listOf(1), plan.visiblePages)
        assertEquals(listOf(0, 2), plan.releasedPages)
        assertFalse("the current page is never released", 1 in plan.releasedPages)
        assertEquals(PdfPageRenderMode.RELEASE, plan.renderModeFor(0))
        assertEquals(PdfPageRenderMode.RELEASE, plan.renderModeFor(2))
        assertEquals(PdfPageRenderMode.HIGH_RES, plan.renderModeFor(1))
    }

    @Test
    fun horizontalSpreadPanKeepsOnlyVisibleSheetAndStablePageOrder() {
        val rows = listOf(PdfRowBounds(rowIndex = 0, offsetY = 0, sizePx = 400))
        val horizontalBounds = listOf(
            PdfPageHorizontalBounds(pageIndex = 0, startPx = 10f, endPx = 195f),
            PdfPageHorizontalBounds(pageIndex = 1, startPx = 201f, endPx = 386f)
        )

        val panned = planPdfBitmapBudget(
            rowBounds = rows,
            pageCount = 2,
            isTwoPageSpread = true,
            transform = transform(
                scale = 3f,
                viewportStartOffsetPx = 0,
                viewportEndOffsetPx = 600,
                offsetX = 400f,
                offsetY = 0f
            ),
            currentPageIndex = 0,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier,
            pageHorizontalBounds = horizontalBounds
        )

        assertEquals(listOf(0), panned.visiblePages)
        assertEquals(listOf(1), panned.releasedPages)

        val unpanned = planPdfBitmapBudget(
            rowBounds = rows,
            pageCount = 2,
            isTwoPageSpread = true,
            transform = transform(
                scale = 3f,
                viewportStartOffsetPx = 0,
                viewportEndOffsetPx = 600,
                offsetX = 0f,
                offsetY = 0f
            ),
            currentPageIndex = 0,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier,
            pageHorizontalBounds = horizontalBounds
        )

        assertEquals(listOf(0, 1), unpanned.visiblePages)
        assertEquals(listOf(0, 1), unpanned.highResPages)
    }

    @Test
    fun memoryPressureLevelsKeepOnlyCurrentHighResAndSelectiveLruPolicy() {
        val rows = shortRows(firstRow = 0, count = 3)
        val oneXTransform = transform(
            scale = 1f,
            viewportStartOffsetPx = 0,
            viewportEndOffsetPx = 600,
            offsetX = 0f,
            offsetY = 0f
        )
        fun planFor(pressure: PdfMemoryPressure): PdfBitmapBudgetPlan = planPdfBitmapBudget(
            rowBounds = rows,
            pageCount = 3,
            isTwoPageSpread = false,
            transform = oneXTransform,
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier,
            highResBudgetBytes = 48L * 1024L * 1024L,
            memoryPressure = pressure,
            currentlyHighResPages = setOf(0, 1, 2)
        )

        val none = planFor(PdfMemoryPressure.NONE)
        assertEquals(listOf(1, 2), none.highResPages)
        assertEquals(listOf(0), none.demotedPages)
        assertEquals(1f, none.lruTrimFraction, 0.0f)
        for (pageIndex in 0..2) {
            for (tier in listOf(PdfRenderTier.STANDARD, PdfRenderTier.MEDIUM, PdfRenderTier.ULTRA)) {
                assertTrue(
                    "no memory pressure keeps every cached tier for page $pageIndex",
                    pdfLruShouldKeep(none, pageIndex, tier)
                )
            }
        }

        val moderate = planFor(PdfMemoryPressure.MODERATE)
        assertEquals(listOf(1), moderate.highResPages)
        assertEquals(listOf(0, 2), moderate.demotedPages)
        assertEquals(setOf(1), moderate.lruKeepHighResPages)
        assertEquals(0.5f, moderate.lruTrimFraction, 0.0f)
        assertFalse(pdfLruShouldKeep(moderate, 0, PdfRenderTier.ULTRA))
        assertTrue(pdfLruShouldKeep(moderate, 0, PdfRenderTier.STANDARD))
        assertTrue(pdfLruShouldKeep(moderate, 1, PdfRenderTier.ULTRA))
        assertFalse(pdfLruShouldKeep(moderate, 2, PdfRenderTier.MEDIUM))

        val low = planFor(PdfMemoryPressure.LOW)
        assertEquals(listOf(1), low.highResPages)
        assertEquals(0.25f, low.lruTrimFraction, 0.0f)
        assertFalse(pdfLruShouldKeep(low, 2, PdfRenderTier.MEDIUM))
        assertTrue(pdfLruShouldKeep(low, 1, PdfRenderTier.ULTRA))

        for (pressure in listOf(PdfMemoryPressure.CRITICAL, PdfMemoryPressure.BACKGROUND)) {
            val plan = planFor(pressure)
            assertEquals(listOf(1), plan.highResPages)
            assertEquals(listOf(0, 2), plan.demotedPages)
            assertEquals(setOf(1), plan.lruKeepAnyTierPages)
            assertEquals(1f, plan.lruTrimFraction, 0.0f)
            assertFalse(pdfLruShouldKeep(plan, 0, PdfRenderTier.STANDARD))
            assertTrue(pdfLruShouldKeep(plan, 1, PdfRenderTier.ULTRA))
        }
    }

    @Test
    fun trimLevelMappingAndEscalationMatchComponentCallbackLevels() {
        assertEquals(5, PDF_TRIM_MEMORY_RUNNING_MODERATE)
        assertEquals(10, PDF_TRIM_MEMORY_RUNNING_LOW)
        assertEquals(15, PDF_TRIM_MEMORY_RUNNING_CRITICAL)
        assertEquals(20, PDF_TRIM_MEMORY_UI_HIDDEN)
        assertEquals(40, PDF_TRIM_MEMORY_BACKGROUND)
        assertEquals(50_331_648L, PDF_HIGH_RES_BITMAP_BUDGET_BYTES)
        assertEquals(4L, PDF_BITMAP_BYTES_PER_PIXEL)
        assertEquals(0.5f, PDF_MEMORY_PRESSURE_MODERATE_LRU_FRACTION, 0.0f)
        assertEquals(0.25f, PDF_MEMORY_PRESSURE_LOW_LRU_FRACTION, 0.0f)

        assertEquals(PdfMemoryPressure.MODERATE, pdfMemoryPressureForTrimLevel(5))
        assertEquals(PdfMemoryPressure.LOW, pdfMemoryPressureForTrimLevel(10))
        assertEquals(PdfMemoryPressure.CRITICAL, pdfMemoryPressureForTrimLevel(15))
        assertEquals(PdfMemoryPressure.BACKGROUND, pdfMemoryPressureForTrimLevel(20))
        assertEquals(PdfMemoryPressure.BACKGROUND, pdfMemoryPressureForTrimLevel(40))
        assertEquals(PdfMemoryPressure.BACKGROUND, pdfMemoryPressureForTrimLevel(60))
        assertEquals(PdfMemoryPressure.BACKGROUND, pdfMemoryPressureForTrimLevel(80))
        assertEquals(PdfMemoryPressure.NONE, pdfMemoryPressureForTrimLevel(0))
        assertEquals(PdfMemoryPressure.NONE, pdfMemoryPressureForTrimLevel(1))

        assertEquals(PdfMemoryPressure.LOW, PdfMemoryPressure.NONE.escalate(PdfMemoryPressure.LOW))
        assertEquals(PdfMemoryPressure.CRITICAL, PdfMemoryPressure.CRITICAL.escalate(PdfMemoryPressure.MODERATE))
        assertEquals(PdfMemoryPressure.BACKGROUND, PdfMemoryPressure.BACKGROUND.escalate(PdfMemoryPressure.CRITICAL))
    }

    @Test
    fun h3ShortPageAnchorCurrentPageStaysProtectedAndCenterFormulaUnchanged() {
        val shortPageLayout = FakeLayoutInfo(
            visibleItemsInfo = (0 until 4).map { index ->
                FakeListItemInfo(index = 4 + index, offset = index * 203, size = 191)
            },
            viewportStartOffset = -100,
            viewportEndOffset = 700
        )
        val centeredRow = resolveCenteredRowIndex(
            firstVisibleItemIndex = 4,
            layoutInfo = shortPageLayout,
            zoomScale = 1f,
            zoomOffsetY = 0f
        )
        assertEquals(5, centeredRow)
        assertEquals(4, resolveCurrentPageIndex(centeredRow, 25, false, 4))

        val standardPlan = planPdfBitmapBudget(
            rowBounds = shortRows(firstRow = 4, count = 4),
            pageCount = 25,
            isTwoPageSpread = false,
            transform = transform(
                scale = 1f,
                viewportStartOffsetPx = -100,
                viewportEndOffsetPx = 700
            ),
            currentPageIndex = 4,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.STANDARD,
            estimatedBytes = estimateByTier
        )
        assertEquals(listOf(4), standardPlan.protectedPages)

        val ultraPlan = planPdfBitmapBudget(
            rowBounds = shortRows(firstRow = 4, count = 4),
            pageCount = 25,
            isTwoPageSpread = false,
            transform = transform(
                scale = 3f,
                viewportStartOffsetPx = -100,
                viewportEndOffsetPx = 700,
                offsetY = 0f
            ),
            currentPageIndex = 4,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier,
            currentlyHighResPages = setOf(6)
        )
        assertEquals(listOf(4, 5, 6), ultraPlan.visiblePages)
        assertEquals(listOf(4, 5), ultraPlan.highResPages)
        assertEquals(4, ultraPlan.highResPages.first())
        assertEquals(listOf(6), ultraPlan.demotedPages)
        assertFalse(4 in ultraPlan.releasedPages)
        assertFalse(4 in ultraPlan.demotedPages)

        val offscreenAnchorPlan = planPdfBitmapBudget(
            rowBounds = shortRows(firstRow = 5, count = 2),
            pageCount = 25,
            isTwoPageSpread = false,
            transform = transform(
                scale = 1f,
                viewportStartOffsetPx = 0,
                viewportEndOffsetPx = 400
            ),
            currentPageIndex = 4,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier
        )
        assertEquals(4, offscreenAnchorPlan.highResPages.first())
        assertEquals(listOf(4, 6), offscreenAnchorPlan.highResPages)
        assertTrue(
            "high-resolution pages beyond the protected anchor are transformed-visible",
            offscreenAnchorPlan.highResPages.filter { it != 4 }.all { it in offscreenAnchorPlan.visiblePages }
        )
        assertFalse(4 in offscreenAnchorPlan.releasedPages)
        assertFalse(4 in offscreenAnchorPlan.demotedPages)
    }

    @Test
    fun prefetchGatingKeepsStandardPlanAndDropsHighResNeighbours() {
        val actions = planPrefetchActions(
            currentPageIndex = 4,
            pageCount = 20,
            isTwoPageSpread = true,
            cacheCapacityBytes = 10_000_000L,
            estimatedBitmapBytes = { 100L }
        )
        assertEquals(
            listOf(
                PdfPrefetchAction.Touch(4),
                PdfPrefetchAction.Touch(5),
                PdfPrefetchAction.Prefetch(6),
                PdfPrefetchAction.Prefetch(7),
                PdfPrefetchAction.Prefetch(2),
                PdfPrefetchAction.Prefetch(3),
                PdfPrefetchAction.Prefetch(8),
                PdfPrefetchAction.Prefetch(9)
            ),
            actions
        )

        val spreadRows = listOf(
            PdfRowBounds(rowIndex = 2, offsetY = 0, sizePx = 400),
            PdfRowBounds(rowIndex = 3, offsetY = 400, sizePx = 400)
        )
        val spreadTransform = transform(
            scale = 1f,
            viewportStartOffsetPx = 0,
            viewportEndOffsetPx = 400
        )
        fun planFor(tier: PdfRenderTier, pressure: PdfMemoryPressure): PdfBitmapBudgetPlan = planPdfBitmapBudget(
            rowBounds = spreadRows,
            pageCount = 20,
            isTwoPageSpread = true,
            transform = spreadTransform,
            currentPageIndex = 4,
            baseWidthPx = 1024,
            targetTier = tier,
            estimatedBytes = { _, _ -> 100L },
            memoryPressure = pressure
        )

        val ultraPlan = planFor(PdfRenderTier.ULTRA, PdfMemoryPressure.NONE)
        assertEquals(listOf(4, 5), ultraPlan.visiblePages)
        assertEquals(
            listOf(PdfPrefetchAction.Touch(4), PdfPrefetchAction.Touch(5)),
            gatePrefetchActionsForBudget(actions, ultraPlan, PdfRenderTier.ULTRA)
        )

        val standardPlan = planFor(PdfRenderTier.STANDARD, PdfMemoryPressure.NONE)
        assertEquals(actions, gatePrefetchActionsForBudget(actions, standardPlan, PdfRenderTier.STANDARD))

        val standardModeratePlan = planFor(PdfRenderTier.STANDARD, PdfMemoryPressure.MODERATE)
        assertEquals(
            listOf(PdfPrefetchAction.Touch(4), PdfPrefetchAction.Touch(5)),
            gatePrefetchActionsForBudget(actions, standardModeratePlan, PdfRenderTier.STANDARD)
        )
    }

    @Test
    fun estimatedBytesCountUniquePagesAndHandlesDegenerateInputs() {
        val rows = shortRows(firstRow = 0, count = 3)
        val oneXTransform = transform(
            scale = 1f,
            viewportStartOffsetPx = 0,
            viewportEndOffsetPx = 600,
            offsetX = 0f,
            offsetY = 0f
        )
        val plan = planPdfBitmapBudget(
            rowBounds = rows,
            pageCount = 3,
            isTwoPageSpread = false,
            transform = oneXTransform,
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier,
            highResBudgetBytes = 48L * 1024L * 1024L
        )
        assertEquals(63_700_992L, plan.estimatedVisibleBytes)
        assertEquals(42_467_328L, plan.estimatedHighResBytes)

        val uncomposedPagePlan = planPdfBitmapBudget(
            rowBounds = listOf(PdfRowBounds(rowIndex = 0, offsetY = 0, sizePx = 191)),
            pageCount = 3,
            isTwoPageSpread = false,
            transform = oneXTransform,
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.STANDARD,
            estimatedBytes = estimateByTier
        )
        assertFalse(
            "a page composed after the plan snapshot has no explicit render mode yet",
            uncomposedPagePlan.renderModes.containsKey(2)
        )
        assertEquals(PdfPageRenderMode.STANDARD_ONLY, uncomposedPagePlan.renderModeFor(2))

        val emptyPlan = planPdfBitmapBudget(
            rowBounds = emptyList(),
            pageCount = 0,
            isTwoPageSpread = false,
            transform = oneXTransform,
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.ULTRA,
            estimatedBytes = estimateByTier
        )
        assertTrue(emptyPlan.visiblePages.isEmpty())
        assertTrue(emptyPlan.highResPages.isEmpty())
        assertTrue(emptyPlan.demotedPages.isEmpty())
        assertTrue(emptyPlan.releasedPages.isEmpty())
        assertEquals(0L, emptyPlan.estimatedHighResBytes)
        assertEquals(0L, emptyPlan.estimatedVisibleBytes)

        val oneXPlan = planPdfBitmapBudget(
            rowBounds = rows,
            pageCount = 3,
            isTwoPageSpread = false,
            transform = oneXTransform,
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.STANDARD,
            estimatedBytes = estimateByTier
        )
        val nanTransformPlan = planPdfBitmapBudget(
            rowBounds = rows,
            pageCount = 3,
            isTwoPageSpread = false,
            transform = transform(
                scale = Float.NaN,
                viewportStartOffsetPx = 0,
                viewportEndOffsetPx = 600,
                offsetX = Float.NaN,
                offsetY = Float.NaN
            ),
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.STANDARD,
            estimatedBytes = estimateByTier
        )
        assertEquals(oneXPlan, nanTransformPlan)
        assertEquals(listOf(1, 2, 0), nanTransformPlan.visiblePages)

        val degenerateViewportPlan = planPdfBitmapBudget(
            rowBounds = rows,
            pageCount = 3,
            isTwoPageSpread = false,
            transform = transform(
                scale = 1f,
                viewportStartOffsetPx = 0,
                viewportEndOffsetPx = 0,
                offsetX = 0f,
                offsetY = 0f
            ),
            currentPageIndex = 1,
            baseWidthPx = 1024,
            targetTier = PdfRenderTier.STANDARD,
            estimatedBytes = estimateByTier
        )
        assertEquals(listOf(1), degenerateViewportPlan.visiblePages)
        assertTrue(degenerateViewportPlan.releasedPages.isEmpty())
        for (pageIndex in 0..2) {
            assertEquals(PdfPageRenderMode.STANDARD_ONLY, degenerateViewportPlan.renderModeFor(pageIndex))
        }
        assertEquals(0L, degenerateViewportPlan.estimatedHighResBytes)
        assertEquals(2_359_296L, degenerateViewportPlan.estimatedVisibleBytes)
    }
}
