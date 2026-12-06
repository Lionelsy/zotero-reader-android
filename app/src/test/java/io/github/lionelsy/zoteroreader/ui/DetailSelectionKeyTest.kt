package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM regression tests for the detail-selection gate (`isDetailKeyCurrent` /
 * `valueForSelectedItem` in `MainViewModel.kt`).
 *
 * The production problem: `selectedItemDetails` is a Room-backed `stateIn` flow, so after the
 * user picks item B it keeps the aggregate of item A until B's query emits. The pane and every
 * detail action must treat that cached A aggregate as "not current" and show the targeted
 * loading state instead of acting on A's core.
 */
class DetailSelectionKeyTest {

    private data class FakeDetails(val itemKey: String, val title: String)

    private fun gatedValue(selectedKey: String?, details: FakeDetails?): FakeDetails? =
        valueForSelectedItem(
            selectedItemKey = selectedKey,
            valueKey = details?.itemKey,
            value = details
        )

    @Test
    fun aggregateOfTheSelectedKeyIsCurrent() {
        assertTrue(isDetailKeyCurrent("ITEM_A", "ITEM_A"))
    }

    @Test
    fun aggregateOfAnotherKeyIsNotCurrent() {
        assertFalse(isDetailKeyCurrent("ITEM_A", "ITEM_B"))
    }

    @Test
    fun missingAggregateKeyIsNotCurrent() {
        assertFalse(isDetailKeyCurrent(null, "ITEM_B"))
    }

    @Test
    fun noSelectionMakesEveryAggregateStale() {
        assertFalse(isDetailKeyCurrent("ITEM_A", null))
        assertFalse(isDetailKeyCurrent("ITEM_A", "   "))
        assertNull(gatedValue(null, FakeDetails("ITEM_A", "Paper A")))
    }

    @Test
    fun staleAggregateIsSuppressedUntilTheNewKeyArrives() {
        val cachedPrevious = FakeDetails(itemKey = "ITEM_A", title = "Paper A")

        // User just selected B; Room has not emitted B's core yet, so the flow still holds A.
        assertNull(
            "A's cached aggregate must be shown as loading for B, not rendered as B",
            gatedValue("ITEM_B", cachedPrevious)
        )

        val loadedB = FakeDetails(itemKey = "ITEM_B", title = "Paper B")
        assertEquals(loadedB, gatedValue("ITEM_B", loadedB))
    }

    @Test
    fun switchingBackShowsOnlyTheAggregateOfTheNewSelection() {
        val loadedA = FakeDetails(itemKey = "ITEM_A", title = "Paper A")
        val loadedB = FakeDetails(itemKey = "ITEM_B", title = "Paper B")

        assertEquals(loadedA, gatedValue("ITEM_A", loadedA))
        assertNull(gatedValue("ITEM_A", loadedB))
        assertNull(gatedValue("ITEM_B", loadedA))
        assertEquals(loadedB, gatedValue("ITEM_B", loadedB))
    }
}
