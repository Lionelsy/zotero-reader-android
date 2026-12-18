package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the full-screen note/PDF reader focus contract.
 *
 * The precedence, hide rule, labels and the focus transition decision below are pure Kotlin; the
 * Compose wiring (semantics boundary, clearFocus call and actual focus return) is driven on a
 * device by [ReaderOverlayFocusUiTest].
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

        assertEquals(strings[R.string.viewmodel_reader_pane_title_note], note)
        assertEquals(strings[R.string.viewmodel_reader_pane_title_pdf], pdf)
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

    @Test
    fun openingEitherReaderClearsWorkspaceFocusAndMarksOpen() {
        for (surface in ReaderTriggerSurface.values()) {
            val opening = decideReaderFocusTransition(
                isOpen = true,
                wasOpen = false,
                siblingReaderActive = false,
                otherReaderOpen = false,
                hasReturnRow = false,
                triggerSurface = surface
            )
            assertEquals(true, opening.wasOpenAfter)
            assertEquals(ReaderFocusAction.ClearWorkspace, opening.action)

            // A second open transition (or a reader opened over the other one) still clears the
            // workspace and keeps the open flag set.
            val again = decideReaderFocusTransition(
                isOpen = true,
                wasOpen = true,
                siblingReaderActive = true,
                otherReaderOpen = true,
                hasReturnRow = true,
                triggerSurface = surface
            )
            assertEquals(true, again.wasOpenAfter)
            assertEquals(ReaderFocusAction.ClearWorkspace, again.action)
        }
    }

    @Test
    fun closingWaitsForOtherReadersAndRestoresRowOrPane() {
        // A transition that was never open does not touch focus.
        assertEquals(
            ReaderFocusDecision(false, ReaderFocusAction.None),
            decideReaderFocusTransition(
                isOpen = false,
                wasOpen = false,
                siblingReaderActive = false,
                otherReaderOpen = false,
                hasReturnRow = true,
                triggerSurface = ReaderTriggerSurface.DetailPane
            )
        )

        // A loading placeholder still occupies the reader: keep the recorded open state so the
        // real transition closes it later.
        assertEquals(
            ReaderFocusDecision(true, ReaderFocusAction.None),
            decideReaderFocusTransition(
                isOpen = false,
                wasOpen = true,
                siblingReaderActive = true,
                otherReaderOpen = true,
                hasReturnRow = true,
                triggerSurface = ReaderTriggerSurface.ListPane
            )
        )

        // Another reader still sits above the workspace: consume the flag but do not steal focus.
        assertEquals(
            ReaderFocusDecision(false, ReaderFocusAction.None),
            decideReaderFocusTransition(
                isOpen = false,
                wasOpen = true,
                siblingReaderActive = false,
                otherReaderOpen = true,
                hasReturnRow = true,
                triggerSurface = ReaderTriggerSurface.DetailPane
            )
        )

        // An exact trigger row always wins over the pane fallback.
        assertEquals(
            ReaderFocusDecision(false, ReaderFocusAction.ReturnToTriggerRow),
            decideReaderFocusTransition(
                isOpen = false,
                wasOpen = true,
                siblingReaderActive = false,
                otherReaderOpen = false,
                hasReturnRow = true,
                triggerSurface = ReaderTriggerSurface.ListPane
            )
        )

        // Without a recorded row, focus returns to the pane that owned the trigger.
        for (surface in ReaderTriggerSurface.values()) {
            assertEquals(
                ReaderFocusDecision(false, ReaderFocusAction.ReturnToPane(surface)),
                decideReaderFocusTransition(
                    isOpen = false,
                    wasOpen = true,
                    siblingReaderActive = false,
                    otherReaderOpen = false,
                    hasReturnRow = false,
                    triggerSurface = surface
                )
            )
        }
    }
}
