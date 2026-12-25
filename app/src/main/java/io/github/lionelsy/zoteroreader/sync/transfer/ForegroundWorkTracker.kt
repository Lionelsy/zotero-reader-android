package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Snapshot of the app's foreground work leases; the single notification is derived from it. */
data class AppWorkSnapshot(
    val syncActive: Boolean = false,
    val transferActive: Boolean = false,
    /** True after Android's dataSync foreground-service time limit stopped the work. */
    val systemTimeout: Boolean = false,
    /**
     * True while active work still needs the foreground service but its start is pending: the
     * platform refused the start (for example in the background) or the service was destroyed
     * while work was still active, and no later start succeeded yet. Not part of [hasActiveWork]:
     * the notification stays driven by the two lease owners only.
     */
    val foregroundServicePending: Boolean = false
) {
    val hasActiveWork: Boolean
        get() = syncActive || transferActive
}

/**
 * Reference-counted foreground-service leases shared by [SyncController] and
 * [PdfTransferCoordinator]. The service is started on the first active lease and stopped only
 * when the last lease ends; either owner ending never stops work belonging to the other.
 *
 * The tracked state separates the lease intent ([AppWorkSnapshot.syncActive] /
 * [AppWorkSnapshot.transferActive]) from whether the service really runs: a start rejected by the
 * platform keeps the intent, clears the "service started" flag and publishes
 * [AppWorkSnapshot.foregroundServicePending] so the next admission or
 * [retryPendingServiceStart] retries instead of claiming an active foreground service. A rejected
 * start records at most one fixed-tag, sanitized non-fatal diagnostic per failure period.
 *
 * Callbacks run outside the internal lock (a start callback may immediately re-enter to read
 * [snapshot]). Both lease transitions are idempotent per owner.
 */
class ForegroundWorkTracker(
    private val startService: () -> Unit = {},
    private val stopService: () -> Unit = {},
    private val onStartFailure: (Throwable) -> Unit = {
        SafeCrashRecorder.recordNonFatal(DIAGNOSTIC_TAG, it)
    }
) {
    companion object {
        internal const val DIAGNOSTIC_TAG = "foreground_service_start"
    }

    private data class StartRollback(
        val syncSet: Boolean?,
        val transferSet: Boolean?,
        val prevSync: Boolean,
        val prevTransfer: Boolean
    )

    private enum class Action { START, STOP, NONE }

    private val lock = Any()
    private var syncActive = false
    private var transferActive = false
    private var systemTimeout = false
    private var serviceStarted = false
    private var startInFlight = false
    private var startPending = false
    private var failureDiagnosticRecorded = false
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
            val hadRunning = serviceStarted || startPending
            syncActive = false
            transferActive = false
            systemTimeout = true
            serviceStarted = false
            startPending = false
            failureDiagnosticRecorded = false
            publishLocked()
            if (!startInFlight && wasActive && hadRunning) Action.STOP else Action.NONE
        }
        if (action == Action.STOP) stopServiceSafely()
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

    /**
     * Retries a pending foreground-service start, for example when
     * [io.github.lionelsy.zoteroreader.MainActivity] resumes. Returns true when an attempt was
     * made (active work exists, the service has not started and no start is already in flight).
     * Does not change the lease intents or the timeout marker.
     */
    fun retryPendingServiceStart(): Boolean {
        val attempt = synchronized(lock) {
            if ((syncActive || transferActive) && !serviceStarted && !startInFlight) {
                startInFlight = true
                true
            } else {
                false
            }
        }
        if (!attempt) return false
        runStart(rollback = null)
        return true
    }

    /**
     * The platform destroyed the service (for example after the system stopped it): the
     * "service started" flag is no longer true. Active work that has not timed out becomes
     * pending so the next admission or resume retries the start. Never starts or stops the service.
     */
    fun onServiceDestroyed() {
        synchronized(lock) {
            serviceStarted = false
            failureDiagnosticRecorded = false
            val nextPending = (syncActive || transferActive) && !systemTimeout
            if (startPending != nextPending) {
                startPending = nextPending
                publishLocked()
            }
        }
    }

    private fun updateLease(sync: Boolean? = null, transfer: Boolean? = null) {
        var rollback: StartRollback? = null
        var action = Action.NONE
        synchronized(lock) {
            val prevSync = syncActive
            val prevTransfer = transferActive
            if (sync != null) syncActive = sync
            if (transfer != null) transferActive = transfer
            val isActive = syncActive || transferActive
            if (isActive && systemTimeout) systemTimeout = false
            val requestStart = sync == true || transfer == true
            action = when {
                isActive && requestStart && !serviceStarted && !startInFlight -> {
                    startInFlight = true
                    rollback = StartRollback(
                        syncSet = if (sync != null) sync else null,
                        transferSet = if (transfer != null) transfer else null,
                        prevSync = prevSync,
                        prevTransfer = prevTransfer
                    )
                    Action.START
                }
                !isActive && !startInFlight && (serviceStarted || startPending) -> {
                    serviceStarted = false
                    startPending = false
                    failureDiagnosticRecorded = false
                    Action.STOP
                }
                else -> Action.NONE
            }
            publishLocked()
        }
        when (action) {
            Action.START -> runStart(rollback)
            Action.STOP -> stopServiceSafely()
            Action.NONE -> Unit
        }
    }

    /** `rollback == null` only for [retryPendingServiceStart], which changes no lease bit. */
    private fun runStart(rollback: StartRollback?) {
        try {
            startService()
        } catch (ce: CancellationException) {
            // Must precede RuntimeException: CancellationException extends IllegalStateException.
            finishStartRolledBack(rollback)
            throw ce
        } catch (e: Error) {
            finishStartRolledBack(rollback)
            throw e
        } catch (e: RuntimeException) {
            val record = finishStartRejected()
            if (record) onStartFailure(e)
            return
        }
        var stopNeeded = false
        synchronized(lock) {
            startInFlight = false
            if (syncActive || transferActive) {
                serviceStarted = true
                startPending = false
                failureDiagnosticRecorded = false
            } else {
                serviceStarted = false
                startPending = false
                // The start succeeded only after every intent was already cleared: this ends the
                // failure period, so a later failure cycle must record its own diagnostic.
                failureDiagnosticRecorded = false
                stopNeeded = true
            }
            publishLocked()
        }
        if (stopNeeded) stopServiceSafely()
    }

    private fun finishStartRejected(): Boolean {
        var record = false
        synchronized(lock) {
            startInFlight = false
            if (syncActive || transferActive) {
                serviceStarted = false
                startPending = true
                record = !failureDiagnosticRecorded
                if (record) failureDiagnosticRecorded = true
            } else {
                serviceStarted = false
                startPending = false
                failureDiagnosticRecorded = false
            }
            publishLocked()
        }
        return record
    }

    private fun finishStartRolledBack(rollback: StartRollback?) {
        synchronized(lock) {
            startInFlight = false
            if (rollback != null) {
                // Restore only the bits this attempt set and only while they still hold what it
                // wrote; a bit another thread already changed again is left alone.
                if (rollback.syncSet != null && syncActive == rollback.syncSet) {
                    syncActive = rollback.prevSync
                }
                if (rollback.transferSet != null && transferActive == rollback.transferSet) {
                    transferActive = rollback.prevTransfer
                }
            }
            // serviceStarted is necessarily still false here.
            // Two-way rule: another owner's live intent keeps a retry pending, while an empty
            // intent always clears a pending flag left over from earlier rejections.
            startPending = (syncActive || transferActive) && !serviceStarted && !systemTimeout
            if (!startPending) {
                // An empty intent (or the system timeout) ends the failure period.
                failureDiagnosticRecorded = false
            }
            publishLocked()
        }
    }

    /**
     * Stops the service with the lease state already cleared and published. The platform's
     * ordinary stop failure is contained; CancellationException and Error propagate unchanged.
     */
    private fun stopServiceSafely() {
        try {
            stopService()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Error) {
            throw e
        } catch (_: RuntimeException) {
            // State is already cleared and published; a failed stop changes nothing we own.
        }
    }

    private fun publishLocked() {
        _snapshot.value = AppWorkSnapshot(
            syncActive = syncActive,
            transferActive = transferActive,
            systemTimeout = systemTimeout,
            foregroundServicePending = startPending
        )
    }
}
