package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H3-06 red-existing coverage around the plain-text fallback's 200,000-character bound.
 *
 * Every bound is the literal 200_000 and only baseline symbols are referenced, so the two red
 * methods fail at run time on the baseline while the two [GREEN_GUARD] methods pass before and
 * after the fix.
 */
class NotePlainTextFallbackPartialPreviewRedTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun htmlToSafePlainTextFallbackDisclosesPartialPreviewBeyondFallbackBound() {
        val prefix = "a".repeat(200_000)
        val text = htmlToSafePlainTextFallback(prefix + "b", chinese)
        assertTrue(text.startsWith(prefix))
        assertTrue(text.length > 200_000)
    }

    @Test
    fun englishFallbackBeyondBoundAlsoDisclosesPartialPreview() {
        val prefix = "a".repeat(200_000)
        val text = htmlToSafePlainTextFallback(prefix + "b", english)
        assertTrue(text.startsWith(prefix))
        assertTrue(text.length > 200_000)
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     */
    @Test
    fun exactlyFallbackBoundHasNoPartialPreviewNotice() {
        val exact = "a".repeat(200_000)
        assertEquals(exact, htmlToSafePlainTextFallback(exact, chinese))
        assertEquals(exact, htmlToSafePlainTextFallback(exact, english))
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     */
    @Test
    fun storedTruncationNoticeBeyondBoundDoesNotAddASecondPreviewNotice() {
        val body = "<p>" + "x".repeat(200_000) + "</p>"
        val truncatedNotice = english[R.string.reader_note_oversized_truncated_notice]
        val legacyTruncatedSentence =
            "<p><em>（笔记内容过大，已安全截断尾部以保障移动端稳定显示）</em></p>"
        for (raw in listOf(
            body + NoteStoredNotice.TRUNCATED_END_MARKER,
            body + legacyTruncatedSentence
        )) {
            val withNotice = htmlToSafePlainTextFallback(raw, english)
            assertTrue(withNotice.endsWith(truncatedNotice))
            assertTrue(withNotice.length <= 200_000 + truncatedNotice.length + 8)
        }
    }
}
