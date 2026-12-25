package io.github.lionelsy.zoteroreader.ui.pdf

import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for the bottom scrubber bar's pure navigation model (P2-22).
 *
 * The previous/next buttons, accessibility custom actions, progress semantics, visible slider
 * release target and SetProgress handler all derive from [PdfScrubberNavigation] and its companion
 * policy functions. In two-page mode the boundaries and targets follow the spread-row model
 * instead of treating the anchor page index as a page step. Expected values are the frozen
 * DESIGN-A §3.2 boundary tables (N=1..6, single-page and spread; odd/even last pages; left/right
 * anchors on the first spread).
 */
class PdfScrubberPolicyTest {

    private data class SetProgressCase(
        val raw: Float,
        val currentPage: Int,
        val pageCount: Int,
        val spread: Boolean,
        val expected: Int?
    )

    private data class A11yExpectation(
        val maxProgress: Float,
        val steps: Int
    )

    private fun nav(p: Int, n: Int, spread: Boolean): PdfScrubberNavigation =
        resolvePdfScrubberNavigation(p, n, spread)

    private fun window(p: Int, n: Int, spread: Boolean): PdfScrubberPageWindow? =
        nav(p, n, spread).pageWindow

    @Test
    fun singlePageNavigationMatchesPageRowsForOneToSixPages() {
        for (n in 1..6) {
            for (p in 0 until n) {
                val row = nav(p, n, spread = false)
                val label = "single n=$n p=$p"
                assertEquals("$label rowIndex", p, row.rowIndex)
                assertEquals("$label canGoPrevious", p > 0, row.canGoPrevious)
                assertEquals(
                    "$label previousTargetPage",
                    if (p > 0) p - 1 else null,
                    row.previousTargetPage
                )
                assertEquals("$label canGoNext", p < n - 1, row.canGoNext)
                assertEquals(
                    "$label nextTargetPage",
                    if (p < n - 1) p + 1 else null,
                    row.nextTargetPage
                )
                assertNull("$label pageWindow", row.pageWindow)
                assertEquals("$label currentPage1Based", p + 1, row.currentPage1Based)
                assertEquals("$label pageCount", n, row.pageCount)
            }
        }
    }

    @Test
    fun spreadNavigationUsesSpreadRowsForOneToSixPages() {
        for (n in 1..6) {
            val maxRow = (n + 1) / 2 - 1
            for (p in 0 until n) {
                val row = p / 2
                val spread = nav(p, n, spread = true)
                val label = "spread n=$n p=$p"
                assertEquals("$label rowIndex", row, spread.rowIndex)
                assertEquals("$label canGoPrevious", row > 0, spread.canGoPrevious)
                assertEquals(
                    "$label previousTargetPage",
                    if (row > 0) (row - 1) * 2 else null,
                    spread.previousTargetPage
                )
                assertEquals("$label canGoNext", row < maxRow, spread.canGoNext)
                assertEquals(
                    "$label nextTargetPage",
                    if (row < maxRow) (row + 1) * 2 else null,
                    spread.nextTargetPage
                )
                assertEquals(
                    "$label pageWindow",
                    PdfScrubberPageWindow(
                        leftPage1Based = 2 * row + 1,
                        rightPage1Based = minOf(2 * row + 2, n)
                    ),
                    spread.pageWindow
                )
                assertEquals("$label currentPage1Based", p + 1, spread.currentPage1Based)
                assertEquals("$label pageCount", n, spread.pageCount)
            }
        }
    }

    @Test
    fun spreadBoundariesNeverEnablePreviousOnTheFirstRowOrNextOnTheLastRow() {
        for (n in 1..8) {
            val maxRow = PdfSplitLayoutPolicy.maxRowIndex(true, n)
            assertEquals("maxRow n=$n", (n + 1) / 2 - 1, maxRow)
            for (p in 0 until n) {
                val spread = nav(p, n, spread = true)
                val label = "spread n=$n p=$p row=${spread.rowIndex}"
                assertTrue("$label row in 0..$maxRow", spread.rowIndex in 0..maxRow)
                if (spread.rowIndex == 0) {
                    assertFalse("$label first row disables previous", spread.canGoPrevious)
                    assertNull("$label first row has no previous target", spread.previousTargetPage)
                }
                if (spread.rowIndex == maxRow) {
                    assertFalse("$label last row disables next", spread.canGoNext)
                    assertNull("$label last row has no next target", spread.nextTargetPage)
                }
            }
        }
    }

    @Test
    fun spreadPreviousAndNextTargetsAreAdjacentRowLeftPages() {
        for (n in 1..8) {
            val maxRow = PdfSplitLayoutPolicy.maxRowIndex(true, n)
            for (p in 0 until n) {
                val spread = nav(p, n, spread = true)
                val row = spread.rowIndex
                val label = "spread n=$n p=$p row=$row"

                val previous = spread.previousTargetPage
                if (row > 0) {
                    assertTrue("$label previous target exists above the first row", previous != null)
                    if (previous != null) {
                        assertTrue("$label previous target in range", previous in 0 until n)
                        assertEquals("$label previous target is a row left page", 0, previous % 2)
                        assertEquals("$label previous target row", row - 1, previous / 2)
                    }
                } else {
                    assertNull("$label no previous target on the first row", previous)
                }

                val next = spread.nextTargetPage
                if (row < maxRow) {
                    assertTrue("$label next target exists below the last row", next != null)
                    if (next != null) {
                        assertTrue("$label next target in range", next in 0 until n)
                        assertEquals("$label next target is a row left page", 0, next % 2)
                        assertEquals("$label next target row", row + 1, next / 2)
                    }
                } else {
                    assertNull("$label no next target on the last row", next)
                }
            }
        }
    }

    @Test
    fun spreadPageWindowCoversTheWholeRowForOddAndEvenLastRows() {
        val expected = mapOf(
            (1 to 0) to (1 to 1),
            (2 to 0) to (1 to 2), (2 to 1) to (1 to 2),
            (3 to 0) to (1 to 2), (3 to 1) to (1 to 2), (3 to 2) to (3 to 3),
            (4 to 0) to (1 to 2), (4 to 1) to (1 to 2), (4 to 2) to (3 to 4), (4 to 3) to (3 to 4),
            (5 to 0) to (1 to 2), (5 to 1) to (1 to 2), (5 to 2) to (3 to 4),
            (5 to 3) to (3 to 4), (5 to 4) to (5 to 5),
            (6 to 0) to (1 to 2), (6 to 1) to (1 to 2), (6 to 2) to (3 to 4),
            (6 to 3) to (3 to 4), (6 to 4) to (5 to 6), (6 to 5) to (5 to 6)
        )
        for (n in 1..6) {
            for (p in 0 until n) {
                val (left, right) = expected.getValue(n to p)
                assertEquals(
                    "window n=$n p=$p",
                    PdfScrubberPageWindow(leftPage1Based = left, rightPage1Based = right),
                    window(p, n, spread = true)
                )
            }
        }
        for (n in 1..12) {
            for (p in 0 until n) {
                val actual = window(p, n, spread = true)
                val label = "window n=$n p=$p"
                assertTrue("$label exists in spread mode", actual != null)
                if (actual != null) {
                    val row = p / 2
                    assertEquals("$label left", 2 * row + 1, actual.leftPage1Based)
                    assertEquals("$label right", minOf(2 * row + 2, n), actual.rightPage1Based)
                    assertTrue("$label left <= right", actual.leftPage1Based <= actual.rightPage1Based)
                    assertTrue("$label right <= n", actual.rightPage1Based <= n)
                }
            }
        }
    }

    @Test
    fun outOfRangeAndNonPositiveInputsAreClampedSafely() {
        val nonPositivePageCounts = listOf(
            Triple(0, 0, true),
            Triple(0, 0, false),
            Triple(5, -1, true),
            Triple(5, -1, false),
            Triple(-2, -3, true)
        )
        for ((p, n, spread) in nonPositivePageCounts) {
            val zero = nav(p, n, spread)
            val label = "zero n=$n p=$p spread=$spread"
            assertEquals("$label rowIndex", 0, zero.rowIndex)
            assertFalse("$label canGoPrevious", zero.canGoPrevious)
            assertNull("$label previousTargetPage", zero.previousTargetPage)
            assertFalse("$label canGoNext", zero.canGoNext)
            assertNull("$label nextTargetPage", zero.nextTargetPage)
            assertNull("$label pageWindow", zero.pageWindow)
            assertEquals("$label currentPage1Based", 0, zero.currentPage1Based)
            assertEquals("$label pageCount", 0, zero.pageCount)
        }

        for (spread in listOf(false, true)) {
            assertEquals(
                "p=-3 clamps to page 0 (spread=$spread)",
                nav(0, 5, spread),
                nav(-3, 5, spread)
            )
            assertEquals(
                "p=999 clamps to page 4 (spread=$spread)",
                nav(4, 5, spread),
                nav(999, 5, spread)
            )
            assertEquals(
                "p=5 clamps to page 4 (spread=$spread)",
                nav(4, 5, spread),
                nav(5, 5, spread)
            )
        }

        val singleSpreadRow = nav(0, 1, spread = true)
        val onePage = "n=1 spread"
        assertEquals("$onePage rowIndex", 0, singleSpreadRow.rowIndex)
        assertFalse("$onePage canGoPrevious", singleSpreadRow.canGoPrevious)
        assertNull("$onePage previousTargetPage", singleSpreadRow.previousTargetPage)
        assertFalse("$onePage canGoNext", singleSpreadRow.canGoNext)
        assertNull("$onePage nextTargetPage", singleSpreadRow.nextTargetPage)
        assertEquals("$onePage pageWindow", PdfScrubberPageWindow(1, 1), singleSpreadRow.pageWindow)
        assertEquals("$onePage currentPage1Based", 1, singleSpreadRow.currentPage1Based)
        assertEquals("$onePage pageCount", 1, singleSpreadRow.pageCount)
    }

    @Test
    fun scrubberJumpNormalizationSnapsRightPageToRowLeftInSpreadMode() {
        val single = listOf(-1 to 0, 0 to 0, 2 to 2, 4 to 4, 5 to 4)
        for ((raw, expected) in single) {
            assertEquals(
                "single normalize raw=$raw n=5",
                expected,
                normalizePdfScrubberJumpTarget(raw, 5, false)
            )
        }
        val spread = listOf(-3 to 0, 0 to 0, 1 to 0, 2 to 2, 3 to 2, 4 to 4, 5 to 4, 9 to 4)
        for ((raw, expected) in spread) {
            assertEquals(
                "spread normalize raw=$raw n=5",
                expected,
                normalizePdfScrubberJumpTarget(raw, 5, true)
            )
        }
        assertEquals("spread n=2 raw=0", 0, normalizePdfScrubberJumpTarget(0, 2, true))
        assertEquals("spread n=2 raw=1", 0, normalizePdfScrubberJumpTarget(1, 2, true))
        assertEquals("spread n=4 raw=3", 2, normalizePdfScrubberJumpTarget(3, 4, true))
        assertEquals("spread n=6 raw=5", 4, normalizePdfScrubberJumpTarget(5, 6, true))
        assertEquals("n=0 spread", 0, normalizePdfScrubberJumpTarget(3, 0, true))
        assertEquals("n=0 single", 0, normalizePdfScrubberJumpTarget(3, 0, false))
        assertEquals("n=-2 spread", 0, normalizePdfScrubberJumpTarget(3, -2, true))

        // Explicit jumps (jumpToPage, annotations, notes) keep an odd page inside its spread row;
        // only the scrubber targets snap to the row's left page (DESIGN-A I22-8).
        assertEquals(
            "explicit jump anchor stays on odd page 3 in spread row 1",
            3,
            resolveCurrentPageIndex(
                centeredRowIndex = 1,
                pageCount = 4,
                isTwoPageSpread = true,
                anchorPageIndex = 3
            )
        )
    }

    @Test
    fun scrubberReleaseTargetRoundsClampsNormalizesAndHandlesNonFiniteValues() {
        fun release(scrubValue: Float, pageCount: Int, spread: Boolean, expected: Int) {
            assertEquals(
                "release(scrubValue=$scrubValue, n=$pageCount, spread=$spread)",
                expected,
                resolvePdfScrubberReleaseTarget(scrubValue, pageCount, spread)
            )
        }

        // N=5 spread
        release(0.4f, 5, true, 0)
        release(0.5f, 5, true, 0)
        release(1.4f, 5, true, 0)
        release(1.5f, 5, true, 2)
        release(2.5f, 5, true, 2)
        release(3.6f, 5, true, 4)
        release(-3f, 5, true, 0)
        release(0f, 5, true, 0)
        release(999f, 5, true, 4)
        release(Float.NaN, 5, true, 0)
        release(Float.POSITIVE_INFINITY, 5, true, 0)
        release(Float.NEGATIVE_INFINITY, 5, true, 0)

        // N=5 single
        release(0.4f, 5, false, 0)
        release(0.5f, 5, false, 1)
        release(1.4f, 5, false, 1)
        release(1.5f, 5, false, 2)
        release(2.5f, 5, false, 3)
        release(3.6f, 5, false, 4)
        release(-3f, 5, false, 0)
        release(0f, 5, false, 0)
        release(999f, 5, false, 4)
        release(Float.NaN, 5, false, 0)
        release(Float.POSITIVE_INFINITY, 5, false, 0)
        release(Float.NEGATIVE_INFINITY, 5, false, 0)

        // N=2 spread: the only spread row covers pages 1-2, so any finite release lands on page 0.
        release(0f, 2, true, 0)
        release(0.5f, 2, true, 0)
        release(1f, 2, true, 0)
        release(1.999f, 2, true, 0)
        release(999f, 2, true, 0)
        release(Float.NaN, 2, true, 0)

        // N=2 single
        release(0.5f, 2, false, 1)
        release(1f, 2, false, 1)
        release(999f, 2, false, 1)
        release(Float.NaN, 2, false, 0)

        // N=1 in both modes always lands on page 0.
        for (spread in listOf(false, true)) {
            release(0f, 1, spread, 0)
            release(0.5f, 1, spread, 0)
            release(999f, 1, spread, 0)
            release(Float.NaN, 1, spread, 0)
            release(-3f, 1, spread, 0)
        }

        // Non-positive page counts fall back to 0.
        release(0.4f, 0, false, 0)
        release(0.4f, 0, true, 0)
        release(1.5f, -1, true, 0)
        release(1.5f, -1, false, 0)
        release(Float.NaN, 0, true, 0)
        release(Float.POSITIVE_INFINITY, 0, false, 0)

        // Property loop: finite results follow round -> clamp -> spread normalization; non-finite
        // values always fall back to 0.
        val baseSamples = listOf(-5f, 0f, 0.4f, 0.5f, 1.4f, 1.5f)
        for (n in 1..8) {
            val finiteSamples = baseSamples + listOf(n - 1f, n + 0.5f, 999f)
            for (spread in listOf(false, true)) {
                for (value in finiteSamples) {
                    val result = resolvePdfScrubberReleaseTarget(value, n, spread)
                    val label = "release value=$value n=$n spread=$spread"
                    assertTrue("$label in range", result in 0 until n)
                    if (spread) {
                        assertEquals("$label even", 0, result % 2)
                        assertEquals(
                            "$label spread normalization",
                            (value.roundToInt().coerceIn(0, n - 1) / 2) * 2,
                            result
                        )
                    } else {
                        assertEquals(
                            "$label single page clamp",
                            value.roundToInt().coerceIn(0, n - 1),
                            result
                        )
                    }
                }
                for (nonFinite in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
                    assertEquals(
                        "non-finite value=$nonFinite n=$n spread=$spread",
                        0,
                        resolvePdfScrubberReleaseTarget(nonFinite, n, spread)
                    )
                }
            }
        }
    }

    @Test
    fun accessibilityProgressRangeAndStepsMatchTheRowModel() {
        val expected = mapOf(
            (1 to false) to A11yExpectation(0f, 0),
            (1 to true) to A11yExpectation(0f, 0),
            (2 to false) to A11yExpectation(1f, 0),
            (2 to true) to A11yExpectation(0f, 0),
            (3 to false) to A11yExpectation(2f, 1),
            (3 to true) to A11yExpectation(1f, 0),
            (4 to false) to A11yExpectation(3f, 2),
            (4 to true) to A11yExpectation(1f, 0),
            (5 to false) to A11yExpectation(4f, 3),
            (5 to true) to A11yExpectation(2f, 1),
            (6 to false) to A11yExpectation(5f, 4),
            (6 to true) to A11yExpectation(2f, 1)
        )
        for ((key, expectation) in expected) {
            val (n, spread) = key
            val model = pdfScrubberAccessibilityModel(n, spread)
            assertEquals(
                "a11y n=$n spread=$spread maxProgress",
                expectation.maxProgress,
                model.maxProgress,
                0f
            )
            assertEquals("a11y n=$n spread=$spread steps", expectation.steps, model.steps)
            for (p in 0 until n) {
                val expectedCurrent = if (spread) (p / 2).toFloat() else p.toFloat()
                assertEquals(
                    "a11y current n=$n p=$p spread=$spread",
                    expectedCurrent,
                    pdfScrubberAccessibilityCurrent(p.toFloat(), n, spread),
                    0f
                )
            }
        }

        assertEquals(
            "spread current rounds to the page then halves to the row",
            2f,
            pdfScrubberAccessibilityCurrent(3.6f, 5, true),
            0f
        )
        assertEquals(
            "single current clamps without rounding",
            3.6f,
            pdfScrubberAccessibilityCurrent(3.6f, 5, false),
            0f
        )
        assertEquals(0f, pdfScrubberAccessibilityCurrent(-2f, 5, false), 0f)
        assertEquals(4f, pdfScrubberAccessibilityCurrent(99f, 5, false), 0f)
        assertEquals(0f, pdfScrubberAccessibilityCurrent(-2f, 5, true), 0f)
        assertEquals(2f, pdfScrubberAccessibilityCurrent(99f, 5, true), 0f)
    }

    @Test
    fun setProgressTargetsRowLeftPagesAndRejectsNonFiniteOrOutOfRange() {
        val cases = listOf(
            SetProgressCase(raw = 1f, currentPage = 0, pageCount = 5, spread = true, expected = 2),
            SetProgressCase(raw = 2f, currentPage = 2, pageCount = 5, spread = true, expected = 4),
            SetProgressCase(raw = 1f, currentPage = 2, pageCount = 5, spread = true, expected = null),
            SetProgressCase(raw = 2f, currentPage = 4, pageCount = 5, spread = true, expected = null),
            SetProgressCase(raw = 0.5f, currentPage = 0, pageCount = 5, spread = true, expected = 2),
            SetProgressCase(raw = 0.2f, currentPage = 0, pageCount = 5, spread = true, expected = 2),
            SetProgressCase(raw = 0f, currentPage = 2, pageCount = 5, spread = true, expected = 0),
            SetProgressCase(raw = 1f, currentPage = 4, pageCount = 5, spread = true, expected = 2),
            SetProgressCase(raw = -0.1f, currentPage = 0, pageCount = 5, spread = true, expected = null),
            SetProgressCase(raw = 3f, currentPage = 0, pageCount = 5, spread = true, expected = null),
            SetProgressCase(raw = Float.NaN, currentPage = 0, pageCount = 5, spread = true, expected = null),
            SetProgressCase(raw = Float.POSITIVE_INFINITY, currentPage = 0, pageCount = 5, spread = true, expected = null),
            SetProgressCase(raw = Float.NEGATIVE_INFINITY, currentPage = 0, pageCount = 5, spread = true, expected = null),
            SetProgressCase(raw = 2f, currentPage = 0, pageCount = 5, spread = false, expected = 2),
            SetProgressCase(raw = 4f, currentPage = 4, pageCount = 5, spread = false, expected = null),
            SetProgressCase(raw = 1f, currentPage = 0, pageCount = 4, spread = true, expected = 2),
            SetProgressCase(raw = 1f, currentPage = 2, pageCount = 4, spread = true, expected = null),
            SetProgressCase(raw = 0f, currentPage = 0, pageCount = 1, spread = true, expected = null)
        )
        for (case in cases) {
            val label = "setProgress raw=${case.raw} current=${case.currentPage} " +
                "n=${case.pageCount} spread=${case.spread}"
            val target = resolvePdfScrubberSetProgressTarget(
                case.raw,
                case.currentPage,
                case.pageCount,
                case.spread
            )
            assertEquals(label, case.expected, target)
            if (target != null) {
                assertTrue("$label target in range", target in 0 until case.pageCount)
                if (case.spread) {
                    assertEquals("$label target is a row left page", 0, target % 2)
                }
            }
        }

        // Property loop: accepted targets are valid pages and spread targets are always even.
        val rawSamples = listOf(
            -1f, -0.1f, 0f, 0.2f, 0.5f, 1f, 1.5f, 2f, 3f, 4f, 5f, 10f,
            Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY
        )
        for (n in 1..6) {
            for (spread in listOf(false, true)) {
                for (current in 0 until n) {
                    for (raw in rawSamples) {
                        val target = resolvePdfScrubberSetProgressTarget(raw, current, n, spread)
                        val label = "setProgress property raw=$raw current=$current n=$n spread=$spread"
                        if (target != null) {
                            assertTrue("$label target in range", target in 0 until n)
                            if (spread) {
                                assertEquals("$label target is a row left page", 0, target % 2)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun navigationFlagsTargetsAndAccessibilityCurrentAgreeAcrossModes() {
        for (n in 1..6) {
            for (p in 0 until n) {
                for (spread in listOf(false, true)) {
                    val model = resolvePdfScrubberNavigation(p, n, spread)
                    val label = "model n=$n p=$p spread=$spread"
                    assertEquals(
                        "$label canGoPrevious iff previousTargetPage",
                        model.previousTargetPage != null,
                        model.canGoPrevious
                    )
                    assertEquals(
                        "$label canGoNext iff nextTargetPage",
                        model.nextTargetPage != null,
                        model.canGoNext
                    )
                    model.previousTargetPage?.let { target ->
                        assertTrue("$label previous target in range", target in 0 until n)
                        if (spread) {
                            assertEquals("$label previous target even", 0, target % 2)
                        }
                    }
                    model.nextTargetPage?.let { target ->
                        assertTrue("$label next target in range", target in 0 until n)
                        if (spread) {
                            assertEquals("$label next target even", 0, target % 2)
                        }
                    }
                    assertEquals("$label currentPage1Based", p + 1, model.currentPage1Based)
                    assertEquals("$label pageCount", n, model.pageCount)
                    assertEquals(
                        "$label pageWindow null iff single-page",
                        !spread,
                        model.pageWindow == null
                    )
                    val expectedA11yCurrent = if (spread) model.rowIndex.toFloat() else p.toFloat()
                    assertEquals(
                        "$label accessibility current follows the row model",
                        expectedA11yCurrent,
                        pdfScrubberAccessibilityCurrent(p.toFloat(), n, spread),
                        0f
                    )
                }
            }
        }
    }

    @Test
    fun zeroOrNegativePageCountNeverProducesAnActionableNavigation() {
        for (n in listOf(0, -1)) {
            for (p in listOf(-3, 0, 5)) {
                for (spread in listOf(false, true)) {
                    val zero = resolvePdfScrubberNavigation(p, n, spread)
                    val label = "zero n=$n p=$p spread=$spread"
                    assertEquals("$label rowIndex", 0, zero.rowIndex)
                    assertFalse("$label canGoPrevious", zero.canGoPrevious)
                    assertNull("$label previousTargetPage", zero.previousTargetPage)
                    assertFalse("$label canGoNext", zero.canGoNext)
                    assertNull("$label nextTargetPage", zero.nextTargetPage)
                    assertNull("$label pageWindow", zero.pageWindow)
                    assertEquals("$label currentPage1Based", 0, zero.currentPage1Based)
                    assertEquals("$label pageCount", 0, zero.pageCount)
                }
            }
        }

        assertNull(resolvePdfScrubberSetProgressTarget(0f, 0, 0, true))
        assertNull(resolvePdfScrubberSetProgressTarget(0f, 0, 0, false))
        assertNull(resolvePdfScrubberSetProgressTarget(1f, 0, -1, false))

        assertEquals(0, normalizePdfScrubberJumpTarget(3, 0, true))
        assertEquals(0, normalizePdfScrubberJumpTarget(3, 0, false))
        assertEquals(0, normalizePdfScrubberJumpTarget(3, -1, true))

        for (spread in listOf(false, true)) {
            val model = pdfScrubberAccessibilityModel(0, spread)
            assertEquals("model(0, spread=$spread) maxProgress", 0f, model.maxProgress, 0f)
            assertEquals("model(0, spread=$spread) steps", 0, model.steps)
            assertEquals(
                "current(2f, 0, spread=$spread)",
                0f,
                pdfScrubberAccessibilityCurrent(2f, 0, spread),
                0f
            )
        }
        assertEquals(0f, pdfScrubberAccessibilityCurrent(2f, -1, true), 0f)
        val negativeModel = pdfScrubberAccessibilityModel(-1, true)
        assertEquals("model(-1) maxProgress", 0f, negativeModel.maxProgress, 0f)
        assertEquals("model(-1) steps", 0, negativeModel.steps)
    }
}
