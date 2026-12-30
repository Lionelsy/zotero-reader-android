package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.CreatorNames
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemSearchListRow
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.SearchQueryClassification
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.ui.list.Preordered
import io.github.lionelsy.zoteroreader.ui.list.RowsSnapshot
import io.github.lionelsy.zoteroreader.ui.list.intersectSearchWithView
import io.github.lionelsy.zoteroreader.ui.list.isSearchScopedToView
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

/**
 * Notes-list search seam: full-text matching against `notes.plainText` in SQLite (never the
 * 500-char list preview), one combined SQL pass over every whitespace-separated word (AND across
 * words, OR across the note body / note title / parent item title), so every word must match the
 * same note while the words may match different fields. A query past
 * [LibraryQueryHelpers.MAX_FTS_TOKENS] shows no rows instead of running a scan. An empty query
 * returns the whole notes projection.
 */
internal fun noteSummariesForQueryFlow(
    query: String,
    allNotes: () -> Flow<List<NoteSummaryRow>>,
    searchNotes: (List<String>) -> Flow<List<NoteSummaryRow>>,
    onError: (String, Throwable) -> Unit
): Flow<List<NoteSummaryRow>> =
    when (val classification = LibraryQueryHelpers.classifySearchQuery(query)) {
        SearchQueryClassification.Empty -> allNotes().catch { e ->
            onError("flow_all_notes", e)
            emit(emptyList())
        }
        is SearchQueryClassification.OverLimitChars,
        is SearchQueryClassification.OverLimitTerms -> flowOf(emptyList())
        is SearchQueryClassification.Valid ->
            if (classification.tokens.isEmpty()) {
                flowOf(emptyList())
            } else {
                searchNotes(classification.tokens).catch { e ->
                    onError("flow_note_search", e)
                    emit(emptyList())
                }
            }
    }

/**
 * The multi-word `LIKE` half of the item search: all words travel to one combined query (built
 * by `MultiTermSearchSql.itemLikeSearchSql`), so SQLite returns only the final intersection rows
 * instead of one full-library row list per word. One word stays exactly one query. A failed
 * lookup degrades to an empty list and one `search_like` error report.
 */
internal fun likeRowsForTermsFlow(
    terms: List<String>,
    searchLike: (List<String>) -> Flow<List<ItemSearchListRow>>,
    onError: (String, Throwable) -> Unit
): Flow<List<ItemSearchListRow>> {
    if (terms.isEmpty()) return flowOf(emptyList())
    return searchLike(terms).catch { e ->
        onError("search_like", e)
        emit(emptyList())
    }
}

internal data class SearchRowsSnapshot(
    val rows: List<ItemListRow>,
    val matchedAuthors: Map<String, String>
)

/**
 * FTS stays one MATCH query on the full query (its tokenizer already requires every word), unless
 * the query needs more tokens than one MATCH may carry: then the single multi-word LIKE statement
 * is the whole search, so no word is silently dropped. The word cap is checked once, before either
 * side runs. Both projections carry `creatorsJson` so a hit on a second or third author can be
 * labelled even though `creatorsSummary` hides that name.
 */
internal fun searchItemsCombinedFlow(
    query: String,
    searchFts: (String) -> Flow<List<ItemSearchListRow>>,
    searchLike: (List<String>) -> Flow<List<ItemSearchListRow>>,
    onError: (String, Throwable) -> Unit,
    onAuthorHits: (String, Map<String, String>) -> Unit
): Flow<List<ItemListRow>> {
    val classification = LibraryQueryHelpers.classifySearchQuery(query)
    if (classification !is SearchQueryClassification.Valid) return flowOf(emptyList())
    val safeQuery = classification.normalizedQuery
    val ftsQuery = LibraryQueryHelpers.buildFtsMatchQuery(safeQuery)
    val ftsExceedsTokenCap = LibraryQueryHelpers.ftsMatchQueryTruncatesTokens(safeQuery)
    val likeFlow: Flow<List<ItemSearchListRow>> = likeRowsForTermsFlow(classification.tokens, searchLike, onError)
    val snapshotFlow: Flow<SearchRowsSnapshot> = if (ftsQuery.isBlank() || ftsExceedsTokenCap) {
        likeFlow.map { likeResults -> searchRowsSnapshot(likeResults, emptyList(), safeQuery) }
    } else {
        val ftsFlow = searchFts(ftsQuery).catch { e -> onError("search_fts", e); emit(emptyList()) }
        combine(ftsFlow, likeFlow) { ftsResults, likeResults ->
            searchRowsSnapshot(likeResults, ftsResults, safeQuery)
        }
    }
    return snapshotFlow
        .catch { e ->
            onError("search_combined", e)
            emit(SearchRowsSnapshot(emptyList(), emptyMap()))
        }
        .onEach { snapshot ->
            onAuthorHits(safeQuery, snapshot.matchedAuthors)
        }
        .map { it.rows }
}

/** FTS hits first, then LIKE-only hits; hidden-author labels are computed over both sets. */
internal fun searchRowsSnapshot(
    likeResults: List<ItemSearchListRow>,
    ftsResults: List<ItemSearchListRow>,
    query: String
): SearchRowsSnapshot {
    val merged = LinkedHashMap<String, ItemListRow>(ftsResults.size + likeResults.size)
    ftsResults.forEach { merged[it.item.key] = it.item }
    likeResults.forEach { merged.putIfAbsent(it.item.key, it.item) }

    val creatorsJson = HashMap<String, String>(ftsResults.size + likeResults.size)
    ftsResults.forEach { creatorsJson.putIfAbsent(it.item.key, it.creatorsJson) }
    likeResults.forEach { creatorsJson.putIfAbsent(it.item.key, it.creatorsJson) }
    val matchedAuthors = LinkedHashMap<String, String>()
    for ((key, json) in creatorsJson) {
        CreatorNames.matchedHiddenAuthor(json, query)?.let { matchedAuthors[key] = it }
    }
    return SearchRowsSnapshot(merged.values.toList(), matchedAuthors)
}

/**
 * The search term a scoped view is loaded with: none. The hits come from the whole-library search
 * in [scopedSearchRowsFlow]; the view list only supplies which keys are in the view, so feeding
 * the term into it would narrow the view to the very hits being intersected (or run a second,
 * conflicting search).
 */
internal const val SCOPED_VIEW_ROWS_QUERY = ""

/**
 * Routes a search to the whole library or narrows it to the view's own rows: a scoped search
 * still runs the whole-library search, loads the view with no term ([SCOPED_VIEW_ROWS_QUERY]),
 * then intersects the hits with the view's rows without inheriting a SQL ordering.
 */
internal fun scopedSearchRowsFlow(
    filter: NavigationFilter,
    query: String,
    searchItems: (String) -> Flow<List<ItemListRow>>,
    viewRows: (NavigationFilter, String) -> Flow<RowsSnapshot>
): Flow<RowsSnapshot> {
    val searchQuery = when (val classification = LibraryQueryHelpers.classifySearchQuery(query)) {
        is SearchQueryClassification.OverLimitChars,
        is SearchQueryClassification.OverLimitTerms ->
            return flowOf(RowsSnapshot(emptyList(), Preordered.NONE))
        SearchQueryClassification.Empty -> ""
        is SearchQueryClassification.Valid -> classification.normalizedQuery
    }
    return if (!isSearchScopedToView(filter)) {
        searchItems(searchQuery).map { rows -> RowsSnapshot(rows, Preordered.NONE) }
    } else {
        combine(
            searchItems(searchQuery),
            viewRows(filter, SCOPED_VIEW_ROWS_QUERY)
        ) { hits, view ->
            RowsSnapshot(intersectSearchWithView(hits, view.rows), Preordered.NONE)
        }
    }
}

/**
 * Applies a list selection in the order the UI depends on: the search term first, then the view,
 * then the selected item. Writing the term first prevents a new view from loading with the
 * previous search still applied.
 */
internal fun applyListSelectionState(
    selection: ListSelection,
    updateSearchQuery: (String) -> Unit,
    updateFilter: (NavigationFilter) -> Unit,
    updateSelectedItemKey: (String?) -> Unit
) {
    updateSearchQuery(selection.searchQuery)
    updateFilter(selection.filter)
    updateSelectedItemKey(selection.selectedItemKey)
}

/**
 * Tracks the list key a pane last started loading for. A key that differs from the remembered
 * one is a new query and runs [onChanged] (hiding stale rows behind the skeleton); reconnecting to
 * the same list (rotation, fold, returning from Settings) is not a change.
 */
internal class ListLoadResetTracker<K>(initialKey: K? = null) {
    private var lastKey: K? = initialKey

    fun begin(key: K, onChanged: () -> Unit) {
        if (key != lastKey) {
            lastKey = key
            onChanged()
        }
    }
}
