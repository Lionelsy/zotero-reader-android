package io.github.lionelsy.zoteroreader.data.onedrive

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull

internal class OneDriveDownloadThrottle(
    private val state: OneDriveDownloadStateChannel,
    private val throttleClock: () -> Long,
    private val maxThrottleWaitSeconds: () -> Long,
    private val slotWaitSliceMillis: () -> Long,
    maxConcurrentDownloads: Int
) {
    /** Shared 429/503 gate for every Graph metadata/content call of this manager (per instance,
     * never a companion object); the lambda reads [throttleClock] on every check. */
    internal val throttleGate: OneDriveThrottleGate = OneDriveThrottleGate(clock = throttleClock)

    /**
     * Bounded concurrency for OneDrive transfers. Several PDFs may download at once, but not all
     * of them on one connection pool: a download that finds no slot waits for the next release
     * ([awaitDownloadSlot]) instead of a second mutex, so the per-key lock in
     * `OneDriveFileManager` stays the only serialization point for one attachment.
     */
    private val downloadSlots = Semaphore(maxConcurrentDownloads.coerceAtLeast(1))

    /** Bumped on every released slot; a queued download waits for the next value or a slice. */
    private val slotReleased = MutableStateFlow(0L)

    /**
     * Takes one of the [maxConcurrentDownloads] transfer slots. While every slot is taken the
     * download is queued: it keeps its `Downloading` state, says so through a
     * [DownloadWaitReason.QUEUED] notice, and wakes on the next release. A cancel is honoured
     * during the whole wait. Whether the slot arrived before or after the cancel landed is for
     * the caller to look at the moment this returns: a release wakes a cancelled waiter straight
     * into a successful attempt, and that slot goes back unused.
     *
     * The permit is only ever taken by the non-suspending [Semaphore.tryAcquire]: wrapping a
     * suspending `acquire()` in a timeout could lose a permit that was granted in the same
     * instant the timeout fired, and a lost slot would shrink the limit for the rest of the
     * process.
     */
    internal suspend fun awaitDownloadSlot(
        operation: ActiveOperation,
        handle: ActiveDownloadHandle,
        safeKey: String
    ) {
        if (downloadSlots.tryAcquire()) return
        state.publishWaitNotice(
            DownloadWaitNotice(
                attachmentKey = safeKey,
                reason = DownloadWaitReason.QUEUED,
                attempt = 0,
                totalMillis = 0L,
                remainingMillis = 0L
            )
        )
        try {
            while (true) {
                // Read the release counter before the next attempt: a slot freed between a failed
                // attempt and this read would otherwise be noticed only on the next slice.
                val releasesSeen = slotReleased.value
                currentCoroutineContext().ensureActive()
                if (downloadSlots.tryAcquire()) return
                if (handle.isCancelled || operation.isCancelled) {
                    throw DownloadCancelledException(safeKey)
                }
                withTimeoutOrNull(slotWaitSliceMillis()) {
                    slotReleased.first { it > releasesSeen }
                }
            }
        } finally {
            state.clearWaitNotice(safeKey)
        }
    }

    internal fun releaseDownloadSlot() {
        downloadSlots.release()
        slotReleased.update { it + 1L }
    }

    /**
     * Sleeps for [waitMs] in slices so a cancel or "clear all", which only flips
     * [ActiveDownloadHandle.isCancelled] / [ActiveOperation.isCancelled] instead of cancelling the
     * coroutine job, is observed promptly. A 60s Retry-After still lasts the full 60s for an active
     * request, but a user cancel is honoured within [RETRY_DELAY_CANCEL_POLL_MS] instead of after
     * the whole backoff.
     *
     * While waiting it publishes a [DownloadWaitNotice] with the reason and the remaining time, so
     * observers are not limited to a `Downloading(0, -1)` state ("no bytes, unknown total") for up
     * to two minutes. The notice is cleared as soon as the wait ends, by any exit path.
     */
    internal suspend fun awaitCancellableRetryDelay(
        waitMs: Long,
        safeKey: String,
        handle: ActiveDownloadHandle,
        operation: ActiveOperation,
        reason: DownloadWaitReason,
        attempt: Int
    ) {
        val notice = DownloadWaitNotice(
            attachmentKey = safeKey,
            reason = reason,
            attempt = attempt,
            totalMillis = waitMs,
            remainingMillis = waitMs
        )
        state.publishWaitNotice(notice)
        var shownSeconds = waitRemainingSeconds(waitMs)
        try {
            var remainingMs = waitMs
            while (remainingMs > 0L) {
                if (handle.isCancelled || operation.isCancelled) {
                    throw DownloadCancelledException(safeKey)
                }
                currentCoroutineContext().ensureActive()
                val sliceMs = minOf(remainingMs, OneDriveFileManager.RETRY_DELAY_CANCEL_POLL_MS)
                delay(sliceMs)
                remainingMs -= sliceMs
                // Update at whole-second granularity: the label rounds up, and a 500 ms copy rate
                // would re-render the whole map twice a second for no visible change.
                val seconds = waitRemainingSeconds(remainingMs)
                if (remainingMs > 0L && seconds != shownSeconds) {
                    state.publishWaitNotice(notice.copy(remainingMillis = remainingMs))
                    shownSeconds = seconds
                }
            }
            if (handle.isCancelled || operation.isCancelled) {
                throw DownloadCancelledException(safeKey)
            }
        } finally {
            state.clearWaitNotice(safeKey)
        }
    }

    /** Records one real Graph 429/503 answer on the shared gate using the current cap. */
    internal fun recordGraphThrottle(retryAfterSeconds: Long?): OneDriveThrottleGate.ThrottleOutcome =
        throttleGate.recordThrottle(retryAfterSeconds, maxThrottleWaitSeconds())

    /**
     * Waits for the shared gate, or throws [GraphThrottleCooldownException] in a long (> cap)
     * cooldown. Wait slices are <= [RETRY_DELAY_CANCEL_POLL_MS] and re-check
     * `handle/operation.isCancelled`, so a flag-only cancel is honoured within 500 ms virtual
     * time. Publishes the existing [DownloadWaitReason.THROTTLED] notice; [initialWaitMillis]
     * keeps the first notice's total equal to the entry's own Retry-After for the 1 s contract.
     */
    internal suspend fun awaitSharedThrottlePermit(
        safeKey: String,
        handle: ActiveDownloadHandle,
        operation: ActiveOperation,
        attempt: Int,
        initialWaitMillis: Long? = null
    ) {
        var published: DownloadWaitNotice? = null
        var shownSeconds = 0L
        try {
            while (true) {
                if (handle.isCancelled || operation.isCancelled) {
                    throw DownloadCancelledException(safeKey)
                }
                currentCoroutineContext().ensureActive()
                when (val permit = throttleGate.check()) {
                    OneDriveThrottleGate.Permit.Proceed -> return
                    is OneDriveThrottleGate.Permit.FastFail ->
                        throw GraphThrottleCooldownException(permit.remainingSeconds)
                    is OneDriveThrottleGate.Permit.Wait -> {
                        val remainingMs = permit.remainingMillis
                        val seconds = waitRemainingSeconds(remainingMs)
                        val previous = published
                        if (previous == null) {
                            val firstWaitMs = initialWaitMillis ?: remainingMs
                            val first = DownloadWaitNotice(
                                attachmentKey = safeKey,
                                reason = DownloadWaitReason.THROTTLED,
                                attempt = attempt,
                                totalMillis = firstWaitMs,
                                remainingMillis = firstWaitMs
                            )
                            published = first
                            shownSeconds = waitRemainingSeconds(firstWaitMs)
                            state.publishWaitNotice(first)
                        } else if (seconds != shownSeconds) {
                            val updated = previous.copy(
                                totalMillis = maxOf(previous.totalMillis, remainingMs),
                                remainingMillis = remainingMs
                            )
                            published = updated
                            shownSeconds = seconds
                            state.publishWaitNotice(updated)
                        }
                        delay(minOf(remainingMs, OneDriveFileManager.RETRY_DELAY_CANCEL_POLL_MS))
                    }
                }
            }
        } finally {
            state.clearWaitNotice(safeKey)
        }
    }
}
