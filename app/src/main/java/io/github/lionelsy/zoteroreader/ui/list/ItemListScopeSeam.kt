package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.SearchQueryClassification
import io.github.lionelsy.zoteroreader.ui.ListQueryKey
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import io.github.lionelsy.zoteroreader.ui.scopedSearchRowsFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * One item-list query: the saved [ListQueryKey] plus the effective "show automatic tags" value.
 * [includeAutomatic] is the *effective* value: [NavigationFilter.Tag] views see the
 * "show automatic tags" switch (including a tag view's scoped search, whose filter is still a
 * tag); every other view is always `false`. It is deliberately not part of [ListQueryKey]:
 * flipping the switch on a tag view re-runs the query while the saved 6-part key and the scroll
 * anchor stay on the same list.
 */
internal data class ListRowsScope(
    val key: ListQueryKey,
    val includeAutomatic: Boolean
)

/**
 * Keyed item rows that follow the filter, the debounced query and "show automatic tags". The key
 * travels with the rows exactly as before; the inner query is re-subscribed and the load gate is
 * reset (`onScopeStart`) when the effective scope changes, so the tag list follows the same A2
 * rule.
 *
 * [ListRowsScope.includeAutomatic] is the effective value (`includeAutomatic && filter is
 * NavigationFilter.Tag`), so flipping the switch outside a tag view re-emits the same scope and
 * `distinctUntilChanged` keeps it from restarting the rows or showing the skeleton again.
 * Whenever the effective value actually flips, [onAutoTagScopeChanged] is invoked once before the
 * new scope starts, so the caller can drop the list selection and pending batch confirmation even
 * when the preference was flipped outside the setter (e.g. a config backup restore). The cold
 * `flow { ... }` wrapper keeps `previousIncludeAutomatic` per collector; the first scope never
 * fires the callback.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun itemListRowsFlow(
    navigationFilter: Flow<NavigationFilter>,
    debouncedQuery: Flow<String>,
    showAutoTags: Flow<Boolean>,
    onScopeStart: (ListRowsScope) -> Unit,
    rowsFor: (ListRowsScope) -> Flow<RowsSnapshot>,
    onError: (Throwable) -> Unit,
    onAutoTagScopeChanged: () -> Unit = {}
): Flow<Pair<ListQueryKey, RowsSnapshot>> = flow {
    var previousIncludeAutomatic: Boolean? = null
    combine(navigationFilter, debouncedQuery, showAutoTags) { filter, query, includeAutomatic ->
        ListRowsScope(
            key = ListQueryKey(filter, query),
            includeAutomatic = includeAutomatic && filter is NavigationFilter.Tag
        )
    }
        .distinctUntilChanged()
        .flatMapLatest { scope ->
            val previous = previousIncludeAutomatic
            previousIncludeAutomatic = scope.includeAutomatic
            if (previous != null && previous != scope.includeAutomatic) onAutoTagScopeChanged()
            onScopeStart(scope)
            rowsFor(scope)
                .catch { e -> onError(e); emit(RowsSnapshot(emptyList(), Preordered.NONE)) }
                .map { snapshot -> scope.key to snapshot }
        }
        .collect { emit(it) }
}

/**
 * Routes a list source to its query for one DAO and one "show automatic tags" value. Extracted
 * from the ViewModel so the TAG branch and a tag view's scoped-search viewRows can be tested on
 * the JVM with a fake DAO: both receive the same [includeAutomatic] and re-enter here.
 *
 * Over-limit queries (C-19 double guard) return an empty snapshot before touching [dao], so an
 * over-limit tag view or scoped search runs no DAO query either.
 */
internal fun itemListRowsFor(
    dao: LibraryDao,
    source: ListSource,
    filter: NavigationFilter,
    query: String,
    includeAutomatic: Boolean,
    syncRunning: Flow<Boolean>,
    searchItems: (String) -> Flow<List<ItemListRow>>
): Flow<RowsSnapshot> {
    when (LibraryQueryHelpers.classifySearchQuery(query)) {
        is SearchQueryClassification.OverLimitChars,
        is SearchQueryClassification.OverLimitTerms ->
            return flowOf(RowsSnapshot(emptyList(), Preordered.NONE))
        SearchQueryClassification.Empty,
        is SearchQueryClassification.Valid -> Unit
    }
    return when (source) {
        ListSource.NOTES -> flowOf(RowsSnapshot(emptyList(), Preordered.NONE))
        ListSource.SEARCH -> scopedSearchRowsFlow(
            filter = filter,
            query = query,
            searchItems = searchItems,
            viewRows = { viewFilter, viewQuery ->
                itemListRowsFor(
                    dao = dao,
                    source = resolveListSource(viewFilter, viewQuery),
                    filter = viewFilter,
                    query = viewQuery,
                    includeAutomatic = includeAutomatic,
                    syncRunning = syncRunning,
                    searchItems = searchItems
                )
            }
        )
        ListSource.ALL -> dao.observeAllItemListRows().asSnapshot(source, syncRunning)
        ListSource.UNREAD -> dao.observeUnreadItemListRows().asSnapshot(source, syncRunning)
        ListSource.RECENTLY_READ ->
            dao.observeRecentlyReadItemListRows(limit = 50).asSnapshot(source, syncRunning)
        ListSource.CACHED_OFFLINE -> dao.observeCachedItemListRows().asSnapshot(source, syncRunning)
        ListSource.COLLECTION -> dao.observeItemListRowsByCollectionRecursive(
            (filter as NavigationFilter.Collection).collectionKey
        ).asSnapshot(source, syncRunning)
        ListSource.TAG -> dao.observeItemListRowsByTag(
            tag = (filter as NavigationFilter.Tag).tag,
            includeAutomatic = includeAutomatic
        ).asSnapshot(source, syncRunning)
    }
}

/**
 * Applies the "show automatic tags" switch: a real change writes the preference and then drops
 * the list selection and pending batch confirmation, the same scope change a filter switch makes
 * (A2). A same-value call is a no-op so it cannot clear a selection. External preference writes
 * (config backup restore/rollback) bypass this setter and are covered by the
 * `onAutoTagScopeChanged` callback of [itemListRowsFlow]; the synchronous clear here is
 * idempotent with that callback.
 */
internal fun applyShowAutoTagsPreference(
    previous: Boolean,
    requested: Boolean,
    writePreference: (Boolean) -> Unit,
    onScopeChanged: () -> Unit
) {
    if (previous == requested) return
    writePreference(requested)
    onScopeChanged()
}
