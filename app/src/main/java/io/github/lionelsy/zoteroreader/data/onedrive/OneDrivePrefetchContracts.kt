package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import java.io.File

/**
 * Provenance of the last successful resolution for an attachment. Used by prefetch accounting so
 * "镜像命中" is reported separately from an app-private cache hit.
 */
enum class AttachmentResolutionSource { MIRROR, CACHE, DOWNLOAD }

/**
 * Optional channel implemented by [OneDriveFileManager]. `PdfCacheService` implementations and test
 * doubles may ignore it; callers must treat a missing implementation as "unknown provenance".
 */
interface AttachmentResolutionProvenance {
    fun lastResolutionSource(attachmentKey: String): AttachmentResolutionSource?
}

/**
 * Optional prefetch entry implemented by [OneDriveFileManager].
 *
 * A collection prefetch is not a read. Through this entry a cache hit or a fresh download leaves
 * `lastOpenedAt` untouched, so a never-opened prefetched copy stays at `lastOpenedAt == 0` and is
 * the first thing LRU eviction takes, ahead of every paper the user really opened.
 * [protectedAttachmentKeys] is handed to every post-commit eviction pass the resolution triggers:
 * the batch fills the cache, and the pass must not delete the PDF the reader is showing.
 *
 * Callers that only hold a plain [OneDriveFileService] (test doubles) fall back to
 * `ensureCachedAttachment`, whose short-circuit on a OneDrive auth failure is unchanged.
 */
interface PrefetchFileResolver {
    /** Local folder, then app cache, then OneDrive; never records a read. */
    suspend fun ensureCachedForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: Long? = null
    ): Result<File>

    /**
     * Local folder, then app cache. Never contacts OneDrive and never records a read.
     * [protectedAttachmentKeys] is handed to every post-commit eviction pass this resolution
     * triggers, exactly as [ensureCachedForPrefetch]: a staging commit inside the loop must not
     * delete the PDF the reader is showing.
     */
    suspend fun ensureLocalMirrorForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>
    ): Result<File>
}

/**
 * Optional read-only availability probe for folder-only translation planning. Direct folders are
 * probed on disk and SAF trees use document metadata selection without staging any bytes.
 */
interface LocalMirrorAvailabilityProbe {
    suspend fun hasLocalMirrorCopyForPrefetch(attachment: AttachmentEntity): Boolean
}

/**
 * Thread-safe byte budget for one prefetch batch. Only bytes actually written into the app
 * cache consume it; cache hits and directly read local-mirror files cost nothing. Streaming
 * prefetch operations reserve each chunk before writing and commit only when the cached copy is
 * retained; failed, cancelled or wiped operations release their outstanding reservation.
 */
class PrefetchDownloadBudget(maxBytes: Long) {
    private val capacity: Long = maxBytes.coerceAtLeast(0L)
    private val accountingLock = Any()
    private var committedTotal: Long = 0L
    private var reservedTotal: Long = 0L

    /** Remaining bytes: capacity minus committed bytes and outstanding chunk reservations. */
    val remainingBytes: Long
        get() = synchronized(accountingLock) {
            (capacity - committedTotal - reservedTotal).coerceAtLeast(0L)
        }

    /** True when [bytes] (unknown/zero sizes always pass) fits the remaining budget. */
    fun canFit(bytes: Long): Boolean =
        bytes <= 0L || bytes <= remainingBytes

    /** Deducts [bytes] actually committed to the app cache, never going below zero. */
    fun consume(bytes: Long) {
        if (bytes <= 0L) return
        synchronized(accountingLock) {
            committedTotal = (committedTotal + bytes).coerceAtMost(capacity)
        }
    }

    /** Creates one operation-scoped reservation sharing this budget's atomic accounting. */
    internal fun newReservation(): PrefetchBudgetReservation =
        PrefetchBudgetReservation(this)

    internal fun reserveBytes(reservation: PrefetchBudgetReservation, bytes: Long): Boolean {
        if (bytes <= 0L) return true
        synchronized(accountingLock) {
            val available = capacity - committedTotal - reservedTotal
            if (bytes > available) return false
            reservedTotal += bytes
            reservation.pendingBytes += bytes
            return true
        }
    }

    internal fun commitReservation(reservation: PrefetchBudgetReservation) {
        synchronized(accountingLock) {
            val committed = reservation.pendingBytes
            if (committed <= 0L) return
            reservedTotal -= committed
            reservation.pendingBytes = 0L
            committedTotal = (committedTotal + committed).coerceAtMost(capacity)
            reservation.settledBytes += committed
        }
    }

    internal fun releaseReservation(reservation: PrefetchBudgetReservation) {
        synchronized(accountingLock) {
            val released = reservation.pendingBytes
            if (released <= 0L) return
            reservedTotal -= released
            reservation.pendingBytes = 0L
        }
    }

    internal fun reservationPendingBytes(reservation: PrefetchBudgetReservation): Long =
        synchronized(accountingLock) { reservation.pendingBytes }

    internal fun reservationSettledBytes(reservation: PrefetchBudgetReservation): Long =
        synchronized(accountingLock) { reservation.settledBytes }
}

/** Operation-scoped view over one [PrefetchDownloadBudget]; all methods are thread-safe. */
internal class PrefetchBudgetReservation internal constructor(
    private val budget: PrefetchDownloadBudget
) {
    internal var pendingBytes: Long = 0L
    internal var settledBytes: Long = 0L

    /** Uncommitted bytes currently held by this reservation (released back to the budget). */
    val reservedBytes: Long get() = budget.reservationPendingBytes(this)

    /** Bytes this reservation has moved into the budget's committed total. */
    val committedBytes: Long get() = budget.reservationSettledBytes(this)

    /** Atomically reserves [bytes] of actual streamed bytes; false leaves the balance unchanged. */
    fun reserve(bytes: Long): Boolean = budget.reserveBytes(this, bytes)

    /** Moves all currently reserved bytes into the budget's committed total; idempotent. */
    fun commit() = budget.commitReservation(this)

    /** Releases all uncommitted bytes; idempotent and never closes the budget for retries. */
    fun releaseAll() = budget.releaseReservation(this)
}

/** Internal control-flow failure: [attachmentKey] does not fit the remaining prefetch budget. */
internal class PrefetchBudgetExceededException(val attachmentKey: String) : Exception()

/**
 * Optional budgeted prefetch entry implemented by [OneDriveFileManager]. A shared
 * [PrefetchDownloadBudget] spans the whole batch; the plain [PrefetchFileResolver] entry stays
 * available for callers that only pass a single per-call ceiling.
 */
interface BudgetedPrefetchFileResolver : PrefetchFileResolver {
    suspend fun ensureCachedForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget
    ): Result<File>

    suspend fun ensureLocalMirrorForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget
    ): Result<File>
}

/**
 * Optional wipe hook for the reader's "仍打开" copies, which deliberately live outside
 * `files/pdf_cache/` (`cacheDir/unverified_local_copies/`). [PdfCacheManager] calls it as part of
 * `clearAllCache`, so "清除全部数据" and every other cache wipe do not leave unverified PDF bytes
 * behind.
 */
interface UnverifiedLocalCopyWiper {
    /** Deletes every staged "仍打开" copy and returns the number of files removed. */
    suspend fun clearUnverifiedLocalCopies(): Int
    suspend fun clearUnverifiedLocalCopiesWithReport(): PdfCacheClearReport = PdfCacheClearReport(deletedFileCount = clearUnverifiedLocalCopies())
}

/**
 * Optional sweep hook for `.part` staging files that a process killed mid-download/mid-copy left
 * inside `files/pdf_cache/`. The cache scan deliberately ignores `.part` files, so without this
 * sweep those bytes are neither reported as cache usage nor bounded by the cache limit.
 * [PdfCacheManager] runs it before measuring, and app startup runs it to reclaim them early.
 */
interface OrphanPartSweeper {
    /** Deletes every orphan `.part` file under the cache root and returns the number removed. */
    suspend fun sweepOrphanPartFiles(): Int
}

/** Keeps [OneDriveFileService.downloadStates] honest after a file disappears or a cache operation
 * removes it: a `Cached` entry may only survive while its file is still a readable regular file. */
interface DownloadStateSynchronizer {
    /** Drops `Cached` states for [attachmentKeys] whose file no longer exists/reads. */
    fun invalidateCachedStates(attachmentKeys: Collection<String>)
    /** Re-probes every `Cached` state and drops the ones whose file is gone/unreadable. */
    fun dropUnreadableCachedStates()
    /** Drops exactly the `Cached` states the latest offline-truth scan found unreadable, without
     * probing again; a newer `Cached` for the same key survives. Default falls back to re-probe. */
    fun dropCachedStates(unreadableStates: Collection<DownloadState.Cached>) {
        if (unreadableStates.isNotEmpty()) dropUnreadableCachedStates()
    }
}
/** Pure state-map update for [DownloadStateSynchronizer.dropCachedStates]: removes exactly the
 * [DownloadState.Cached] instances found unreadable; a newer `Cached` for the same key (different
 * file or size) is not equal to any probed state and stays. */
internal fun dropCachedStatesFrom(
    current: Map<String, DownloadState>, unreadableStates: Collection<DownloadState.Cached>
): Map<String, DownloadState> {
    if (unreadableStates.isEmpty()) return current
    val unreadable = unreadableStates.toSet()
    val staleKeys = current.filter { (_, state) -> state is DownloadState.Cached && state in unreadable }.keys
    if (staleKeys.isEmpty()) return current
    return current - staleKeys
}

/** Small LRU size for [Md5VerificationMemo]; a performance aid, never the source of truth. */
internal const val DEFAULT_MD5_MEMO_ENTRIES = 8

/** Minimum delay between two `Downloading` state copies for the same attachment. */
internal const val DEFAULT_PROGRESS_STATE_INTERVAL_MS = 100L

/** Minimum delay between two post-commit full LRU passes over `pdf_cache/`. */
internal const val POST_COMMIT_EVICT_MIN_INTERVAL_MS = 2_000L

/** How many OneDrive transfers run at the same time by default; the rest wait for a free slot. */
internal const val DEFAULT_MAX_CONCURRENT_DOWNLOADS = 3

/**
 * Longest a queued download waits before it looks again for a free slot or for a cancel that only
 * flipped the operation's flag (a release wakes it at once).
 */
internal const val DOWNLOAD_SLOT_WAIT_SLICE_MS = 250L

/** Hard cap on deferred post-commit evictions; a scan is forced once it is reached. */
internal const val POST_COMMIT_EVICT_MAX_DEFERRED_COMMITS = 8

/** Lower/upper bound for the deferred-bytes budget of a post-commit eviction. */
internal const val POST_COMMIT_EVICT_MIN_DEFERRED_BYTES = 4L * 1024 * 1024
internal const val POST_COMMIT_EVICT_MAX_DEFERRED_BYTES = 64L * 1024 * 1024
