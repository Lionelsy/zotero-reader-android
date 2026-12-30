package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.CollectionItemMembership
import io.github.lionelsy.zoteroreader.data.db.CollectionWithCount
import io.github.lionelsy.zoteroreader.data.db.ItemListMetaRow
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.db.SidebarCountsRow
import io.github.lionelsy.zoteroreader.data.db.TagWithCount
import io.github.lionelsy.zoteroreader.ui.list.sampleWhileRunning
import io.github.lionelsy.zoteroreader.ui.sidebar.CollectionExpansion
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * Sync-burst coalescing for read-only list/metadata projections that have no paging contract:
 * drop consecutive identical values (a JOINed `items`/`notes` write often produces the same rows)
 * and, while a sync is running, forward at most one emission per sample window (always the latest).
 *
 * [sampleWhileRunning] resubscribes to the upstream when the sync flag drops, so the first
 * post-sync value is delivered immediately and no terminal value is lost. Search/debounce paths
 * keep their own timing; this is only applied to the projections whose output is a pure function
 * of the current DB snapshot.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
internal fun <T> Flow<T>.coalesceDuringSync(running: Flow<Boolean>): Flow<T> =
    distinctUntilChanged().sampleWhileRunning(running)

/**
 * Production seam for DAO-backed snapshot projections: waits until the deferred runtime fills
 * the DAO slot (`Flow<D?>`; null = "not bound yet"), switches to [block] on a DAO change, and
 * applies [coalesceDuringSync] *inside* the switch lambda right on top of the Room flow.
 * `flatMapLatest` buffers through an internal channel, so coalescing outside it only paces the UI
 * while Room keeps querying; inside the lambda the sample delay suspends collection of the Room
 * flow itself, so its query coroutine parks on the rendezvous send and invalidations collapse.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <D : Any, T> Flow<D?>.daoProjectionFlow(
    syncRunning: Flow<Boolean>,
    block: (D) -> Flow<T>
): Flow<T> = filterNotNull().flatMapLatest { d ->
    block(d).coalesceDuringSync(syncRunning)
}
/** Coalesced DAO sources handed to [noteSummariesForQueryFlow]. */
internal class NoteSummarySources(
    val allNotes: () -> Flow<List<NoteSummaryRow>>,
    val searchNotes: (List<String>) -> Flow<List<NoteSummaryRow>>
)

/**
 * Per-source sync coalescing for the notes-list query: each DAO source is wrapped individually
 * before [noteSummariesForQueryFlow] collects it, so the sample delay backpressures the Room flow
 * itself; coalescing only the projected output would let the collector drain the query eagerly.
 * The multi-word search is one DAO source (one combined SQL statement), so it is wrapped as one.
 */
internal fun coalescedNoteSources(
    allNotes: () -> Flow<List<NoteSummaryRow>>,
    searchNotes: (List<String>) -> Flow<List<NoteSummaryRow>>,
    syncRunning: Flow<Boolean>
): NoteSummarySources = NoteSummarySources(
    allNotes = { allNotes().coalesceDuringSync(syncRunning) },
    searchNotes = { terms -> searchNotes(terms).coalesceDuringSync(syncRunning) }
)

/** Sidebar badges projected from one SQL snapshot; the caller coalesces the DAO source. */
internal fun projectSidebarCounts(
    source: Flow<SidebarCountsRow>,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<SidebarCounts> = source
    .map { row ->
        SidebarCounts(
            allItems = row.allItems,
            unread = row.unreadItems,
            recentlyRead = row.recentlyReadItems,
            cached = row.cachedItems,
            allNotes = row.allNotes
        )
    }
    .flowOn(dispatcher)
    .catch { e ->
        onError("flow_sidebar_counts", e)
        emit(SidebarCounts())
    }

/**
 * Collection tree from live memberships and direct counts. Callers hand in each DAO source
 * already coalesced at the DAO branch; each source failure falls back to empty.
 */
internal fun projectCollectionTree(
    collectionsSource: Flow<List<CollectionWithCount>>,
    membershipsSource: Flow<List<CollectionItemMembership>>,
    collapsed: Flow<Set<String>>,
    pinned: Flow<Set<String>>,
    onExpanded: (Set<String>) -> Unit,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<List<CollectionTreeNode>> = combine(
    collectionsSource
        .catch { e ->
            onError("flow_collections", e)
            emit(emptyList())
        },
    membershipsSource
        .catch { e ->
            onError("flow_collection_memberships", e)
            emit(emptyList())
        },
    collapsed,
    pinned
) { collectionsWithCount, memberships, collapsedKeys, pinnedKeys ->
    val expanded = CollectionExpansion.resolveExpandedKeys(
        entries = collectionsWithCount,
        collapsed = collapsedKeys,
        pinned = pinnedKeys
    )
    onExpanded(expanded)
    MainViewModel.buildVisibleCollectionTree(collectionsWithCount, expanded, memberships)
}
    .flowOn(dispatcher)
    .catch { e ->
        onError("flow_collection_tree", e)
        emit(emptyList())
    }

/**
 * Sidebar tags: manual takes precedence over automatic on duplicate names, the aggregate source is
 * coalesced by the caller at the DAO branch only (the filter box reacts immediately), and a
 * source failure falls back to an empty tag list.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun projectVisibleTags(
    showAutoTags: Flow<Boolean>,
    tagSource: (Boolean) -> Flow<List<TagWithCount>>,
    filterQuery: Flow<String>,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<List<TagWithCount>> = combine(
    showAutoTags.distinctUntilChanged().flatMapLatest { includeAuto ->
        tagSource(includeAuto)
            .catch { e ->
                onError("flow_tags", e)
                emit(emptyList())
            }
    },
    filterQuery
) { tags, filterQueryValue ->
    val deduped = LinkedHashMap<String, TagWithCount>(tags.size)
    for (entry in tags) {
        val existing = deduped[entry.tag]
        if (existing == null) {
            deduped[entry.tag] = entry
        } else {
            deduped[entry.tag] = existing.copy(
                isAutomatic = existing.isAutomatic && entry.isAutomatic,
                itemCount = maxOf(existing.itemCount, entry.itemCount)
            )
        }
    }
    val uniqueTags = deduped.values.toList()
    val trimmed = filterQueryValue.trim()
    if (trimmed.isEmpty()) {
        uniqueTags
    } else {
        uniqueTags.filter { it.tag.contains(trimmed, ignoreCase = true) }
    }
}
    .flowOn(dispatcher)
    .catch { e ->
        onError("flow_visible_tags", e)
        emit(emptyList())
    }

/** Per-item note/tag metadata projected from one query; the caller coalesces the DAO source. */
internal fun projectItemListMeta(
    source: Flow<List<ItemListMetaRow>>,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<List<ItemListMetaRow>> = source
    .flowOn(dispatcher)
    .catch { e ->
        onError("flow_list_item_meta", e)
        emit(emptyList())
    }

/**
 * Notes-list projection keyed by the filter/search it was loaded for. A key change resets the
 * loaded gate through [ListLoadResetTracker]; a non-notes view yields an empty list for its key;
 * the note-summary source is coalesced by the caller at the DAO branch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun projectDisplayedNotes(
    navigationFilter: Flow<NavigationFilter>,
    debouncedQuery: Flow<String>,
    noteSummaries: (String) -> Flow<List<NoteSummaryRow>>,
    resetTracker: ListLoadResetTracker<ListQueryKey>,
    onReset: () -> Unit,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<DisplayedList<NoteSummaryRow>?> = combine(
    navigationFilter,
    debouncedQuery
) { filter, query -> ListQueryKey(filter, query) }
    .distinctUntilChanged()
    .flatMapLatest { key ->
        resetTracker.begin(key, onReset)
        if (key.filter !is NavigationFilter.AllNotes) {
            flowOf(displayedNotesFor(key, emptyList()))
        } else {
            noteSummaries(key.query)
                .map { rows -> displayedNotesFor(key, rows) }
        }
    }
    .flowOn(dispatcher)
    .catch<DisplayedList<NoteSummaryRow>?> { e ->
        onError("flow_displayed_notes", e)
        emit(null)
    }
