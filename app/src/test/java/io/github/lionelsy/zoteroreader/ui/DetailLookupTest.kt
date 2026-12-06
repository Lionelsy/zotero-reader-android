package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the detail lookup of the selected item (quality backlog `detail-settings-3`).
 *
 * The bug: the ViewModel exposed a nullable aggregate. `null` meant "the query is still running",
 * but also "the query answered: there is no such active item any more" (deleted or moved to the
 * trash by a sync) and "the query threw". The pane could only render one thing for `null`, so a
 * selection that would never arrive sat on "正在加载所选文献…" for good, with no way out on a
 * phone and no way to ask again.
 *
 * [detailLookups] is the flow behind the pane and [detailPlaceholder] decides which pane to show;
 * both are free of Android types. Room is replaced by flows the test answers by hand.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DetailLookupTest {

    private data class Row(val key: String)

    private class FakeQueries {
        /** Every key the core query was subscribed for, in order; a retry shows up as a second entry. */
        val coreAskedFor = mutableListOf<String>()
        val notesAskedFor = mutableListOf<String>()
        val coreFailures = mutableListOf<Throwable>()
        val notesFailures = mutableListOf<Throwable>()
        val lookupFailures = mutableListOf<Throwable>()
    }

    /** Wires [detailLookups] over hand-driven flows. The notes query answers an empty list unless given. */
    private fun FakeQueries.lookup(
        keys: Flow<String?>,
        core: (String) -> Flow<Row?>,
        notes: (String) -> Flow<List<String>> = { flowOf(emptyList()) }
    ): Flow<DetailLookup<Row, List<String>>> = keys.detailLookups(
        core = { key ->
            coreAskedFor += key
            core(key)
        },
        notes = { key ->
            notesAskedFor += key
            notes(key)
        },
        emptyNotes = { emptyList() },
        onCoreFailure = { coreFailures += it },
        onNotesFailure = { notesFailures += it },
        onLookupFailure = { lookupFailures += it }
    )

    @Test
    fun aSelectedKeyIsLoadingBeforeTheQueryAnswers_thenReadyWithBothParts() = runTest {
        val queries = FakeQueries()
        val key = MutableStateFlow<String?>("ITEM-A")
        val rows = MutableSharedFlow<Row?>()
        val notes = MutableSharedFlow<List<String>>()
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        backgroundScope.launch {
            queries.lookup(key, core = { rows }, notes = { notes }).collect { seen += it }
        }
        runCurrent()

        assertEquals("the selection is loading before Room has answered anything", listOf(DetailLookup.Loading("ITEM-A")), seen)
        assertEquals(listOf("ITEM-A"), queries.coreAskedFor)
        assertEquals(listOf("ITEM-A"), queries.notesAskedFor)

        rows.emit(Row("ITEM-A"))
        runCurrent()
        assertEquals("the core alone is not enough: the pane waits for both parts", listOf(DetailLookup.Loading("ITEM-A")), seen)

        notes.emit(listOf("NOTE-1"))
        runCurrent()
        assertEquals(
            DetailLookup.Ready("ITEM-A", Row("ITEM-A"), listOf("NOTE-1")),
            seen.last()
        )
    }

    @Test
    fun aLookupThatThrowsWhileItIsBuiltEndsAsFailed_andNeitherTheNextSelectionNorARetryIsStuck() = runTest {
        val queries = FakeQueries()
        val keys = MutableSharedFlow<String?>(replay = 1)
        val fault = IllegalStateException("the query could not even be built")
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        val core: (String) -> Flow<Row?> = { key ->
            if (key == "ITEM-A") throw fault else flowOf(Row(key))
        }
        backgroundScope.launch {
            queries.lookup(keys, core = core, notes = { flowOf(emptyList<String>()) }).collect { seen += it }
        }

        keys.emit("ITEM-A")
        runCurrent()
        assertEquals(
            "the pane must be able to leave the loading state for this key",
            listOf(DetailLookup.Loading("ITEM-A"), DetailLookup.Failed("ITEM-A")),
            seen
        )
        assertEquals(listOf(fault), queries.lookupFailures)

        // The flow of lookups is still alive: another selection is looked up as usual.
        seen.clear()
        keys.emit("ITEM-B")
        runCurrent()
        assertEquals(
            DetailLookup.Ready("ITEM-B", Row("ITEM-B"), emptyList<String>()),
            seen.last()
        )

        // ... and so is "重试" for the one that failed (the ViewModel re-emits the same key).
        seen.clear()
        keys.emit("ITEM-A")
        runCurrent()
        assertEquals(
            "a retry runs the lookup again, and reports its failure again",
            listOf(DetailLookup.Loading("ITEM-A"), DetailLookup.Failed("ITEM-A")),
            seen
        )
        assertEquals(2, queries.lookupFailures.size)
    }

    @Test
    fun anItemDeletedOrTrashedByASyncEndsAsMissing_notAsAnEndlessLoading() = runTest {
        val queries = FakeQueries()
        val key = MutableStateFlow<String?>("ITEM-A")
        val rows = MutableSharedFlow<Row?>()
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        backgroundScope.launch {
            queries.lookup(key, core = { rows }).collect { seen += it }
        }
        runCurrent()
        rows.emit(Row("ITEM-A"))
        runCurrent()
        assertEquals(DetailLookup.Ready("ITEM-A", Row("ITEM-A"), emptyList<String>()), seen.last())

        // Room re-queries after the sync wrote `deleted = 1` / `isTrashed = 1` and answers null.
        rows.emit(null)
        runCurrent()

        assertEquals(DetailLookup.Missing("ITEM-A"), seen.last())
        assertTrue("a query that answered is not a failure", queries.coreFailures.isEmpty())
    }

    @Test
    fun aFailedQueryEndsAsFailed_andTheFailureIsReported() = runTest {
        val queries = FakeQueries()
        val failure = IllegalStateException("database disk image is malformed")
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        backgroundScope.launch {
            queries
                .lookup(
                    keys = flowOf("ITEM-A"),
                    core = { flow<Row?> { throw failure } }
                )
                .collect { seen += it }
        }
        runCurrent()

        assertEquals(
            "the selection is loading first, then the failure is final",
            listOf(DetailLookup.Loading("ITEM-A"), DetailLookup.Failed("ITEM-A")),
            seen
        )
        assertEquals(listOf(failure), queries.coreFailures)
    }

    @Test
    fun aQueryThatBreaksWhileTheItemIsOnScreenEndsAsFailedToo() = runTest {
        val queries = FakeQueries()
        val failure = IllegalStateException("cursor window could not be allocated")
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        backgroundScope.launch {
            queries
                .lookup(
                    keys = flowOf("ITEM-A"),
                    // Answers once, then the subscription breaks.
                    core = { flow<Row?> { emit(Row("ITEM-A")); throw failure } }
                )
                .collect { seen += it }
        }
        runCurrent()

        assertEquals(
            listOf(
                DetailLookup.Loading("ITEM-A"),
                DetailLookup.Ready("ITEM-A", Row("ITEM-A"), emptyList<String>()),
                DetailLookup.Failed("ITEM-A")
            ),
            seen
        )
        assertEquals(listOf(failure), queries.coreFailures)
    }

    @Test
    fun aFailedNotesQueryOnlyLeavesTheNotesOut_theItemIsStillShown() = runTest {
        val queries = FakeQueries()
        val failure = IllegalStateException("notes query failed")
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        backgroundScope.launch {
            queries
                .lookup(
                    keys = flowOf("ITEM-A"),
                    core = { flowOf(Row("ITEM-A")) },
                    notes = { flow<List<String>> { throw failure } }
                )
                .collect { seen += it }
        }
        runCurrent()

        assertEquals(
            listOf(
                DetailLookup.Loading("ITEM-A"),
                DetailLookup.Ready("ITEM-A", Row("ITEM-A"), emptyList<String>())
            ),
            seen
        )
        assertEquals(listOf(failure), queries.notesFailures)
        assertTrue("the item itself was found, so this is not a failed lookup", queries.coreFailures.isEmpty())
    }

    @Test
    fun aNewSelectionStartsOver_nothingOfThePreviousSelectionIsShownForIt() = runTest {
        val queries = FakeQueries()
        val key = MutableStateFlow<String?>("ITEM-A")
        val rows = MutableSharedFlow<Row?>()
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        backgroundScope.launch {
            queries.lookup(key, core = { rows }).collect { seen += it }
        }
        runCurrent()
        rows.emit(Row("ITEM-A"))
        runCurrent()
        assertEquals(DetailLookup.Ready("ITEM-A", Row("ITEM-A"), emptyList<String>()), seen.last())

        key.value = "ITEM-B"
        runCurrent()

        assertEquals(
            "the new key is loading before its own query answers",
            DetailLookup.Loading("ITEM-B"),
            seen.last()
        )
        assertEquals("the previous key is no longer subscribed", listOf("ITEM-A", "ITEM-B"), queries.coreAskedFor)

        rows.emit(Row("ITEM-B"))
        runCurrent()
        assertEquals(DetailLookup.Ready("ITEM-B", Row("ITEM-B"), emptyList<String>()), seen.last())
    }

    @Test
    fun deselectingEndsTheLookup_aLateAnswerForTheOldItemSurfacesAsNothing() = runTest {
        val queries = FakeQueries()
        val key = MutableStateFlow<String?>("ITEM-A")
        val rows = MutableSharedFlow<Row?>()
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        backgroundScope.launch {
            queries.lookup(key, core = { rows }).collect { seen += it }
        }
        runCurrent()

        key.value = null
        runCurrent()
        assertEquals(DetailLookup.Missing(null), seen.last())

        val before = seen.toList()
        rows.emit(Row("ITEM-A"))
        runCurrent()
        assertEquals("nobody is subscribed to the deselected item any more", before, seen)
    }

    @Test
    fun retryRunsTheQueryForTheSameKeyAgain() = runTest {
        val queries = FakeQueries()
        val key = MutableStateFlow("ITEM-A")
        val retry = MutableStateFlow(0L)
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        backgroundScope.launch {
            queries
                .lookup(
                    keys = combine(key, retry) { selected, _ -> selected },
                    // Fails on the first attempt, answers on the second.
                    core = {
                        flow<Row?> {
                            if (queries.coreAskedFor.size == 1) throw IllegalStateException("first attempt")
                            emit(Row("ITEM-A"))
                        }
                    }
                )
                .collect { seen += it }
        }
        runCurrent()

        assertEquals(listOf(DetailLookup.Loading("ITEM-A"), DetailLookup.Failed("ITEM-A")), seen)
        assertEquals(listOf("ITEM-A"), queries.coreAskedFor)

        retry.value = 1L
        runCurrent()

        assertEquals("the same key is queried again", listOf("ITEM-A", "ITEM-A"), queries.coreAskedFor)
        assertEquals(
            "asking again goes back through loading and ends ready",
            listOf(
                DetailLookup.Loading("ITEM-A"),
                DetailLookup.Failed("ITEM-A"),
                DetailLookup.Loading("ITEM-A"),
                DetailLookup.Ready("ITEM-A", Row("ITEM-A"), emptyList<String>())
            ),
            seen
        )
    }

    @Test
    fun noSelectionIsMissing_andAsksNothing() = runTest {
        val queries = FakeQueries()
        val key = MutableStateFlow<String?>(null)
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        backgroundScope.launch {
            queries.lookup(key, core = { flowOf(Row("ITEM-A")) }).collect { seen += it }
        }
        runCurrent()

        assertEquals(listOf(DetailLookup.Missing(null)), seen)
        assertTrue("with nothing selected there is no key to query", queries.coreAskedFor.isEmpty())
        assertTrue(queries.notesAskedFor.isEmpty())

        key.value = "   "
        runCurrent()
        assertEquals(DetailLookup.Missing("   "), seen.last())
        assertTrue("a blank key is no selection either", queries.coreAskedFor.isEmpty())
    }

    @Test
    fun thePaneIsChosenByHowTheLookupEnded_forTheKeyStillSelected() {
        val row = Row("ITEM-A")
        val cases = listOf(
            // Nothing selected: the empty pane, whatever a leftover lookup says.
            Triple(null as String?, DetailLookup.Loading(null) as DetailLookup<Row, List<String>>, DetailPlaceholder.EMPTY),
            Triple(null, DetailLookup.Ready("ITEM-A", row, emptyList<String>()), DetailPlaceholder.EMPTY),
            Triple("   ", DetailLookup.Failed("   "), DetailPlaceholder.EMPTY),
            // Selected, query still running.
            Triple("ITEM-A", DetailLookup.Loading("ITEM-A"), DetailPlaceholder.LOADING),
            Triple("ITEM-A", DetailLookup.Loading(null), DetailPlaceholder.LOADING),
            // A lookup that answers for the previous key says nothing about this selection.
            Triple("ITEM-B", DetailLookup.Ready("ITEM-A", row, emptyList<String>()), DetailPlaceholder.LOADING),
            Triple("ITEM-B", DetailLookup.Missing("ITEM-A"), DetailPlaceholder.LOADING),
            Triple("ITEM-B", DetailLookup.Failed("ITEM-A"), DetailPlaceholder.LOADING),
            // The two ways a lookup can end without an aggregate.
            Triple("ITEM-A", DetailLookup.Missing("ITEM-A"), DetailPlaceholder.MISSING),
            Triple("ITEM-A", DetailLookup.Failed("ITEM-A"), DetailPlaceholder.FAILED)
        )

        for ((selectedKey, lookup, expected) in cases) {
            assertEquals(
                "selected=$selectedKey lookup=$lookup",
                expected,
                detailPlaceholder(selectedKey, lookup)
            )
        }
    }
}
