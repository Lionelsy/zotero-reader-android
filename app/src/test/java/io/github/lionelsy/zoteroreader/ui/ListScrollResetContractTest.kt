package io.github.lionelsy.zoteroreader.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.saveable.SaverScope
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.ui.list.Preordered
import io.github.lionelsy.zoteroreader.ui.list.RowsSnapshot
import io.github.lionelsy.zoteroreader.ui.list.applyOrder
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocus
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocusScrollTarget
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocusState
import io.github.lionelsy.zoteroreader.ui.settings.settingsFocusScroll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural tests for the list scroll reset and the state the panes feed it: a list shown for
 * another filter, search or sort starts at its top; another list's state is untouched; a null key
 * is no list; the notes key never carries a sort; the shared list projection starts with null
 * and delivers the key together with its rows; the persisted sort order round-trips through the
 * preference; and the first-run Settings focus waits for the crash report and is consumed once.
 */
class ListScrollResetContractTest {

    private fun itemRow(
        key: String,
        dateAdded: String = "2024-01-01",
        title: String = key
    ) = ItemListRow(
        key = key,
        itemType = "journalArticle",
        title = title,
        date = "2024",
        year = "",
        dateAdded = dateAdded
    )

    private fun saveScrollAnchor(anchor: ListScrollAnchor): List<String>? =
        with(ListScrollAnchorSaver) { with(SaverScope { true }) { save(anchor) } }

    @Test
    fun eachListScrollsToTheTopOnlyWhenItsOwnKeyChanges() {
        val itemAnchor = ListScrollAnchor()
        val noteAnchor = ListScrollAnchor()
        val itemKeyA = ListQueryKey(NavigationFilter.AllItems, "")
        val itemKeyB = ListQueryKey(NavigationFilter.Unread, "")
        val noteKeyA = ListQueryKey(NavigationFilter.AllNotes, "")
        val noteKeyB = ListQueryKey(NavigationFilter.AllNotes, "summary")

        val itemState = LazyListState(firstVisibleItemIndex = 10)
        val noteState = LazyListState(firstVisibleItemIndex = 10)
        applyListScrollKeyChange(itemAnchor, itemKeyA, itemState)
        applyListScrollKeyChange(noteAnchor, noteKeyA, noteState)
        assertEquals("the first list is only remembered", 10, itemState.firstVisibleItemIndex)
        assertEquals(10, noteState.firstVisibleItemIndex)

        applyListScrollKeyChange(itemAnchor, null, itemState)
        applyListScrollKeyChange(itemAnchor, itemKeyA, itemState)
        assertEquals("no key and the same key must not scroll", 10, itemState.firstVisibleItemIndex)

        applyListScrollKeyChange(itemAnchor, itemKeyB, itemState)
        assertEquals("another item list starts at its top", 0, itemState.firstVisibleItemIndex)
        assertEquals("the notes list is untouched by an item-list change", 10, noteState.firstVisibleItemIndex)

        itemState.requestScrollToItem(10)
        applyListScrollKeyChange(itemAnchor, itemKeyB, itemState)
        assertEquals("the same item list a second time does not scroll", 10, itemState.firstVisibleItemIndex)

        val freshItemAnchor = ListScrollAnchor()
        val freshNoteAnchor = ListScrollAnchor()
        val freshItemState = LazyListState(firstVisibleItemIndex = 10)
        val freshNoteState = LazyListState(firstVisibleItemIndex = 10)
        applyListScrollKeyChange(freshItemAnchor, itemKeyA, freshItemState)
        applyListScrollKeyChange(freshNoteAnchor, noteKeyA, freshNoteState)
        // A null key is no list: it must not change which list the anchor remembers.
        applyListScrollKeyChange(freshNoteAnchor, null, freshNoteState)
        applyListScrollKeyChange(freshNoteAnchor, noteKeyB, freshNoteState)
        assertEquals("another notes list starts at its top", 0, freshNoteState.firstVisibleItemIndex)
        assertEquals(
            "the item list is untouched by a notes-list change",
            10,
            freshItemState.firstVisibleItemIndex
        )
    }

    @Test
    fun processDeathWithResetFilterStartsTheRestoredListAtItsTop() {
        val previousKey = ListQueryKey(
            NavigationFilter.Collection("C1", "Reading"),
            "attention",
            ItemSortOrder.DATE_ADDED_DESC
        )
        val listBeforeDeath = LazyListState(
            firstVisibleItemIndex = 40,
            firstVisibleItemScrollOffset = 16
        )
        val anchorBeforeDeath = ListScrollAnchor()
        applyListScrollKeyChange(anchorBeforeDeath, previousKey, listBeforeDeath)
        assertEquals("the first list is only remembered", 40, listBeforeDeath.firstVisibleItemIndex)
        assertEquals(16, listBeforeDeath.firstVisibleItemScrollOffset)

        val saved = saveScrollAnchor(anchorBeforeDeath)
        assertNotNull("the shown list is saved for restoration", saved)

        val restoredAnchor = ListScrollAnchorSaver.restore(saved!!)
        assertNotNull("the saved anchor is restored", restoredAnchor)
        val restoredList = LazyListState(
            firstVisibleItemIndex = 40,
            firstVisibleItemScrollOffset = 16
        )
        val resetKey = ListQueryKey(
            NavigationFilter.AllItems,
            "",
            ItemSortOrder.DATE_ADDED_DESC
        )
        applyListScrollKeyChange(restoredAnchor!!, resetKey, restoredList)

        assertEquals(
            "a filter reset by process death starts the default list at its top",
            0,
            restoredList.firstVisibleItemIndex
        )
        assertEquals(0, restoredList.firstVisibleItemScrollOffset)
    }

    @Test
    fun rotationOrLayoutSwapRestoresTheSameListKeyAndKeepsThePosition() {
        val key = ListQueryKey(
            NavigationFilter.Collection("C1", "Reading"),
            "attention",
            ItemSortOrder.TITLE_ASC
        )
        val anchorBeforeChange = ListScrollAnchor()
        anchorBeforeChange.accept(key)
        val saved = saveScrollAnchor(anchorBeforeChange)
        assertNotNull("the shown list is saved for restoration", saved)

        val restoredAnchor = ListScrollAnchorSaver.restore(saved!!)
        assertNotNull("the saved anchor is restored", restoredAnchor)
        val restoredList = LazyListState(
            firstVisibleItemIndex = 40,
            firstVisibleItemScrollOffset = 16
        )
        applyListScrollKeyChange(restoredAnchor!!, key, restoredList)

        assertEquals(
            "the same list keeps its position across a configuration change",
            40,
            restoredList.firstVisibleItemIndex
        )
        assertEquals(16, restoredList.firstVisibleItemScrollOffset)

        val swappedAnchor = ListScrollAnchor(key)
        assertEquals("a swapped-in anchor remembers the same list", key, swappedAnchor.savedKey())
        assertFalse(
            "showing the same list after a layout swap is not a change",
            swappedAnchor.accept(key)
        )
    }

    @Test
    fun processDeathAfterSearchClearsTermAndStartsAtTop() {
        val previousKey = ListQueryKey(
            NavigationFilter.AllItems,
            "attention",
            ItemSortOrder.TITLE_ASC
        )
        val anchorBeforeDeath = ListScrollAnchor()
        anchorBeforeDeath.accept(previousKey)
        val saved = saveScrollAnchor(anchorBeforeDeath)
        assertNotNull("the searched list is saved for restoration", saved)

        val restoredAnchor = ListScrollAnchorSaver.restore(saved!!)
        assertNotNull("the saved anchor is restored", restoredAnchor)
        val restoredList = LazyListState(
            firstVisibleItemIndex = 30,
            firstVisibleItemScrollOffset = 8
        )
        val resetKey = ListQueryKey(
            NavigationFilter.AllItems,
            "",
            ItemSortOrder.TITLE_ASC
        )
        applyListScrollKeyChange(restoredAnchor!!, resetKey, restoredList)

        assertEquals(
            "a search cleared by process death starts the default list at its top",
            0,
            restoredList.firstVisibleItemIndex
        )
        assertEquals(0, restoredList.firstVisibleItemScrollOffset)
    }

    @Test
    fun processDeathOnDefaultAllItemsKeepsRestoredPosition() {
        val key = ListQueryKey(
            NavigationFilter.AllItems,
            "",
            ItemSortOrder.DATE_ADDED_DESC
        )
        val anchorBeforeDeath = ListScrollAnchor()
        anchorBeforeDeath.accept(key)
        val saved = saveScrollAnchor(anchorBeforeDeath)
        assertNotNull("the default list is saved for restoration", saved)

        val restoredAnchor = ListScrollAnchorSaver.restore(saved!!)
        assertNotNull("the saved anchor is restored", restoredAnchor)
        val restoredList = LazyListState(
            firstVisibleItemIndex = 40,
            firstVisibleItemScrollOffset = 16
        )
        applyListScrollKeyChange(restoredAnchor!!, key, restoredList)

        assertEquals(
            "the same default list keeps its restored position after process death",
            40,
            restoredList.firstVisibleItemIndex
        )
        assertEquals(16, restoredList.firstVisibleItemScrollOffset)
    }

    @Test
    fun theSortOrderIsPartOfTheItemsKey_andOfNoOther() {
        val key = ListQueryKey(NavigationFilter.AllItems, "attention")
        val snapshot = RowsSnapshot(
            rows = listOf(
                itemRow("DATE_NEWER", dateAdded = "2024-01-03", title = "Zeta"),
                itemRow("DATE_OLDER", dateAdded = "2024-01-02", title = "Alpha")
            ),
            preordered = Preordered.NONE
        )

        val byDate = displayedItemsFor(key, snapshot, ItemSortOrder.DATE_ADDED_DESC)
        assertEquals(key.copy(sort = ItemSortOrder.DATE_ADDED_DESC), byDate.key)
        assertEquals(listOf("DATE_NEWER", "DATE_OLDER"), byDate.rows.map { it.key })
        assertEquals(
            applyOrder(snapshot, ItemSortOrder.DATE_ADDED_DESC).map { it.key },
            byDate.rows.map { it.key }
        )

        val byTitle = displayedItemsFor(key, snapshot, ItemSortOrder.TITLE_ASC)
        assertEquals(key.copy(sort = ItemSortOrder.TITLE_ASC), byTitle.key)
        assertEquals(listOf("DATE_OLDER", "DATE_NEWER"), byTitle.rows.map { it.key })
        assertTrue("changing the sort order is another list key", byDate.key != byTitle.key)

        val notesRows = listOf(
            NoteSummaryRow(key = "NOTE_1", parentItemKey = "ITEM", title = "Note")
        )
        val notesKey = ListQueryKey(NavigationFilter.AllNotes, "summary")
        val notes = displayedNotesFor(notesKey, notesRows)
        assertEquals(notesRows, notes.rows)
        assertEquals(notesKey, notes.key)
        assertNull("the notes list carries no sort order", notes.key.sort)
        val notesWithSort = displayedNotesFor(
            ListQueryKey(NavigationFilter.AllNotes, "summary", ItemSortOrder.TITLE_ASC),
            notesRows
        )
        assertNull("a sort on the incoming key is dropped for the notes list", notesWithSort.key.sort)
        assertEquals("the notes key is unaffected by the item sort order", notes.key, notesWithSort.key)

        var persisted: ItemSortOrder? = null
        val sortState = SortOrderState(
            initial = ItemSortOrder.YEAR_DESC,
            persist = { order -> persisted = order }
        )
        assertEquals(ItemSortOrder.YEAR_DESC, sortState.state.value)
        sortState.update(ItemSortOrder.TITLE_ASC)
        assertEquals(ItemSortOrder.TITLE_ASC, sortState.state.value)
        assertEquals("a pick is written back to the preference", ItemSortOrder.TITLE_ASC, persisted)
        val restarted = SortOrderState(
            initial = persisted ?: ItemSortOrder.DATE_ADDED_DESC,
            persist = {}
        )
        assertEquals("a new process starts in the persisted order", ItemSortOrder.TITLE_ASC, restarted.state.value)
        sortState.resetForClearAll()
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, sortState.state.value)
    }

    @Test
    fun theFirstRunSettingsFocusWaitsForTheCrashReportAndIsConsumedOnce() {
        assertNull(
            "nothing scrolls before the crash report is known",
            settingsFocusScroll(SettingsFocus.ZOTERO_KEY, crashReportLoaded = false, hasCrashReport = false)
        )
        assertNull(
            settingsFocusScroll(SettingsFocus.ONEDRIVE, crashReportLoaded = false, hasCrashReport = true)
        )
        assertNull(
            settingsFocusScroll(SettingsFocus.NONE, crashReportLoaded = true, hasCrashReport = false)
        )

        val zotero = settingsFocusScroll(
            SettingsFocus.ZOTERO_KEY,
            crashReportLoaded = true,
            hasCrashReport = false
        )
        assertNotNull(zotero)
        assertEquals(SettingsFocusScrollTarget.ZOTERO_KEY, zotero!!.target)
        assertEquals(0, zotero.scrollIndex)

        val zoteroWithCrash = settingsFocusScroll(
            SettingsFocus.ZOTERO_KEY,
            crashReportLoaded = true,
            hasCrashReport = true
        )!!
        assertEquals(SettingsFocusScrollTarget.ZOTERO_KEY, zoteroWithCrash.target)
        assertEquals(1, zoteroWithCrash.scrollIndex)

        val oneDrive = settingsFocusScroll(
            SettingsFocus.ONEDRIVE,
            crashReportLoaded = true,
            hasCrashReport = false
        )!!
        assertEquals(SettingsFocusScrollTarget.ONEDRIVE, oneDrive.target)
        assertEquals(1, oneDrive.scrollIndex)

        val oneDriveWithCrash = settingsFocusScroll(
            SettingsFocus.ONEDRIVE,
            crashReportLoaded = true,
            hasCrashReport = true
        )!!
        assertEquals(SettingsFocusScrollTarget.ONEDRIVE, oneDriveWithCrash.target)
        assertEquals(2, oneDriveWithCrash.scrollIndex)

        val focusState = SettingsFocusState()
        assertEquals(SettingsFocus.NONE, focusState.focus.value)
        focusState.openSettingsFor(SettingsFocus.ZOTERO_KEY)
        assertEquals(SettingsFocus.ZOTERO_KEY, focusState.focus.value)
        assertNotNull(
            settingsFocusScroll(focusState.focus.value, crashReportLoaded = true, hasCrashReport = false)
        )
        focusState.consumeSettingsFocus()
        assertEquals("the applied request is consumed", SettingsFocus.NONE, focusState.focus.value)
        assertNull(
            "a rebuilt Settings must not scroll or steal focus again",
            settingsFocusScroll(focusState.focus.value, crashReportLoaded = true, hasCrashReport = false)
        )
        focusState.openSettingsFor(SettingsFocus.ONEDRIVE)
        focusState.closeSettings()
        assertEquals(SettingsFocus.NONE, focusState.focus.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun theKeyTravelsWithTheRowsInOneStateFlow() = runTest {
        val flowScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val keyA = ListQueryKey(NavigationFilter.AllItems, "attention")
            val keyB = ListQueryKey(NavigationFilter.Unread, "")
            val snapshotA = RowsSnapshot(
                rows = listOf(
                    itemRow("NEW", dateAdded = "2024-01-02", title = "Zeta"),
                    itemRow("OLD", dateAdded = "2024-01-01", title = "Alpha")
                ),
                preordered = Preordered.NONE
            )
            val snapshotB = RowsSnapshot(
                rows = listOf(
                    itemRow("B2", dateAdded = "2024-02-02", title = "Beta"),
                    itemRow("B1", dateAdded = "2024-02-01", title = "Alpha")
                ),
                preordered = Preordered.NONE
            )
            val keyedItems = MutableStateFlow(keyA to snapshotA)
            val sortOrder = MutableStateFlow(ItemSortOrder.DATE_ADDED_DESC)
            val errors = mutableListOf<Throwable>()
            var loadedCount = 0
            val displayedList = displayedItemsFlow(
                keyedItems = keyedItems,
                sortOrder = sortOrder,
                scope = flowScope,
                onError = { errors += it },
                onLoaded = { loadedCount++ },
                dispatcher = UnconfinedTestDispatcher(testScheduler)
            )
            assertNull("no list before the first real emission", displayedList.value)

            val emissions = mutableListOf<DisplayedList<ItemListRow>?>()
            val job = launch(UnconfinedTestDispatcher(testScheduler)) {
                displayedList.collect { emissions += it }
            }
            assertEquals(listOf<DisplayedList<ItemListRow>?>(null), emissions)
            advanceUntilIdle()

            val first = emissions.last()
            assertNotNull("the first real emission is a list", first)
            assertEquals("rows arrive with the key they were loaded for", keyA.copy(sort = ItemSortOrder.DATE_ADDED_DESC), first!!.key)
            assertEquals(listOf("NEW", "OLD"), first.rows.map { it.key })
            assertEquals(
                applyOrder(snapshotA, ItemSortOrder.DATE_ADDED_DESC).map { it.key },
                first.rows.map { it.key }
            )
            assertTrue("a real emission marks the list as loaded", loadedCount >= 1)

            keyedItems.value = keyB to snapshotB
            advanceUntilIdle()
            val second = emissions.last()!!
            assertEquals(keyB.copy(sort = ItemSortOrder.DATE_ADDED_DESC), second.key)
            assertEquals(listOf("B2", "B1"), second.rows.map { it.key })

            sortOrder.value = ItemSortOrder.TITLE_ASC
            advanceUntilIdle()
            val third = emissions.last()!!
            assertEquals(keyB.copy(sort = ItemSortOrder.TITLE_ASC), third.key)
            assertEquals(listOf("B1", "B2"), third.rows.map { it.key })
            assertTrue("no error on the normal path", errors.isEmpty())
            job.cancel()

            val failingErrors = mutableListOf<Throwable>()
            var failingLoaded = 0
            val failing = displayedItemsFlow(
                keyedItems = flow<Pair<ListQueryKey, RowsSnapshot>> {
                    throw IllegalStateException("query failed")
                },
                sortOrder = MutableStateFlow(ItemSortOrder.DATE_ADDED_DESC),
                scope = flowScope,
                onError = { failingErrors += it },
                onLoaded = { failingLoaded++ },
                dispatcher = UnconfinedTestDispatcher(testScheduler)
            )
            assertNull(failing.value)
            val failingEmissions = mutableListOf<DisplayedList<ItemListRow>?>()
            val failingJob = launch(UnconfinedTestDispatcher(testScheduler)) {
                failing.collect { failingEmissions += it }
            }
            advanceUntilIdle()
            assertEquals(listOf<DisplayedList<ItemListRow>?>(null), failingEmissions)
            assertEquals(1, failingErrors.size)
            assertEquals("a failed query still marks the list as loaded", 1, failingLoaded)
            failingJob.cancel()
        } finally {
            flowScope.cancel()
        }
    }
}
