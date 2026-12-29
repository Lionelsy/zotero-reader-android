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
        var lease: MaintenanceGate.Lease?,
        var retryResolverFactory: TransferRetryResolverFactory? = null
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
        var terminalSeq: Long = 0L
        var snapshot: TransferItemSnapshot? = null
        var snapshotDirty: Boolean = true
        var progressGateInitialized: Boolean = false
        var progressLastObservedBytesRead: Long = -1L
        var progressLastObservedTotalBytes: Long = Long.MIN_VALUE
        var waitGateInitialized: Boolean = false
        var waitLastObservedReason: String? = null
        var waitLastObservedRemaining: Long = -1L
    }

    private enum class BatchCloseReason { CANCELLED, FINALIZED, SOURCE_STOPPED }

    private class BatchRecord(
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
    ) {
        var totalCount = 0; var completedCount = 0; var failedCount = 0
        var skippedCount = 0; var cancelledCount = 0
        val trimmedTerminalCounts: MutableMap<TransferItemState, Int> = HashMap()
        val trimmedSucceededKeys: MutableMap<String, Int> = HashMap()
        val liveMemberCount: Int get() = (totalCount - completedCount - failedCount - skippedCount - cancelledCount).coerceAtLeast(0)
        fun addMember(state: TransferItemState) { totalCount++; adjust(state, +1) }
        fun removeMember(state: TransferItemState) { if (totalCount > 0) totalCount--; adjust(state, -1) }
        fun changeMemberState(from: TransferItemState, to: TransferItemState) { if (from != to) { adjust(from, -1); adjust(to, +1) } }
        private fun adjust(state: TransferItemState, d: Int) {
            when (state) {
                TransferItemState.SUCCEEDED -> completedCount = (completedCount + d).coerceAtLeast(0)
                TransferItemState.FAILED -> failedCount = (failedCount + d).coerceAtLeast(0)
                TransferItemState.SKIPPED -> skippedCount = (skippedCount + d).coerceAtLeast(0)
                TransferItemState.CANCELLED -> cancelledCount = (cancelledCount + d).coerceAtLeast(0)
                else -> Unit
            }
        }
        fun recordTrimmedTerminal(attachmentKey: String, state: TransferItemState) {
            trimmedTerminalCounts[state] = (trimmedTerminalCounts[state] ?: 0) + 1
            if (state == TransferItemState.SUCCEEDED) trimmedSucceededKeys[attachmentKey] = (trimmedSucceededKeys[attachmentKey] ?: 0) + 1
        }
        fun reclassifyTrimmedSucceededToSkipped(attachmentKey: String) {
            val remaining = (trimmedSucceededKeys[attachmentKey] ?: 0) - 1
            if (remaining > 0) trimmedSucceededKeys[attachmentKey] = remaining else trimmedSucceededKeys.remove(attachmentKey)
            completedCount = (completedCount - 1).coerceAtLeast(0); skippedCount++
            val old = (trimmedTerminalCounts[TransferItemState.SUCCEEDED] ?: 0) - 1
            if (old > 0) trimmedTerminalCounts[TransferItemState.SUCCEEDED] = old else trimmedTerminalCounts.remove(TransferItemState.SUCCEEDED)
            trimmedTerminalCounts[TransferItemState.SKIPPED] = (trimmedTerminalCounts[TransferItemState.SKIPPED] ?: 0) + 1
        }
    }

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
        val resolver: (suspend () -> Result<File>)?,
        val retryResolverFactory: TransferRetryResolverFactory?,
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
                resolver = entry.resolver,
                retryResolverFactory = entry.retryResolverFactory,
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
            entry.resolver = resolver
            entry.retryResolverFactory = retryResolverFactory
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
    private val entriesByKey = HashMap<String, LinkedHashSet<String>>()   // key -> ids（插入序，含终态）
    private val dependentsByLeader = HashMap<String, LinkedHashSet<String>>()
    private val terminalOrder = ArrayDeque<Pair<String, Long>>()
    private var nextTerminalSeq = 0L
    // QUEUED/RUNNING = 存活数；终态 = tracked 逻辑计数（含已裁剪但未 clearFinished 的条目）；裁剪不改此数组。
    private val stateCounts = IntArray(TransferItemState.values().size)
    private var retainedTerminalCount = 0
    private val trimmedSingleTerminalCounts = HashMap<TransferItemState, Int>()
    private var queuePositionsValid = false
    private var queuePositionsCache: Map<String, Int> = emptyMap()
    private var publishScopeCount = 0
    private val publishScopeThreadDepths = HashMap<Thread, Int>()
    private var publishScopeWindowMillis = TRANSFER_PUBLISH_WINDOW_MILLIS
    private var pendingPublish = false
    private var lastPublishAtMs: Long? = null
    private var lastStatesPublishAtMs: Long? = null
    private var lastWaitsPublishAtMs: Long? = null
    private var publishMetrics = QueuePublishMetrics()

    /** 测试可注入虚拟时钟（毫秒），锁内只读；默认单调纳秒换算。 */
    @Volatile
    internal var publishClock: () -> Long = { System.nanoTime() / 1_000_000L }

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
            val rec = BatchRecord(
                id = batchId,
                label = label,
                kind = kind,
                policySummary = policySummary,
                deferFinalization = deferFinalization,
                finalized = !deferFinalization
            )
            batches[batchId] = rec
            entries.values.filter { batchId in it.batchIds }.forEach { rec.addMember(it.state) }
            publishApiLocked()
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
        resolver: (suspend () -> Result<File>)? = null,
        retryResolverFactory: TransferRetryResolverFactory? = null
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
            val existing = entryIdsForAttachmentKeyLocked(normalizedKey).mapNotNull { entries[it] }.firstOrNull {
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
                        lease = sharedLease,
                        retryResolverFactory = retryResolverFactory
                    )
                    follow.hasIndependentWaiter = independentCaller
                    setDependsOnLocked(follow, existing.id)
                    val previouslyKnownBatch = batchId != null && batches.containsKey(batchId)
                    ensureBatchLocked(batchId, attachment, kind)
                    indexEntryLocked(follow)
                    added = true
                    // Secure the foreground lease before the entry can ever reach the scheduler;
                    // a failure rolls the new entry back without touching the scheduler.
                    try {
                        syncWorkLeaseLocked(admitWork = true)
                    } catch (t: Throwable) {
                        pendingThrow = t
                        rollbackNewEntryLocked(follow, batchId, previouslyKnownBatch, t)
                    }
                    if (pendingThrow == null) {
                        publishIfPendingApiLocked()
                        existingHandle = TransferHandle(id, normalizedKey, follow.result, this)
                    }
                    return@synchronized
                }
                var changed = false
                var schedulerChanged = false
                if (batchId != null && existing.batchIds.add(batchId)) {
                    if (existing.batchId == null) existing.batchId = batchId
                    batches[batchId]?.addMember(existing.state)
                    markEntryDirtyLocked(existing)
                    changed = true
                    schedulerChanged = true
                }
                if (independentCaller && !existing.hasIndependentWaiter) {
                    existing.hasIndependentWaiter = true
                    markEntryDirtyLocked(existing)
                    changed = true
                }
                if (priority.ordinal < existing.priority.ordinal) {
                    existing.priority = priority
                    markEntryDirtyLocked(existing)
                    promotedExisting = true
                    changed = true
                    schedulerChanged = true
                }
                val wasWaiting = existing.dependsOn != null
                if (interactiveConflict && existing.state == TransferItemState.QUEUED) {
                    existing.kind = kind
                    markEntryDirtyLocked(existing)
                    existing.redownload = redownload
                    markEntryDirtyLocked(existing)
                    existing.resolver = resolver
                    existing.retryResolverFactory = retryResolverFactory
                    markEntryDirtyLocked(existing)
                    if (independentCaller) {
                        existing.hasIndependentWaiter = true
                        markEntryDirtyLocked(existing)
                    }
                    scheduler.removeQueued(existing.id)
                    markQueueOrderDirtyLocked()
                    followerAdmitted = scheduleEntryLocked(existing) && wasWaiting
                    changed = true
                } else if (schedulerChanged && existing.state == TransferItemState.QUEUED) {
                    scheduler.removeQueued(existing.id)
                    markQueueOrderDirtyLocked()
                    followerAdmitted = scheduleEntryLocked(existing) && wasWaiting
                }
                if (changed) publishIfPendingApiLocked()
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
                lease = sharedLease,
                retryResolverFactory = retryResolverFactory
            )
            entry.hasIndependentWaiter = independentCaller
            val previouslyKnownBatch = batchId != null && batches.containsKey(batchId)
            ensureBatchLocked(batchId, attachment, kind)
            indexEntryLocked(entry)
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
                    publishApiLocked()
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
        val rec = BatchRecord(
            id = batchId,
            label = attachment.title.ifBlank { attachment.filename.ifBlank { batchId } },
            kind = kind,
            policySummary = null
        )
        batches[batchId] = rec
        entries.values.filter { batchId in it.batchIds }.forEach { rec.addMember(it.state) }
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
            removeEntryLocked(entry, RemovalMode.ROLLBACK)
            scheduler.removeQueued(entry.id)
            markQueueOrderDirtyLocked()
            if (createdBatchId != null && !previouslyKnownBatch && batches[createdBatchId]?.totalCount == 0) {
                batches.remove(createdBatchId)
            }
            entry.completed.set(true)
            // A reentrant enqueue may have joined this entry; settle its waiter with the failure
            // instead of leaving it suspended forever. Without a reentrant join nobody holds it.
            entry.result.complete(Result.failure(failure))
            entry.lease?.close()
            entry.lease = null
            publishApiLocked(force = true)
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
            publishApiLocked(force = true)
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
            markQueueOrderDirtyLocked()
            setStateLocked(entry, TransferItemState.CANCELLED)
            entry.failureMessage = null
            entry.retryable = false
            markEntryDirtyLocked(entry)
            if (entry.completed.compareAndSet(false, true)) {
                completions += entry to Result.failure(DownloadCancelledException(entry.attachment.key))
            }
            entry.lease?.let { leases += it }
            settleResolverForStateLocked(entry)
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
            entryIdsForAttachmentKeyLocked(attachmentKey)
                .mapNotNull { entries[it] }
                .filter { it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING }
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
                val completedAllSucceeded = batch.totalCount > 0 && batch.completedCount == batch.totalCount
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
                    batches[batchId]?.removeMember(entry.state)
                    markEntryDirtyLocked(entry)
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
                publishApiLocked(force = true)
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
                val completedAllSucceeded = batch.totalCount > 0 && batch.completedCount == batch.totalCount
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
            val cancelledQueuedIds = mutableListOf<String>()
            entries.values.forEach { entry ->
                if (entry.state != TransferItemState.QUEUED && entry.state != TransferItemState.RUNNING) {
                    return@forEach
                }
                if (entry.cancelReason != null) return@forEach
                entry.cancelReason = reason
                if (entry.state == TransferItemState.QUEUED) {
                    scheduler.removeQueued(entry.id)
                    markQueueOrderDirtyLocked()
                    setStateLocked(entry, TransferItemState.CANCELLED)
                    entry.retryable = false
                    markEntryDirtyLocked(entry)
                    if (entry.completed.compareAndSet(false, true)) {
                        completions += entry to Result.failure(DownloadCancelledException(entry.attachment.key))
                    }
                    entry.lease?.let { leases += it }
                    settleResolverForStateLocked(entry)
                    cancelledQueuedIds += entry.id
                } else {
                    scheduler.removeActive(entry.id)
                    entry.job?.let { jobs += it to entry.attachment.key }
                }
            }
            cancelledQueuedIds.forEach { releaseDependentsLocked(it) }
            bumpBatchTickLocked()
            publishApiLocked(force = true)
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
                val b = closedBatchIds.firstNotNullOfOrNull { batches[it] }
                batches[retryBatchId] = BatchRecord(
                    id = retryBatchId,
                    label = b?.label ?: entry.displayName,
                    kind = b?.kind ?: entry.kind,
                    policySummary = b?.policySummary,
                    deferFinalization = false,
                    finalized = true
                )
            }
            setDependsOnLocked(entry, null)
            detachCountersLocked(entry)
            if (retryBatchId != null) {
                entry.batchId = retryBatchId
                entry.batchIds.clear()
                entry.batchIds.add(retryBatchId)
            }
            // Reuse the failed slot instead of adding a second row for the same logical target.
            entry.state = TransferItemState.QUEUED
            addAttachedCountersLocked(entry)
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
            entry.progressGateInitialized = false
            entry.progressLastObservedBytesRead = -1L
            entry.progressLastObservedTotalBytes = Long.MIN_VALUE
            entry.waitGateInitialized = false
            entry.waitLastObservedReason = null
            entry.waitLastObservedRemaining = -1L
            if (retryBatchId != null || entry.batchIds.isNotEmpty()) {
                entry.hasIndependentWaiter = false
            }
            entry.epoch = maintenanceEpoch
            entry.lease = sharedLease
            entry.batchIds.forEach { batchId ->
                batches[batchId]?.takeUnless { isBatchAdmissionClosedLocked(batchId) }?.cancelRequested = false
            }
            if (entry.resolver == null) {
                entry.resolver = runCatching { entry.retryResolverFactory?.create(entry.attachment) }.getOrNull()
            }
            // Publish before the lease sync so a synchronous start callback sees the retry row
            // as QUEUED without a queue position, and can re-enter the coordinator consistently.
            markEntryDirtyLocked(entry)
            publishApiLocked()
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
                    markQueueOrderDirtyLocked()
                    if (entry.resolver != null && entry.resolver !== snapshot.resolver) releaseResolverLocked(entry)
                    restoreEntrySnapshotLocked(snapshot, entry, batches)
                    retryResult.complete(Result.failure(t))
                    sharedLease.close()
                    publishApiLocked(force = true)
                } else when {
                    entries[transferId] !== entry -> {
                        sharedLease.close()
                        publishApiLocked(force = true)
                    }
                    entry.state == TransferItemState.RUNNING -> Unit
                    else -> {
                        sharedLease.close()
                        publishApiLocked(force = true)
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
                    publishApiLocked()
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

    fun clearFinished() {
        synchronized(lock) {
            val activeBatches = batches.values.filter { it.liveMemberCount > 0 || (it.deferFinalization && !it.finalized && it.totalCount > 0) }.map { it.id }.toSet()
            entries.values.filter { it.state.isTerminal() && it.batchIds.none { id -> id in activeBatches } }.map { it.id }
                .forEach { id -> entries[id]?.let { removeEntryLocked(it, RemovalMode.FORGOTTEN) } }
            val removedBatches = batches.values.filter { it.id !in activeBatches }.map { it.id }
            removedBatches.forEach { id -> batches[id]?.trimmedTerminalCounts?.forEach { (s, c) -> stateCounts[s.ordinal] = (stateCounts[s.ordinal] - c).coerceAtLeast(0) }; batches.remove(id) }
            trimmedSingleTerminalCounts.forEach { (s, c) -> stateCounts[s.ordinal] = (stateCounts[s.ordinal] - c).coerceAtLeast(0) }; trimmedSingleTerminalCounts.clear()
            rebuildTerminalOrderLocked(); if (removedBatches.isNotEmpty()) bumpBatchTickLocked()
            publishApiLocked(force = true); syncWorkLeaseLocked()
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
                        setStateLocked(it, TransferItemState.SKIPPED)
                        it.failureMessage = null
                        it.retryable = false
                        markEntryDirtyLocked(it)
                    }
                evictedAttachmentKeys.forEach { key ->
                    repeat(batch.trimmedSucceededKeys[key] ?: 0) {
                        batch.reclassifyTrimmedSucceededToSkipped(key)
                        stateCounts[TransferItemState.SUCCEEDED.ordinal]--
                        stateCounts[TransferItemState.SKIPPED.ordinal]++
                    }
                }
            }
            batch.finalized = true
            closeBatchAdmissionLocked(batchId, BatchCloseReason.FINALIZED)
            publishApiLocked(force = true)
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

    private enum class RemovalMode { ROLLBACK, TRIMMED, FORGOTTEN }
    private fun TransferItemState.isLive(): Boolean = this == TransferItemState.QUEUED || this == TransferItemState.RUNNING
    private fun TransferItemState.isTerminal(): Boolean = !isLive()
    private fun markEntryDirtyLocked(entry: Entry) { entry.snapshotDirty = true; pendingPublish = true }
    private fun markQueueOrderDirtyLocked() { queuePositionsValid = false }
    private fun incrementStateLocked(state: TransferItemState) { stateCounts[state.ordinal]++ }
    private fun decrementStateLocked(state: TransferItemState) { stateCounts[state.ordinal] = (stateCounts[state.ordinal] - 1).coerceAtLeast(0) }
    private fun addTerminalStateLocked(entry: Entry) { retainedTerminalCount++; entry.terminalSeq = ++nextTerminalSeq; terminalOrder.addLast(entry.id to entry.terminalSeq) }
    /** 全量状态迁移唯一入口：stateCounts、terminalOrder、批次计数、脏标记。 */
    private fun setStateLocked(entry: Entry, newState: TransferItemState) {
        val old = entry.state
        if (old == newState) return
        decrementStateLocked(old); incrementStateLocked(newState)
        if (!old.isTerminal() && newState.isTerminal()) addTerminalStateLocked(entry)
        else if (old.isTerminal() && !newState.isTerminal()) retainedTerminalCount = (retainedTerminalCount - 1).coerceAtLeast(0)
        entry.state = newState
        entry.batchIds.forEach { batches[it]?.changeMemberState(old, newState) }
        markEntryDirtyLocked(entry)
        if (newState == TransferItemState.QUEUED || old == TransferItemState.QUEUED) markQueueOrderDirtyLocked()
    }
    private fun addAttachedCountersLocked(entry: Entry) {
        incrementStateLocked(entry.state)
        if (entry.state.isTerminal()) addTerminalStateLocked(entry)
        entry.batchIds.forEach { batches[it]?.addMember(entry.state) }
        entry.snapshotDirty = true; pendingPublish = true
    }
    private fun detachCountersLocked(entry: Entry) {
        decrementStateLocked(entry.state)
        if (entry.state.isTerminal()) retainedTerminalCount = (retainedTerminalCount - 1).coerceAtLeast(0)
        entry.batchIds.forEach { batches[it]?.removeMember(entry.state) }
    }
    private fun indexEntryLocked(entry: Entry) { entries[entry.id] = entry; entriesByKey.getOrPut(entry.attachment.key) { LinkedHashSet() }.add(entry.id); addAttachedCountersLocked(entry) }
    private fun unindexEntryLocked(entry: Entry) {
        entries.remove(entry.id); entriesByKey[entry.attachment.key]?.let { ids -> ids.remove(entry.id); if (ids.isEmpty()) entriesByKey.remove(entry.attachment.key) }; dependentsByLeader.remove(entry.id)
    }
    private fun entryIdsForAttachmentKeyLocked(key: String): List<String> = entriesByKey[key]?.toList() ?: emptyList()
    private fun setDependsOnLocked(entry: Entry, newLeader: String?) {
        val oldLeader = entry.dependsOn
        if (oldLeader == newLeader) return
        if (oldLeader != null) dependentsByLeader[oldLeader]?.let { it.remove(entry.id); if (it.isEmpty()) dependentsByLeader.remove(oldLeader) }
        entry.dependsOn = newLeader
        if (newLeader != null) dependentsByLeader.getOrPut(newLeader) { LinkedHashSet() }.add(entry.id)
        markEntryDirtyLocked(entry)
    }
    private fun removeEntryLocked(entry: Entry, mode: RemovalMode) {
        if (entries[entry.id] !== entry) return
        unindexEntryLocked(entry)
        when (mode) {
            RemovalMode.ROLLBACK -> { detachCountersLocked(entry); releaseResolverLocked(entry); entry.retryResolverFactory = null }
            RemovalMode.TRIMMED -> {
                val sole = entry.batchIds.singleOrNull()
                val soleBatch = sole?.let { batches[it] }
                if (soleBatch != null) soleBatch.recordTrimmedTerminal(entry.attachment.key, entry.state)
                else if (entry.batchIds.isEmpty() || sole != null) trimmedSingleTerminalCounts[entry.state] = (trimmedSingleTerminalCounts[entry.state] ?: 0) + 1
                retainedTerminalCount = (retainedTerminalCount - 1).coerceAtLeast(0)
                publishMetrics.trimmedTerminalCount++; entry.resolver = null; entry.retryResolverFactory = null
            }
            RemovalMode.FORGOTTEN -> {
                decrementStateLocked(entry.state)
                if (entry.state.isTerminal()) retainedTerminalCount = (retainedTerminalCount - 1).coerceAtLeast(0)
                entry.resolver = null; entry.retryResolverFactory = null
            }
        }
        entry.snapshot = null; pendingPublish = true
    }
    private fun rebuildTerminalOrderLocked() {
        terminalOrder.clear(); retainedTerminalCount = 0
        entries.values.forEach { e -> if (e.state.isTerminal()) { retainedTerminalCount++; if (e.terminalSeq == 0L) e.terminalSeq = ++nextTerminalSeq } }
        entries.values.filter { it.state.isTerminal() }.sortedBy { it.terminalSeq }.forEach { e -> terminalOrder.addLast(e.id to e.terminalSeq) }
    }
    /** 仅由 flushPublishLocked 持锁调用：超 256 时从最旧终态裁剪（多批次终态/仍有 follower 者不裁）。 */
    private fun trimTerminalEntriesLocked() {
        while (retainedTerminalCount > MAX_RETAINED_TERMINAL_ENTRIES) {
            val (id, seq) = terminalOrder.removeFirstOrNull() ?: break
            val entry = entries[id] ?: continue
            if (entry.terminalSeq != seq || !entry.state.isTerminal()) continue
            if (entry.batchIds.size > 1 || dependentsByLeader[id]?.isNotEmpty() == true) continue
            removeEntryLocked(entry, RemovalMode.TRIMMED)
        }
    }

    internal fun openBatchPublishScope(windowMillis: Long = TRANSFER_PUBLISH_WINDOW_MILLIS): TransferBatchPublishScope {
        val owner = Thread.currentThread(); val scope = TransferBatchPublishScope(this, owner, windowMillis)
        synchronized(lock) {
            publishScopeCount++; publishScopeThreadDepths[owner] = (publishScopeThreadDepths[owner] ?: 0) + 1
            publishScopeWindowMillis = if (publishScopeCount == 1) windowMillis else minOf(publishScopeWindowMillis, windowMillis)
            if (publishScopeCount == 1) lastPublishAtMs = null
        }
        return scope
    }
    internal fun flushBatchPublishScope(scope: TransferBatchPublishScope) { synchronized(lock) { if (!scope.isClosed() && pendingPublish) flushPublishLocked() } }
internal fun closeBatchPublishScope(scope: TransferBatchPublishScope) {
    if (scope.isClosed()) return
    scope.markClosed()
    synchronized(lock) {
        val owner = scope.owner(); val depth = (publishScopeThreadDepths[owner] ?: 1) - 1
        if (depth <= 0) publishScopeThreadDepths.remove(owner) else publishScopeThreadDepths[owner] = depth
        if (publishScopeCount > 0) publishScopeCount--
        if (pendingPublish) flushPublishLocked()
        if (publishScopeCount == 0) { publishScopeWindowMillis = TRANSFER_PUBLISH_WINDOW_MILLIS; lastPublishAtMs = null }
    }
}
    internal suspend fun <T> withBatchPublishScope(windowMillis: Long = TRANSFER_PUBLISH_WINDOW_MILLIS, block: suspend () -> T): T {
        val scope = openBatchPublishScope(windowMillis); return try { block() } finally { scope.close() }
    }
    private fun isCurrentThreadInBatchScopeLocked(): Boolean = (publishScopeThreadDepths[Thread.currentThread()] ?: 0) > 0
    internal fun queuePublishMetrics(): QueuePublishMetrics = synchronized(lock) { publishMetrics.copy() }
    internal fun resetQueuePublishMetricsForTest() = synchronized(lock) { publishMetrics = QueuePublishMetrics() }
    internal fun activeResolverCountForTest(): Int = synchronized(lock) { entries.values.count { it.resolver != null } }
    internal fun activeRetryFactoryCountForTest(): Int = synchronized(lock) { entries.values.count { it.retryResolverFactory != null } }

    // -------------------------------------------------------------------------
    // TransferQuiescer + key maintenance
    // -------------------------------------------------------------------------

    override fun beginMaintenance(reason: TransferMaintenanceReason): TransferMaintenanceToken {
        val tokenId = maintenanceTokenIds.incrementAndGet()
        synchronized(lock) {
            maintenanceDepth++
            maintenanceTokens += tokenId to reason
            maintenanceEpoch++
            publishApiLocked(force = true)
        }
        return object : TransferMaintenanceToken {
            private val closed = AtomicBoolean(false)
            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                synchronized(lock) {
                    val index = maintenanceTokens.indexOfFirst { it.first == tokenId }
                    if (index >= 0) maintenanceTokens.removeAt(index)
                    if (maintenanceDepth > 0) maintenanceDepth--
                    publishApiLocked(force = true)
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
            val cancelledQueuedIds = mutableListOf<String>()
            entryIdsForAttachmentKeyLocked(attachmentKey).mapNotNull { entries[it] }
                .filter { it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING }
                .forEach { entry ->
                    entry.cancelReason = TransferCancelReason.REMOVE_ATTACHMENT
                    if (entry.state == TransferItemState.QUEUED) {
                        scheduler.removeQueued(entry.id)
                        markQueueOrderDirtyLocked()
                        setStateLocked(entry, TransferItemState.CANCELLED)
                        entry.retryable = false
                        markEntryDirtyLocked(entry)
                        if (entry.completed.compareAndSet(false, true)) {
                            completions += entry to Result.failure(DownloadCancelledException(attachmentKey))
                        }
                        entry.lease?.let { leases += it }
                        settleResolverForStateLocked(entry)
                        cancelledQueuedIds += entry.id
                    } else {
                        scheduler.removeActive(entry.id)
                        entry.job?.let { jobs += it to attachmentKey }
                    }
                }
            cancelledQueuedIds.forEach { releaseDependentsLocked(it) }
            publishApiLocked(force = true)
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
                publishApiLocked(force = true)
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

    private fun requestPump(fromApiCaller: Boolean = true) {
        val jobsToStart = mutableListOf<Job>()
        var pendingThrow: Throwable? = null
        synchronized(lock) {
            if (maintenanceDepth > 0 || maintenanceGate.isExclusiveHeld) return
            while (true) {
                val next = scheduler.startNext() ?: break
                markQueueOrderDirtyLocked()
                val entry = entries[next.request.id]
                if (entry == null || entry.state != TransferItemState.QUEUED) {
                    scheduler.finish(next.request.id)
                    continue
                }
                setStateLocked(entry, TransferItemState.RUNNING)
                entry.waitReason = null
                markEntryDirtyLocked(entry)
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
                if (fromApiCaller) publishApiLocked() else publishBackgroundLocked()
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
                setStateLocked(entry, TransferItemState.CANCELLED)
                entry.failureMessage = null
                entry.retryable = false
                markEntryDirtyLocked(entry)
                settleResolverForStateLocked(entry)
                completions += entry to Result.failure(DownloadCancelledException(entry.attachment.key))
                entry.lease?.let { leases += it }
                releaseDependentsLocked(id)
                flushPublishLocked()
                try {
                    syncWorkLeaseLocked()
                } catch (t: Throwable) {
                    pendingThrow = t
                }
                return@synchronized
            }
            when {
                cancelled -> {
                    setStateLocked(entry, TransferItemState.CANCELLED)
                    entry.failureMessage = null
                    entry.retryable = false
                    markEntryDirtyLocked(entry)
                    completions += entry to Result.failure(DownloadCancelledException(entry.attachment.key))
                }

                result.isSuccess -> {
                    setStateLocked(entry, TransferItemState.SUCCEEDED)
                    entry.failureMessage = null
                    entry.bytesTotal = entry.bytesTotal ?: result.getOrNull()?.length()
                    entry.bytesDownloaded = entry.bytesTotal ?: entry.bytesDownloaded
                    entry.retryable = false
                    markEntryDirtyLocked(entry)
                    completions += entry to result
                }

                else -> {
                    val actualError = error ?: IllegalStateException("Transfer failed without an error")
                    val skipped = actualError is PrefetchBudgetExceededException ||
                        actualError is LocalMirrorAttachmentMissingException
                    setStateLocked(entry, if (skipped) TransferItemState.SKIPPED else TransferItemState.FAILED)
                    entry.failureMessage = failureMessage(actualError)
                    entry.retryable = if (skipped) false else isRetryable(actualError)
                    markEntryDirtyLocked(entry)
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
                                markQueueOrderDirtyLocked()
                                setStateLocked(queued, TransferItemState.SKIPPED)
                                queued.failureMessage = failureMessage(error)
                                queued.retryable = false
                                queued.cancelReason = null
                                markEntryDirtyLocked(queued)
                                settleResolverForStateLocked(queued)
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
            settleResolverForStateLocked(entry)
            entry.lease?.let { leases += it }
            releaseDependentsLocked(id)
            flushPublishLocked()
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
        pendingThrow = captureFailure(pendingThrow) { requestPump(fromApiCaller = false) }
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
                setDependsOnLocked(entry, null)
                markQueueOrderDirtyLocked()
                true
            }
            is TransferScheduler.SubmitOutcome.Existing -> {
                val leader = entries[outcome.id]
                if (leader == null || leader.id == entry.id) {
                    // The scheduler named no other live entry in this map — at most the
                    // entry itself, which is queued and waits for nobody — so there is
                    // nothing to wait for.
                    setDependsOnLocked(entry, null)
                    true
                } else {
                    setDependsOnLocked(entry, leader.id)
                    // The scheduler has already moved the leader up; the leader's own priority
                    // follows, the way [enqueue] keeps it in step.
                    if (outcome.promoted) {
                        if (entry.priority.ordinal < leader.priority.ordinal) {
                            leader.priority = entry.priority
                            markEntryDirtyLocked(leader)
                        }
                        markQueueOrderDirtyLocked()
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
        dependentsByLeader.remove(settledId)?.forEach { id -> entries[id]?.takeIf { it.dependsOn == settledId && it.state == TransferItemState.QUEUED }?.let { scheduleEntryLocked(it) } }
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
                releaseResolverLocked(entry)
                entry.retryResolverFactory = null
            }
            entries.clear()
            entriesByKey.clear()
            dependentsByLeader.clear()
            terminalOrder.clear()
            trimmedSingleTerminalCounts.clear()
            batches.clear()
            scheduler.clearAll()
            queuePositionsValid = false
            stateCounts.fill(0)
            retainedTerminalCount = 0
            lastPublishAtMs = null
            lastStatesPublishAtMs = null
            lastWaitsPublishAtMs = null
            closedBatchTombstones.clear()
            bumpBatchTickLocked()
            publishApiLocked(force = true)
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

    private fun publishApiLocked(force: Boolean = false) {
        if (force || publishScopeCount == 0 || !isCurrentThreadInBatchScopeLocked()) flushPublishLocked() else windowMergePublishLocked()
    }
    private fun publishBackgroundLocked(force: Boolean = false) {
        if (force || publishScopeCount == 0) flushPublishLocked() else windowMergePublishLocked()
    }
    private fun publishIfPendingApiLocked() { if (pendingPublish) publishApiLocked() }
    private fun windowMergePublishLocked() {
        pendingPublish = true
        val now = publishClock(); val last = lastPublishAtMs
        if (last == null || now - last >= publishScopeWindowMillis) flushPublishLocked()
    }
    private fun flushPublishLocked() {
        trimTerminalEntriesLocked()
        val positions = if (queuePositionsValid) queuePositionsCache
            else scheduler.queuePositions().also { queuePositionsCache = it; queuePositionsValid = true }
        val items = ArrayList<TransferItemSnapshot>(entries.size)
        for (entry in entries.values) {
            val pos = if (entry.state == TransferItemState.QUEUED) positions[entry.id] else null
            val cached = entry.snapshot
            items += if (!entry.snapshotDirty && cached != null && cached.queuePosition == pos) cached else {
                publishMetrics.itemSnapshotBuildCount++
                entry.buildSnapshotLocked(pos).also { entry.snapshot = it; entry.snapshotDirty = false }
            }
        }
        val batchSnapshots = batches.values.map { buildBatchSnapshotLocked(it) }
        _queue.value = TransferQueueSnapshot(
            items = items, batches = batchSnapshots, activeCount = stateCounts[TransferItemState.RUNNING.ordinal],
            queuedCount = stateCounts[TransferItemState.QUEUED.ordinal],
            failedCount = stateCounts[TransferItemState.FAILED.ordinal], maintenanceEpoch = maintenanceEpoch
        )
        publishMetrics.publishCount++; publishMetrics.publishedItemRows += items.size
        pendingPublish = false
        lastPublishAtMs = if (publishScopeCount > 0) publishClock() else null
    }
    private fun Entry.buildSnapshotLocked(pos: Int?) = TransferItemSnapshot(
        id, attachment.key, displayName, kind, priority, state, pos, bytesDownloaded, bytesTotal,
        failureMessage, retryable, batchId ?: batchIds.firstOrNull(), batchIds.toSet(), waitReason, waitRemainingMillis
    )
    private fun buildBatchSnapshotLocked(batch: BatchRecord): TransferBatchSnapshot {
        val total = batch.totalCount; val allTerminal = total > 0 && batch.liveMemberCount == 0
        val state = when {
            batch.cancelRequested && (total == 0 || allTerminal) -> TransferBatchState.CANCELLED
            total == 0 && batch.admissionClosed -> TransferBatchState.COMPLETED_WITH_FAILURES
            total == 0 -> TransferBatchState.PLANNING
            !allTerminal -> TransferBatchState.RUNNING
            batch.deferFinalization && !batch.finalized -> TransferBatchState.RUNNING
            batch.cancelledCount > 0 && batch.cancelledCount == total -> TransferBatchState.CANCELLED
            batch.failedCount + batch.skippedCount > 0 -> TransferBatchState.COMPLETED_WITH_FAILURES
            batch.cancelledCount > 0 -> TransferBatchState.CANCELLED
            else -> TransferBatchState.COMPLETED
        }
        return TransferBatchSnapshot(batch.id, batch.label, batch.kind, state, batch.completedCount, batch.failedCount, batch.skippedCount, total, batch.policySummary)
    }
    private fun releaseResolverLocked(entry: Entry) {
        if (entry.resolver != null) { entry.resolver = null; publishMetrics.resolverReleaseCount++ }
    }
    private fun settleResolverForStateLocked(entry: Entry) {
        when {
            entry.state != TransferItemState.FAILED || !entry.retryable -> { releaseResolverLocked(entry); entry.retryResolverFactory = null }
            entry.retryResolverFactory != null -> releaseResolverLocked(entry)
            else -> Unit // 旧式仅 lambda 可重试：保留 resolver 供 retryItem 复用
        }
    }
    private fun restoreEntrySnapshotLocked(snapshot: EntryStateSnapshot, entry: Entry, batches: MutableMap<String, BatchRecord>) {
        setDependsOnLocked(entry, null); detachCountersLocked(entry)
        snapshot.restore(entry, batches); entry.dependsOn = null; addAttachedCountersLocked(entry); setDependsOnLocked(entry, snapshot.dependsOn)
        snapshot.generatedRetryBatchId?.let { id -> batches[id]?.let { if (it.totalCount == 0 && !it.admissionClosed) batches.remove(id) } }
        entry.snapshotDirty = true; pendingPublish = true
    }

    private fun syncWorkLeaseLocked(admitWork: Boolean = false) {
        val hasWork = foregroundReservations > 0 || stateCounts[TransferItemState.QUEUED.ordinal] > 0 || stateCounts[TransferItemState.RUNNING.ordinal] > 0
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
            if (pendingPublish) flushPublishLocked()
            workTracker.endTransfers()
        }
    }

    private fun registerTransferLeaseLocked() {
        val wasOutstanding = transferLeaseOutstanding
        transferLeaseRegistered = true
        transferLeaseOutstanding = true
        if (pendingPublish) flushPublishLocked()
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
        if (pendingPublish) flushPublishLocked()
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
            val now = publishClock()
            var changed = false
            var milestone = false
            for ((key, state) in states) {
                if (state !is DownloadState.Downloading) continue
                val total = state.totalBytes.takeIf { it > 0L }
                val bytesRead = state.bytesRead
                entryIdsForAttachmentKeyLocked(key).mapNotNull { entries[it] }.forEach { entry ->
                    if (entry.state != TransferItemState.RUNNING) return@forEach
                    if (entry.bytesDownloaded != bytesRead || entry.bytesTotal != total) {
                        entry.bytesDownloaded = bytesRead
                        entry.bytesTotal = total
                        markEntryDirtyLocked(entry)
                        changed = true
                    }
                    val firstObserved = !entry.progressGateInitialized
                    val totalChanged = entry.progressLastObservedTotalBytes != (total ?: Long.MIN_VALUE)
                    val restarted = bytesRead < entry.progressLastObservedBytesRead
                    val completed = total != null && bytesRead >= total
                    if (firstObserved || totalChanged || restarted || completed) milestone = true
                    entry.progressGateInitialized = true
                    entry.progressLastObservedBytesRead = bytesRead
                    entry.progressLastObservedTotalBytes = total ?: Long.MIN_VALUE
                }
            }
            if (changed) {
                val lastStates = lastStatesPublishAtMs
                val windowElapsed = lastStates == null || now - lastStates >= TRANSFER_PUBLISH_WINDOW_MILLIS
                if (milestone || windowElapsed) {
                    lastStatesPublishAtMs = now
                    publishBackgroundLocked()
                } else {
                    pendingPublish = true
                }
            }
        }
    }

    private fun updateWaitNotices(notices: Map<String, io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice>) {
        synchronized(lock) {
            val now = publishClock()
            var changed = false
            var milestone = false
            entries.values.forEach { entry ->
                if (entry.state != TransferItemState.RUNNING) return@forEach
                val notice = notices[entry.attachment.key]
                val reason = notice?.reason?.name
                val remaining = notice?.remainingMillis ?: 0L
                if (entry.waitReason != reason || entry.waitRemainingMillis != remaining) {
                    entry.waitReason = reason
                    entry.waitRemainingMillis = remaining
                    markEntryDirtyLocked(entry)
                    changed = true
                }
                val firstObserved = !entry.waitGateInitialized
                val reasonChanged = entry.waitLastObservedReason != reason
                if (firstObserved || reasonChanged) milestone = true
                entry.waitGateInitialized = true
                entry.waitLastObservedReason = reason
                entry.waitLastObservedRemaining = remaining
            }
            if (changed) {
                val lastWaits = lastWaitsPublishAtMs
                val windowElapsed = lastWaits == null || now - lastWaits >= TRANSFER_PUBLISH_WINDOW_MILLIS
                if (milestone || windowElapsed) {
                    lastWaitsPublishAtMs = now
                    publishBackgroundLocked()
                } else {
                    pendingPublish = true
                }
            }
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

internal const val MAX_RETAINED_TERMINAL_ENTRIES = 256
internal const val TRANSFER_PUBLISH_WINDOW_MILLIS = 100L

/** 轻量重试描述子：只保存重建 resolver 的少量句柄，不捕获 target/onItemState/批次集合/预算/互斥量。 */
fun interface TransferRetryResolverFactory {
    fun create(attachment: AttachmentEntity): (suspend () -> Result<File>)?
}

internal data class QueuePublishMetrics(
    var publishCount: Int = 0, var publishedItemRows: Int = 0, var itemSnapshotBuildCount: Int = 0,
    var resolverReleaseCount: Int = 0, var trimmedTerminalCount: Int = 0
)

internal class TransferBatchPublishScope internal constructor(
    private val coordinator: PdfTransferCoordinator,
    private val ownerThread: Thread,
    internal val windowMillis: Long
) {
    private var closed = false
    fun flush() { coordinator.flushBatchPublishScope(this) }
    fun close() { coordinator.closeBatchPublishScope(this) }
    internal fun isClosed(): Boolean = closed
    internal fun markClosed() { closed = true }
    internal fun owner(): Thread = ownerThread
}
