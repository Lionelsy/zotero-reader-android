package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for the note HTML sanitizer bypasses that the hardening work has to close.
 *
 * The current sanitizer is a fixed number of regex passes, and its attribute filters only run on
 * an attribute that starts after whitespace or a slash. These tests pin the behaviour a note must
 * guarantee before it is handed to the WebView: deep tag-name splits never reassemble a script
 * element, an attribute glued to the previous quoted value cannot smuggle a handler or a
 * `javascript:` URL past the filters, entity-encoded schemes are judged after decoding, and a
 * legitimate in-page fragment link survives without being handed to the external opener.
 *
 * The WebView callbacks and the actual intent delivery still need a device; only the pure
 * sanitizer and navigation-gate functions are exercised here.
 */
class NoteHtmlSanitizerHardeningTest {

    private val strings = ResourceFileAppStrings()

    private fun sanitize(rawHtml: String): String = sanitizeNoteHtml(rawHtml, strings = strings)

    /**
     * Builds a [depth]-level split of the `script` tag name around an `alert(1)` body.
     *
     * Level one is `<scr<script></script>ipt>`. Every further level wraps the previous opening
     * with another `<scr ... ipt>` pair, so one sanitizer pass can only peel a single layer.
     */
    private fun nestedScriptSplit(depth: Int): String {
        var opening = "<scr<script></script>ipt>"
        var closing = "</scr<script></script>ipt>"
        repeat(depth - 1) {
            val wrappedOpening = "<scr${opening}ipt>"
            closing = "</scr${wrappedOpening}ipt>"
            opening = wrappedOpening
        }
        return opening + "alert(1)" + closing
    }

    @Test
    fun sevenLevelsOfTagNameSplittingNeverReassembleAScriptElement() {
        val cleaned = sanitize(nestedScriptSplit(depth = 7))
        assertFalse(
            "a seven-level split must not leave a <script> element behind: $cleaned",
            cleaned.contains("<script", ignoreCase = true)
        )
    }

    @Test
    fun attributesGluedToAPreviousQuotedValueDoNotBypassTheFilters() {
        // Browsers start a new attribute right after a closing quote even without whitespace, so
        // `title="x"href=...` and `alt="figure"onerror=...` are two real attributes.
        val cleaned = sanitize(
            """
            <p>keep me</p>
            <a title="x"href="javascript:alert(1)">cursor</a>
            <img alt="figure"onerror="alert(1)" src="data:image/png;base64,AA">
            """.trimIndent()
        )
        assertFalse(
            "a glued javascript: href must not survive",
            cleaned.contains("javascript:", ignoreCase = true)
        )
        assertFalse(
            "a glued event handler must not survive",
            cleaned.contains("onerror", ignoreCase = true)
        )
        assertTrue(cleaned.contains("keep me"))
        assertTrue(cleaned.contains("cursor"))
    }

    @Test
    fun anEventHandlerGluedToAKeptAttributeIsStillRemoved() {
        // The href itself is safe and stays; the handler follows its closing quote without a
        // space, which is exactly where the current event filter stops looking.
        val cleaned = sanitize(
            """<a href="https://example.org/paper"onmouseover="alert(1)">paper</a>"""
        )
        assertFalse(
            "the handler must not ride along after a rewritten href",
            cleaned.contains("onmouseover", ignoreCase = true)
        )
        assertTrue(cleaned.contains("href=\"https://example.org/paper\""))
        assertTrue(cleaned.contains("paper"))
    }

    @Test
    fun anEntityEncodedJavascriptSchemeIsRejectedInAConcatenatedAttribute() {
        // Character references are decoded in attribute values by the browser, so the scheme has
        // to be judged on the decoded value. This attribute also follows a quoted value without
        // whitespace, the shape the current attribute regexes never inspect.
        val cleaned = sanitize(
            """<a title="x"href="&#x6a;avascript:alert(1)">encoded</a>"""
        )
        assertFalse(
            "a decoded javascript: href must be rejected",
            cleaned.contains("avascript", ignoreCase = true)
        )
        assertTrue(cleaned.contains("encoded"))
    }

    @Test
    fun inPageFragmentLinksSurviveButStayInsideTheNote() {
        val noteHtml = """<p>See <a href="#section">the section</a>.</p>"""
        val cleaned = sanitize(noteHtml)
        assertTrue(
            "a fragment-only href is safe and must be kept: $cleaned",
            cleaned.contains("href=\"#section\"")
        )
        assertTrue(cleaned.contains("the section"))

        val document = buildEditorialNoteHtml(
            rawHtml = noteHtml,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = false,
            strings = strings
        )
        assertTrue(
            "the rendered note must keep the in-page anchor",
            document.contains("href=\"#section\"")
        )

        // A fragment scrolls the note itself; it is not an external navigation.
        assertFalse(
            "a tapped fragment must not be handed to the external opener",
            shouldOpenNoteLinkExternally(hasGesture = true, rawUrl = "#section")
        )
        assertFalse(isSafeNoteExternalNavigationUrl("#section"))
    }
}
