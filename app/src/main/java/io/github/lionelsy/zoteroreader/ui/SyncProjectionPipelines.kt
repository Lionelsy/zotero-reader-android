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

/** Sidebar badges projected from one SQL snapshot, coalesced during sync bursts. */
internal fun projectSidebarCounts(
    source: Flow<SidebarCountsRow>,
    syncRunning: Flow<Boolean>,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<SidebarCounts> = source
    .coalesceDuringSync(syncRunning)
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
 * Collection tree from live memberships and direct counts. Both DAO sources are coalesced during
 * sync bursts, and each source failure falls back to empty instead of cancelling the tree.
 */
internal fun projectCollectionTree(
    collectionsSource: Flow<List<CollectionWithCount>>,
    membershipsSource: Flow<List<CollectionItemMembership>>,
    collapsed: Flow<Set<String>>,
    pinned: Flow<Set<String>>,
    syncRunning: Flow<Boolean>,
    onExpanded: (Set<String>) -> Unit,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<List<CollectionTreeNode>> = combine(
    collectionsSource
        .coalesceDuringSync(syncRunning)
        .catch { e ->
            onError("flow_collections", e)
            emit(emptyList())
        },
    membershipsSource
        .coalesceDuringSync(syncRunning)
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
 * coalesced during sync bursts only (the filter box reacts immediately), and a source failure
 * falls back to an empty tag list.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun projectVisibleTags(
    showAutoTags: Flow<Boolean>,
    tagSource: (Boolean) -> Flow<List<TagWithCount>>,
    filterQuery: Flow<String>,
    syncRunning: Flow<Boolean>,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<List<TagWithCount>> = combine(
    showAutoTags.distinctUntilChanged().flatMapLatest { includeAuto ->
        tagSource(includeAuto)
            .coalesceDuringSync(syncRunning)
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

/** Per-item note/tag metadata projected from one query, coalesced during sync bursts. */
internal fun projectItemListMeta(
    source: Flow<List<ItemListMetaRow>>,
    syncRunning: Flow<Boolean>,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<List<ItemListMetaRow>> = source
    .coalesceDuringSync(syncRunning)
    .flowOn(dispatcher)
    .catch { e ->
        onError("flow_list_item_meta", e)
        emit(emptyList())
    }

/**
 * Notes-list projection keyed by the filter/search it was loaded for. A key change resets the
 * loaded gate through [ListLoadResetTracker]; a non-notes view yields an empty list for its key;
 * note summaries are coalesced during sync bursts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun projectDisplayedNotes(
    navigationFilter: Flow<NavigationFilter>,
    debouncedQuery: Flow<String>,
    syncRunning: Flow<Boolean>,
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
                .coalesceDuringSync(syncRunning)
                .map { rows -> displayedNotesFor(key, rows) }
        }
    }
    .flowOn(dispatcher)
    .catch<DisplayedList<NoteSummaryRow>?> { e ->
        onError("flow_displayed_notes", e)
        emit(null)
    }
