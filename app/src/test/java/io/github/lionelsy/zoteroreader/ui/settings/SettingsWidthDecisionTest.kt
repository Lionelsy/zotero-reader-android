package io.github.lionelsy.zoteroreader.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the width decisions behind the settings layout fixes. Compose measures text on a
 * device; these tests drive the same production functions and constants with synthetic widths so
 * their boundaries stay covered on the JVM.
 */
class SettingsWidthDecisionTest {

    @Test
    fun backupActionsStackStacksOnlyWhenLongestLabelExceedsHalfRowLabelSpace() {
        val availableWidthDp = 292f
        val perButton = (availableWidthDp - BACKUP_ACTION_GAP_DP) / 2f
        val labelSpace = perButton - 2f * BACKUP_ACTION_HORIZONTAL_PADDING_DP -
            BACKUP_ACTION_ICON_DP - BACKUP_ACTION_ICON_GAP_DP
        assertFalse(backupActionsStack(availableWidthDp, labelSpace - 0.1f))
        assertFalse(
            "a label matching the available space stays on one row",
            backupActionsStack(availableWidthDp, labelSpace)
        )
        assertTrue(backupActionsStack(availableWidthDp, labelSpace + 0.1f))
    }

    @Test
    fun cacheLimitRowsNeverOverflowAvailableWidth() {
        for (availableWidthDp in 120..400) {
            val width = availableWidthDp.toFloat()
            for (columns in 1..5) {
                val optionWidth = cacheLimitOptionWidthDp(width, columns)
                val total = columns * optionWidth + CACHE_LIMIT_OPTION_GAP_DP * (columns - 1)
                assertTrue(
                    "$columns columns leave non-positive width at ${width}dp: $optionWidth",
                    optionWidth > 0f
                )
                assertTrue(
                    "$columns columns plus gaps must fit ${width}dp, was $total",
                    total <= width
                )
            }
        }
    }

    @Test
    fun cacheLimitSegmentsKeepTheMinimumTouchTargetOnANarrowPicker() {
        val pickerInnerWidthDp = 246f
        for (widestLabelWidthDp in listOf(23f, 49.9f)) {
            val columns = cacheLimitColumnCount(pickerInnerWidthDp, widestLabelWidthDp)
            val optionWidth = cacheLimitOptionWidthDp(pickerInnerWidthDp, columns)
            assertTrue(
                "$columns columns at $pickerInnerWidthDp dp leave ${optionWidth}dp for a " +
                    "${widestLabelWidthDp}dp label, under the minimum touch target",
                optionWidth >= CACHE_LIMIT_OPTION_MIN_WIDTH_DP
            )
        }
    }

    @Test
    fun securityPostureValueStacksExactlyWhenItOverflows() {
        val availableWidthDp = 300f
        val labelWidthDp = 100f
        val room = availableWidthDp - labelWidthDp - SECURITY_POSTURE_LABEL_GAP_DP
        assertFalse(securityPostureValueStacks(availableWidthDp, labelWidthDp, room - 0.1f))
        assertFalse(securityPostureValueStacks(availableWidthDp, labelWidthDp, room))
        assertTrue(securityPostureValueStacks(availableWidthDp, labelWidthDp, room + 0.1f))
    }

    @Test
    fun oneDriveBadgeNeedsOwnRowOnlyWhenItOverflowsTheSharedRow() {
        val availableWidthDp = 300f
        val signOutWidthDp = 80f
        val sharedRowRoom = availableWidthDp - signOutWidthDp
        assertFalse(oneDriveBadgeNeedsOwnRow(availableWidthDp, sharedRowRoom - 0.1f, signOutWidthDp))
        assertFalse(oneDriveBadgeNeedsOwnRow(availableWidthDp, sharedRowRoom, signOutWidthDp))
        assertTrue(oneDriveBadgeNeedsOwnRow(availableWidthDp, sharedRowRoom + 0.1f, signOutWidthDp))
    }

    @Test
    fun signOutButtonWidthIsLabelPlusPaddingOrMinimum() {
        assertEquals(
            "a short label still gets the minimum button width",
            SIGN_OUT_BUTTON_MIN_WIDTH_DP,
            signOutButtonWidthDp(20f),
            0.01f
        )
        assertEquals(
            46f + 2f * SIGN_OUT_BUTTON_HORIZONTAL_PADDING_DP,
            signOutButtonWidthDp(46f),
            0.01f
        )
        assertEquals(
            80f + 2f * SIGN_OUT_BUTTON_HORIZONTAL_PADDING_DP,
            signOutButtonWidthDp(80f),
            0.01f
        )
        assertTrue(signOutButtonWidthDp(80f) > signOutButtonWidthDp(46f))
    }

    @Test
    fun syncFooterStacksBelowMinWidthOrAtLargeFont() {
        assertFalse(syncFooterStacks(292f, 1.0f))
        assertFalse(syncFooterStacks(SYNC_FOOTER_SIDE_BY_SIDE_MIN_WIDTH_DP, 1f))
        assertFalse(syncFooterStacks(SYNC_FOOTER_SIDE_BY_SIDE_MIN_WIDTH_DP + 1f, 1f))
        assertTrue(syncFooterStacks(SYNC_FOOTER_SIDE_BY_SIDE_MIN_WIDTH_DP - 1f, 1f))
        assertFalse(syncFooterStacks(292f, 1.49f))
        assertTrue(syncFooterStacks(292f, 1.5f))
        assertTrue(syncFooterStacks(292f, 2.0f))
    }
}
