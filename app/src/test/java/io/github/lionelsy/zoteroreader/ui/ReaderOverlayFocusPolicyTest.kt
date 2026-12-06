package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM tests for the full-screen note/PDF reader focus contract.
 *
 * The overlay geometry itself needs Compose/Android and is pinned by [ReaderOverlayFocusContractTest]
 * as source-level wiring; the precedence, hide rule and labels below are pure Kotlin.
 */
class ReaderOverlayFocusPolicyTest {

    @Test
    fun pdfWinsWhenBothReadersAreOpen() {
        assertEquals(
            ReaderOverlayKind.Pdf,
            ReaderOverlayFocusPolicy.topOverlay(noteOpen = true, pdfOpen = true)
        )
        assertEquals(
            ReaderOverlayKind.Note,
            ReaderOverlayFocusPolicy.topOverlay(noteOpen = true, pdfOpen = false)
        )
        assertEquals(
            ReaderOverlayKind.Pdf,
            ReaderOverlayFocusPolicy.topOverlay(noteOpen = false, pdfOpen = true)
        )
        assertNull(ReaderOverlayFocusPolicy.topOverlay(noteOpen = false, pdfOpen = false))
    }

    @Test
    fun workspaceIsHiddenFromAccessibilityExactlyWhileAReaderIsOpen() {
        assertTrue(
            ReaderOverlayFocusPolicy.hidesWorkspaceFromAccessibility(noteOpen = true, pdfOpen = false)
        )
        assertTrue(
            ReaderOverlayFocusPolicy.hidesWorkspaceFromAccessibility(noteOpen = false, pdfOpen = true)
        )
        assertTrue(
            ReaderOverlayFocusPolicy.hidesWorkspaceFromAccessibility(noteOpen = true, pdfOpen = true)
        )
        assertFalse(
            ReaderOverlayFocusPolicy.hidesWorkspaceFromAccessibility(noteOpen = false, pdfOpen = false)
        )
    }

    @Test
    fun paneTitlesAreDistinctAndNonBlank() {
        val strings = ResourceFileAppStrings()
        val note = ReaderOverlayFocusPolicy.paneTitle(ReaderOverlayKind.Note, strings)
        val pdf = ReaderOverlayFocusPolicy.paneTitle(ReaderOverlayKind.Pdf, strings)

        assertEquals("笔记全屏阅读", note)
        assertEquals("PDF 阅读器", pdf)
        assertTrue(note.isNotBlank())
        assertTrue(pdf.isNotBlank())
        assertTrue("note and PDF readers must be distinguishable by TalkBack", note != pdf)
    }

    @Test
    fun triggerSurfaceSeparatesListAndDetailEntries() {
        assertEquals(
            ReaderTriggerSurface.ListPane,
            ReaderOverlayFocusPolicy.triggerSurface(openedFromList = true)
        )
        assertEquals(
            ReaderTriggerSurface.DetailPane,
            ReaderOverlayFocusPolicy.triggerSurface(openedFromList = false)
        )
    }
}

/**
 * Source-level contract for the parts of the focus/accessibility boundary that a plain JVM test
 * cannot instantiate (FocusManager, TalkBack traversal, Compose semantics).
 *
 * Each assertion pins a concrete line of the fix so a later refactor cannot silently drop the
 * search-focus clear, the accessibility boundary or the return-to-trigger-pane request.
 */
class ReaderOverlayFocusContractTest {

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockAfter(source: String, marker: String, maxChars: Int = 4_000): String {
        val start = source.indexOf(marker)
        assertTrue("missing source marker: $marker", start >= 0)
        return source.substring(start, minOf(source.length, start + maxChars))
    }

    @Test
    fun enteringEitherReaderClearsTheUnderlyingSearchFocus() {
        val main = source("ui/MainScreen.kt")

        val noteEffect = blockAfter(main, "LaunchedEffect(noteTarget != null)")
        assertTrue(
            "opening the note reader must clear the workspace focus (search field + IME)",
            noteEffect.contains("noteReaderWasOpen = true") &&
                noteEffect.contains("focusManager.clearFocus(force = true)")
        )

        val pdfEffect = blockAfter(main, "LaunchedEffect(pdfState != null)")
        assertTrue(
            "opening the PDF reader must clear the workspace focus (search field + IME)",
            pdfEffect.contains("pdfReaderWasOpen = true") &&
                pdfEffect.contains("focusManager.clearFocus(force = true)")
        )
    }

    @Test
    fun readerOverlaysEstablishAnExplicitAccessibilityBoundary() {
        val main = source("ui/MainScreen.kt")

        assertTrue(
            "the workspace must leave TalkBack while a reader is painted over it",
            main.contains("Modifier.clearAndSetSemantics { }")
        )
        assertTrue(
            "the top reader is a semantic traversal group",
            main.contains("isTraversalGroup = true")
        )
        assertTrue(
            "the reader announces which pane TalkBack entered",
            main.contains("paneTitle = ReaderOverlayFocusPolicy.paneTitle(kind, strings)")
        )
        assertTrue(
            "both reader overlays must use the shared boundary",
            main.contains("ReaderOverlayFocusBoundary(\n                kind = ReaderOverlayKind.Note") &&
                main.contains("ReaderOverlayFocusBoundary(\n                kind = ReaderOverlayKind.Pdf")
        )
    }

    @Test
    fun closingAReaderReturnsFocusToTheTriggerPane() {
        val main = source("ui/MainScreen.kt")

        assertTrue(
            "the list pane must be an addressable focus return target",
            main.contains(".focusRequester(listPaneFocusRequester)")
        )
        assertTrue(
            "returning to the list must focus the pane, not its search text field (IME must stay down)",
            main.contains(".focusRequester(listPaneFocusRequester)\n                    // Focus the pane container") &&
                main.contains("\n                    .focusTarget()")
        )
        assertTrue(
            "the detail pane must be an addressable focus return target",
            main.contains(".focusRequester(detailPaneFocusRequester)")
        )
        assertTrue(
            "returning to the detail pane must focus the pane, not scroll a LazyColumn child",
            main.contains(".focusRequester(detailPaneFocusRequester)\n                    // Same return contract")
        )
        assertTrue(
            "closing a reader must actually request the recorded pane",
            main.contains("runCatching { requester.requestFocus() }")
        )
        assertTrue(
            "a note opened from the All-Notes list belongs to the list surface",
            main.contains(
                "noteTriggerSurface = ReaderOverlayFocusPolicy.triggerSurface(openedFromList = true)"
            )
        )
        assertTrue(
            "a note opened from a detail card belongs to the detail surface",
            main.contains(
                "noteTriggerSurface = ReaderOverlayFocusPolicy.triggerSurface(openedFromList = false)"
            )
        )
        assertTrue(
            "the PDF reader is opened from detail-pane actions",
            main.contains(
                "pdfTriggerSurface = ReaderOverlayFocusPolicy.triggerSurface(openedFromList = false)"
            )
        )
    }
}
