package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Behavior of the persisted list sort order: the pick survives the process, a name this build no
 * longer knows (or never had) reads as the default, and "clear all data" drops it together with
 * the library whose order it described.
 *
 * The on-disk key is written and read directly only where the scenario is an external writer: a
 * future/foreign value must not break the read. Everything else goes through [AppPreferences].
 */
class AppPreferencesSortOrderTest {

    private val strings = ResourceFileAppStrings()

    private fun newPrefs(store: InMemoryGeneralPrefsStore) =
        AppPreferences.createForTesting(generalStore = store, strings = strings)

    @Test
    fun aMissingValue_readsAsTheDefaultOrder() {
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, newPrefs(InMemoryGeneralPrefsStore()).itemSortOrder)
    }

    @Test
    fun everyPick_roundTripsThroughTheStoreByEnumName() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)

        ItemSortOrder.entries.forEach { order ->
            prefs.itemSortOrder = order
            assertEquals(order, prefs.itemSortOrder)
            assertEquals("the enum name is the stored format", order.name, store.getString(KEY))
        }

        prefs.itemSortOrder = ItemSortOrder.YEAR_DESC
        // A new instance over the same store is the next process reading what was written.
        assertEquals(ItemSortOrder.YEAR_DESC, newPrefs(store).itemSortOrder)
    }

    @Test
    fun anUnknownValue_readsAsTheDefaultOrder() {
        val store = InMemoryGeneralPrefsStore()
        store.putString(KEY, "MOST_CITED_FIRST")
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, newPrefs(store).itemSortOrder)

        // An ordinal from some other build is just as unknown: the format is the name.
        store.putString(KEY, "2")
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, newPrefs(store).itemSortOrder)
    }

    @Test
    fun clearAllData_returnsTheOrderToTheDefault() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)
        prefs.itemSortOrder = ItemSortOrder.TITLE_ASC

        prefs.clearAllSecrets()

        assertNull("the wipe must take the record with the library", store.getString(KEY))
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, prefs.itemSortOrder)
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, newPrefs(store).itemSortOrder)
    }

    private companion object {
        /** The persisted name; a future build has to keep reading it. */
        const val KEY = "item_sort_order"
    }
}
