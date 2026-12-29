package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionItemMembership
import io.github.lionelsy.zoteroreader.data.db.CollectionWithCount
import io.github.lionelsy.zoteroreader.data.db.ItemListMetaRow
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemSearchListRow
import io.github.lionelsy.zoteroreader.data.db.LastReadAtWriteCoalescer
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.db.SidebarCountsRow
import io.github.lionelsy.zoteroreader.data.db.TagWithCount
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.list.Preordered
import io.github.lionelsy.zoteroreader.ui.list.RowsSnapshot
import io.github.lionelsy.zoteroreader.ui.list.isSearchScopedToView
import io.github.lionelsy.zoteroreader.ui.list.shouldOfferWholeLibraryAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Behaviour tests for the query/list seam layer:
 *
 * - notes and item searches keep the full-text SQL shape (whole-library notes, per-word LIKE
 *   passes intersected by key, FTS + LIKE merged, hidden-author labels, the word cap);
 * - a scoped search intersects whole-library hits with the view's own rows without inheriting a
 *   SQL order;
 * - every searched non-root view offers the whole-library action;
 * - list selections apply the search term before the filter, and detail-pane chips clear the term
 *   while a sidebar switch keeps it;
 * - sync-burst projections coalesce their sources into five pipeline functions with the same
 *   catch/flowOn fallbacks;
 * - page changes plan only attachment progress, while open/pause/leave own `items.lastReadAt`
 *   (the database effect of a real page change is driven by `PdfReaderWiringInstrumentedTest`);
 * - a changed list key resets the loaded gate once, not on reconnecting to the same list.
 *
 * The SQL, coalescing, ordering, navigation and scroll halves are also covered by
 * `NoteSummarySearchSqlTest`, `ItemListFtsSearchSqlTest`, `ItemListLikeSearchSqlTest`,
 * `LibrarySearchTermsTest`, `ListOrderingTest`, `ListSelectionNavigationTest`, `ListLoadGateTest`,
 * `ListScrollResetContractTest`, `SyncProjectionCoalescingTest`, `ListFlowTimingTest`,
 * `CollectionItemMembershipSqlTest`, `LastReadAtWriteCoalescerTest`, `ReadingProgressSqlTest`,
 * `PdfLandingPageTest` and `AccountSwitchWiringContractTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QueryListWiringTest {

    private fun itemRow(key: String, title: String = key) = ItemListRow(
        key = key,
        itemType = "journalArticle",
        title = title,
        date = "2024",
        year = "2024",
        dateAdded = "2024-01-01"
    )

    private fun searchRow(key: String, creatorsJson: String = "[]") =
        ItemSearchListRow(item = itemRow(key), creatorsJson = creatorsJson)

    private fun note(key: String, preview: String = "") =
        NoteSummaryRow(key = key, previewText = preview)

    private fun failingFlow(): Flow<Nothing> = flow { throw IOException("boom") }

    private fun hiddenAuthorJson(): String = """
        [
          {"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"},
          {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"},
          {"creatorType": "author", "firstName": "Jaehoon", "lastName": "Lee"}
        ]
    """.trimIndent()

    // ------------------------------------------------------------------
    // Notes search
    // ------------------------------------------------------------------

    @Test
    fun noteSearchMatchesTheWholePlainTextButTheListStillOnlyGetsTheBoundedPreview() = runTest {
        val allNotesCalls = mutableListOf<Int>()
        val patterns = mutableListOf<String>()
        val all = listOf(note("N1", "preview"))

        val empty = noteSummariesForQueryFlow(
            query = "",
            allNotes = {
                allNotesCalls += 1
                flowOf(all)
            },
            searchNotes = { error("empty query must not search") },
            onError = { _, _ -> }
        ).first()
        assertEquals(all, empty)
        assertEquals(1, allNotesCalls.size)

        val multi = noteSummariesForQueryFlow(
            query = "alpha beta",
            allNotes = { error("a non-empty query must search notes") },
            searchNotes = { pattern ->
                patterns += pattern
                when (pattern) {
                    LibraryQueryHelpers.buildLikePattern("alpha") -> flowOf(listOf(note("N1"), note("N2")))
                    LibraryQueryHelpers.buildLikePattern("beta") -> flowOf(listOf(note("N2"), note("N3")))
                    else -> error("unexpected pattern: $pattern")
                }
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(
            listOf(LibraryQueryHelpers.buildLikePattern("alpha"), LibraryQueryHelpers.buildLikePattern("beta")),
            patterns
        )
        assertEquals("every word must match the same note", listOf("N2"), multi.map { it.key })

        var singleCalls = 0
        val single = noteSummariesForQueryFlow(
            query = "alpha",
            allNotes = { error("unused") },
            searchNotes = { pattern ->
                singleCalls += 1
                assertEquals(LibraryQueryHelpers.buildLikePattern("alpha"), pattern)
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(1, singleCalls)
        assertEquals(listOf("N1"), single.map { it.key })

        var cappedCalls = 0
        val tooManyWords = (1..(LibraryQueryHelpers.MAX_FTS_TOKENS + 1)).joinToString(" ") { "word$it" }
        val capped = noteSummariesForQueryFlow(
            query = tooManyWords,
            allNotes = { error("unused") },
            searchNotes = {
                cappedCalls += 1
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertTrue("a query past the word cap must show no rows", capped.isEmpty())
        assertEquals("no per-word scan may run past the word cap", 0, cappedCalls)

        val tags = mutableListOf<String>()
        val allNotesError = noteSummariesForQueryFlow(
            query = "",
            allNotes = { failingFlow() },
            searchNotes = { error("unused") },
            onError = { tag, _ -> tags += tag }
        ).first()
        assertTrue(allNotesError.isEmpty())
        assertEquals(listOf("flow_all_notes"), tags)

        val searchTags = mutableListOf<String>()
        val searchError = noteSummariesForQueryFlow(
            query = "alpha",
            allNotes = { error("unused") },
            searchNotes = { failingFlow() },
            onError = { tag, _ -> searchTags += tag }
        ).first()
        assertTrue(searchError.isEmpty())
        assertEquals(listOf("flow_note_search"), searchTags)
    }

    // ------------------------------------------------------------------
    // Literature search
    // ------------------------------------------------------------------

    @Test
    fun literatureSearchKeepsTheExistingFtsPlusLikeSemantics() = runTest {
        val patterns = mutableListOf<String>()
        val likeErrors = mutableListOf<String>()
        val likeRows = likeRowsForTermsFlow(
            terms = listOf("alpha", "beta"),
            searchLike = { pattern ->
                patterns += pattern
                when (pattern) {
                    LibraryQueryHelpers.buildLikePattern("alpha") -> flowOf(listOf(searchRow("A"), searchRow("B")))
                    LibraryQueryHelpers.buildLikePattern("beta") -> flowOf(listOf(searchRow("B"), searchRow("C")))
                    else -> error("unexpected pattern: $pattern")
                }
            },
            onError = { tag, _ -> likeErrors += tag }
        ).first()
        assertEquals(
            listOf(LibraryQueryHelpers.buildLikePattern("alpha"), LibraryQueryHelpers.buildLikePattern("beta")),
            patterns
        )
        assertEquals(listOf("B"), likeRows.map { it.item.key })
        assertTrue(likeErrors.isEmpty())

        val likeErrorRows = likeRowsForTermsFlow(
            terms = listOf("alpha"),
            searchLike = { failingFlow() },
            onError = { tag, _ -> likeErrors += tag }
        ).first()
        assertTrue(likeErrorRows.isEmpty())
        assertEquals(listOf("search_like"), likeErrors)

        val ftsQueries = mutableListOf<String>()
        val combinedPatterns = mutableListOf<String>()
        val authorHits = mutableListOf<Pair<String, Map<String, String>>>()
        val combinedErrors = mutableListOf<String>()
        val combined = searchItemsCombinedFlow(
            query = "attention Jaehoon",
            searchFts = { ftsQuery ->
                ftsQueries += ftsQuery
                flowOf(listOf(searchRow("A"), searchRow("B")))
            },
            searchLike = { pattern ->
                combinedPatterns += pattern
                when (pattern) {
                    LibraryQueryHelpers.buildLikePattern("attention") -> flowOf(listOf(searchRow("B")))
                    LibraryQueryHelpers.buildLikePattern("Jaehoon") -> flowOf(listOf(searchRow("B"), searchRow("C")))
                    else -> error("unexpected pattern: $pattern")
                }
            },
            onError = { tag, _ -> combinedErrors += tag },
            onAuthorHits = { query, authors -> authorHits += query to authors }
        ).first()
        assertEquals(listOf(LibraryQueryHelpers.buildFtsMatchQuery("attention Jaehoon")), ftsQueries)
        assertEquals(
            listOf(
                LibraryQueryHelpers.buildLikePattern("attention"),
                LibraryQueryHelpers.buildLikePattern("Jaehoon")
            ),
            combinedPatterns
        )
        assertEquals(
            "FTS hits come first, then LIKE-only hits, and LIKE rows are intersected by every word",
            listOf("A", "B"),
            combined.map { it.key }
        )
        assertEquals("attention Jaehoon" to emptyMap<String, String>(), authorHits.single())
        assertTrue(combinedErrors.isEmpty())

        val hiddenHits = mutableListOf<Pair<String, Map<String, String>>>()
        val hidden = searchItemsCombinedFlow(
            query = "Jaehoon",
            searchFts = { flowOf(listOf(searchRow("A", hiddenAuthorJson()))) },
            searchLike = { flowOf(listOf(searchRow("A", hiddenAuthorJson()))) },
            onError = { _, _ -> },
            onAuthorHits = { query, authors -> hiddenHits += query to authors }
        ).first()
        assertEquals(listOf("A"), hidden.map { it.key })
        assertEquals(
            mapOf("A" to "Jaehoon Lee"),
            hiddenHits.single().second
        )

        val ftsErrorTags = mutableListOf<String>()
        val ftsFailed = searchItemsCombinedFlow(
            query = "alpha",
            searchFts = { failingFlow() },
            searchLike = { flowOf(listOf(searchRow("B"))) },
            onError = { tag, _ -> ftsErrorTags += tag },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals("the LIKE side still serves a failed FTS lookup", listOf("B"), ftsFailed.map { it.key })
        assertEquals(listOf("search_fts"), ftsErrorTags)

        var limitFtsCalls = 0
        var limitLikeCalls = 0
        var limitAuthorCalls = 0
        val tooManyWords = (1..(LibraryQueryHelpers.MAX_FTS_TOKENS + 1)).joinToString(" ") { "word$it" }
        val capped = searchItemsCombinedFlow(
            query = tooManyWords,
            searchFts = {
                limitFtsCalls += 1
                flowOf(listOf(searchRow("A")))
            },
            searchLike = {
                limitLikeCalls += 1
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> limitAuthorCalls += 1 }
        ).first()
        assertTrue("a query past the word cap must return no rows", capped.isEmpty())
        assertEquals("the cap short-circuits before FTS", 0, limitFtsCalls)
        assertEquals("the cap short-circuits before LIKE", 0, limitLikeCalls)
        assertEquals("no author hits are published for an empty capped result", 0, limitAuthorCalls)
    }

    @Test
    fun aSearchedViewIntersectsTheWholeLibraryHitsWithItsOwnUnsearchedRows() = runTest {
        val hits = listOf(itemRow("A"), itemRow("B"), itemRow("C"), itemRow("A"))
        val viewRows = listOf(itemRow("C"), itemRow("A"))

        var searchQuery: String? = null
        var viewFilter: NavigationFilter? = null
        var viewQuery: String? = null
        val scoped = scopedSearchRowsFlow(
            filter = NavigationFilter.Collection("C1", "Reading"),
            query = "attention",
            searchItems = { query ->
                searchQuery = query
                flowOf(hits)
            },
            viewRows = { filter, query ->
                viewFilter = filter
                viewQuery = query
                flowOf(RowsSnapshot(viewRows, Preordered.DATE_ADDED_DESC))
            }
        ).first()
        assertEquals("attention", searchQuery)
        assertEquals(NavigationFilter.Collection("C1", "Reading"), viewFilter)
        assertEquals(
            "a scoped view must be loaded with no search term; only the whole-library hits carry it",
            SCOPED_VIEW_ROWS_QUERY,
            viewQuery
        )
        assertEquals("", viewQuery)
        assertEquals(
            "the hits are intersected with the view's rows in search order, first occurrence wins",
            listOf("A", "C"),
            scoped.rows.map { it.key }
        )
        assertEquals(
            "the intersection must not inherit a SQL ordering",
            Preordered.NONE,
            scoped.preordered
        )

        for (filter in listOf(
            NavigationFilter.Unread,
            NavigationFilter.RecentlyRead,
            NavigationFilter.CachedOffline,
            NavigationFilter.Collection("C2", "Other"),
            NavigationFilter.Tag("ml")
        )) {
            assertTrue("$filter scopes its search", isSearchScopedToView(filter))
        }
        assertFalse(isSearchScopedToView(NavigationFilter.AllItems))
        assertFalse(isSearchScopedToView(NavigationFilter.AllNotes))

        var unscopedViewCalls = 0
        var unscopedQuery: String? = null
        val unscoped = scopedSearchRowsFlow(
            filter = NavigationFilter.AllItems,
            query = "attention",
            searchItems = { query ->
                unscopedQuery = query
                flowOf(listOf(itemRow("A")))
            },
            viewRows = { _, _ ->
                unscopedViewCalls += 1
                flowOf(RowsSnapshot(emptyList(), Preordered.NONE))
            }
        ).first()
        assertEquals("attention", unscopedQuery)
        assertEquals("All Items searches the whole library without loading a view list", 0, unscopedViewCalls)
        assertEquals(listOf("A"), unscoped.rows.map { it.key })
        assertEquals(Preordered.NONE, unscoped.preordered)
    }

    // ------------------------------------------------------------------
    // Selection + whole-library action
    // ------------------------------------------------------------------

    @Test
    fun theScopedSearchBarWidensToAllItemsAndKeepsTheTerm() {
        val collection = NavigationFilter.Collection("C1", "Reading")
        val tag = NavigationFilter.Tag("transformers")
        assertTrue(shouldOfferWholeLibraryAction(collection, "attention"))
        assertTrue(shouldOfferWholeLibraryAction(NavigationFilter.AllNotes, "attention"))
        assertTrue(shouldOfferWholeLibraryAction(NavigationFilter.Unread, "attention"))
        assertTrue(shouldOfferWholeLibraryAction(NavigationFilter.RecentlyRead, "attention"))
        assertTrue(shouldOfferWholeLibraryAction(NavigationFilter.CachedOffline, "attention"))
        assertTrue(shouldOfferWholeLibraryAction(tag, "attention"))
        assertFalse("All Items is already the whole library", shouldOfferWholeLibraryAction(NavigationFilter.AllItems, "attention"))
        assertFalse("an empty search has nothing to widen", shouldOfferWholeLibraryAction(collection, ""))
        assertFalse("a whitespace search is not searching", shouldOfferWholeLibraryAction(collection, "   "))
        assertFalse(shouldOfferWholeLibraryAction(NavigationFilter.AllNotes, ""))

        val before = ListSelection(
            filter = collection,
            searchQuery = "attention",
            selectedItemKey = "ITEM_1"
        )
        val widened = before.afterSelectingFilter(
            filter = NavigationFilter.AllItems,
            origin = FilterSelectionOrigin.SIDEBAR
        )
        assertEquals(NavigationFilter.AllItems, widened.filter)
        assertEquals("the term survives the widening", "attention", widened.searchQuery)
        assertNull("the selection from the old view is dropped", widened.selectedItemKey)
    }

    @Test
    fun pageChangesPlanAttachmentProgressAndStopWhileClearingAllData() {
        val attachment = AttachmentEntity(
            key = "ATT",
            parentItemKey = "ITEM",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            lastReadPage = 2,
            totalPages = 10
        )
        val session = PdfDocumentSession(
            itemKey = "ITEM",
            itemTitle = "Paper",
            activeAttachment = attachment,
            filePath = "/tmp/ATT.pdf"
        )

        val plan = planPdfPageChange(
            session = session,
            attachmentKey = "ATT",
            pageIndex = 7,
            totalPages = 20,
            clearingAllData = false
        )
        assertTrue(plan.proceed)
        val updated = requireNotNull(plan.updatedSession)
        assertEquals(7, updated.activeAttachment.lastReadPage)
        assertEquals(20, updated.activeAttachment.totalPages)
        assertTrue(updated.hasLanded)
        assertEquals("ITEM", plan.pauseItemKey)
        assertEquals(PdfPageProgressWrite("ATT", 7, 20), plan.progressWrite)

        val clearing = planPdfPageChange(
            session = session,
            attachmentKey = "ATT",
            pageIndex = 7,
            totalPages = 20,
            clearingAllData = true
        )
        assertFalse(clearing.proceed)
        assertNull(clearing.updatedSession)
        assertNull(clearing.pauseItemKey)
        assertNull(clearing.progressWrite)
    }

    @Test
    fun openLeaveAndPauseOwnTheItemLastReadTimestamp() = runTest {
        val itemWrites = mutableListOf<Triple<String, Boolean, Long>>()
        val attachmentOpens = mutableListOf<Pair<String, Long>>()
        val pauseWrites = mutableListOf<Pair<String, Long>>()
        val owner = ReaderReadTimestampOwner(
            coalescer = LastReadAtWriteCoalescer(
                scope = backgroundScope,
                pauseMillis = 30_000L,
                clock = { testScheduler.currentTime },
                write = { key, timestamp -> pauseWrites += key to timestamp }
            ),
            clock = { testScheduler.currentTime },
            markItemRead = { key, isRead, timestamp ->
                itemWrites += Triple(key, isRead, timestamp)
            },
            updateAttachmentLastOpened = { key, timestamp ->
                attachmentOpens += key to timestamp
            }
        )

        advanceTimeBy(1_000)
        owner.stampCacheAccess("ATT1")
        owner.markItemReadOnOpen("ITEM1")
        assertEquals(
            "open stamps items.lastReadAt with isRead true and the attachment open with the same timestamp",
            listOf(Triple("ITEM1", true, 1_000L)),
            itemWrites
        )
        assertEquals(listOf("ATT1" to 1_000L), attachmentOpens)

        owner.onOpened("ITEM1")
        owner.onPageSettled("ITEM1")
        advanceTimeBy(29_999)
        runCurrent()
        assertTrue("page changes only arm the pause timer, never write items.lastReadAt directly", pauseWrites.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("ITEM1" to 31_000L), pauseWrites)

        owner.onPageSettled("ITEM1")
        advanceTimeBy(5_000)
        owner.onLeft("ITEM1")
        runCurrent()
        assertEquals(
            "closing the reader flushes the leave event immediately and cancels the pending pause",
            listOf("ITEM1" to 31_000L, "ITEM1" to 36_000L),
            pauseWrites
        )
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("the cancelled pause must not fire after the leave flush", 2, pauseWrites.size)

        owner.onOpened("ITEM2")
        owner.onPageSettled("ITEM2")
        advanceTimeBy(5_000)
        owner.cancel()
        owner.onLeft()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("clear-all cancels the pending pause instead of writing it", 2, pauseWrites.size)
    }

    // ------------------------------------------------------------------
    // Sync projections
    // ------------------------------------------------------------------

    @Test
    fun identicalSidebarSnapshotsAreDeduplicatedEvenWhenTheSourceEmitsThemTwice() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val seen = mutableListOf<SidebarCounts>()
        backgroundScope.launch {
            projectSidebarCounts(
                source = flowOf(SidebarCountsRow(1, 2, 3, 4, 5), SidebarCountsRow(1, 2, 3, 4, 5)),
                syncRunning = MutableStateFlow(false),
                onError = { _, _ -> },
                dispatcher = dispatcher
            ).collect { seen += it }
        }
        runCurrent()
        assertEquals(
            "identical snapshots are deduplicated before projection",
            listOf(SidebarCounts(1, 2, 3, 4, 5)),
            seen
        )
    }

    @Test
    fun sidebarAndMetadataProjectionsCoalesceBurstsAndCatchErrors() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val source = MutableStateFlow(SidebarCountsRow(1, 2, 3, 4, 5))
        val running = MutableStateFlow(false)
        val seen = mutableListOf<SidebarCounts>()
        val errors = mutableListOf<String>()
        backgroundScope.launch {
            projectSidebarCounts(
                source = source,
                syncRunning = running,
                onError = { tag, _ -> errors += tag },
                dispatcher = dispatcher
            ).collect { seen += it }
        }
        runCurrent()
        assertEquals(listOf(SidebarCounts(1, 2, 3, 4, 5)), seen)

        running.value = true
        source.value = SidebarCountsRow(2, 0, 0, 0, 0)
        runCurrent()
        assertEquals("the first snapshot of the sync window is delivered at once", 2, seen.last().allItems)
        val sizeAfterFirst = seen.size
        source.value = SidebarCountsRow(3, 0, 0, 0, 0)
        advanceTimeBy(50)
        source.value = SidebarCountsRow(4, 0, 0, 0, 0)
        runCurrent()
        assertEquals("nothing else is published inside the sampling window", sizeAfterFirst, seen.size)
        advanceTimeBy(450)
        runCurrent()
        assertEquals("the window ends with only the newest snapshot", 4, seen.last().allItems)
        assertEquals(sizeAfterFirst + 1, seen.size)

        running.value = false
        runCurrent()
        source.value = SidebarCountsRow(5, 0, 0, 0, 0)
        runCurrent()
        assertEquals("after sync drops, the first value is delivered immediately", 5, seen.last().allItems)
        assertTrue(errors.isEmpty())

        val failedSeen = mutableListOf<SidebarCounts>()
        val failedErrors = mutableListOf<String>()
        backgroundScope.launch {
            projectSidebarCounts(
                source = failingFlow(),
                syncRunning = MutableStateFlow(false),
                onError = { tag, _ -> failedErrors += tag },
                dispatcher = dispatcher
            ).collect { failedSeen += it }
        }
        runCurrent()
        assertEquals(listOf(SidebarCounts()), failedSeen)
        assertEquals(listOf("flow_sidebar_counts"), failedErrors)

        val metaSource = MutableStateFlow(listOf(ItemListMetaRow("A", 1)))
        val metaRunning = MutableStateFlow(true)
        val metaSeen = mutableListOf<List<ItemListMetaRow>>()
        backgroundScope.launch {
            projectItemListMeta(
                source = metaSource,
                syncRunning = metaRunning,
                onError = { tag, _ -> failedErrors += tag },
                dispatcher = dispatcher
            ).collect { metaSeen += it }
        }
        runCurrent()
        assertEquals("the first metadata snapshot is delivered at once", listOf(listOf(ItemListMetaRow("A", 1))), metaSeen)
        metaSource.value = listOf(ItemListMetaRow("A", 2))
        advanceTimeBy(100)
        metaSource.value = listOf(ItemListMetaRow("A", 3))
        runCurrent()
        assertEquals("metadata inside the window is not republished", 1, metaSeen.size)
        advanceTimeBy(400)
        runCurrent()
        assertEquals("per-item metadata is coalesced during sync bursts", listOf(listOf(ItemListMetaRow("A", 1)), listOf(ItemListMetaRow("A", 3))), metaSeen)
        metaRunning.value = false
        runCurrent()
        metaSource.value = listOf(ItemListMetaRow("A", 4))
        runCurrent()
        assertEquals("after sync drops, the first value is delivered immediately", 4, metaSeen.last().single().noteCount)

        val metaFailed = projectItemListMeta(
            source = failingFlow(),
            syncRunning = MutableStateFlow(false),
            onError = { tag, _ -> failedErrors += tag },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        ).first()
        assertTrue(metaFailed.isEmpty())
        assertTrue("flow_list_item_meta" in failedErrors)
    }

    @Test
    fun collectionTreeUsesLiveMembershipsAndFallsBackPerSource() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val parent = CollectionWithCount(CollectionEntity(key = "P", name = "Parent"), directItemCount = 1)
        val child = CollectionWithCount(
            CollectionEntity(key = "C", name = "Child", parentKey = "P"),
            directItemCount = 1
        )
        val memberships = listOf(
            CollectionItemMembership("P", "I1"),
            CollectionItemMembership("C", "I1"),
            CollectionItemMembership("C", "I2")
        )
        val expandedEvents = mutableListOf<Set<String>>()
        val tree = projectCollectionTree(
            collectionsSource = flowOf(listOf(child, parent)),
            membershipsSource = flowOf(memberships),
            collapsed = flowOf(emptySet()),
            pinned = flowOf(emptySet()),
            syncRunning = flowOf(false),
            onExpanded = { expandedEvents += it },
            onError = { _, _ -> },
            dispatcher = dispatcher
        ).first()
        assertEquals(listOf("P", "C"), tree.map { it.collection.key })
        assertEquals(0, tree[0].depth)
        assertEquals(1, tree[1].depth)
        assertEquals("the recursive count unions overlapping subtree memberships once", 2, tree[0].recursiveItemCount)
        assertTrue(tree[0].hasChildren)
        assertTrue(tree[0].isExpanded)
        assertTrue("P" in expandedEvents.single())

        val collapsedTree = projectCollectionTree(
            collectionsSource = flowOf(listOf(child, parent)),
            membershipsSource = flowOf(memberships),
            collapsed = flowOf(setOf("P")),
            pinned = flowOf(emptySet()),
            syncRunning = flowOf(false),
            onExpanded = {},
            onError = { _, _ -> },
            dispatcher = dispatcher
        ).first()
        assertEquals("a collapsed parent hides its children", listOf("P"), collapsedTree.map { it.collection.key })
        assertFalse(collapsedTree.single().isExpanded)

        val errors = mutableListOf<String>()
        val collectionsFailed = projectCollectionTree(
            collectionsSource = failingFlow(),
            membershipsSource = flowOf(memberships),
            collapsed = flowOf(emptySet()),
            pinned = flowOf(emptySet()),
            syncRunning = flowOf(false),
            onExpanded = {},
            onError = { tag, _ -> errors += tag },
            dispatcher = dispatcher
        ).first()
        assertTrue(collectionsFailed.isEmpty())
        assertEquals(listOf("flow_collections"), errors)

        val membershipErrors = mutableListOf<String>()
        val membershipsFailed = projectCollectionTree(
            collectionsSource = flowOf(listOf(parent)),
            membershipsSource = failingFlow(),
            collapsed = flowOf(emptySet()),
            pinned = flowOf(emptySet()),
            syncRunning = flowOf(false),
            onExpanded = {},
            onError = { tag, _ -> membershipErrors += tag },
            dispatcher = dispatcher
        ).first()
        assertEquals(listOf("P"), membershipsFailed.map { it.collection.key })
        assertEquals(0, membershipsFailed.single().recursiveItemCount)
        assertEquals(listOf("flow_collection_memberships"), membershipErrors)

        val treeErrors = mutableListOf<String>()
        val buildFailed = projectCollectionTree(
            collectionsSource = flowOf(listOf(parent)),
            membershipsSource = flowOf(memberships),
            collapsed = flowOf(emptySet()),
            pinned = flowOf(emptySet()),
            syncRunning = flowOf(false),
            onExpanded = { throw IOException("tree build") },
            onError = { tag, _ -> treeErrors += tag },
            dispatcher = dispatcher
        ).first()
        assertTrue("a failed tree build falls back to an empty tree", buildFailed.isEmpty())
        assertEquals(listOf("flow_collection_tree"), treeErrors)
    }

    @Test
    fun visibleTagsAndDisplayedNotesKeepTheirSourcesAndCoalescing() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val showAuto = MutableStateFlow(false)
        val filter = MutableStateFlow("")
        val tagSourceCalls = mutableListOf<Boolean>()
        val tagSource = { includeAuto: Boolean ->
            tagSourceCalls += includeAuto
            flowOf(
                listOf(
                    TagWithCount("ML", isAutomatic = false, itemCount = 3),
                    TagWithCount("ML", isAutomatic = true, itemCount = 5),
                    TagWithCount("Auto", isAutomatic = true, itemCount = 2)
                )
            )
        }
        val tags = projectVisibleTags(
            showAutoTags = showAuto,
            tagSource = tagSource,
            filterQuery = filter,
            syncRunning = MutableStateFlow(false),
            onError = { _, _ -> },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        ).first()
        assertEquals(listOf(false), tagSourceCalls)
        val byName = tags.associateBy { it.tag }
        assertEquals("manual takes precedence over automatic", false, byName.getValue("ML").isAutomatic)
        assertEquals(5, byName.getValue("ML").itemCount)
        assertEquals(listOf("ML", "Auto"), tags.map { it.tag })

        val filtered = projectVisibleTags(
            showAutoTags = showAuto,
            tagSource = tagSource,
            filterQuery = flowOf("  m "),
            syncRunning = MutableStateFlow(false),
            onError = { _, _ -> },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        ).first()
        assertEquals(listOf("ML"), filtered.map { it.tag })

        val autoTags = projectVisibleTags(
            showAutoTags = flowOf(true),
            tagSource = tagSource,
            filterQuery = flowOf(""),
            syncRunning = MutableStateFlow(false),
            onError = { _, _ -> },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        ).first()
        assertEquals("changing the auto-tag switch re-queries the source", true, tagSourceCalls.last())
        assertEquals(2, autoTags.size)

        val tagErrors = mutableListOf<String>()
        val failedTags = projectVisibleTags(
            showAutoTags = flowOf(false),
            tagSource = { failingFlow() },
            filterQuery = flowOf(""),
            syncRunning = MutableStateFlow(false),
            onError = { tag, _ -> tagErrors += tag },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        ).first()
        assertTrue(failedTags.isEmpty())
        assertEquals(listOf("flow_tags"), tagErrors)

        // Burst coalescing through the tag pipeline: first snapshot at once, then one per window.
        val tagBurstSource = MutableStateFlow(listOf(TagWithCount("A", false, 1)))
        val tagRunning = MutableStateFlow(true)
        val tagSeen = mutableListOf<List<TagWithCount>>()
        backgroundScope.launch {
            projectVisibleTags(
                showAutoTags = flowOf(false),
                tagSource = { tagBurstSource },
                filterQuery = flowOf(""),
                syncRunning = tagRunning,
                onError = { _, _ -> },
                dispatcher = dispatcher
            ).collect { tagSeen += it }
        }
        runCurrent()
        assertEquals(listOf(listOf(TagWithCount("A", false, 1))), tagSeen)
        tagBurstSource.value = listOf(TagWithCount("A", false, 2))
        advanceTimeBy(100)
        tagBurstSource.value = listOf(TagWithCount("A", false, 3))
        runCurrent()
        assertEquals("tags inside the window are not republished", 1, tagSeen.size)
        advanceTimeBy(400)
        runCurrent()
        assertEquals(listOf(listOf(TagWithCount("A", false, 1)), listOf(TagWithCount("A", false, 3))), tagSeen)

        // Notes projection: only AllNotes loads rows; other views return an empty keyed list.
        val resetCount = mutableListOf<Int>()
        val tracker = ListLoadResetTracker<ListQueryKey>()
        val notesFilter = MutableStateFlow<NavigationFilter>(NavigationFilter.AllItems)
        val notesQuery = MutableStateFlow("")
        val noteSource = MutableStateFlow(emptyList<NoteSummaryRow>())
        val noteRunning = MutableStateFlow(true)
        val noteSeen = mutableListOf<DisplayedList<NoteSummaryRow>?>()
        backgroundScope.launch {
            projectDisplayedNotes(
                navigationFilter = notesFilter,
                debouncedQuery = notesQuery,
                syncRunning = noteRunning,
                noteSummaries = { noteSource },
                resetTracker = tracker,
                onReset = { resetCount += 1 },
                onError = { _, _ -> },
                dispatcher = dispatcher
            ).collect { noteSeen += it }
        }
        runCurrent()
        assertEquals("AllItems returns an empty notes list for its key", emptyList<NoteSummaryRow>(), noteSeen.last()?.rows)
        assertEquals(1, resetCount.size)

        notesFilter.value = NavigationFilter.AllNotes
        runCurrent()
        assertEquals(2, resetCount.size)
        noteSource.value = listOf(note("N1"))
        advanceTimeBy(100)
        noteSource.value = listOf(note("N2"))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf("N2"), noteSeen.last()?.rows?.map { it.key })
        assertEquals("the notes key carries no sort order", null, noteSeen.last()?.key?.sort)
        assertEquals(NavigationFilter.AllNotes, noteSeen.last()?.key?.filter)

        // Reconnecting to the same list key does not reset the loaded gate.
        resetCount.clear()
        val sameKeyProjection = projectDisplayedNotes(
            navigationFilter = MutableStateFlow(NavigationFilter.AllNotes),
            debouncedQuery = MutableStateFlow(""),
            syncRunning = MutableStateFlow(false),
            noteSummaries = { flowOf(listOf(note("N1"))) },
            resetTracker = ListLoadResetTracker<ListQueryKey>(),
            onReset = { resetCount += 1 },
            onError = { _, _ -> },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        assertEquals(listOf("N1"), sameKeyProjection.first()?.rows?.map { it.key })
        assertEquals("the first key resets once", 1, resetCount.size)

        val noteErrors = mutableListOf<String>()
        val failedNotes = projectDisplayedNotes(
            navigationFilter = flowOf(NavigationFilter.AllNotes),
            debouncedQuery = flowOf(""),
            syncRunning = flowOf(false),
            noteSummaries = { failingFlow() },
            resetTracker = ListLoadResetTracker<ListQueryKey>(),
            onReset = {},
            onError = { tag, _ -> noteErrors += tag },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        ).first()
        assertNull("a failed notes projection emits null instead of stale rows", failedNotes)
        assertEquals(listOf("flow_displayed_notes"), noteErrors)
    }

    // ------------------------------------------------------------------
    // Selection applying order + load reset tracker
    // ------------------------------------------------------------------

    @Test
    fun detailPaneChipJumpsClearTheSearchWhileASidebarSwitchKeepsIt() {
        val collection = NavigationFilter.Collection("C1", "Reading")
        val tag = NavigationFilter.Tag("transformers")
        val base = ListSelection(
            filter = NavigationFilter.AllItems,
            searchQuery = "attention",
            selectedItemKey = "ITEM_1"
        )

        val collectionJump = base.afterSelectingFilter(collection, FilterSelectionOrigin.DETAIL_PANE_CHIP)
        assertEquals(collection, collectionJump.filter)
        assertEquals("a collection chip jump clears the term", "", collectionJump.searchQuery)
        assertNull(collectionJump.selectedItemKey)
        val tagJump = base.afterSelectingFilter(tag, FilterSelectionOrigin.DETAIL_PANE_CHIP)
        assertEquals(tag, tagJump.filter)
        assertEquals("a tag chip jump clears the term", "", tagJump.searchQuery)
        assertNull(tagJump.selectedItemKey)

        val sidebarSwitch = base.afterSelectingFilter(NavigationFilter.Unread, FilterSelectionOrigin.SIDEBAR)
        assertEquals(NavigationFilter.Unread, sidebarSwitch.filter)
        assertEquals("a sidebar view switch keeps the term", "attention", sidebarSwitch.searchQuery)
        assertNull(sidebarSwitch.selectedItemKey)

        val events = mutableListOf<String>()
        var appliedSearch = ""
        var appliedFilter: NavigationFilter = NavigationFilter.AllItems
        var appliedSelection: String? = "ITEM_1"
        applyListSelectionState(
            selection = collectionJump,
            updateSearchQuery = { events += "search:$it"; appliedSearch = it },
            updateFilter = { events += "filter:$it"; appliedFilter = it },
            updateSelectedItemKey = { events += "selection:$it"; appliedSelection = it }
        )
        assertEquals(
            "the term is written first so the new view cannot load with the old search",
            listOf("search:", "filter:$collection", "selection:null"),
            events
        )
        assertEquals("", appliedSearch)
        assertEquals(collection, appliedFilter)
        assertNull(appliedSelection)

        events.clear()
        applyListSelectionState(
            selection = sidebarSwitch,
            updateSearchQuery = { events += "search:$it"; appliedSearch = it },
            updateFilter = { events += "filter:$it"; appliedFilter = it },
            updateSelectedItemKey = { events += "selection:$it"; appliedSelection = it }
        )
        assertEquals("search:attention", events.first())
        assertEquals("attention", appliedSearch)
        assertEquals(NavigationFilter.Unread, appliedFilter)
        assertNull(appliedSelection)
    }

    @Test
    fun aChangedListKeyShowsTheSkeletonUntilTheNewRowsArrive() {
        val keyA = ListQueryKey(NavigationFilter.AllItems, "")
        val keyB = ListQueryKey(NavigationFilter.Unread, "")
        val resets = mutableListOf<String>()
        val tracker = ListLoadResetTracker<ListQueryKey>()

        tracker.begin(keyA) { resets += "A" }
        tracker.begin(keyA) { resets += "A-again" }
        tracker.begin(keyB) { resets += "B" }
        tracker.begin(keyB) { resets += "B-again" }
        assertEquals(
            "a key change resets the loaded gate once; reconnecting to the same key does not",
            listOf("A", "B"),
            resets
        )

        val prefilled = ListLoadResetTracker(initialKey = keyA)
        prefilled.begin(keyA) { resets += "initial-same" }
        prefilled.begin(keyB) { resets += "initial-change" }
        assertEquals(listOf("A", "B", "initial-change"), resets)
    }
}
