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
import java.text.CollationKey
import java.text.Collator
import java.util.Locale
import java.util.Random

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
    fun sortItems_titleAsc_sortsAnAccentedLetterWithItsBaseLetter() {
        val rows = listOf(
            row("ZEBRA", title = "Zebra"),
            row("ACUTE", title = "éclair"),
            row("EDAM", title = "edam"),
            row("ECLAIR", title = "Eclair")
        )

        // "é" sorts as an "e" with an accent: right after the plain spelling, before "edam", and
        // no longer behind every unaccented letter as its code point would put it.
        assertEquals(
            listOf("ECLAIR", "ACUTE", "EDAM", "ZEBRA"),
            sortItems(rows, ItemSortOrder.TITLE_ASC).keys()
        )
    }

    @Test
    fun sortItems_titleAsc_isStableForEqualTitles() {
        val rows = listOf(
            row("INTRO_2", title = "Introduction"),
            row("BANANA", title = "banana"),
            row("APPLE_3", title = "APPLE"),
            row("INTRO_1", title = "Introduction"),
            row("APPLE_1", title = "apple"),
            row("APPLE_2", title = "Apple")
        )

        // Case variants and identical titles share one key, so they keep their incoming order.
        val sorted = sortItems(rows, ItemSortOrder.TITLE_ASC)
        assertEquals(
            listOf("APPLE_3", "APPLE_1", "APPLE_2", "BANANA", "INTRO_2", "INTRO_1"),
            sorted.keys()
        )
        assertEquals(
            listOf("APPLE_2", "APPLE_1", "APPLE_3", "BANANA", "INTRO_1", "INTRO_2"),
            sortItems(rows.reversed(), ItemSortOrder.TITLE_ASC).keys()
        )

        // The list is sorted again on every emission: the same rows give the same order, and an
        // already sorted list is left as it is.
        repeat(20) {
            assertEquals(sorted.keys(), sortItems(rows, ItemSortOrder.TITLE_ASC).keys())
        }
        assertEquals(sorted.keys(), sortItems(sorted, ItemSortOrder.TITLE_ASC).keys())
    }

    @Test
    fun sortItems_titleAsc_keepsTheFormerOrderForTitlesOfAsciiLettersAndDigits() {
        // The former TITLE_ASC sorted the lowercased titles by code point. Titles made of ASCII
        // letters and digits keep that order; it only changes with accents, punctuation and
        // non-Latin scripts.
        val random = Random(20261211L)
        val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
        val former = compareBy<ItemListRow> { it.title.lowercase() }

        fun title(): String = buildString {
            repeat(1 + random.nextInt(10)) {
                val letter = alphabet[random.nextInt(alphabet.length)]
                append(if (random.nextBoolean()) letter.uppercaseChar() else letter)
            }
        }

        repeat(50) { round ->
            val rows = (0 until 300).map { row("K$it", title = title()) }
            assertEquals(
                "round $round",
                rows.sortedWith(former).keys(),
                sortItems(rows, ItemSortOrder.TITLE_ASC).keys()
            )
        }
    }

    @Test
    fun sortItems_titleAsc_computesOneCollationKeyPerRow() {
        val delegate = Collator.getInstance(Locale.SIMPLIFIED_CHINESE).apply {
            strength = Collator.SECONDARY
        }
        val counting = CountingCollator(delegate)
        val rows = (0 until 1_000).map { row("K$it", title = "Paper ${it % 89} ${'a' + it % 26}") }

        // Through `sortItems`, the entry point the list uses: wiring the title sort to a comparator
        // that compares titles would give the same order and go unnoticed by the order tests.
        val sorted = sortItems(rows, ItemSortOrder.TITLE_ASC, counting)

        assertEquals(sortItems(rows, ItemSortOrder.TITLE_ASC).keys(), sorted.keys())
        // Sorting 1,000 rows takes thousands of comparisons. A key computed inside the comparator
        // would show up as thousands of keys; one per row is 1,000.
        assertEquals(rows.size, counting.keysRequested)
        assertEquals(0, counting.directCompares)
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

/**
 * A real [Collator] that counts how often it is asked for a key or for a direct comparison.
 */
private class CountingCollator(private val delegate: Collator) : Collator() {
    var keysRequested = 0
        private set
    var directCompares = 0
        private set

    override fun compare(source: String?, target: String?): Int {
        directCompares++
        return delegate.compare(source, target)
    }

    override fun getCollationKey(source: String?): CollationKey {
        keysRequested++
        return delegate.getCollationKey(source)
    }

    override fun equals(other: Any?): Boolean = delegate == other

    override fun hashCode(): Int = delegate.hashCode()
}
