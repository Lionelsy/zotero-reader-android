package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ListOrderingTest {

    private fun row(
        key: String,
        dateAdded: String = "2024-01-01",
        year: String = "",
        date: String = "2024",
        title: String = key
    ) = ItemListRow(
        key = key,
        itemType = "journalArticle",
        title = title,
        date = date,
        year = year,
        dateAdded = dateAdded
    )

    private fun List<ItemListRow>.keys(): List<String> = map { it.key }

    @Test
    fun sortItems_dateAddedDesc_isDescendingAndStable() {
        val a = row("A", dateAdded = "2024-01-02")
        val b = row("B", dateAdded = "2024-01-03")
        val c = row("C", dateAdded = "2024-01-02")

        assertEquals(
            listOf("B", "A", "C"),
            sortItems(listOf(a, b, c), ItemSortOrder.DATE_ADDED_DESC).keys()
        )
    }

    @Test
    fun sortItems_yearDesc_prefersYearColumnThenDateThenUnknownLast() {
        val y2023 = row("Y2023", year = "2023", date = "", dateAdded = "2020-01-01")
        val d2021 = row("D2021", year = "", date = "2021-06-01 2021", dateAdded = "2020-01-02")
        val unknown = row("UNK", year = "", date = "", dateAdded = "2020-01-03")

        assertEquals(
            listOf("Y2023", "D2021", "UNK"),
            sortItems(listOf(unknown, d2021, y2023), ItemSortOrder.YEAR_DESC).keys()
        )

        // Same year: dateAdded descending is the tie-breaker.
        val newer = row("NEWER", year = "2023", dateAdded = "2023-02-01")
        val older = row("OLDER", year = "2023", dateAdded = "2023-01-01")
        assertEquals(
            listOf("NEWER", "OLDER"),
            sortItems(listOf(older, newer), ItemSortOrder.YEAR_DESC).keys()
        )
    }

    @Test
    fun sortItems_titleAsc_isCaseInsensitive() {
        val banana = row("banana", title = "banana")
        val apple = row("Apple", title = "Apple")
        val cherry = row("cherry", title = "cherry")

        assertEquals(
            listOf("Apple", "banana", "cherry"),
            sortItems(listOf(banana, apple, cherry), ItemSortOrder.TITLE_ASC).keys()
        )
    }

    @Test
    fun extractSortableYear_fastPathMatchesRegexForFourCharInputs() {
        val reference = Regex("""\b(19|20)\d{2}\b""")
        fun referenceYear(year: String, date: String): Int {
            reference.find(year)?.value?.toIntOrNull()?.let { return it }
            return reference.find(date)?.value?.toIntOrNull() ?: 0
        }

        for (year in 1800..2199) {
            val text = year.toString()
            assertEquals("year=$text", referenceYear(text, ""), extractSortableYear(text, ""))
        }
        for (text in listOf("abcd", "19x0", " 202", "20230", "-202", "２０２３")) {
            assertEquals("year=$text", referenceYear(text, ""), extractSortableYear(text, ""))
        }

        // Year column wins, date string is only the fallback.
        assertEquals(2023, extractSortableYear("2023", "1999-01-01"))
        assertEquals(2021, extractSortableYear("", "2021-06-01 2021"))
        assertEquals(2019, extractSortableYear("", "June 2019"))
        assertEquals(0, extractSortableYear("", "no digits here"))
    }

    @Test
    fun applyOrder_passesThroughSqlOrderedRowsOnlyForDefaultSort() {
        val rows = listOf(
            row("A", dateAdded = "2024-01-02", year = "2020"),
            row("B", dateAdded = "2024-01-03", year = "2021")
        )
        val dateOrdered = RowsSnapshot(rows, Preordered.DATE_ADDED_DESC)

        assertSame(rows, applyOrder(dateOrdered, ItemSortOrder.DATE_ADDED_DESC))

        val byYear = applyOrder(dateOrdered, ItemSortOrder.YEAR_DESC)
        assertNotSame(rows, byYear)
        assertEquals(listOf("B", "A"), byYear.keys())

        val byTitle = applyOrder(dateOrdered, ItemSortOrder.TITLE_ASC)
        assertNotSame(rows, byTitle)
        assertEquals(listOf("A", "B"), byTitle.keys())

        val unordered = RowsSnapshot(rows, Preordered.NONE)
        val resorted = applyOrder(unordered, ItemSortOrder.DATE_ADDED_DESC)
        assertNotSame(rows, resorted)
        assertEquals(listOf("B", "A"), resorted.keys())
    }

    @Test
    fun applyOrder_recencyIsNeverResorted() {
        val rows = listOf(
            row("LATEST", dateAdded = "2020-01-01"),
            row("OLDEST", dateAdded = "2024-01-01")
        )
        val recencyOrdered = RowsSnapshot(rows, Preordered.RECENCY)

        for (order in ItemSortOrder.entries) {
            assertSame("order=$order", rows, applyOrder(recencyOrdered, order))
        }
    }

    @Test
    fun resolveListSource_routesEveryFilterAndSearch() {
        assertEquals(ListSource.ALL, resolveListSource(NavigationFilter.AllItems, ""))
        assertEquals(ListSource.UNREAD, resolveListSource(NavigationFilter.Unread, ""))
        assertEquals(ListSource.RECENTLY_READ, resolveListSource(NavigationFilter.RecentlyRead, ""))
        assertEquals(ListSource.CACHED_OFFLINE, resolveListSource(NavigationFilter.CachedOffline, ""))
        assertEquals(
            ListSource.COLLECTION,
            resolveListSource(NavigationFilter.Collection("K", "n"), "")
        )
        assertEquals(ListSource.TAG, resolveListSource(NavigationFilter.Tag("t"), ""))

        // A non-empty term still resolves to the search source for every non-notes filter. The
        // row loading is where the view narrows it: `isSearchScopedToView` and
        // `intersectSearchWithView` below decide between the whole-library hits and their
        // intersection with the view's own rows.
        assertEquals(ListSource.SEARCH, resolveListSource(NavigationFilter.Unread, "diff"))
        assertEquals(
            ListSource.SEARCH,
            resolveListSource(NavigationFilter.Collection("K", "n"), "diff")
        )

        // The notes view always wins, search term or not.
        assertEquals(ListSource.NOTES, resolveListSource(NavigationFilter.AllNotes, ""))
        assertEquals(ListSource.NOTES, resolveListSource(NavigationFilter.AllNotes, "x"))
    }

    @Test
    fun isSearchScopedToView_isFalseOnlyWhereTheWholeListIsAlreadySearched() {
        // All Items searches the whole library, and the notes view already searches every note.
        assertFalse(isSearchScopedToView(NavigationFilter.AllItems))
        assertFalse(isSearchScopedToView(NavigationFilter.AllNotes))

        assertTrue(isSearchScopedToView(NavigationFilter.Unread))
        assertTrue(isSearchScopedToView(NavigationFilter.RecentlyRead))
        assertTrue(isSearchScopedToView(NavigationFilter.CachedOffline))
        assertTrue(isSearchScopedToView(NavigationFilter.Collection("K", "n")))
        assertTrue(isSearchScopedToView(NavigationFilter.Tag("t")))
    }

    @Test
    fun intersectSearchWithView_keepsSearchOrderAndDropsRowsOutsideTheView() {
        val searchRows = listOf(row("B"), row("A"), row("D"))
        val viewRows = listOf(row("A"), row("C"), row("B"))

        // The view list only decides membership; the result stays in search order.
        assertEquals(
            listOf("B", "A"),
            intersectSearchWithView(searchRows, viewRows).keys()
        )
    }

    @Test
    fun intersectSearchWithView_keepsOneRowPerKey() {
        val searchRows = listOf(row("A"), row("B"), row("A"))
        val viewRows = listOf(row("A"), row("B"), row("B"))

        assertEquals(
            listOf("A", "B"),
            intersectSearchWithView(searchRows, viewRows).keys()
        )
    }

    @Test
    fun intersectSearchWithView_isEmptyWhenTheSearchOrTheViewIsEmpty() {
        val rows = listOf(row("A"))

        assertTrue(intersectSearchWithView(emptyList(), rows).isEmpty())
        assertTrue(intersectSearchWithView(rows, emptyList()).isEmpty())
        assertTrue(intersectSearchWithView(emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun offersSortChoice_onlyWhereAPickedOrderCanChangeTheList() {
        // "Recently Read" is shown in lastReadAt DESC whatever the pick; a sort menu would just
        // make it a new key and scroll it to the top.
        assertFalse(offersSortChoice(NavigationFilter.RecentlyRead, ""))
        // A search term replaces that list with search results, which are sorted in memory.
        assertTrue(offersSortChoice(NavigationFilter.RecentlyRead, "attention"))
        // The notes list keeps its own order, search term or not.
        assertFalse(offersSortChoice(NavigationFilter.AllNotes, ""))
        assertFalse(offersSortChoice(NavigationFilter.AllNotes, "attention"))

        assertTrue(offersSortChoice(NavigationFilter.AllItems, ""))
        assertTrue(offersSortChoice(NavigationFilter.Unread, ""))
        assertTrue(offersSortChoice(NavigationFilter.CachedOffline, ""))
        assertTrue(offersSortChoice(NavigationFilter.Collection("K", "n"), ""))
        assertTrue(offersSortChoice(NavigationFilter.Tag("t"), ""))
    }

    @Test
    fun displayedItemsOrder_underFilterAndSort() = runTest {
        val rows = listOf(
            row("OLD", dateAdded = "2020-01-01", year = "2019", date = ""),
            row("NEW", dateAdded = "2024-01-01", year = "2024", date = ""),
            row("MID", dateAdded = "2022-01-01", year = "", date = "2018")
        )

        // Exactly the operator chain MainViewModel.displayedItems uses.
        suspend fun ordered(source: ListSource, order: ItemSortOrder): List<ItemListRow> =
            combine(
                flowOf(RowsSnapshot(rows, source.preordered)),
                flowOf(order)
            ) { snapshot, sortOrder -> applyOrder(snapshot, sortOrder) }.first()

        assertEquals(
            listOf("OLD", "NEW", "MID"),
            ordered(ListSource.ALL, ItemSortOrder.DATE_ADDED_DESC).keys()
        )
        assertEquals(
            listOf("NEW", "OLD", "MID"),
            ordered(ListSource.CACHED_OFFLINE, ItemSortOrder.YEAR_DESC).keys()
        )
        assertEquals(
            listOf("OLD", "NEW", "MID"),
            ordered(ListSource.RECENTLY_READ, ItemSortOrder.TITLE_ASC).keys()
        )
        assertEquals(
            listOf("MID", "NEW", "OLD"),
            ordered(ListSource.SEARCH, ItemSortOrder.TITLE_ASC).keys()
        )
    }
}
