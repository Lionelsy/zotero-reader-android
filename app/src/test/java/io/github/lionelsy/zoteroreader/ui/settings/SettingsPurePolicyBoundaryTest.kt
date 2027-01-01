package io.github.lionelsy.zoteroreader.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Boundary behaviour of the pure settings width and reader-comfort policies: the exact 48dp
 * paper-tint tile at 216dp, the minimum one-column cache picker, strictly shrinking cache-limit
 * segments as columns increase, and non-positive row space forcing stacked backup actions.
 */
class SettingsPurePolicyBoundaryTest {

    @Test
    fun paperTintTilesReachExactly48DpAt216DpContentWidth() {
        val exact = SettingsReaderComfortPolicy.paperTintTileWidthDp(216f)
        assertEquals(48f, exact, 0.001f)
        val slightlyNarrower = SettingsReaderComfortPolicy.paperTintTileWidthDp(215.9f)
        assertTrue(
            "215.9dp content width must leave each tile below 48dp, was $slightlyNarrower",
            slightlyNarrower < 48f
        )
    }

    @Test
    fun cacheLimitColumnCountNeverDropsBelowOneColumnOnATinyPicker() {
        assertEquals(1, cacheLimitColumnCount(40f, 30f))
        assertEquals(2, cacheLimitColumnCount(100f, 30f))
        assertTrue(cacheLimitColumnCount(49f, 30f) >= 1)
        assertTrue(cacheLimitOptionWidthDp(49f, 1) >= CACHE_LIMIT_OPTION_MIN_WIDTH_DP)
        assertEquals(1, cacheLimitColumnCount(0f, 0f))
    }

    @Test
    fun cacheLimitOptionWidthShrinksStrictlyAsColumnsIncrease() {
        val widths = (1..5).map { columns -> cacheLimitOptionWidthDp(360f, columns) }
        for (index in 0 until widths.size - 1) {
            assertTrue(
                "column ${index + 1} width ${widths[index]} must exceed column ${index + 2} " +
                    "width ${widths[index + 1]}",
                widths[index] > widths[index + 1]
            )
        }
    }

    @Test
    fun backupActionsStackTreatsNonPositiveRowSpaceAsStacked() {
        assertTrue(backupActionsStack(6f, 0f))
        assertTrue(backupActionsStack(10f, 0f))
        assertTrue(backupActionsStack(0f, 0f))
        assertFalse(backupActionsStack(292f, 0f))
    }
}
