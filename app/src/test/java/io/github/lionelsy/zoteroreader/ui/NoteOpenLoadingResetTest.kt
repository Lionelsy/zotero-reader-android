package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import org.junit.Assert.assertNull
import org.junit.Test

/** JVM behavior tests that both library resets drop the full-screen note-loading placeholder. */
class NoteOpenLoadingResetTest {

    private fun pointers() = LibraryUiPointers(
        readerCoordinator = ReaderRequestCoordinator(),
        cancelLastReadAtWrites = {},
        cancelAttachmentDownload = {},
        initialSortOrder = ItemSortOrder.TITLE_ASC
    )

    @Test
    fun accountSwitchResetClearsNoteLoadingPlaceholder() {
        val pointers = pointers()
        pointers.openNoteLoading.value = NoteLoadingTarget("NOTE1", "Paper")

        pointers.resetSelectionAndReaderSession()

        assertNull(pointers.openNoteLoading.value)
    }

    @Test
    fun clearAllResetClearsNoteLoadingPlaceholder() {
        val pointers = pointers()
        pointers.openNoteLoading.value = NoteLoadingTarget("NOTE1", "Paper")

        pointers.resetForClearAll()

        assertNull(pointers.openNoteLoading.value)
    }
}
