package io.github.lionelsy.zoteroreader.ui.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM regression tests for the reader's split-notes selection memory and the width-gated
 * two-page-spread preference.
 *
 * Production bug: the right-hand notes pane leaves composition when the fold narrows the window
 * (and its summary list gets a new identity on every sync emission), so `remember(activeNotes)`
 * reset the user to the first note. Folding also wrote `isTwoPageSpread = false`, erasing the
 * user's choice instead of merely suspending it while the window was too narrow.
 *
 * [PdfSplitNoteSelections] and [PdfSplitLayoutPolicy] are plain Kotlin, so these are ordinary
 * JVM tests. The final source contract pins the Compose wiring that the pure tests cannot see.
 */
class PdfSplitPaneStateTest {

    private val itemKey = "ITEM_A"
    private val attachmentKey = "ATTACHMENT_A"
    private val notes = listOf("NOTE_1", "NOTE_2", "NOTE_3")

    @Test
    fun selectedNoteSurvivesSplitPaneRebuild() {
        val selections = PdfSplitNoteSelections()
            .select(itemKey, attachmentKey, "NOTE_2")

        // The pane is rebuilt on unfold: the host resolves the same stored state again.
        assertEquals("NOTE_2", selections.restore(itemKey, attachmentKey, notes))
        assertEquals("NOTE_2", selections.restore(itemKey, attachmentKey, notes))
    }

    @Test
    fun noteListReEmissionKeepsTheUsersChoice() {
        val selections = PdfSplitNoteSelections()
            .select(itemKey, attachmentKey, "NOTE_3")

        // Same keys, new list instance and order, as a Room/sync re-emission produces.
        val reEmitted = listOf("NOTE_3", "NOTE_1", "NOTE_2")
        assertEquals("NOTE_3", selections.restore(itemKey, attachmentKey, reEmitted))
    }

    @Test
    fun deletedNoteFallsBackToThePaneDefault() {
        val selections = PdfSplitNoteSelections()
            .select(itemKey, attachmentKey, "NOTE_2")

        assertNull(
            "a note deleted in Zotero must not be restored as a ghost selection",
            selections.restore(itemKey, attachmentKey, listOf("NOTE_1", "NOTE_3"))
        )
        assertNull(selections.restore(itemKey, attachmentKey, emptyList()))
    }

    @Test
    fun restoreNeverErasesTheRememberedKey() {
        val selections = PdfSplitNoteSelections()
            .select(itemKey, attachmentKey, "NOTE_2")

        // A temporarily filtered-out note must not destroy the choice: the next emission that
        // brings the note back restores it without another tap.
        assertNull(selections.restore(itemKey, attachmentKey, listOf("NOTE_1")))
        assertEquals("NOTE_2", selections.restore(itemKey, attachmentKey, notes))
    }

    @Test
    fun selectionIsScopedToItemAndAttachment() {
        val selections = PdfSplitNoteSelections()
            .select(itemKey, attachmentKey, "NOTE_2")
            .select(itemKey, "ATTACHMENT_B", "NOTE_3")
            .select("ITEM_B", attachmentKey, "NOTE_1")

        assertEquals("NOTE_2", selections.restore(itemKey, attachmentKey, notes))
        assertEquals("NOTE_3", selections.restore(itemKey, "ATTACHMENT_B", notes))
        assertEquals("NOTE_1", selections.restore("ITEM_B", attachmentKey, notes))

        assertEquals(
            "switching to another attachment must not leak the first attachment's choice",
            "NOTE_3",
            selections.restore(itemKey, "ATTACHMENT_B", notes)
        )
        assertNull(selections.restore("ITEM_B", "ATTACHMENT_B", notes))
    }

    @Test
    fun latestSelectionWins() {
        val selections = PdfSplitNoteSelections()
            .select(itemKey, attachmentKey, "NOTE_1")
            .select(itemKey, attachmentKey, "NOTE_2")
            .select(itemKey, attachmentKey, "NOTE_3")

        assertEquals("NOTE_3", selections.restore(itemKey, attachmentKey, notes))
    }

    @Test
    fun blankKeysAreNotRemembered() {
        val selections = PdfSplitNoteSelections()
            .select("", attachmentKey, "NOTE_1")
            .select(itemKey, "", "NOTE_1")
            .select(itemKey, attachmentKey, " ")

        assertNull(selections.restore(itemKey, attachmentKey, notes))
        assertTrue("every call was ignored", selections.encode().isEmpty())
    }

    @Test
    fun saveableEncodingRoundTripsEveryPane() {
        val original = PdfSplitNoteSelections()
            .select(itemKey, attachmentKey, "NOTE_2")
            .select("ITEM_B", "ATTACHMENT_C", "NOTE_9")

        val restored = PdfSplitNoteSelections.decode(original.encode())

        assertEquals(original, restored)
        assertEquals("NOTE_2", restored.restore(itemKey, attachmentKey, notes))
        assertEquals("NOTE_9", restored.restore("ITEM_B", "ATTACHMENT_C", listOf("NOTE_9")))
    }

    @Test
    fun malformedSaveableEncodingIsIgnoredInsteadOfCrashing() {
        assertEquals(PdfSplitNoteSelections(), PdfSplitNoteSelections.decode(emptyList()))
        assertEquals(PdfSplitNoteSelections(), PdfSplitNoteSelections.decode(listOf("ITEM_A")))
        assertEquals(
            PdfSplitNoteSelections(),
            PdfSplitNoteSelections.decode(listOf(itemKey, attachmentKey, "NOTE_1", "orphan"))
        )
    }

    @Test
    fun twoPageSpreadNeedsTheExpandedWindowWidth() {
        assertFalse(PdfSplitLayoutPolicy.twoPageSpreadAvailable(839))
        assertTrue(PdfSplitLayoutPolicy.twoPageSpreadAvailable(840))
        assertTrue(PdfSplitLayoutPolicy.twoPageSpreadAvailable(1280))
    }

    @Test
    fun foldingSuspendsButDoesNotEraseTheTwoPageChoice() {
        val userEnabled = true

        assertFalse(
            "a folded 400dp window cannot render two readable pages",
            PdfSplitLayoutPolicy.effectiveTwoPageSpread(
                windowWidthDp = 400,
                userEnabled = userEnabled,
                splitNotesVisible = false
            )
        )
        assertTrue(
            "unfolding must restore the saved choice without another tap",
            PdfSplitLayoutPolicy.effectiveTwoPageSpread(
                windowWidthDp = 900,
                userEnabled = userEnabled,
                splitNotesVisible = false
            )
        )
    }

    @Test
    fun splitNotesSuspendTwoPageSpreadWithoutForgettingIt() {
        assertFalse(
            PdfSplitLayoutPolicy.effectiveTwoPageSpread(
                windowWidthDp = 900,
                userEnabled = true,
                splitNotesVisible = true
            )
        )
        assertTrue(
            "closing the notes pane brings the saved spread layout back",
            PdfSplitLayoutPolicy.effectiveTwoPageSpread(
                windowWidthDp = 900,
                userEnabled = true,
                splitNotesVisible = false
            )
        )
    }

    @Test
    fun twoPageSpreadStaysOffUnlessTheUserChoseIt() {
        assertFalse(
            PdfSplitLayoutPolicy.effectiveTwoPageSpread(
                windowWidthDp = 1280,
                userEnabled = false,
                splitNotesVisible = false
            )
        )
    }

    @Test
    fun restoreChecksMembershipInTheLiveSummarySet() {
        val selections = PdfSplitNoteSelections()
            .select(itemKey, attachmentKey, "NOTE_2")

        // Production passes `notes.map { it.key }.toSet()`; the restore contract must not depend
        // on list order or duplicates.
        assertEquals(
            "NOTE_2",
            selections.restore(itemKey, attachmentKey, setOf("NOTE_2", "NOTE_1"))
        )
        assertNull(selections.restore(itemKey, attachmentKey, setOf("NOTE_1")))
    }

    @Test
    fun rememberedKeyStaysReadableWithoutAnEmission() {
        val selections = PdfSplitNoteSelections()
            .select(itemKey, attachmentKey, "NOTE_2")

        // The store itself does not validate against a note list; only restore() does. Keeping
        // the raw key readable is what lets a temporarily filtered note come back later.
        assertEquals("NOTE_2", selections.selectedNoteKey(itemKey, attachmentKey))
        assertNull(selections.selectedNoteKey(itemKey, "ATTACHMENT_B"))
    }

    @Test
    fun decodeDropsBlankTripletsWithoutLosingValidOnes() {
        val decoded = PdfSplitNoteSelections.decode(
            listOf("", "", "", itemKey, attachmentKey, "NOTE_2")
        )

        assertEquals("NOTE_2", decoded.restore(itemKey, attachmentKey, notes))
        assertEquals(
            "the blank triplet must not create an empty-key entry",
            listOf("ITEM_A", "ATTACHMENT_A", "NOTE_2"),
            decoded.encode()
        )
    }

    @Test
    fun twoPageSpreadAtTheBoundaryStillYieldsToTheNotesPane() {
        assertFalse(PdfSplitLayoutPolicy.twoPageSpreadAvailable(839))
        assertTrue(PdfSplitLayoutPolicy.twoPageSpreadAvailable(840))

        assertTrue(
            PdfSplitLayoutPolicy.effectiveTwoPageSpread(
                windowWidthDp = 840,
                userEnabled = true,
                splitNotesVisible = false
            )
        )
        assertFalse(
            "840dp minus the 42% notes pane cannot show two readable pages",
            PdfSplitLayoutPolicy.effectiveTwoPageSpread(
                windowWidthDp = 840,
                userEnabled = true,
                splitNotesVisible = true
            )
        )
    }

    @Test
    fun viewerScopesSelectionToTheParentItemAndSavesTheSpreadPreference() {
        val viewer = File("src/main/java/io/github/lionelsy/zoteroreader/ui/pdf/PdfViewerScreen.kt")
        assertTrue("missing PdfViewerScreen.kt", viewer.exists())
        val source = viewer.readText().replace("\r\n", "\n")

        assertTrue(
            "the note memory must be scoped to the parent item, not just the attachment",
            source.contains("val splitNoteItemKey = currentAttachment.parentItemKey")
        )
        assertTrue(
            "an attachment without a parent must still get a stable scope",
            source.contains("?: currentAttachment.key")
        )
        assertTrue(
            "the spread preference must survive recreation",
            source.contains("var isTwoPageSpread by rememberSaveable")
        )
        assertTrue(
            "the toggle must be gated by the width policy",
            source.contains("val canUseTwoPageSpread = PdfSplitLayoutPolicy.twoPageSpreadAvailable")
        )
        assertTrue(
            "the top-bar entry must only offer the toggle when the width allows it",
            source.contains("if (canUseTwoPageSpread && !topBarLayout.inlineModeToggles)")
        )
        assertTrue(
            "turning two-page on must save the user's choice",
            source.contains("isTwoPageSpread = next")
        )
    }

    @Test
    fun viewerWiresTheRememberedSelectionAndWidthPolicy() {
        val viewer = File("src/main/java/io/github/lionelsy/zoteroreader/ui/pdf/PdfViewerScreen.kt")
        assertTrue("missing PdfViewerScreen.kt", viewer.exists())
        val source = viewer.readText().replace("\r\n", "\n")

        assertTrue(
            "the selection memory must be saveable across recreation",
            source.contains("rememberSaveable(stateSaver = PdfSplitNoteSelectionsSaver)")
        )
        assertTrue(
            "the pane must receive the restored key instead of owning fresh state",
            source.contains("selectedNoteKey = selectedSplitNoteKey")
        )
        assertTrue(
            "a rebuilt pane must resolve the remembered note against the live list",
            source.contains("splitNoteSelections.restore(")
        )
        assertFalse(
            "the old note-list-keyed local state must stay deleted",
            source.contains("var selectedNoteKey by remember(activeNotes)")
        )
        assertTrue(
            "two-page mode must be resolved from the window width",
            source.contains("PdfSplitLayoutPolicy.effectiveTwoPageSpread(")
        )
        assertFalse(
            "folding/toggling must not erase the saved two-page choice",
            source.contains("isTwoPageSpread = false")
        )
    }

    @Test
    fun spreadModeSwitchKeepsTheSamePageInsteadOfConvertingTwice() {
        // Single-page row 10 is page 11 (0-based 10). Opening the spread must land on row 5
        // (pages 11-12), not row 10 (pages 21-22): converting the page index twice did that.
        assertEquals(
            5,
            PdfSplitLayoutPolicy.rowForModeSwitch(
                previousRowIndex = 10,
                wasTwoPageSpread = false,
                nowTwoPageSpread = true,
                totalPages = 100
            )
        )
        // Two-page row 10 shows pages 21-22 (0-based 20). Folding back must land on page row 20,
        // not on page 11.
        assertEquals(
            20,
            PdfSplitLayoutPolicy.rowForModeSwitch(
                previousRowIndex = 10,
                wasTwoPageSpread = true,
                nowTwoPageSpread = false,
                totalPages = 100
            )
        )
    }

    @Test
    fun spreadModeSwitchClampsToTheDocument() {
        assertEquals(3, PdfSplitLayoutPolicy.rowForModeSwitch(99, false, true, 7))
        assertEquals(6, PdfSplitLayoutPolicy.rowForModeSwitch(99, true, false, 7))
        assertEquals(0, PdfSplitLayoutPolicy.rowForModeSwitch(0, false, true, 0))
        assertEquals(0, PdfSplitLayoutPolicy.rowForModeSwitch(0, false, true, 1))
        assertEquals(0, PdfSplitLayoutPolicy.rowForModeSwitch(0, true, false, 1))
        assertEquals(0, PdfSplitLayoutPolicy.maxRowIndex(true, 0))
        assertEquals(3, PdfSplitLayoutPolicy.maxRowIndex(true, 7))
        assertEquals(6, PdfSplitLayoutPolicy.maxRowIndex(false, 7))
    }

    @Test
    fun modeSwitchUsesTheRowNotTheAlreadyConvertedPage() {
        val source = File("src/main/java/io/github/lionelsy/zoteroreader/ui/pdf/PdfViewerScreen.kt")
            .readText()
            .replace("\r\n", "\n")
        assertTrue(
            "the mode switch must convert the pre-switch row, not currentPageIndex",
            source.contains("previousRowIndex = centeredRowIndex")
        )
        assertFalse(
            "the removed page cache converted an already-converted page index",
            source.contains("lastSavedPageForModeSwitch")
        )
    }
}
