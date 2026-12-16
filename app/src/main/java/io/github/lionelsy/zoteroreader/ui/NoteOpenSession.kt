package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import kotlinx.coroutines.Job

data class NoteLoadingTarget(
    val noteKey: String,
    val parentItemTitle: String?
)

/**
 * Owns the full-screen note open path: at most one keyed load is in flight, and only the newest
 * request may publish loading state, a reader target or the unavailable notice.
 *
 * A newer [open], [close], [reset] or [showDirect] invalidates the current request before its job
 * is cancelled, so a blocking SQLite read that ignores cancellation still cannot publish after it
 * was superseded. Main dispatcher only: the request, the active job and the published UI state
 * are mutated without locking.
 */
internal class NoteOpenSession(
    private val launch: (suspend () -> Unit) -> Job,
    private val loadNote: suspend (String) -> NoteEntity?,
    private val currentEpoch: () -> Long,
    private val isStaleEpoch: (Long) -> Boolean,
    private val isBlocked: () -> Boolean,
    private val publishLoading: (NoteLoadingTarget?) -> Unit,
    private val publishTarget: (NoteViewerTarget?) -> Unit,
    private val publishUnavailable: () -> Unit
) {
    private data class Request(
        val id: Long,
        val noteKey: String,
        val parentItemTitle: String?,
        val startedEpoch: Long
    )

    private var nextId: Long = 0L
    private var current: Request? = null
    private var activeJob: Job? = null

    fun open(noteKey: String, parentItemTitle: String?) {
        if (noteKey.isBlank()) return
        if (isBlocked()) return
        val request = Request(
            id = ++nextId,
            noteKey = noteKey,
            parentItemTitle = parentItemTitle,
            startedEpoch = currentEpoch()
        )
        // Invalidate the superseded request before cancelling its job (the same order as the PDF
        // reader coordinator): even a read that ignores cancellation cannot publish afterwards.
        current = request
        cancelActiveJob()
        publishLoading(NoteLoadingTarget(noteKey = noteKey, parentItemTitle = parentItemTitle))
        publishTarget(null)
        val job = launch {
            val loaded = loadNote(noteKey)
            if (current !== request) return@launch
            if (isStaleEpoch(request.startedEpoch)) {
                if (current === request) {
                    current = null
                    activeJob = null
                    publishLoading(null)
                }
                return@launch
            }
            current = null
            activeJob = null
            if (loaded != null) {
                publishTarget(NoteViewerTarget(note = loaded, parentItemTitle = parentItemTitle))
                publishLoading(null)
            } else {
                publishLoading(null)
                publishUnavailable()
            }
        }
        // A launch that completed synchronously already cleared [current]; never keep a stale
        // job handle for it.
        if (current === request) {
            activeJob = job
        }
    }

    /** Closes the reader and cancels any in-flight load so a late result cannot reopen it. */
    fun close() {
        invalidate()
        publishTarget(null)
        publishLoading(null)
    }

    /** Same as [close], for account switches and "clear all data". */
    fun reset() {
        invalidate()
        publishTarget(null)
        publishLoading(null)
    }

    /** Opens an already-loaded note, cancelling and discarding any keyed load in flight. */
    fun showDirect(note: NoteEntity, parentItemTitle: String?) {
        invalidate()
        publishLoading(null)
        publishTarget(NoteViewerTarget(note = note, parentItemTitle = parentItemTitle))
    }

    private fun invalidate() {
        current = null
        cancelActiveJob()
    }

    private fun cancelActiveJob() {
        val job = activeJob
        activeJob = null
        job?.cancel()
    }
}
