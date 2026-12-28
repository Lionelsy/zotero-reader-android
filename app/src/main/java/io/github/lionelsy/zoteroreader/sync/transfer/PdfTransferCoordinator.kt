package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNoticeSource
import io.github.lionelsy.zoteroreader.data.onedrive.KeyDownloadQuiescer
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorAttachmentMissingException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorPermissionRevokedException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUnavailableException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchBudgetExceededException
import io.github.lionelsy.zoteroreader.data.onedrive.ScopedDownloadCanceller
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val MAX_CLOSED_BATCH_TOMBSTONES = 128

/** Handle to one application-level transfer; cancelling a waiter coroutine does not cancel it. */
class TransferHandle internal constructor(
    val transferId: String,
    val attachmentKey: String,
    val result: Deferred<Result<File>>,
    private val coordinator: PdfTransferCoordinator? = null,
    /**
     * True when this handle was rejected at enqueue because the batch had already been closed by
     * a source-stopping failure. The rejection reason is fixed under the coordinator lock so a
     * producer can classify an admission race exactly instead of inferring it from later state.
     */
    internal val rejectedBySourceFailureClose: Boolean = false
) {
    /** Explicit user cancellation of this item; distinct from merely dropping the waiter. */
    fun cancelItem(): Boolean = coordinator?.cancelItem(transferId) ?: false
}

/**
 * One foreground-service reservation held by a batch owner (for example the batch download
 * confirmation) until its work has been admitted. Closing it releases exactly one reservation;
 * repeated or concurrent closes are harmless.
 */
class ForegroundLeaseReservation internal constructor(private val release: () -> Unit) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) release()
    }
}

/**
 * Releases one batch's [ForegroundLeaseReservation] exactly once, whether the batch body exits
 * (normal return / exception / cancellation / early return), the launched job completes without
 * entering the body, or the launcher throws before a job exists. Pure JVM-testable; the
 * ViewModel only wires it (see MainViewModel.confirmBatchDownload).
 */
internal class ForegroundReservationScope internal constructor(
    private val reservation: ForegroundLeaseReservation?
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    override fun close() {
        if (closed.compareAndSet(false, true)) reservation?.close()
    }

    /** Runs [block] and releases the reservation when it returns, throws, is cancelled or returns early. */
    suspend fun runBatch(block: suspend () -> Unit) {
        try {
            block()
        } finally {
            close()
        }
    }
}

data class TransferNotice(
    val id: Long,
    val reason: TransferCancelReason,
    val attachmentKey: String? = null
)

/** Callback interface used by the application foreground service onAndroid 15 timeout. */
interface TransferTimeoutTarget {
    suspend fun cancelAllForSystemTimeout()
}

/**
 * Application-scoped owner of the PDF transfer queue.
 *
 * The coordinator owns scheduling, queue snapshots, dedup/waiters, cancellation scopes and the
 * foreground lease, while [OneDriveFileService] stays the single download/commit/eviction path.
 * Every physical transfer is a cancellation-scoped coroutine job in [scope]; waiter coroutines can
 * disappear without stopping it. Normal/user/system-timeout cancellation never uses the cache-wipe
 * cancel path; only maintenance tokens stop admission while the wipe path explicitly deletes files.
 */
class PdfTransferCoordinator(
    private val scope: CoroutineScope,
    private val fileServiceProvider: () -> OneDriveFileService? = { null },
    private val maintenanceGate: MaintenanceGate = MaintenanceGate(),
    private val workTracker: ForegroundWorkTracker = ForegroundWorkTracker(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : TransferQuiescer, TransferTimeoutTarget {

    private class Entry(
        val id: String,
        val attachment: AttachmentEntity,
        val displayName: String,
        var kind: TransferKind,
        var priority: TransferPriority,
        var batchId: String?,
        val batchIds: MutableSet<String>,
        var redownload: Boolean,
        var resolver: (suspend () -> Result<File>)?,
        var epoch: Long,
        var lease: MaintenanceGate.Lease?
    ) {
        var result = CompletableDeferred<Result<File>>()
        val completed = AtomicBoolean(false)
        var state: TransferItemState = TransferItemState.QUEUED
        var job: Job? = null
        var bytesDownloaded: Long = 0L
        var bytesTotal: Long? = null
        var failureMessage: String? = null
        var retryable: Boolean = true
        var cancelReason: TransferCancelReason? = null
        var waitReason: String? = null
        var waitRemainingMillis: Long = 0L
        /**
         * When non-null, the same-key entry this one is waiting for. It is set while the entry is
         * queued behind that entry and cleared when the scheduler takes the entry; a terminal
         * entry keeps whatever it had. A later enqueue for the same key can hand a waiting
         * entry to the scheduler again, so the leader may still be settling when its follower
         * starts.
         */
        var dependsOn: String? = null
        /**
         * True when a non-batch caller (reader open, redownload, external open, single prefetch) owns
         * this entry, so cancelling a joined batch must only detach its batch membership.
         */
        var hasIndependentWaiter: Boolean = false
    }

    private enum class BatchCloseReason { CANCELLED, FINALIZED, SOURCE_STOPPED }

    private data class BatchRecord(
        val id: String,
        val label: String,
        val kind: TransferKind,
        val policySummary: String? = null,
        var cancelRequested: Boolean = false,
        /** True while a batch owner will reconcile final eviction states before publication. */
        val deferFinalization: Boolean = false,
        var finalized: Boolean = true,
        /** True once no further entry may be admitted under [id] (cancel/all/finalize/source stop). */
        var admissionClosed: Boolean = false,
        /** First close wins (B-05-1): SOURCE_STOPPED is preserved across later finalize/cancel. */
        var closeReason: BatchCloseReason? = null
    )

    private data class EntryStateSnapshot(
        val state: TransferItemState,
        val result: CompletableDeferred<Result<File>>,
        val completed: Boolean,
        val failureMessage: String?,
        val retryable: Boolean,
        val lease: MaintenanceGate.Lease?,
        val bytesDownloaded: Long,
        val bytesTotal: Long?,
        val epoch: Long,
        val cancelReason: TransferCancelReason?,
        val waitReason: String?,
        val waitRemainingMillis: Long,
        val dependsOn: String?,
        val job: Job?,
        val batchCancelRequested: Map<String, Boolean>,
        val batchId: String?,
        val batchIds: Set<String>,
        val hasIndependentWaiter: Boolean,
        val generatedRetryBatchId: String?
    ) {
        companion object {
            fun capture(
                entry: Entry,
                batches: Map<String, BatchRecord>,
                generatedRetryBatchId: String? = null
            ): EntryStateSnapshot = EntryStateSnapshot(
                state = entry.state,
                result = entry.result,
                completed = entry.completed.get(),
                failureMessage = entry.failureMessage,
                retryable = entry.retryable,
                lease = entry.lease,
                bytesDownloaded = entry.bytesDownloaded,
                bytesTotal = entry.bytesTotal,
                epoch = entry.epoch,
                cancelReason = entry.cancelReason,
                waitReason = entry.waitReason,
                waitRemainingMillis = entry.waitRemainingMillis,
                dependsOn = entry.dependsOn,
                job = entry.job,
                batchCancelRequested = entry.batchIds.associateWith { batches[it]?.cancelRequested ?: false },
                batchId = entry.batchId,
                batchIds = entry.batchIds.toSet(),
                hasIndependentWaiter = entry.hasIndependentWaiter,
                generatedRetryBatchId = generatedRetryBatchId
            )
        }

        /** Restores the mutable entry fields; never touches admissionClosed or tombstones. */
        fun restore(entry: Entry, batches: MutableMap<String, BatchRecord>) {
            entry.state = state
            entry.result = result
            entry.completed.set(completed)
            entry.failureMessage = failureMessage
            entry.retryable = retryable
            entry.lease = lease
            entry.bytesDownloaded = bytesDownloaded
            entry.bytesTotal = bytesTotal
            entry.epoch = epoch
            entry.cancelReason = cancelReason
            entry.waitReason = waitReason
            entry.waitRemainingMillis = waitRemainingMillis
            entry.dependsOn = dependsOn
            entry.job = job
            entry.batchId = batchId
            entry.batchIds.clear()
            entry.batchIds.addAll(batchIds)
            entry.hasIndependentWaiter = hasIndependentWaiter
            // Restore cancelRequested only for captured batches that are still open.
            batchCancelRequested.forEach { (batchId, value) ->
                batches[batchId]?.takeUnless { it.admissionClosed }?.cancelRequested = value
            }
        }
    }

    private val lock = Any()
    private val scheduler = TransferScheduler()
    private val entries = LinkedHashMap<String, Entry>()
    private val batches = LinkedHashMap<String, BatchRecord>()
    private val nextId = AtomicLong(0L)
    private val noticeIds = AtomicLong(0L)
    /** Closed batch ids without a live BatchRecord -> first close reason; bounded, insertion-ordered. */
    private val closedBatchTombstones = LinkedHashMap<String, BatchCloseReason>()
    private val nextBatchGeneration = AtomicLong(0L)
    /** Private wake-up tick; never published in TransferQueueSnapshot (A-05-2, no public field change). */
    private val batchPublishTick = MutableStateFlow(0L)

    private var maintenanceDepth = 0
    private val maintenanceTokens = mutableListOf<Pair<Long, TransferMaintenanceReason>>()
    private val maintenanceTokenIds = AtomicLong(0L)
    private var maintenanceEpoch = 0L
    private val keyMaintenanceDepth = HashMap<String, Int>()
    private var foregroundReservations = 0
    /** Registered with the tracker and not waiting for a pending start. */
    private var transferLeaseRegistered = false
    /** Registered with the tracker and not yet ended; stays true while a start is pending. */
    private var transferLeaseOutstanding = false
    private val progressCollectorStarted = AtomicBoolean(false)

    private val _queue = MutableStateFlow(TransferQueueSnapshot())
    val queue: StateFlow<TransferQueueSnapshot> = _queue.asStateFlow()

    private val _notices = MutableStateFlow<List<TransferNotice>>(emptyList())
    val notices: StateFlow<List<TransferNotice>> = _notices.asStateFlow()

    // -------------------------------------------------------------------------
    // Public transfer API
    // -------------------------------------------------------------------------

    fun createBatch(
        batchId: String,
        label: String,
        kind: TransferKind,
        policySummary: String? = null,
        deferFinalization: Boolean = false
    ) {
        synchronized(lock) {
            if (batches[batchId]?.admissionClosed == true) return
            if (batches.containsKey(batchId)) return
            closedBatchTombstones.remove(batchId)
            batches[batchId] = BatchRecord(
                id = batchId,
                label = label,
                kind = kind,
                policySummary = policySummary,
                deferFinalization = deferFinalization,
                finalized = !deferFinalization
            )
            publishLocked()
        }
    }

    /**
     * Reserves the foreground service for a batch owner on the calling thread: the reservation
     * counts as active work and starts (or retries) the foreground service synchronously, before
     * any I/O hop. Returns null (with no state change) while maintenance is active. The caller
     * must close the returned reservation when its batch exits; closing is idempotent and only
     * lets the service end once no reservation and no queued/running entry remains.
     */
    fun reserveForegroundLease(): ForegroundLeaseReservation? {
        val token = synchronized(lock) {
            if (maintenanceDepth > 0 || maintenanceGate.isExclusiveHeld) return null
            foregroundReservations++
            try {
                syncWorkLeaseLocked(admitWork = true)
            } catch (t: Throwable) {
                foregroundReservations--
                throw t
            }
            ForegroundLeaseReservation { releaseForegroundLease() }
        }
        return token
    }

    private fun releaseForegroundLease() {
        synchronized(lock) {
            if (foregroundReservations > 0) foregroundReservations--
            syncWorkLeaseLocked(admitWork = false)
        }
    }

    /**
     * Enqueues one transfer. Cache hits happen inside [OneDriveFileService] as usual; only requests
     * that enter the coordinator are visible in the queue. A duplicate attachment key joins the
     * existing in-flight item instead of starting a second physical download.
     */
    fun enqueue(
        attachment: AttachmentEntity,
        kind: TransferKind,
        priority: TransferPriority = defaultPriority(kind),
        batchId: String? = null,
        redownload: Boolean = false,
        resolver: (suspend () -> Result<File>)? = null
    ): TransferHandle {
        val sharedLease = maintenanceGate.tryAcquireShared()
        if (sharedLease == null) {
            return rejectedHandle(attachment.key, TransferMaintenanceException())
        }
        var rejected: TransferHandle? = null
        var existingHandle: TransferHandle? = null
        var leaseToClose: MaintenanceGate.Lease? = null
        var added = false
        var promotedExisting = false
        var followerAdmitted = false
        var pendingThrow: Throwable? = null
        val normalizedKey = attachment.key
        synchronized(lock) {
            if (maintenanceDepth > 0 || (keyMaintenanceDepth[normalizedKey] ?: 0) > 0) {
                leaseToClose = sharedLease
                rejected = rejectedHandle(
                    normalizedKey,
                    TransferMaintenanceException(
                        if ((keyMaintenanceDepth[normalizedKey] ?: 0) > 0) {
                            "Attachment cache maintenance is active"
                        } else {
                            "PDF transfer maintenance is active"
                        }
                    )
                )
                return@synchronized
            }
            val closedBatchId = batchId?.takeIf { isBatchAdmissionClosedLocked(it) }
            if (closedBatchId != null) {
                leaseToClose = sharedLease
                rejected = rejectedHandle(
                    normalizedKey,
                    DownloadCancelledException(normalizedKey),
                    rejectedBySourceFailureClose = isBatchClosedBySourceFailureLocked(closedBatchId)
                )
                return@synchronized
            }
            val independentCaller = batchId == null || kind == TransferKind.READER_OPEN || kind == TransferKind.REDOWNLOAD || kind == TransferKind.EXTERNAL_OPEN
            // A running entry whose cancellation has been requested is no longer joinable: a tap
            // right after cancel must start a fresh transfer rather than inherit the cancelled one.
            val existing = entries.values.firstOrNull {
                it.attachment.key == normalizedKey &&
                    (it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING) &&
                    it.cancelReason == null
            }
            if (existing != null) {
                leaseToClose = sharedLease
                val interactiveConflict = when {
                    // Redownload/reader-open semantics must not be swallowed by a batch/prefetch
                    // resolver that may return a cached or non-primary copy.
                    existing.redownload != redownload -> true
                    kind == TransferKind.REDOWNLOAD || kind == TransferKind.READER_OPEN ||
                        kind == TransferKind.EXTERNAL_OPEN -> {
                        existing.kind == TransferKind.TRANSLATION_BATCH ||
                            existing.kind == TransferKind.COLLECTION_PREFETCH ||
                            existing.kind != kind
                    }
                    existing.kind == TransferKind.REDOWNLOAD ||
                        existing.kind == TransferKind.READER_OPEN ||
                        existing.kind == TransferKind.EXTERNAL_OPEN -> false
                    else -> false
                }
                if (interactiveConflict && existing.state == TransferItemState.RUNNING) {
                    // Cannot replace a resolver that already started; queue a dependent physical
                    // transfer that reuses the requested semantics as soon as the first settles.
                    val id = "transfer-${nextId.incrementAndGet()}"
                    val followBatchIds = LinkedHashSet<String>().apply { batchId?.let(::add) }
                    val follow = Entry(
                        id = id,
                        attachment = attachment,
                        displayName = attachment.filename.ifBlank { attachment.key },
                        kind = kind,
                        priority = priority,
                        batchId = batchId,
                        batchIds = followBatchIds,
                        redownload = redownload,
                        resolver = resolver,
                        epoch = maintenanceEpoch,
                        lease = sharedLease
                    )
                    follow.hasIndependentWaiter = independentCaller
                    follow.dependsOn = existing.id
                    val previouslyKnownBatch = batchId != null && batches.containsKey(batchId)
                    entries[id] = follow
                    ensureBatchLocked(batchId, attachment, kind)
                    added = true
                    publishLocked()
                    // Secure the foreground lease before the entry can ever reach the scheduler;
                    // a failure rolls the new entry back without touching the scheduler.
                    try {
                        syncWorkLeaseLocked(admitWork = true)
                    } catch (t: Throwable) {
                        pendingThrow = t
                        rollbackNewEntryLocked(follow, batchId, previouslyKnownBatch, t)
                    }
                    if (pendingThrow == null) {
                        existingHandle = TransferHandle(id, normalizedKey, follow.result, this)
                    }
                    return@synchronized
                }
                var changed = false
                var schedulerChanged = false
                if (batchId != null && existing.batchIds.add(batchId)) {
                    if (existing.batchId == null) existing.batchId = batchId
                    changed = true
                    schedulerChanged = true
                }
                if (independentCaller && !existing.hasIndependentWaiter) {
                    existing.hasIndependentWaiter = true
                    changed = true
                }
                if (priority.ordinal < existing.priority.ordinal) {
                    existing.priority = priority
                    promotedExisting = true
                    changed = true
                    schedulerChanged = true
                }
                val wasWaiting = existing.dependsOn != null
                if (interactiveConflict && existing.state == TransferItemState.QUEUED) {
                    existing.kind = kind
                    existing.redownload = redownload
                    existing.resolver = resolver
                    if (independentCaller) existing.hasIndependentWaiter = true
                    scheduler.removeQueued(existing.id)
                    followerAdmitted = scheduleEntryLocked(existing) && wasWaiting
                    changed = true
                } else if (schedulerChanged && existing.state == TransferItemState.QUEUED) {
                    scheduler.removeQueued(existing.id)
                    followerAdmitted = scheduleEntryLocked(existing) && wasWaiting
                }
                if (changed) publishLocked()
                existingHandle = TransferHandle(existing.id, normalizedKey, existing.result, this)
                return@synchronized
            }
            val id = "transfer-${nextId.incrementAndGet()}"
            val entry = Entry(
                id = id,
                attachment = attachment,
                displayName = attachment.filename.ifBlank { attachment.key },
                kind = kind,
                priority = priority,
                batchId = batchId,
                batchIds = LinkedHashSet<String>().apply { batchId?.let(::add) },
                redownload = redownload,
                resolver = resolver,
                epoch = maintenanceEpoch,
                lease = sharedLease
            )
            entry.hasIndependentWaiter = independentCaller
            val previouslyKnownBatch = batchId != null && batches.containsKey(batchId)
            entries[id] = entry
            ensureBatchLocked(batchId, attachment, kind)
            publishLocked()
            // Lease first, schedule second: a failed start attempt rolls the entry back without
            // ever submitting it to the scheduler (which has no rollback for priority promotion).
            try {
                syncWorkLeaseLocked(admitWork = true)
            } catch (t: Throwable) {
                pendingThrow = t
                rollbackNewEntryLocked(entry, batchId, previouslyKnownBatch, t)
            }
            if (pendingThrow == null) {
                // A reentrant callback during the lease sync may already have cancelled, removed
                // or started this entry; only an entry still waiting here is submitted.
                if (entries[id] === entry &&
                    entry.state == TransferItemState.QUEUED &&
                    !entry.completed.get()
                ) {
                    scheduleEntryLocked(entry)
                    publishLocked()
                }
                added = true
                existingHandle = TransferHandle(id, normalizedKey, entry.result, this)
            }
        }
        pendingThrow?.let { throw it }
        leaseToClose?.close()
        rejected?.let { return it }
        if (added) ensureProgressCollector()
        if (added || promotedExisting || followerAdmitted) requestPump()
        return existingHandle!!
    }

    private fun ensureBatchLocked(batchId: String?, attachment: AttachmentEntity, kind: TransferKind) {
        if (batchId == null || batches.containsKey(batchId)) return
        batches[batchId] = BatchRecord(
            id = batchId,
            label = attachment.title.ifBlank { attachment.filename.ifBlank { batchId } },
            kind = kind,
            policySummary = null
        )
    }

    private fun rollbackNewEntryLocked(
        entry: Entry,
        createdBatchId: String?,
        previouslyKnownBatch: Boolean,
        failure: Throwable
    ) {
        val stillPending = entries[entry.id] === entry &&
            entry.state == TransferItemState.QUEUED &&
            !entry.completed.get()
        if (stillPending) {
            entries.remove(entry.id)
            scheduler.removeQueued(entry.id)
            if (createdBatchId != null && !previouslyKnownBatch &&
                batches.containsKey(createdBatchId) &&
                entries.values.none { createdBatchId in it.batchIds }
            ) {
                batches.remove(createdBatchId)
            }
            entry.completed.set(true)
            // A reentrant enqueue may have joined this entry; settle its waiter with the failure
            // instead of leaving it suspended forever. Without a reentrant join nobody holds it.
            entry.result.complete(Result.failure(failure))
            entry.lease?.close()
            entry.lease = null
            publishLocked()
        }
        // else: a reentrant callback already cancelled, removed or started this entry. Cancellation
        // or removal already settled its result and closed its lease; a running entry keeps its
        // lease until completeItem closes it. Nothing is restored or resurrected here.
    }

    fun cancelItem(transferId: String, reason: TransferCancelReason = TransferCancelReason.USER): Boolean =
        cancelEntries(listOf(transferId), reason)

    /**
     * Cancels every entry of [transferIds] that is still queued or running, all under one lock:
     * each is taken out before any follower is released, so a follower that is on the list
     * itself is never started only to be cancelled a moment later. The list is captured by the
     * caller, so an entry queued after that is not touched. Followers that stay are handed to
     * the scheduler as soon as the entry they wait for can no longer run; those waiting for a
     * running entry are released when it settles.
     */
    private fun cancelEntries(transferIds: Collection<String>, reason: TransferCancelReason): Boolean {
        val jobs = mutableListOf<Pair<Job, String>>()
        val completions = mutableListOf<Pair<Entry, Result<File>>>()
        val leases = mutableListOf<MaintenanceGate.Lease>()
        var pendingThrow: Throwable? = null
        val changed = synchronized(lock) {
            val targets = transferIds.mapNotNull { entries[it] }.filter {
                (it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING) &&
                    it.cancelReason == null
            }
            if (targets.isEmpty()) return false
            targets.forEach { entry ->
                cancelEntryLocked(entry, reason, jobs, completions, leases)
            }
            // Second pass: by now every listed entry is terminal or settling, so a follower that is
            // still queued is not on the list and must not be left waiting for a cancelled leader.
            targets.forEach { entry ->
                if (entry.state == TransferItemState.CANCELLED) releaseDependentsLocked(entry.id)
            }
            publishLocked()
            try {
                syncWorkLeaseLocked()
            } catch (t: Throwable) {
                pendingThrow = t
            }
            true
        }
        if (!changed) return false
        jobs.forEach { (job, key) ->
            pendingThrow = captureFailure(pendingThrow) { cancelRunningJob(job, key) }
        }
        completions.forEach { (entry, completion) ->
            pendingThrow = captureFailure(pendingThrow) { entry.result.complete(completion) }
        }
        leases.forEach { lease -> pendingThrow = captureFailure(pendingThrow) { lease.close() } }
        pendingThrow = captureFailure(pendingThrow) { requestPump() }
        pendingThrow?.let { throw it }
        return true
    }

    private fun cancelEntryLocked(
        entry: Entry,
        reason: TransferCancelReason,
        jobs: MutableList<Pair<Job, String>>,
        completions: MutableList<Pair<Entry, Result<File>>>,
        leases: MutableList<MaintenanceGate.Lease>
    ) {
        entry.cancelReason = reason
        if (entry.state == TransferItemState.QUEUED) {
            scheduler.removeQueued(entry.id)
            entry.state = TransferItemState.CANCELLED
            entry.failureMessage = null
            entry.retryable = false
            if (entry.completed.compareAndSet(false, true)) {
                completions += entry to Result.failure(DownloadCancelledException(entry.attachment.key))
            }
            entry.lease?.let { leases += it }
        } else {
            // Free the scheduler slot/key immediately so a new open does not join or wait on
            // the cancelling item; the physical job still settles through completeItem.
            scheduler.removeActive(entry.id)
            entry.job?.let { jobs += it to entry.attachment.key }
        }
    }

    /** Cancels every queued/running item for [attachmentKey]; used by per-key cache removal. */
    fun cancelActiveForKey(
        attachmentKey: String,
        reason: TransferCancelReason = TransferCancelReason.USER
    ): Boolean {
        val ids = synchronized(lock) {
            entries.values
                .filter {
                    it.attachment.key == attachmentKey &&
                        (it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING)
                }
                .map { it.id }
        }
        return cancelEntries(ids, reason)
    }

    fun cancelBatch(batchId: String): Boolean {
        val jobs = mutableListOf<Pair<Job, String>>()
        val completions = mutableListOf<Pair<Entry, Result<File>>>()
        val leases = mutableListOf<MaintenanceGate.Lease>()
        var pendingThrow: Throwable? = null
        val changed: Boolean
        synchronized(lock) {
            val batch = batches[batchId]
            if (batch != null) {
                val members = entries.values.filter { batchId in it.batchIds }
                val completedAllSucceeded = members.isNotEmpty() &&
                    members.all { it.state == TransferItemState.SUCCEEDED }
                if (!completedAllSucceeded) {
                    batch.cancelRequested = true
                }
                bumpBatchTickLocked()
            }
            closeBatchAdmissionLocked(batchId, BatchCloseReason.CANCELLED)
            val targets = entries.values.filter {
                batchId in it.batchIds &&
                    (it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING) &&
                    it.cancelReason == null
            }
            val exclusive = mutableListOf<Entry>()
            var detachedShared = false
            targets.forEach { entry ->
                val sharedEntry = entry.hasIndependentWaiter || entry.batchIds.any { it != batchId }
                if (sharedEntry) {
                    entry.batchIds.remove(batchId)
                    if (entry.batchId == batchId) entry.batchId = entry.batchIds.firstOrNull()
                    detachedShared = true
                } else {
                    exclusive += entry
                }
            }
            exclusive.forEach { entry ->
                cancelEntryLocked(entry, TransferCancelReason.USER, jobs, completions, leases)
            }
            exclusive.forEach { entry ->
                if (entry.state == TransferItemState.CANCELLED) releaseDependentsLocked(entry.id)
            }
            if (batch != null || exclusive.isNotEmpty() || detachedShared) {
                publishLocked()
            }
            if (exclusive.isNotEmpty() || detachedShared) {
                try {
                    syncWorkLeaseLocked()
                } catch (t: Throwable) {
                    pendingThrow = t
                }
            }
            changed = exclusive.isNotEmpty() || detachedShared
        }
        jobs.forEach { (job, key) ->
            pendingThrow = captureFailure(pendingThrow) { cancelRunningJob(job, key) }
        }
        completions.forEach { (entry, completion) ->
            pendingThrow = captureFailure(pendingThrow) { entry.result.complete(completion) }
        }
        leases.forEach { lease -> pendingThrow = captureFailure(pendingThrow) { lease.close() } }
        if (changed) pendingThrow = captureFailure(pendingThrow) { requestPump() }
        pendingThrow?.let { throw it }
        return changed
    }

    fun cancelAll(reason: TransferCancelReason = TransferCancelReason.USER) {
        val jobs = mutableListOf<Pair<Job, String>>()
        val completions = mutableListOf<Pair<Entry, Result<File>>>()
        val leases = mutableListOf<MaintenanceGate.Lease>()
        var pendingThrow: Throwable? = null
        synchronized(lock) {
            if (reason == TransferCancelReason.SYSTEM_TIMEOUT) {
                _notices.value = _notices.value + TransferNotice(
                    id = noticeIds.incrementAndGet(),
                    reason = reason
                )
            }
            batches.values.forEach { batch ->
                val members = entries.values.filter { batch.id in it.batchIds }
                val completedAllSucceeded = members.isNotEmpty() &&
                    members.all { it.state == TransferItemState.SUCCEEDED }
                if (!completedAllSucceeded) {
                    batch.cancelRequested = true
                }
                closeBatchAdmissionLocked(batch.id, BatchCloseReason.CANCELLED)
            }
            entries.values.forEach { entry ->
                entry.batchIds.forEach { batchId ->
                    if (!batches.containsKey(batchId)) {
                        closeBatchAdmissionLocked(batchId, BatchCloseReason.CANCELLED)
                    }
                }
            }
            entries.values.forEach { entry ->
                if (entry.state != TransferItemState.QUEUED && entry.state != TransferItemState.RUNNING) {
                    return@forEach
                }
                if (entry.cancelReason != null) return@forEach
                entry.cancelReason = reason
                if (entry.state == TransferItemState.QUEUED) {
                    scheduler.removeQueued(entry.id)
                    entry.state = TransferItemState.CANCELLED
                    entry.retryable = false
                    if (entry.completed.compareAndSet(false, true)) {
                        completions += entry to Result.failure(DownloadCancelledException(entry.attachment.key))
                    }
                    entry.lease?.let { leases += it }
                } else {
                    scheduler.removeActive(entry.id)
                    entry.job?.let { jobs += it to entry.attachment.key }
                }
            }
            bumpBatchTickLocked()
            publishLocked()
            try {
                syncWorkLeaseLocked()
            } catch (t: Throwable) {
                pendingThrow = t
            }
        }
        jobs.forEach { (job, key) ->
            pendingThrow = captureFailure(pendingThrow) { cancelRunningJob(job, key) }
        }
        completions.forEach { (entry, completion) ->
            pendingThrow = captureFailure(pendingThrow) { entry.result.complete(completion) }
        }
        leases.forEach { lease -> pendingThrow = captureFailure(pendingThrow) { lease.close() } }
        pendingThrow?.let { throw it }
    }

    fun retryItem(transferId: String): TransferHandle? {
        val sharedLease = maintenanceGate.tryAcquireShared() ?: return null
        var handle: TransferHandle? = null
        var pendingThrow: Throwable? = null
        synchronized(lock) {
            val entry = entries[transferId]
            if (entry == null || entry.state != TransferItemState.FAILED || !entry.retryable ||
                maintenanceDepth > 0 || maintenanceGate.isExclusiveHeld ||
                (keyMaintenanceDepth[entry.attachment.key] ?: 0) > 0
            ) {
                sharedLease.close()
                return null
            }
            val closedBatchIds = entry.batchIds.filter { isBatchAdmissionClosedLocked(it) }
            val retryBatchId = if (closedBatchIds.isNotEmpty()) {
                nextRetryBatchIdLocked(entry, closedBatchIds)
            } else {
                null
            }
            val snapshot = EntryStateSnapshot.capture(entry, batches, generatedRetryBatchId = retryBatchId)
            val retryResult = CompletableDeferred<Result<File>>()
            if (retryBatchId != null) {
                val baseBatch = closedBatchIds.firstNotNullOfOrNull { batches[it] }
                batches[retryBatchId] = BatchRecord(
                    id = retryBatchId,
                    label = baseBatch?.label ?: entry.displayName,
                    kind = baseBatch?.kind ?: entry.kind,
                    policySummary = baseBatch?.policySummary,
                    deferFinalization = false,
                    finalized = true,
                    cancelRequested = false,
                    admissionClosed = false
                )
                entry.batchId = retryBatchId
                entry.batchIds.clear()
                entry.batchIds.add(retryBatchId)
            }
            // Reuse the failed slot instead of adding a second row for the same logical target.
            entry.state = TransferItemState.QUEUED
            entry.completed.set(false)
            entry.result = retryResult
            entry.job = null
            entry.bytesDownloaded = 0L
            entry.bytesTotal = null
            entry.failureMessage = null
            entry.retryable = true
            entry.cancelReason = null
            entry.waitReason = null
            entry.waitRemainingMillis = 0L
            entry.dependsOn = null
            if (retryBatchId != null || entry.batchIds.isNotEmpty()) {
                entry.hasIndependentWaiter = false
            }
            entry.epoch = maintenanceEpoch
            entry.lease = sharedLease
            entry.batchIds.forEach { batchId ->
                batches[batchId]?.takeUnless { isBatchAdmissionClosedLocked(batchId) }?.cancelRequested = false
            }
            // Publish before the lease sync so a synchronous start callback sees the retry row
            // as QUEUED without a queue position, and can re-enter the coordinator consistently.
            publishLocked()
            try {
                syncWorkLeaseLocked(admitWork = true)
            } catch (t: Throwable) {
                pendingThrow = t
                val stillRetrying = entries[transferId] === entry &&
                    entry.state == TransferItemState.QUEUED &&
                    entry.cancelReason == null &&
                    entry.result === retryResult &&
                    entry.job == null &&
                    !entry.completed.get()
                if (stillRetrying) {
                    // A reentrant enqueue during the lease sync may have submitted the entry.
                    scheduler.removeQueued(transferId)
                    restoreEntrySnapshot(snapshot, entry, batches, entries)
                    retryResult.complete(Result.failure(t))
                    sharedLease.close()
                    publishLocked()
                } else when {
                    entries[transferId] !== entry -> {
                        sharedLease.close()
                        publishLocked()
                    }
                    entry.state == TransferItemState.RUNNING -> Unit
                    else -> {
                        sharedLease.close()
                        publishLocked()
                    }
                }
            }
            if (pendingThrow == null) {
                // Lease first, schedule second: only an entry still waiting here is submitted.
                if (entries[transferId] === entry &&
                    entry.state == TransferItemState.QUEUED &&
                    !entry.completed.get()
                ) {
                    scheduleEntryLocked(entry)
                    publishLocked()
                }
                ensureProgressCollector()
                handle = TransferHandle(entry.id, entry.attachment.key, entry.result, this)
            }
        }
        pendingThrow?.let { throw it }
        if (handle != null) requestPump()
        return handle
    }

    private fun nextRetryBatchIdLocked(entry: Entry, closedIds: List<String>): String {
        val base = entry.batchId ?: closedIds.first()
        while (true) {
            val candidate = "$base#g${nextBatchGeneration.incrementAndGet()}"
            if (!batches.containsKey(candidate) && !closedBatchTombstones.contains(candidate)) return candidate
        }
    }

    private fun restoreEntrySnapshot(
        snapshot: EntryStateSnapshot,
        entry: Entry,
        batches: MutableMap<String, BatchRecord>,
        entries: Map<String, Entry>
    ) {
        snapshot.restore(entry, batches)
        snapshot.generatedRetryBatchId?.let { generated ->
            val referenced = entries.values.any { generated in it.batchIds }
            if (!referenced && batches[generated]?.admissionClosed != true) {
                batches.remove(generated)
            }
        }
    }

    fun clearFinished() {
        synchronized(lock) {
            val activeBatches = batches.values.filter { batch ->
                val members = entries.values.filter { batch.id in it.batchIds }
                members.any { it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING } ||
                    (batch.deferFinalization && !batch.finalized && members.isNotEmpty())
            }.map { it.id }.toSet()
            val terminal = entries.values
                .filter { entry ->
                    (entry.state == TransferItemState.SUCCEEDED ||
                        entry.state == TransferItemState.FAILED ||
                        entry.state == TransferItemState.CANCELLED ||
                        entry.state == TransferItemState.SKIPPED) &&
                        entry.batchIds.none { it in activeBatches }
                }
                .map { it.id }
            terminal.forEach { entries.remove(it) }
            val emptyBatches = batches.values
                .filter { batch -> entries.values.none { batch.id in it.batchIds } }
                .map { it.id }
            emptyBatches.forEach { batches.remove(it) }
            if (emptyBatches.isNotEmpty()) bumpBatchTickLocked()
            publishLocked()
            syncWorkLeaseLocked()
        }
    }

    /**
     * Completes a coordinator batch whose owner deferred final publication until bounded LRU
     * eviction was known. Files evicted by that pass are reconciled from SUCCEEDED to SKIPPED so
     * queue rows and completion notices no longer claim they are offline.
     */
    fun finalizeBatch(batchId: String, evictedAttachmentKeys: Set<String>) {
        synchronized(lock) {
            val batch = batches[batchId] ?: return
            if (evictedAttachmentKeys.isNotEmpty()) {
                entries.values
                    .filter {
                        batchId in it.batchIds &&
                            it.attachment.key in evictedAttachmentKeys &&
                            it.state == TransferItemState.SUCCEEDED
                    }
                    .forEach {
                        it.state = TransferItemState.SKIPPED
                        it.failureMessage = null
                        it.retryable = false
                    }
            }
            batch.finalized = true
            closeBatchAdmissionLocked(batchId, BatchCloseReason.FINALIZED)
            publishLocked()
            syncWorkLeaseLocked()
        }
    }

    fun consumeNotice(id: Long): Boolean = synchronized(lock) {
        val pending = _notices.value
        val remaining = pending.filterNot { it.id == id }
        if (remaining.size == pending.size) {
            false
        } else {
            _notices.value = remaining
            true
        }
    }

    override suspend fun cancelAllForSystemTimeout() {
        cancelAll(TransferCancelReason.SYSTEM_TIMEOUT)
        withTimeoutOrNull(10_000L) {
            queue.first { !it.hasActiveWork }
        }
    }

    /** Read-only, lock-protected: true when no further enqueue may be admitted for [batchId]. */
    fun isBatchClosed(batchId: String): Boolean =
        synchronized(lock) { isBatchAdmissionClosedLocked(batchId) }

    /** Read-only, lock-protected: true when a batch waiter must stop waiting for [batchId]. */
    fun isBatchCancelled(batchId: String): Boolean =
        synchronized(lock) { isBatchAwaitCutLocked(batchId) }

    /** Read-only, lock-protected: true when [batchId] was first closed by a source failure (B-05-1). */
    fun isBatchClosedBySourceFailure(batchId: String): Boolean =
        synchronized(lock) { isBatchClosedBySourceFailureLocked(batchId) }

    private fun isBatchClosedBySourceFailureLocked(batchId: String): Boolean =
        batches[batchId]?.let { it.closeReason == BatchCloseReason.SOURCE_STOPPED }
            ?: (closedBatchTombstones[batchId] == BatchCloseReason.SOURCE_STOPPED)

    /** Suspends until [batchId] is cancelled or its record is absent; returns at once when already cut. */
    suspend fun awaitBatchCancelled(batchId: String) {
        if (synchronized(lock) { isBatchAwaitCutLocked(batchId) }) return
        combine(queue, batchPublishTick) { snapshot, _ ->
            val cutBySnapshot = snapshot.batches.firstOrNull { it.id == batchId }?.let { batchState ->
                batchState.state == TransferBatchState.CANCELLED
            } ?: true
            cutBySnapshot || synchronized(lock) { isBatchAwaitCutLocked(batchId) }
        }.first { it }
    }

    private fun closeBatchAdmissionLocked(batchId: String, reason: BatchCloseReason) {
        val live = batches[batchId]
        if (live != null) {
            live.admissionClosed = true
            if (live.closeReason == null) live.closeReason = reason
        }
        val existingReason = closedBatchTombstones.remove(batchId)
        closedBatchTombstones[batchId] = existingReason ?: live?.closeReason ?: reason
        while (closedBatchTombstones.size > MAX_CLOSED_BATCH_TOMBSTONES) {
            val oldest = closedBatchTombstones.keys.first()
            closedBatchTombstones.remove(oldest)
        }
        bumpBatchTickLocked()
    }

    private fun isBatchAdmissionClosedLocked(batchId: String): Boolean =
        batches[batchId]?.admissionClosed == true || closedBatchTombstones.containsKey(batchId)

    private fun isBatchAwaitCutLocked(batchId: String): Boolean =
        batches[batchId]?.let { it.cancelRequested } ?: true

    /** Must be called inside synchronized(lock) whenever a batch record is closed/removed/cancelled. */
    private fun bumpBatchTickLocked() {
        batchPublishTick.value = batchPublishTick.value + 1L
    }

    // -------------------------------------------------------------------------
    // TransferQuiescer + key maintenance
    // -------------------------------------------------------------------------

    override fun beginMaintenance(reason: TransferMaintenanceReason): TransferMaintenanceToken {
        val tokenId = maintenanceTokenIds.incrementAndGet()
        synchronized(lock) {
            maintenanceDepth++
            maintenanceTokens += tokenId to reason
            maintenanceEpoch++
            publishLocked()
        }
        return object : TransferMaintenanceToken {
            private val closed = AtomicBoolean(false)
            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                synchronized(lock) {
                    val index = maintenanceTokens.indexOfFirst { it.first == tokenId }
                    if (index >= 0) maintenanceTokens.removeAt(index)
                    if (maintenanceDepth > 0) maintenanceDepth--
                    publishLocked()
                }
                requestPump()
            }
        }
    }

    /** Key-level maintenance: rejects new work for the key and cancels its queued/running items. */
    fun beginKeyMaintenance(attachmentKey: String): TransferMaintenanceToken {
        val jobs = mutableListOf<Pair<Job, String>>()
        val completions = mutableListOf<Pair<Entry, Result<File>>>()
        val leases = mutableListOf<MaintenanceGate.Lease>()
        var pendingThrow: Throwable? = null
        // Also close the file-service gate in the same operationLock that registers direct
        // operations, so a resolve/download path outside the coordinator cannot slip in during
        // the cache removal that follows.
        val keyQuiescer = runCatching { fileServiceProvider() as? KeyDownloadQuiescer }.getOrNull()
        runCatching { keyQuiescer?.beginKeyClear(attachmentKey) }
        synchronized(lock) {
            keyMaintenanceDepth[attachmentKey] = (keyMaintenanceDepth[attachmentKey] ?: 0) + 1
            entries.values
                .filter { it.attachment.key == attachmentKey && (it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING) }
                .forEach { entry ->
                    entry.cancelReason = TransferCancelReason.REMOVE_ATTACHMENT
                    if (entry.state == TransferItemState.QUEUED) {
                        scheduler.removeQueued(entry.id)
                        entry.state = TransferItemState.CANCELLED
                        entry.retryable = false
                        if (entry.completed.compareAndSet(false, true)) {
                            completions += entry to Result.failure(DownloadCancelledException(attachmentKey))
                        }
                        entry.lease?.let { leases += it }
                    } else {
                        scheduler.removeActive(entry.id)
                        entry.job?.let { jobs += it to attachmentKey }
                    }
                }
            publishLocked()
            try {
                syncWorkLeaseLocked()
            } catch (t: Throwable) {
                pendingThrow = t
            }
            if (pendingThrow != null) {
                // The caller never receives the token, so the key gate must not stay armed.
                val depth = (keyMaintenanceDepth[attachmentKey] ?: 1) - 1
                if (depth <= 0) {
                    keyMaintenanceDepth.remove(attachmentKey)
                } else {
                    keyMaintenanceDepth[attachmentKey] = depth
                }
                publishLocked()
            }
        }
        if (pendingThrow != null) runCatching { keyQuiescer?.endKeyClear(attachmentKey) }
        jobs.forEach { (job, key) ->
            pendingThrow = captureFailure(pendingThrow) { cancelRunningJob(job, key) }
        }
        completions.forEach { (entry, completion) ->
            pendingThrow = captureFailure(pendingThrow) { entry.result.complete(completion) }
        }
        leases.forEach { lease -> pendingThrow = captureFailure(pendingThrow) { lease.close() } }
        pendingThrow?.let { throw it }
        return object : TransferMaintenanceToken {
            private val closed = AtomicBoolean(false)
            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                runCatching { keyQuiescer?.endKeyClear(attachmentKey) }
                synchronized(lock) {
                    val depth = (keyMaintenanceDepth[attachmentKey] ?: 1) - 1
                    if (depth <= 0) keyMaintenanceDepth.remove(attachmentKey) else keyMaintenanceDepth[attachmentKey] = depth
                }
                requestPump()
            }
        }
    }

    override suspend fun cancelAllAndAwait(timeoutMillis: Long): Boolean {
        val reason = synchronized(lock) { currentCancelReasonLocked() }
        cancelAll(reason)
        val idle = withTimeoutOrNull(timeoutMillis) {
            queue.first { it.activeCount == 0 && it.queuedCount == 0 }
            true
        } ?: false
        val clearQueue = synchronized(lock) { shouldClearQueueForMaintenanceLocked() }
        if (clearQueue) {
            clearQueueForMaintenance()
        }
        return idle
    }

    override suspend fun awaitIdle(timeoutMillis: Long): Boolean =
        withTimeoutOrNull(timeoutMillis) {
            queue.first { it.activeCount == 0 && it.queuedCount == 0 }
            true
        } ?: false

    // -------------------------------------------------------------------------
    // Internal scheduling / execution
    // -------------------------------------------------------------------------

    private fun requestPump() {
        val jobsToStart = mutableListOf<Job>()
        var pendingThrow: Throwable? = null
        synchronized(lock) {
            if (maintenanceDepth > 0 || maintenanceGate.isExclusiveHeld) return
            while (true) {
                val next = scheduler.startNext() ?: break
                val entry = entries[next.request.id]
                if (entry == null || entry.state != TransferItemState.QUEUED) {
                    scheduler.finish(next.request.id)
                    continue
                }
                entry.state = TransferItemState.RUNNING
                entry.waitReason = null
                val job = scope.launch(start = CoroutineStart.LAZY) { runItem(entry.id) }
                entry.job = job
                job.invokeOnCompletion { cause ->
                    // A job cancelled before its body starts must still settle the queue entry.
                    if (cause != null) {
                        completeItem(entry.id, Result.failure(cause))
                    }
                }
                jobsToStart += job
            }
            if (jobsToStart.isNotEmpty()) {
                publishLocked()
                try {
                    syncWorkLeaseLocked()
                } catch (t: Throwable) {
                    pendingThrow = t
                }
            }
        }
        jobsToStart.forEach { job -> runCatching { job.start() } }
        pendingThrow?.let { throw it }
    }

    private suspend fun runItem(id: String) {
        val snapshot = synchronized(lock) {
            val entry = entries[id] ?: return
            RunSnapshot(
                attachment = entry.attachment,
                redownload = entry.redownload,
                resolver = entry.resolver
            )
        }
        val result = try {
            snapshot.resolver?.invoke()
                ?: defaultResolve(snapshot.attachment, snapshot.redownload)
        } catch (c: CancellationException) {
            Result.failure(c)
        } catch (t: Throwable) {
            Result.failure(t)
        }
        completeItem(id, result)
    }

    private data class RunSnapshot(
        val attachment: AttachmentEntity,
        val redownload: Boolean,
        val resolver: (suspend () -> Result<File>)?
    )

    private suspend fun defaultResolve(
        attachment: AttachmentEntity,
        redownload: Boolean
    ): Result<File> {
        val service = fileServiceProvider()
            ?: return Result.failure(IllegalStateException("No PDF file service is available"))
        return if (redownload) {
            service.redownloadAttachment(attachment)
        } else {
            service.ensureCachedAttachment(attachment)
        }
    }

    private fun completeItem(id: String, result: Result<File>) {
        val completions = mutableListOf<Pair<Entry, Result<File>>>()
        val leases = mutableListOf<MaintenanceGate.Lease>()
        var pendingThrow: Throwable? = null
        synchronized(lock) {
            val entry = entries[id]
            if (entry == null) {
                // The maintenance clear already removed the entry; nothing visible may be written.
                return
            }
            if (!entry.completed.compareAndSet(false, true)) return
            scheduler.finish(id)
            entry.job = null
            val error = result.exceptionOrNull()
            val staleEpoch = entry.epoch != maintenanceEpoch
            val cancelled = staleEpoch ||
                entry.cancelReason != null ||
                error is CancellationException
            if (staleEpoch) {
                entry.state = TransferItemState.CANCELLED
                entry.failureMessage = null
                entry.retryable = false
                completions += entry to Result.failure(DownloadCancelledException(entry.attachment.key))
                entry.lease?.let { leases += it }
                releaseDependentsLocked(id)
                publishLocked()
                try {
                    syncWorkLeaseLocked()
                } catch (t: Throwable) {
                    pendingThrow = t
                }
                return@synchronized
            }
            when {
                cancelled -> {
                    entry.state = TransferItemState.CANCELLED
                    entry.failureMessage = null
                    entry.retryable = false
                    completions += entry to Result.failure(DownloadCancelledException(entry.attachment.key))
                }

                result.isSuccess -> {
                    entry.state = TransferItemState.SUCCEEDED
                    entry.failureMessage = null
                    entry.bytesTotal = entry.bytesTotal ?: result.getOrNull()?.length()
                    entry.bytesDownloaded = entry.bytesTotal ?: entry.bytesDownloaded
                    entry.retryable = false
                    completions += entry to result
                }

                else -> {
                    val actualError = error ?: IllegalStateException("Transfer failed without an error")
                    val skipped = actualError is PrefetchBudgetExceededException ||
                        actualError is LocalMirrorAttachmentMissingException
                    entry.state = if (skipped) TransferItemState.SKIPPED else TransferItemState.FAILED
                    entry.failureMessage = failureMessage(actualError)
                    entry.retryable = if (skipped) false else isRetryable(actualError)
                    val failure = result
                    completions += entry to failure
                    if (!skipped && isSourceStoppingFailure(actualError) && entry.batchIds.isNotEmpty()) {
                        entry.batchIds.forEach { closeBatchAdmissionLocked(it, BatchCloseReason.SOURCE_STOPPED) }
                        val skippedInBatch = mutableListOf<Entry>()
                        entries.values
                            .filter {
                                it.state == TransferItemState.QUEUED &&
                                    it.batchIds.any { batchId -> batchId in entry.batchIds }
                            }
                            .forEach { queued ->
                                scheduler.removeQueued(queued.id)
                                queued.state = TransferItemState.SKIPPED
                                queued.failureMessage = failureMessage(error)
                                queued.retryable = false
                                queued.cancelReason = null
                                skippedInBatch += queued
                                if (queued.completed.compareAndSet(false, true)) {
                                    completions += queued to Result.failure(
                                        TransferSourceStoppedException(
                                            queued.attachment.key,
                                            actualError
                                        )
                                    )
                                }
                                queued.lease?.let { leases += it }
                            }
                        skippedInBatch.forEach { skippedEntry ->
                            releaseDependentsLocked(skippedEntry.id)
                        }
                    }
                }
            }
            entry.lease?.let { leases += it }
            releaseDependentsLocked(id)
            publishLocked()
            try {
                syncWorkLeaseLocked()
            } catch (t: Throwable) {
                pendingThrow = t
            }
        }
        for (lease in leases) pendingThrow = captureFailure(pendingThrow) { lease.close() }
        for ((entry, completion) in completions) {
            pendingThrow = captureFailure(pendingThrow) { entry.result.complete(completion) }
        }
        pendingThrow = captureFailure(pendingThrow) { requestPump() }
        pendingThrow?.let { throw it }
    }

    /**
     * Hands [entry] to the scheduler and keeps its dependency in step with the answer. When
     * another live item already holds its attachment key the scheduler refuses it (`Existing`):
     * the entry then waits as that item's follower and is handed over again when the dependency
     * is released. Returns true when nothing blocks the entry: the scheduler took it, or it named
     * no other live entry to wait for.
     */
    private fun scheduleEntryLocked(entry: Entry): Boolean {
        val outcome = scheduler.submit(
            TransferScheduler.Request(
                id = entry.id,
                attachmentKey = entry.attachment.key,
                priority = entry.priority,
                kind = entry.kind,
                batchId = entry.batchId
            )
        )
        return when (outcome) {
            is TransferScheduler.SubmitOutcome.Added -> {
                entry.dependsOn = null
                true
            }
            is TransferScheduler.SubmitOutcome.Existing -> {
                val leader = entries[outcome.id]
                if (leader == null || leader.id == entry.id) {
                    // The scheduler named no other live entry in this map — at most the
                    // entry itself, which is queued and waits for nobody — so there is
                    // nothing to wait for.
                    entry.dependsOn = null
                    true
                } else {
                    entry.dependsOn = leader.id
                    // The scheduler has already moved the leader up; the leader's own priority
                    // follows, the way [enqueue] keeps it in step.
                    if (outcome.promoted && entry.priority.ordinal < leader.priority.ordinal) {
                        leader.priority = entry.priority
                    }
                    false
                }
            }
        }
    }

    /**
     * Followers queued behind [settledId] are handed to the scheduler again, each on its own. One
     * whose Key has another live entry waits behind that entry instead of being queued.
     */
    private fun releaseDependentsLocked(settledId: String) {
        entries.values
            .filter { it.dependsOn == settledId && it.state == TransferItemState.QUEUED }
            .forEach { follower -> scheduleEntryLocked(follower) }
    }

    private fun cancelRunningJob(job: Job, attachmentKey: String) {
        val service = runCatching { fileServiceProvider() }.getOrNull()
        val canceller = service as? ScopedDownloadCanceller
        if (canceller != null) {
            runCatching { canceller.cancelOperationsOwnedBy(job) }
        } else {
            runCatching { service?.cancelDownload(attachmentKey) }
        }
        job.cancel()
    }

    private fun clearQueueForMaintenance() {
        val completions = mutableListOf<Pair<Entry, Result<File>>>()
        val leases = mutableListOf<MaintenanceGate.Lease>()
        var pendingThrow: Throwable? = null
        synchronized(lock) {
            entries.values.forEach { entry ->
                if (!entry.completed.compareAndSet(false, true)) return@forEach
                entry.state = TransferItemState.CANCELLED
                entry.retryable = false
                completions += entry to Result.failure(DownloadCancelledException(entry.attachment.key))
                entry.lease?.let { leases += it }
            }
            entries.clear()
            batches.clear()
            scheduler.clearAll()
            closedBatchTombstones.clear()
            bumpBatchTickLocked()
            publishLocked()
            try {
                syncWorkLeaseLocked()
            } catch (t: Throwable) {
                pendingThrow = t
            }
        }
        for (lease in leases) pendingThrow = captureFailure(pendingThrow) { lease.close() }
        for ((entry, completion) in completions) {
            pendingThrow = captureFailure(pendingThrow) { entry.result.complete(completion) }
        }
        pendingThrow?.let { throw it }
    }

    private fun publishLocked() {
        val positions = scheduler.queuePositions()
        val items = entries.values.map { entry ->
            TransferItemSnapshot(
                id = entry.id,
                attachmentKey = entry.attachment.key,
                displayName = entry.displayName,
                kind = entry.kind,
                priority = entry.priority,
                state = entry.state,
                queuePosition = if (entry.state == TransferItemState.QUEUED) positions[entry.id] else null,
                bytesDownloaded = entry.bytesDownloaded,
                bytesTotal = entry.bytesTotal,
                failureMessage = entry.failureMessage,
                retryable = entry.retryable,
                batchId = entry.batchId ?: entry.batchIds.firstOrNull(),
                batchIds = entry.batchIds.toSet(),
                waitReason = entry.waitReason,
                waitRemainingMillis = entry.waitRemainingMillis
            )
        }
        val batchSnapshots = batches.values.map { batch ->
            val batchEntries = entries.values.filter { batch.id in it.batchIds }
            val completed = batchEntries.count { it.state == TransferItemState.SUCCEEDED }
            val failed = batchEntries.count { it.state == TransferItemState.FAILED }
            val skipped = batchEntries.count { it.state == TransferItemState.SKIPPED }
            val cancelled = batchEntries.count { it.state == TransferItemState.CANCELLED }
            val allTerminal = batchEntries.isNotEmpty() && batchEntries.all {
                it.state == TransferItemState.SUCCEEDED ||
                    it.state == TransferItemState.FAILED ||
                    it.state == TransferItemState.CANCELLED ||
                    it.state == TransferItemState.SKIPPED
            }
            val state = when {
                batch.cancelRequested && (batchEntries.isEmpty() || allTerminal) ->
                    TransferBatchState.CANCELLED
                batchEntries.isEmpty() && batch.admissionClosed -> TransferBatchState.COMPLETED_WITH_FAILURES
                batchEntries.isEmpty() -> TransferBatchState.PLANNING
                !allTerminal -> TransferBatchState.RUNNING
                batch.deferFinalization && !batch.finalized -> TransferBatchState.RUNNING
                cancelled > 0 && cancelled == batchEntries.size -> TransferBatchState.CANCELLED
                failed + skipped > 0 -> TransferBatchState.COMPLETED_WITH_FAILURES
                cancelled > 0 -> TransferBatchState.CANCELLED
                else -> TransferBatchState.COMPLETED
            }
            TransferBatchSnapshot(
                id = batch.id,
                label = batch.label,
                kind = batch.kind,
                state = state,
                completedCount = completed,
                failedCount = failed,
                skippedCount = skipped,
                totalCount = batchEntries.size,
                policySummary = batch.policySummary
            )
        }
        _queue.value = TransferQueueSnapshot(
            items = items,
            batches = batchSnapshots,
            activeCount = items.count { it.state == TransferItemState.RUNNING },
            queuedCount = items.count { it.state == TransferItemState.QUEUED },
            failedCount = items.count { it.state == TransferItemState.FAILED },
            maintenanceEpoch = maintenanceEpoch
        )
    }

    private fun syncWorkLeaseLocked(admitWork: Boolean = false) {
        val hasWork = foregroundReservations > 0 || entries.values.any {
            it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
        }
        if (hasWork) {
            val snap = workTracker.snapshot.value
            // The tracker forgot our intent (for example a system timeout): only a fresh
            // admission re-registers, so settlement events do not re-open that window.
            val intentLost = transferLeaseOutstanding && !snap.transferActive && !snap.foregroundServicePending
            if (admitWork && intentLost) {
                transferLeaseRegistered = false
                transferLeaseOutstanding = false
            }
            when {
                !transferLeaseRegistered && !transferLeaseOutstanding -> registerTransferLeaseLocked()
                !transferLeaseRegistered -> if (admitWork) registerTransferLeaseLocked()
                admitWork && snap.foregroundServicePending -> retryTransferLeaseLocked()
            }
        } else if (transferLeaseRegistered || transferLeaseOutstanding) {
            transferLeaseRegistered = false
            transferLeaseOutstanding = false
            workTracker.endTransfers()
        }
    }

    private fun registerTransferLeaseLocked() {
        val wasOutstanding = transferLeaseOutstanding
        transferLeaseRegistered = true
        transferLeaseOutstanding = true
        try {
            workTracker.beginTransfers()
        } catch (t: Throwable) {
            transferLeaseRegistered = false
            transferLeaseOutstanding = wasOutstanding && workTracker.snapshot.value.transferActive
            throw t
        }
        if (workTracker.snapshot.value.foregroundServicePending) transferLeaseRegistered = false
    }

    private fun retryTransferLeaseLocked() {
        // The tracker intent is already active; a CE/Error propagates without rolling it back.
        workTracker.beginTransfers()
        if (workTracker.snapshot.value.foregroundServicePending) transferLeaseRegistered = false
    }

    /**
     * Runs one lock-external settlement step after a locked syncWorkLeaseLocked failure. Keeps the
     * first Throwable (lease failure or a cleanup step's own failure) and lets every remaining step
     * run; the first failure is rethrown as-is by the caller after the last step.
     */
    private inline fun captureFailure(current: Throwable?, step: () -> Unit): Throwable? =
        try {
            step()
            current
        } catch (t: Throwable) {
            current ?: t
        }

    private fun currentCancelReasonLocked(): TransferCancelReason {
        val reason = maintenanceTokens.lastOrNull()?.second ?: return TransferCancelReason.USER
        return when (reason) {
            TransferMaintenanceReason.CLEAR_ALL -> TransferCancelReason.CLEAR_ALL
            TransferMaintenanceReason.ACCOUNT_SWITCH -> TransferCancelReason.ACCOUNT_SWITCH
            TransferMaintenanceReason.CLEAR_PDF_CACHE -> TransferCancelReason.CLEAR_PDF_CACHE
            TransferMaintenanceReason.REMOVE_ATTACHMENT -> TransferCancelReason.REMOVE_ATTACHMENT
            TransferMaintenanceReason.CONFIG_BACKUP -> TransferCancelReason.MAINTENANCE
        }
    }

    private fun shouldClearQueueForMaintenanceLocked(): Boolean =
        maintenanceDepth > 0 && maintenanceTokens.any { (_, reason) ->
            reason == TransferMaintenanceReason.CLEAR_ALL ||
                reason == TransferMaintenanceReason.ACCOUNT_SWITCH ||
                reason == TransferMaintenanceReason.CLEAR_PDF_CACHE ||
                reason == TransferMaintenanceReason.CONFIG_BACKUP
        }

    private fun ensureProgressCollector() {
        if (!progressCollectorStarted.compareAndSet(false, true)) return
        val service = runCatching { fileServiceProvider() }.getOrNull()
        if (service == null) {
            progressCollectorStarted.set(false)
            return
        }
        scope.launch {
            runCatching {
                service.downloadStates.collect { states -> updateDownloadStates(states) }
            }.onFailure { SafeCrashRecorder.recordNonFatal("transfer_progress", it) }
        }
        val waitSource = service as? DownloadWaitNoticeSource
        if (waitSource != null) {
            scope.launch {
                runCatching {
                    waitSource.downloadWaitNotices.collect { notices -> updateWaitNotices(notices) }
                }.onFailure { SafeCrashRecorder.recordNonFatal("transfer_wait_notices", it) }
            }
        }
    }

    private fun updateDownloadStates(states: Map<String, DownloadState>) {
        synchronized(lock) {
            var changed = false
            entries.values.forEach { entry ->
                if (entry.state != TransferItemState.RUNNING) return@forEach
                when (val state = states[entry.attachment.key]) {
                    is DownloadState.Downloading -> {
                        val total = state.totalBytes.takeIf { it > 0L }
                        if (entry.bytesDownloaded != state.bytesRead || entry.bytesTotal != total) {
                            entry.bytesDownloaded = state.bytesRead
                            entry.bytesTotal = total
                            changed = true
                        }
                    }
                    else -> Unit
                }
            }
            if (changed) publishLocked()
        }
    }

    private fun updateWaitNotices(notices: Map<String, io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice>) {
        synchronized(lock) {
            var changed = false
            entries.values.forEach { entry ->
                if (entry.state != TransferItemState.RUNNING) return@forEach
                val notice = notices[entry.attachment.key]
                val reason = notice?.reason?.name
                val remaining = notice?.remainingMillis ?: 0L
                if (entry.waitReason != reason || entry.waitRemainingMillis != remaining) {
                    entry.waitReason = reason
                    entry.waitRemainingMillis = remaining
                    changed = true
                }
            }
            if (changed) publishLocked()
        }
    }

    private fun rejectedHandle(
        attachmentKey: String,
        error: Throwable,
        rejectedBySourceFailureClose: Boolean = false
    ): TransferHandle {
        val deferred = CompletableDeferred<Result<File>>()
        deferred.complete(Result.failure(error))
        return TransferHandle(
            transferId = "rejected-${nextId.incrementAndGet()}",
            attachmentKey = attachmentKey,
            result = deferred,
            coordinator = this,
            rejectedBySourceFailureClose = rejectedBySourceFailureClose
        )
    }

    private fun failureMessage(error: Throwable?): String? {
        if (error == null) return null
        return error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    }

    private fun isRetryable(error: Throwable?): Boolean = error != null &&
        error !is OneDriveAuthException &&
        error !is LocalMirrorPermissionRevokedException &&
        error !is LocalMirrorUnavailableException

    private fun isSourceStoppingFailure(error: Throwable?): Boolean = error is OneDriveAuthException ||
        error is LocalMirrorPermissionRevokedException ||
        error is LocalMirrorUnavailableException

    private fun defaultPriority(kind: TransferKind): TransferPriority = when (kind) {
        TransferKind.READER_OPEN,
        TransferKind.REDOWNLOAD,
        TransferKind.EXTERNAL_OPEN -> TransferPriority.INTERACTIVE
        TransferKind.TRANSLATION_BATCH -> TransferPriority.USER_BATCH
        TransferKind.COLLECTION_PREFETCH -> TransferPriority.PREFETCH
    }
}

/** A skipped batch item after an auth/permission failure; never retried automatically. */
class TransferSourceStoppedException(
    attachmentKey: String,
    val causeError: Throwable
) : IllegalStateException("Transfer skipped after source failure for attachment $attachmentKey", causeError)
