package io.github.lionelsy.zoteroreader.sync

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The application's library step of a wipe: delete the rows, then drop the staged import progress
 * (it belongs to the library that just went), then checkpoint and vacuum. Kept free of Room and
 * Android so the order can be driven on the JVM.
 */
internal suspend fun clearAllLocalLibraryData(
    clearLibraryRows: suspend () -> Unit,
    discardStagedProgress: () -> Unit,
    checkpoint: suspend () -> Unit,
    vacuum: suspend () -> Unit,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    withContext(ioDispatcher) {
        clearLibraryRows()
        discardStagedProgress()
        checkpoint()
        vacuum()
    }
}

/**
 * Creates the process-owned wipe controller at application start-up. Constructing the controller
 * is the startup hook: its `init` resumes a wipe an earlier process left pending before any screen
 * can ask for one, and the wipe runs in [scope] (the application scope), so an Activity or
 * ViewModel going away cannot cancel it.
 */
internal fun startClearAllOnProcessStart(
    scope: CoroutineScope,
    pending: ClearAllPendingMarker,
    wipe: suspend (stopWriters: suspend () -> Unit) -> ClearAllWipeOutcome,
    onUnexpectedFailure: (Throwable) -> Unit = {},
    acquireStartLease: () -> (() -> Unit)? = { {} },
    onNoteClearFailure: (Throwable) -> Unit = {}
): ClearAllDataController = ClearAllDataController(
    scope = scope,
    pending = pending,
    wipe = wipe,
    onUnexpectedFailure = onUnexpectedFailure,
    acquireStartLease = acquireStartLease,
    onNoteClearFailure = onNoteClearFailure
)
