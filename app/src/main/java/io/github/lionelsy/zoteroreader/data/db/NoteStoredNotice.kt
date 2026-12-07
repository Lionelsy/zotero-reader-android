package io.github.lionelsy.zoteroreader.data.db

/**
 * Language-neutral markers kept inside [NoteEntity.htmlContent] when a note was too large to store
 * in full.
 *
 * The parser writes these instead of a localized sentence so the stored row carries no language:
 * the reader replaces them with the current UI language every time the note is shown, including
 * rows written by older versions (which stored the Chinese sentence itself).
 *
 * Shape matters: an empty `<p>` with a `data-` attribute survives
 * `io.github.lionelsy.zoteroreader.ui.detail.sanitizeNoteHtml` unchanged, while an HTML comment
 * would be stripped by it.
 */
object NoteStoredNotice {
    /** Prepended when oversized inline base64 images were removed from the note body. */
    const val OVERSIZED_INLINE_IMAGES_MARKER =
        """<p data-zoterood-note-notice="oversized-inline-images"></p>"""

    /** Appended when the note body still exceeded the storage budget after that removal. */
    const val TRUNCATED_END_MARKER =
        """<p data-zoterood-note-notice="truncated-end"></p>"""
}
