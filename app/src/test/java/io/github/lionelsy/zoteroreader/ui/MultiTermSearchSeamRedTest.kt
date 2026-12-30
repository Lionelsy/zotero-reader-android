package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemSearchListRow
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Behaviour of the multi-term search seams: every word of a multi-word query reaches the search
 * source in one call, the peak number of rows retained while a search is running equals the final
 * hits, a failed lookup degrades to an empty list with one error tag, and the single-word,
 * empty-term and over-limit queries keep their existing behaviour.
 *
 * Only baseline symbols are used here, so the class compiles against the baseline. The multi-word
 * methods fail at run time on the baseline, which fans out one query per word, and pass once the
 * seams issue one combined call. The single-word, empty-term and over-limit methods are regression
 * guards that pass both before and after the fix.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MultiTermSearchSeamRedTest {

    private fun itemRow(key: String, title: String = key) = ItemListRow(
        key = key,
        itemType = "journalArticle",
        title = title,
        date = "2024",
        year = "2024",
        dateAdded = "2024"
    )

    private fun searchRow(key: String, creatorsJson: String = "[]") =
        ItemSearchListRow(item = itemRow(key), creatorsJson = creatorsJson)

    private fun note(key: String, preview: String = "") =
        NoteSummaryRow(key = key, previewText = preview)

    private fun failingFlow(): Flow<Nothing> = flow { throw IOException("boom") }

    @Test
    fun multiTermItemSearchRunsOneLikeCallInsteadOfOnePerWord() = runTest {
        var ftsCalls = 0
        var likeCalls = 0
        val rows = searchItemsCombinedFlow(
            query = "w1 w2 w3 w4 w5 w6 w7 w8",
            searchFts = {
                ftsCalls += 1
                flowOf(emptyList())
            },
            searchLike = {
                likeCalls += 1
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(1, ftsCalls)
        assertEquals(1, likeCalls)
        assertEquals(listOf(itemRow("A")), rows)
    }

    @Test
    fun multiTermNoteSearchRunsOneQueryInsteadOfOnePerWord() = runTest {
        var noteCalls = 0
        val rows = noteSummariesForQueryFlow(
            query = "alpha beta gamma delta",
            allNotes = { error("a non-empty query must search notes") },
            searchNotes = {
                noteCalls += 1
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(1, noteCalls)
        assertEquals(listOf(note("N1")), rows)
    }

    @Test
    fun multiTermItemSearchPeakRetainedRowsEqualsTheFinalHits() = runTest {
        var live = 0
        var peak = 0
        val rows = searchItemsCombinedFlow(
            query = "w1 w2 w3 w4 w5 w6 w7 w8",
            searchFts = { flowOf(emptyList()) },
            searchLike = {
                flow {
                    val retained = (1..200).map { searchRow("K$it") }
                    live += 200
                    if (live > peak) peak = live
                    try {
                        emit(retained)
                        awaitCancellation()
                    } finally {
                        live -= 200
                    }
                }
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(200, peak)
        assertEquals(200, rows.size)
    }

    @Test
    fun multiTermNoteSearchPeakRetainedNotesEqualsTheFinalHits() = runTest {
        var live = 0
        var peak = 0
        val rows = noteSummariesForQueryFlow(
            query = "t1 t2 t3 t4",
            allNotes = { error("a non-empty query must search notes") },
            searchNotes = {
                flow {
                    val retained = (1..150).map { note("N$it") }
                    live += 150
                    if (live > peak) peak = live
                    try {
                        emit(retained)
                        awaitCancellation()
                    } finally {
                        live -= 150
                    }
                }
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(150, peak)
        assertEquals(150, rows.size)
    }

    @Test
    fun multiTermItemLikeFailureDegradesToEmptyWithOneSearchLikeTag() = runTest {
        val likeErrors = mutableListOf<String>()
        val failedRows = searchItemsCombinedFlow(
            query = "alpha beta gamma",
            searchFts = { flowOf(emptyList()) },
            searchLike = { failingFlow() },
            onError = { tag, _ -> likeErrors += tag },
            onAuthorHits = { _, _ -> }
        ).first()
        assertTrue(failedRows.isEmpty())
        assertEquals(listOf("search_like"), likeErrors)

        val ftsErrors = mutableListOf<String>()
        val ftsFailedRows = searchItemsCombinedFlow(
            query = "alpha",
            searchFts = { failingFlow() },
            searchLike = { flowOf(listOf(searchRow("C"))) },
            onError = { tag, _ -> ftsErrors += tag },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals("the LIKE side still serves a failed FTS lookup", listOf("C"), ftsFailedRows.map { it.key })
        assertEquals(listOf("search_fts"), ftsErrors)
    }

    @Test
    fun multiTermNoteSearchFailureDegradesToEmptyWithOneFlowNoteSearchTag() = runTest {
        val errors = mutableListOf<String>()
        val rows = noteSummariesForQueryFlow(
            query = "alpha beta gamma",
            allNotes = { error("a non-empty query must search notes") },
            searchNotes = { failingFlow() },
            onError = { tag, _ -> errors += tag }
        ).first()
        assertTrue(rows.isEmpty())
        assertEquals(listOf("flow_note_search"), errors)
    }

    /**
     * Regression guard: passes on the baseline and must keep passing after the fix.
     */
    @Test
    fun singleWordSearchStillRunsOneLikeAndOneFts() = runTest {
        var ftsCalls = 0
        var likeCalls = 0
        val rows = searchItemsCombinedFlow(
            query = "alpha",
            searchFts = {
                ftsCalls += 1
                flowOf(listOf(searchRow("B")))
            },
            searchLike = {
                likeCalls += 1
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(1, ftsCalls)
        assertEquals(1, likeCalls)
        assertEquals(listOf(itemRow("B"), itemRow("A")), rows)
    }

    /**
     * Regression guard: passes on the baseline and must keep passing after the fix.
     */
    @Test
    fun emptyTermsRunNoLikeCallAndEmitEmpty() = runTest {
        var calls = 0
        val rows = likeRowsForTermsFlow(
            terms = emptyList(),
            searchLike = {
                calls += 1
                flowOf(emptyList<ItemSearchListRow>())
            },
            onError = { _, _ -> }
        ).first()
        assertTrue(rows.isEmpty())
        assertEquals(0, calls)
    }

    /**
     * Regression guard: passes on the baseline and must keep passing after the fix.
     */
    @Test
    fun overLimitQueriesRunNoSearchCallAndPublishNoAuthorHits() = runTest {
        val overLimitQueries = listOf(
            "a".repeat(LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH + 1),
            (1..(LibraryQueryHelpers.MAX_FTS_TOKENS + 1)).map { "w$it" }.joinToString(" ")
        )
        for (query in overLimitQueries) {
            var itemFtsCalls = 0
            var itemLikeCalls = 0
            var authorCalls = 0
            val itemRows = searchItemsCombinedFlow(
                query = query,
                searchFts = {
                    itemFtsCalls += 1
                    flowOf(listOf(searchRow("A")))
                },
                searchLike = {
                    itemLikeCalls += 1
                    flowOf(listOf(searchRow("A")))
                },
                onError = { _, _ -> },
                onAuthorHits = { _, _ -> authorCalls += 1 }
            ).first()
            assertTrue(itemRows.isEmpty())
            assertEquals(0, itemFtsCalls)
            assertEquals(0, itemLikeCalls)
            assertEquals(0, authorCalls)

            var allNotesCalls = 0
            var noteSearchCalls = 0
            val noteRows = noteSummariesForQueryFlow(
                query = query,
                allNotes = {
                    allNotesCalls += 1
                    flowOf(listOf(note("N1")))
                },
                searchNotes = {
                    noteSearchCalls += 1
                    flowOf(listOf(note("N1")))
                },
                onError = { _, _ -> }
            ).first()
            assertTrue(noteRows.isEmpty())
            assertEquals(0, allNotesCalls)
            assertEquals(0, noteSearchCalls)
        }
    }
}
