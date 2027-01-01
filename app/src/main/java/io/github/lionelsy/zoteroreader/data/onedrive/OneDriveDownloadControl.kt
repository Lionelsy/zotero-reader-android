package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Time-window coalescing for `Downloading` state copies.
 *
 * Every byte-progress callback copies the whole `downloadStates` map and re-renders each observer;
 * a fast transfer produces a burst of them even though the Graph client already coalesces to a
 * 512 KiB / 200 ms step. Events inside [minIntervalMillis] are merged into the next published copy.
 * Milestone events are never deferred or dropped: the first event of a transfer, a change of
 * `totalBytes` (unknown -> known), a restart (`bytesRead` moving backwards) and the final 100%
 * event are always published. Terminal states bypass this gate entirely.
 */
internal class DownloadProgressGate(
    private val minIntervalMillis: Long = DEFAULT_PROGRESS_STATE_INTERVAL_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private var lastPublishedAtMs: Long? = null

    /** Last byte offset seen, published or merged: a restart is judged against real progress. */
    private var lastObservedBytesRead: Long = -1L
    private var lastTotalBytes: Long = Long.MIN_VALUE

    @Synchronized
    fun shouldPublish(bytesRead: Long, totalBytes: Long): Boolean {
        val nowMs = clock()
        val previousAtMs = lastPublishedAtMs
        val firstEvent = previousAtMs == null
        val totalChanged = totalBytes != lastTotalBytes
        val restarted = bytesRead < lastObservedBytesRead
        val completed = totalBytes > 0L && bytesRead >= totalBytes && bytesRead != lastObservedBytesRead
        val windowElapsed = previousAtMs == null || nowMs - previousAtMs >= minIntervalMillis
        // Track every observed offset even when this event is merged away, so a later lower offset
        // is still recognised as a restart.
        lastObservedBytesRead = bytesRead
        lastTotalBytes = totalBytes
        if (!firstEvent && !totalChanged && !restarted && !completed && !windowElapsed) {
            return false
        }
        lastPublishedAtMs = nowMs
        return true
    }

    @Synchronized
    fun reset() {
        lastPublishedAtMs = null
        lastObservedBytesRead = -1L
        lastTotalBytes = Long.MIN_VALUE
    }
}

/** Why a download is waiting before its next attempt, shown instead of a bare 0/-1 progress. */
enum class DownloadWaitReason {
    /** Graph answered 429/503; the wait honours the server's Retry-After. */
    THROTTLED,

    /** A transport failure (timeout/reset/truncated body) is being replayed. */
    TRANSIENT,

    /** Every transfer slot is taken by other downloads; this one starts as soon as one frees. */
    QUEUED;

    fun label(strings: AppStrings): String = when (this) {
        THROTTLED -> strings[R.string.data_onedrive_file_wait_reason_throttled]
        TRANSIENT -> strings[R.string.data_onedrive_file_wait_reason_transient]
        QUEUED -> strings[R.string.data_onedrive_file_wait_reason_queued]
    }
}

/** Rounds a millisecond remainder up to the whole seconds a human would count. */
internal fun waitRemainingSeconds(remainingMillis: Long): Long =
    ((remainingMillis.coerceAtLeast(0L) + 999L) / 1000L).coerceAtLeast(1L)

/** "OneDrive 请求过于频繁，约 5 秒后自动重试" — reason plus the remaining wait. */
internal fun formatDownloadWaitLabel(
    reason: DownloadWaitReason,
    remainingMillis: Long,
    strings: AppStrings
): String {
    val seconds = waitRemainingSeconds(remainingMillis)
    return strings.plural(
        R.plurals.data_onedrive_file_wait_label,
        seconds.toInt(),
        reason.label(strings),
        seconds
    )
}

/**
 * Observable "why is this download not moving" state, published while [OneDriveFileManager] waits
 * out a Retry-After/backoff. Exposes the reason and the remaining wait, so the UI no longer has to
 * render only `Downloading(0, -1)` (which means "no byte progress and no known total").
 */
data class DownloadWaitNotice(
    val attachmentKey: String,
    val reason: DownloadWaitReason,
    val attempt: Int,
    val totalMillis: Long,
    val remainingMillis: Long
) {
    /** A queued download has no countdown, so it is described by its reason alone. */
    fun label(strings: AppStrings): String =
        if (reason == DownloadWaitReason.QUEUED) {
            reason.label(strings)
        } else {
            formatDownloadWaitLabel(reason, remainingMillis, strings)
        }
}

/**
 * Optional hook implemented by [OneDriveFileManager]: exposes the current download wait notices,
 * i.e. why a download is paused and how long remains. Services that do not publish waits simply do
 * not implement it; callers cast and fall back to no notices.
 */
interface DownloadWaitNoticeSource {
    val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>>
}

/**
 * Optional hook implemented by [OneDriveFileManager]: deleting a cached file must drop its
 * memoized MD5 verification, so a later re-download is never validated against a stale digest.
 * Services that do not verify digests simply do not implement it; callers cast and skip.
 */
interface CachedDigestMemoInvalidator {
    fun invalidateCachedDigest(path: String)
    fun invalidateCachedDigestsUnder(directory: File)
    fun invalidateAllCachedDigests()
}

/**
 * Remembers a full-file MD5 read per unchanged file, keyed by canonical path plus the
 * `(size, lastModified)` fingerprint it was computed for.
 *
 * Reader switches reopen the same PDF repeatedly; without this every open re-reads the whole file
 * (potentially hundreds of MB) just to confirm a cache hit. A file rewritten in place gets a new
 * mtime and is re-hashed; [hashCount] is the observable tests use to prove repeat hits do not
 * re-read. Entries are only kept for files with a positive size and a real mtime.
 */
internal class Md5VerificationMemo(
    private val maxEntries: Int = DEFAULT_MD5_MEMO_ENTRIES
) {
    private data class Entry(
        val sizeBytes: Long,
        val lastModified: Long,
        val md5: String
    )

    /** Insertion-ordered; a hit re-inserts its key so the oldest verification is evicted first. */
    private val entries = LinkedHashMap<String, Entry>()

    /**
     * Full-file digest verifications recorded so far, i.e. one per file actually read. Tests use
     * this counter to prove that repeat hits on an unchanged file do not re-read it.
     */
    var hashCount: Int = 0
        private set

    @Synchronized
    fun cachedMd5(canonicalPath: String, sizeBytes: Long, lastModified: Long): String? {
        if (sizeBytes <= 0L || lastModified <= 0L) return null
        val entry = entries.remove(canonicalPath) ?: return null
        if (entry.sizeBytes != sizeBytes || entry.lastModified != lastModified) return null
        entries[canonicalPath] = entry
        return entry.md5
    }

    @Synchronized
    fun recordVerification(
        canonicalPath: String,
        sizeBytes: Long,
        lastModified: Long,
        md5: String
    ) {
        hashCount++
        if (sizeBytes <= 0L || lastModified <= 0L) return
        entries.remove(canonicalPath)
        entries[canonicalPath] = Entry(sizeBytes, lastModified, md5)
        while (entries.size > maxEntries) {
            val eldest = entries.keys.firstOrNull() ?: break
            entries.remove(eldest)
        }
    }

    @Synchronized
    fun invalidate(canonicalPath: String) {
        entries.remove(canonicalPath)
    }

    @Synchronized
    fun invalidateUnder(directory: File) {
        val root = runCatching { directory.canonicalPath }.getOrDefault(directory.absolutePath)
        val prefix = root.trimEnd(File.separatorChar) + File.separator
        for (key in entries.keys.toList()) {
            if (key.startsWith(prefix)) entries.remove(key)
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun entryCount(): Int = entries.size
}

/** Upper bound for waiting on cooperative download/SAF-copy cancellation before a cache wipe. */
const val DEFAULT_DOWNLOAD_QUIESCE_TIMEOUT_MS = 10_000L

/**
 * Quiescing contract implemented by [OneDriveFileManager] for cache wipes and "clear all".
 *
 * Deliberately not part of the public [OneDriveFileService] contract: callers that hold only that
 * interface (including test fakes) simply skip the cast in [PdfCacheManager]. A download or SAF
 * mirror copy cannot always be interrupted inside a blocking OkHttp/`InputStream.read` call, so
 * [cancelAllDownloadsAndAwait] combines a cooperative cancel flag with a bounded wait for the
 * coroutine to leave its file/DB write section.
 */
interface DownloadQuiescer {
    /** Rejects new resolve/download work so a wipe cannot race a newly started download. */
    fun beginClear()

    /** Re-allows work after the wipe. Idempotent. */
    fun endClear()

    /** Signals every in-flight download / SAF copy to stop. */
    fun cancelAllDownloads()

    /** Cancels every in-flight download / SAF copy, then waits (bounded) for them to exit. */
    suspend fun cancelAllDownloadsAndAwait(
        timeoutMillis: Long = DEFAULT_DOWNLOAD_QUIESCE_TIMEOUT_MS
    ): Boolean

    /** Waits (bounded) until no operation for [attachmentKey] is running. */
    suspend fun awaitDownloadIdle(
        attachmentKey: String,
        timeoutMillis: Long = DEFAULT_DOWNLOAD_QUIESCE_TIMEOUT_MS
    ): Boolean

    /** Keys with an operation still running, for the cache-wipe diagnostic log. */
    fun activeOperationKeys(): List<String>
}

/**
 * Per-attachment cache-removal gate implemented by [OneDriveFileManager]. It is checked inside
 * the same `operationLock` as operation registration, so a direct resolve/download call cannot
 * slip in between "cancel this key" and the deletion of its cache directory.
 */
interface KeyDownloadQuiescer {
    /** Rejects new work for [attachmentKey] and marks in-flight work as a cache-wipe cancel. */
    fun beginKeyClear(attachmentKey: String)

    /** Re-allows work for [attachmentKey] after a removal. Idempotent. */
    fun endKeyClear(attachmentKey: String)

    /** Marks in-flight work for [attachmentKey] as a cache-wipe cancel without closing the gate. */
    fun cancelKeyDownloadsForCacheWipe(attachmentKey: String)
}

/**
 * Tells every download handle the registry holds to stop.
 *
 * Downloads remove themselves from the registry as they finish, and the caller has just told the
 * running ones to stop, so an entry can disappear while the registry is being read: the registry
 * is only ever iterated, never counted first. `toList()` is not safe here. For a one-element
 * collection it reads `size` and then the first element, and the last download finishing between
 * the two made "clear all data" throw `NoSuchElementException`.
 */
internal fun cancelRegisteredDownloads(handles: Collection<ActiveDownloadHandle>) {
    handles.forEach { it.cancel() }
}

/**
 * Failure reporting for a download nobody is waiting for. A PDF that downloads in the background
 * (its open intent moved to another PDF, or the reader was closed) must not raise a dialog or a
 * snackbar over what the user is reading now; its outcome belongs on its own attachment card.
 *
 * The manager already publishes `DownloadState.Failed` for every transfer failure itself. Only a
 * local-folder copy that contradicts Zotero's checksum is reported as a typed exception instead
 * (the reader open turns it into a dialog), so that one is published here.
 */
interface DetachedDownloadFailurePublisher {
    /**
     * Records [error] as the published state of [attachmentKey]. A running download is not touched,
     * and neither is a copy that is downloading or already cached: the card keeps whichever state
     * is newer than this late result.
     */
    fun publishDetachedFailure(attachmentKey: String, error: Throwable)
}

/**
 * Scoped cancellation contract implemented by [OneDriveFileManager]. Unlike
 * [OneDriveFileService.cancelDownload], which cancels every operation for a key, these methods
 * stop only the operation identified by its owning coroutine job or the current transfer handle.
 */
interface ScopedDownloadCanceller {
    /** Cancels only the operation for [attachmentKey] registered by [ownerJob], queued included. */
    fun cancelOperation(attachmentKey: String, ownerJob: Job): Boolean

    /** Cancels only the transfer currently holding the download handle for [attachmentKey]. */
    fun cancelActiveDownload(attachmentKey: String): Boolean

    /** Cancels every operation owned by [ownerJob] (or its coroutine children) across keys. */
    fun cancelOperationsOwnedBy(ownerJob: Job): Int
}

/** Points in the download commit where tests may pause the operation (see `onDownloadCommitCheckpoint`). */
internal enum class DownloadCommitCheckpoint {
    /** The staged file has atomically replaced the cached target; the metadata row is not written yet. */
    FILE_REPLACED,

    /** The metadata row now points at the committed target. */
    CACHE_POINTER_WRITTEN
}

/**
 * One in-flight [OneDriveFileManager.ensureCachedAttachment] / [redownloadAttachment] call,
 * including its wait for the per-key mutex. A cancelled operation must not write cache metadata or
 * leave a `.part` file behind; [done] lets the clear path wait for the coroutine to exit even when
 * it is blocked inside an OkHttp call or a SAF stream read.
 */
internal class ActiveOperation(
    val attachmentKey: String,
    val ownerJob: Job? = null
) {
    val done = CompletableDeferred<Unit>()

    @Volatile
    var isCancelled: Boolean = false
        private set

    /** Whether a cancel discards a file that this operation already committed to the cache. */
    @Volatile
    var discardsCommittedFileOnCancel: Boolean = false
        private set

    @Volatile
    private var downloadHandle: ActiveDownloadHandle? = null

    @Volatile
    var partFile: File? = null

    fun attachHandle(handle: ActiveDownloadHandle) {
        downloadHandle = handle
        // Cancellation may have arrived before the handle existed; propagate it now.
        if (isCancelled) handle.cancel()
    }

    /** The transfer handle currently attached to this operation, if it reached the download step. */
    fun currentDownloadHandle(): ActiveDownloadHandle? = downloadHandle

    fun cancel() {
        isCancelled = true
        downloadHandle?.cancel()
        partFile?.let { file ->
            runCatching { if (file.exists()) file.delete() }
        }
    }

    /** Cancels for a cache wipe or clear-all, which must remove an already committed file too. */
    fun cancelForCacheWipe() {
        discardsCommittedFileOnCancel = true
        cancel()
    }

    fun finish() {
        done.complete(Unit)
    }
}

/**
 * What one attachment's latest row says about a canonical cache path. Shared by the orphan
 * recheck in [PdfCacheEvictor.evictWithOutcome] and by [PdfCacheManager.removeStaleCachePaths]:
 * both ask the same question — does the key's latest row still vouch for this file? — and must
 * answer it the same way.
 */
internal sealed interface LiveCachePointer {
    /** Row missing, tombstoned or without a pointer: nothing to protect. */
    object None : LiveCachePointer

    /** A live, non-blank pointer that cannot be canonicalized: cannot prove the path is safe. */
    object Unresolvable : LiveCachePointer

    /** A live pointer resolved to [canonicalPath]. */
    data class Resolved(val canonicalPath: String) : LiveCachePointer

    /** Whether the pointer may still reference [canonicalTargetPath] (conservative for [Unresolvable]). */
    fun mayReference(canonicalTargetPath: String): Boolean = when (this) {
        None -> false
        Unresolvable -> true
        is Resolved -> canonicalPath == canonicalTargetPath
    }
}

/** Result of one best-effort row lookup: [Failed] is an ordinary read error, not "no row". */
internal sealed interface RowRead {
    data class Found(val row: AttachmentEntity?) : RowRead
    object Failed : RowRead
}

/** Canonical path or null when the file system refuses to resolve it (symlink loop, etc.). */
internal fun canonicalPathOrNull(file: File): String? =
    try {
        file.canonicalFile.path
    } catch (_: Exception) {
        null
    }

/** Maps a latest row through [LiveCachePointer]; tombstoned rows and blank pointers are [None]. */
internal fun liveCachePointerOf(row: AttachmentEntity?): LiveCachePointer {
    val live = row?.takeIf { !it.isDeleted } ?: return LiveCachePointer.None
    val path = live.localCachePath
    if (path.isNullOrBlank()) return LiveCachePointer.None
    val canonical = canonicalPathOrNull(File(path)) ?: return LiveCachePointer.Unresolvable
    return LiveCachePointer.Resolved(canonical)
}

/**
 * Reads one attachment row for a deletion decision. Cancellation and `Error` propagate unchanged;
 * any other failure becomes [RowRead.Failed] so the caller skips the deletion conservatively
 * instead of mistaking the failure for "no row".
 */
internal suspend fun readRowSafely(
    metadataStore: AttachmentCacheMetadataStore,
    attachmentKey: String
): RowRead = try {
    RowRead.Found(metadataStore.getAttachmentByKey(attachmentKey))
} catch (ce: CancellationException) {
    throw ce
} catch (e: Error) {
    throw e
} catch (_: Exception) {
    RowRead.Failed
}
