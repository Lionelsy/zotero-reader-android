package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Pure Kotlin seams behind the ViewModel's sync-retry and full-refetch orchestration.
 *
 * Each function mirrors the exact behavior of the production call site that delegates to it, so
 * the precedence, timing and ordering can be driven on the JVM without constructing a
 * [MainViewModel] (which needs an Android Application, Room and the full dependency graph).
 */

/** The in-memory failed-run evidence used by [resolveSyncRetryMode]. */
internal fun failedProgressIsFullSync(progress: SyncProgress): Boolean =
    progress.errorMessage != null && progress.isFullSync

/**
 * Feeds the app-scoped [SyncProgress] evidence and the repository's persisted record to
 * [MainViewModel.nextSyncRetryMode]. A retry never bypasses this decision.
 */
internal fun resolveSyncRetryMode(
    lastRequestedFullSync: Boolean?,
    progress: SyncProgress,
    persistedFailureIsFullRefetch: Boolean
): Boolean = MainViewModel.nextSyncRetryMode(
    lastRequestedFullSync = lastRequestedFullSync,
    failedProgressIsFullSync = failedProgressIsFullSync(progress),
    persistedFailureIsFullRefetch = persistedFailureIsFullRefetch
)

/**
 * Combines the Room sync-state row and the running flag, re-reading the persisted failure record
 * on every emission so the error and its kind stay together while the repository writes them in
 * sequence.
 */
internal fun fullRefetchPendingFlow(
    syncStateUpdates: Flow<SyncStateEntity?>,
    syncRunning: Flow<Boolean>,
    persistedFailureIsFullRefetch: () -> Boolean
): Flow<Boolean> = combine(syncStateUpdates, syncRunning) { state, _ ->
    MainViewModel.isFullRefetchPending(
        persistedError = state?.lastError,
        persistedFailureIsFullRefetch = persistedFailureIsFullRefetch()
    )
}

/** The snackbar shown when a sync run fails, with its captured retry mode. */
internal data class SyncFailureSnackbarUi(
    val message: String,
    val actionLabel: String,
    val action: () -> Unit
)

/**
 * Builds the failure snackbar for one sync run. The persisted failure record is read only when
 * the failure arrives (inside [onFailure]) and its value is captured by the retry action, so a
 * newer run cannot change what an already visible snackbar replays.
 */
internal class SyncFailureFeedback(
    private val forceFullSync: Boolean,
    private val readPersistedFailureIsFullRefetch: () -> Boolean,
    private val fallbackMessage: () -> String,
    private val retryLabel: () -> String
) {
    fun onFailure(error: Throwable, retry: (Boolean) -> Unit): SyncFailureSnackbarUi {
        val replayAsFullRefetch = forceFullSync || readPersistedFailureIsFullRefetch()
        return SyncFailureSnackbarUi(
            message = error.message?.takeIf { it.isNotBlank() } ?: fallbackMessage(),
            actionLabel = retryLabel(),
            action = { retry(replayAsFullRefetch) }
        )
    }
}

/**
 * Handles the awaited outcome of one sync run. A stale epoch drops both success and failure
 * reporting; a cancellation is not a failure; a fresh failure builds its feedback (reading the
 * persisted record) only now and emits the snackbar.
 */
internal fun handleSyncRunResult(
    result: Result<Unit>,
    isStaleEpoch: () -> Boolean,
    onSuccess: () -> Unit,
    failureFeedback: SyncFailureFeedback,
    emitFailure: (SyncFailureSnackbarUi) -> Unit,
    retry: (Boolean) -> Unit
) {
    result.fold(
        onSuccess = {
            if (!isStaleEpoch()) onSuccess()
        },
        onFailure = { error ->
            if (error !is CancellationException && !isStaleEpoch()) {
                emitFailure(failureFeedback.onFailure(error, retry))
            }
        }
    )
}

/** Confirmation text after a pending full re-fetch was abandoned. */
internal fun abandonFullRefetchConfirmation(strings: AppStrings): String =
    strings.format(
        R.string.viewmodel_sync_full_refetch_abandoned,
        strings[R.string.settings_sync_full_again]
    )

/**
 * Refuses while clear-all/config-backup or a sync is busy, otherwise starts the clearable writer
 * `full-refetch-abandon`, asks the repository to drop the pending pull, and confirms only when
 * something was dropped and the clear epoch did not change.
 */
internal fun abandonFullRefetchIfAllowed(
    rejectWhileBusy: () -> Boolean,
    isSyncRunning: () -> Boolean,
    currentEpoch: () -> Long,
    launchWriter: (String, suspend () -> Unit) -> Unit,
    abandonPendingFullRefetch: suspend () -> Boolean,
    isStaleEpoch: (Long) -> Boolean,
    strings: AppStrings,
    emitSnackbar: (String) -> Unit
) {
    if (rejectWhileBusy()) return
    if (isSyncRunning()) return
    val startedEpoch = currentEpoch()
    launchWriter("full-refetch-abandon") {
        val dropped = abandonPendingFullRefetch()
        if (!dropped || isStaleEpoch(startedEpoch)) return@launchWriter
        emitSnackbar(abandonFullRefetchConfirmation(strings))
    }
}

/** The list strip offers "discard re-fetch" only while one is pending. */
internal fun syncAbandonAction(
    fullRefetchPending: Boolean,
    onAbandon: () -> Unit
): (() -> Unit)? = if (fullRefetchPending) onAbandon else null
