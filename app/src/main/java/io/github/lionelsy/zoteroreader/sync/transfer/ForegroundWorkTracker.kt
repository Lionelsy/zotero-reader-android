package io.github.lionelsy.zoteroreader.sync.transfer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Snapshot of the app's foreground work leases; the single notification is derived from it. */
data class AppWorkSnapshot(
    val syncActive: Boolean = false,
    val transferActive: Boolean = false,
    /** True after Android's dataSync foreground-service time limit stopped the work. */
    val systemTimeout: Boolean = false
) {
    val hasActiveWork: Boolean
        get() = syncActive || transferActive
}

/**
 * Reference-counted foreground-service leases shared by [SyncController] and
 * [PdfTransferCoordinator]. The service is started on the first active lease and stopped only
 * when the last lease ends; either owner ending never stops work belonging to the other.
 *
 * Callbacks run outside the internal lock (a start callback may immediately re-enter to read
 * [snapshot]). Both lease transitions are idempotent per owner.
 */
class ForegroundWorkTracker(
    private val startService: () -> Unit = {},
    private val stopService: () -> Unit = {}
) {
    private enum class Action { START, STOP, NONE }

    private val lock = Any()
    private var syncActive = false
    private var transferActive = false
    private var systemTimeout = false
    private val _snapshot = MutableStateFlow(AppWorkSnapshot())
    val snapshot: StateFlow<AppWorkSnapshot> = _snapshot.asStateFlow()

    fun beginSync() = updateLease(sync = true)

    fun endSync() = updateLease(sync = false)

    fun beginTransfers() = updateLease(transfer = true)

    fun endTransfers() = updateLease(transfer = false)

    /**
     * Android 15 `onTimeout`: remember the reason for the stop notice and end both leases.
     * The owners are cancelled by the caller before/while this runs; ending the leases here lets
     * the service stop promptly even if a cooperative cleanup takes a little longer.
     */
    fun onSystemTimeout() {
        val action = synchronized(lock) {
            val wasActive = syncActive || transferActive
            syncActive = false
            transferActive = false
            systemTimeout = true
            publishLocked()
            if (wasActive) Action.STOP else Action.NONE
        }
        if (action == Action.STOP) runCatching { stopService() }
    }

    /** Clears the timeout marker when new work starts. */
    fun clearSystemTimeout() {
        synchronized(lock) {
            if (systemTimeout) {
                systemTimeout = false
                publishLocked()
            }
        }
    }

    private fun updateLease(sync: Boolean? = null, transfer: Boolean? = null) {
        val action = synchronized(lock) {
            val wasActive = syncActive || transferActive
            if (sync != null) syncActive = sync
            if (transfer != null) transferActive = transfer
            val isActive = syncActive || transferActive
            if (isActive && systemTimeout) systemTimeout = false
            publishLocked()
            when {
                !wasActive && isActive -> Action.START
                wasActive && !isActive -> Action.STOP
                else -> Action.NONE
            }
        }
        when (action) {
            Action.START -> runCatching { startService() }
            Action.STOP -> runCatching { stopService() }
            Action.NONE -> Unit
        }
    }

    private fun publishLocked() {
        _snapshot.value = AppWorkSnapshot(
            syncActive = syncActive,
            transferActive = transferActive,
            systemTimeout = systemTimeout
        )
    }
}
