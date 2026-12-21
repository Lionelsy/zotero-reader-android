package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingEdition
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import io.github.lionelsy.zoteroreader.data.prefs.StoredContinueReadingDismissal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mapping of the stored continue-reading record onto the list card state and edition labels. */
class ContinueReadingMappingTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun editionLabelsResolveOnlyForTranslatedEditions() {
        assertNull(ContinueReadingEdition.ORIGINAL.labelRes())
        assertEquals(
            R.string.reader_continue_reading_edition_single_column,
            ContinueReadingEdition.SINGLE_COLUMN.labelRes()
        )
        assertEquals(
            R.string.reader_continue_reading_edition_bilingual,
            ContinueReadingEdition.BILINGUAL_DUAL.labelRes()
        )
        assertEquals("单栏译版", chinese[R.string.reader_continue_reading_edition_single_column])
        assertEquals("双语对照", chinese[R.string.reader_continue_reading_edition_bilingual])
        assertEquals(
            "Single-column translation",
            english[R.string.reader_continue_reading_edition_single_column]
        )
        assertEquals("Bilingual", english[R.string.reader_continue_reading_edition_bilingual])
    }

    @Test
    fun storedSessionMapsToUiStateAndDismissalHidesTheExactRecord() {
        val session = ContinueReadingSession(
            itemKey = "ITEM1",
            attachmentKey = "ATT1",
            title = "A study of margins",
            pageIndex = 12,
            totalPages = 40,
            edition = ContinueReadingEdition.BILINGUAL_DUAL,
            updatedAtEpochMillis = 1_700_000_000_000L
        )

        val ui = session.toUiState("双语对照")
        assertEquals(session.itemKey, ui.itemKey)
        assertEquals(session.title, ui.title)
        assertEquals(session.attachmentKey, ui.attachmentKey)
        assertEquals(session.pageIndex, ui.pageIndex)
        assertEquals(session.totalPages, ui.totalPages)
        assertEquals(session.updatedAtEpochMillis, ui.lastReadAtEpochMillis)
        assertEquals("双语对照", ui.editionLabel)
        assertNull(session.toUiState(null).editionLabel)

        val storedDismissal = StoredContinueReadingDismissal(session.itemKey, session.updatedAtEpochMillis)
        val dismissal = storedDismissal.toDismissal()
        assertTrue(dismissal.hides(ui))
        assertFalse(dismissal.hides(ui.copy(lastReadAtEpochMillis = ui.lastReadAtEpochMillis + 1)))
        assertFalse(dismissal.hides(ui.copy(itemKey = "ITEM2")))

        assertTrue(session.visibleAgainst(dismissal = null, editionLabel = null))
        assertFalse(session.visibleAgainst(storedDismissal, editionLabel = "双语对照"))
        assertEquals(
            ContinueReadingPolicy.isVisible(ui, dismissal),
            session.visibleAgainst(storedDismissal, editionLabel = "双语对照")
        )
        assertTrue(
            session.copy(updatedAtEpochMillis = session.updatedAtEpochMillis + 1L)
                .visibleAgainst(storedDismissal, editionLabel = null)
        )
    }
}
