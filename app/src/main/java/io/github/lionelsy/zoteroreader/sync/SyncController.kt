package io.github.lionelsy.zoteroreader.sync

import android.content.Context
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin

/**
 * Single owner of the long-running Zotero sync job.
 *
 * The job lives in the application scope, not `viewModelScope`: pressing Home, closing the
 * Activity or rotating the device must not cancel a first sync. The foreground service is only
 * a process-importance/notification wrapper; it never owns the coroutine, so a service start
 * failure (for example an OEM foreground-service restriction) cannot silently drop the sync.
 *
 * Clear-all calls [cancelAndJoin] before touching the database, preserving the previous
 * "all writers stop before the wipe" ordering.
 */
class SyncController(
    private val context: Context,
    private val sync: ZoteroSyncService,
    private val scope: CoroutineScope
) {

    private val lock = Any()
    private var current: Deferred<Result<Unit>>? = null

    /**
     * Starts a sync unless one is already active. Returns null when the caller lost the race
     * with another start; the repository's own mutex remains the final single-flight guard.
     */
    fun start(forceFullSync: Boolean): Deferred<Result<Unit>>? {
        synchronized(lock) {
            if (current?.isActive == true) return null
            SyncForegroundService.start(context)
            val deferred = scope.async {
                try {
                    sync.syncLibrary(forceFullSync = forceFullSync)
                } catch (t: Throwable) {
                    // The repository normally returns Result.failure. Keep the controller
                    // contract total so a programming error cannot strand the service.
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    SafeCrashRecorder.recordNonFatal("sync_controller", t)
                    Result.failure(t)
                }
            }
            current = deferred
            deferred.invokeOnCompletion {
                val stillCurrent = synchronized(lock) {
                    if (current === deferred) {
                        current = null
                        true
                    } else {
                        false
                    }
                }
                if (stillCurrent) SyncForegroundService.stop(context)
            }
            return deferred
        }
    }

    /** Non-suspending cancellation used by the Android 15 foreground-service timeout path. */
    fun cancel() {
        val job = synchronized(lock) { current }
        job?.cancel()
        SyncForegroundService.stop(context)
    }

    /**
     * Cancels and joins the active run. This is a barrier for clear-all: once it returns, the
     * sync can no longer write to the database or credentials.
     */
    suspend fun cancelAndJoin() {
        val job = synchronized(lock) { current }
        job?.cancelAndJoin()
        SyncForegroundService.stop(context)
    }

    val isRunning: Boolean
        get() = synchronized(lock) { current?.isActive == true }
}
