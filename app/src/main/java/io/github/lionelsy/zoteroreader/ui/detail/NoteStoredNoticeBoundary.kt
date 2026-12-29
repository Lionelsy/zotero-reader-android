package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice

// Older versions stored these Chinese sentences inside NoteEntity.htmlContent. They are matched
// only to replace them with the current UI language on display; no new row ever contains them.
internal const val LEGACY_OVERSIZED_INLINE_IMAGES_HTML =
    "<p><em>（部分超大内嵌图片已省略以保障移动端稳定显示）</em></p>" // not-ui-text: 只用于识别旧版本存库的提示，显示文案来自字符串资源
internal const val LEGACY_NOTE_TRUNCATED_END_HTML =
    "<p><em>（笔记内容过大，已安全截断尾部以保障移动端稳定显示）</em></p>" // not-ui-text: 只用于识别旧版本存库的提示，显示文案来自字符串资源

internal enum class StoredNoteNoticeKind { OVERSIZED_INLINE_IMAGES, TRUNCATED_END }

internal class StoredNoteNotice(
    val kind: StoredNoteNoticeKind,
    val marker: String,
    val legacyHtml: String,
    val textResId: Int
)

/** Single source for stored notice forms; display localizers and boundary stripping share it. */
internal val STORED_NOTE_NOTICES: List<StoredNoteNotice> = listOf(
    StoredNoteNotice(
        kind = StoredNoteNoticeKind.OVERSIZED_INLINE_IMAGES,
        marker = NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER,
        legacyHtml = LEGACY_OVERSIZED_INLINE_IMAGES_HTML,
        textResId = R.string.reader_note_oversized_inline_images_notice
    ),
    StoredNoteNotice(
        kind = StoredNoteNoticeKind.TRUNCATED_END,
        marker = NoteStoredNotice.TRUNCATED_END_MARKER,
        legacyHtml = LEGACY_NOTE_TRUNCATED_END_HTML,
        textResId = R.string.reader_note_oversized_truncated_notice
    )
)

private val STORED_NOTICE_PREFIX_FORMS: List<Pair<String, StoredNoteNoticeKind>> =
    STORED_NOTE_NOTICES
        .filter { it.kind == StoredNoteNoticeKind.OVERSIZED_INLINE_IMAGES }
        .flatMap { notice ->
            listOf(notice.marker + "\n" to notice.kind, notice.legacyHtml + "\n" to notice.kind)
        }

private val STORED_NOTICE_SUFFIX_FORMS: List<Pair<String, StoredNoteNoticeKind>> =
    STORED_NOTE_NOTICES
        .filter { it.kind == StoredNoteNoticeKind.TRUNCATED_END }
        .flatMap { notice ->
            listOf("\n" + notice.marker to notice.kind, "\n" + notice.legacyHtml to notice.kind)
        }

internal data class StoredNoticeBoundary(
    val prefix: String,
    val suffix: String,
    val bodyStart: Int,
    val bodyEnd: Int,
    val prefixKind: StoredNoteNoticeKind?,
    val suffixKind: StoredNoteNoticeKind?
) {
    val hasPrefix: Boolean get() = prefixKind != null
    val hasSuffix: Boolean get() = suffixKind != null
    val hasFraming: Boolean get() = hasPrefix || hasSuffix
}

/**
 * Exact stored-notice framing contract: only the canonical parser-written prefix/suffix (current
 * language-neutral marker or older Chinese sentence, each with its single LF separator) is
 * separated before HTML tokenization. A suffix preceded by CRLF still matches because it ends
 * with LF (the CR stays in the body tail, and `prefix + bodyOf(raw) + suffix == raw` still
 * holds); a prefix written with CRLF does not match and is not stripped. Never matches mid-body
 * markers, extra attributes or bare markers without the LF separator. Unframed input is not
 * copied.
 */
internal fun splitStoredNoticeBoundary(rawHtml: String): StoredNoticeBoundary {
    val prefixMatch = STORED_NOTICE_PREFIX_FORMS.firstOrNull { rawHtml.startsWith(it.first) }
    val suffixMatch = STORED_NOTICE_SUFFIX_FORMS.firstOrNull { rawHtml.endsWith(it.first) }
    if (prefixMatch == null && suffixMatch == null) {
        return StoredNoticeBoundary("", "", 0, rawHtml.length, null, null)
    }
    val prefixForm = prefixMatch?.first ?: ""
    val prefixKind = prefixMatch?.second
    val candidateSuffix = suffixMatch?.first ?: ""
    val suffixKind = suffixMatch?.second
    val usableSuffix = suffixKind != null && prefixForm.length + candidateSuffix.length <= rawHtml.length
    return StoredNoticeBoundary(
        prefix = prefixForm,
        suffix = if (usableSuffix) candidateSuffix else "",
        bodyStart = prefixForm.length,
        bodyEnd = rawHtml.length - if (usableSuffix) candidateSuffix.length else 0,
        prefixKind = prefixKind,
        suffixKind = if (usableSuffix) suffixKind else null
    )
}

internal fun StoredNoticeBoundary.bodyOf(rawHtml: String): String =
    if (!hasFraming) rawHtml else rawHtml.substring(bodyStart, bodyEnd)
