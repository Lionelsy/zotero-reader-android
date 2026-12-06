package io.github.lionelsy.zoteroreader.ui.sidebar

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM check for device checklist UI-44 #1: at 252dp with 200% text the five quick-view rows used
 * a single line with an ellipsis, so "Recently read" / "Cached offline" were cut through a word.
 *
 * The fix lets the label take a second line. Compose cannot be rendered here, so the check pins
 * the source shape and, in [SidebarWidthModelTest], the measured-width arithmetic: every English
 * word must fit inside the label column at 2x, and the whole label must fit in two lines.
 */
class SidebarEnglishLayoutContractTest {

    @Test
    fun theQuickViewLabelMayUseASecondLine() {
        val row = blockBetween(
            "private fun QuickViewRow(",
            "private fun CollectionTreeRow("
        )
        assertTrue(
            "the label used to be maxLines = 1 with an ellipsis, which cut a word in half",
            row.contains("maxLines = 2")
        )
        assertFalse(
            "one line is exactly the defect at 252dp + 200% text",
            row.contains("maxLines = 1")
        )
        assertTrue(
            "a second line that still overflows must end in an ellipsis, not a hard clip",
            row.contains("overflow = TextOverflow.Ellipsis")
        )
    }

    private val sidebar: String by lazy {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/ui/sidebar/LibrarySidebar.kt")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(startMarker: String, endMarker: String): String {
        val start = sidebar.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = sidebar.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return sidebar.substring(start, end)
    }
}
