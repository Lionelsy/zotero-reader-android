package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemSearchListRow
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.db.SearchQueryClassification
import io.github.lionelsy.zoteroreader.ui.list.Preordered
import io.github.lionelsy.zoteroreader.ui.list.RowsSnapshot
import io.github.lionelsy.zoteroreader.ui.list.applySearchDebounce
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the search seams at the shared limit: over-limit queries run no SQL and publish no
 * author hits, valid boundaries keep the existing queries, and a long single token goes LIKE-only
 * so a 64-char FTS prefix never produces a false hit.
 *
 * red-newapi: references the shared classifier (`LibraryQueryHelpers.classifySearchQuery` /
 * `SearchQueryClassification`) and `LibraryQueryHelpers.ftsMatchQueryTruncatesTokens` introduced
 * by H3-08; the baseline has none of them, so this class is expected to fail compilation until
 * the frozen API lands.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchLimitQuerySeamsTest {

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

    private fun ftsRow(key: String) = searchRow(key)

    private fun likeRow(key: String) = searchRow(key)

    private fun note(key: String, preview: String = "") =
        NoteSummaryRow(key = key, previewText = preview)

    private fun hiddenAuthorJson(): String = """
        [
          {"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"},
          {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"},
          {"creatorType": "author", "firstName": "Jaehoon", "lastName": "Lee"}
        ]
    """.trimIndent()

    @Test
    fun itemSearchOverLimitCharsAndTermsRunZeroQueries() = runTest {
        val q1 = "a".repeat(201)
        val q2 = (1..33).map { "w$it" }.joinToString(" ")
        val q3 = (1..33).map { "w$it".padEnd(20, 'x') }.joinToString(" ")
        listOf(q1, q2, q3).forEach { query ->
            var ftsCalls = 0
            var likeCalls = 0
            var authorCalls = 0
            val rows = searchItemsCombinedFlow(
                query = query,
                searchFts = {
                    ftsCalls += 1
                    flowOf(listOf(searchRow("A")))
                },
                searchLike = {
                    likeCalls += 1
                    flowOf(listOf(searchRow("A")))
                },
                onError = { _, _ -> },
                onAuthorHits = { _, _ -> authorCalls += 1 }
            ).first()
            assertTrue("an over-limit query must return no rows", rows.isEmpty())
            assertEquals("FTS must not run for an over-limit query", 0, ftsCalls)
            assertEquals("LIKE must not run for an over-limit query", 0, likeCalls)
            assertEquals("author hits must not be published for an over-limit query", 0, authorCalls)
        }
    }

    @Test
    fun noteSearchOverLimitCharsAndTermsRunZeroQueries() = runTest {
        val q1 = "a".repeat(201)
        val q2 = (1..33).map { "w$it" }.joinToString(" ")
        val q3 = (1..33).map { "w$it".padEnd(20, 'x') }.joinToString(" ")
        listOf(q1, q2, q3).forEach { query ->
            var allNotesCalls = 0
            var searchNotesCalls = 0
            val notes = noteSummariesForQueryFlow(
                query = query,
                allNotes = {
                    allNotesCalls += 1
                    flowOf(listOf(note("N1")))
                },
                searchNotes = {
                    searchNotesCalls += 1
                    flowOf(listOf(note("N1")))
                },
                onError = { _, _ -> }
            ).first()
            assertTrue("an over-limit query must return no notes", notes.isEmpty())
            assertEquals("allNotes must not run for an over-limit query", 0, allNotesCalls)
            assertEquals("searchNotes must not run for an over-limit query", 0, searchNotesCalls)
        }
    }

    @Test
    fun noteBlankQueryStillReturnsAllNotes() = runTest {
        var allNotesCalls = 0
        var searchNotesCalls = 0
        val notes = noteSummariesForQueryFlow(
            query = "   ",
            allNotes = {
                allNotesCalls += 1
                flowOf(listOf(note("N")))
            },
            searchNotes = {
                searchNotesCalls += 1
                flowOf(listOf(note("N")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(listOf(note("N")), notes)
        assertEquals("a whitespace-only query is Empty and still returns all notes", 1, allNotesCalls)
        assertEquals("an Empty query must not search notes", 0, searchNotesCalls)
    }

    @Test
    fun scopedSearchOverLimitSkipsSearchAndViewRows() = runTest {
        val overLimitChars = "a".repeat(201)
        val overLimitTerms = (1..33).map { "w$it" }.joinToString(" ")
        val filters = listOf(
            NavigationFilter.Collection("C1", "Reading"),
            NavigationFilter.Tag("ml"),
            NavigationFilter.Unread,
            NavigationFilter.AllItems
        )
        for (filter in filters) {
            for (query in listOf(overLimitChars, overLimitTerms)) {
                var searchCalls = 0
                var viewCalls = 0
                val snapshot = scopedSearchRowsFlow(
                    filter = filter,
                    query = query,
                    searchItems = {
                        searchCalls += 1
                        flowOf(listOf(itemRow("A")))
                    },
                    viewRows = { _, _ ->
                        viewCalls += 1
                        flowOf(RowsSnapshot(listOf(itemRow("A")), Preordered.DATE_ADDED_DESC))
                    }
                ).first()
                assertEquals(
                    "an over-limit scoped search must emit the empty preorder-less snapshot for $filter",
                    RowsSnapshot(emptyList(), Preordered.NONE),
                    snapshot
                )
                assertEquals("searchItems must not run for $filter", 0, searchCalls)
                assertEquals("viewRows must not run for $filter", 0, viewCalls)
            }
        }
    }

    @Test
    fun validBoundariesRunExpectedQueries() = runTest {
        val words32 = (1..32).map { "w$it" }.joinToString(" ")

        var itemFts32 = 0
        var itemLike32 = 0
        val itemLikeTerms32 = mutableListOf<List<String>>()
        val itemRows32 = searchItemsCombinedFlow(
            query = words32,
            searchFts = {
                itemFts32 += 1
                flowOf(listOf(searchRow("A")))
            },
            searchLike = { terms ->
                itemLike32 += 1
                itemLikeTerms32 += terms
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(1, itemFts32)
        assertEquals(1, itemLike32)
        assertEquals(listOf((1..32).map { "w$it" }), itemLikeTerms32)
        assertEquals(listOf(itemRow("A")), itemRows32)

        var noteCalls32 = 0
        val noteTerms32 = mutableListOf<List<String>>()
        val noteRows32 = noteSummariesForQueryFlow(
            query = words32,
            allNotes = { error("a non-empty query must search notes") },
            searchNotes = { terms ->
                noteCalls32 += 1
                noteTerms32 += terms
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(1, noteCalls32)
        assertEquals(listOf((1..32).map { "w$it" }), noteTerms32)
        assertEquals(listOf(note("N1")), noteRows32)

        val overLimitInputs = listOf(
            (1..33).map { "w$it" }.joinToString(" "),
            (1..33).map { "w$it".padEnd(20, 'x') }.joinToString(" ")
        )
        overLimitInputs.forEach { query ->
            var itemFts = 0
            var itemLike = 0
            var itemAuthors = 0
            val itemRows = searchItemsCombinedFlow(
                query = query,
                searchFts = {
                    itemFts += 1
                    flowOf(listOf(searchRow("A")))
                },
                searchLike = {
                    itemLike += 1
                    flowOf(listOf(searchRow("A")))
                },
                onError = { _, _ -> },
                onAuthorHits = { _, _ -> itemAuthors += 1 }
            ).first()
            assertTrue(itemRows.isEmpty())
            assertEquals(0, itemFts)
            assertEquals(0, itemLike)
            assertEquals(0, itemAuthors)

            var noteAll = 0
            var noteSearch = 0
            val noteRows = noteSummariesForQueryFlow(
                query = query,
                allNotes = {
                    noteAll += 1
                    flowOf(listOf(note("N1")))
                },
                searchNotes = {
                    noteSearch += 1
                    flowOf(listOf(note("N1")))
                },
                onError = { _, _ -> }
            ).first()
            assertTrue(noteRows.isEmpty())
            assertEquals(0, noteAll)
            assertEquals(0, noteSearch)
        }

        val q = "a".repeat(200)
        var itemFts200 = 0
        var itemLike200 = 0
        val itemLikePatterns = mutableListOf<List<String>>()
        val itemRows200 = searchItemsCombinedFlow(
            query = q,
            searchFts = {
                itemFts200 += 1
                flowOf(listOf(searchRow("B")))
            },
            searchLike = { terms ->
                itemLike200 += 1
                itemLikePatterns += terms
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals("a 200-char single token must not reach FTS (64-char prefix cap)", 0, itemFts200)
        assertEquals(1, itemLike200)
        assertEquals(listOf(listOf(q)), itemLikePatterns)
        assertEquals(listOf(itemRow("A")), itemRows200)

        var noteCalls200 = 0
        val notePatterns200 = mutableListOf<List<String>>()
        val noteRows200 = noteSummariesForQueryFlow(
            query = q,
            allNotes = { error("a non-empty query must search notes") },
            searchNotes = { terms ->
                noteCalls200 += 1
                notePatterns200 += terms
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(1, noteCalls200)
        assertEquals(listOf(listOf(q)), notePatterns200)
        assertEquals(listOf(note("N1")), noteRows200)
    }

    @Test
    fun validLongTokenUsesLikeOnlyAndNeverEmitsTruncatedFtsPrefixHits() = runTest {
        assertFalse(LibraryQueryHelpers.ftsMatchQueryTruncatesTokens("a".repeat(64)))
        assertTrue(LibraryQueryHelpers.ftsMatchQueryTruncatesTokens("a".repeat(65)))
        assertFalse(LibraryQueryHelpers.ftsMatchQueryTruncatesTokens("a-".repeat(50)))

        listOf("a".repeat(65), "a".repeat(70)).forEach { q ->
            var ftsCalls = 0
            var likeCalls = 0
            var authorCalls = 0
            val patterns = mutableListOf<List<String>>()
            val hits = mutableListOf<Pair<String, Map<String, String>>>()
            val rows = searchItemsCombinedFlow(
                query = q,
                searchFts = {
                    ftsCalls += 1
                    flowOf(listOf(ftsRow("B")))
                },
                searchLike = { terms ->
                    likeCalls += 1
                    patterns += terms
                    flowOf(listOf(likeRow("A")))
                },
                onError = { _, _ -> },
                onAuthorHits = { query, authors ->
                    authorCalls += 1
                    hits += query to authors
                }
            ).first()
            assertEquals("a token over 64 chars must not call searchFts", 0, ftsCalls)
            assertEquals(1, likeCalls)
            assertEquals(listOf(listOf(q)), patterns)
            assertEquals(1, authorCalls)
            assertEquals(listOf(q to emptyMap<String, String>()), hits)
            assertEquals(listOf(itemRow("A")), rows)
        }

        val mixed = "short " + "a".repeat(70)
        var mixedFtsCalls = 0
        var mixedLikeCalls = 0
        val mixedLikeTerms = mutableListOf<List<String>>()
        searchItemsCombinedFlow(
            query = mixed,
            searchFts = {
                mixedFtsCalls += 1
                flowOf(listOf(ftsRow("B")))
            },
            searchLike = { terms ->
                mixedLikeCalls += 1
                mixedLikeTerms += terms
                flowOf(listOf(likeRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals("one >64-char token in a multi-word query drops FTS", 0, mixedFtsCalls)
        assertEquals(1, mixedLikeCalls)
        assertEquals(listOf(listOf("short", "a".repeat(70))), mixedLikeTerms)

        val q64 = "a".repeat(64)
        var fts64 = 0
        var like64 = 0
        val rows64 = searchItemsCombinedFlow(
            query = q64,
            searchFts = {
                fts64 += 1
                flowOf(listOf(ftsRow("B")))
            },
            searchLike = {
                like64 += 1
                flowOf(listOf(likeRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(1, fts64)
        assertEquals(1, like64)
        assertEquals(listOf(itemRow("B"), itemRow("A")), rows64)

        val q200 = "a".repeat(200)
        var fts200 = 0
        var like200 = 0
        searchItemsCombinedFlow(
            query = q200,
            searchFts = {
                fts200 += 1
                flowOf(listOf(ftsRow("B")))
            },
            searchLike = {
                like200 += 1
                flowOf(listOf(likeRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(0, fts200)
        assertEquals(1, like200)

        val qHyphen = "a-".repeat(50)
        var hyphenFtsCalls = 0
        var hyphenLikeCalls = 0
        var hyphenAuthorCalls = 0
        val hyphenQueries = mutableListOf<String>()
        val hyphenHits = mutableListOf<Pair<String, Map<String, String>>>()
        val hyphenRows = searchItemsCombinedFlow(
            query = qHyphen,
            searchFts = { ftsQuery ->
                hyphenFtsCalls += 1
                hyphenQueries += ftsQuery
                flowOf(listOf(ftsRow("K_FTS")))
            },
            searchLike = {
                hyphenLikeCalls += 1
                flowOf(listOf(likeRow("K_LIKE")))
            },
            onError = { _, _ -> },
            onAuthorHits = { query, authors ->
                hyphenAuthorCalls += 1
                hyphenHits += query to authors
            }
        ).first()
        assertEquals("a punctuated long word keeps FTS: every FTS sub-token is <= 64 chars", 1, hyphenFtsCalls)
        assertTrue(hyphenQueries.single().isNotBlank())
        assertEquals(LibraryQueryHelpers.buildFtsMatchQuery(qHyphen), hyphenQueries.single())
        assertEquals("a*", hyphenQueries.single())
        assertEquals(1, hyphenLikeCalls)
        assertEquals(1, hyphenAuthorCalls)
        assertEquals(listOf(qHyphen to emptyMap<String, String>()), hyphenHits)
        assertEquals(listOf("K_FTS", "K_LIKE"), hyphenRows.map { it.key })
    }

    @Test
    fun fullDebounceChainKeepsTailEditsAndRecovers() = runTest {
        val source = MutableStateFlow("")
        val applied = mutableListOf<String>()
        backgroundScope.launch {
            source.applySearchDebounce(250L).collect { applied += it }
        }
        runCurrent()
        assertEquals(listOf(""), applied)

        val prefix = "a".repeat(200)
        assertTrue(
            "the 200-char prefix itself is within the limit",
            LibraryQueryHelpers.classifySearchQuery(prefix) is SearchQueryClassification.Valid
        )

        source.value = prefix + " foo"
        advanceTimeBy(250)
        runCurrent()
        source.value = prefix + " bar"
        advanceTimeBy(250)
        runCurrent()
        assertEquals(
            "edits after character 200 must both reach the collector intact",
            listOf(prefix + " foo", prefix + " bar"),
            applied.drop(1)
        )
        assertTrue(
            LibraryQueryHelpers.classifySearchQuery(prefix + " foo") is SearchQueryClassification.OverLimitChars
        )
        assertTrue(
            LibraryQueryHelpers.classifySearchQuery(prefix + " bar") is SearchQueryClassification.OverLimitChars
        )

        val longOverLimit = (1..33).map { "w$it".padEnd(20, 'x') }.joinToString(" ")
        assertEquals(692, longOverLimit.length)
        source.value = longOverLimit
        advanceTimeBy(250)
        runCurrent()
        assertEquals(longOverLimit, applied.last())
        assertTrue(
            LibraryQueryHelpers.classifySearchQuery(longOverLimit) is SearchQueryClassification.OverLimitChars
        )

        var overFts = 0
        var overLike = 0
        var overAuthors = 0
        val overItemRows = searchItemsCombinedFlow(
            query = longOverLimit,
            searchFts = {
                overFts += 1
                flowOf(listOf(searchRow("A")))
            },
            searchLike = {
                overLike += 1
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> overAuthors += 1 }
        ).first()
        assertTrue(overItemRows.isEmpty())
        assertEquals(0, overFts)
        assertEquals(0, overLike)
        assertEquals(0, overAuthors)

        var overAllNotes = 0
        var overNoteSearch = 0
        val overNoteRows = noteSummariesForQueryFlow(
            query = longOverLimit,
            allNotes = {
                overAllNotes += 1
                flowOf(listOf(note("N1")))
            },
            searchNotes = {
                overNoteSearch += 1
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertTrue(overNoteRows.isEmpty())
        assertEquals(0, overAllNotes)
        assertEquals(0, overNoteSearch)

        source.value = "attention Jaehoon"
        advanceTimeBy(250)
        runCurrent()
        assertEquals("attention Jaehoon", applied.last())
        assertTrue(
            LibraryQueryHelpers.classifySearchQuery("attention Jaehoon") is SearchQueryClassification.Valid
        )

        var recoverFts = 0
        var recoverLike = 0
        val recoverLikeTerms = mutableListOf<List<String>>()
        val recoverItemRows = searchItemsCombinedFlow(
            query = "attention Jaehoon",
            searchFts = {
                recoverFts += 1
                flowOf(listOf(searchRow("A")))
            },
            searchLike = { terms ->
                recoverLike += 1
                recoverLikeTerms += terms
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(1, recoverFts)
        assertEquals(1, recoverLike)
        assertEquals(listOf(listOf("attention", "Jaehoon")), recoverLikeTerms)
        assertEquals(listOf(itemRow("A")), recoverItemRows)

        var recoverNotes = 0
        val recoverNoteTerms = mutableListOf<List<String>>()
        val recoverNoteRows = noteSummariesForQueryFlow(
            query = "attention Jaehoon",
            allNotes = { error("a non-empty query must search notes") },
            searchNotes = { terms ->
                recoverNotes += 1
                recoverNoteTerms += terms
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(1, recoverNotes)
        assertEquals(listOf(listOf("attention", "Jaehoon")), recoverNoteTerms)
        assertEquals(listOf(note("N1")), recoverNoteRows)
    }

    @Test
    fun matchedAuthorsPublishOnlyForValidQueries() = runTest {
        val overLimitInputs = listOf(
            "a".repeat(201),
            (1..33).map { "w$it" }.joinToString(" ")
        )
        overLimitInputs.forEach { query ->
            var authorCalls = 0
            val rows = searchItemsCombinedFlow(
                query = query,
                searchFts = { flowOf(listOf(searchRow("A", hiddenAuthorJson()))) },
                searchLike = { flowOf(listOf(searchRow("A", hiddenAuthorJson()))) },
                onError = { _, _ -> },
                onAuthorHits = { _, _ -> authorCalls += 1 }
            ).first()
            assertTrue(rows.isEmpty())
            assertEquals("over-limit queries must publish no author hits", 0, authorCalls)
        }

        val validHits = mutableListOf<Pair<String, Map<String, String>>>()
        val rows = searchItemsCombinedFlow(
            query = "Jaehoon",
            searchFts = { flowOf(listOf(searchRow("A", hiddenAuthorJson()))) },
            searchLike = { flowOf(listOf(searchRow("A", hiddenAuthorJson()))) },
            onError = { _, _ -> },
            onAuthorHits = { query, authors -> validHits += query to authors }
        ).first()
        assertEquals(listOf(itemRow("A")), rows)
        assertEquals(listOf("Jaehoon" to mapOf("A" to "Jaehoon Lee")), validHits)
    }
}
