package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-4 entry-point behaviour tests (red on the baseline): the note click gate and the note HTML
 * sanitizer must reject a `mailto:` link whose percent-encoded control byte is hidden behind a
 * malformed `%` prefix.
 *
 * All symbols here exist on the baseline, so the file compiles and fails at run time.
 */
class MailtoExternalNavigationBoundaryTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun isSafeNoteExternalNavigationUrl_rejectsMalformedPercentPrefixBeforeControlEscape() {
        val unsafe = listOf(
            "mailto:author@example.org?subject=x%D%0A",
            "mailto:author@example.org?subject=x%%0D",
            "mailto:author@example.org?subject=x%0%0A",
            "mailto:author@example.org?subject=x%G%0d"
        )
        for (url in unsafe) {
            assertFalse("Expected the note click gate to reject: $url", isSafeNoteExternalNavigationUrl(url))
        }

        assertTrue(isSafeNoteExternalNavigationUrl("mailto:author@example.org?subject=Paper%20request"))
        assertTrue(isSafeNoteExternalNavigationUrl("mailto:author@example.org?subject=100%25"))
    }

    @Test
    fun sanitizeNoteHtml_dropsMailtoHrefsWithControlEscapesBehindMalformedPercentPrefixes() {
        val cleaned = sanitizeNoteHtml(
            """
            <p><a href="mailto:author@example.org?subject=x%D%0A">malformed</a></p>
            <p><a href="mailto:author@example.org?subject=x%%0D">double percent</a></p>
            <p><a href="mailto:author@example.org?subject=x&#37;%0D">entity decoded</a></p>
            <p><a href="mailto:author@example.org?subject=Paper%20request">legitimate</a></p>
            """.trimIndent(),
            strings = strings
        )
        assertFalse(
            "a malformed-prefix control href must not survive sanitization: $cleaned",
            cleaned.contains("subject=x%D%0A")
        )
        assertFalse(
            "a double-percent control href must not survive sanitization: $cleaned",
            cleaned.contains("subject=x%%0D")
        )
        assertFalse(
            "an entity-decoded malformed-prefix control href must not survive sanitization: $cleaned",
            cleaned.contains("subject=x%%0D")
        )
        assertFalse(
            "an entity-decoded malformed-prefix control href must not survive sanitization: $cleaned",
            cleaned.contains("&#37;%0D")
        )
        assertTrue("the link text is kept when only the href is dropped: $cleaned", cleaned.contains("malformed"))
        assertTrue(cleaned.contains("double percent"))
        assertTrue(cleaned.contains("entity decoded"))
        assertTrue(
            "a legitimate encoded space in the subject stays: $cleaned",
            cleaned.contains("href=\"mailto:author@example.org?subject=Paper%20request\"")
        )
    }
}
