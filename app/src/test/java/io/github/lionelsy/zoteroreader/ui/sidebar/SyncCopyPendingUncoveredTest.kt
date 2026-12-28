package io.github.lionelsy.zoteroreader.ui.sidebar

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.SyncStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * H1-01 sidebar completion copy with pending-uncovered counts (red-newapi).
 *
 * Every `SyncProgress` is constructed with the new named `pendingUncoveredCount` parameter, so it
 * does not compile against `061136c`; the existing `SyncCopyTest` stays untouched.
 */
class SyncCopyPendingUncoveredTest {

    /** The shared sync vocabulary reads its wording from the default (Chinese) resources. */
    private val strings: AppStrings = ResourceFileAppStrings()

    @Test
    fun pendingUncoveredIsSubtractedFromFullSyncUpdatedAndNeverUpToDate() {
        val progress = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 3,
            papersChanged = 2,
            isFullSync = true,
            pendingUncoveredCount = 1
        )

        val result = SyncCopy.completionMessage(
            progress,
            forceFullSync = true,
            hasSyncedBefore = true,
            strings = strings
        )

        assertEquals(
            strings.plural(R.plurals.sidebar_sync_copy_completion_full_sync, 2, UiCopy.formatCount(2)),
            result
        )
        assertNotEquals(strings[R.string.sidebar_sync_copy_up_to_date], result)
    }

    @Test
    fun pendingUncoveredAllMissingIncrementalUsesZeroIncrementalNotParseFailure() {
        val progress = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 2,
            isFullSync = false,
            pendingUncoveredCount = 2
        )

        val result = SyncCopy.completionMessage(
            progress,
            forceFullSync = false,
            hasSyncedBefore = true,
            strings = strings
        )

        assertEquals(
            strings.plural(R.plurals.sidebar_sync_copy_completion_incremental, 0, UiCopy.formatCount(0), ""),
            result
        )
        assertNotEquals(strings[R.string.sidebar_sync_copy_up_to_date], result)
        assertNotEquals(
            strings.plural(R.plurals.sidebar_sync_copy_completion_pending_parse, 0, UiCopy.formatCount(0)),
            result
        )
    }

    @Test
    fun pendingUncoveredFirstSyncWithMissingUsesFirstSyncPluralZero() {
        val progress = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 1,
            pendingUncoveredCount = 1
        )

        val result = SyncCopy.completionMessage(
            progress,
            forceFullSync = false,
            hasSyncedBefore = false,
            strings = strings
        )

        assertEquals(
            strings.plural(R.plurals.sidebar_sync_copy_completion_first_sync, 0, UiCopy.formatCount(0)),
            result
        )
        assertNotEquals(strings[R.string.sidebar_sync_copy_up_to_date], result)
    }

    @Test
    fun pendingUncoveredZeroKeepsExistingUpToDateAndParseFailureBranches() {
        val upToDate = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 0,
            pendingUncoveredCount = 0
        )
        assertEquals(
            strings[R.string.sidebar_sync_copy_up_to_date],
            SyncCopy.completionMessage(
                upToDate,
                forceFullSync = false,
                hasSyncedBefore = true,
                strings = strings
            )
        )

        val pendingParse = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 1,
            pendingParseCount = 1,
            pendingUncoveredCount = 0
        )
        assertEquals(
            strings.plural(R.plurals.sidebar_sync_copy_completion_pending_parse, 1, UiCopy.formatCount(1)),
            SyncCopy.completionMessage(
                pendingParse,
                forceFullSync = false,
                hasSyncedBefore = true,
                strings = strings
            )
        )

        val skippedParse = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 1,
            skippedParseCount = 1,
            pendingUncoveredCount = 0
        )
        assertEquals(
            strings.plural(R.plurals.sidebar_sync_copy_completion_skipped_parse, 1, UiCopy.formatCount(1)),
            SyncCopy.completionMessage(
                skippedParse,
                forceFullSync = false,
                hasSyncedBefore = true,
                strings = strings
            )
        )
    }

    @Test
    fun pendingUncoveredPartialIncrementalKeepsBreakdownAndSuffixes() {
        val progress = SyncProgress(
            stage = SyncStage.COMPLETED,
            totalCount = 5,
            papersChanged = 2,
            notesChanged = 1,
            pendingUncoveredCount = 2,
            isFullSync = false
        )

        val result = SyncCopy.completionMessage(
            progress,
            forceFullSync = false,
            hasSyncedBefore = true,
            strings = strings
        )

        assertEquals(
            strings.plural(
                R.plurals.sidebar_sync_copy_completion_incremental,
                3,
                UiCopy.formatCount(3),
                SyncCopy.changeBreakdown(progress, strings).orEmpty()
            ),
            result
        )
        assertNotEquals(strings[R.string.sidebar_sync_copy_up_to_date], result)
    }
}
