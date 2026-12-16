package io.github.lionelsy.zoteroreader.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.saveable.SaverScope
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The list scroll reset rule (quality backlog `shell-1`).
 *
 * The bug: every filter and every search shared one `LazyListState`, and nothing scrolled it when
 * the list under it changed. The new list kept the old index: an index inside the new list showed
 * its middle, an index past its end clamped to its last rows. Only a result shorter than one
 * screen looked right.
 *
 * [ListScrollAnchor] decides when the pane's scroll position belongs to a different list than the
 * one it is now showing. It is pure; the wiring that scrolls is pinned in `ListScrollResetContractTest`.
 */
class ListScrollAnchorTest {

    private val allItems = ListQueryKey(NavigationFilter.AllItems, "")
    private val unread = ListQueryKey(NavigationFilter.Unread, "")
    private val collection = ListQueryKey(NavigationFilter.Collection("C1", "Reading"), "")
    private val searchA = ListQueryKey(NavigationFilter.AllItems, "attention")
    private val searchB = ListQueryKey(NavigationFilter.AllItems, "attention is")

    private fun saveAnchor(anchor: ListScrollAnchor): List<String>? =
        with(ListScrollAnchorSaver) { with(SaverScope { true }) { save(anchor) } }

    @Test
    fun theFirstListIsOnlyRemembered_soAColdStartKeepsItsRestoredPosition() {
        val anchor = ListScrollAnchor()
        assertFalse("a list that is merely shown is not a change", anchor.accept(collection))
        assertFalse(anchor.accept(collection))
    }

    @Test
    fun anotherFilterScrollsOnce_andThenNeverAgainForThatList() {
        val anchor = ListScrollAnchor()
        anchor.accept(allItems)

        assertTrue("another collection is another list", anchor.accept(collection))
        // Sync re-emissions carry new rows under the same key: same list, position kept.
        assertFalse(anchor.accept(collection))
        assertFalse(anchor.accept(collection))

        assertTrue("the unread view is another list", anchor.accept(unread))
        assertFalse(anchor.accept(unread))
    }

    @Test
    fun anotherSearchTermScrolls_andSoDoesClearingIt() {
        val anchor = ListScrollAnchor()
        anchor.accept(allItems)

        assertTrue("typing narrows the list to a new one", anchor.accept(searchA))
        assertFalse("the debounced query did not change: same list", anchor.accept(searchA))
        assertTrue("another term is another list", anchor.accept(searchB))
        assertTrue(
            "clearing the search is the unfiltered list again, not the position the search left",
            anchor.accept(allItems)
        )
    }

    @Test
    fun anotherSortOrderIsAnotherList_forAListThatFollowsTheSortOrder() {
        val anchor = ListScrollAnchor()
        val newestFirst = ListQueryKey(NavigationFilter.AllItems, "", ItemSortOrder.DATE_ADDED_DESC)
        val byTitle = ListQueryKey(NavigationFilter.AllItems, "", ItemSortOrder.TITLE_ASC)
        assertFalse("shown for the first time", anchor.accept(newestFirst))

        assertTrue(
            "the same selection in another order is another list, and it starts at its top: the " +
                "item that was at the top is somewhere else now",
            anchor.accept(byTitle)
        )
        assertFalse("rows changed under the same order: same list, position kept", anchor.accept(byTitle))
        assertTrue("and back again", anchor.accept(newestFirst))
    }

    @Test
    fun aListThatKeepsItsOwnOrderCarriesNoSort_andIsNotMovedByOne() {
        val anchor = ListScrollAnchor()
        val notes = ListQueryKey(NavigationFilter.AllNotes, "summary")
        assertNull("the notes list carries no sort order", notes.sort)
        assertFalse("shown for the first time", anchor.accept(notes))
        assertFalse(
            "the notes list is the same list whatever the sort order is elsewhere",
            anchor.accept(ListQueryKey(NavigationFilter.AllNotes, "summary"))
        )
        // Two keys that differ in nothing but an explicit null are the same list.
        assertFalse(anchor.accept(ListQueryKey(NavigationFilter.AllNotes, "summary", null)))
    }

    @Test
    fun goingBackToAPreviousListStillStartsAtItsTop() {
        val anchor = ListScrollAnchor()
        anchor.accept(allItems)
        anchor.accept(collection)

        assertTrue("only the immediately previous list is remembered", anchor.accept(allItems))
    }

    @Test
    fun theSameCollectionIsTheSameList_evenWhenItsRowsChanged() {
        val anchor = ListScrollAnchor()
        val key = ListQueryKey(NavigationFilter.Collection("C1", "Reading"), "")
        anchor.accept(key)

        assertFalse(
            "tapping the collection that is already shown must not jump to the top",
            anchor.accept(ListQueryKey(NavigationFilter.Collection("C1", "Reading"), ""))
        )
        assertTrue(
            "a tag and a collection are different lists",
            anchor.accept(ListQueryKey(NavigationFilter.Tag("Reading"), ""))
        )
    }

    @Test
    fun aRecreatedAnchorDoesNotMistakeTheSameListForAChange() {
        // Rotation, a fold or a layout swap re-creates the pane's composition; the anchor is what
        // the root remembers. A fresh anchor (cold start, no saved state) is asked about the first
        // list it sees; process death saves and restores the anchor instead.
        val first = ListScrollAnchor()
        first.accept(collection)

        val recreated = ListScrollAnchor()
        assertFalse(recreated.accept(collection))
    }

    @Test
    fun theItemAndNotesAnchorsAreIndependent() {
        val items = ListScrollAnchor()
        val notes = ListScrollAnchor()
        val allNotes = ListQueryKey(NavigationFilter.AllNotes, "")
        val allNotesSearched = ListQueryKey(NavigationFilter.AllNotes, "summary")
        // Both lists were last shown for the notes view without a search.
        items.accept(allNotes)
        notes.accept(allNotes)

        // A search in the notes view is a change for the notes list...
        assertTrue(notes.accept(allNotesSearched))
        // ...and the item list is asked about the same key separately: one answer per list, so a
        // list can never be scrolled because the other one changed.
        assertTrue(items.accept(allNotesSearched))
        assertFalse(notes.accept(allNotesSearched))
        assertFalse(items.accept(allNotesSearched))
    }

    /**
     * The pane asks for the top while the list under it may not be laid out at all (the notes
     * list before the notes view was opened, the list behind the cold-start skeleton). The
     * request only records the position, so it is answered at once and the list starts there
     * whenever it is first measured. The suspending `scrollToItem` would wait for that layout.
     */
    @Test
    fun aScrollRequestReachesAListStateThatWasNeverLaidOut_andWaitsForNothing() {
        val state = LazyListState(firstVisibleItemIndex = 40, firstVisibleItemScrollOffset = 12)
        assertEquals(40, state.firstVisibleItemIndex)

        state.requestScrollToItem(0)

        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun theAnchorSaverRoundTripsEveryFilterQueryAndSort() {
        val filters = listOf(
            NavigationFilter.AllItems,
            NavigationFilter.Unread,
            NavigationFilter.RecentlyRead,
            NavigationFilter.CachedOffline,
            NavigationFilter.AllNotes,
            NavigationFilter.Collection("C1", "Reading"),
            NavigationFilter.Tag("Reading")
        )
        val queries = listOf("", "attention", "attention is")
        val sorts = listOf(
            null,
            ItemSortOrder.DATE_ADDED_DESC,
            ItemSortOrder.YEAR_DESC,
            ItemSortOrder.TITLE_ASC
        )
        val otherKey = ListQueryKey(
            NavigationFilter.Tag("__other__"),
            "__other__",
            ItemSortOrder.YEAR_DESC
        )
        assertNull("a fresh anchor remembers no list", ListScrollAnchor().savedKey())

        for (filter in filters) {
            for (query in queries) {
                for (sort in sorts) {
                    val key = ListQueryKey(filter, query, sort)
                    val encoded = encodeListQueryKey(key)
                    assertTrue("$key encodes to a saved list", encoded.isNotEmpty())
                    assertEquals("the encoding round-trips $key", key, decodeListQueryKey(encoded))

                    val anchor = ListScrollAnchor()
                    assertFalse(anchor.accept(key))
                    assertEquals("the anchor saves the list it last saw", key, anchor.savedKey())
                    val saved = saveAnchor(anchor)
                    assertNotNull("a shown list is saved", saved)
                    val restored = ListScrollAnchorSaver.restore(saved!!)
                    assertNotNull("a saved anchor is restored", restored)
                    assertFalse("the same list after restore is not a change", restored!!.accept(key))
                    assertTrue("another list after restore is a change", restored.accept(otherKey))
                }
            }
        }
    }

    @Test
    fun anAnchorSeededWithItsListKeyKeepsThatListAndDetectsAnother() {
        val key = ListQueryKey(NavigationFilter.Unread, "attention", ItemSortOrder.YEAR_DESC)
        val anchor = ListScrollAnchor(key)

        assertEquals("the seeded list key is what a save would carry", key, anchor.savedKey())
        assertFalse("the seeded list is not a change", anchor.accept(key))
        assertEquals(key, anchor.savedKey())

        val other = ListQueryKey(NavigationFilter.AllItems, "", ItemSortOrder.YEAR_DESC)
        assertTrue("another list is a change after a seeded restore", anchor.accept(other))
        assertEquals(other, anchor.savedKey())
    }

    @Test
    fun malformedSavedAnchorRestoresWithoutAListKey() {
        val key = ListQueryKey(NavigationFilter.Tag("Reading"), "attention", ItemSortOrder.TITLE_ASC)
        val encoded = encodeListQueryKey(key)
        assertNull("an empty encoding is no list key", decodeListQueryKey(emptyList()))
        assertNull("a truncated encoding is no list key", decodeListQueryKey(encoded.dropLast(1)))
        assertNull("an extended encoding is no list key", decodeListQueryKey(encoded + "extra"))

        val coldAnchor = ListScrollAnchorSaver.restore(emptyList())
        assertNotNull("an empty save restores an anchor", coldAnchor)
        assertNull("the cold anchor remembers no list", coldAnchor!!.savedKey())

        val malformedAnchor = ListScrollAnchorSaver.restore(encoded.dropLast(1))
        assertNotNull("a malformed save restores an anchor", malformedAnchor)
        assertNull("a malformed save restores no list key", malformedAnchor!!.savedKey())
    }
}
