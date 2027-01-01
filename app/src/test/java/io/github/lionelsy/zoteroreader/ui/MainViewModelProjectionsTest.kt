package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.ItemListMetaRow
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemSearchListRow
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.db.TagWithCount
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.list.applySearchDebounce
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Frozen initial values, subscription lifecycles and retry/error policies of the projections
 * moved into `MainViewModelProjections.kt`. These builders are the single place the ViewModel's
 * `stateIn` chains live, so the seeds, the `WhileSubscribed(5_000)` gates (with the one
 * `Eagerly` gate for `listContentLoaded`), the `openPdfState` failure fallback and the detail
 * lookup retry handshake are pinned here on the JVM without constructing a ViewModel.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelProjectionsTest {

    private val noError: (String, Throwable) -> Unit = { _, _ -> }

    private fun listState(
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        navigationFilter: Flow<NavigationFilter>,
        libraryDaoSlot: Flow<LibraryDao?> = MutableStateFlow<LibraryDao?>(null)
    ): ListProjectionState = ListProjectionState(
        scope = scope,
        libraryDaoSlot = libraryDaoSlot,
        syncRunning = MutableStateFlow(false),
        navigationFilter = navigationFilter,
        debouncedQuery = MutableStateFlow(""),
        showAutoTags = MutableStateFlow(false),
        sortOrder = MutableStateFlow(ItemSortOrder.DATE_ADDED_DESC),
        onAutoTagScopeChanged = {},
        onListLoadFailed = {},
        onError = noError,
        searchItems = { _, _ -> flowOf(emptyList()) },
        dispatcher = dispatcher
    )

    @Test
    fun projectionSeedsExposeTheFrozenInitialValues() = runTest {
        val scope = backgroundScope
        val dispatcher = StandardTestDispatcher(testScheduler)
        val daoSlot = MutableStateFlow<LibraryDao?>(null)
        val syncRunning = MutableStateFlow(false)
        val syncStateUpdates = projectionSyncStateUpdates(daoSlot, noError)
        val itemListMeta = MutableStateFlow<List<ItemListMetaRow>>(emptyList())
        val selectedItemKey = MutableStateFlow<String?>("ITEM-SEED")

        assertNull(projectionSyncState(scope, syncStateUpdates).value)
        assertFalse(projectionSyncStateLoaded(scope, syncStateUpdates).value)
        assertFalse(
            projectionFullRefetchPending(
                scope = scope,
                syncStateUpdates = syncStateUpdates,
                syncRunning = syncRunning,
                persistedFailureIsFullRefetch = { false }
            ).value
        )
        assertEquals(SidebarCounts(), projectionSidebarCounts(scope, daoSlot, syncRunning, noError).value)
        assertEquals(
            emptyList<CollectionTreeNode>(),
            projectionCollectionTreeNodes(
                scope = scope,
                libraryDaoSlot = daoSlot,
                syncRunning = syncRunning,
                collapsed = MutableStateFlow<Set<String>>(emptySet()),
                pinned = MutableStateFlow<Set<String>>(emptySet()),
                onExpanded = {},
                onError = noError
            ).value
        )
        assertEquals(
            emptyList<TagWithCount>(),
            projectionVisibleTags(
                scope = scope,
                libraryDaoSlot = daoSlot,
                syncRunning = syncRunning,
                showAutoTags = MutableStateFlow(false),
                filterQuery = MutableStateFlow(""),
                onError = noError
            ).value
        )
        assertEquals(emptyList<ItemListMetaRow>(), projectionItemListMeta(scope, daoSlot, syncRunning, noError).value)
        assertEquals(emptyMap<String, Int>(), projectNoteCountsByItem(scope, itemListMeta, noError).value)
        assertEquals(emptyMap<String, List<String>>(), projectManualTagsByItem(scope, itemListMeta, noError).value)
        assertEquals("", projectionAppliedSearchQuery(scope, MutableStateFlow("")).value)
        assertEquals(
            emptyMap<String, String>(),
            projectSearchMatchedAuthors(
                scope = scope,
                searchAuthorHits = MutableStateFlow<SearchAuthorHits?>(null),
                appliedSearchQuery = MutableStateFlow("")
            ).value
        )

        val state = listState(scope, dispatcher, MutableStateFlow<NavigationFilter>(NavigationFilter.AllItems))
        assertNull(state.displayedList.value)
        assertNull(state.displayedNoteList.value)
        assertFalse(state.listContentLoaded.value)
        assertNull(state.searchAuthorHits.value)

        val binding = projectSelectedDetailLookup<String, List<String>>(
            scope = scope,
            selectedItemKey = selectedItemKey,
            core = { flowOf<String?>("core") },
            notes = { flowOf(listOf("note")) },
            emptyNotes = { emptyList() },
            onError = noError,
            emitDetailsUnavailable = {},
            dispatcher = dispatcher
        )
        assertEquals(DetailLookup.Loading("ITEM-SEED"), binding.lookupFlow.value)

        assertNull(
            projectSelectedBilingualPair(
                scope = scope,
                selectedItemKey = selectedItemKey,
                observe = { flowOf<BilingualPairEntity?>(null) },
                onError = noError,
                dispatcher = dispatcher
            ).value
        )
        assertNull(
            projectOpenPdfState(
                scope = scope,
                pdfSession = MutableStateFlow<PdfDocumentSession?>(null),
                activePdfNoteSummaries = MutableStateFlow<List<NoteSummaryRow>>(emptyList()),
                activePdfAnnotations = MutableStateFlow<List<AnnotationEntity>>(emptyList()),
                pdfSwitchProgress = MutableStateFlow<PdfSwitchProgress?>(null),
                activePdfBilingualPair = MutableStateFlow<BilingualPairEntity?>(null),
                onError = noError,
                dispatcher = dispatcher
            ).value
        )
    }

    @Test
    fun whileSubscribedProjectionsStayColdUntilCollectedAndListContentLoadedIsEager() = runTest {
        val scope = backgroundScope
        val dispatcher = StandardTestDispatcher(testScheduler)

        // A WhileSubscribed projection: combine collects its inputs only while subscribed and
        // drops them after the 5 s stop timeout.
        val hits = CountingFlow(MutableStateFlow<SearchAuthorHits?>(null))
        val authors = projectSearchMatchedAuthors(
            scope = scope,
            searchAuthorHits = hits.flow,
            appliedSearchQuery = MutableStateFlow("")
        )
        runCurrent()
        assertEquals(0, hits.active)
        assertEquals(emptyMap<String, String>(), authors.value)

        val collector = scope.launch { authors.collect { } }
        runCurrent()
        assertEquals(1, hits.active)

        collector.cancel()
        runCurrent()
        assertEquals(1, hits.active)
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(0, hits.active)

        // listContentLoaded is the one Eagerly projection: its upstream is active from creation
        // without any subscriber, so the first frame does not wait for a pane to subscribe.
        var filterActive = 0
        val eagerFilter = flow<NavigationFilter> {
            filterActive++
            try {
                emit(NavigationFilter.AllItems)
                awaitCancellation()
            } finally {
                filterActive--
            }
        }
        val state = listState(scope, dispatcher, eagerFilter)
        runCurrent()
        assertEquals(1, filterActive)
        assertFalse(state.listContentLoaded.value)
    }

    @Test
    fun openPdfStateCombinesFiveInputsAndMapsFailuresToNull() = runTest {
        val scope = backgroundScope
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = MutableStateFlow<PdfDocumentSession?>(null)
        val notes = MutableStateFlow<List<NoteSummaryRow>>(emptyList())
        val annotations = MutableStateFlow<List<AnnotationEntity>>(emptyList())
        val progress = MutableStateFlow<PdfSwitchProgress?>(null)
        val pair = MutableStateFlow<BilingualPairEntity?>(null)
        val errors = mutableListOf<String>()

        val state = projectOpenPdfState(
            scope = scope,
            pdfSession = session,
            activePdfNoteSummaries = notes,
            activePdfAnnotations = annotations,
            pdfSwitchProgress = progress,
            activePdfBilingualPair = pair,
            onError = { tag, _ -> errors += tag },
            dispatcher = dispatcher
        )
        assertNull(state.value)
        val collector = scope.launch { state.collect { } }
        runCurrent()

        val pdfSession = PdfDocumentSession(
            itemKey = "ITEM1",
            itemTitle = "Paper",
            activeAttachment = AttachmentEntity(key = "ATT1"),
            filePath = "/tmp/paper.pdf"
        )
        session.value = pdfSession
        runCurrent()
        assertEquals(pdfSession, state.value?.session)

        val note = NoteSummaryRow(key = "NOTE1", title = "Note", previewText = "preview")
        notes.value = listOf(note)
        runCurrent()
        assertEquals(listOf(note), state.value?.noteSummaries)

        val annotation = AnnotationEntity(key = "ANNO1", parentAttachmentKey = "ATT1")
        annotations.value = listOf(annotation)
        runCurrent()
        assertEquals(listOf(annotation), state.value?.annotations)

        val switchProgress = PdfSwitchProgress(
            targetAttachment = AttachmentEntity(key = "ATT2"),
            targetPageIndex = 2
        )
        progress.value = switchProgress
        runCurrent()
        assertEquals(switchProgress, state.value?.switchingProgress)

        val pairValue = BilingualPairEntity(
            itemKey = "ITEM1",
            originalAttachmentKey = "ATT1",
            bilingualAttachmentKey = "ATT2"
        )
        pair.value = pairValue
        runCurrent()
        assertEquals(pairValue, state.value?.bilingualPair)
        assertTrue(errors.isEmpty())
        collector.cancel()

        // A failure in any input is reported under the openPdfState tag and falls back to null
        // instead of ending the shared state.
        val failingErrors = mutableListOf<String>()
        val failing = projectOpenPdfState(
            scope = scope,
            pdfSession = MutableStateFlow(pdfSession),
            activePdfNoteSummaries = flow {
                emit(emptyList<NoteSummaryRow>())
                throw IllegalStateException("notes failed")
            },
            activePdfAnnotations = MutableStateFlow(emptyList()),
            pdfSwitchProgress = MutableStateFlow<PdfSwitchProgress?>(null),
            activePdfBilingualPair = MutableStateFlow<BilingualPairEntity?>(null),
            onError = { tag, _ -> failingErrors += tag },
            dispatcher = dispatcher
        )
        val values = mutableListOf<OpenPdfReaderState?>()
        val failingCollector = scope.launch { failing.collect { values += it } }
        runCurrent()
        assertEquals(listOf("flow_open_pdf_state"), failingErrors)
        assertEquals(null, values.last())
        failingCollector.cancel()
    }

    @Test
    fun selectedDetailLookupRetriesAfterAwaitNextAttempt() = runTest {
        val scope = backgroundScope
        val dispatcher = StandardTestDispatcher(testScheduler)
        val selectedItemKey = MutableStateFlow<String?>("ITEM1")
        var coreAttempts = 0
        var failLookupReporting = true
        val errors = mutableListOf<String>()

        val binding = projectSelectedDetailLookup<String, List<String>>(
            scope = scope,
            selectedItemKey = selectedItemKey,
            core = { key ->
                coreAttempts++
                if (coreAttempts == 1) {
                    flow<String?> { throw IllegalStateException("core boom") }
                } else {
                    flowOf("core-$key")
                }
            },
            notes = { key -> flowOf(listOf("note-$key")) },
            emptyNotes = { emptyList() },
            onError = { tag, _ ->
                errors += tag
                if (failLookupReporting &&
                    (tag == "flow_item_details" || tag == "flow_selected_item_details")
                ) {
                    throw IllegalStateException("handler boom")
                }
            },
            emitDetailsUnavailable = {},
            dispatcher = dispatcher
        )
        val collector = scope.launch { binding.lookupFlow.collect { } }
        runCurrent()

        // The core failure handler throws, then the lookup failure handler throws too, so the
        // fault escapes detailLookups; retryWhen reports it outside the lookup, emits Failed for
        // the key and waits for the next attempt.
        assertEquals(
            listOf("flow_item_details", "flow_selected_item_details", "flow_selected_item_details_outside"),
            errors
        )
        assertEquals(DetailLookup.Failed("ITEM1"), binding.lookupFlow.value)
        assertEquals(1, coreAttempts)

        failLookupReporting = false
        binding.retry()
        runCurrent()

        assertEquals(2, coreAttempts)
        assertEquals(
            DetailLookup.Ready("ITEM1", "core-ITEM1", listOf("note-ITEM1")),
            binding.lookupFlow.value
        )
        collector.cancel()
    }

    @Test
    fun listContentLoadedTracksItemsAndFilterSources() = runTest {
        val scope = backgroundScope
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filter = MutableStateFlow<NavigationFilter>(NavigationFilter.AllItems)
        val state = listState(scope, dispatcher, filter)
        runCurrent()
        assertFalse(state.listContentLoaded.value)

        state.itemsLoaded.value = true
        runCurrent()
        assertTrue(state.listContentLoaded.value)

        filter.value = NavigationFilter.AllNotes
        runCurrent()
        assertFalse(state.listContentLoaded.value)

        state.notesLoaded.value = true
        runCurrent()
        assertTrue(state.listContentLoaded.value)

        state.notesLoaded.value = false
        runCurrent()
        assertFalse(state.listContentLoaded.value)

        filter.value = NavigationFilter.Unread
        runCurrent()
        assertTrue(state.listContentLoaded.value)

        state.itemsLoaded.value = false
        runCurrent()
        assertFalse(state.listContentLoaded.value)
    }

    @Test
    fun appliedSearchQueryDebouncesOnVirtualTime() = runTest {
        val scope = backgroundScope
        val query = MutableStateFlow("")
        val applied = projectionAppliedSearchQuery(scope, query.applySearchDebounce())
        val values = mutableListOf<String>()
        val collector = scope.launch { applied.collect { values += it } }
        runCurrent()
        assertEquals(listOf(""), values)

        query.value = "att"
        advanceTimeBy(249)
        runCurrent()
        assertEquals("", applied.value)

        advanceTimeBy(1)
        runCurrent()
        assertEquals("att", applied.value)

        query.value = "  attention  "
        advanceTimeBy(249)
        runCurrent()
        assertEquals("att", applied.value)

        advanceTimeBy(1)
        runCurrent()
        assertEquals("attention", applied.value)
        assertEquals(listOf("", "att", "attention"), values)

        query.value = ""
        advanceTimeBy(1)
        runCurrent()
        assertEquals("", applied.value)
        collector.cancel()
    }

    @Test
    fun searchItemsCombinedMatchesTheSearchSeamBehavior() = runTest {
        val ftsQueries = mutableListOf<String>()
        val likeTerms = mutableListOf<List<String>>()
        val authorHits = mutableListOf<Pair<String, Map<String, String>>>()
        val errors = mutableListOf<String>()
        val ftsRow = ItemSearchListRow(
            item = ItemListRow(key = "FTS", itemType = "journalArticle", title = "FTS hit")
        )
        val likeRow = ItemSearchListRow(
            item = ItemListRow(key = "LIKE", itemType = "journalArticle", title = "LIKE hit")
        )
        val rows = searchItemsCombined(
            query = "  attention ",
            searchFts = { ftsQuery ->
                ftsQueries += ftsQuery
                flowOf(listOf(ftsRow))
            },
            searchLike = { terms ->
                likeTerms += terms
                flowOf(listOf(likeRow))
            },
            onError = { tag, _ -> errors += tag },
            onAuthorHits = { safeQuery, matched -> authorHits += safeQuery to matched }
        ).first()

        assertEquals(listOf("FTS", "LIKE"), rows.map { it.key })
        assertEquals(listOf("attention*"), ftsQueries)
        assertEquals(listOf(listOf("attention")), likeTerms)
        assertEquals(listOf("attention" to emptyMap<String, String>()), authorHits)
        assertTrue(errors.isEmpty())

        // An empty query and an over-limit query run neither FTS nor LIKE and report no error.
        val skipped = searchItemsCombined(
            query = "   ",
            searchFts = { error("fts must not run for an empty query") },
            searchLike = { error("like must not run for an empty query") },
            onError = { tag, _ -> errors += tag },
            onAuthorHits = { _, _ -> error("author hits must not run for an empty query") }
        ).first()
        assertTrue(skipped.isEmpty())

        val overLimit = searchItemsCombined(
            query = "a".repeat(201),
            searchFts = { error("fts must not run for an over-limit query") },
            searchLike = { error("like must not run for an over-limit query") },
            onError = { tag, _ -> errors += tag },
            onAuthorHits = { _, _ -> error("author hits must not run for an over-limit query") }
        ).first()
        assertTrue(overLimit.isEmpty())

        // A term too long for one FTS token keeps only the multi-word LIKE statement.
        ftsQueries.clear()
        likeTerms.clear()
        val longToken = "x".repeat(65)
        val longTokenRows = searchItemsCombined(
            query = longToken,
            searchFts = { error("fts must not run for a truncated token query") },
            searchLike = { terms ->
                likeTerms += terms
                flowOf(listOf(likeRow))
            },
            onError = { tag, _ -> errors += tag },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(listOf("LIKE"), longTokenRows.map { it.key })
        assertTrue(ftsQueries.isEmpty())
        assertEquals(listOf(listOf(longToken)), likeTerms)
        assertTrue(errors.isEmpty())
    }

    private class CountingFlow<T>(source: Flow<T>) {
        var active = 0
            private set
        val flow: Flow<T> = flow {
            active++
            try {
                emitAll(source)
            } finally {
                active--
            }
        }
    }
}
