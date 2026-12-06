package io.github.lionelsy.zoteroreader.ui.list

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cold-start gate must track the projection backing the *current* view. */
class ListLoadGateTest {

    @Test
    fun listLoadGate_followsActiveView() {
        assertFalse(ListLoadGate.isLoaded(notesView = true, itemsLoaded = true, notesLoaded = false))
        assertTrue(ListLoadGate.isLoaded(notesView = false, itemsLoaded = true, notesLoaded = false))
        assertTrue(ListLoadGate.isLoaded(notesView = true, itemsLoaded = false, notesLoaded = true))
        assertFalse(ListLoadGate.isLoaded(notesView = false, itemsLoaded = false, notesLoaded = true))
    }
}
