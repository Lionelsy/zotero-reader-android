package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemSearchListRow
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Behaviour of the multi-term search seams with the list-valued search callbacks: the seams hand
 * every query word to the search source in a single call (one word stays one call), notes tokens
 * are deduplicated case-insensitively in first-occurrence order, the combined search keeps FTS
 * hits first and appends LIKE-only hits deduplicated by key, hidden-author labels are computed
 * once over the merged unique keys, a token longer than the FTS limit skips FTS while still
 * sending every term once, and a note source that emits several times stays subscribed once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MultiTermSearchSeamTest {

    private fun itemRow(key: String, title: String = key) = ItemListRow(
        key = key,
        itemType = "journalArticle",
        title = title,
        date = "2024",
        year = "2024",
        dateAdded = "2024"
    )

    private fun searchRow(key: String, title: String = key, creatorsJson: String = "[]") =
        ItemSearchListRow(item = itemRow(key, title), creatorsJson = creatorsJson)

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
    fun likeRowsForTermsFlowSendsAllTermsInOneCallAndSingleWordAsOneCall() = runTest {
        val captured = mutableListOf<List<String>>()
        val multi = likeRowsForTermsFlow(
            terms = listOf("alpha", "beta"),
            searchLike = { terms ->
                captured += terms
                flowOf(listOf(searchRow("B")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(listOf(listOf("alpha", "beta")), captured)
        assertEquals(listOf(searchRow("B")), multi)

        val single = likeRowsForTermsFlow(
            terms = listOf("alpha"),
            searchLike = { terms ->
                captured += terms
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(listOf(listOf("alpha", "beta"), listOf("alpha")), captured)
        assertEquals(listOf(searchRow("A")), single)
    }

    @Test
    fun noteSummariesForQueryFlowSendsDedupedTokensInFirstOccurrenceOrder() = runTest {
        val captured = mutableListOf<List<String>>()
        val rows = noteSummariesForQueryFlow(
            query = "Alpha beta alpha",
            allNotes = { error("a non-empty query must search notes") },
            searchNotes = { terms ->
                captured += terms
                flowOf(listOf(note("N1")))
            },
            onError = { _, _ -> }
        ).first()
        assertEquals(listOf(listOf("Alpha", "beta")), captured)
        assertEquals(listOf(note("N1")), rows)
    }

    @Test
    fun combinedSearchKeepsFtsFirstThenLikeOnlyAndDeduplicatesByKey() = runTest {
        val captured = mutableListOf<List<String>>()
        var ftsCalls = 0
        val rows = searchItemsCombinedFlow(
            query = "alpha beta",
            searchFts = {
                ftsCalls += 1
                flowOf(listOf(searchRow("A"), searchRow("B", title = "FTS_B")))
            },
            searchLike = { terms ->
                captured += terms
                flowOf(listOf(searchRow("B", title = "LIKE_B"), searchRow("C")))
            },
            onError = { _, _ -> },
            onAuthorHits = { _, _ -> }
        ).first()
        assertEquals(1, ftsCalls)
        assertEquals(listOf(listOf("alpha", "beta")), captured)
        assertEquals(listOf("A", "B", "C"), rows.map { it.key })
        assertEquals("FTS_B", rows[1].title)
    }

    @Test
    fun combinedSearchComputesHiddenAuthorHitsOverMergedUniqueKeysOnce() = runTest {
        val json = hiddenAuthorJson()
        val captured = mutableListOf<List<String>>()
        val authorHits = mutableListOf<Pair<String, Map<String, String>>>()
        val rows = searchItemsCombinedFlow(
            query = "Jaehoon Lee",
            searchFts = { flowOf(listOf(searchRow("A", creatorsJson = json))) },
            searchLike = { terms ->
                captured += terms
                flowOf(
                    listOf(
                        searchRow("A", creatorsJson = json),
                        searchRow("B", creatorsJson = json)
                    )
                )
            },
            onError = { _, _ -> },
            onAuthorHits = { query, authors -> authorHits += query to authors }
        ).first()
        assertEquals(listOf(listOf("Jaehoon", "Lee")), captured)
        assertEquals(listOf("A", "B"), rows.map { it.key })
        assertEquals(
            listOf("Jaehoon Lee" to mapOf("A" to "Jaehoon Lee", "B" to "Jaehoon Lee")),
            authorHits
        )
    }

    @Test
    fun combinedSearchSkipsFtsForAnOverlongTokenButStillSendsEveryTermOnce() = runTest {
        val longToken = "a".repeat(70)
        val query = "short $longToken"
        val captured = mutableListOf<List<String>>()
        var ftsCalls = 0
        var likeCalls = 0
        val authorHits = mutableListOf<Pair<String, Map<String, String>>>()
        val rows = searchItemsCombinedFlow(
            query = query,
            searchFts = {
                ftsCalls += 1
                flowOf(listOf(searchRow("B")))
            },
            searchLike = { terms ->
                likeCalls += 1
                captured += terms
                flowOf(listOf(searchRow("A")))
            },
            onError = { _, _ -> },
            onAuthorHits = { queryText, authors -> authorHits += queryText to authors }
        ).first()
        assertEquals(0, ftsCalls)
        assertEquals(1, likeCalls)
        assertEquals(listOf(listOf("short", longToken)), captured)
        assertEquals(listOf(itemRow("A")), rows)
        assertEquals(listOf(query to emptyMap<String, String>()), authorHits)
    }

    @Test
    fun multiTermNoteSearchRepublishesEachSourceEmissionWithOneSubscription() = runTest {
        val source = MutableStateFlow(listOf(note("N1")))
        val captured = mutableListOf<List<String>>()
        val seen = mutableListOf<List<String>>()
        backgroundScope.launch {
            noteSummariesForQueryFlow(
                query = "alpha beta",
                allNotes = { error("a non-empty query must search notes") },
                searchNotes = { terms ->
                    captured += terms
                    source
                },
                onError = { _, _ -> }
            ).collect { rows -> seen += rows.map { it.key } }
        }
        runCurrent()
        assertEquals(listOf(listOf("alpha", "beta")), captured)
        assertEquals(listOf(listOf("N1")), seen)

        source.value = listOf(note("N2"))
        runCurrent()
        assertEquals(listOf(listOf("N1"), listOf("N2")), seen)
        assertEquals(listOf(listOf("alpha", "beta")), captured)
    }
}
