package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import java.text.Collator
import java.util.Locale

/**
 * ORDER BY already guaranteed by the source SQL query. The cursor row stream keeps the SQL
 * ordering, so Kotlin re-sorting is only needed when the requested sort differs from it.
 */
internal enum class Preordered {
    /** `ORDER BY dateAdded DESC` (All / Unread / Collection / Tag item list queries). */
    DATE_ADDED_DESC,

    /** `ORDER BY lastReadAt DESC` (Recently Read view: recency is never re-sorted). */
    RECENCY,

    /** No usable ordering (cached offline, search hits, and search ∩ view rows). */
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

    /**
     * The search term is applied. For a view that scopes the search (see
     * [isSearchScopedToView]) the rows are the whole-library hits intersected with that view's
     * list, so the search ordering is still the one to keep.
     */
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
 *
 * [ListSource.SEARCH] only means that the term is applied. Whether the hits are narrowed to the
 * view is [isSearchScopedToView]'s answer: All Items searches the whole library, while a searched
 * Unread, Recently Read, Cached Offline, collection or tag view intersects the hits with its own
 * list in [intersectSearchWithView].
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
 * Whether a search term is narrowed to [filter]'s own rows.
 *
 * All Items searches the whole library, and the notes view already searches every note; neither
 * is scoped. The other views search only what they list: Unread, Recently Read (its recent 50),
 * Cached Offline, and a collection or tag with its subtree.
 */
internal fun isSearchScopedToView(filter: NavigationFilter): Boolean = when (filter) {
    NavigationFilter.AllItems, NavigationFilter.AllNotes -> false
    NavigationFilter.Unread,
    NavigationFilter.RecentlyRead,
    NavigationFilter.CachedOffline,
    is NavigationFilter.Collection,
    is NavigationFilter.Tag -> true
}

/**
 * Whether the list's search bar offers the "search the whole library" action. Every searched
 * non-root view can widen to All Items, notes included; All Items itself is already the whole
 * library and an empty term has nothing to widen.
 */
internal fun shouldOfferWholeLibraryAction(filter: NavigationFilter, query: String): Boolean =
    query.isNotBlank() && filter != NavigationFilter.AllItems

/**
 * The whole-library search hits that also belong to the view's own list, in search order.
 *
 * The view list only supplies membership: the rows stay the search rows, the first occurrence of
 * a key wins, so a key repeated by either side appears once, and an empty search or an empty view
 * yields nothing.
 */
internal fun intersectSearchWithView(
    searchRows: List<ItemListRow>,
    viewRows: List<ItemListRow>
): List<ItemListRow> {
    if (searchRows.isEmpty() || viewRows.isEmpty()) return emptyList()
    val viewKeys = viewRows.mapTo(HashSet(viewRows.size)) { it.key }
    val seen = HashSet<String>(searchRows.size)
    val rows = ArrayList<ItemListRow>(minOf(searchRows.size, viewRows.size))
    for (row in searchRows) {
        if (row.key in viewKeys && seen.add(row.key)) rows += row
    }
    return rows
}

/**
 * Whether the list offers its sort choice for [filter] and the applied [query].
 *
 * "Recently Read" arrives in `lastReadAt DESC` and [applyOrder] passes that ordering through, so
 * picking another order would only make the list a different key and scroll it to its top. A
 * search term replaces that preordered list with search results (for a view that scopes the
 * search, the hits intersected with the view's list), which are sorted in memory, so the choice
 * is offered again. The notes list keeps its own order in every case.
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
 * Stable in-memory ordering. `DATE_ADDED_DESC` and `YEAR_DESC` are unchanged from the previous
 * private helper in `MainViewModel` (YEAR_DESC = year descending with dateAdded descending as
 * tie-breaker, unknown years last). `TITLE_ASC` follows the Chinese [Collator] instead of the
 * code point order of the lowercased title, see [sortItemsByTitle].
 *
 * [titleCollator] is a parameter so that a test can hand in a collator it observes. Production
 * callers leave it out, and every sort then makes its own.
 */
internal fun sortItems(
    items: List<ItemListRow>,
    sortOrder: ItemSortOrder,
    titleCollator: Collator = newTitleCollator()
): List<ItemListRow> {
    return when (sortOrder) {
        ItemSortOrder.DATE_ADDED_DESC -> items.sortedByDescending { it.dateAdded }
        ItemSortOrder.YEAR_DESC -> items.sortedWith(
            compareByDescending<ItemListRow> { extractSortableYear(it.year, it.date) }
                .thenByDescending { it.dateAdded }
        )
        ItemSortOrder.TITLE_ASC -> sortItemsByTitle(items, titleCollator)
    }
}

/**
 * The [Collator] behind `TITLE_ASC`: the Chinese rules whatever the interface language, so that
 * Chinese titles follow their pinyin reading. Secondary strength ignores case and keeps accents.
 *
 * A `Collator` is not thread-safe and cheap to create, so every sort makes its own rather than
 * sharing one.
 */
private fun newTitleCollator(): Collator =
    Collator.getInstance(Locale.SIMPLIFIED_CHINESE).apply { strength = Collator.SECONDARY }

/**
 * Orders [items] by title under [collator]: one [CollationKey] per row, then a stable sort on the
 * keys, so that no key is computed inside the comparator. Rows with equal keys keep their
 * incoming order.
 *
 * Which of a Chinese and a Latin title comes first is not decided here: it is the [collator]'s
 * script order, and that order is not the same in every collation implementation. It is pinned on
 * the device by `ListOrderingInstrumentedTest`, not on the JVM.
 */
internal fun sortItemsByTitle(items: List<ItemListRow>, collator: Collator): List<ItemListRow> =
    items.map { it to collator.getCollationKey(it.title) }
        .sortedBy { it.second }
        .map { it.first }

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
