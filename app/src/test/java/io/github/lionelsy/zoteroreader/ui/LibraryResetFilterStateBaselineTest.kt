package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GREEN_GUARD for the H2-05 library reset work: neither reset may write the sort order preference
 * (the choice is only reset in memory), and the existing reset contracts stay intact: an account
 * switch keeps the OneDrive browser label and the chosen sort order, while "clear all data" clears
 * the label and restores the default sort order.
 *
 * Uses only symbols present at baseline `3ec0541` (`LibraryUiPointers` four-argument constructor,
 * both reset entry points, `sortOrder`, `oneDriveAuthBrowserLabel`, `resetGeneration`); it must
 * pass before and after the H2-05 fix.
 */
class LibraryResetFilterStateBaselineTest {

    private fun pointers(
        sortOrder: ItemSortOrder = ItemSortOrder.TITLE_ASC,
        persisted: MutableList<ItemSortOrder> = mutableListOf()
    ) = LibraryUiPointers(
        readerCoordinator = ReaderRequestCoordinator(),
        cancelLastReadAtWrites = {},
        cancelAttachmentDownload = {},
        initialSortOrder = sortOrder,
        persistSortOrder = { persisted += it }
    )

    @Test
    fun resetNeverPersistsSortOrderPreference() {
        val persisted = mutableListOf<ItemSortOrder>()
        val pointers = pointers(sortOrder = ItemSortOrder.TITLE_ASC, persisted = persisted)
        pointers.sortOrder.value = ItemSortOrder.TITLE_ASC
        pointers.oneDriveAuthBrowserLabel.value = "Edge"

        pointers.resetSelectionAndReaderSession()

        assertTrue("an account switch must not write the sort order preference", persisted.isEmpty())
        assertEquals(ItemSortOrder.TITLE_ASC, pointers.sortOrder.value)
        assertEquals("Edge", pointers.oneDriveAuthBrowserLabel.value)

        pointers.sortOrder.value = ItemSortOrder.TITLE_ASC
        pointers.resetForClearAll()

        assertTrue("clear all data must not write the sort order preference", persisted.isEmpty())
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, pointers.sortOrder.value)
        assertNull(pointers.oneDriveAuthBrowserLabel.value)
    }
}
