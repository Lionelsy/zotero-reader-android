package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.SyncStage
import io.github.lionelsy.zoteroreader.ui.list.resolveListSyncBanner
import io.github.lionelsy.zoteroreader.ui.sidebar.SyncCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Locks the "retry the operation that failed" policy and the no-false-success presentation of a
 * cancelled run.
 *
 * The decision itself is [MainViewModel.nextSyncRetryMode], kept pure on purpose so it can run on
 * the JVM. Constructing a real [MainViewModel] needs an Android Application, Room and the whole
 * dependency graph (the instrumented tests are not run by the unit test task), so its inputs are
 * mirrored here:
 *  - the failed-run evidence `progress.errorMessage != null && progress.isFullSync`, and
 *  - the record the sync repository keeps next to the error it persists
 *    (`AppPreferences.lastSyncFailureWasFullRefetch`), the only evidence that survives the
 *    process.
 * The failure snackbar replays what its own run's sentence says, read when the failure is
 * delivered instead of when the snackbar is tapped. That the two persistent entry points hand
 * these exact inputs to the decision is read out of the ViewModel source at the end of this class,
 * together with the wiring of the "discard" action for a "re-fetch everything" that did not
 * complete: such a pull is not finished by a routine sync, so the reminder of it needs a way out.
 */
class SyncRetryFlowTest {

    /** Mirrors the argument computed in `retryFailedSync()`. */
    private fun failedProgressIsFullSync(progress: SyncProgress): Boolean =
        progress.errorMessage != null && progress.isFullSync

    /**
     * Mirrors `retryFailedSync()` feeding [MainViewModel.nextSyncRetryMode].
     * [persistedFailureIsFullRefetch] is what the repository left in the preferences: true only
     * while the persisted error is the error of a "re-fetch everything" that did not complete.
     */
    private fun retryModeFor(
        lastRequestedFullSync: Boolean?,
        progress: SyncProgress,
        persistedFailureIsFullRefetch: Boolean = false
    ): Boolean = MainViewModel.nextSyncRetryMode(
        lastRequestedFullSync = lastRequestedFullSync,
        failedProgressIsFullSync = failedProgressIsFullSync(progress),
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
    // The call sites, read out of the ViewModel source (it cannot be built on the JVM)
    // -------------------------------------------------------------------------

    private fun viewModelSource(): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = source.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return source.substring(start, end)
    }

    @Test
    fun retryFailedSync_handsTheRepositoryRecordToTheDecision() {
        val retry = blockBetween(
            viewModelSource(),
            "    fun retryFailedSync() {",
            "    fun saveOneDriveConfig("
        )
        assertTrue(retry.contains("forceFullSync = nextSyncRetryMode("))
        assertTrue(
            "the in-memory evidence mirrored by failedProgressIsFullSync() must be the real argument",
            retry.contains("failedProgressIsFullSync = progress.errorMessage != null && progress.isFullSync")
        )
        assertTrue(
            "the record the repository keeps next to the persisted error must reach the decision",
            retry.contains("persistedFailureIsFullRefetch = deps.prefs.lastSyncFailureWasFullRefetch")
        )
        // Retry is not allowed to bypass the decision, whatever mode it guesses.
        assertFalse(retry.contains("forceFullSync = true"))
    }

    @Test
    fun clearingTheLibraryForAnAccountSwitch_takesTheRecordWithTheSyncState() {
        // The repository resets the record itself when a foreign Key is saved (see
        // ZoteroSyncRepositoryTest); the backup import clears the library from the ViewModel.
        val drop = blockBetween(
            viewModelSource(),
            "    private suspend fun dropPreviousAccountLocalData() {",
            "    /**\n     * Drops every pointer into the current library"
        )
        val wipe = drop.indexOf("libraryDao.clearAllLibraryData()")
        val record = drop.indexOf("deps.prefs.lastSyncFailureWasFullRefetch = false")
        val syncLock = drop.indexOf("deps.zoteroSync.withSyncLock {")
        assertTrue(wipe >= 0)
        assertTrue(
            "the wipe must run under the sync repository's mutex so a running sync finishes first",
            syncLock in 0 until wipe
        )
        assertTrue(
            "the sync state is deleted with the library; its retry record must go too, and only " +
                "once the rows are gone",
            record > wipe
        )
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
    fun fullRefetchPending_readsTheErrorAndTheRecordTogether_wheneverEitherChanges() {
        // The error is a Room row and the record a preference, written one after the other
        // (row first). Reading the record on either change is what keeps the two halves together.
        val flow = blockBetween(
            viewModelSource(),
            "    val fullRefetchPending: StateFlow<Boolean> = combine(syncStateUpdates, syncRunning)",
            "    // One SQL snapshot instead of five independent COUNT flows"
        )
        assertTrue(flow.contains("isFullRefetchPending("))
        assertTrue(flow.contains("persistedError = state?.lastError"))
        assertTrue(
            flow.contains("persistedFailureIsFullRefetch = deps.prefs.lastSyncFailureWasFullRefetch")
        )
    }

    @Test
    fun failureSnackbar_replaysWhatItsOwnSentenceSays_readWhenTheFailureArrives() {
        val start = viewModelSource()
        val sync = blockBetween(
            start,
            "    fun syncLibrary(forceFullSync: Boolean = false) {",
            "    /**\n     * Retry the sync operation that failed"
        )
        // A run has one mode of its own. The only other thing its sentence may promise is the
        // replay of a full pull an earlier run left pending, and the record says so.
        assertTrue(
            sync.contains(
                "val replayAsFullRefetch = forceFullSync || deps.prefs.lastSyncFailureWasFullRefetch"
            )
        )
        assertTrue(sync.contains("action = { syncLibrary(forceFullSync = replayAsFullRefetch) }"))
        // The lambda captures the value; the preference itself is not read at tap time.
        val action = sync.indexOf("action = { syncLibrary(forceFullSync = replayAsFullRefetch) }")
        assertFalse(sync.indexOf("deps.prefs.lastSyncFailureWasFullRefetch", action) >= 0)
        // A snackbar has to be on screen for the tap to exist: the action is only built after
        // the run reported its failure.
        val read = sync.indexOf("val replayAsFullRefetch = ")
        assertTrue(read > sync.indexOf("}.onFailure { error ->"))
    }

    @Test
    fun abandonFullRefetch_isRefusedWhileClearingOrSyncing_andConfirmsOnlyWhatWasDropped() {
        val abandon = blockBetween(
            viewModelSource(),
            "    fun abandonFullRefetch() {",
            "    fun saveOneDriveConfig("
        )
        val refuseClearing = abandon.indexOf("if (rejectWhileBusy()) return")
        val refuseRunning = abandon.indexOf("if (syncProgress.value.isRunning) return")
        val launch = abandon.indexOf("launchClearableWriter(name = \"full-refetch-abandon\") {")
        assertTrue(refuseClearing >= 0)
        assertTrue(refuseRunning > refuseClearing)
        // Both refusals come before any writer is started, and the writer is one clear-all stops
        // and waits for before wiping.
        assertTrue(launch > refuseRunning)
        // The repository decides whether anything was dropped; the snackbar follows its answer.
        val dropped = abandon.indexOf("val dropped = deps.zoteroSync.abandonPendingFullRefetch()")
        val gate = abandon.indexOf("if (!dropped || isStaleClearEpoch(startedEpoch)) return@launchClearableWriter")
        val snackbar = abandon.indexOf("R.string.viewmodel_sync_full_refetch_abandoned")
        assertTrue(dropped >= 0)
        assertTrue(gate > dropped)
        assertTrue("nothing dropped, nothing confirmed", snackbar > gate)
        // The confirmation names the way back, by the Settings action that starts a full pull.
        assertTrue(abandon.contains("deps.strings[R.string.settings_sync_full_again]"))
    }

    @Test
    fun theListPaneOffersDroppingThePull_onlyWhileOneIsPending() {
        fun source(relativePath: String): String {
            val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
            assertTrue("missing source file: ${file.absolutePath}", file.exists())
            return file.readText().replace("\r\n", "\n")
        }

        val screen = source("ui/MainScreen.kt")
        assertTrue(
            screen.contains(
                "onAbandonSync = if (fullRefetchPending) viewModel::abandonFullRefetch else null"
            )
        )
        val pane = source("ui/list/ItemListPane.kt")
        val strip = blockBetween(
            pane,
            "private fun SyncErrorStrip(",
            "/** Text action of a strip under the list's top bar"
        )
        assertTrue(
            "Every other error keeps the single-row layout",
            strip.contains("onAbandon: (() -> Unit)? = null") && strip.contains("if (onAbandon == null) {")
        )
        assertTrue(strip.contains("R.string.sidebar_list_action_abandon_refetch"))
        // Both actions are offered, and "Retry" stays last as the primary one. It is named
        // twice in the strip (once per layout); the one meant here follows the discard label.
        val discard = strip.indexOf("R.string.sidebar_list_action_abandon_refetch")
        val retry = strip.indexOf("R.string.sidebar_list_action_retry", discard)
        assertTrue(discard >= 0 && retry > discard)
        // Two labels can outgrow a narrow list pane at a large font scale; they wrap, they are
        // never squeezed.
        assertTrue(strip.contains("FlowRow("))
        assertFalse(strip.contains("SyncErrorStrip(message = persistedError, onRetry = onRetrySync)"))
        assertTrue(
            pane.contains("SyncErrorStrip(message = persistedError, onRetry = onRetrySync, onAbandon = onAbandonSync)")
        )
    }
}
