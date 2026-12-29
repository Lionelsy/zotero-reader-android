package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end behaviour of [htmlToSafePlainTextFallback] around literal `<` characters and the
 * legacy tag/newline/entity pipeline (P2-12).
 *
 * The red tests reproduce the old `<[^>]+>` tag-strip defect: a literal `<` followed later by `>`
 * lost the text between them (`x < 0.05 and y > 2` became `x  2`, `a<3 and b>4` became `a4`).
 * The guard tests around them pin existing fallback behaviour that must stay byte-for-byte
 * identical after the linear tag stripper replaces that regex.
 *
 * Note on layering: `htmlToSafePlainTextFallback` runs the sanitizer first. An unclosed tag that
 * starts with `<` plus an ASCII letter (`a<b`, `a<b<c>d`) is still dropped by the sanitizer, so the
 * end-to-end expectations for those inputs stay `a` / `ad`. Only bare `<` that the sanitizer keeps
 * as text (followed by space, digit, `=`, `>`, ...) is what P2-12 preserves here.
 */
class NotePlainTextFallbackLiteralLtTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private fun assertFallback(expected: String, rawHtml: String) {
        val actual = htmlToSafePlainTextFallback(rawHtml, chinese)
        assertEquals("rawHtml=<$rawHtml>", expected, actual)
    }

    // --- Red tests: fail on the baseline `<[^>]+>` regex and pass after P2-12. ---

    @Test
    fun literalLessThanInProseIsKeptEndToEnd() {
        assertFallback("x < 0.05 and y > 2", "<p>x < 0.05 and y > 2</p>")
        assertFallback("x < 0.05 and y > 2", "x < 0.05 and y > 2")
        assertFallback("ok\nbetween < 1 > 0", "<p>ok</p>between < 1 > 0")
    }

    @Test
    fun comparisonOperatorsAroundLiteralLessThanAreKeptEndToEnd() {
        assertFallback("a <= b > c and 1 < 2 > 0", "<p>a <= b > c and 1 < 2 > 0</p>")
        assertFallback("a <= b > c and 1 < 2 > 0", "a <= b > c and 1 < 2 > 0")
        assertFallback("a < b > c", "a < b > c")
        assertFallback("1 < 2 > 0", "1 < 2 > 0")
    }

    @Test
    fun numericLiteralLessThanBeforeGreaterThanIsKeptEndToEnd() {
        assertFallback("a<3 and b>4", "a<3 and b>4")
    }

    // --- Guard tests: green on the baseline and must remain green after the fix. ---

    @Test
    fun realTagsAndBlockBoundariesAreStrippedAsBefore() {
        assertFallback("hello world", "<p>hello <b>world</b></p>")
        assertFallback("a\nb\nc\nd\ne", "a<br>b<br/>c<br />d<BR>e")
        assertFallback("a\nb", "<div>a</div><div>b</div>")
        assertFallback("one\ntwo", "<ul><li>one</li><li>two</li></ul>")
        assertFallback(
            "t\nq\nc",
            "<h2>t</h2><blockquote>q</blockquote><table><tr><td>c</td></tr></table>"
        )
        assertFallback("a\nb", "<p>a</p><p>b</p>")
        // `<br class="x">` and `<hr>` never matched the legacy newline regexes.
        assertFallback("ab", "a<br class=\"x\">b")
        assertFallback("ab", "a<hr>b")
    }

    @Test
    fun quotedGreaterThanInAttributeDoesNotLeakIntoPlainText() {
        // The sanitizer escapes `>` inside attributes to `&gt;`, so the legacy regex and the new
        // stripper both consume the whole tag.
        assertFallback("T", "<a title=\"x>y\">T</a>")
        assertFallback("T", "<a title='x>y'>T</a>")
        assertFallback("T", "<a title=\"x>y<z\">T</a>")
    }

    @Test
    fun commentsScriptAndStyleNeverLeakIntoPlainText() {
        assertFallback("ok", "<!-- hidden > --><p>ok</p>")
        val withScriptAndStyle =
            htmlToSafePlainTextFallback("<script>alert(1)</script><style>.x{}</style><p>ok</p>", chinese)
        assertEquals("ok", withScriptAndStyle)
        assertFalse(withScriptAndStyle.contains("alert"))
        assertFalse(withScriptAndStyle.contains(".x{"))
        assertFalse(withScriptAndStyle.contains("hidden"))
    }

    @Test
    fun containerAndPlaintextLayeringMatchesSanitizer() {
        // The sanitizer drops the whole `svg` element but keeps the surrounding text.
        assertFallback("ab", "a<svg><p>x</p></svg>b")
        // The sanitizer drops everything from `<plaintext>` to the end of the input.
        assertFallback("a", "a<plaintext>x</plaintext>b")
    }

    @Test
    fun entitiesAreDecodedAfterTagStripping() {
        // Entity-encoded tags are not stripped: decoding happens after stripping.
        assertFallback("<script>alert(1)</script>", "<p>&lt;script&gt;alert(1)&lt;/script&gt;</p>")
        assertFallback("&lt;", "&amp;lt;")
        assertFallback("&x", "&amp;<b>x</b>")
        assertFallback("<p>x</p>", "&lt;p&gt;x&lt;/p&gt;")
    }

    @Test
    fun unclosedAndEmptyBracketFormsStayLayered() {
        assertFallback("a <", "a <")
        assertFallback("a<>", "a<>")
        // The sanitizer deliberately drops an unclosed `<` + ASCII letter tag and the rest.
        assertFallback("a", "a<b")
        assertFallback("ad", "a<b<c>d")
        assertFallback("x < 0.05", "x < 0.05")
    }

    @Test
    fun boundedPrefixAndTrailingStoredNoticeArePreserved() {
        val body = "<p>" + "x".repeat(200_000) + "</p>"
        val truncatedNotice = english[R.string.reader_note_oversized_truncated_notice]

        val withNotice = htmlToSafePlainTextFallback(body + NoteStoredNotice.TRUNCATED_END_MARKER, english)
        assertTrue(
            "the stored notice past the 200K prefix must be appended: length=${withNotice.length}",
            withNotice.endsWith(truncatedNotice)
        )
        assertFalse(withNotice.contains("data-zoterood-note-notice"))

        val withoutNotice = htmlToSafePlainTextFallback("a".repeat(200_000) + "<p>tail</p>", chinese)
        val partialNotice = chinese[R.string.reader_note_plain_text_partial_preview_notice]
        assertTrue(withoutNotice.startsWith("a".repeat(200_000)))
        assertTrue(withoutNotice.endsWith(chinese[R.string.reader_note_plain_text_partial_preview_notice]))
        assertEquals(1, withoutNotice.split(partialNotice).size - 1)
        assertFalse(withoutNotice.contains("tail"))
    }

    @Test
    fun ordinaryNoteStripsMarkupAsBefore() {
        val raw = "<p>Hello <b>world</b> and <a href=\"https://example.org/x\">link</a></p>" +
            "<ul><li>one</li><li>two</li></ul>"
        assertFallback("Hello world and link\none\ntwo", raw)
    }

    @Test
    fun imageFallbackStaysMarkupFreeInPlainText() {
        val raw = "<p>Before</p>" +
            "<img alt=\"Figure ONE\" width=\"40\" height=\"30\" data-attachment-key=\"PLAIN001\">" +
            "<p>After</p>"
        val unavailable = chinese[R.string.reader_note_inline_image_unavailable_placeholder]
        val plain = htmlToSafePlainTextFallback(raw, chinese)
        assertTrue(plain.contains("Before") && plain.contains("After"))
        assertTrue(plain.contains("Figure ONE"))
        assertTrue(plain.contains(unavailable))
        assertFalse(plain.contains("<"))
        assertFalse(plain.contains("data-attachment-key"))
        assertFalse(plain.contains("PLAIN001"))
        assertEquals(plain, htmlToSafePlainTextFallback(raw, chinese))
    }
}
