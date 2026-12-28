package io.github.lionelsy.zoteroreader.data.db

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Reads one note row as a version-consistent snapshot.
 * [LibraryDao.loadNoteSafely] calls this inside a Room transaction; the method body repeats the
 * metadata check on its own so the guarantee also holds without a real Room transaction (JVM fakes).
 */
internal suspend fun readNoteSnapshot(
    noteKey: String,
    readMeta: suspend (String) -> NoteMetaWithLengths?,
    readDirect: suspend (String) -> NoteEntity?,
    readHtmlChunk: suspend (String, Int, Int) -> String?,
    readPlainTextChunk: suspend (String, Int, Int) -> String?,
    truncatedHtmlNotice: String,
    maxAttempts: Int = LibraryDao.NOTE_LOAD_MAX_ATTEMPTS
): NoteLoadResult {
    require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
    var attempt = 0
    while (attempt < maxAttempts) {
        attempt++
        val meta = readMeta(noteKey) ?: return NoteLoadResult.MissingOrDeleted
        if (meta.htmlLength + meta.plainTextLength <= LibraryDao.SAFE_DIRECT_NOTE_CHARS) {
            val direct = readDirect(noteKey) ?: return NoteLoadResult.MissingOrDeleted
            return NoteLoadResult.Loaded(direct)
        }
        val body = readChunkedBody(noteKey, meta, readHtmlChunk, readPlainTextChunk)
        val metaAfter = readMeta(noteKey) ?: return NoteLoadResult.MissingOrDeleted
        if (body != null && metaAfter == meta) {
            return NoteLoadResult.Loaded(buildSnapshotNote(meta, body, truncatedHtmlNotice))
        }
    }
    return NoteLoadResult.RetryExhausted
}

private class ChunkedBody(val htmlContent: String, val plainText: String)

private suspend fun readChunkedBody(
    noteKey: String,
    meta: NoteMetaWithLengths,
    readHtmlChunk: suspend (String, Int, Int) -> String?,
    readPlainTextChunk: suspend (String, Int, Int) -> String?
): ChunkedBody? {
    val htmlCap = minOf(meta.htmlLength, LibraryDao.MAX_SAFE_NOTE_HTML_CHARS)
    val htmlBuilder = StringBuilder(htmlCap + 128)
    var offset = 1
    while (offset <= htmlCap) {
        val len = minOf(LibraryDao.NOTE_SUBSTR_CHUNK_CHARS, htmlCap - offset + 1)
        val piece = readHtmlChunk(noteKey, offset, len) ?: return null
        if (piece.codePointCount(0, piece.length) != len) return null
        currentCoroutineContext().ensureActive()
        htmlBuilder.append(piece)
        offset += len
    }
    val plainCap = minOf(meta.plainTextLength, LibraryDao.MAX_SAFE_NOTE_PLAIN_CHARS)
    val plainBuilder = StringBuilder(plainCap)
    offset = 1
    while (offset <= plainCap) {
        val len = minOf(LibraryDao.NOTE_SUBSTR_CHUNK_CHARS, plainCap - offset + 1)
        val piece = readPlainTextChunk(noteKey, offset, len) ?: return null
        if (piece.codePointCount(0, piece.length) != len) return null
        currentCoroutineContext().ensureActive()
        plainBuilder.append(piece)
        offset += len
    }
    return ChunkedBody(htmlBuilder.toString(), plainBuilder.toString())
}

private fun buildSnapshotNote(
    meta: NoteMetaWithLengths,
    body: ChunkedBody,
    truncatedHtmlNotice: String
): NoteEntity {
    val htmlContent = if (meta.htmlLength > LibraryDao.MAX_SAFE_NOTE_HTML_CHARS) {
        body.htmlContent + truncatedHtmlNotice
    } else {
        body.htmlContent
    }
    return NoteEntity(
        key = meta.key,
        parentItemKey = meta.parentItemKey,
        title = meta.title,
        htmlContent = htmlContent,
        plainText = body.plainText,
        dateAdded = meta.dateAdded,
        dateModified = meta.dateModified,
        version = meta.version,
        isDeleted = meta.isDeleted
    )
}
