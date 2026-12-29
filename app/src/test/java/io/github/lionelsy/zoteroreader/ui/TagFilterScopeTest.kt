package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemTagEntity
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroSyncRepositoryTest
import io.github.lionelsy.zoteroreader.ui.list.ListRowsScope
import io.github.lionelsy.zoteroreader.ui.list.ListSource
import io.github.lionelsy.zoteroreader.ui.list.Preordered
import io.github.lionelsy.zoteroreader.ui.list.RowsSnapshot
import io.github.lionelsy.zoteroreader.ui.list.applyShowAutoTagsPreference
import io.github.lionelsy.zoteroreader.ui.list.itemListRowsFlow
import io.github.lionelsy.zoteroreader.ui.list.itemListRowsFor
import io.github.lionelsy.zoteroreader.ui.list.resolveListSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the H3-07 "show automatic tags" list scope (decision A2):
 *
 * - tag rows follow the switch through `itemListRowsFlow` without changing the 6-part
 *   [ListQueryKey], resetting the load gate once per effective scope change;
 * - a tag view's scoped search narrows its whole-library hits to the same tag rows under both
 *   switch values;
 * - a pure-automatic tag filter stays on its tag key and shows no rows when the switch is off;
 * - select-all/batch keys equal the visible tag rows under both switch values;
 * - `applyShowAutoTagsPreference` writes only on a real change and clears the selection and
 *   pending batch confirmation through `onScopeChanged`;
 * - an external preference flip on a tag view fires `onAutoTagScopeChanged` once before the new
 *   scope starts and re-queries with the new `includeAutomatic`;
 * - flipping the preference outside a tag view restarts neither rows nor the scope and never
 *   fires the callback (effective value stays false).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TagFilterScopeTest {

    private fun seedDao(): ZoteroSyncRepositoryTest.FakeLibraryDao {
        val dao = ZoteroSyncRepositoryTest.FakeLibraryDao()
        dao.items["A"] = ItemEntity(key = "A", itemType = "journalArticle", title = "Manual AI")
        dao.items["B"] = ItemEntity(key = "B", itemType = "journalArticle", title = "Auto AI")
        dao.items["D"] = ItemEntity(key = "D", itemType = "journalArticle", title = "Auto only")
        dao.itemTags["A" to "AI"] = ItemTagEntity(itemKey = "A", tag = "AI", isAutomatic = false)
        dao.itemTags["B" to "AI"] = ItemTagEntity(itemKey = "B", tag = "AI", isAutomatic = true)
        dao.itemTags["D" to "AI2"] = ItemTagEntity(itemKey = "D", tag = "AI2", isAutomatic = true)
        return dao
    }

    private fun rowOf(key: String): ItemListRow = ItemListRow(
        key = key,
        itemType = "journalArticle",
        title = key
    )

    @Test
    fun tagRowsFollowShowAutoTagsSwitchWithoutChangingTheListKey() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filter = MutableStateFlow<NavigationFilter>(NavigationFilter.Tag("AI"))
        val query = MutableStateFlow("")
        val showAutoTags = MutableStateFlow(false)
        val seen = mutableListOf<Pair<ListQueryKey, RowsSnapshot>>()
        val scopes = mutableListOf<ListRowsScope>()
        val errors = mutableListOf<Throwable>()
        var resets = 0
        val tracker = ListLoadResetTracker<ListRowsScope>()
        val dao = seedDao()

        val flow = itemListRowsFlow(
            navigationFilter = filter,
            debouncedQuery = query,
            showAutoTags = showAutoTags,
            onScopeStart = { scope ->
                scopes += scope
                tracker.begin(scope) { resets++ }
            },
            rowsFor = { scope ->
                itemListRowsFor(
                    dao = dao,
                    source = resolveListSource(scope.key.filter, scope.key.query),
                    filter = scope.key.filter,
                    query = scope.key.query,
                    includeAutomatic = scope.includeAutomatic,
                    syncRunning = flowOf(false),
                    searchItems = { flowOf(emptyList()) }
                )
            },
            onError = { errors += it }
        )
        backgroundScope.launch(dispatcher) { flow.collect { seen += it } }
        runCurrent()
        assertEquals(listOf("A"), seen.last().second.rows.map { it.key })

        showAutoTags.value = true
        runCurrent()
        assertEquals(listOf("A", "B"), seen.last().second.rows.map { it.key })

        showAutoTags.value = false
        runCurrent()
        assertEquals(listOf("A"), seen.last().second.rows.map { it.key })

        assertEquals(
            listOf(listOf("A"), listOf("A", "B"), listOf("A")),
            seen.map { (_, snapshot) -> snapshot.rows.map { it.key } }
        )
        assertEquals(3, seen.size)
        val expectedKey = ListQueryKey(NavigationFilter.Tag("AI"), "")
        assertTrue("every emission keeps the same tag ListQueryKey", seen.all { it.first == expectedKey })
        assertEquals(listOf(false, true, false), scopes.map { it.includeAutomatic })
        assertEquals(3, resets)
        assertTrue("no errors", errors.isEmpty())
    }

    @Test
    fun tagViewScopedSearchNarrowsToTheSameTagRowsUnderBothSwitches() = runTest {
        val filter = NavigationFilter.Tag("AI")
        val query = "needle"
        assertEquals(ListSource.SEARCH, resolveListSource(filter, query))
        val hits = listOf(rowOf("A"), rowOf("B"))

        val offRows = itemListRowsFor(
            dao = seedDao(),
            source = ListSource.SEARCH,
            filter = filter,
            query = query,
            includeAutomatic = false,
            syncRunning = flowOf(false),
            searchItems = { flowOf(hits) }
        ).first()
        assertEquals(
            "OFF narrows the hits to the manual tag rows",
            listOf("A"),
            offRows.rows.map { it.key }
        )

        val onRows = itemListRowsFor(
            dao = seedDao(),
            source = ListSource.SEARCH,
            filter = filter,
            query = query,
            includeAutomatic = true,
            syncRunning = flowOf(false),
            searchItems = { flowOf(hits) }
        ).first()
        assertEquals(
            "ON keeps the manual and automatic tag rows",
            listOf("A", "B"),
            onRows.rows.map { it.key }
        )
    }

    @Test
    fun hiddenPureAutoTagFilterStaysSelectedAndShowsNoRowsWhenSwitchIsOff() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filter = MutableStateFlow<NavigationFilter>(NavigationFilter.Tag("AI2"))
        val query = MutableStateFlow("")
        val showAutoTags = MutableStateFlow(false)
        val seen = mutableListOf<Pair<ListQueryKey, RowsSnapshot>>()
        val scopes = mutableListOf<ListRowsScope>()
        val errors = mutableListOf<Throwable>()
        val dao = seedDao()

        val flow = itemListRowsFlow(
            navigationFilter = filter,
            debouncedQuery = query,
            showAutoTags = showAutoTags,
            onScopeStart = { scopes += it },
            rowsFor = { scope ->
                itemListRowsFor(
                    dao = dao,
                    source = resolveListSource(scope.key.filter, scope.key.query),
                    filter = scope.key.filter,
                    query = scope.key.query,
                    includeAutomatic = scope.includeAutomatic,
                    syncRunning = flowOf(false),
                    searchItems = { flowOf(emptyList()) }
                )
            },
            onError = { errors += it }
        )
        backgroundScope.launch(dispatcher) { flow.collect { seen += it } }
        runCurrent()
        assertEquals(emptyList<String>(), seen.last().second.rows.map { it.key })

        showAutoTags.value = true
        runCurrent()
        assertEquals(listOf("D"), seen.last().second.rows.map { it.key })

        showAutoTags.value = false
        runCurrent()
        assertEquals(emptyList<String>(), seen.last().second.rows.map { it.key })

        assertEquals(
            listOf(emptyList<String>(), listOf("D"), emptyList<String>()),
            seen.map { (_, snapshot) -> snapshot.rows.map { it.key } }
        )
        assertEquals(3, seen.size)
        val expectedKey = ListQueryKey(NavigationFilter.Tag("AI2"), "")
        assertTrue("the hidden tag filter never falls back to AllItems", seen.all { it.first == expectedKey })
        assertEquals(listOf(expectedKey, expectedKey, expectedKey), scopes.map { it.key })
        assertTrue("no errors", errors.isEmpty())
    }

    @Test
    fun selectAllAndBatchKeysEqualTheVisibleTagRows() = runTest {
        val filter = NavigationFilter.Tag("AI")
        val dao = seedDao()
        val offRows = itemListRowsFor(
            dao = dao,
            source = ListSource.TAG,
            filter = filter,
            query = "",
            includeAutomatic = false,
            syncRunning = flowOf(false),
            searchItems = { flowOf(emptyList()) }
        ).first().rows
        val onRows = itemListRowsFor(
            dao = dao,
            source = ListSource.TAG,
            filter = filter,
            query = "",
            includeAutomatic = true,
            syncRunning = flowOf(false),
            searchItems = { flowOf(emptyList()) }
        ).first().rows
        assertEquals("OFF visible tag rows", listOf("A"), offRows.map { it.key })
        assertEquals("ON visible tag rows", listOf("A", "B"), onRows.map { it.key })

        val offSelection = ListSelectionController()
        offSelection.enterSelection()
        offSelection.toggleAllVisible(offRows.map { it.key })
        assertTrue("OFF enters selection mode", offSelection.selectionMode.value)
        assertEquals("OFF selects only the visible manual tag row", setOf("A"), offSelection.selectedItemKeys.value)
        assertEquals(
            "OFF batch keys keep the visible row order",
            listOf("A"),
            offSelection.selectedItemKeys.value.toList()
        )
        assertFalse(
            "the automatic-only item is not a batch key when the switch is off",
            "B" in offSelection.selectedItemKeys.value
        )

        val onSelection = ListSelectionController()
        onSelection.enterSelection()
        onSelection.toggleAllVisible(onRows.map { it.key })
        assertTrue("ON enters selection mode", onSelection.selectionMode.value)
        assertEquals("ON selects the visible manual and automatic tag rows", setOf("A", "B"), onSelection.selectedItemKeys.value)
        assertEquals(
            "ON batch keys equal the visible tag rows",
            onRows.map { it.key },
            onSelection.selectedItemKeys.value.toList()
        )
    }

    @Test
    fun switchingShowAutoTagsClearsSelectionAndDismissesBatchConfirmation() {
        val selection = ListSelectionController()
        selection.enterSelection()
        selection.toggleAllVisible(listOf("A", "B"))
        val writes = mutableListOf<Boolean>()
        var dismissed = 0
        val onScope: () -> Unit = {
            selection.clear()
            dismissed++
        }

        applyShowAutoTagsPreference(
            previous = true,
            requested = true,
            writePreference = { writes += it },
            onScopeChanged = onScope
        )
        assertTrue("same-value call writes no preference", writes.isEmpty())
        assertEquals("same-value call does not dismiss the batch confirmation", 0, dismissed)
        assertTrue("same-value call keeps selection mode", selection.selectionMode.value)
        assertEquals(setOf("A", "B"), selection.selectedItemKeys.value)

        applyShowAutoTagsPreference(
            previous = true,
            requested = false,
            writePreference = { writes += it },
            onScopeChanged = onScope
        )
        assertEquals(listOf(false), writes)
        assertEquals(1, dismissed)
        assertFalse("a real change leaves selection mode", selection.selectionMode.value)
        assertTrue("a real change clears the batch keys", selection.selectedItemKeys.value.isEmpty())

        selection.enterSelection("A")
        assertTrue("selection mode restarts for the next switch", selection.selectionMode.value)
        assertEquals(setOf("A"), selection.selectedItemKeys.value)

        applyShowAutoTagsPreference(
            previous = false,
            requested = true,
            writePreference = { writes += it },
            onScopeChanged = onScope
        )
        assertEquals(listOf(false, true), writes)
        assertEquals(2, dismissed)
        assertFalse("the second real change leaves selection mode", selection.selectionMode.value)
        assertTrue("the second real change clears the batch keys", selection.selectedItemKeys.value.isEmpty())
    }

    @Test
    fun externalPreferenceFlipOnTagViewNotifiesScopeChangeAndRequerysManualOnly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filter = MutableStateFlow<NavigationFilter>(NavigationFilter.Tag("AI"))
        val query = MutableStateFlow("")
        val showAutoTags = MutableStateFlow(true)
        val selection = ListSelectionController()
        selection.enterSelection()
        selection.toggleAllVisible(listOf("A", "B"))
        var clears = 0
        val scopes = mutableListOf<ListRowsScope>()
        val errors = mutableListOf<Throwable>()
        val seen = mutableListOf<Pair<ListQueryKey, RowsSnapshot>>()

        val flow = itemListRowsFlow(
            navigationFilter = filter,
            debouncedQuery = query,
            showAutoTags = showAutoTags,
            onScopeStart = { scopes += it },
            rowsFor = { scope ->
                itemListRowsFor(
                    dao = seedDao(),
                    source = resolveListSource(scope.key.filter, scope.key.query),
                    filter = scope.key.filter,
                    query = scope.key.query,
                    includeAutomatic = scope.includeAutomatic,
                    syncRunning = flowOf(false),
                    searchItems = { flowOf(emptyList()) }
                )
            },
            onError = { errors += it },
            onAutoTagScopeChanged = {
                selection.clear()
                clears++
            }
        )
        backgroundScope.launch(dispatcher) { flow.collect { seen += it } }
        runCurrent()

        assertEquals(listOf("A", "B"), seen.last().second.rows.map { it.key })
        assertTrue("initial ON selection mode", selection.selectionMode.value)
        assertEquals(setOf("A", "B"), selection.selectedItemKeys.value)
        assertEquals("the first scope never fires the callback", 0, clears)

        showAutoTags.value = false
        runCurrent()

        assertEquals("the external flip fires the scope callback exactly once", 1, clears)
        assertFalse("the external flip leaves selection mode", selection.selectionMode.value)
        assertTrue("the external flip clears the selected keys", selection.selectedItemKeys.value.isEmpty())
        assertEquals(listOf("A"), seen.last().second.rows.map { it.key })
        assertEquals(listOf(true, false), scopes.map { it.includeAutomatic })
        assertTrue("no errors", errors.isEmpty())
    }

    @Test
    fun autoTagPreferenceFlipOutsideTagViewDoesNotRestartRowsOrClearSelection() = runTest {
        val views = listOf(
            NavigationFilter.AllItems,
            NavigationFilter.Collection("C1", "Reading")
        )
        for (view in views) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val filter = MutableStateFlow<NavigationFilter>(view)
            val query = MutableStateFlow("")
            val showAutoTags = MutableStateFlow(false)
            var clears = 0
            var rowsCalls = 0
            var scopeStarts = 0
            val scopes = mutableListOf<ListRowsScope>()
            val errors = mutableListOf<Throwable>()
            val seen = mutableListOf<Pair<ListQueryKey, RowsSnapshot>>()

            val flow = itemListRowsFlow(
                navigationFilter = filter,
                debouncedQuery = query,
                showAutoTags = showAutoTags,
                onScopeStart = { scope ->
                    scopeStarts++
                    scopes += scope
                },
                rowsFor = {
                    rowsCalls++
                    flowOf(RowsSnapshot(emptyList(), Preordered.NONE))
                },
                onError = { errors += it },
                onAutoTagScopeChanged = { clears++ }
            )
            backgroundScope.launch(dispatcher) { flow.collect { seen += it } }
            runCurrent()
            assertEquals("$view starts one rows load", 1, rowsCalls)
            assertEquals("$view starts one scope", 1, scopeStarts)

            showAutoTags.value = true
            runCurrent()
            assertEquals("$view flip does not fire the scope callback", 0, clears)
            assertEquals("$view flip does not reload rows", 1, rowsCalls)
            assertEquals("$view flip does not restart the scope", 1, scopeStarts)

            showAutoTags.value = false
            runCurrent()
            assertEquals("$view flip back does not fire the scope callback", 0, clears)
            assertEquals("$view flip back does not reload rows", 1, rowsCalls)
            assertEquals("$view flip back does not restart the scope", 1, scopeStarts)

            assertEquals(
                "$view keeps the effective includeAutomatic false",
                listOf(false),
                scopes.map { it.includeAutomatic }
            )
            assertEquals("$view publishes only the initial snapshot", 1, seen.size)
            assertTrue("$view no errors", errors.isEmpty())
        }
    }
}
