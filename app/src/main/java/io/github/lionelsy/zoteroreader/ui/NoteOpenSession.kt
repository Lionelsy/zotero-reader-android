package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import kotlinx.coroutines.Job

/**
 * Red-phase scaffold for the full-screen note open coordinator.
 *
 * It keeps only the constructor surface and the old behavior of the note open path: blank keys
 * and a blocked session are ignored, every open launches an independent load, stale clear epochs
 * are discarded, and no loading placeholder is published. It does not track or cancel the
 * previous job and has no request generation; the implementation phase replaces this class.
 */
data class NoteLoadingTarget(
    val noteKey: String,
    val parentItemTitle: String?
)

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
    fun open(noteKey: String, parentItemTitle: String?) {
        if (noteKey.isBlank()) return
        if (isBlocked()) return
        val startedEpoch = currentEpoch()
        launch {
            val loaded = loadNote(noteKey)
            if (isStaleEpoch(startedEpoch)) return@launch
            if (loaded != null) {
                publishTarget(
                    NoteViewerTarget(note = loaded, parentItemTitle = parentItemTitle)
                )
            } else {
                publishUnavailable()
            }
        }
    }

    fun close() {
        publishTarget(null)
    }

    fun reset() {
        publishTarget(null)
    }

    fun showDirect(note: NoteEntity, parentItemTitle: String?) {
        publishTarget(NoteViewerTarget(note = note, parentItemTitle = parentItemTitle))
    }
}
