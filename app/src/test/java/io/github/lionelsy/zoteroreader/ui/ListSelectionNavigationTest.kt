package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ui.list.ListSource
import io.github.lionelsy.zoteroreader.ui.list.applySearchDebounce
import io.github.lionelsy.zoteroreader.ui.list.resolveListSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Behaviour tests for the two rules a filter selection follows
 * ([ListSelection.afterSelectingFilter] in `MainViewModel.kt`):
 *
 *  - a jump from the detail pane's collection or tag chip starts the tapped list, so it must not
 *    keep the search term whose results were on screen before;
 *  - a sidebar view switch keeps the term, which is meant to apply to the view selected next.
 *
 * The debounce half drives the pure selection transform and `applySearchDebounce` with a local
 * `MutableStateFlow` standing in for the debounced query: it writes `jumped.searchQuery` back to
 * the flow, so it proves the applied term is cleared at once and a term still inside the window
 * never arrives. It does not exercise the production ViewModel wiring; the callback that reaches
 * `afterSelectingFilter` is pinned by `QueryListWiringTest`, because a `MainViewModel` cannot be
 * constructed on the JVM (it needs the Application and starts collecting in `init`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ListSelectionNavigationTest {

    private val collection = NavigationFilter.Collection(
        collectionKey = "COLL_A",
        collectionName = "Attention"
    )
    private val tag = NavigationFilter.Tag("transformers")

    private fun selection(
        filter: NavigationFilter,
        searchQuery: String = "",
        selectedItemKey: String? = null
    ) = ListSelection(filter = filter, searchQuery = searchQuery, selectedItemKey = selectedItemKey)

    @Test
    fun aCollectionChipJumpKeepsItsTargetAndClearsTheSearch() {
        val before = selection(
            filter = NavigationFilter.AllItems,
            searchQuery = "attention",
            selectedItemKey = "ITEM_A"
        )

        val after = before.afterSelectingFilter(collection, FilterSelectionOrigin.DETAIL_PANE_CHIP)

        assertEquals(collection, after.filter)
        assertEquals("", after.searchQuery)
        assertNull(after.selectedItemKey)
    }

    @Test
    fun aTagChipJumpKeepsItsTargetAndClearsTheSearch() {
        val before = selection(
            filter = NavigationFilter.Unread,
            searchQuery = "attention",
            selectedItemKey = "ITEM_A"
        )

        val after = before.afterSelectingFilter(tag, FilterSelectionOrigin.DETAIL_PANE_CHIP)

        assertEquals(tag, after.filter)
        assertEquals("", after.searchQuery)
        assertNull(after.selectedItemKey)
    }

    @Test
    fun aChipJumpToTheListAlreadyShownStillClearsTheSearch() {
        // Tapping the chip of the collection already selected is still a jump from the detail
        // pane: the list must show that whole collection, not the search on screen.
        val before = selection(
            filter = collection,
            searchQuery = "attention",
            selectedItemKey = "ITEM_A"
        )

        val after = before.afterSelectingFilter(collection, FilterSelectionOrigin.DETAIL_PANE_CHIP)

        assertEquals("", after.searchQuery)
        assertNull(after.selectedItemKey)
    }

    @Test
    fun aSidebarViewSwitchKeepsTheSearchTermAndDropsTheSelection() {
        val before = selection(
            filter = NavigationFilter.AllItems,
            searchQuery = "attention",
            selectedItemKey = "ITEM_A"
        )

        val after = before.afterSelectingFilter(NavigationFilter.Unread, FilterSelectionOrigin.SIDEBAR)

        assertEquals(NavigationFilter.Unread, after.filter)
        assertEquals("attention", after.searchQuery)
        assertNull(after.selectedItemKey)
    }

    @Test
    fun aSidebarSwitchToTheViewAlreadyShownChangesNothing() {
        val before = selection(filter = tag, searchQuery = "attention", selectedItemKey = "ITEM_A")

        assertEquals(
            before,
            before.afterSelectingFilter(NavigationFilter.Tag("transformers"), FilterSelectionOrigin.SIDEBAR)
        )
    }

    @Test
    fun aChipJumpClearsTheAppliedTermAndNeverLetsThePendingDebouncedTermArrive() = runTest {
        val typed = MutableStateFlow("")
        val applied = mutableListOf<String>()
        backgroundScope.launch {
            typed.applySearchDebounce(250L).collect { applied += it }
        }
        runCurrent()

        // An old search is on screen, and another term is still inside the debounce window when
        // the chip is tapped.
        typed.value = "old keyword"
        advanceTimeBy(250)
        runCurrent()
        assertEquals(ListSource.SEARCH, resolveListSource(collection, applied.last()))

        typed.value = "new keyword"
        advanceTimeBy(100)
        runCurrent()

        val jumped = selection(
            filter = collection,
            searchQuery = typed.value,
            selectedItemKey = "ITEM_A"
        ).afterSelectingFilter(collection, FilterSelectionOrigin.DETAIL_PANE_CHIP)
        typed.value = jumped.searchQuery
        runCurrent()

        // Empty at once: the list is the collection, not the search.
        assertEquals("", applied.last())
        assertEquals(ListSource.COLLECTION, resolveListSource(jumped.filter, applied.last()))

        // The term that was still waiting must never replace it afterwards.
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("", "old keyword", ""), applied)
        assertEquals(ListSource.COLLECTION, resolveListSource(jumped.filter, applied.last()))
    }
}
