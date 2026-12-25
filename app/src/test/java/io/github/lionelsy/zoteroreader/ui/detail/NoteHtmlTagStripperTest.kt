package io.github.lionelsy.zoteroreader.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Direct behaviour of the single-pass linear plain-text tag stripper introduced for P2-12
 * (`stripNoteHtmlTagsForPlainText`, frozen design DESIGN-C §2.4.1/§2.4.2/§3.4).
 *
 * The stripper is aligned with `NoteHtmlSanitizer` tag boundaries: a tag starts only at `<` plus an
 * ASCII letter, or `</` plus an ASCII letter; quoted attribute values may contain `>`/`<`; comments
 * (`<!--` ... `-->` / `--!>`), declarations (`<!`/`<?` ... `>`) and the eight raw-text elements are
 * skipped; everything else (bare `<`, unclosed tags, unclosed quotes) stays literal. Newlines for
 * `<br>` and block-closing tags are added by the integration layer in `NoteWebView`, not here.
 *
 * Production feeds sanitized HTML into this function; raw-text/container cases below are defensive
 * direct-entry contracts, while the end-to-end sanitizer layering is pinned by
 * `NotePlainTextFallbackLiteralLtTest`.
 */
class NoteHtmlTagStripperTest {

    private fun stripped(html: String): String = stripNoteHtmlTagsForPlainText(html)

    @Test
    fun stripperStripsTagsAndKeepsInnerText() {
        assertEquals("", stripped(""))
        assertEquals("plain text", stripped("plain text"))
        assertEquals("hello world", stripped("<p>hello <b>world</b></p>"))
        assertEquals("keep", stripped("<unknown>keep</unknown>"))
        assertEquals("t", stripped("<span class=\"a\">t</span>"))
        assertEquals("", stripped("<img src=\"x\">"))
        assertEquals("link", stripped("<a title=\"x>y<z\" href='q>r'>link</a>"))
        // `<br>`, `<br/>`, `<br />` and block-closing tags are stripped without adding newlines.
        assertEquals("", stripped("<br>"))
        assertEquals("", stripped("</p>"))
        assertEquals("ab", stripped("a<br/>b"))
        assertEquals("ab", stripped("a<br />b"))
        assertEquals("ab", stripped("<p>a</p><p>b</p>"))
        assertEquals("a", stripped("<p>a"))
        assertEquals("bold", stripped("<b>bold"))
        assertEquals("a</p", stripped("<p>a</p"))
        assertEquals("abcdef", stripped("a</div>b</li>c</h1>d</blockquote>e</tr>f"))
    }

    @Test
    fun stripperDirectEntryHandlesUnquotedAndBooleanAttributes() {
        assertEquals("yx", stripped("<a href=https://example.org/x>y</a>x"))
        assertEquals("x", stripped("<a hidden>x</a>"))
        assertEquals("t", stripped("<img src=x>t"))
        assertEquals("y", stripped("<a href = x>y</a>"))
        assertEquals("t", stripped("<a href=\"\">t</a>"))
        assertEquals("t", stripped("<a x=>t"))
        assertEquals("link", stripped("<a href=>link</a>"))
    }

    @Test
    fun stripperPreservesLiteralLessThanAndUnclosedTags() {
        for (literal in listOf(
            "a < b > c",
            "a<3 and b>4",
            "a<>",
            "a <",
            "a<",
            "<",
            "a</1>b",
            "a</",
            "</ x",
            "x < 0.05 and y > 2",
            "1 < 2 > 0"
        )) {
            assertEquals("literal text must be kept: <$literal>", literal, stripped(literal))
        }
        // Unclosed start/end tags (no closing `>`) are preserved as text.
        assertEquals("a<b", stripped("a<b"))
        assertEquals("a<b c", stripped("a<b c"))
        assertEquals("<a", stripped("<a"))
        // A `<` inside the tag name leaves the outer literal prefix and resumes at the inner `<`.
        assertEquals("a<bd", stripped("a<b<c>d"))
        // An unclosed quoted attribute is not a tag: the remainder is preserved verbatim.
        assertEquals(
            "<a title=\"unterminated>after",
            stripped("<a title=\"unterminated>after")
        )
        assertEquals(
            "x<a title=\"y<b>z</b>\"",
            stripped("x<a title=\"y<b>z</b>\"")
        )
    }

    @Test
    fun stripperDropsCommentsDeclarationsAndRawTextLikeSanitizer() {
        assertEquals("ab", stripped("a<!-- x>y -->b"))
        assertEquals("ab", stripped("a<!-- x>y --!>b"))
        assertEquals("a", stripped("a<!-- unclosed > b"))
        assertEquals("ab", stripped("a<!DOCTYPE html>b"))
        assertEquals("a y]]>b", stripped("a<![CDATA[x > y]]>b"))
        assertEquals("ab", stripped("a<?xml version=\"1.0\"?>b"))
        assertEquals("a", stripped("a<! x b"))
        assertEquals("a", stripped("a<?"))
        assertEquals("ab", stripped("a<script>if (x > 1) {}</script>b"))
        assertEquals("a", stripped("a<script>unclosed > b"))
        assertEquals("ac", stripped("a<script/>b</script>c"))
        assertEquals("ab", stripped("a<style>p > q</style >b"))
        assertEquals("ab", stripped("a<textarea>x</textarea>b"))
        assertEquals("ab", stripped("a<SCRIPT>x</ScRiPt>b"))
        assertEquals("ab", stripped("a<script>1</scriptx>2</script>b"))
        for (tag in listOf("script", "style", "textarea", "title", "xmp", "iframe", "noembed", "noframes")) {
            assertEquals("raw-text $tag must drop its inner content", "ab", stripped("a<$tag>junk < ></$tag>b"))
            assertEquals("unclosed raw-text $tag must stay swallowed", "a", stripped("a<$tag>junk > b"))
        }
        assertEquals("ab", stripped("a<TiTlE>x</tItLe>b"))
        assertEquals("ay", stripped("a<script>x</script/>y"))
        assertEquals("ay", stripped("a<script>x</ScRiPt />y"))
        // Direct-entry layering: only tags are stripped here; containers keep their inner text.
        assertEquals("axb", stripped("a<svg><p>x</p></svg>b"))
        assertEquals("axb", stripped("a<plaintext>x</plaintext>b"))
        // NUL inside a tag name is skipped (aligned with the sanitizer); text NUL is copied.
        assertEquals("ok", stripped("<scrip\u0000t>raw</script>ok"))
        assertEquals("a\u0000b", stripped("a\u0000b"))
    }

    @Test
    fun stripperAccessCountStaysLinearOnWorstCaseInputs() {
        val cases = listOf(
            LinearCase("bare-lt-space", "< ".repeat(100_000), "< ".repeat(100_000)),
            LinearCase("bare-lt-run", "<".repeat(200_000), "<".repeat(200_000)),
            LinearCase("unclosed-start-tags", "<a ".repeat(50_000), "<a ".repeat(50_000)),
            LinearCase(
                "unclosed-quoted-attribute",
                "<a title=\"" + "x".repeat(199_990),
                "<a title=\"" + "x".repeat(199_990)
            ),
            LinearCase("repeated-comment-open", "<!--".repeat(50_000), ""),
            LinearCase(
                "paragraph-then-bare-lt",
                "<p>ok</p>" + "< ".repeat(99_996),
                "ok" + "< ".repeat(99_996)
            ),
            LinearCase("dense-tags", "<b>".repeat(66_666), ""),
            LinearCase(
                "raw-text-script",
                "<script>" + "<".repeat(199_000) + "</script>ok",
                "ok"
            )
        )
        for (case in cases) {
            val counting = CountingCharSequence(case.input)
            val actual = stripNoteHtmlTagsForPlainText(counting)
            if (actual != case.expected) {
                fail(
                    "${case.name}: output mismatch (actual length ${actual.length}," +
                        " expected length ${case.expected.length})"
                )
            }
            val n = case.input.length.toLong()
            assertTrue(
                "${case.name}: gets=${counting.gets} exceeded the linear bound 8*n=$n",
                counting.gets <= 8L * n
            )
            assertTrue(
                "${case.name}: gets=${counting.gets} did not traverse the $n-character input",
                counting.gets >= n
            )
        }
    }

    private data class LinearCase(val name: String, val input: String, val expected: String)

    /**
     * Counts every character read. `subSequence` and `toString` fail loudly so an implementation
     * cannot quietly copy the input through a String fast path or an extension helper.
     */
    private class CountingCharSequence(private val text: String) : CharSequence {
        var gets: Long = 0L
            private set

        override val length: Int
            get() = text.length

        override fun get(index: Int): Char {
            gets++
            return text[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
            throw UnsupportedOperationException("stripNoteHtmlTagsForPlainText must not call subSequence")
        }

        override fun toString(): String {
            throw UnsupportedOperationException(
                "stripNoteHtmlTagsForPlainText must not call toString on its input"
            )
        }
    }
}
