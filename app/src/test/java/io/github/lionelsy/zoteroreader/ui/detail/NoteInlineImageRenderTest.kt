package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for safe inline rendering of note images referenced by
 * `data-attachment-key`.
 *
 * A keyed image must never keep an author-supplied `src`: the only image source the reader may
 * inject is one built from validated local bytes, so the authored data URI is dropped and the
 * safe placeholder attributes survive. Unkeyed inline data images keep their existing sanitizer
 * behaviour and serve as a regression guard.
 */
class NoteInlineImageRenderTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun keyedImageDropsAuthoredSourceAndKeepsSafePlaceholderAttributes() {
        val html =
            """<img alt="diagram" width="640" height="480" data-attachment-key="ABCD1234" src="data:image/png;base64,AA">"""

        val sanitized = sanitizeNoteHtml(html, strings = strings)
        assertFalse(
            "a keyed image must drop the authored src: $sanitized",
            sanitized.contains("src=")
        )
        assertTrue(
            "the placeholder key must survive: $sanitized",
            sanitized.contains("data-attachment-key=\"ABCD1234\"")
        )
        assertTrue(sanitized.contains("alt=\"diagram\""))
        assertTrue(sanitized.contains("width=\"640\""))
        assertTrue(sanitized.contains("height=\"480\""))

        val doc = buildEditorialNoteHtml(
            rawHtml = html,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings
        )
        assertFalse(
            "the rendered note document must not carry the authored src",
            doc.contains("src=")
        )
        assertTrue(doc.contains("data-attachment-key=\"ABCD1234\""))
        assertTrue(doc.contains("alt=\"diagram\""))
        assertTrue(doc.contains("width=\"640\""))
        assertTrue(doc.contains("height=\"480\""))
    }

    @Test
    fun unkeyedInlineDataImageSourceIsPreserved() {
        val html = """<img src="data:image/png;base64,iVBORw0KGgo=">"""

        val sanitized = sanitizeNoteHtml(html, strings = strings)
        assertTrue(
            "an unkeyed safe data:image src must keep its existing behaviour: $sanitized",
            sanitized.contains("src=\"data:image/png;base64,iVBORw0KGgo=\"")
        )

        val doc = buildEditorialNoteHtml(
            rawHtml = html,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings
        )
        assertTrue(doc.contains("src=\"data:image/png;base64,iVBORw0KGgo=\""))
    }
}
