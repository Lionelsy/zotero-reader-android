package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.TagWithCount
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.ui.list.ListSource
import io.github.lionelsy.zoteroreader.ui.list.isSearchScopedToView
import io.github.lionelsy.zoteroreader.ui.list.resolveListSource
import io.github.lionelsy.zoteroreader.ui.list.shouldOfferWholeLibraryAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H2-05 (red-newapi) behaviour tests for the shared list filter state: both whole-library resets
 * restore the navigation filter, the search term and the sidebar tag filter to their defaults
 * without touching the fields each reset must keep, drive the list routing and the visible tags
 * back to the whole library, and a [SelectionWritebackGate] drops an in-flight selection
 * write-back captured under a stale reset generation or during a clear-all.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryResetFilterStateTest {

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
    fun accountSwitchResetRestoresListFilterStateAndKeepsSwitchFields() {
        val pointers = pointers()
        pointers.navigationFilter.value = NavigationFilter.Collection("COL_OLD", "旧分组")
        pointers.searchQuery.value = "attention"
        pointers.tagFilterQuery.value = "att"
        pointers.selectedItemKey.value = "ITEM_1"
        pointers.listSelection.enterSelection("ITEM_1")
        pointers.oneDriveAuthBrowserLabel.value = "Edge"
        pointers.sortOrder.value = ItemSortOrder.TITLE_ASC

        pointers.resetSelectionAndReaderSession()

        assertEquals(NavigationFilter.AllItems, pointers.navigationFilter.value)
        assertEquals("", pointers.searchQuery.value)
        assertEquals("", pointers.tagFilterQuery.value)
        assertNull(pointers.selectedItemKey.value)
        assertFalse(pointers.listSelection.selectionMode.value)
        assertTrue(pointers.listSelection.selectedItemKeys.value.isEmpty())
        assertEquals(1L, pointers.resetGeneration.value)
        assertEquals("Edge", pointers.oneDriveAuthBrowserLabel.value)
        assertEquals(ItemSortOrder.TITLE_ASC, pointers.sortOrder.value)
    }

    @Test
    fun clearAllResetRestoresListFilterStateAndClearsClearAllFields() {
        val pointers = pointers()
        pointers.navigationFilter.value = NavigationFilter.Tag("刑法")
        pointers.searchQuery.value = "合同"
        pointers.tagFilterQuery.value = "刑"
        pointers.selectedItemKey.value = "ITEM_1"
        pointers.listSelection.enterSelection("ITEM_1")
        pointers.oneDriveAuthBrowserLabel.value = "Edge"
        pointers.sortOrder.value = ItemSortOrder.TITLE_ASC

        pointers.resetForClearAll()

        assertEquals(NavigationFilter.AllItems, pointers.navigationFilter.value)
        assertEquals("", pointers.searchQuery.value)
        assertEquals("", pointers.tagFilterQuery.value)
        assertNull(pointers.selectedItemKey.value)
        assertFalse(pointers.listSelection.selectionMode.value)
        assertTrue(pointers.listSelection.selectedItemKeys.value.isEmpty())
        assertEquals(1L, pointers.resetGeneration.value)
        assertNull(pointers.oneDriveAuthBrowserLabel.value)
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, pointers.sortOrder.value)
    }

    @Test
    fun resetMovesListQueryRoutingFromScopedSearchOrTagToAllItems() {
        val pointers = pointers()
        pointers.navigationFilter.value = NavigationFilter.Collection("COL_OLD", "旧分组")
        pointers.searchQuery.value = "attention"

        assertTrue(isSearchScopedToView(pointers.navigationFilter.value))
        assertEquals(
            ListSource.SEARCH,
            resolveListSource(pointers.navigationFilter.value, pointers.searchQuery.value)
        )
        assertTrue(
            shouldOfferWholeLibraryAction(
                pointers.navigationFilter.value,
                pointers.searchQuery.value
            )
        )

        pointers.resetSelectionAndReaderSession()

        assertEquals(
            ListQueryKey(NavigationFilter.AllItems, ""),
            ListQueryKey(pointers.navigationFilter.value, pointers.searchQuery.value)
        )
        assertEquals(
            ListSource.ALL,
            resolveListSource(pointers.navigationFilter.value, pointers.searchQuery.value)
        )
        assertFalse(isSearchScopedToView(pointers.navigationFilter.value))
        assertFalse(
            shouldOfferWholeLibraryAction(
                pointers.navigationFilter.value,
                pointers.searchQuery.value
            )
        )

        pointers.navigationFilter.value = NavigationFilter.Tag("刑法")
        pointers.searchQuery.value = "合同"

        pointers.resetForClearAll()

        assertEquals(
            ListQueryKey(NavigationFilter.AllItems, ""),
            ListQueryKey(pointers.navigationFilter.value, pointers.searchQuery.value)
        )
        assertEquals(
            ListSource.ALL,
            resolveListSource(pointers.navigationFilter.value, pointers.searchQuery.value)
        )
        assertFalse(isSearchScopedToView(pointers.navigationFilter.value))
        assertFalse(
            shouldOfferWholeLibraryAction(
                pointers.navigationFilter.value,
                pointers.searchQuery.value
            )
        )
    }

    @Test
    fun clearedTagFilterRevealsAllSidebarTagsAfterEitherReset() = runTest {
        val tags = listOf(
            TagWithCount("刑法", false, 1),
            TagWithCount("合同法", false, 2),
            TagWithCount("attention", true, 3)
        )
        val pointers = pointers()
        val scheduler = testScheduler
        suspend fun visible(): List<String> = projectVisibleTags(
            showAutoTags = flowOf(false),
            tagSource = { flowOf(tags) },
            filterQuery = pointers.tagFilterQuery,
            syncRunning = flowOf(false),
            onError = { _, _ -> },
            dispatcher = UnconfinedTestDispatcher(scheduler)
        ).first().map { it.tag }

        pointers.tagFilterQuery.value = "刑"
        assertEquals(listOf("刑法"), visible())

        pointers.resetSelectionAndReaderSession()
        assertEquals(listOf("刑法", "合同法", "attention"), visible())

        pointers.tagFilterQuery.value = "att"
        pointers.resetForClearAll()
        assertEquals(listOf("刑法", "合同法", "attention"), visible())
    }

    @Test
    fun inFlightContinueReadingSelectionIsDroppedAfterAccountSwitchReset() = runTest {
        val pointers = pointers()
        pointers.navigationFilter.value = NavigationFilter.Collection("COL_OLD", "旧分组")
        pointers.searchQuery.value = "attention"
        pointers.tagFilterQuery.value = "att"
        pointers.selectedItemKey.value = "ITEM_OLD"
        val gate = SelectionWritebackGate({ pointers.resetGeneration.value }, { false })
        val started = gate.capture()
        assertEquals(0L, started)
        val release = CompletableDeferred<Unit>()
        var committed = 0
        var returned = true
        val job = launch {
            returned = gate.run(
                started,
                read = {
                    release.await()
                    "ITEM_OLD"
                },
                commit = { newKey ->
                    committed++
                    pointers.selectedItemKey.value = newKey
                }
            )
        }
        runCurrent()
        assertEquals("the coroutine is suspended in read", 0, committed)

        pointers.resetSelectionAndReaderSession()

        assertEquals(NavigationFilter.AllItems, pointers.navigationFilter.value)
        assertEquals("", pointers.searchQuery.value)
        assertEquals("", pointers.tagFilterQuery.value)
        assertNull(pointers.selectedItemKey.value)
        assertEquals(1L, pointers.resetGeneration.value)

        pointers.selectedItemKey.value = "ITEM_NEW"
        pointers.navigationFilter.value = NavigationFilter.Unread
        pointers.searchQuery.value = "new"

        release.complete(Unit)
        job.join()

        assertEquals(0, committed)
        assertFalse(returned)
        assertEquals("ITEM_NEW", pointers.selectedItemKey.value)
        assertEquals(NavigationFilter.Unread, pointers.navigationFilter.value)
        assertEquals("new", pointers.searchQuery.value)
        assertEquals(1L, pointers.resetGeneration.value)
    }

    @Test
    fun inFlightCollectionExpansionIsDroppedAfterClearAllReset() = runTest {
        val pointers = pointers()
        pointers.navigationFilter.value = NavigationFilter.Tag("刑法")
        pointers.searchQuery.value = "attention"
        pointers.tagFilterQuery.value = "刑"
        var collapsed = setOf("OLD_CHILD")
        var pinned = emptySet<String>()
        var writes = 0
        val gate = SelectionWritebackGate({ pointers.resetGeneration.value }, { false })
        val started = gate.capture()
        val release = CompletableDeferred<Unit>()
        var returned = true
        val job = launch {
            returned = gate.run(
                started,
                read = {
                    release.await()
                    setOf("OLD_PARENT")
                },
                commit = { ancestors ->
                    writes++
                    collapsed += ancestors
                    pinned += ancestors
                }
            )
        }
        runCurrent()

        pointers.resetForClearAll()

        assertEquals(NavigationFilter.AllItems, pointers.navigationFilter.value)
        assertEquals("", pointers.searchQuery.value)
        assertEquals("", pointers.tagFilterQuery.value)
        assertNull(pointers.selectedItemKey.value)
        assertEquals(1L, pointers.resetGeneration.value)

        release.complete(Unit)
        job.join()

        assertEquals(0, writes)
        assertEquals(setOf("OLD_CHILD"), collapsed)
        assertTrue(pinned.isEmpty())
        assertFalse(returned)
        assertNull(pointers.selectedItemKey.value)
        assertEquals("", pointers.searchQuery.value)
        assertEquals("", pointers.tagFilterQuery.value)
        assertEquals(NavigationFilter.AllItems, pointers.navigationFilter.value)
    }

    @Test
    fun writebackIsDroppedWhileClearAllRunsAndAdmittedWhenCurrent() = runTest {
        val pointers = pointers()
        var clearing = true
        val gate = SelectionWritebackGate({ pointers.resetGeneration.value }, { clearing })
        val commits = mutableListOf<String>()
        val dropped = gate.run(
            gate.capture(),
            read = { "ITEM_1" },
            commit = { commits += it }
        )
        assertFalse(dropped)
        assertTrue(commits.isEmpty())

        clearing = false
        val accepted = gate.run(
            gate.capture(),
            read = { "ITEM_2" },
            commit = { commits += it }
        )
        assertTrue(accepted)
        assertEquals(listOf("ITEM_2"), commits)
        assertFalse(gate.canCommit(gate.capture() - 1L))
        assertTrue(gate.canCommit(gate.capture()))
    }

    @Test
    fun repeatedResetsEachRestoreDefaultsAndAdvanceGenerationExactlyOnce() {
        val pointers = pointers()
        pointers.navigationFilter.value = NavigationFilter.Collection("COL_OLD", "旧分组")
        pointers.searchQuery.value = "attention"
        pointers.tagFilterQuery.value = "att"

        pointers.resetSelectionAndReaderSession()

        assertEquals(NavigationFilter.AllItems, pointers.navigationFilter.value)
        assertEquals("", pointers.searchQuery.value)
        assertEquals("", pointers.tagFilterQuery.value)
        assertEquals(1L, pointers.resetGeneration.value)

        pointers.navigationFilter.value = NavigationFilter.Tag("刑法")
        pointers.searchQuery.value = "合同"
        pointers.tagFilterQuery.value = "刑"
        pointers.selectedItemKey.value = "ITEM_2"

        pointers.resetForClearAll()

        assertEquals(NavigationFilter.AllItems, pointers.navigationFilter.value)
        assertEquals("", pointers.searchQuery.value)
        assertEquals("", pointers.tagFilterQuery.value)
        assertNull(pointers.selectedItemKey.value)
        assertEquals(2L, pointers.resetGeneration.value)
    }
}
