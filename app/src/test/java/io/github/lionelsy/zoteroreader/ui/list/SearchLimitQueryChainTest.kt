package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemSearchListRow
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import io.github.lionelsy.zoteroreader.ui.noteSummariesForQueryFlow
import io.github.lionelsy.zoteroreader.ui.scopedSearchRowsFlow
import io.github.lionelsy.zoteroreader.ui.searchItemsCombinedFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H3-08 red-existing coverage of the debounce -> item/note search -> scoped-search chain.
 *
 * Only baseline symbols are used, so the file compiles against the baseline. The six RE methods
 * fail at run time on the baseline (silent 200-character truncation swallows tail edits and lets a
 * 201-character query run SQL); the four [GREEN_GUARD] methods pass before and after the fix.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchLimitQueryChainTest {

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

    /** Collector pattern from `ListFlowTimingTest.kt:21-52`. */
    private fun TestScope.runSearchDebounce(
        source: MutableStateFlow<String>,
        millis: Long = 250L
    ): MutableList<String> {
        val applied = mutableListOf<String>()
        backgroundScope.launch {
            source.applySearchDebounce(millis).collect { applied += it }
        }
        return applied
    }

    @Test
    fun debouncedSearchOf33LongWordsKeepsTheWholeQuery() = runTest {
        val source = MutableStateFlow("")
        val applied = runSearchDebounce(source)
        runCurrent()
        val raw = (1..33).map { "w$it".padEnd(20, 'x') }.joinToString(" ")

        source.value = raw
        advanceTimeBy(250)
        runCurrent()

        assertEquals(raw, applied.last())
        assertEquals(692, applied.last().length)
        assertTrue(
            LibraryQueryHelpers.splitSearchTerms(applied.last()).exceedsLimit ||
                applied.last().length > LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH
        )
    }

    @Test
    fun debouncedQueryPastTheLimitRunsNoItemOrNoteSearch() = runTest {
        val source = MutableStateFlow("")
        val applied = runSearchDebounce(source)
        runCurrent()
        val raw = (1..33).map { "w$it".padEnd(20, 'x') }.joinToString(" ")

        source.value = raw
        advanceTimeBy(250)
        runCurrent()
        val last = applied.last()

        var itemCalls = 0
        val itemRows = searchItemsCombinedFlow(
            query = last,
            searchFts = { itemCalls++; flowOf(emptyList()) },
            searchLike = { itemCalls++; flowOf(emptyList()) },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertTrue(itemRows.isEmpty())
        assertEquals(0, itemCalls)

        var noteCalls = 0
        val noteRows = noteSummariesForQueryFlow(
            query = last,
            allNotes = { error("unused") },
            searchNotes = { noteCalls++; flowOf(emptyList()) },
            onError = { _, _ -> }
        ).first()
        assertTrue(noteRows.isEmpty())
        assertEquals(0, noteCalls)
    }

    @Test
    fun debouncedTailEditAfterCharacter200ProducesANewAppliedQuery() = runTest {
        val source = MutableStateFlow("")
        val applied = runSearchDebounce(source)
        runCurrent()
        val prefix = "a".repeat(200)

        source.value = prefix + " foo"
        advanceTimeBy(250)
        runCurrent()

        source.value = prefix + " bar"
        advanceTimeBy(250)
        runCurrent()

        assertEquals(listOf(prefix + " foo", prefix + " bar"), applied.drop(1))
    }

    @Test
    fun itemSearchRejectsA201CharQueryWithoutAnySql() = runTest {
        val q = "a".repeat(LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH + 1)
        var fts = 0
        var like = 0
        var author = 0
        val rows = searchItemsCombinedFlow(
            query = q,
            searchFts = { fts++; flowOf(listOf(searchRow("A"))) },
            searchLike = { like++; flowOf(listOf(searchRow("A"))) },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> author++ }
        ).first()
        assertTrue(rows.isEmpty())
        assertEquals(0, fts)
        assertEquals(0, like)
        assertEquals(0, author)
    }

    @Test
    fun noteSearchRejectsA201CharQueryWithoutAnySql() = runTest {
        val q = "a".repeat(LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH + 1)
        var noteCalls = 0
        val notes = noteSummariesForQueryFlow(
            query = q,
            allNotes = { error("unused") },
            searchNotes = { noteCalls++; flowOf(listOf(note("N1"))) },
            onError = { _, _ -> }
        ).first()
        assertTrue(notes.isEmpty())
        assertEquals(0, noteCalls)
    }

    @Test
    fun scopedViewSearchOverLimitDoesNotLoadTheViewRows() = runTest {
        val q = "a".repeat(LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH + 1)
        val filters: List<NavigationFilter> = listOf(
            NavigationFilter.Collection("C1", "Reading"),
            NavigationFilter.Tag("ml")
        )
        for (filter in filters) {
            var searchCalls = 0
            var viewCalls = 0
            val snapshot = scopedSearchRowsFlow(
                filter = filter,
                query = q,
                searchItems = { searchCalls++; flowOf(listOf(itemRow("A"))) },
                viewRows = { _, _ ->
                    viewCalls++
                    flowOf(RowsSnapshot(listOf(itemRow("A")), Preordered.DATE_ADDED_DESC))
                }
            ).first()
            assertTrue(snapshot.rows.isEmpty())
            assertEquals(Preordered.NONE, snapshot.preordered)
            assertEquals(0, searchCalls)
            assertEquals(0, viewCalls)
        }
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     */
    @Test
    fun queryAt200CharsBoundaryIsAccepted() = runTest {
        val source = MutableStateFlow("")
        val applied = runSearchDebounce(source)
        runCurrent()
        val q = "a".repeat(50) + " " + "b".repeat(50) + " " + "c".repeat(50) + " " + "d".repeat(47)
        assertEquals(200, q.length)

        source.value = q
        advanceTimeBy(250)
        runCurrent()
        assertEquals(q, applied.last())

        var fts = 0
        var like = 0
        val likeTerms = mutableListOf<List<String>>()
        val itemRows = searchItemsCombinedFlow(
            query = applied.last(),
            searchFts = { fts++; flowOf(listOf(searchRow("A"))) },
            searchLike = { terms ->
                like++
                likeTerms += terms
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(1, fts)
        assertEquals(1, like)
        assertEquals(
            listOf(listOf("a".repeat(50), "b".repeat(50), "c".repeat(50), "d".repeat(47))),
            likeTerms
        )
        assertEquals(listOf("A"), itemRows.map { it.key })

        var noteCalls = 0
        val noteTerms = mutableListOf<List<String>>()
        val noteRows = noteSummariesForQueryFlow(
            query = applied.last(),
            allNotes = { error("unused") },
            searchNotes = { terms ->
                noteCalls++
                noteTerms += terms
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(1, noteCalls)
        assertEquals(
            listOf(listOf("a".repeat(50), "b".repeat(50), "c".repeat(50), "d".repeat(47))),
            noteTerms
        )
        assertEquals(listOf("N1"), noteRows.map { it.key })
        assertEquals(LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH, SEARCH_MAX_CHARS)
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     */
    @Test
    fun queryWith32ShortWordsRunsTheExpectedQueries() = runTest {
        val source = MutableStateFlow("")
        val applied = runSearchDebounce(source)
        runCurrent()
        val raw = (1..32).map { "w$it" }.joinToString(" ")

        source.value = raw
        advanceTimeBy(250)
        runCurrent()
        assertEquals(raw, applied.last())

        val expectedTerms = (1..32).map { "w$it" }
        var fts = 0
        var like = 0
        val likeTerms = mutableListOf<List<String>>()
        val itemRows = searchItemsCombinedFlow(
            query = applied.last(),
            searchFts = { fts++; flowOf(listOf(searchRow("A"))) },
            searchLike = { terms ->
                like++
                likeTerms += terms
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(1, fts)
        assertEquals(1, like)
        assertEquals(listOf(expectedTerms), likeTerms)
        assertEquals(listOf("A"), itemRows.map { it.key })

        var noteCalls = 0
        val noteTerms = mutableListOf<List<String>>()
        val noteRows = noteSummariesForQueryFlow(
            query = applied.last(),
            allNotes = { error("unused") },
            searchNotes = { terms ->
                noteCalls++
                noteTerms += terms
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(1, noteCalls)
        assertEquals(listOf(expectedTerms), noteTerms)
        assertEquals(listOf("N1"), noteRows.map { it.key })
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     */
    @Test
    fun queryWith33ShortWordsRunsNoSql() = runTest {
        val source = MutableStateFlow("")
        val applied = runSearchDebounce(source)
        runCurrent()
        val raw = (1..33).map { "w$it" }.joinToString(" ")

        source.value = raw
        advanceTimeBy(250)
        runCurrent()
        assertEquals(raw, applied.last())

        var itemCalls = 0
        val itemRows = searchItemsCombinedFlow(
            query = applied.last(),
            searchFts = { itemCalls++; flowOf(listOf(searchRow("A"))) },
            searchLike = { itemCalls++; flowOf(listOf(searchRow("A"))) },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertTrue(itemRows.isEmpty())
        assertEquals(0, itemCalls)

        var noteCalls = 0
        val noteRows = noteSummariesForQueryFlow(
            query = applied.last(),
            allNotes = { error("unused") },
            searchNotes = { noteCalls++; flowOf(listOf(note("N1"))) },
            onError = { _, _ -> }
        ).first()
        assertTrue(noteRows.isEmpty())
        assertEquals(0, noteCalls)
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     */
    @Test
    fun debouncedQueryRecoversAfterShrinkingBackWithinLimits() = runTest {
        val source = MutableStateFlow("")
        val applied = runSearchDebounce(source)
        runCurrent()
        val raw = (1..33).map { "w$it".padEnd(20, 'x') }.joinToString(" ")

        source.value = raw
        advanceTimeBy(250)
        runCurrent()

        source.value = "attention Jaehoon"
        advanceTimeBy(250)
        runCurrent()
        assertEquals("attention Jaehoon", applied.last())

        var fts = 0
        var like = 0
        val likeTerms = mutableListOf<List<String>>()
        val itemRows = searchItemsCombinedFlow(
            query = applied.last(),
            searchFts = { fts++; flowOf(listOf(searchRow("A"))) },
            searchLike = { terms ->
                like++
                likeTerms += terms
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(1, fts)
        assertEquals(1, like)
        assertEquals(listOf(listOf("attention", "Jaehoon")), likeTerms)
        assertEquals(listOf("A"), itemRows.map { it.key })

        var noteCalls = 0
        val noteTerms = mutableListOf<List<String>>()
        val noteRows = noteSummariesForQueryFlow(
            query = applied.last(),
            allNotes = { error("unused") },
            searchNotes = { terms ->
                noteCalls++
                noteTerms += terms
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(1, noteCalls)
        assertEquals(listOf(listOf("attention", "Jaehoon")), noteTerms)
        assertEquals(listOf("N1"), noteRows.map { it.key })
    }
}
