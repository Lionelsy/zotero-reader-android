package io.github.lionelsy.zoteroreader.ui.sidebar

import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionRowBudgetTest {
    private fun centre(width: Int, depth: Int, density: Float = 1f): Int {
        fun px(dp: Float) = (dp * density).roundToInt()
        return px(width.toFloat()) - 2 * px(GazetteMetrics.margin.value) -
            px(CollectionRowBudget.START_DP.toFloat()) - px(CollectionRowBudget.END_DP.toFloat()) -
            px(CollectionRowBudget.railDp(depth).toFloat()) - 2 * px(GazetteMetrics.touch.value)
    }

    @Test
    fun narrowRailIsMonotoneAndCappedAtFiveLevels() {
        assertEquals(listOf(0, 0, 4, 8, 12, 16, 20, 20), listOf(-1, 0, 1, 2, 3, 4, 5, 9)
            .map(CollectionRowBudget::railDp))
        assertEquals(48f, GazetteMetrics.touch.value, 0f)
        assertEquals(100, centre(252, 5))
        assertEquals(156, centre(308, 5))
        assertEquals(208, centre(360, 5))
    }

    @Test
    fun shortCountsKeepAColumnAndProgressReclaimsTheFullLine() {
        val width = centre(252, 0)
        val short = CollectionRowBudget.allocate(width, 15, false, 1f, 1f)
        assertTrue(short.stacked)
        assertTrue(width - short.nameStartPx - short.nameWidthPx - 4 - 15 >= 8)
        val deep = centre(252, 5)
        val large = CollectionRowBudget.allocate(deep, 58, false, 2f, 1f)
        assertEquals(CollectionRowBudget.Allocation(0, 100, true), large)
        assertEquals(large, CollectionRowBudget.allocate(deep, 96, true, 1f, 1f))
        assertEquals(CollectionRowBudget.Allocation(0, 100, false),
            CollectionRowBudget.allocate(deep, 0, false, 1f, 1f))
        // 156 - 23 - 8 - 13 - 4 = exactly the 8em minimum.
        val medium = centre(308, 5)
        assertEquals(CollectionRowBudget.Allocation(23, 108, false),
            CollectionRowBudget.allocate(medium, 13, false, 1f, 1f))
        assertTrue(CollectionRowBudget.allocate(medium, 14, false, 1f, 1f).stacked)
    }

    @Test
    fun actualTailWidthCannotSqueezeActionsOrConsumeTheTitle() {
        for (width in listOf(252, 308, 360)) {
            for (depth in listOf(0, 1, 5, 9)) {
                for (scale in listOf(0.85f, 1f, 1.3f, 1.5f, 2f)) {
                    for (density in listOf(1f, 1.5f, 2.625f, 4f)) {
                        val centrePx = centre(width, depth, density)
                        // Empty, 9, 9999, and a long completed/total string.
                        for (measured in listOf(0, 8, 30, 122)) {
                            val tail = (measured * scale * density).roundToInt()
                            val result = CollectionRowBudget.allocate(centrePx, tail, measured == 122, scale, density)
                            assertTrue(result.nameWidthPx >= 6 * 13.5f * density)
                            assertTrue(result.nameStartPx + result.nameWidthPx <= centrePx)
                            if (scale >= 1.5f) assertEquals(0, result.nameStartPx)
                            if (measured == 122) assertTrue(result.stacked)
                            if (!result.stacked && tail > 0) {
                                assertTrue(result.nameWidthPx >= 8 * 13.5f * scale.coerceAtLeast(1f) * density)
                                val gapPx = centrePx - tail - result.nameStartPx - result.nameWidthPx
                                assertTrue(gapPx >= (8 * density).roundToInt() + (4 * density).roundToInt())
                            }
                        }
                    }
                }
            }
        }
    }
}
