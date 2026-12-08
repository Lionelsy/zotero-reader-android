package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level wiring tests for the query/list rules. They stay source-level because the wiring
 * they pin needs Room, the Application or Compose to run. The behavioural halves are covered by:
 * - `NoteSummarySearchSqlTest` (runs the production notes-search SQL on sqlite-jdbc)
 * - `LastReadAtWriteCoalescerTest` (pause/leave write coalescing with virtual time)
 * - `SyncProjectionCoalescingTest` (`coalesceDuringSync` burst/dedupe semantics)
 * - `ListOrderingTest` (a scoped search intersects the whole-library hits with the view's rows;
 *   All Items and the notes view stay library-wide)
 * - `ListSelectionNavigationTest` (a detail-pane chip jump clears the search term; a sidebar
 *   view switch keeps it)
 *
 * The scoped-search wiring pinned below is the same kind: the row intersection runs inside a
 * `MainViewModel` that needs the Application and its Room dependencies, and the widened action is
 * a Compose callback, so neither can be exercised as a JVM unit test. The word-cap branch of the
 * item and notes searches is also inside that ViewModel, so it is pinned here while the splitting
 * and the cap itself are covered behaviourally by `LibrarySearchTermsTest`.
 */
class QueryListWiringTest {

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = source.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return source.substring(start, end)
    }

    private fun blockAfter(source: String, startMarker: String, maxChars: Int): String {
        val start = source.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        return source.substring(start, minOf(source.length, start + maxChars))
    }

    @Test
    fun noteSearchMatchesTheWholePlainTextButTheListStillOnlyGetsTheBoundedPreview() {
        val dao = source("data/db/LibraryDao.kt")
        assertTrue(
            "the notes list must search notes.plainText in SQLite, not the 500-char preview",
            dao.contains("abstract fun searchNoteSummaries(pattern: String): Flow<List<NoteSummaryRow>>")
        )
        val viewModel = source("ui/MainViewModel.kt")
        val notesSearch = blockBetween(
            viewModel,
            "    private fun noteSummariesForQuery(query: String): Flow<List<NoteSummaryRow>> {",
            "    /**\n     * Cold-start gate"
        )
        assertTrue(
            "a non-empty notes query must go through the full-text DAO query",
            notesSearch.contains(
                "libraryDao.searchNoteSummaries(LibraryQueryHelpers.buildLikePattern(term))"
            )
        )
        assertTrue(
            "a multi-word notes query must be split into per-word SQL passes",
            notesSearch.contains("val split = LibraryQueryHelpers.splitSearchTerms(query)")
        )
        assertTrue(
            "a notes query past the word cap must show no rows instead of one scan per word",
            notesSearch.contains("if (split.exceedsLimit) return flowOf(emptyList())")
        )
        assertFalse(
            "the old in-memory preview filter must be gone (it silently missed text past 500)",
            viewModel.contains("entry.previewText.contains(query, ignoreCase = true)")
        )
    }

    @Test
    fun literatureSearchKeepsTheExistingFtsPlusLikeSemantics() {
        val viewModel = source("ui/MainViewModel.kt")
        val combined = blockBetween(
            viewModel,
            "    private fun searchItemsCombined(query: String): Flow<List<ItemListRow>> {",
            "    private fun formatAttachmentError("
        )
        assertTrue("title search must keep the FTS branch", combined.contains("libraryDao.searchItemListRowsFts(ftsQuery)"))
        assertTrue("both branches must still be merged", combined.contains("combine(ftsFlow, likeFlow)"))
        assertTrue(
            "the LIKE branch must be the word-split fallback, skipped past the word cap",
            combined.contains("val split = LibraryQueryHelpers.splitSearchTerms(safeQuery)") &&
                combined.contains("if (split.exceedsLimit)") &&
                combined.contains("likeRowsForTerms(split.terms)")
        )
        val capIndex = combined.indexOf("if (split.exceedsLimit)")
        val ftsIndex = combined.indexOf("libraryDao.searchItemListRowsFts(ftsQuery)")
        assertTrue(
            "the word cap must short-circuit before the FTS MATCH too, so no rows come back past it",
            capIndex >= 0 && ftsIndex > capIndex
        )

        val like = blockBetween(
            viewModel,
            "    private fun likeRowsForTerms(terms: List<String>): Flow<List<ItemSearchListRow>> {",
            "    private fun searchItemsCombined(query: String): Flow<List<ItemListRow>> {"
        )
        assertTrue(
            "each LIKE word must stay a single-parameter DAO query",
            like.contains("libraryDao.searchItemListRowsLike(LibraryQueryHelpers.buildLikePattern(term))")
        )
        assertTrue(
            "the per-word results must be intersected by item key",
            like.contains("LibraryQueryHelpers.intersectByKey(results.toList()) { it.item.key }")
        )
    }

    @Test
    fun aSearchedViewIntersectsTheWholeLibraryHitsWithItsOwnUnsearchedRows() {
        val viewModel = source("ui/MainViewModel.kt")
        val rowsFor = blockBetween(
            viewModel,
            "    private fun listRowsFor(",
            "    /**\n     * Null until a list has arrived"
        )
        assertTrue(
            "a searched view must ask whether its search is scoped to the view",
            rowsFor.contains("if (!isSearchScopedToView(filter)) {")
        )
        assertTrue(
            "a scoped search must still run the whole-library search",
            rowsFor.contains("searchItemsCombined(query),")
        )
        assertTrue(
            "the view's rows must be the same view loaded with no term",
            rowsFor.contains("listRowsFor(resolveListSource(filter, \"\"), filter, \"\")")
        )
        assertTrue(
            "the scoped result must be the search hits intersected with the view's rows",
            rowsFor.contains("intersectSearchWithView(hits, view.rows)")
        )
        assertTrue(
            "the intersection must not inherit a SQL ordering: the picked sort still applies",
            rowsFor.contains(
                "RowsSnapshot(intersectSearchWithView(hits, view.rows), Preordered.NONE)"
            )
        )
    }

    @Test
    fun theScopedSearchBarWidensToAllItemsAndKeepsTheTerm() {
        val viewModel = source("ui/MainViewModel.kt")
        val action = blockBetween(
            viewModel,
            "    fun searchWholeLibrary() {",
            "    fun selectCollectionByEntity(collection: CollectionEntity) {"
        )
        assertTrue(
            "the action must land on All Items",
            action.contains("filter = NavigationFilter.AllItems")
        )
        assertTrue(
            "the term must survive the widening, as on any sidebar view switch",
            action.contains("origin = FilterSelectionOrigin.SIDEBAR")
        )

        val itemListPane = source("ui/list/ItemListPane.kt")
        val bar = blockBetween(
            itemListPane,
            "private fun FilterContextBar(",
            "private fun SyncBannerHost("
        )
        assertTrue(
            "the bar must offer the action on every searched non-root view, notes included",
            bar.contains("val showsWholeLibraryAction = isSearching && hasNonRootFilter")
        )
        assertTrue(
            "the bar must hand its action to the host callback",
            bar.contains("onClick = onSearchWholeLibrary")
        )

        val mainScreen = source("ui/MainScreen.kt")
        val listPane = blockBetween(mainScreen, "            ItemListPane(", "        val detailPaneContent")
        assertTrue(
            "the list pane's widened search must reach the ViewModel action",
            listPane.contains("onSearchWholeLibrary = viewModel::searchWholeLibrary")
        )
    }

    @Test
    fun pageChangesPersistAttachmentProgressButNotTheItemLastReadTimestamp() {
        val viewModel = source("ui/MainViewModel.kt")
        val block = blockBetween(
            viewModel,
            "    fun onPdfPageChanged(",
            "    fun togglePdfNightInvert("
        )
        assertTrue(
            "attachment lastReadPage must stay on the persisted-page path",
            block.contains("libraryDao.updateReadProgress(")
        )
        assertTrue(
            "a settled page only arms the pause timer for items.lastReadAt",
            block.contains("lastReadAtWrites.onPageSettled(liveItemKey)")
        )
        assertFalse(
            "items.lastReadAt must not be written on every persisted page",
            block.contains("markItemRead")
        )
    }

    @Test
    fun openLeaveAndPauseOwnTheItemLastReadTimestamp() {
        val viewModel = source("ui/MainViewModel.kt")

        val openBlock = blockBetween(
            viewModel,
            "    private fun openAttachmentInReader(",
            "    /**\n     * Gate for every PDF action"
        )
        assertTrue(
            "open must still stamp items.lastReadAt (with isRead)",
            openBlock.contains("libraryDao.markItemRead(item.key, isRead = true, lastReadAt = now)")
        )
        assertTrue(
            "open must take over the pause-timer session",
            openBlock.contains("lastReadAtWrites.onOpened(item.key)")
        )

        val closeBlock = blockBetween(
            viewModel,
            "    fun closePdfReader() {",
            "    fun openAttachmentExternally("
        )
        assertTrue(
            "closing the reader must flush the leave event",
            closeBlock.contains("lastReadAtWrites.onLeft(closingItemKey)")
        )

        val clearBlock = blockAfter(viewModel, "    fun clearAllCredentials() {", maxChars = 2_000)
        assertTrue(
            "clear-all must cancel a pending pause write instead of racing the wipe",
            clearBlock.contains("lastReadAtWrites.cancel()")
        )
    }

    @Test
    fun listAndMetadataProjectionsAreCoalescedDuringSync() {
        val viewModel = source("ui/MainViewModel.kt")

        assertTrue(
            "the shared helper must dedupe then sample while sync runs",
            viewModel.contains("distinctUntilChanged().sampleWhileRunning(running)")
        )

        val sidebar = blockBetween(
            viewModel,
            "val sidebarCounts: StateFlow<SidebarCounts>",
            "val collectionTreeNodes:"
        )
        assertTrue("sidebar counters must coalesce during sync", sidebar.contains(".coalesceDuringSync(syncRunning)"))

        val collections = blockBetween(
            viewModel,
            "val collectionTreeNodes: StateFlow<List<CollectionTreeNode>>",
            "val visibleTags: StateFlow<List<TagWithCount>>"
        )
        assertTrue("collection tree source must coalesce during sync", collections.contains(".coalesceDuringSync(syncRunning)"))
        assertTrue(
            "the tree must be built from the live-membership query proven by CollectionItemMembershipSqlTest",
            collections.contains("libraryDao.observeActiveCollectionItemMemberships()")
        )

        val tags = blockBetween(
            viewModel,
            "val visibleTags: StateFlow<List<TagWithCount>>",
            "private val itemListMeta:"
        )
        assertTrue("tag projection must coalesce during sync", tags.contains(".coalesceDuringSync(syncRunning)"))

        val itemMeta = blockBetween(
            viewModel,
            "private val itemListMeta:",
            "val noteCountsByItem:"
        )
        assertTrue("per-item note/tag metadata must coalesce during sync", itemMeta.contains(".coalesceDuringSync(syncRunning)"))

        // The notes projection is `displayedNoteList` since the scroll reset (shell-1): the rows
        // travel with the filter/search they were loaded for, in one value.
        val notes = blockBetween(
            viewModel,
            "val displayedNoteList: StateFlow<DisplayedList<NoteSummaryRow>?>",
            "private fun noteSummariesForQuery"
        )
        assertTrue("notes list must coalesce during sync", notes.contains(".coalesceDuringSync(syncRunning)"))
    }

    @Test
    fun detailPaneChipJumpsClearTheSearchWhileASidebarSwitchKeepsIt() {
        val viewModel = source("ui/MainViewModel.kt")

        // `ListSelectionNavigationTest` proves what each origin does to the term and the
        // selection; what is pinned here is that every route uses the right origin, and that the
        // resulting selection's term really reaches the search state.
        val collectionJump = blockBetween(
            viewModel,
            "    fun selectCollectionByEntity(collection: CollectionEntity) {",
            "    fun selectTag(tag: String) {"
        )
        assertTrue(
            "the collection chip jump must use the origin that clears the search term",
            collectionJump.contains("FilterSelectionOrigin.DETAIL_PANE_CHIP")
        )
        val tagJump = blockBetween(
            viewModel,
            "    fun selectTag(tag: String) {",
            "    fun toggleCollectionExpanded(collectionKey: String) {"
        )
        assertTrue(
            "the tag chip jump must use the origin that clears the search term",
            tagJump.contains("FilterSelectionOrigin.DETAIL_PANE_CHIP")
        )
        val sidebarSwitch = blockBetween(
            viewModel,
            "    fun selectFilter(filter: NavigationFilter) {",
            "    fun resetToAllItems() {"
        )
        assertTrue(
            "a sidebar view switch must use the origin that keeps the search term",
            sidebarSwitch.contains("FilterSelectionOrigin.SIDEBAR")
        )
        val selectionApplier = blockBetween(
            viewModel,
            "    private fun applyListSelection(selection: ListSelection) {",
            "    fun selectFilter(filter: NavigationFilter) {"
        )
        assertTrue(
            "the selection's term must reach the search state, or a chip jump would keep filtering",
            selectionApplier.contains("_searchQuery.value = selection.searchQuery")
        )

        // The panes reach exactly those actions: the detail pane's chips the two jumps above, the
        // sidebar selectFilter.
        val mainScreen = source("ui/MainScreen.kt")
        val detailChips = blockBetween(
            mainScreen,
            "                onSelectCollection = { collection ->",
            "                onOpenUrl = { url ->"
        )
        assertTrue(
            "the detail pane's collection chip must reach the jump that clears the term",
            detailChips.contains("viewModel.selectCollectionByEntity(collection)")
        )
        assertTrue(
            "the detail pane's tag chip must reach the jump that clears the term",
            detailChips.contains("viewModel.selectTag(tag)")
        )
        val sidebar = blockBetween(
            mainScreen,
            "                onSelectFilter = { filter ->",
            "                onToggleCollectionExpand = viewModel::toggleCollectionExpanded,"
        )
        assertTrue(
            "the sidebar's view switch must reach selectFilter, which keeps the term",
            sidebar.contains("viewModel.selectFilter(filter)")
        )
    }

    @Test
    fun aChangedListKeyShowsTheSkeletonUntilTheNewRowsArrive() {
        // The gate itself (`ListLoadGate`) is pure, but `_itemsLoaded`/`_notesLoaded` are private
        // state of a ViewModel that needs the Application, so what is pinned here is the reset on
        // a real key change — and that reconnecting to the same list (rotation, coming back from
        // settings) is not mistaken for one.
        val viewModel = source("ui/MainViewModel.kt")
        val items = blockBetween(
            viewModel,
            "private val keyedFilteredItems: Flow<Pair<ListQueryKey, RowsSnapshot>>",
            "    private fun listRowsFor("
        )
        assertTrue(
            "a different filter/search must hide the previous rows behind the skeleton",
            items.contains("if (key != lastItemsQueryKey) {") &&
                items.contains("_itemsLoaded.value = false")
        )
        val notes = blockBetween(
            viewModel,
            "val displayedNoteList: StateFlow<DisplayedList<NoteSummaryRow>?>",
            "    private fun noteSummariesForQuery("
        )
        assertTrue(
            "the notes pane needs the same reset when its own key changes",
            notes.contains("if (key != lastNotesQueryKey) {") &&
                notes.contains("_notesLoaded.value = false")
        )
    }
}
