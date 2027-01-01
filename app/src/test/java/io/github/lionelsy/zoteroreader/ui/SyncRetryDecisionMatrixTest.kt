package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Truth table of the retry-mode decision and the full-refetch-pending predicate behind the
 * persistent sync retry entry points, driven on the pure companion helpers.
 */
class SyncRetryDecisionMatrixTest {

    @Test
    fun nextSyncRetryModeFollowsEvidencePrecedence() {
        assertTrue(
            "the persisted full-refetch record outranks every other signal",
            MainViewModel.nextSyncRetryMode(
                lastRequestedFullSync = false,
                failedProgressIsFullSync = true,
                persistedFailureIsFullRefetch = true
            )
        )
        assertTrue(
            MainViewModel.nextSyncRetryMode(
                lastRequestedFullSync = false,
                failedProgressIsFullSync = false,
                persistedFailureIsFullRefetch = true
            )
        )
        assertFalse(
            "no evidence at all keeps the retry incremental",
            MainViewModel.nextSyncRetryMode(
                lastRequestedFullSync = null,
                failedProgressIsFullSync = false,
                persistedFailureIsFullRefetch = false
            )
        )
        assertFalse(
            "an explicit incremental request outranks the failed progress report",
            MainViewModel.nextSyncRetryMode(
                lastRequestedFullSync = false,
                failedProgressIsFullSync = true,
                persistedFailureIsFullRefetch = false
            )
        )
        assertTrue(
            MainViewModel.nextSyncRetryMode(
                lastRequestedFullSync = true,
                failedProgressIsFullSync = false,
                persistedFailureIsFullRefetch = false
            )
        )
        assertTrue(
            MainViewModel.nextSyncRetryMode(
                lastRequestedFullSync = null,
                failedProgressIsFullSync = true,
                persistedFailureIsFullRefetch = false
            )
        )

        for (lastRequestedFullSync in listOf<Boolean?>(null, true, false)) {
            for (failedProgressIsFullSync in listOf(false, true)) {
                for (persistedFailureIsFullRefetch in listOf(false, true)) {
                    val expected = persistedFailureIsFullRefetch || when (lastRequestedFullSync) {
                        true -> true
                        false -> false
                        null -> failedProgressIsFullSync
                    }
                    val actual = MainViewModel.nextSyncRetryMode(
                        lastRequestedFullSync = lastRequestedFullSync,
                        failedProgressIsFullSync = failedProgressIsFullSync,
                        persistedFailureIsFullRefetch = persistedFailureIsFullRefetch
                    )
                    val case = "last=$lastRequestedFullSync " +
                        "failedProgress=$failedProgressIsFullSync " +
                        "persisted=$persistedFailureIsFullRefetch"
                    if (expected) {
                        assertTrue(case, actual)
                    } else {
                        assertFalse(case, actual)
                    }
                }
            }
        }
    }

    @Test
    fun isFullRefetchPendingNeedsANonBlankErrorAndTheRecord() {
        assertFalse(
            "without an error there is nothing to remind the user of",
            MainViewModel.isFullRefetchPending(null, persistedFailureIsFullRefetch = true)
        )
        assertFalse(
            "without the persisted record a routine error is not pending",
            MainViewModel.isFullRefetchPending("sync failed", persistedFailureIsFullRefetch = false)
        )
        assertTrue(
            MainViewModel.isFullRefetchPending("sync failed", persistedFailureIsFullRefetch = true)
        )
        assertTrue(
            MainViewModel.isFullRefetchPending(
                "full refetch did not finish",
                persistedFailureIsFullRefetch = true
            )
        )
    }

    @Test
    fun isFullRefetchPendingBlankOrWhitespaceErrorIsNotPending() {
        assertFalse(MainViewModel.isFullRefetchPending("", persistedFailureIsFullRefetch = true))
        assertFalse(MainViewModel.isFullRefetchPending("   ", persistedFailureIsFullRefetch = true))
        assertFalse(MainViewModel.isFullRefetchPending("\t\n", persistedFailureIsFullRefetch = true))
        assertFalse(MainViewModel.isFullRefetchPending("", persistedFailureIsFullRefetch = false))
        assertFalse(MainViewModel.isFullRefetchPending("   ", persistedFailureIsFullRefetch = false))
    }
}
