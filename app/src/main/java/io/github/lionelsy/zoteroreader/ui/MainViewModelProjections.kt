package io.github.lionelsy.zoteroreader.ui

import androidx.sqlite.db.SimpleSQLiteQuery
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.ItemListMetaRow
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemSearchListRow
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.MultiTermSearchSql
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.db.TagWithCount
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.list.ListLoadGate
import io.github.lionelsy.zoteroreader.ui.list.ListRowsScope
import io.github.lionelsy.zoteroreader.ui.list.ListSource
import io.github.lionelsy.zoteroreader.ui.list.RowsSnapshot
import io.github.lionelsy.zoteroreader.ui.list.itemListRowsFlow
import io.github.lionelsy.zoteroreader.ui.list.itemListRowsFor
import io.github.lionelsy.zoteroreader.ui.list.resolveListSource
import io.github.lionelsy.zoteroreader.ui.pdf.pdfNoteSummariesFlow
import io.github.lionelsy.zoteroreader.util.perfTraceFirstEmission
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn

/*
 * Builders under which the ViewModel's derived flows are assembled. The policies stay in place
 * (`WhileSubscribed(5_000)` for everything except the eagerly shared list load gate, the
 * `flowOn(Default)` + `catch` order, the retry handshake) while the wiring itself is plain Kotlin
 * over flows and lambdas, so the projection seeds and lifecycles are unit-testable on the JVM.
 */

/**
 * Boolean sync gate used to `sample` the list projections only while a sync is running, so a
 * long sync does not rebuild the 10k-row tag map / 1.2k-row note-count map on every batch.
 */
internal fun projectionSyncRunning(syncProgress: Flow<SyncProgress>): Flow<Boolean> = syncProgress
    .map { it.isRunning }
    .distinctUntilChanged()

/**
 * Emits nothing until the deferred runtime publishes the DAO, then switches to each query.
 * Legacy/tests already start with the slot filled, so their flows behave as before.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <D : Any, T> projectionDaoFlow(
    libraryDaoSlot: Flow<D?>,
    block: (D) -> Flow<T>
): Flow<T> = libraryDaoSlot.filterNotNull().flatMapLatest(block)

/**
 * DAO flow for read-only list/metadata projections whose output is a pure function of the
 * current DB snapshot: [daoProjectionFlow] puts the sync-burst coalescing inside the DAO
 * branch, right on the Room flow, so a burst backpressures the query instead of buffering
 * behind `flatMapLatest`'s internal channel.
 */
internal fun <D : Any, T> projectionCoalescedDaoFlow(
    libraryDaoSlot: Flow<D?>,
    syncRunning: Flow<Boolean>,
    block: (D) -> Flow<T>
): Flow<T> = libraryDaoSlot.daoProjectionFlow<D, T>(syncRunning, block)

internal fun projectionSyncStateUpdates(
    libraryDaoSlot: Flow<LibraryDao?>,
    onError: (String, Throwable) -> Unit
): Flow<SyncStateEntity?> = projectionDaoFlow(libraryDaoSlot) { it.observeSyncState() }
    .catch { e ->
        onError("flow_sync_state", e)
        emit(null)
    }

internal fun projectionSyncState(
    scope: CoroutineScope,
    syncStateUpdates: Flow<SyncStateEntity?>
): StateFlow<SyncStateEntity?> = syncStateUpdates
    .stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

/**
 * False until the first `sync_state` emission (including "no row" as null). Without this a
 * just-saved API Key with no successful sync yet was indistinguishable from a cold start:
 * `syncState == null` rendered "正在读取文库…" forever and suppressed the first-run guide.
 */
internal fun projectionSyncStateLoaded(
    scope: CoroutineScope,
    syncStateUpdates: Flow<SyncStateEntity?>
): StateFlow<Boolean> = syncStateUpdates
    .map { true }
    .stateIn(scope, SharingStarted.WhileSubscribed(5_000), false)

/**
 * True while the persisted sync error is the error of a "re-fetch everything" that did not
 * complete. A routine sync does not finish that pull: it runs incrementally and leaves the
 * reminder in place. The ways out are a retry that completes the pull and the user dropping
 * it ([abandonFullRefetch]), so the list pane's error strip offers that action only while
 * this is true.
 *
 * The error is a Room row and the kind of run that left it is a preference; the repository
 * writes the row first and the preference right after. Reading the preference on either
 * change keeps the two halves together: a run reports that it stopped running only after both
 * are written, and dropping the pull rewrites the row.
 */
internal fun projectionFullRefetchPending(
    scope: CoroutineScope,
    syncStateUpdates: Flow<SyncStateEntity?>,
    syncRunning: Flow<Boolean>,
    persistedFailureIsFullRefetch: () -> Boolean
): StateFlow<Boolean> = fullRefetchPendingFlow(
    syncStateUpdates = syncStateUpdates,
    syncRunning = syncRunning,
    persistedFailureIsFullRefetch = persistedFailureIsFullRefetch
).stateIn(scope, SharingStarted.WhileSubscribed(5_000), false)

// One SQL snapshot instead of five independent COUNT flows: one items/attachments/notes
// invalidation now runs a single query, and the five badges can never disagree mid-frame.
// The projection is coalesced during sync bursts like the list projections, so a batch that
// rewrites items does not republish the same five counters into Compose for every write.
internal fun projectionSidebarCounts(
    scope: CoroutineScope,
    libraryDaoSlot: Flow<LibraryDao?>,
    syncRunning: Flow<Boolean>,
    onError: (String, Throwable) -> Unit
): StateFlow<SidebarCounts> = projectSidebarCounts(
    source = projectionCoalescedDaoFlow(libraryDaoSlot, syncRunning) { it.observeSidebarCounts(limit = 50) },
    onError = onError
).stateIn(scope, SharingStarted.WhileSubscribed(5_000), SidebarCounts())

internal fun projectionCollectionTreeNodes(
    scope: CoroutineScope,
    libraryDaoSlot: Flow<LibraryDao?>,
    syncRunning: Flow<Boolean>,
    collapsed: Flow<Set<String>>,
    pinned: Flow<Set<String>>,
    onExpanded: (Set<String>) -> Unit,
    onError: (String, Throwable) -> Unit
): StateFlow<List<CollectionTreeNode>> = projectCollectionTree(
    collectionsSource = projectionCoalescedDaoFlow(libraryDaoSlot, syncRunning) { it.observeCollectionsWithCount() },
    membershipsSource = projectionCoalescedDaoFlow(libraryDaoSlot, syncRunning) { it.observeActiveCollectionItemMemberships() },
    collapsed = collapsed,
    pinned = pinned,
    onExpanded = onExpanded,
    onError = onError
).stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

internal fun projectionVisibleTags(
    scope: CoroutineScope,
    libraryDaoSlot: Flow<LibraryDao?>,
    syncRunning: Flow<Boolean>,
    showAutoTags: Flow<Boolean>,
    filterQuery: Flow<String>,
    onError: (String, Throwable) -> Unit
): StateFlow<List<TagWithCount>> = projectVisibleTags(
    showAutoTags = showAutoTags,
    tagSource = { includeAuto ->
        projectionCoalescedDaoFlow(libraryDaoSlot, syncRunning) { it.observeTags(includeAutomatic = includeAuto) }
    },
    filterQuery = filterQuery,
    onError = onError
).stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

// One per-item metadata query feeds both list badges. Previously the note-count map and the
// manual-tag map each ran their own full-table scan, so a sync batch invalidated both and the
// two projections could briefly disagree within a frame.
internal fun projectionItemListMeta(
    scope: CoroutineScope,
    libraryDaoSlot: Flow<LibraryDao?>,
    syncRunning: Flow<Boolean>,
    onError: (String, Throwable) -> Unit
): StateFlow<List<ItemListMetaRow>> = projectItemListMeta(
    source = projectionCoalescedDaoFlow(libraryDaoSlot, syncRunning) { it.observeListItemMeta() },
    onError = onError
).stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

internal fun projectNoteCountsByItem(
    scope: CoroutineScope,
    itemListMeta: Flow<List<ItemListMetaRow>>,
    onError: (String, Throwable) -> Unit
): StateFlow<Map<String, Int>> = itemListMeta
    .map { rows ->
        val counts = HashMap<String, Int>(rows.size)
        for (row in rows) {
            if (row.itemKey.isNotBlank()) {
                counts[row.itemKey] = row.noteCount
            }
        }
        counts as Map<String, Int>
    }
    .flowOn(Dispatchers.Default)
    .catch { e ->
        onError("flow_note_counts", e)
        emit(emptyMap())
    }
    .stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyMap())

internal fun projectManualTagsByItem(
    scope: CoroutineScope,
    itemListMeta: Flow<List<ItemListMetaRow>>,
    onError: (String, Throwable) -> Unit
): StateFlow<Map<String, List<String>>> = itemListMeta
    .map { rows ->
        val grouped = HashMap<String, MutableList<String>>()
        for (row in rows) {
            if (row.itemKey.isBlank()) continue
            // `CHAR(10)`-separated by the SQL projection; real Zotero tag names never
            // contain a newline, so no escaping is needed.
            row.manualTagsText.split('\n')
                .filter { it.isNotBlank() }
                .forEach { tag ->
                    grouped.getOrPut(row.itemKey) { mutableListOf() }.add(tag)
                }
        }
        grouped.mapValues { (_, list) ->
            list.distinct().sortedBy { it.lowercase() }
        }
    }
    .flowOn(Dispatchers.Default)
    .catch { e ->
        onError("flow_manual_tags", e)
        emit(emptyMap())
    }
    .stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyMap())

/**
 * Search term actually applied to the list (used for the breadcrumb/empty-state wording).
 * Carries the full trimmed query; over-limit queries are classified by the list pane's
 * UiCopy.searchLimitNotice from this same value and show the explicit limit state instead of rows.
 */
internal fun projectionAppliedSearchQuery(
    scope: CoroutineScope,
    debouncedSearchQuery: Flow<String>
): StateFlow<String> = debouncedSearchQuery
    .stateIn(scope, SharingStarted.WhileSubscribed(5_000), "")

/** The query [byItemKey] was computed for, so a late emission cannot label another search. */
internal data class SearchAuthorHits(val query: String, val byItemKey: Map<String, String>)

/**
 * For the rows currently found by search: the author a hit matched that `creatorsSummary`
 * cannot show ([CreatorNames.matchedHiddenAuthor]), keyed by item key. Empty outside a
 * search and while the results still belong to the previous term.
 */
internal fun projectSearchMatchedAuthors(
    scope: CoroutineScope,
    searchAuthorHits: Flow<SearchAuthorHits?>,
    appliedSearchQuery: Flow<String>
): StateFlow<Map<String, String>> =
    combine(searchAuthorHits, appliedSearchQuery) { hits, query ->
        hits?.takeIf { it.query == query && it.byItemKey.isNotEmpty() }?.byItemKey
            ?: emptyMap()
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyMap())

// On-demand CursorWindow-safe projection: never selects full htmlContent for the notes list.
// Keyed like the item list (see [DisplayedList]): the notes list is scrolled to the top when
// its key changes, which for this list means another search term, or coming back to the notes
// view from another one. The key carries no sort order: this list keeps its own order.
internal fun projectDisplayedNoteList(
    scope: CoroutineScope,
    navigationFilter: Flow<NavigationFilter>,
    debouncedQuery: Flow<String>,
    noteSummaries: (String) -> Flow<List<NoteSummaryRow>>,
    resetTracker: ListLoadResetTracker<ListQueryKey>,
    onReset: () -> Unit,
    onLoaded: () -> Unit,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): StateFlow<DisplayedList<NoteSummaryRow>?> = projectDisplayedNotes(
    navigationFilter = navigationFilter,
    debouncedQuery = debouncedQuery,
    noteSummaries = noteSummaries,
    resetTracker = resetTracker,
    onReset = onReset,
    onError = onError,
    dispatcher = dispatcher
)
    .onEach { onLoaded() }
    .stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

// Summary-only projection for the PDF split pane: opening a 75-note paper must not read a
// single htmlContent/plainText body. `observeNoteSummariesForItem` selects key/title/dates
// and only a bounded SUBSTR preview; bodies are fetched one at a time in the split pane.
internal fun projectActivePdfNoteSummaries(
    pdfSession: Flow<PdfDocumentSession?>,
    observeSummaries: (String) -> Flow<List<NoteSummaryRow>>,
    onError: (String, Throwable) -> Unit
): Flow<List<NoteSummaryRow>> = pdfNoteSummariesFlow(
    pdfSession = pdfSession,
    observeSummaries = observeSummaries,
    onError = { e -> onError("flow_pdf_note_summaries", e) }
)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun projectActivePdfAnnotations(
    pdfSession: Flow<PdfDocumentSession?>,
    observeAnnotations: (String) -> Flow<List<AnnotationEntity>>,
    onError: (String, Throwable) -> Unit
): Flow<List<AnnotationEntity>> = pdfSession
    .map { it?.itemKey }
    .distinctUntilChanged()
    .flatMapLatest { itemKey ->
        if (itemKey == null) {
            flowOf(emptyList())
        } else {
            observeAnnotations(itemKey).catch { e ->
                onError("flow_pdf_annotations", e)
                emit(emptyList())
            }
        }
    }

/**
 * The manual pair of the item the reader currently has open. Keyed by the session rather than
 * the selection so a reader opened from the list (where nothing is selected in the detail
 * pane) still reads the same stored row as the detail entry.
 */
internal fun projectActivePdfBilingualPair(
    pdfSession: Flow<PdfDocumentSession?>,
    observe: (String) -> Flow<BilingualPairEntity?>,
    onError: (String, Throwable) -> Unit
): Flow<BilingualPairEntity?> = bilingualPairForItemKeys(
    itemKeys = pdfSession.map { it?.itemKey },
    observe = observe,
    onError = { _, e -> onError("flow_pdf_bilingual_pair", e) }
)

/**
 * The stored manual original <-> translation choice of the selected item. The detail pane uses
 * it for the attachment-menu state and the PDF picker labels; the pure pair rules treat a
 * half-filled row as "not effective" and fall back to automatic detection.
 */
internal fun projectSelectedBilingualPair(
    scope: CoroutineScope,
    selectedItemKey: Flow<String?>,
    observe: (String) -> Flow<BilingualPairEntity?>,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): StateFlow<BilingualPairEntity?> = bilingualPairForItemKeys(
    itemKeys = selectedItemKey,
    observe = observe,
    onError = { _, e -> onError("flow_selected_bilingual_pair", e) }
)
    .flowOn(dispatcher)
    .stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

internal fun projectOpenPdfState(
    scope: CoroutineScope,
    pdfSession: Flow<PdfDocumentSession?>,
    activePdfNoteSummaries: Flow<List<NoteSummaryRow>>,
    activePdfAnnotations: Flow<List<AnnotationEntity>>,
    pdfSwitchProgress: Flow<PdfSwitchProgress?>,
    activePdfBilingualPair: Flow<BilingualPairEntity?>,
    onError: (String, Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): StateFlow<OpenPdfReaderState?> = combine(
    pdfSession,
    activePdfNoteSummaries,
    activePdfAnnotations,
    pdfSwitchProgress,
    activePdfBilingualPair
) { session, noteSummaries, annotations, switchProgress, bilingualPair ->
    openPdfReaderStateFor(
        session = session,
        noteSummaries = noteSummaries,
        annotations = annotations,
        switchProgress = switchProgress,
        bilingualPair = bilingualPair
    )
}
    .flowOn(dispatcher)
    .catch { e ->
        onError("flow_open_pdf_state", e)
        emit(null)
    }
    .stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

/**
 * The aggregate behind the right-hand pane: loading, ready, gone (deleted or in the trash
 * since the selection was made) or failed. Shared only while the pane is on screen, like the
 * projection it replaces; every value names the key it answers for ([DetailLookup]).
 */
internal class DetailLookupBinding<CORE, NOTES>(
    private val scope: CoroutineScope,
    private val selectedItemKey: StateFlow<String?>,
    core: (String) -> Flow<CORE?>,
    notes: (String) -> Flow<NOTES>,
    emptyNotes: () -> NOTES,
    onError: (String, Throwable) -> Unit,
    emitDetailsUnavailable: () -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val controller = SelectedDetailLookupController<CORE, NOTES>(
        selectedItemKey = selectedItemKey,
        core = core,
        notes = notes,
        emptyNotes = emptyNotes,
        onCoreFailure = { e ->
            onError("flow_item_details", e)
            emitDetailsUnavailable()
        },
        onNotesFailure = { e ->
            onError("flow_item_note_summaries", e)
        },
        onLookupFailure = { e ->
            onError("flow_selected_item_details", e)
        }
    )

    val lookupFlow: StateFlow<DetailLookup<CORE, NOTES>> =
        controller.lookupFlow()
            .flowOn(dispatcher)
            .retryWhen { failure, _ ->
                // Nothing that belongs to one lookup gets this far (`detailLookups` answers that
                // for its own key): this is a fault outside them. Say the lookup failed, then
                // start the flow again once the selection changes or the user retries, instead of
                // ending it with a "重试" that could never work.
                onError("flow_selected_item_details_outside", failure)
                val failedKey = selectedItemKey.value
                val failedAttempt = controller.retryCount.value
                emit(DetailLookup.Failed(failedKey))
                controller.awaitNextAttempt(failedKey, failedAttempt)
                true
            }
            .stateIn(
                scope,
                SharingStarted.WhileSubscribed(5_000),
                DetailLookup.Loading(selectedItemKey.value)
            )

    /** Runs the lookup for the selected item again; the detail pane offers this after a failure. */
    fun retry() {
        controller.retry()
    }
}

internal fun <CORE, NOTES> projectSelectedDetailLookup(
    scope: CoroutineScope,
    selectedItemKey: StateFlow<String?>,
    core: (String) -> Flow<CORE?>,
    notes: (String) -> Flow<NOTES>,
    emptyNotes: () -> NOTES,
    onError: (String, Throwable) -> Unit,
    emitDetailsUnavailable: () -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): DetailLookupBinding<CORE, NOTES> = DetailLookupBinding(
    scope = scope,
    selectedItemKey = selectedItemKey,
    core = core,
    notes = notes,
    emptyNotes = emptyNotes,
    onError = onError,
    emitDetailsUnavailable = emitDetailsUnavailable,
    dispatcher = dispatcher
)

/**
 * The list-pane load state shared by the item list and the notes list: the two loaded gates, the
 * per-key reset trackers, the search author labels published by the list search and the keyed
 * rows flows. The state stays private to this class (exposed read-only), so moving the projection
 * wiring out of the ViewModel cannot leak a second writer.
 */
internal class ListProjectionState(
    private val scope: CoroutineScope,
    private val libraryDaoSlot: Flow<LibraryDao?>,
    private val syncRunning: Flow<Boolean>,
    private val navigationFilter: Flow<NavigationFilter>,
    private val debouncedQuery: Flow<String>,
    showAutoTags: Flow<Boolean>,
    sortOrder: Flow<ItemSortOrder>,
    onAutoTagScopeChanged: () -> Unit,
    onListLoadFailed: () -> Unit,
    private val onError: (String, Throwable) -> Unit,
    private val searchItems: (LibraryDao, String) -> Flow<List<ItemListRow>>,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val _itemsLoaded = MutableStateFlow(false)
    private val _notesLoaded = MutableStateFlow(false)

    internal val itemsLoaded: MutableStateFlow<Boolean> get() = _itemsLoaded
    internal val notesLoaded: MutableStateFlow<Boolean> get() = _notesLoaded

    /**
     * The list key each pane last started loading for. A subscriber that reconnects to the same
     * list (a rotation, a fold, coming back from settings) is not a new query, so it must not put
     * the pane back behind the skeleton; a real filter/search change is and does.
     */
    private val lastItemsQueryKey = ListLoadResetTracker<ListRowsScope>()
    private val lastNotesQueryKey = ListLoadResetTracker<ListQueryKey>()

    private val _searchAuthorHits = MutableStateFlow<SearchAuthorHits?>(null)

    /** The query [byItemKey] was computed for, so a late emission cannot label another search. */
    internal val searchAuthorHits: StateFlow<SearchAuthorHits?> = _searchAuthorHits.asStateFlow()

    internal fun publishAuthorHits(query: String, byItemKey: Map<String, String>) {
        _searchAuthorHits.value = SearchAuthorHits(query, byItemKey)
    }

    /**
     * Every emission pairs the rows with the [ListQueryKey] they were loaded for, so the two can
     * never reach the UI apart (see [DisplayedList]). [ListRowsScope] is the load-gate key so
     * flipping "show automatic tags" on a tag view shows the skeleton once; the saved key and
     * scroll anchor stay on the same list. [ListRowsScope.includeAutomatic] is the effective
     * value, so the switch only restarts rows in tag views. Any effective flip fires
     * `onAutoTagScopeChanged`, which drops the list selection and pending batch confirmation —
     * also when the preference is changed outside [setShowAutoTags] (e.g. a config backup
     * restore); [setShowAutoTags] keeps its synchronous clear, idempotent with this callback.
     */
    private val keyedFilteredItems: Flow<Pair<ListQueryKey, RowsSnapshot>> = itemListRowsFlow(
        navigationFilter = navigationFilter,
        debouncedQuery = debouncedQuery,
        showAutoTags = showAutoTags,
        onScopeStart = { rowsScope ->
            lastItemsQueryKey.begin(rowsScope) { _itemsLoaded.value = false }
        },
        rowsFor = { rowsScope ->
            listRowsFor(
                source = resolveListSource(rowsScope.key.filter, rowsScope.key.query),
                filter = rowsScope.key.filter,
                query = rowsScope.key.query,
                includeAutomatic = rowsScope.includeAutomatic
            )
        },
        onError = { e ->
            onError("flow_filtered_items", e)
            onListLoadFailed()
        },
        onAutoTagScopeChanged = onAutoTagScopeChanged
    )

    internal fun listRowsFor(
        source: ListSource,
        filter: NavigationFilter,
        query: String,
        includeAutomatic: Boolean
    ): Flow<RowsSnapshot> = projectionDaoFlow(libraryDaoSlot) { dao ->
        itemListRowsFor(
            dao = dao,
            source = source,
            filter = filter,
            query = query,
            includeAutomatic = includeAutomatic,
            syncRunning = syncRunning,
            searchItems = { searchTerm -> searchItems(dao, searchTerm) }
        )
    }

    /**
     * Null until a list has arrived, and again when something outside the list query failed: an
     * empty list is shown, but no key, so the scroll anchor is never asked about a list that was
     * not loaded.
     *
     * Shared while subscribed, as the list was before its rows travelled with a key. The first
     * value a subscriber gets is null and not another list's key, so the anchor only ever sees
     * lists that were really loaded; and the Room query does not run again while no pane shows
     * the list (a phone in the reader, the settings screen), which it would if the flow were
     * shared for the whole life of the ViewModel.
     */
    val displayedList: StateFlow<DisplayedList<ItemListRow>?> = displayedItemsFlow(
        keyedItems = keyedFilteredItems,
        sortOrder = sortOrder,
        scope = scope,
        onError = { e -> onError("flow_displayed_items", e) },
        // After catch, so a failed query still marks the list as "loaded" and the skeleton stops.
        onLoaded = { _itemsLoaded.value = true },
        dispatcher = dispatcher
    )

    /**
     * Notes-list search must look at the whole note body, but the list itself may only receive the
     * bounded preview projection. The old implementation filtered [NoteSummaryRow.previewText] in
     * Kotlin, which is `SUBSTR(plainText, 1, 500)`, so a keyword after character 500 was silently
     * unreachable. A non-empty query now runs [LibraryDao.searchNoteSummariesByTerms], one
     * combined SQL statement built by [MultiTermSearchSql.noteSearchSql] that matches
     * `notes.plainText` (plus note title / parent item title) in SQLite across every word and
     * still selects only the 500-character preview. A query over
     * [LibraryQueryHelpers.classifySearchQuery]'s limits (more than 200 trimmed chars or more than
     * [LibraryQueryHelpers.MAX_FTS_TOKENS] words) shows no rows and runs no SQL; the list pane
     * shows the shared limit notice.
     */
    private fun noteSummariesForQuery(query: String): Flow<List<NoteSummaryRow>> =
        projectionDaoFlow(libraryDaoSlot) { dao ->
            // Coalesce each DAO source before noteSummariesForQueryFlow collects it, so the
            // sample delay backpressures the multi-term Room query instead of the collector
            // draining it eagerly.
            val sources = coalescedNoteSources(
                allNotes = { dao.observeAllNoteSummaries() },
                searchNotes = { terms ->
                    val bound = MultiTermSearchSql.noteSearchSql(terms)
                    dao.searchNoteSummariesByTerms(
                        SimpleSQLiteQuery(bound.sql, bound.args.toTypedArray<Any?>())
                    ).perfTraceFirstEmission("vm.search.notes")
                },
                syncRunning = syncRunning
            )
            noteSummariesForQueryFlow(
                query = query,
                allNotes = sources.allNotes,
                searchNotes = sources.searchNotes,
                onError = { tag, e -> onError(tag, e) }
            )
        }

    // On-demand CursorWindow-safe projection: never selects full htmlContent for the notes list.
    // Keyed like the item list (see [DisplayedList]): the notes list is scrolled to the top when
    // its key changes, which for this list means another search term, or coming back to the notes
    // view from another one. The key carries no sort order: this list keeps its own order.
    val displayedNoteList: StateFlow<DisplayedList<NoteSummaryRow>?> = projectDisplayedNoteList(
        scope = scope,
        navigationFilter = navigationFilter,
        debouncedQuery = debouncedQuery,
        noteSummaries = { query -> noteSummariesForQuery(query) },
        resetTracker = lastNotesQueryKey,
        onReset = { _notesLoaded.value = false },
        onLoaded = { _notesLoaded.value = true },
        onError = { tag, e -> onError(tag, e) },
        dispatcher = dispatcher
    )

    /**
     * Cold-start gate for the list area: false until the projection backing the *current* view has
     * emitted once, so the first frame shows a skeleton instead of the "no items yet" empty state.
     * Eagerly shared because it is a single boolean that sinks with the navigation filter.
     */
    val listContentLoaded: StateFlow<Boolean> = combine(
        navigationFilter.map { it is NavigationFilter.AllNotes }.distinctUntilChanged(),
        _itemsLoaded,
        _notesLoaded
    ) { notesView, itemsLoaded, notesLoaded ->
        ListLoadGate.isLoaded(notesView, itemsLoaded, notesLoaded)
    }
        .stateIn(scope, SharingStarted.Eagerly, false)
}

/**
 * FTS stays one MATCH query on the full query (its tokenizer already requires every word),
 * unless the query needs more tokens than one MATCH may carry: then the single multi-word
 * LIKE statement is the whole search. The shared classification
 * ([LibraryQueryHelpers.classifySearchQuery]) is checked once, before either side runs;
 * over-limit queries run neither FTS nor LIKE.
 */
internal fun searchItemsCombined(
    query: String,
    searchFts: (String) -> Flow<List<ItemSearchListRow>>,
    searchLike: (List<String>) -> Flow<List<ItemSearchListRow>>,
    onError: (String, Throwable) -> Unit,
    onAuthorHits: (String, Map<String, String>) -> Unit
): Flow<List<ItemListRow>> =
    searchItemsCombinedFlow(
        query = query,
        searchFts = searchFts,
        searchLike = searchLike,
        onError = onError,
        onAuthorHits = onAuthorHits
    )
