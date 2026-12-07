package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.ui.NavigationFilter

/**
 * ORDER BY already guaranteed by the source SQL query. The cursor row stream keeps the SQL
 * ordering, so Kotlin re-sorting is only needed when the requested sort differs from it.
 */
internal enum class Preordered {
    /** `ORDER BY dateAdded DESC` (All / Unread / Collection / Tag item list queries). */
    DATE_ADDED_DESC,

    /** `ORDER BY lastReadAt DESC` (Recently Read view: recency is never re-sorted). */
    RECENCY,

    /** No usable ordering (cached offline, FTS ∪ LIKE search results). */
    NONE
}

/**
 * Which Room query backs the current filter/search combination, and therefore which ordering the
 * rows arrive in. [preordered] is the contract with `LibraryDao`'s `ORDER BY` clauses; it must be
 * kept in sync with them (see `LibraryDao.observeAllItemListRows` etc.).
 */
internal enum class ListSource(val preordered: Preordered) {
    ALL(Preordered.DATE_ADDED_DESC),
    UNREAD(Preordered.DATE_ADDED_DESC),
    RECENTLY_READ(Preordered.RECENCY),
    CACHED_OFFLINE(Preordered.NONE),
    COLLECTION(Preordered.DATE_ADDED_DESC),
    TAG(Preordered.DATE_ADDED_DESC),
    SEARCH(Preordered.NONE),
    NOTES(Preordered.NONE)
}

/**
 * A batch of list rows plus the ordering its query guarantees. `displayedItems` only re-sorts
 * when the user-selected [ItemSortOrder] disagrees with [preordered].
 */
internal data class RowsSnapshot(
    val rows: List<ItemListRow> = emptyList(),
    val preordered: Preordered = Preordered.NONE
)

/**
 * Single routing point for the list pane: notes view wins over search, search wins over the plain
 * filter, then the remaining filters map 1:1 to a [ListSource].
 */
internal fun resolveListSource(filter: NavigationFilter, query: String): ListSource {
    if (filter is NavigationFilter.AllNotes) return ListSource.NOTES
    if (query.isNotEmpty()) return ListSource.SEARCH
    return when (filter) {
        NavigationFilter.AllItems -> ListSource.ALL
        NavigationFilter.Unread -> ListSource.UNREAD
        NavigationFilter.RecentlyRead -> ListSource.RECENTLY_READ
        NavigationFilter.CachedOffline -> ListSource.CACHED_OFFLINE
        is NavigationFilter.Collection -> ListSource.COLLECTION
        is NavigationFilter.Tag -> ListSource.TAG
        NavigationFilter.AllNotes -> ListSource.NOTES
    }
}

/**
 * Whether the list offers its sort choice for [filter] and the applied [query].
 *
 * "Recently Read" arrives in `lastReadAt DESC` and [applyOrder] passes that ordering through, so
 * picking another order would only make the list a different key and scroll it to its top. A
 * search term replaces that preordered list with search results, which are sorted in memory, so
 * the choice is offered again. The notes list keeps its own order in every case.
 */
internal fun offersSortChoice(filter: NavigationFilter, query: String): Boolean =
    when (resolveListSource(filter, query)) {
        ListSource.RECENTLY_READ, ListSource.NOTES -> false
        else -> true
    }

/**
 * Applies the user-selected sort order on top of the query's guaranteed ordering.
 *
 * - [Preordered.RECENCY] is always passed through unchanged ("Recently Read" keeps lastReadAt DESC).
 * - [Preordered.DATE_ADDED_DESC] is passed through for the default sort, avoiding a redundant
 *   O(n log n) pass over 1,500+ rows on the most common path.
 * - Everything else falls back to the stable in-memory [sortItems].
 */
internal fun applyOrder(snapshot: RowsSnapshot, sortOrder: ItemSortOrder): List<ItemListRow> {
    val rows = snapshot.rows
    return when {
        snapshot.preordered == Preordered.RECENCY -> rows
        snapshot.preordered == Preordered.DATE_ADDED_DESC &&
            sortOrder == ItemSortOrder.DATE_ADDED_DESC -> rows
        else -> sortItems(rows, sortOrder)
    }
}

/**
 * Stable in-memory ordering. Kept byte-for-byte equivalent to the previous private helper in
 * `MainViewModel` (TITLE_ASC = lowercase title ascending, YEAR_DESC = year descending with
 * dateAdded descending as tie-breaker, unknown years last).
 */
internal fun sortItems(items: List<ItemListRow>, sortOrder: ItemSortOrder): List<ItemListRow> {
    return when (sortOrder) {
        ItemSortOrder.DATE_ADDED_DESC -> items.sortedByDescending { it.dateAdded }
        ItemSortOrder.YEAR_DESC -> items.sortedWith(
            compareByDescending<ItemListRow> { extractSortableYear(it.year, it.date) }
                .thenByDescending { it.dateAdded }
        )
        ItemSortOrder.TITLE_ASC -> items.sortedBy { it.title.lowercase() }
    }
}

/**
 * Extracts a publication year from the `year` column, falling back to the `date` string.
 *
 * The 4-character fast path is exactly equivalent to [YEAR_REGEX] for that input length
 * (`\b(19|20)\d{2}\b` on 4 characters only matches a full 19xx/20xx string), and avoids running a
 * regex for the overwhelmingly common `year = "2023"` case on every comparison in a sort.
 */
internal fun extractSortableYear(year: String, date: String): Int {
    // `toIntOrNull` accepts Unicode digits (e.g. full-width "２０２３"), which the ASCII-only
    // YEAR_REGEX below would never match, so the fast path must gate on ASCII digits explicitly.
    if (year.length == 4 && year.all { it in '0'..'9' }) {
        val plain = year.toInt()
        if (plain in 1900..2099) return plain
    }
    val fromYear = YEAR_REGEX.find(year)?.value?.toIntOrNull()
    if (fromYear != null) return fromYear
    return YEAR_REGEX.find(date)?.value?.toIntOrNull() ?: 0
}

private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")

/**
 * Cold-start gate: the list area shows a static skeleton until the projection that backs the
 * current view has emitted at least once, so the first frame never flashes "no items yet".
 */
internal object ListLoadGate {
    fun isLoaded(notesView: Boolean, itemsLoaded: Boolean, notesLoaded: Boolean): Boolean =
        if (notesView) notesLoaded else itemsLoaded
}
