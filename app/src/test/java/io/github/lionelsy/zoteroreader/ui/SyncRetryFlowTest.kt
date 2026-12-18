package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.SyncStage
import io.github.lionelsy.zoteroreader.ui.list.resolveListSyncBanner
import io.github.lionelsy.zoteroreader.ui.sidebar.SyncCopy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the "retry the operation that failed" policy and the no-false-success presentation of a
 * cancelled run.
 *
 * The decision itself is [MainViewModel.nextSyncRetryMode], reached through the pure Kotlin
 * [resolveSyncRetryMode] seam that `retryFailedSync()` calls (the ViewModel itself needs an
 * Android Application, Room and the whole dependency graph). The persisted record next to the
 * error is read on every emission by [fullRefetchPendingFlow], the failure snackbar reads it
 * exactly when the failure arrives via [SyncFailureFeedback], and the "discard re-fetch" entry
 * point's refusals/ordering run through [abandonFullRefetchIfAllowed]. Their Compose/WebView
 * wiring is driven on a device by `ListAccessibilityUiTest` and the list strip's host.
 */
class SyncRetryFlowTest {

    /**
     * Feeds [resolveSyncRetryMode], the same production entry `retryFailedSync()` uses.
     * [persistedFailureIsFullRefetch] is what the repository left in the preferences: true only
     * while the persisted error is the error of a "re-fetch everything" that did not complete.
     */
    private fun retryModeFor(
        lastRequestedFullSync: Boolean?,
        progress: SyncProgress,
        persistedFailureIsFullRefetch: Boolean = false
    ): Boolean = resolveSyncRetryMode(
        lastRequestedFullSync = lastRequestedFullSync,
        progress = progress,
        persistedFailureIsFullRefetch = persistedFailureIsFullRefetch
    )

    @Test
    fun retryAfterFailedFullPullRunsAnotherFullPull() {
        val failedFullRun = SyncProgress(
            isRunning = false,
            stage = SyncStage.ERROR,
            message = "重新拉取尚未完成，已完成 50/120，重试会从头开始：请稍后重试",
            errorMessage = "重新拉取尚未完成，已完成 50/120，重试会从头开始：请稍后重试",
            isFullSync = true,
            currentCount = 50,
            totalCount = 120
        )

        assertTrue(failedProgressIsFullSync(failedFullRun))
        assertTrue(
            "A failed full pull must be replayed as a full pull",
            retryModeFor(lastRequestedFullSync = true, progress = failedFullRun)
        )
        // The recorded request is authoritative even if the reported progress disagrees.
        assertTrue(
            retryModeFor(
                lastRequestedFullSync = true,
                progress = failedFullRun.copy(isFullSync = false)
            )
        )
        // A ViewModel that observed no attempt (it was recreated) still reads the app-scoped
        // progress of the failed run, and that report is enough. After a process death even that
        // is gone; see retryAfterProcessDeathReplaysTheInterruptedFullPull.
        assertTrue(retryModeFor(lastRequestedFullSync = null, progress = failedFullRun))
        // The repository records the same failure next to the error it persists.
        assertTrue(
            retryModeFor(
                lastRequestedFullSync = null,
                progress = failedFullRun,
                persistedFailureIsFullRefetch = true
            )
        )
    }

    @Test
    fun retryAfterProcessDeathReplaysTheInterruptedFullPull() {
        // A new process starts from the repository's default progress
        // (`MutableStateFlow(SyncProgress())` in ZoteroSyncRepository) and a ViewModel that has
        // requested nothing yet: neither in-memory input holds any evidence.
        val afterRestart = SyncProgress()
        val noAttemptWasObserved: Boolean? = null
        assertFalse(failedProgressIsFullSync(afterRestart))

        // The error strip is on screen because the error outlived the process. What says which
        // run left it is the record the repository wrote next to that error.
        assertTrue(
            "Retry on the error of an interrupted full pull must replay the full pull",
            retryModeFor(
                lastRequestedFullSync = noAttemptWasObserved,
                progress = afterRestart,
                persistedFailureIsFullRefetch = true
            )
        )
        // A record that does not say "full pull" is no evidence of one.
        assertFalse(
            retryModeFor(
                lastRequestedFullSync = noAttemptWasObserved,
                progress = afterRestart,
                persistedFailureIsFullRefetch = false
            )
        )
    }

    @Test
    fun retryFollowsTheErrorOnScreenOverARequestThatNeverReported() {
        // A full pull failed and left its error and record. The user then started a routine sync,
        // which was cancelled (the foreground-service timeout, or a clear-all racing it): it
        // reported no error, so the strip still shows the full pull's error and its "Retry"
        // replays that, not the routine sync that never came to anything.
        val cancelledIncremental = SyncProgress(
            isRunning = false,
            stage = SyncStage.FETCHING_ITEMS,
            totalCount = 120
        )
        assertFalse(failedProgressIsFullSync(cancelledIncremental))
        assertTrue(
            retryModeFor(
                lastRequestedFullSync = false,
                progress = cancelledIncremental,
                persistedFailureIsFullRefetch = true
            )
        )
        // Without such a record the latest request decides, as it always did.
        assertFalse(
            retryModeFor(
                lastRequestedFullSync = false,
                progress = cancelledIncremental,
                persistedFailureIsFullRefetch = false
            )
        )
    }

    @Test
    fun retryAfterFailedIncrementalPullStaysIncremental() {
        val failedIncrementalRun = SyncProgress(
            isRunning = false,
            stage = SyncStage.ERROR,
            message = "同步失败：请稍后重试",
            errorMessage = "同步失败：请稍后重试",
            isFullSync = false
        )

        assertFalse(failedProgressIsFullSync(failedIncrementalRun))
        assertFalse(
            "A failed routine pull must stay incremental",
            retryModeFor(lastRequestedFullSync = false, progress = failedIncrementalRun)
        )
        assertFalse(retryModeFor(lastRequestedFullSync = null, progress = failedIncrementalRun))
        // … after a restart too: the repository records no full pull for it.
        assertFalse(
            retryModeFor(
                lastRequestedFullSync = null,
                progress = SyncProgress(),
                persistedFailureIsFullRefetch = false
            )
        )

        // A failed *first* sync is requested incrementally but reports isFullSync=true because the
        // watermark is still 0. Retrying it incrementally is still a full pull server-side, so the
        // retry must not silently promote itself into a forced re-fetch.
        val failedFirstSync = failedIncrementalRun.copy(isFullSync = true)
        assertTrue(failedProgressIsFullSync(failedFirstSync))
        assertFalse(retryModeFor(lastRequestedFullSync = false, progress = failedFirstSync))
    }

    @Test
    fun retryIsNeverBroaderThanTheFailedRequestWhenNoAttemptWasObserved() {
        val failedIncremental = SyncProgress(
            isRunning = false,
            stage = SyncStage.ERROR,
            errorMessage = "同步失败：请稍后重试",
            isFullSync = false
        )
        assertFalse(retryModeFor(lastRequestedFullSync = null, progress = failedIncremental))
        // No evidence at all: never guess "full".
        assertFalse(retryModeFor(lastRequestedFullSync = null, progress = SyncProgress(stage = SyncStage.ERROR)))
        assertFalse(retryModeFor(lastRequestedFullSync = null, progress = SyncProgress()))
        assertFalse(
            retryModeFor(
                lastRequestedFullSync = null,
                progress = SyncProgress(),
                persistedFailureIsFullRefetch = false
            )
        )

        val failedFull = failedIncremental.copy(isFullSync = true)
        assertTrue(retryModeFor(lastRequestedFullSync = null, progress = failedFull))
        // The record of an interrupted full pull is evidence about the error on screen, not a
        // guess: it is the one case in which an unobserved attempt retries in full.
        assertTrue(
            retryModeFor(
                lastRequestedFullSync = null,
                progress = SyncProgress(),
                persistedFailureIsFullRefetch = true
            )
        )
    }

    @Test
    fun successfulOrRunningRunIsNotRetryEvidence() {
        val completedFull = SyncProgress(
            isRunning = false,
            stage = SyncStage.COMPLETED,
            message = "已重新拉取整个文库（120 条）",
            isFullSync = true,
            totalCount = 120
        )
        assertFalse(
            "A successful full sync clears lastError and must not become retry evidence",
            failedProgressIsFullSync(completedFull)
        )
        assertFalse(retryModeFor(lastRequestedFullSync = null, progress = completedFull))
        // The repository clears the record with the error, so a later Retry is not promoted by it.
        assertFalse(
            retryModeFor(
                lastRequestedFullSync = null,
                progress = completedFull,
                persistedFailureIsFullRefetch = false
            )
        )

        val runningFull = completedFull.copy(stage = SyncStage.FETCHING_ITEMS, isRunning = true)
        assertFalse("A running run is not a failed run", failedProgressIsFullSync(runningFull))
    }

    @Test
    fun cancelledRunLeavesNoFailureEvidenceAndNoCompletionBanner() {
        val cancelled = SyncProgress(
            isRunning = false,
            stage = SyncStage.FETCHING_ITEMS,
            message = "正在同步 120 处变更",
            currentCount = 50,
            totalCount = 120,
            lastSyncedAt = 5_000L,
            isFullSync = true
        )

        // User-initiated cancel is not an error: no retry entry is manufactured from it.
        assertFalse(failedProgressIsFullSync(cancelled))
        assertFalse(
            "Without a recorded attempt a cancel must not broaden a retry",
            retryModeFor(lastRequestedFullSync = null, progress = cancelled)
        )
        // A recorded in-memory request is still replayed verbatim if a retry is requested later.
        assertTrue(retryModeFor(lastRequestedFullSync = true, progress = cancelled))

        // The list-pane strip must stay empty: no completion line, no progress bar, no "已是最新".
        val banner = resolveListSyncBanner(
            cancelled,
            hasSyncedBefore = true,
            strings = ResourceFileAppStrings()
        )
        assertFalse(banner.isRunning)
        assertEquals("", banner.text)
        assertNull(banner.fraction)
        assertNull(SyncCopy.progressFraction(cancelled))
        assertTrue(cancelled.stage != SyncStage.COMPLETED)
    }

    // -------------------------------------------------------------------------
    // A "re-fetch everything" that did not complete stays pending until a retry completes it or
    // the user drops it. A routine sync neither finishes it nor clears the reminder.
    // -------------------------------------------------------------------------

    @Test
    fun aPendingFullRefetchNeedsBothTheErrorAndItsRecord() {
        val pullFailed = "重新拉取尚未完成，重试会从头开始：请稍后重试"
        val pullUnfinished = "重新拉取尚未完成，重试会从头开始"
        assertTrue(
            MainViewModel.isFullRefetchPending(pullFailed, persistedFailureIsFullRefetch = true)
        )
        assertTrue(
            "After a routine sync succeeded the sentence is the one without a reason",
            MainViewModel.isFullRefetchPending(pullUnfinished, persistedFailureIsFullRefetch = true)
        )
        // A routine failure: a routine sync clears it, so there is nothing to drop.
        assertFalse(
            MainViewModel.isFullRefetchPending("同步失败：请稍后重试", persistedFailureIsFullRefetch = false)
        )
        // The record never stands alone. Without an error on record nothing is shown, so nothing
        // is pending whatever an old record says.
        assertFalse(MainViewModel.isFullRefetchPending(null, persistedFailureIsFullRefetch = true))
        assertFalse(MainViewModel.isFullRefetchPending("", persistedFailureIsFullRefetch = true))
        assertFalse(MainViewModel.isFullRefetchPending("   ", persistedFailureIsFullRefetch = true))
    }

    @Test
    fun fullRefetchPendingReadsErrorAndRecordOnEveryEmission() = runTest {
        val state = MutableStateFlow<SyncStateEntity?>(
            SyncStateEntity(lastError = "重新拉取尚未完成，重试会从头开始：请稍后重试")
        )
        val running = MutableStateFlow(false)
        var record = false
        var reads = 0
        val pending = fullRefetchPendingFlow(
            syncStateUpdates = state,
            syncRunning = running,
            persistedFailureIsFullRefetch = {
                reads++
                record
            }
        )
        val values = mutableListOf<Boolean>()
        backgroundScope.launch { pending.collect { values += it } }
        runCurrent()
        assertTrue("the combined flow emitted its initial value", values.isNotEmpty())
        assertEquals(false, values.last())
        val afterInitial = reads
        assertTrue("the record is read for the initial emission", afterInitial >= 1)

        // A new sync-state row (the repository writes the row first) re-reads the record.
        record = true
        state.value = SyncStateEntity(
            lastError = "重新拉取尚未完成，重试会从头开始：请稍后重试",
            lastSyncTimestamp = 1L
        )
        runCurrent()
        assertEquals(true, values.last())
        assertTrue("a sync-state change must re-read the record", reads > afterInitial)

        // A running-flag change re-reads the record too.
        val beforeRunning = reads
        running.value = true
        runCurrent()
        assertEquals(true, values.last())
        assertTrue("a running-state change must re-read the record", reads > beforeRunning)

        // Dropping the error row clears the pending state even with the record still set.
        state.value = SyncStateEntity(lastError = null, lastSyncTimestamp = 2L)
        runCurrent()
        assertEquals(false, values.last())

        // A blank error never counts as pending.
        record = true
        state.value = SyncStateEntity(lastError = "   ", lastSyncTimestamp = 3L)
        runCurrent()
        assertEquals(false, values.last())
    }

    @Test
    fun syncFailureFeedbackReadsRecordOnlyWhenFailureArrivesAndCapturesRetryMode() {
        var reads = 0
        var record = false
        val feedback = SyncFailureFeedback(
            forceFullSync = false,
            readPersistedFailureIsFullRefetch = {
                reads++
                record
            },
            fallbackMessage = { "fallback message" },
            retryLabel = { "Retry" }
        )
        assertEquals("constructing the feedback must not read the record", 0, reads)

        val retried = mutableListOf<Boolean>()
        val snackbar = feedback.onFailure(IllegalStateException("network down")) {
            retried += it
        }
        assertEquals("the failure reads the record exactly once", 1, reads)
        assertEquals("network down", snackbar.message)
        assertEquals("Retry", snackbar.actionLabel)

        // The action replays the mode captured when the failure arrived, not a later record.
        record = true
        snackbar.action()
        assertEquals(listOf(false), retried)
        assertEquals("tapping the action must not read the record", 1, reads)

        // Full-pull runs replay full even with a blank message falling back to the generic line.
        val forced = SyncFailureFeedback(
            forceFullSync = true,
            readPersistedFailureIsFullRefetch = { error("a forced run needs no record") },
            fallbackMessage = { "fallback message" },
            retryLabel = { "Retry" }
        )
        val forcedRetried = mutableListOf<Boolean>()
        val forcedSnackbar = forced.onFailure(RuntimeException("   ")) { forcedRetried += it }
        assertEquals("fallback message", forcedSnackbar.message)
        assertEquals("Retry", forcedSnackbar.actionLabel)
        forcedSnackbar.action()
        assertEquals(listOf(true), forcedRetried)
    }

    @Test
    fun handleSyncRunResultSkipsStaleAndCancellationAndEmitsFailureAfterOnFailure() {
        val events = mutableListOf<String>()
        var reads = 0
        var record = true
        val feedback = SyncFailureFeedback(
            forceFullSync = false,
            readPersistedFailureIsFullRefetch = {
                reads++
                events += "read"
                record
            },
            fallbackMessage = { "fallback" },
            retryLabel = { "Retry" }
        )
        var stale = false
        var successes = 0
        val emitted = mutableListOf<SyncFailureSnackbarUi>()
        val retried = mutableListOf<Boolean>()

        handleSyncRunResult(
            result = Result.success(Unit),
            isStaleEpoch = { stale },
            onSuccess = { successes++ },
            failureFeedback = feedback,
            emitFailure = {
                events += "emit"
                emitted += it
            },
            retry = { retried += it }
        )
        assertEquals(1, successes)
        assertTrue(emitted.isEmpty())
        assertEquals(0, reads)

        stale = true
        handleSyncRunResult(
            result = Result.success(Unit),
            isStaleEpoch = { stale },
            onSuccess = { successes++ },
            failureFeedback = feedback,
            emitFailure = {
                events += "emit"
                emitted += it
            },
            retry = { retried += it }
        )
        handleSyncRunResult(
            result = Result.failure(IllegalStateException("stale failure")),
            isStaleEpoch = { stale },
            onSuccess = { successes++ },
            failureFeedback = feedback,
            emitFailure = {
                events += "emit"
                emitted += it
            },
            retry = { retried += it }
        )
        assertEquals("stale runs are dropped", 1, successes)
        assertTrue(emitted.isEmpty())
        assertEquals("a stale failure does not read the record", 0, reads)

        stale = false
        handleSyncRunResult(
            result = Result.failure(CancellationException("cancelled")),
            isStaleEpoch = { stale },
            onSuccess = { successes++ },
            failureFeedback = feedback,
            emitFailure = {
                events += "emit"
                emitted += it
            },
            retry = { retried += it }
        )
        assertTrue(emitted.isEmpty())
        assertEquals("a cancellation is not a failure", 0, reads)

        handleSyncRunResult(
            result = Result.failure(IllegalStateException("network down")),
            isStaleEpoch = { stale },
            onSuccess = { successes++ },
            failureFeedback = feedback,
            emitFailure = {
                events += "emit"
                emitted += it
            },
            retry = { retried += it }
        )
        assertEquals("the fresh failure reads the record once", 1, reads)
        assertEquals(
            "the feedback is built (record read) before the snackbar is emitted",
            listOf("read", "emit"),
            events
        )
        assertEquals(1, emitted.size)
        assertEquals("network down", emitted.single().message)
        assertEquals("Retry", emitted.single().actionLabel)

        record = false
        emitted.single().action()
        assertEquals("the emitted action replays the mode captured at failure time", listOf(true), retried)
    }

    @Test
    fun abandonFullRefetchOrchestrationRefusesBeforeLaunchAndConfirmsOnlyDroppedFreshPull() = runTest {
        val events = mutableListOf<String>()
        var busy = false
        var running = false
        var epochValue = 7L
        var dropped = true
        var stale = false
        var writerName: String? = null
        var writerBlock: (suspend () -> Unit)? = null
        val snackbars = mutableListOf<String>()

        fun run() {
            abandonFullRefetchIfAllowed(
                rejectWhileBusy = {
                    events += "reject"
                    busy
                },
                isSyncRunning = {
                    events += "running"
                    running
                },
                currentEpoch = {
                    events += "epoch"
                    epochValue
                },
                launchWriter = { name, block ->
                    events += "launch"
                    writerName = name
                    writerBlock = block
                },
                abandonPendingFullRefetch = {
                    events += "abandon"
                    dropped
                },
                isStaleEpoch = { startedEpoch ->
                    events += "stale:$startedEpoch"
                    stale
                },
                strings = ResourceFileAppStrings(),
                emitSnackbar = { message ->
                    events += "snackbar"
                    snackbars += message
                }
            )
        }

        // Busy (clear-all/config-backup): refuse before checking the sync state or a writer.
        busy = true
        run()
        assertEquals(listOf("reject"), events)
        assertNull(writerBlock)

        // A running sync also refuses before any epoch read or writer launch.
        events.clear()
        busy = false
        running = true
        run()
        assertEquals(listOf("reject", "running"), events)
        assertNull(writerBlock)

        // Allowed: epoch is captured, then the named clearable writer is launched.
        events.clear()
        running = false
        dropped = true
        stale = false
        run()
        assertEquals(listOf("reject", "running", "epoch", "launch"), events)
        assertEquals("full-refetch-abandon", writerName)
        val allowedWriter = requireNotNull(writerBlock)

        // The repository reports dropped and the epoch is fresh: confirm with the Settings action.
        allowedWriter()
        assertEquals(
            listOf("reject", "running", "epoch", "launch", "abandon", "stale:7", "snackbar"),
            events
        )
        val chinese = ResourceFileAppStrings()
        assertEquals(
            chinese.format(
                R.string.viewmodel_sync_full_refetch_abandoned,
                chinese[R.string.settings_sync_full_again]
            ),
            snackbars.single()
        )
        val english = EnglishTestStrings()
        assertTrue(
            "the confirmation names the Settings full-pull action",
            abandonFullRefetchConfirmation(english)
                .contains(english[R.string.settings_sync_full_again])
        )

        // Nothing dropped: no stale check and no confirmation.
        events.clear()
        snackbars.clear()
        dropped = false
        stale = false
        run()
        events.clear()
        writerBlock!!.invoke()
        assertEquals(listOf("abandon"), events)
        assertTrue(snackbars.isEmpty())

        // Stale epoch: the repository dropped a pull of a library that was already wiped; no
        // confirmation.
        events.clear()
        dropped = true
        stale = true
        run()
        events.clear()
        writerBlock!!.invoke()
        assertEquals(listOf("abandon", "stale:7"), events)
        assertTrue(snackbars.isEmpty())
    }

    @Test
    fun abandonActionOnlyOfferedWhileFullRefetchPending() {
        var abandoned = 0
        val onAbandon: () -> Unit = { abandoned++ }

        assertNull(syncAbandonAction(fullRefetchPending = false, onAbandon = onAbandon))

        val offered = syncAbandonAction(fullRefetchPending = true, onAbandon = onAbandon)
        assertSame(onAbandon, offered)
        offered!!.invoke()
        assertEquals(1, abandoned)
    }
}
