package io.github.lionelsy.zoteroreader.ui.detail

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of [shouldOpenNoteLinkExternally], the gate the note WebView applies before it hands a
 * tapped link to the external opener: a URL alone is not enough, the navigation must come from a
 * real user gesture, so an automated `<meta http-equiv="refresh">` cannot launch a browser. The
 * WebView callback and the actual intent delivery still need a device.
 */
class NoteWebViewLinkGateTest {

    @Test
    fun aUserGestureOnASafeExternalUrlOpensOutsideTheNote() {
        assertTrue(shouldOpenNoteLinkExternally(true, "https://example.org/paper"))
        assertTrue(shouldOpenNoteLinkExternally(true, "mailto:author@example.org"))
    }

    @Test
    fun anAutomatedRedirectWithoutAGestureNeverOpensAnything() {
        assertFalse(shouldOpenNoteLinkExternally(false, "https://example.org/paper"))
        assertFalse(shouldOpenNoteLinkExternally(false, "mailto:author@example.org"))
    }

    @Test
    fun aGestureOnAnUnsafeUrlIsStillRejected() {
        assertFalse(shouldOpenNoteLinkExternally(true, "javascript:alert(1)"))
        assertFalse(shouldOpenNoteLinkExternally(true, "https://zoterood.local/resource"))
        assertFalse(shouldOpenNoteLinkExternally(true, "file:///etc/passwd"))
        assertFalse(shouldOpenNoteLinkExternally(true, null))
    }
}
