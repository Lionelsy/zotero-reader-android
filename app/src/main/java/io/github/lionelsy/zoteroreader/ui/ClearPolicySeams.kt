package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pure staleness policy shared by every async write-back guard.
 *
 * A result may only write credentials/cache pointers/reader state when it belongs to the current
 * clear generation and no clear is running. `startedWhileClearing` covers a writer that was
 * started after the generation was bumped but during the clear window (e.g. a browser OAuth
 * callback that arrived while the wipe was in progress).
 *
 * Kept free of Android and coroutine types so the policy itself can be unit-tested on the JVM.
 */
internal fun isStaleClearResult(
    resultEpoch: Long,
    currentEpoch: Long,
    startedWhileClearing: Boolean = false,
    clearingNow: Boolean = false
): Boolean = startedWhileClearing || clearingNow || resultEpoch != currentEpoch

/** One in-flight ViewModel writer: a named task plus the attachment whose download it owns. */
internal data class ClearableWriter(
    val name: String,
    val job: Job,
    val attachmentKey: String?
)

/**
 * Registry of every ViewModel coroutine that can write credentials, cache pointers, the library
 * database or the PDF reader state.
 *
 * "Clear all" must stop these writers *before* wiping data. Cancelling alone is not enough: a
 * blocking OkHttp call or a SAF `InputStream.read` cannot be interrupted mid-block, so the
 * coroutine may still run its write after `cancel()`. [stopAll] therefore cancels first and then
 * joins; once it returns, every writer has finished and any write it made has landed on disk/db
 * before the wipe, so the wipe removes it instead of racing it.
 *
 * Deliberately free of Android types so the order (cancel all, then join all, including jobs that
 * are already cancelling) can be exercised by a plain JVM test.
 */
internal class ClearAllWriters {

    private data class Entry(val name: String, val attachmentKey: String?)

    private val entries = LinkedHashMap<Job, Entry>()

    @Synchronized
    fun track(name: String, job: Job, attachmentKey: String? = null) {
        entries[job] = Entry(name, attachmentKey)
    }

    @Synchronized
    fun untrack(job: Job) {
        entries.remove(job)
    }

    @Synchronized
    fun size(): Int = entries.size

    /**
     * Cancels every tracked writer, asks the file service to abort the downloads they own, then
     * joins them all. Jobs that are already cancelling are joined too: `isActive == false` only
     * means cancellation was requested, not that the blocking section returned.
     *
     * The join is bounded: a SAF `InputStream.read` against a stuck DocumentsProvider cannot be
     * interrupted, and an unbounded join would freeze "clear all" (and its UI lock) forever. After
     * [joinTimeoutMillis] the wipe proceeds anyway; a late writer is then rejected by the clear
     * epoch, and anything it wrote before that is removed by the wipe.
     *
     * Returns the names of the writers that were still running, for the clear-all diagnostics
     * breadcrumb (and for a JVM test that asserts every writer was cancelled and joined).
     */
    suspend fun stopAll(
        joinTimeoutMillis: Long = DEFAULT_JOIN_TIMEOUT_MS,
        except: Job? = null,
        cancelAttachmentDownload: (String) -> Unit
    ): List<String> {
        val pending = synchronized(this) {
            entries
                .filterKeys { !it.isCompleted && it !== except }
                .map { (job, entry) -> ClearableWriter(entry.name, job, entry.attachmentKey) }
        }
        // A cooperative download loop checks its handle at the next chunk. Signal it before
        // `cancel()` so a coroutine that ignores cancellation stops copying as early as possible.
        pending.mapNotNull { it.attachmentKey }.distinct().forEach(cancelAttachmentDownload)
        pending.forEach { it.job.cancel() }
        pending.forEach { writer ->
            withTimeoutOrNull(joinTimeoutMillis) { writer.job.join() }
        }
        synchronized(this) { pending.forEach { entries.remove(it.job) } }
        return pending.map { it.name }
    }

    companion object {
        /** Upper bound for one writer join; generous enough for a slow disk, bounded for a hang. */
        internal const val DEFAULT_JOIN_TIMEOUT_MS = 5_000L
    }
}

/**
 * Single-owner coordinator for the one PDF open/switch request that may commit a reader session.
 *
 * Every new open or switch call [begin]s a new request, which immediately supersedes the previous
 * one: the previous coroutine may still be finishing a blocking download/hash, but
 * [isCurrent] is false, so it must not write the session, clear the download overlay, or show its
 * own failure. The progress target is owned by the same request, so an older switch can never
 * clear a newer switch's progress.
 *
 * All methods are called from the main dispatcher only; the class is free of Android/coroutine
 * types so the A→B→C ordering can be unit-tested on the JVM.
 */
internal class ReaderRequestCoordinator {

    enum class Kind { OPEN, SWITCH }

    data class Request(val id: Long, val kind: Kind, val attachmentKey: String)

    data class Snapshot(val current: Request?, val progressTargetKey: String?)

    private var nextId: Long = 0L
    private var current: Request? = null
    private var progressTargetKey: String? = null

    /** Starts a new request and invalidates every older one. Clears the old progress target. */
    fun begin(kind: Kind, attachmentKey: String): Request {
        val request = Request(++nextId, kind, attachmentKey)
        current = request
        progressTargetKey = null
        return request
    }

    fun currentRequest(): Request? = current

    /**
     * The request still in flight for [attachmentKey], or null. A second tap on the PDF that has
     * the intent keeps that request (it only refines where the reader lands); the download is not
     * the request's to stop, see [PdfFileTaskCoordinator].
     */
    fun inFlightFor(attachmentKey: String): Request? =
        current?.takeIf { it.attachmentKey == attachmentKey }

    /** True only for the most recently begun request. */
    fun isCurrent(request: Request?): Boolean = request != null && current == request

    /**
     * Publishes the download overlay only for the owning switch request. Returns false when
     * [request] was superseded (or is an open request, which never owns switch progress).
     */
    fun publishProgress(request: Request, targetAttachmentKey: String): Boolean {
        if (!isCurrent(request) || request.kind != Kind.SWITCH) return false
        progressTargetKey = targetAttachmentKey
        return true
    }

    /** Clears progress only when [request] still owns it; never touches a newer attempt's progress. */
    fun clearProgress(request: Request): Boolean {
        if (!isCurrent(request)) return false
        if (progressTargetKey == null) return false
        progressTargetKey = null
        return true
    }

    /**
     * Ends [request] if it is current. Returns false for a superseded request so its late
     * completion cannot clear the active progress.
     */
    fun finish(request: Request): Boolean {
        if (!isCurrent(request)) return false
        current = null
        progressTargetKey = null
        return true
    }

    /** Invalidates whatever is in flight (closing the reader). Returns the request that was active. */
    fun reset(): Request? {
        val previous = current
        current = null
        progressTargetKey = null
        return previous
    }

    fun snapshot(): Snapshot = Snapshot(current, progressTargetKey)
}

/**
 * Registers a ViewModel writer with [clearableWriters] and removes it on completion. The
 * registration happens right after `launch`, on the main thread, before any suspension can
 * expose the job to a clear-all running on the same dispatcher.
 */
internal fun launchTrackedClearableWriter(
    scope: CoroutineScope,
    exceptionHandler: CoroutineExceptionHandler,
    clearableWriters: ClearAllWriters,
    name: String,
    attachmentKey: String? = null,
    block: suspend () -> Unit
): Job {
    val job = scope.launch(exceptionHandler) { block() }
    clearableWriters.track(name, job, attachmentKey)
    job.invokeOnCompletion { clearableWriters.untrack(job) }
    return job
}

/**
 * The composite library epoch: the clear-all generation lives in the upper 32 bits and the
 * Zotero account generation in the lower 32 bits, so either advancing invalidates older async
 * results while the same composite stays current.
 */
internal fun composeLibraryEpoch(clearAllEpoch: Long, zoteroAccountEpoch: Long): Long =
    (clearAllEpoch shl 32) or (zoteroAccountEpoch and 0xffffffffL)

/** True when the composite library epoch moved on after [startedEpoch] was captured. */
internal fun isStaleLibraryEpoch(startedEpoch: Long, currentEpoch: Long): Boolean =
    isStaleClearResult(resultEpoch = startedEpoch, currentEpoch = currentEpoch)
