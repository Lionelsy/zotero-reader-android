package io.github.lionelsy.zoteroreader.data.onedrive

import android.util.Log
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.util.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "OneDriveFileManager"

internal class OneDriveDownloadRegistry(
    private val state: OneDriveDownloadStateChannel,
    private val strings: AppStrings
) {
    private val activeDownloads = ConcurrentHashMap<String, ActiveDownloadHandle>()

    /**
     * Every resolve/download/SAF-copy call currently running, guarded by [operationLock] together
     * with [clearingAll]. Registration and [beginClear] are serialized so a wipe either sees an
     * operation and cancels it, or rejects it before it can touch `pdf_cache/`.
     */
    private val operationLock = Any()
    private val activeOperations = LinkedHashSet<ActiveOperation>()
    private var clearingAll = false

    /** Monotonic cache-wipe generation; bumped by every wipe/clear entry point. */
    internal val clearEpoch: AtomicLong = AtomicLong(0L)

    /** Attachment keys currently withheld for per-key cache removal (nesting counts). */
    private val clearingKeys = HashMap<String, Int>()

    /**
     * Registration generation per attachment key, guarded by [operationLock] and advanced inside
     * [registerOperation]. A scoped cancel snapshots the key's generation and only publishes
     * `Idle` while it still matches, so a newer operation that registered and published its own
     * state while the cancel was running is never wiped by the stale cancel.
     */
    private var nextOperationRegistration = 0L

    // Entries are never removed: a missing key must not look like a newer registration to an
    // in-flight scoped cancel. Growth is bounded by the distinct keys touched in a session.
    private val keyRegistrationEpochs = HashMap<String, Long>()

    internal fun publishActiveHandle(safeKey: String, handle: ActiveDownloadHandle) {
        activeDownloads[safeKey] = handle
    }

    internal fun removeActiveHandle(safeKey: String): ActiveDownloadHandle? =
        activeDownloads.remove(safeKey)

    internal fun removeActiveHandle(safeKey: String, handle: ActiveDownloadHandle): Boolean =
        activeDownloads.remove(safeKey, handle)

    internal fun activeHandle(safeKey: String): ActiveDownloadHandle? = activeDownloads[safeKey]

    fun cancelDownload(attachmentKey: String) {
        val safeKey = normalizeCancelKey(attachmentKey)

        val handle = removeActiveHandle(safeKey)
        handle?.cancel()

        val operations = synchronized(operationLock) {
            activeOperations.filter { it.attachmentKey == safeKey }
        }
        operations.forEach { it.cancel() }

        // Always reset the published state. When no operation is running this also removes a stale
        // `Cached` entry whose file was deleted outside the app; when one was running it hides the
        // aborted progress. `ensureCachedAttachment` republishes `Cached` after re-probing the file.
        state.updateState(safeKey, DownloadState.Idle)
        if (handle != null || operations.isNotEmpty()) {
            Log.d(TAG, "Cancelled OneDrive download")
        }
    }

    fun cancelOperation(attachmentKey: String, ownerJob: Job): Boolean {
        val safeKey = normalizeCancelKey(attachmentKey)
        val snapshot = synchronized(operationLock) {
            val keyOperations = activeOperations.filter { it.attachmentKey == safeKey }
            val matching = keyOperations.filter { it.ownerJob === ownerJob }
            scopedCancelSnapshot(safeKey, keyOperations, matching)
        }
        if (snapshot.targets.isEmpty()) return false
        cancelScopedOperations(safeKey, snapshot)
        publishScopedIdleIfStillOwned(safeKey, snapshot)
        return true
    }

    fun cancelActiveDownload(attachmentKey: String): Boolean {
        val safeKey = normalizeCancelKey(attachmentKey)
        val handle = activeHandle(safeKey)
        val snapshot = synchronized(operationLock) {
            val keyOperations = activeOperations.filter { it.attachmentKey == safeKey }
            val matching = if (handle == null) {
                emptyList()
            } else {
                keyOperations.filter { it.currentDownloadHandle() === handle }
            }
            scopedCancelSnapshot(safeKey, keyOperations, matching)
        }
        if (snapshot.targets.isNotEmpty()) {
            cancelScopedOperations(safeKey, snapshot)
            publishScopedIdleIfStillOwned(safeKey, snapshot)
            return true
        }
        if (handle == null) return false
        // The handle was published just before the operation attached it; stopping the handle still
        // aborts the transfer without touching other queued operations for the key.
        removeActiveHandle(safeKey, handle)
        handle.cancel()
        publishScopedIdleIfStillOwned(safeKey, snapshot)
        Log.d(TAG, "Cancelled active OneDrive transfer")
        return true
    }

    fun cancelOperationsOwnedBy(ownerJob: Job): Int {
        val snapshots = synchronized(operationLock) {
            activeOperations.toList().groupBy { it.attachmentKey }.mapNotNull { (safeKey, keyOperations) ->
                val targets = keyOperations.filter { operationOwnedBy(it.ownerJob, ownerJob) }
                if (targets.isEmpty()) {
                    null
                } else {
                    safeKey to scopedCancelSnapshot(safeKey, keyOperations, targets)
                }
            }
        }
        var cancelledCount = 0
        snapshots.forEach { (safeKey, snapshot) ->
            cancelScopedOperations(safeKey, snapshot)
            publishScopedIdleIfStillOwned(safeKey, snapshot)
            cancelledCount += snapshot.targets.size
        }
        return cancelledCount
    }

    private fun normalizeCancelKey(attachmentKey: String): String = runCatching {
        OneDrivePathEncoder.validateAttachmentKey(attachmentKey)
    }.getOrDefault(attachmentKey.trim())

    /** True when [operationJob] is [ownerJob] itself or a structured coroutine child of it. */
    private fun operationOwnedBy(operationJob: Job?, ownerJob: Job): Boolean {
        if (operationJob == null) return false
        if (operationJob === ownerJob) return true
        val pending = ArrayDeque<Job>()
        pending.addLast(ownerJob)
        while (pending.isNotEmpty()) {
            val current = pending.removeLast()
            if (current === operationJob) return true
            current.children.forEach { child -> pending.addLast(child) }
        }
        return false
    }

    /** What a scoped cancel needs to remember from its single registry snapshot. */
    private data class ScopedCancelSnapshot(
        val targets: List<ActiveOperation>,
        val hasOtherOperations: Boolean,
        val registrationEpoch: Long
    )

    /** Caller must hold [operationLock]. */
    private fun scopedCancelSnapshot(
        safeKey: String,
        keyOperations: List<ActiveOperation>,
        targets: List<ActiveOperation>
    ): ScopedCancelSnapshot = ScopedCancelSnapshot(
        targets = targets,
        hasOtherOperations = keyOperations.any { it !in targets },
        registrationEpoch = keyRegistrationEpochs[safeKey] ?: 0L
    )

    /**
     * Cancels only [ScopedCancelSnapshot.targets] for [safeKey]. The transfer handle is dropped
     * only when it belongs to a cancelled target. `Idle` is published afterwards by
     * [publishScopedIdleIfStillOwned] so cancellation callbacks cannot race it back to Idle.
     */
    private fun cancelScopedOperations(
        safeKey: String,
        snapshot: ScopedCancelSnapshot
    ) {
        val targetHandles = snapshot.targets.mapNotNull { it.currentDownloadHandle() }.distinct()
        snapshot.targets.forEach { it.cancel() }
        targetHandles.forEach { handle -> removeActiveHandle(safeKey, handle) }
        Log.d(TAG, "Cancelled scoped OneDrive download")
    }

    /**
     * Publishes `Idle` for the scoped cancel that took [snapshot], unless another operation still
     * owned the key at snapshot time or a newer operation registered for the key since. The epoch
     * check and the state write share [operationLock] with [registerOperation], so a registration
     * either advances the epoch before this check (and this cancel skips `Idle`) or publishes its
     * state after it.
     */
    private fun publishScopedIdleIfStillOwned(safeKey: String, snapshot: ScopedCancelSnapshot) {
        if (snapshot.hasOtherOperations) return
        synchronized(operationLock) {
            if ((keyRegistrationEpochs[safeKey] ?: 0L) != snapshot.registrationEpoch) return
            state.updateState(safeKey, DownloadState.Idle)
        }
    }

    /**
     * Only an idle key takes the failure. An operation still running for it (a prefetch, an
     * external open, a re-download) owns its card until it finishes, and a copy that is
     * downloading or already cached is not overwritten by a result that arrived late. The check
     * and the write share [operationLock] with [registerOperation], so an operation that
     * registers afterwards publishes its own state after this one.
     */
    fun publishDetachedFailure(attachmentKey: String, error: Throwable) {
        val safeKey = normalizeCancelKey(attachmentKey)
        val message = SecretRedactor.redactText(safeDownloadFailureMessage(error, strings))
        synchronized(operationLock) {
            if (activeOperations.any { it.attachmentKey == safeKey }) return
            when (state.stateOf(safeKey)) {
                is DownloadState.Downloading, is DownloadState.Cached -> return
                else -> Unit
            }
            state.updateState(
                safeKey,
                DownloadState.Failed(
                    safeKey,
                    message,
                    isNotFound = error is SafeAttachmentNotFoundException
                )
            )
        }
    }

    fun beginClear() {
        synchronized(operationLock) {
            clearingAll = true
        }
        clearEpoch.incrementAndGet()
        // Cancel outside the registry lock: handle.cancel() takes its own lock and touches files.
        cancelAllDownloads()
    }

    fun endClear() {
        synchronized(operationLock) {
            clearingAll = false
        }
    }

    fun cancelAllDownloads() {
        clearEpoch.incrementAndGet()
        activeOperationsSnapshot().forEach { it.cancelForCacheWipe() }
        cancelRegisteredDownloads(activeDownloads.values)
    }

    fun beginKeyClear(attachmentKey: String) {
        val safeKey = normalizeCancelKey(attachmentKey)
        synchronized(operationLock) {
            clearingKeys[safeKey] = (clearingKeys[safeKey] ?: 0) + 1
        }
        clearEpoch.incrementAndGet()
        cancelKeyDownloadsForCacheWipe(safeKey)
    }

    fun endKeyClear(attachmentKey: String) {
        val safeKey = normalizeCancelKey(attachmentKey)
        synchronized(operationLock) {
            val depth = (clearingKeys[safeKey] ?: 1) - 1
            if (depth <= 0) clearingKeys.remove(safeKey) else clearingKeys[safeKey] = depth
        }
    }

    fun cancelKeyDownloadsForCacheWipe(attachmentKey: String) {
        clearEpoch.incrementAndGet()
        val safeKey = normalizeCancelKey(attachmentKey)
        val operations = synchronized(operationLock) {
            activeOperations.filter { it.attachmentKey == safeKey }
        }
        operations.forEach { it.cancelForCacheWipe() }
        val handle = activeHandle(safeKey)
        handle?.cancel()
        if (handle != null || operations.isNotEmpty()) {
            state.updateState(safeKey, DownloadState.Idle)
            Log.d(TAG, "Cancelled OneDrive download for cache removal")
        }
    }

    suspend fun cancelAllDownloadsAndAwait(timeoutMillis: Long): Boolean {
        cancelAllDownloads()
        return awaitDownloadsIdle(timeoutMillis)
    }

    suspend fun awaitDownloadIdle(attachmentKey: String, timeoutMillis: Long): Boolean {
        val safeKey = runCatching {
            OneDrivePathEncoder.validateAttachmentKey(attachmentKey)
        }.getOrDefault(attachmentKey.trim())
        return withTimeoutOrNull(timeoutMillis) {
            while (true) {
                val pending = synchronized(operationLock) {
                    activeOperations.filter { it.attachmentKey == safeKey }
                }
                if (pending.isEmpty()) break
                // done completes even when the coroutine exits through cancellation.
                pending.forEach { it.done.await() }
            }
            true
        } ?: false
    }

    /**
     * Waits until no download or SAF copy is running. Returns `false` on timeout so the caller can
     * still wipe, log the residual keys and rely on each operation's own cancellation checks before
     * it writes cache metadata.
     */
    suspend fun awaitDownloadsIdle(timeoutMillis: Long): Boolean =
        withTimeoutOrNull(timeoutMillis) {
            while (true) {
                val pending = activeOperationsSnapshot()
                if (pending.isEmpty()) break
                pending.forEach { it.done.await() }
            }
            true
        } ?: false

    internal fun activeOperationKeys(): List<String> =
        activeOperationsSnapshot().map { it.attachmentKey }.distinct()

    /**
     * Registers one resolve/download call. When [job] is cancelled, the operation is cancelled too:
     * a replaced reader-switch coroutine cannot interrupt `Call.execute()` or a blocking SAF read
     * by itself, so without this the abandoned transfer keeps holding its HTTP connection and file
     * handle until the server finishes a payload nobody will read. [ActiveOperation.cancel] cancels
     * the attached OkHttp [Call] and removes the `.part` file.
     *
     * The watcher must observe the *cancellation*, not the job's completion: a completion handler
     * only runs after the blocked body returned, i.e. exactly too late.
     */
    internal fun registerOperation(attachmentKey: String, job: Job?): ActiveOperation? =
        synchronized(operationLock) {
            if (clearingAll || clearingKeys.containsKey(attachmentKey)) {
                null
            } else {
                ActiveOperation(attachmentKey, job).also { operation ->
                    activeOperations.add(operation)
                    keyRegistrationEpochs[attachmentKey] = ++nextOperationRegistration
                    job?.let { watchJobCancellation(it, operation) }
                }
            }
        }

    private fun watchJobCancellation(job: Job, operation: ActiveOperation) {
        if (!job.isActive) {
            operation.cancel()
            return
        }
        // A coroutine child of the caller's job: cancellation resumes `await()` with a
        // CancellationException, whose catch cancels the blocking Call. `Dispatchers.Default`
        // keeps the watcher off the caller's (possibly blocked) dispatcher thread.
        CoroutineScope(job + Dispatchers.Default).launch {
            try {
                operation.done.await()
            } catch (ce: CancellationException) {
                operation.cancel()
                throw ce
            }
        }
    }

    internal fun unregisterOperation(operation: ActiveOperation) {
        synchronized(operationLock) { activeOperations.remove(operation) }
        operation.finish()
    }

    internal fun activeOperationsSnapshot(): List<ActiveOperation> =
        synchronized(operationLock) { activeOperations.toList() }

    internal fun ensureOperationActive(operation: ActiveOperation?, safeKey: String) {
        if (operation?.isCancelled == true ||
            operation?.currentDownloadHandle()?.isCancelled == true
        ) {
            throw DownloadCancelledException(safeKey)
        }
    }

    /** Canonical paths of the staging files owned by every operation still registered as active. */
    internal fun activeOperationProtectedPaths(): Set<String> {
        val operations = activeOperationsSnapshot()
        val paths = HashSet<String>(operations.size)
        for (operation in operations) {
            val partFile = operation.partFile ?: continue
            canonicalPathOrNull(partFile)?.let { paths.add(it) }
        }
        return paths
    }
}
