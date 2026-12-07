package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The oversized-note notices are stored language-neutral and localized on display, including rows
 * written by older versions that stored the Chinese sentence itself.
 */
class NoteNoticeLocalizationTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private val newMarkerHtml =
        NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER + "\n" +
            "<p>Body</p>\n" +
            NoteStoredNotice.TRUNCATED_END_MARKER

    private val legacyChineseHtml =
        "<p><em>（部分超大内嵌图片已省略以保障移动端稳定显示）</em></p>\n" +
            "<p>Body</p>\n" +
            "<p><em>（笔记内容过大，已安全截断尾部以保障移动端稳定显示）</em></p>"

    private fun imagesNotice(strings: AppStrings): String =
        strings[R.string.reader_note_oversized_inline_images_notice]

    private fun truncatedNotice(strings: AppStrings): String =
        strings[R.string.reader_note_oversized_truncated_notice]

    @Test
    fun newMarkersBecomeCopyInTheCurrentUiLanguage() {
        val chineseHtml = localizeNoteNotices(newMarkerHtml, chinese)
        assertTrue(chineseHtml.contains("<p><em>${imagesNotice(chinese)}</em></p>"))
        assertTrue(chineseHtml.contains("<p><em>${truncatedNotice(chinese)}</em></p>"))
        assertFalse(chineseHtml.contains("data-zoterood-note-notice"))

        val englishHtml = localizeNoteNotices(newMarkerHtml, english)
        assertTrue(englishHtml.contains("<p><em>${imagesNotice(english)}</em></p>"))
        assertTrue(englishHtml.contains("<p><em>${truncatedNotice(english)}</em></p>"))
        assertFalse(englishHtml.contains("部分超大内嵌图片"))
        assertFalse(englishHtml.contains("笔记内容过大"))
        assertFalse(englishHtml.contains("data-zoterood-note-notice"))
    }

    @Test
    fun olderChineseNoticesAreReplacedWithoutMigratingTheRow() {
        val chineseHtml = localizeNoteNotices(legacyChineseHtml, chinese)
        assertTrue(chineseHtml.contains(imagesNotice(chinese)))
        assertTrue(chineseHtml.contains(truncatedNotice(chinese)))

        val englishHtml = localizeNoteNotices(legacyChineseHtml, english)
        assertTrue(englishHtml.contains(imagesNotice(english)))
        assertTrue(englishHtml.contains(truncatedNotice(english)))
        assertFalse("the old stored Chinese must not survive an English UI", englishHtml.contains("部分超大内嵌图片"))
        assertFalse(englishHtml.contains("笔记内容过大"))
    }

    @Test
    fun htmlWithoutNoticesIsLeftUntouched() {
        val body = "<p>An ordinary note with no omission notice.</p>"
        assertEquals(body, localizeNoteNotices(body, chinese))
        assertEquals(body, localizeNoteNotices(body, english))
        assertEquals(body, localizeNoteNotices(body, english, plainText = true))
    }

    @Test
    fun plainTextModeReturnsTheSentenceWithoutMarkup() {
        val plain = localizeNoteNotices(newMarkerHtml, english, plainText = true)
        assertTrue(plain.contains(imagesNotice(english)))
        assertTrue(plain.contains(truncatedNotice(english)))
        assertFalse(plain.contains("<p><em>"))
        assertFalse(plain.contains("<em>"))
        assertFalse(plain.contains("data-zoterood-note-notice"))

        val legacyPlain = localizeNoteNotices(legacyChineseHtml, english, plainText = true)
        assertTrue(legacyPlain.contains(imagesNotice(english)))
        assertTrue(legacyPlain.contains(truncatedNotice(english)))
        assertFalse(legacyPlain.contains("<em>"))
    }

    @Test
    fun storedMarkersSurviveSanitization() {
        assertEquals(
            NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER,
            sanitizeNoteHtml(NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER, strings = chinese)
        )
        assertEquals(
            NoteStoredNotice.TRUNCATED_END_MARKER,
            sanitizeNoteHtml(NoteStoredNotice.TRUNCATED_END_MARKER, strings = chinese)
        )
        val embedded = "<p>Body</p>" + NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER
        assertEquals(embedded, sanitizeNoteHtml(embedded, strings = chinese))
    }

    @Test
    fun bothDisplayPathsShowTheLocalizedNotice() {
        val document = buildEditorialNoteHtml(
            rawHtml = newMarkerHtml,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = english
        )
        assertTrue(document.contains(imagesNotice(english)))
        assertTrue(document.contains(truncatedNotice(english)))
        assertFalse(document.contains("data-zoterood-note-notice"))

        val fallback = htmlToSafePlainTextFallback(newMarkerHtml, english)
        assertTrue(fallback.contains(imagesNotice(english)))
        assertTrue(fallback.contains(truncatedNotice(english)))
        assertFalse(fallback.contains("data-zoterood-note-notice"))
    }

    @Test
    fun bothDisplayPathsLocalizeRowsWrittenByOlderVersions() {
        val document = buildEditorialNoteHtml(
            rawHtml = legacyChineseHtml,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = english
        )
        assertTrue(document.contains(imagesNotice(english)))
        assertTrue(document.contains(truncatedNotice(english)))
        assertFalse(document.contains("部分超大内嵌图片"))

        val fallback = htmlToSafePlainTextFallback(legacyChineseHtml, english)
        assertTrue(fallback.contains(imagesNotice(english)))
        assertTrue(fallback.contains(truncatedNotice(english)))
        assertFalse(fallback.contains("部分超大内嵌图片"))
    }

    @Test
    fun thePlainTextFallbackKeepsANoticeStoredPastItsBoundedPrefix() {
        // The parser appends the truncation notice to the end of a stored note; a real oversized
        // note can be far larger than the plain-text fallback's 200,000-character prefix.
        val body = "<p>" + "x".repeat(200_000) + "</p>"

        val markerFallback = htmlToSafePlainTextFallback(
            body + NoteStoredNotice.TRUNCATED_END_MARKER,
            english
        )
        assertTrue(markerFallback.contains(truncatedNotice(english)))
        assertFalse(markerFallback.contains("data-zoterood-note-notice"))

        val legacyFallback = htmlToSafePlainTextFallback(
            body + "<p><em>（笔记内容过大，已安全截断尾部以保障移动端稳定显示）</em></p>",
            english
        )
        assertTrue(legacyFallback.contains(truncatedNotice(english)))
        assertFalse(legacyFallback.contains("笔记内容过大"))
    }
}
