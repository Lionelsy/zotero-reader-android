package io.github.lionelsy.zoteroreader.ui.list

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the visibility rule of the list-top "continue reading" card: only a real reading record
 * of a named item shows it, a dismissal hides exactly the record the user closed, and the next
 * reading record brings the card back.
 */
class ContinueReadingPolicyTest {

    private fun state(
        itemKey: String = "ITEM1",
        title: String = "A study of margins",
        pageIndex: Int = 12,
        totalPages: Int = 40,
        lastReadAtEpochMillis: Long = 1_700_000_000_000L
    ) = ContinueReadingUiState(
        itemKey = itemKey,
        title = title,
        attachmentKey = "ATT1",
        pageIndex = pageIndex,
        totalPages = totalPages,
        lastReadAtEpochMillis = lastReadAtEpochMillis
    )

    @Test
    fun noRecordMeansNoCard() {
        assertFalse(ContinueReadingPolicy.isVisible(null, null))
        assertFalse(ContinueReadingPolicy.isVisible(null, ContinueReadingDismissal("ITEM1", 1L)))
    }

    @Test
    fun aRealReadingRecordShowsTheCard() {
        assertTrue(ContinueReadingPolicy.isVisible(state(), null))
        assertTrue(ContinueReadingPolicy.isVisible(state(pageIndex = 0, totalPages = 1), null))
    }

    @Test
    fun incompleteRecordsNeverShowTheCard() {
        assertFalse(ContinueReadingPolicy.isVisible(state(itemKey = ""), null))
        assertFalse(ContinueReadingPolicy.isVisible(state(itemKey = "   "), null))
        assertFalse(ContinueReadingPolicy.isVisible(state(title = ""), null))
        assertFalse(ContinueReadingPolicy.isVisible(state(title = " \n"), null))
        assertFalse(ContinueReadingPolicy.isVisible(state(lastReadAtEpochMillis = 0L), null))
        assertFalse(ContinueReadingPolicy.isVisible(state(pageIndex = -1), null))
    }

    @Test
    fun aDismissalHidesOnlyTheExactRecordItClosed() {
        val closed = state()
        val dismissal = ContinueReadingDismissal(closed.itemKey, closed.lastReadAtEpochMillis)

        assertTrue(dismissal.hides(closed))
        assertFalse(ContinueReadingPolicy.isVisible(closed, dismissal))
    }

    @Test
    fun readingTheSameItemAgainBringsTheCardBack() {
        val dismissal = ContinueReadingDismissal("ITEM1", 1_700_000_000_000L)
        val readAgain = state(
            pageIndex = 30,
            lastReadAtEpochMillis = 1_700_000_000_000L + 60_000L
        )

        assertFalse(dismissal.hides(readAgain))
        assertTrue(ContinueReadingPolicy.isVisible(readAgain, dismissal))
    }

    @Test
    fun aDismissalOfOneItemDoesNotHideAnotherItem() {
        val dismissal = ContinueReadingDismissal("ITEM1", 1_700_000_000_000L)
        val otherItem = state(itemKey = "ITEM2")

        assertEquals(1_700_000_000_000L, otherItem.lastReadAtEpochMillis)
        assertFalse(dismissal.hides(otherItem))
        assertTrue(ContinueReadingPolicy.isVisible(otherItem, dismissal))
    }

    @Test
    fun progressIsTheShareOfPagesRead() {
        val state = state()
        assertEquals(ContinueReadingPolicy.progressFraction(state), 13f / 40f, 0.0001f)
        assertNotEquals(ContinueReadingPolicy.progressFraction(state), 0f)
    }

    @Test
    fun progressStaysInsideTheTrackAndIsUnknownWithoutAPageCount() {
        assertEquals(0f, ContinueReadingPolicy.progressFraction(state(totalPages = 0)), 0f)
        assertEquals(0f, ContinueReadingPolicy.progressFraction(state(totalPages = -3)), 0f)
        assertEquals(0f, ContinueReadingPolicy.progressFraction(state(pageIndex = -1)), 0f)
        assertEquals(1f, ContinueReadingPolicy.progressFraction(state(pageIndex = 40, totalPages = 40)), 0f)
        assertEquals(1f, ContinueReadingPolicy.progressFraction(state(pageIndex = 900, totalPages = 40)), 0f)
        assertEquals(0.025f, ContinueReadingPolicy.progressFraction(state(pageIndex = 0, totalPages = 40)), 0.0001f)
    }
}
