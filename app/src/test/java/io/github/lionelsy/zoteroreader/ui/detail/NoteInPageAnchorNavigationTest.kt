package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure navigation policy for in-page anchors and external links. The WebView callback wiring maps
 * these actions to false (stay in document) or true (block/intercept), but the decision table is
 * testable on the JVM.
 */
class NoteInPageAnchorNavigationTest {

    @Test
    fun onlySafeInPageFragmentsAreRecognized() {
        assertEquals("#fn-1", noteInPageAnchorFragment("#fn-1"))
        assertEquals("#cite_note-1", noteInPageAnchorFragment("#cite_note-1"))
        assertEquals("#fn-1", noteInPageAnchorFragment("https://zoterood.local/#fn-1"))
        assertEquals("#fn-1", noteInPageAnchorFragment("HTTPS://ZOTEROOD.LOCAL/#fn-1"))

        assertNull(noteInPageAnchorFragment("#"))
        assertNull(noteInPageAnchorFragment("#bad frag"))
        assertNull(noteInPageAnchorFragment("#<script>"))
        assertNull(noteInPageAnchorFragment("#//evil"))
        assertNull(noteInPageAnchorFragment("#a?b"))
        assertNull(noteInPageAnchorFragment("#a/b"))
        assertNull(noteInPageAnchorFragment("#" + "a".repeat(129)))
        assertNull(noteInPageAnchorFragment("https://zoterood.local/?x=1#fn-1"))
        assertNull(noteInPageAnchorFragment("https://zoterood.local//#fn-1"))
        assertNull(noteInPageAnchorFragment("https://user@zoterood.local/#fn-1"))
        assertNull(noteInPageAnchorFragment("https://zoterood.local:443/#fn-1"))
        assertNull(noteInPageAnchorFragment("https://zoterood.local/other#fn-1"))
        assertNull(noteInPageAnchorFragment("https://evil.example/#fn-1"))
        assertNull(noteInPageAnchorFragment("http://zoterood.local/#fn-1"))
        assertNull(noteInPageAnchorFragment(" #fn-1"))
        assertNull(noteInPageAnchorFragment(null))
    }

    @Test
    fun inPageAnchorsAreAllowedWithoutAGestureAndExternalLinksStillNeedOne() {
        assertEquals(NoteLinkNavigation.ALLOW_IN_PAGE_ANCHOR, noteLinkNavigationFor(false, "#fn-1"))
        assertEquals(
            NoteLinkNavigation.ALLOW_IN_PAGE_ANCHOR,
            noteLinkNavigationFor(false, "https://zoterood.local/#fn-1")
        )
        assertEquals(
            NoteLinkNavigation.OPEN_EXTERNAL,
            noteLinkNavigationFor(true, "https://example.org/paper")
        )
        assertEquals(
            NoteLinkNavigation.OPEN_EXTERNAL,
            noteLinkNavigationFor(true, "mailto:author@example.org")
        )
        assertEquals(
            NoteLinkNavigation.BLOCK,
            noteLinkNavigationFor(false, "https://example.org/paper")
        )
        assertEquals(
            NoteLinkNavigation.BLOCK,
            noteLinkNavigationFor(true, "javascript:alert(1)")
        )
        assertEquals(
            NoteLinkNavigation.BLOCK,
            noteLinkNavigationFor(true, "https://zoterood.local/resource")
        )
        assertTrue(isSafeNoteInPageAnchorNavigation("#fn-1"))
        assertFalse(isSafeNoteInPageAnchorNavigation("#bad frag"))
        assertFalse(shouldOpenNoteLinkExternally(true, "#fn-1"))
        assertFalse(isSafeNoteExternalNavigationUrl("#fn-1"))
        assertFalse(isSafeNoteExternalNavigationUrl("https://zoterood.local/#fn-1"))
        assertTrue(shouldOpenNoteLinkExternally(true, "https://evil.example/#fn-1"))
        assertFalse(shouldOpenNoteLinkExternally(false, "https://evil.example/#fn-1"))
    }

    @Test
    fun sanitizedAnchorHrefsStayCompatibleWithTheNavigationGate() {
        val strings = ResourceFileAppStrings()
        val note = """<p><a href="#fn-1">note</a></p>"""
        val cleaned = sanitizeNoteHtml(note, strings = strings)
        assertTrue(cleaned.contains("href=\"#fn-1\""))
        assertEquals(
            NoteLinkNavigation.ALLOW_IN_PAGE_ANCHOR,
            noteLinkNavigationFor(false, "#fn-1")
        )
        val document = buildEditorialNoteHtml(
            rawHtml = note,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = false,
            strings = strings
        )
        assertTrue(document.contains("href=\"#fn-1\""))
        assertFalse(document.contains("zoterood.local/#fn-1"))
    }
}
