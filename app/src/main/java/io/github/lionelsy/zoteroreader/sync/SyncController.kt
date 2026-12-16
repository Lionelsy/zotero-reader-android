package io.github.lionelsy.zoteroreader.sync

import android.content.Context
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single owner of the long-running Zotero sync job.
 *
 * The job lives in the application scope, not `viewModelScope`: pressing Home, closing the
 * Activity or rotating the device must not cancel a first sync. The foreground service is only
 * a process-importance/notification wrapper; it never owns the coroutine, so a service start
 * failure (for example an OEM foreground-service restriction) cannot silently drop the sync.
 *
 * Clear-all calls [cancelAndJoin] before touching the database, preserving the previous
 * "all writers stop before the wipe" ordering. A user or system timeout cancellation publishes a
 * notice through [cancellationNotices] so the UI can tell the user why the sync stopped.
 */
class SyncController internal constructor(
    private val syncLibrary: suspend (Boolean) -> Result<Unit>,
    private val scope: CoroutineScope,
    private val startForegroundService: () -> Unit = {},
    private val stopForegroundService: () -> Unit = {}
) : SyncCancellationNoticeSource {

    constructor(
        context: Context,
        sync: ZoteroSyncService,
        scope: CoroutineScope
    ) : this(
        syncLibrary = { forceFullSync -> sync.syncLibrary(forceFullSync = forceFullSync) },
        scope = scope,
        startForegroundService = { SyncForegroundService.start(context) },
        stopForegroundService = { SyncForegroundService.stop(context) }
    )

    private val lock = Any()
    private var current: Deferred<Result<Unit>>? = null
    private val noticeIds = AtomicLong()
    private val _cancellationNotices = MutableStateFlow<List<SyncCancellationNotice>>(emptyList())
    override val cancellationNotices: StateFlow<List<SyncCancellationNotice>> =
        _cancellationNotices.asStateFlow()

    /**
     * Starts a sync unless one is already active or still cancelling. Returns null when the
     * caller lost the race with another start; the repository's own mutex remains the final
     * single-flight guard.
     */
    fun start(forceFullSync: Boolean): Deferred<Result<Unit>>? {
        synchronized(lock) {
            // A cancelled job that has not completed yet still owns the database mutex; letting
            // a new run replace it would release the clear-all barrier before it truly stopped.
            if (current?.isCompleted == false) return null
            startForegroundService()
            val deferred = scope.async {
                try {
                    syncLibrary(forceFullSync)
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
                if (stillCurrent) stopForegroundService()
            }
            return deferred
        }
    }

    /**
     * Cancels the active run on behalf of [reason]. A cancellation notice is published only when
     * an unfinished run was actually cancelled, so a repeated tap, a tap after completion or a
     * tap with nothing running never reports a cancellation that did not happen.
     */
    fun requestCancel(reason: SyncCancelReason) {
        synchronized(lock) {
            val job = current
            if (job != null && !job.isCompleted && job.isActive) {
                job.cancel()
                val notice = SyncCancellationNotice(noticeIds.incrementAndGet(), reason)
                _cancellationNotices.value = _cancellationNotices.value + notice
            }
        }
        stopForegroundService()
    }

    /** Non-suspending user cancellation used by the strip and the notification action. */
    fun cancel() {
        requestCancel(SyncCancelReason.USER)
    }

    /**
     * Cancels and joins the active run. This is a barrier for clear-all: once it returns, the
     * sync can no longer write to the database or credentials. Clear-all reports its own
     * outcome, so this path publishes no cancellation notice and drops any notice still waiting.
     */
    suspend fun cancelAndJoin() {
        val job = synchronized(lock) {
            _cancellationNotices.value = emptyList()
            current
        }
        job?.cancelAndJoin()
        synchronized(lock) { _cancellationNotices.value = emptyList() }
        stopForegroundService()
    }

    override fun consumeNotice(id: Long): Boolean = synchronized(lock) {
        val pending = _cancellationNotices.value
        val remaining = pending.filterNot { it.id == id }
        if (remaining.size == pending.size) {
            false
        } else {
            _cancellationNotices.value = remaining
            true
        }
    }

    val isRunning: Boolean
        get() = synchronized(lock) { current?.isActive == true }
}
