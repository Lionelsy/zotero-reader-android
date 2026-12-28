package io.github.lionelsy.zoteroreader.data.db

/**
 * Outcome of [LibraryDao.loadNoteSafely]: one version-consistent snapshot or an explicit failure
 * that callers must not confuse with an empty body.
 */
sealed interface NoteLoadResult {
    /** Complete snapshot read from one stable row version (subject to the existing size caps). */
    data class Loaded(val note: NoteEntity) : NoteLoadResult

    /** The row does not exist, or was physically deleted before the read finished. */
    data object MissingOrDeleted : NoteLoadResult

    /** The row kept changing on every bounded attempt; no body is returned. */
    data object RetryExhausted : NoteLoadResult
}
