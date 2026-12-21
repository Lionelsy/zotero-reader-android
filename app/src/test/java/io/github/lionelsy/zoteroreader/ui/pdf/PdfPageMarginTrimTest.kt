package io.github.lionelsy.zoteroreader.ui.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * Double-tap smart fit: the content scan over synthetic pages and the zoom plan derived from it.
 * Pages are drawn as luminance rasters the way the reader samples a real bitmap (ink = 0.1,
 * paper = 1.0), so every branch is exercised without Android graphics.
 */
class PdfPageMarginTrimTest {

    private val width = 96
    private val height = 136

    private fun raster(
        w: Int = width,
        h: Int = height,
        pixel: (x: Int, y: Int) -> Float
    ): PageLuminanceRaster = requireNotNull(PageLuminanceRaster.of(w, h, FloatArray(w * h) { pixel(it % w, it / w) }))

    /** Text-like ink: every third cell is a line gap, the way sampled lines of text look. */
    private fun ink(x: Int, y: Int): Float = if (y % 3 != 0) INK else PAPER

    private fun content(result: PageMarginResult): PageContentBounds {
        assertTrue("expected content, got $result", result is PageMarginResult.Content)
        return (result as PageMarginResult.Content).bounds
    }

    private fun fallback(result: PageMarginResult, reason: PageMarginFallback) {
        assertTrue("expected $reason, got $result", result is PageMarginResult.Fallback && result.reason == reason)
    }

    @Test
    fun aSingleColumnPageReportsItsTextBlock() {
        val result = PdfPageMarginTrim.findContentBounds(
            raster { x, y ->
                if (x in 12..87 && y in 11..124) ink(x, y) else PAPER
            }
        )
        val bounds = content(result)
        assertEquals(12f / width, bounds.left, 0.001f)
        assertEquals(88f / width, bounds.right, 0.001f)
        assertEquals(11f / height, bounds.top, 0.001f)
        assertEquals(125f / height, bounds.bottom, 0.001f)
        // The block spans columns 12..87 of 96, so its centre sits right of the page centre.
        assertEquals((12f + 88f) / 2f / width, bounds.centerX, 0.001f)
        assertTrue("the block is close to the middle", abs(bounds.centerX - 0.5f) < 0.03f)
    }

    @Test
    fun blankPagesAreLeftAlone() {
        fallback(
            PdfPageMarginTrim.findContentBounds(raster { _, _ -> PAPER }),
            PageMarginFallback.BLANK_PAGE
        )
        // A scanned blank page with a few specks.
        fallback(
            PdfPageMarginTrim.findContentBounds(
                raster { x, y -> if ((x to y) in setOf(2 to 5, 90 to 120, 50 to 2)) INK else PAPER }
            ),
            PageMarginFallback.BLANK_PAGE
        )
        // A lone page number: not blank, but nothing worth zooming into.
        fallback(
            PdfPageMarginTrim.findContentBounds(raster { x, y -> if (x in 46..49 && y in 2..3) INK else PAPER }),
            PageMarginFallback.BLANK_PAGE
        )
    }

    @Test
    fun darkPagesAreLeftAlone() {
        // Dark slides: a dark page carrying light text in the same block as the first page.
        fallback(
            PdfPageMarginTrim.findContentBounds(
                raster { x, y ->
                    when {
                        x in 12..87 && y in 11..124 && y % 3 != 0 -> 0.8f
                        else -> 0.08f
                    }
                }
            ),
            PageMarginFallback.DARK_BACKGROUND
        )
    }

    @Test
    fun fullBleedPagesAreLeftAlone() {
        // A halftone figure from edge to edge: a quarter of the cells are ink in every column,
        // and the page frame stays mostly light so the scan sees light paper around it.
        val result = PdfPageMarginTrim.findContentBounds(
            raster { x, y -> if ((x + 2 * y) % 4 == 0) 0.25f else 0.95f }
        )
        fallback(result, PageMarginFallback.FULL_BLEED)
    }

    @Test
    fun aPageWhoseFrameIsMostlyInkIsLeftAlone() {
        // Stripes that make even the page frame mostly ink: not a light page the scan can trust.
        val result = PdfPageMarginTrim.findContentBounds(
            raster { x, y -> if (x % 5 == 0 || x % 5 == 1) 0.25f else 0.95f }
        )
        assertTrue(
            "expected a fallback, got $result",
            result is PageMarginResult.Fallback
        )
    }

    @Test
    fun aSymmetricTwoColumnPageWithASpanningTitleIsAccepted() {
        // Title across both columns (rows 11..24), then two equal columns with a centred gutter.
        val result = PdfPageMarginTrim.findContentBounds(
            raster { x, y ->
                when {
                    y in 11..24 && x in 12..87 && y % 2 == 0 -> INK
                    y in 25..124 && (x in 12..45 || x in 51..87) && y % 3 != 0 -> INK
                    else -> PAPER
                }
            }
        )
        val bounds = content(result)
        assertEquals(12f / width, bounds.left, 0.001f)
        assertEquals(88f / width, bounds.right, 0.001f)
    }

    @Test
    fun anAsymmetricTwoColumnPageIsLeftAlone() {
        // Wide text column (12..59), a gutter, then a narrow side column (66..84).
        val result = PdfPageMarginTrim.findContentBounds(
            raster { x, y ->
                if (y in 11..124 && (x in 12..59 || x in 66..84) && y % 3 != 0) INK else PAPER
            }
        )
        fallback(result, PageMarginFallback.ASYMMETRIC_COLUMNS)
    }

    @Test
    fun textAboveANarrowerFigureIsNotMistakenForColumns() {
        // Full-width text on top, a narrower figure below: the blank areas beside the figure
        // touch the content edges, so they are margins, not a column gutter.
        val result = PdfPageMarginTrim.findContentBounds(
            raster { x, y ->
                when {
                    y in 11..40 && x in 12..87 && y % 3 != 0 -> INK
                    y in 54..125 && x in 28..67 && x % 2 == 0 -> INK
                    else -> PAPER
                }
            }
        )
        val bounds = content(result)
        assertEquals(12f / width, bounds.left, 0.001f)
        assertEquals(88f / width, bounds.right, 0.001f)
    }

    @Test
    fun specksInTheMarginNeverWidenTheBox() {
        val clean = content(
            PdfPageMarginTrim.findContentBounds(raster { x, y -> if (x in 12..87 && y in 11..124) ink(x, y) else PAPER })
        )
        val speckled = content(
            PdfPageMarginTrim.findContentBounds(
                raster { x, y ->
                    when {
                        (x to y) in setOf(1 to 3, 94 to 130, 2 to 70, 93 to 20, 48 to 1, 47 to 134) -> INK
                        x in 12..87 && y in 11..124 -> ink(x, y)
                        else -> PAPER
                    }
                }
            )
        )
        assertEquals(clean, speckled)
    }

    @Test
    fun abnormallySmallOrMalformedRastersAreRejectedWithoutThrowing() {
        fallback(PdfPageMarginTrim.findContentBounds(null), PageMarginFallback.UNDERSIZED_RASTER)
        fallback(
            PdfPageMarginTrim.findContentBounds(raster(w = 12, h = 16) { _, _ -> PAPER }),
            PageMarginFallback.UNDERSIZED_RASTER
        )
        assertNull("negative width", PageLuminanceRaster.of(-1, 10, FloatArray(10)))
        assertNull("zero height", PageLuminanceRaster.of(10, 0, FloatArray(0)))
        assertNull("value count does not match the shape", PageLuminanceRaster.of(4, 4, FloatArray(15)))
    }

    @Test
    fun theRasterTreatsOddValuesAsPaperAndClampsTheRest() {
        val raster = requireNotNull(
            PageLuminanceRaster.of(96, 136, FloatArray(96 * 136) { if (it == 5) Float.NaN else if (it == 6) 7f else 1f })
        )
        assertEquals(1f, raster[5, 0], 0f)
        assertEquals(1f, raster[6, 0], 0f)
        fallback(PdfPageMarginTrim.findContentBounds(raster), PageMarginFallback.BLANK_PAGE)
    }

    @Test
    fun aCentredTextBlockZoomsToFitTheViewportWidthWithoutPanning() {
        // Page laid out 1040px wide in a 1080px viewport, content on the middle 76% of the page.
        val bounds = PageContentBounds(left = 0.12f, top = 0.08f, right = 0.88f, bottom = 0.92f)
        val plan = requireNotNull(
            PdfPageMarginTrim.smartFitPlan(bounds, viewportWidthPx = 1080f, pageWidthPx = 1040f, safeMarginFraction = 0.03f)
        )
        assertEquals(1080f * 0.94f / (0.76f * 1040f), plan.targetScale, 1e-4f)
        assertEquals(0f, plan.centreOffsetX, 1e-4f)
        assertTrue("the plan magnifies the content", plan.targetScale > 1.04f)
    }

    @Test
    fun anOffCentreBlockIsPannedUnderTheViewportCentreAndClampedToTheZoomLimit() {
        val bounds = PageContentBounds(left = 0.60f, top = 0.08f, right = 0.90f, bottom = 0.92f)
        val plan = requireNotNull(
            PdfPageMarginTrim.smartFitPlan(bounds, viewportWidthPx = 1080f, pageWidthPx = 1040f, maxScale = 2.6f, safeMarginFraction = 0f)
        )
        assertEquals("a narrow block stops at the ceiling", 2.6f, plan.targetScale, 1e-4f)
        assertEquals(-(0.25f * 1040f * 2.6f), plan.centreOffsetX, 1e-3f)
        val maxOffset = 1080f * (2.6f - 1f) / 2f
        assertTrue(abs(plan.centreOffsetX) <= maxOffset)
    }

    @Test
    fun aPageWithAlmostNoMarginYieldsNoPlan() {
        val bounds = PageContentBounds(left = 0.02f, top = 0.05f, right = 0.98f, bottom = 0.95f)
        assertNull(
            PdfPageMarginTrim.smartFitPlan(bounds, viewportWidthPx = 1080f, pageWidthPx = 1040f)
        )
    }

    @Test
    fun unusableInputsYieldNoPlanInsteadOfThrowing() {
        val good = PageContentBounds(left = 0.12f, top = 0.08f, right = 0.88f, bottom = 0.92f)
        assertNull(PdfPageMarginTrim.smartFitPlan(good, viewportWidthPx = Float.NaN, pageWidthPx = 1040f))
        assertNull(PdfPageMarginTrim.smartFitPlan(good, viewportWidthPx = 0f, pageWidthPx = 1040f))
        assertNull(PdfPageMarginTrim.smartFitPlan(good, viewportWidthPx = -5f, pageWidthPx = 1040f))
        assertNull(PdfPageMarginTrim.smartFitPlan(good, viewportWidthPx = 1080f, pageWidthPx = 0f))
        assertNull(PdfPageMarginTrim.smartFitPlan(good, viewportWidthPx = 1080f, pageWidthPx = Float.POSITIVE_INFINITY))
        assertNull(PdfPageMarginTrim.smartFitPlan(good.copy(left = -0.1f), viewportWidthPx = 1080f, pageWidthPx = 1040f))
        assertNull(PdfPageMarginTrim.smartFitPlan(good.copy(right = 1.2f), viewportWidthPx = 1080f, pageWidthPx = 1040f))
        assertNull(PdfPageMarginTrim.smartFitPlan(good.copy(right = good.left), viewportWidthPx = 1080f, pageWidthPx = 1040f))
        assertNull(PdfPageMarginTrim.smartFitPlan(good.copy(right = Float.NaN), viewportWidthPx = 1080f, pageWidthPx = 1040f))
        assertNull(PdfPageMarginTrim.smartFitPlan(good, viewportWidthPx = 1080f, pageWidthPx = 1040f, safeMarginFraction = 0.5f))
        assertNotNull(
            "an absurd ceiling keeps the plan and only caps the zoom",
            PdfPageMarginTrim.smartFitPlan(good, viewportWidthPx = 1080f, pageWidthPx = 1040f, maxScale = 1.1f)
        )
    }

    @Test
    fun everyPlanIsFiniteAndInsideTheReaderSPanLimits() {
        val random = Random(20261221)
        repeat(2_000) {
            val left = random.nextFloat() * 0.6f
            val right = left + 0.05f + random.nextFloat() * (0.95f - left)
            val bounds = PageContentBounds(left, 0.1f, right, 0.9f)
            val viewport = 200f + random.nextFloat() * 3000f
            val page = viewport * (0.5f + random.nextFloat() * 0.5f)
            val plan = PdfPageMarginTrim.smartFitPlan(bounds, viewport, page) ?: return@repeat
            assertTrue(plan.targetScale.isFinite())
            assertTrue(plan.centreOffsetX.isFinite())
            assertTrue(plan.targetScale >= 1.04f)
            assertTrue(plan.targetScale <= 2.6f)
            assertTrue(abs(plan.centreOffsetX) <= viewport * (plan.targetScale - 1f) / 2f + 1e-3f)
        }
    }

    private companion object {
        const val INK = 0.1f
        const val PAPER = 1.0f
    }
}
