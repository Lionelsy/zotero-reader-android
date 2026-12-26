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
 * ### Single command owner
 *
 * Every call runs in two phases. Under the state lock it updates the lease/command fields and
 * publishes the snapshot; then, if no thread owns the command drain yet, that caller becomes the
 * **owner** and drains commands synchronously before returning. Only the owner invokes
 * [startService] / [stopService], always with the lock released, and it re-reads the latest state
 * under the lock after each callback returns before deciding the next command. A thread that finds
 * another owner already draining only updates the state and returns immediately: it never blocks
 * on an in-flight service callback, and a service callback may re-enter this tracker on the same
 * thread to change state without nesting a second command. The owner keeps deciding until no
 * command is left and only then releases ownership in the same lock critical section that decided
 * that — a state change taking the lock before that decision is seen by the owner, one taking the
 * lock after it becomes the new owner and drains by itself. A failure thrown out of a callback
 * (for example `CancellationException`/`Error` from `startService`, or a throwing `onStartFailure`)
 * is held as the deferred failure while the owner finishes any command that was scheduled in the
 * meantime; the first failure is then rethrown to the owner's caller, with later failures
 * suppressed on it. This keeps a late `stopService` from ever racing a newer `startService` and
 * guarantees no scheduled start or stop is left without an owner.
 *
 * [retryPendingServiceStart] returns `true` exactly when that call became the owner and its
 * synchronous drain ran at least one `startService` attempt before returning (a success, a
 * rejection, a `CancellationException` or an `Error` all count as the attempt; if the drain
 * rethrows at the end, the return value is not observed). While such a call drains, a start
 * scheduled by another thread may be the attempt it runs. A retry from another thread while the
 * owner is busy with a callback only schedules the start when eligible — the owner runs it before
 * releasing ownership — and returns `false`, because no attempt was made by this call. A
 * concurrent `end*`/[onSystemTimeout] can clear the schedule before the decision round, leaving
 * this call with no start attempt, so it returns `false`. A same-thread call from inside a service
 * callback returns `false` and schedules nothing: the outer owner is already draining and will see
 * any state change of this call.
 *
 * A `CancellationException`/`Error` (or any other non-[RuntimeException] `Throwable`) thrown from
 * `startService` rolls back the lease bits the scheduling call wrote while they still hold those
 * values and is rethrown to the caller that owns the command drain (which is the scheduling caller
 * unless that caller merely scheduled while another thread owned the drain). A [RuntimeException]
 * from `startService` is contained: the attempt is rejected, the intent stays pending and at most
 * one `onStartFailure` runs per failure period. A `CancellationException`/`Error`/other `Throwable`
 * from `stopService` is rethrown after the pending flag is converged for any intent that arrived
 * meanwhile; a [RuntimeException] from `stopService` is contained. Callbacks run outside the
 * internal lock (a start callback may immediately re-enter to read [snapshot]). Both lease
 * transitions are idempotent per owner.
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

    private sealed interface CommandStep {
        object Done : CommandStep
        object Stop : CommandStep
        data class Start(val rollback: StartRollback?) : CommandStep
    }

    private val lock = Any()

    private var syncActive = false
    private var transferActive = false
    private var systemTimeout = false
    private var serviceStarted = false
    private var startInFlight = false
    private var startPending = false
    private var failureDiagnosticRecorded = false

    /** Thread currently draining service commands; `null` when no command is in flight. */
    private var commandOwner: Thread? = null
    /** A fresh START attempt has been scheduled and not yet decided. */
    private var startRequested = false
    /** Rollback attribution of the scheduled START; `null` when scheduled by a retry. */
    private var pendingStartRollback: StartRollback? = null
    /** A STOP is owed because a lease transition cleared a running/pending service. */
    private var stopRequested = false
    /** `onServiceDestroyed` arrived while a START was in flight. */
    private var destroyedWhileStartInFlight = false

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
     *
     * A STOP is owed only when both leases were over and a service was running or pending and no
     * start is in flight; an in-flight start settles by itself afterwards (success is followed by
     * the stop on the next decision round, failure needs none). Like every other entry point, a
     * non-owner call only updates state and returns; the owner drains the stop.
     */
    fun onSystemTimeout() {
        val becameOwner = synchronized(lock) {
            val wasActive = syncActive || transferActive
            val hadRunning = serviceStarted || startPending
            syncActive = false
            transferActive = false
            systemTimeout = true
            serviceStarted = false
            startPending = false
            failureDiagnosticRecorded = false
            startRequested = false
            pendingStartRollback = null
            if (!startInFlight && wasActive && hadRunning) stopRequested = true
            publishLocked()
            claimOwnerLocked()
        }
        if (becameOwner) drainAsOwner()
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
     * [io.github.lionelsy.zoteroreader.MainActivity] resumes.
     *
     * Returns `true` exactly when this call became the owner of the command drain and its
     * synchronous drain ran at least one `startService` attempt before returning. While this call
     * drains, a start scheduled by another thread may be the attempt that runs. The attempt counts
     * whether it succeeded, was rejected, or threw `CancellationException`/`Error`; if the drain
     * rethrows at the end, the return value is not observed. When this call only schedules the
     * retry because another thread currently owns the drain, it returns `false` (the owner runs
     * the scheduled start before releasing ownership). A concurrent `end*`/[onSystemTimeout] can
     * clear the schedule before the decision round, so this call may run no start and return
     * `false`. A call from inside a service callback on the owner thread returns `false` and
     * schedules nothing: the owner is already draining and will see any state change of this call.
     *
     * Does not change the lease intents or the timeout marker.
     */
    fun retryPendingServiceStart(): Boolean {
        val current = Thread.currentThread()
        var becameOwner = false
        synchronized(lock) {
            if (commandOwner === current) {
                return false
            }
            val eligible = (syncActive || transferActive) &&
                !serviceStarted &&
                !startInFlight &&
                !startRequested
            if (eligible) {
                startRequested = true
                pendingStartRollback = null
            }
            becameOwner = claimOwnerLocked()
        }
        if (becameOwner) return drainAsOwner()
        return false
    }

    /**
     * The platform destroyed the service (for example after the system stopped it): the
     * "service started" flag is no longer true. Active work that has not timed out becomes
     * pending so the next admission or resume retries the start. Never starts or stops the service.
     *
     * When the service is destroyed while a start is still in flight, the dirty flag remembered
     * here makes that start's successful return count as "not started" instead of covering the
     * pending flag up: the service really is gone, so active work stays pending for a retry.
     */
    fun onServiceDestroyed() {
        synchronized(lock) {
            serviceStarted = false
            failureDiagnosticRecorded = false
            if (startInFlight) destroyedWhileStartInFlight = true
            val nextPending = (syncActive || transferActive) && !systemTimeout
            if (startPending != nextPending) {
                startPending = nextPending
                publishLocked()
            }
        }
    }

    private fun updateLease(sync: Boolean? = null, transfer: Boolean? = null) {
        val becameOwner = synchronized(lock) {
            val prevSync = syncActive
            val prevTransfer = transferActive
            if (sync != null) syncActive = sync
            if (transfer != null) transferActive = transfer
            val isActive = syncActive || transferActive
            if (isActive && systemTimeout) systemTimeout = false
            val requestStart = sync == true || transfer == true
            if (!isActive) {
                startRequested = false
                pendingStartRollback = null
            }
            if (isActive && requestStart && !serviceStarted && !startInFlight && !startRequested) {
                startRequested = true
                pendingStartRollback = StartRollback(
                    syncSet = if (sync != null) sync else null,
                    transferSet = if (transfer != null) transfer else null,
                    prevSync = prevSync,
                    prevTransfer = prevTransfer
                )
            }
            if (!isActive && !startInFlight && (serviceStarted || startPending)) {
                serviceStarted = false
                startPending = false
                failureDiagnosticRecorded = false
                stopRequested = true
            }
            publishLocked()
            claimOwnerLocked()
        }
        if (becameOwner) drainAsOwner()
    }

    /** Called under [lock]. Returns true when the calling thread now owns the command drain. */
    private fun claimOwnerLocked(): Boolean {
        if (commandOwner != null) return false
        commandOwner = Thread.currentThread()
        return true
    }

    /**
     * Called by the owner under [lock]. Decides at most one command against the latest state:
     * 1. No active intent and no start in flight, while a service is started/pending or a stop is
     *    owed: clear the service flags and return [CommandStep.Stop].
     * 2. Active intent with a scheduled start that still needs a start: consume the schedule and
     *    return [CommandStep.Start] with the rollback to attribute the attempt to.
     * 3. Otherwise release ownership in this same critical section and return [CommandStep.Done].
     */
    private fun decideStepLocked(): CommandStep {
        val isActive = syncActive || transferActive
        if (!isActive && !startInFlight && (serviceStarted || startPending || stopRequested)) {
            serviceStarted = false
            startPending = false
            stopRequested = false
            startRequested = false
            pendingStartRollback = null
            failureDiagnosticRecorded = false
            publishLocked()
            return CommandStep.Stop
        }
        if (isActive && startRequested && !serviceStarted && !startInFlight) {
            val rollback = pendingStartRollback
            pendingStartRollback = null
            startRequested = false
            startInFlight = true
            publishLocked()
            return CommandStep.Start(rollback)
        }
        commandOwner = null
        return CommandStep.Done
    }

    /**
     * Owner-only drain loop. Each command runs with the lock released; a failure thrown out of a
     * command is recorded and the loop keeps draining commands that were scheduled meanwhile, so
     * no other thread's request can be stranded while this owner is about to unwind. The first
     * failure is rethrown to this owner's caller after ownership is released; later failures are
     * attached as suppressed.
     *
     * @return true when at least one [CommandStep.Start] was executed in this drain (whatever its
     * outcome and whichever caller scheduled it); when a failure is rethrown this value is not
     * returned. [updateLease] and [onSystemTimeout] ignore it.
     */
    private fun drainAsOwner(): Boolean {
        val owner = Thread.currentThread()
        var firstFailure: Throwable? = null
        var ranStart = false
        try {
            while (true) {
                val step = synchronized(lock) { decideStepLocked() }
                when (step) {
                    CommandStep.Done -> break
                    CommandStep.Stop -> {
                        try {
                            executeStop()
                        } catch (t: Throwable) {
                            firstFailure = mergeFailure(firstFailure, t)
                        }
                    }
                    is CommandStep.Start -> {
                        ranStart = true
                        try {
                            runStartOnOwner(step.rollback)
                        } catch (t: Throwable) {
                            firstFailure = mergeFailure(firstFailure, t)
                        }
                    }
                }
            }
        } finally {
            synchronized(lock) {
                if (commandOwner === owner) commandOwner = null
            }
        }
        firstFailure?.let { throw it }
        return ranStart
    }

    private fun mergeFailure(first: Throwable?, next: Throwable): Throwable {
        if (first == null) return next
        if (first !== next) first.addSuppressed(next)
        return first
    }

    /**
     * Runs one STOP for the owner. [stopServiceSafely] already contains a [RuntimeException]; a
     * `CancellationException`/`Error`/other `Throwable` from the platform converges the state to a
     * retryable pending flag for any intent that arrived while the stop was running, drops the
     * scheduled start of that stale round so the owner does not start a service it just failed to
     * stop, and is rethrown to the owner's caller.
     */
    private fun executeStop() {
        try {
            stopServiceSafely()
        } catch (t: Throwable) {
            synchronized(lock) {
                startPending = (syncActive || transferActive) && !systemTimeout
                startRequested = false
                pendingStartRollback = null
                publishLocked()
            }
            throw t
        }
    }

    /**
     * Runs one START for the owner. The callback runs outside the lock; every outcome is settled
     * under the lock afterwards. A `CancellationException`/`Error` rolls back and rethrows; a
     * `RuntimeException` is rejected, keeps the intent pending (throttled diagnostic) and is not
     * rethrown; any other `Throwable` rolls back and rethrows so a start can never wedge
     * [startInFlight]. `rollback == null` only for [retryPendingServiceStart] or a start scheduled
     * by a retry, which changed no lease bit.
     */
    private fun runStartOnOwner(rollback: StartRollback?) {
        try {
            startService()
        } catch (ce: CancellationException) {
            // Must precede RuntimeException: CancellationException extends IllegalStateException.
            settleRolledBackLocked(rollback)
            throw ce
        } catch (e: Error) {
            settleRolledBackLocked(rollback)
            throw e
        } catch (e: RuntimeException) {
            val record = settleRejectedLocked()
            if (record) onStartFailure(e)
            return
        } catch (t: Throwable) {
            // Neither Error nor RuntimeException nor CancellationException: roll back so the
            // tracker cannot stay wedged with startInFlight forever.
            settleRolledBackLocked(rollback)
            throw t
        }
        settleStartedLocked()
    }

    /**
     * Successful start. With [destroyedWhileStartInFlight] set the service was destroyed while the
     * callback ran, so this success counts as "not started": active work stays pending for a later
     * retry and no STOP is owed (the service is already gone). Otherwise the service is marked
     * started even when the last intent was ended during the start, and that empty intent records
     * the owed STOP in [stopRequested] at the same time (R-5) so a concurrent timeout arriving
     * before the next decision round cannot clear [serviceStarted] and lose the stop; the next
     * decision round then produces the STOP, so their order is always start-then-stop and an
     * empty-intent success still ends with exactly one stop.
     */
    private fun settleStartedLocked() {
        synchronized(lock) {
            startInFlight = false
            if (destroyedWhileStartInFlight) {
                destroyedWhileStartInFlight = false
                serviceStarted = false
                startPending = (syncActive || transferActive) && !systemTimeout
                if (!startPending) {
                    failureDiagnosticRecorded = false
                }
                publishLocked()
            } else {
                serviceStarted = true
                startPending = false
                failureDiagnosticRecorded = false
                if (!syncActive && !transferActive) stopRequested = true
                publishLocked()
            }
        }
    }

    /**
     * Rejected start ([RuntimeException]). Active intent keeps pending and a first failure of the
     * period reports the diagnostic; an empty intent clears the flags and ends the failure period.
     */
    private fun settleRejectedLocked(): Boolean {
        var record = false
        synchronized(lock) {
            startInFlight = false
            destroyedWhileStartInFlight = false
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

    /**
     * Rolled-back start (cancellation, error or any other throwable). Restores only the lease
     * bits this attempt wrote and only while they still hold what it wrote; a bit another thread
     * changed again is left alone. Active intent keeps pending; an empty intent clears it and ends
     * the failure period.
     */
    private fun settleRolledBackLocked(rollback: StartRollback?) {
        synchronized(lock) {
            startInFlight = false
            destroyedWhileStartInFlight = false
            if (rollback != null) {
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
     * ordinary stop failure is contained; CancellationException, Error and any other throwable
     * propagate unchanged (see [executeStop] for the state convergence).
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
