package io.github.lionelsy.zoteroreader.ui.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for [computeZoomedPanStep], the pure zoomed single-finger pan step used by
 * PdfViewerScreen's gesture layer.
 *
 * Screen coordinates have +y pointing down. The tests pin the contracts the gesture layer relies
 * on: in-bounds pan follows the finger on both axes, vertical overflow past the clamp becomes a
 * LazyListState raw delta whose sign and `/scale` conversion match `dispatchRawDelta` (positive
 * delta scrolls the list forward to later pages, negative backward), horizontal overflow only
 * clamps, a sub-0.25 screen-pixel overflow is ignored, and malformed or extreme floating-point
 * inputs never yield NaN, Infinity or an exception.
 */
class PdfZoomPanStepTest {

    private fun assertAllFinite(step: ZoomedPanStep, label: String = "") {
        val prefix = if (label.isEmpty()) "" else "$label: "
        assertTrue("${prefix}offsetX must be finite, was ${step.offsetX}", step.offsetX.isFinite())
        assertTrue("${prefix}offsetY must be finite, was ${step.offsetY}", step.offsetY.isFinite())
        assertTrue(
            "${prefix}listScrollDelta must be finite, was ${step.listScrollDelta}",
            step.listScrollDelta.isFinite()
        )
    }

    @Test
    fun inBoundsPanFollowsTheFingerOnBothAxesWithoutScrollingTheList() {
        val horizontal = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 800f,
            offsetX = 0f,
            offsetY = 0f,
            panX = 100f,
            panY = 0f
        )
        assertEquals("finger right (+x) moves offsetX right", 100f, horizontal.offsetX, 0f)
        assertEquals(0f, horizontal.offsetY, 0f)
        assertEquals(0f, horizontal.listScrollDelta, 0f)

        val verticalDown = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = 0f,
            panX = 0f,
            panY = 50f
        )
        assertEquals(0f, verticalDown.offsetX, 0f)
        assertEquals(50f, verticalDown.offsetY, 0f)
        assertEquals(0f, verticalDown.listScrollDelta, 0f)

        val verticalUp = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = 0f,
            panX = 0f,
            panY = -50f
        )
        assertEquals(0f, verticalUp.offsetX, 0f)
        assertEquals(-50f, verticalUp.offsetY, 0f)
        assertEquals(0f, verticalUp.listScrollDelta, 0f)

        val diagonalInBounds = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 10f,
            offsetY = -20f,
            panX = -30f,
            panY = 40f
        )
        assertEquals(-20f, diagonalInBounds.offsetX, 0f)
        assertEquals(20f, diagonalInBounds.offsetY, 0f)
        assertEquals(0f, diagonalInBounds.listScrollDelta, 0f)
    }

    @Test
    fun swipingUpPastTheBottomBoundaryScrollsTheListForward() {
        // 2x zoom on a 1000x1000 viewport -> maxY = 500. Finger up (panY < 0) past -500.
        val atBottomBoundary = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = -500f,
            panX = 0f,
            panY = -100f
        )
        assertEquals("offsetX stays untouched", 0f, atBottomBoundary.offsetX, 0f)
        assertEquals("offsetY stays clamped at -maxY", -500f, atBottomBoundary.offsetY, 0f)
        assertTrue(
            "finger up past the bottom clamp must produce a positive raw delta, was " +
                atBottomBoundary.listScrollDelta,
            atBottomBoundary.listScrollDelta > 0f
        )
        // overflowY = -100 screen px -> -overflowY / scale = +50 unscaled list pixels.
        assertEquals(50f, atBottomBoundary.listScrollDelta, 1e-4f)

        // Entering the boundary from a partial offset: -400 + -150 -> desired -550, clamped -500,
        // overflow -50 -> +25.
        val partial = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = -400f,
            panX = 0f,
            panY = -150f
        )
        assertEquals(-500f, partial.offsetY, 0f)
        assertEquals(25f, partial.listScrollDelta, 1e-4f)
    }

    @Test
    fun swipingDownPastTheTopBoundaryScrollsTheListBackward() {
        // 2x zoom on a 1000x1000 viewport -> maxY = 500. Finger down (panY > 0) past +500.
        val atTopBoundary = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = 500f,
            panX = 0f,
            panY = 100f
        )
        assertEquals(500f, atTopBoundary.offsetY, 0f)
        assertTrue(
            "finger down past the top clamp must produce a negative raw delta, was " +
                atTopBoundary.listScrollDelta,
            atTopBoundary.listScrollDelta < 0f
        )
        assertEquals(-50f, atTopBoundary.listScrollDelta, 1e-4f)

        // Entering the boundary from a partial offset: +400 + +150 -> desired +550, clamped +500,
        // overflow +50 -> -25.
        val partial = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = 400f,
            panX = 0f,
            panY = 150f
        )
        assertEquals(500f, partial.offsetY, 0f)
        assertEquals(-25f, partial.listScrollDelta, 1e-4f)
    }

    @Test
    fun overflowIsDividedByTheCurrentZoomScale() {
        // The same 100 screen-px upward overflow at different zoom scales: the LazyColumn is
        // scaled by the graphics layer, so its unscaled scroll distance is overflow / scale.
        val at2x = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = -500f,
            panX = 0f,
            panY = -100f
        )
        val at35x = computeZoomedPanStep(
            scale = 3.5f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = -1250f,
            panX = 0f,
            panY = -100f
        )
        val at15x = computeZoomedPanStep(
            scale = 1.5f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = -250f,
            panX = 0f,
            panY = -100f
        )
        assertEquals(50f, at2x.listScrollDelta, 1e-4f)
        assertEquals(100f / 3.5f, at35x.listScrollDelta, 1e-3f)
        assertEquals(100f / 1.5f, at15x.listScrollDelta, 1e-3f)
        assertTrue(
            "larger scale needs less unscaled list travel for the same screen overflow",
            at35x.listScrollDelta < at2x.listScrollDelta
        )
        assertTrue(at2x.listScrollDelta < at15x.listScrollDelta)
    }

    @Test
    fun overflowAtOrBelowTheEpsilonThresholdDoesNotScroll() {
        // 2x zoom on a 1000x100 viewport -> maxY = 50.
        val exactlyEpsilon = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 100f,
            offsetX = 0f,
            offsetY = -50f,
            panX = 0f,
            panY = -0.25f
        )
        assertEquals(-50f, exactlyEpsilon.offsetY, 0f)
        assertEquals(
            "overflow of exactly 0.25 screen px must not scroll the list",
            0f,
            exactlyEpsilon.listScrollDelta,
            0f
        )

        val belowEpsilon = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 100f,
            offsetX = 0f,
            offsetY = -50f,
            panX = 0f,
            panY = -0.1f
        )
        assertEquals(0f, belowEpsilon.listScrollDelta, 0f)

        val justAboveEpsilon = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 100f,
            offsetX = 0f,
            offsetY = -50f,
            panX = 0f,
            panY = -0.26f
        )
        assertTrue(justAboveEpsilon.listScrollDelta > 0f)
        assertEquals(0.13f, justAboveEpsilon.listScrollDelta, 1e-3f)

        val positiveExactlyEpsilon = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 100f,
            offsetX = 0f,
            offsetY = 50f,
            panX = 0f,
            panY = 0.25f
        )
        assertEquals(0f, positiveExactlyEpsilon.listScrollDelta, 0f)

        val positiveJustAboveEpsilon = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 100f,
            offsetX = 0f,
            offsetY = 50f,
            panX = 0f,
            panY = 0.26f
        )
        assertTrue(positiveJustAboveEpsilon.listScrollDelta < 0f)
        assertEquals(-0.13f, positiveJustAboveEpsilon.listScrollDelta, 1e-3f)

        // Landing exactly on the boundary does not overflow either.
        val exactlyAtBoundary = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = -400f,
            panX = 0f,
            panY = -100f
        )
        assertEquals(-500f, exactlyAtBoundary.offsetY, 0f)
        assertEquals(0f, exactlyAtBoundary.listScrollDelta, 0f)

        // Subnormal and signed-zero deltas stay finite and never scroll.
        val tinyPan = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = -500f,
            offsetY = -500f,
            panX = Float.MIN_VALUE,
            panY = Float.MIN_VALUE
        )
        assertAllFinite(tinyPan, "tiny pan")
        assertEquals(0f, tinyPan.listScrollDelta, 0f)
        val negativeZero = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = 0f,
            panX = -0f,
            panY = -0f
        )
        assertAllFinite(negativeZero, "negative zero")
        assertEquals(0f, negativeZero.listScrollDelta, 0f)
    }

    @Test
    fun horizontalOverflowOnlyClampsAndNeverScrollsTheList() {
        // 2x zoom on a 1000x800 viewport -> maxX = 500, maxY = 400.
        val right = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 800f,
            offsetX = 0f,
            offsetY = 0f,
            panX = 700f,
            panY = 0f
        )
        assertEquals(500f, right.offsetX, 0f)
        assertEquals(0f, right.offsetY, 0f)
        assertEquals("horizontal overflow must not scroll the list", 0f, right.listScrollDelta, 0f)

        val left = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 800f,
            offsetX = 0f,
            offsetY = 0f,
            panX = -700f,
            panY = 0f
        )
        assertEquals(-500f, left.offsetX, 0f)
        assertEquals(0f, left.listScrollDelta, 0f)

        // Diagonal: horizontal overflow is discarded while vertical overflow still becomes scroll.
        val diagonal = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = 0f,
            panX = 700f,
            panY = -600f
        )
        assertEquals(500f, diagonal.offsetX, 0f)
        assertEquals(-500f, diagonal.offsetY, 0f)
        assertEquals(50f, diagonal.listScrollDelta, 1e-4f)
    }

    @Test
    fun scaleOneAndBelowOnePanAtTheViewportEdgeAndScrollWithoutZoom() {
        // At 1x (or an invalid < 1 scale that falls back to 1x) the pan range collapses to zero,
        // so every vertical delta becomes list scroll without any graphics-layer offset.
        val atOne = computeZoomedPanStep(
            scale = 1f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = 0f,
            panX = 30f,
            panY = -10f
        )
        assertEquals(0f, atOne.offsetX, 0f)
        assertEquals(0f, atOne.offsetY, 0f)
        assertEquals(10f, atOne.listScrollDelta, 1e-4f)

        val belowOne = computeZoomedPanStep(
            scale = 0.5f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = 0f,
            panX = 30f,
            panY = -10f
        )
        assertEquals(atOne, belowOne)
    }

    @Test
    fun nonFiniteInputsFallBackAndNeverProduceNaNOrInfinity() {
        val nonFiniteValues = listOf(
            Float.NaN,
            Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY
        )
        for (bad in nonFiniteValues) {
            val badScale = computeZoomedPanStep(
                scale = bad,
                viewportWidthPx = 1000f,
                viewportHeightPx = 1000f,
                offsetX = 0f,
                offsetY = 0f,
                panX = 0f,
                panY = -10f
            )
            assertAllFinite(badScale, "scale=$bad")
            assertEquals(0f, badScale.offsetX, 0f)
            assertEquals(0f, badScale.offsetY, 0f)
            assertEquals("an invalid scale falls back to 1x", 10f, badScale.listScrollDelta, 1e-4f)

            val badOffset = computeZoomedPanStep(
                scale = 2f,
                viewportWidthPx = 1000f,
                viewportHeightPx = 1000f,
                offsetX = bad,
                offsetY = bad,
                panX = 10f,
                panY = -10f
            )
            assertAllFinite(badOffset, "offset=$bad")
            assertEquals(10f, badOffset.offsetX, 0f)
            assertEquals(-10f, badOffset.offsetY, 0f)
            assertEquals(0f, badOffset.listScrollDelta, 0f)

            val badPan = computeZoomedPanStep(
                scale = 2f,
                viewportWidthPx = 1000f,
                viewportHeightPx = 1000f,
                offsetX = 20f,
                offsetY = -30f,
                panX = bad,
                panY = bad
            )
            assertAllFinite(badPan, "pan=$bad")
            assertEquals(20f, badPan.offsetX, 0f)
            assertEquals(-30f, badPan.offsetY, 0f)
            assertEquals(0f, badPan.listScrollDelta, 0f)

            val badViewportWidth = computeZoomedPanStep(
                scale = 2f,
                viewportWidthPx = bad,
                viewportHeightPx = 1000f,
                offsetX = 0f,
                offsetY = 0f,
                panX = 100f,
                panY = -100f
            )
            assertEquals(ZoomedPanStep(0f, 0f, 0f), badViewportWidth)

            val badViewportHeight = computeZoomedPanStep(
                scale = 2f,
                viewportWidthPx = 1000f,
                viewportHeightPx = bad,
                offsetX = 0f,
                offsetY = 0f,
                panX = 100f,
                panY = -100f
            )
            assertEquals(ZoomedPanStep(0f, 0f, 0f), badViewportHeight)
        }

        val negativeScale = computeZoomedPanStep(
            scale = -2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = 0f,
            panX = 0f,
            panY = -10f
        )
        assertAllFinite(negativeScale, "negative scale")
        assertEquals(0f, negativeScale.offsetY, 0f)
        assertEquals(10f, negativeScale.listScrollDelta, 1e-4f)

        val zeroScale = computeZoomedPanStep(
            scale = 0f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = 0f,
            offsetY = 0f,
            panX = 0f,
            panY = -10f
        )
        assertAllFinite(zeroScale, "zero scale")
        assertEquals(0f, zeroScale.offsetY, 0f)
        assertEquals(10f, zeroScale.listScrollDelta, 1e-4f)

        for (step in listOf(
            computeZoomedPanStep(
                scale = 2f,
                viewportWidthPx = 0f,
                viewportHeightPx = 1000f,
                offsetX = 0f,
                offsetY = 0f,
                panX = 0f,
                panY = -10f
            ),
            computeZoomedPanStep(
                scale = 2f,
                viewportWidthPx = 1000f,
                viewportHeightPx = -1f,
                offsetX = 0f,
                offsetY = 0f,
                panX = 0f,
                panY = -10f
            ),
            computeZoomedPanStep(
                scale = Float.NaN,
                viewportWidthPx = Float.NaN,
                viewportHeightPx = Float.NaN,
                offsetX = Float.NaN,
                offsetY = Float.NaN,
                panX = Float.NaN,
                panY = Float.NaN
            )
        )) {
            assertEquals(ZoomedPanStep(0f, 0f, 0f), step)
        }
    }

    @Test
    fun extremeFiniteInputsStayFiniteAndBounded() {
        val max = Float.MAX_VALUE

        // Huge viewport and horizontal/vertical pans at 3.5x: Double intermediates keep the
        // max-offset multiplication finite and outputs clamp to the finite Float range.
        val extremeViewport = computeZoomedPanStep(
            scale = 3.5f,
            viewportWidthPx = max,
            viewportHeightPx = max,
            offsetX = 0f,
            offsetY = 0f,
            panX = max,
            panY = -max
        )
        assertAllFinite(extremeViewport, "extreme viewport")
        assertEquals(max, extremeViewport.offsetX, 0f)
        assertEquals(-max, extremeViewport.offsetY, 0f)

        // Extreme offsets and pans on a normal viewport: offsets clamp to +/-500 and the huge
        // vertical overflow is clamped to a finite Float rather than overflowing to Infinity.
        val extremeOffset = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1000f,
            offsetX = max,
            offsetY = -max,
            panX = max,
            panY = -max
        )
        assertAllFinite(extremeOffset, "extreme offset")
        assertEquals(500f, extremeOffset.offsetX, 0f)
        assertEquals(-500f, extremeOffset.offsetY, 0f)
        assertTrue(extremeOffset.listScrollDelta > 0f)
        assertEquals(max, extremeOffset.listScrollDelta, 0f)

        // Extreme scale and viewport together.
        val extremeScale = computeZoomedPanStep(
            scale = max,
            viewportWidthPx = max,
            viewportHeightPx = max,
            offsetX = -max,
            offsetY = max,
            panX = max,
            panY = -max
        )
        assertAllFinite(extremeScale, "extreme scale")

        // Mixed extreme values in one call.
        val mixed = computeZoomedPanStep(
            scale = 3.5f,
            viewportWidthPx = max,
            viewportHeightPx = 1f,
            offsetX = -max,
            offsetY = max,
            panX = max,
            panY = max
        )
        assertAllFinite(mixed, "mixed extreme")
    }

    @Test
    fun repeatedCallsWithTheSameInputAreDeterministic() {
        val expected = computeZoomedPanStep(
            scale = 2f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 800f,
            offsetX = 40f,
            offsetY = -70f,
            panX = 90f,
            panY = -600f
        )
        assertEquals(130f, expected.offsetX, 0f)
        assertEquals(-400f, expected.offsetY, 0f)
        assertEquals(135f, expected.listScrollDelta, 1e-4f)
        repeat(5) {
            assertEquals(
                expected,
                computeZoomedPanStep(
                    scale = 2f,
                    viewportWidthPx = 1000f,
                    viewportHeightPx = 800f,
                    offsetX = 40f,
                    offsetY = -70f,
                    panX = 90f,
                    panY = -600f
                )
            )
        }
    }
}
