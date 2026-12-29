package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Behavioural tests for [coalesceDuringSync], the policy applied to the read-only
 * list/metadata projections so a sync batch does not republish (and re-derive) the same rows for
 * every Room invalidation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncProjectionCoalescingTest {

    @Test
    fun identicalRowsAreDroppedEvenWithoutSync() = runTest {
        val upstream = MutableSharedFlow<List<String>>(extraBufferCapacity = 8)
        val running = MutableStateFlow(false)
        val values = mutableListOf<List<String>>()
        backgroundScope.launch {
            upstream.coalesceDuringSync(running).collect { values += it }
        }
        runCurrent()

        upstream.tryEmit(listOf("a", "b"))
        runCurrent()
        upstream.tryEmit(listOf("a", "b"))
        runCurrent()
        assertEquals(listOf(listOf("a", "b")), values)

        upstream.tryEmit(listOf("a", "c"))
        runCurrent()
        assertEquals(listOf(listOf("a", "b"), listOf("a", "c")), values)
    }

    @Test
    fun syncBurstCollapsesToTheLatestProjection() = runTest {
        // A conflated source mirrors the Room projections: the latest snapshot is what matters,
        // and while the window delay holds the collector the intermediate values collapse there.
        val latest = MutableStateFlow(listOf(1))
        val running = MutableStateFlow(true)
        val values = mutableListOf<List<Int>>()
        backgroundScope.launch {
            latest.coalesceDuringSync(running).collect { values += it }
        }
        runCurrent()
        assertEquals("the first projection is forwarded at once", listOf(listOf(1)), values)

        listOf(2, 3, 4, 5).forEach { value ->
            latest.value = listOf(value)
            advanceTimeBy(50)
        }
        runCurrent()
        assertEquals("nothing inside the window is republished", 1, values.size)

        // The window ends by publishing only the newest projection, not four list rebuilds.
        advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf(listOf(1), listOf(5)), values)

        // After the sync flag drops, values pass through immediately. Switching from the
        // sampling branch re-subscribes to the source and replays the current projection once.
        running.value = false
        runCurrent()
        assertEquals(
            "resubscribing when sync ends replays the latest projection immediately",
            listOf(listOf(1), listOf(5), listOf(5)),
            values
        )
        latest.value = listOf(6)
        runCurrent()
        latest.value = listOf(7)
        runCurrent()
        assertEquals(
            listOf(listOf(1), listOf(5), listOf(5), listOf(6), listOf(7)),
            values
        )
    }
    /** Mirrors Room 2.6.1 CoroutinesRoom.createFlow: conflated observer, rendezvous results. */
    private class RoomLikeProjection(val label: String = "") {
        private val invalidations = Channel<Unit>(Channel.CONFLATED)
        var queries: Int = 0
            private set
        var cancellations: Int = 0
            private set
        val flow: Flow<Int> = kotlinx.coroutines.flow.flow {
            coroutineScope {
                val observerChannel = Channel<Unit>(Channel.CONFLATED)
                observerChannel.trySend(Unit)
                val bridge = launch {
                    for (signal in invalidations) observerChannel.trySend(Unit)
                }
                val resultChannel = Channel<Int>()
                launch {
                    for (signal in observerChannel) {
                        queries++
                        resultChannel.send(queries)
                    }
                }
                try {
                    emitAll(resultChannel)
                } finally {
                    bridge.cancel()
                    cancellations++
                }
            }
        }
        fun invalidate() {
            invalidations.trySend(Unit)
        }
    }
    @Test
    fun daoProjectionFlow_forwardsEachInvalidationImmediatelyWhenSyncIsNotRunning() = runTest {
        val running = MutableStateFlow(false)
        val room = RoomLikeProjection()
        val values = mutableListOf<Int>()
        backgroundScope.launch {
            flowOf(Unit).daoProjectionFlow(running) { room.flow }.collect { values += it }
        }
        runCurrent()
        assertEquals(listOf(1), values)
        assertEquals(1, room.queries)
        room.invalidate()
        runCurrent()
        assertEquals("without a sync every invalidation queries and passes through at once", 2, room.queries)
        assertEquals(listOf(1, 2), values)
        room.invalidate()
        runCurrent()
        assertEquals(3, room.queries)
        assertEquals(listOf(1, 2, 3), values)
    }
    @Test
    fun daoProjectionFlow_replaysLatestSnapshotImmediatelyWhenSyncEnds() = runTest {
        val latest = MutableStateFlow(listOf(1))
        val running = MutableStateFlow(true)
        val values = mutableListOf<List<Int>>()
        backgroundScope.launch {
            flowOf(Unit).daoProjectionFlow(running) { latest }.collect { values += it }
        }
        runCurrent()
        assertEquals(listOf(listOf(1)), values)
        listOf(2, 3, 4, 5).forEach { value ->
            latest.value = listOf(value)
            advanceTimeBy(50)
        }
        runCurrent()
        assertEquals("nothing inside the window is republished", 1, values.size)
        advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf(listOf(1), listOf(5)), values)
        running.value = false
        runCurrent()
        assertEquals(
            "when the sync ends the latest snapshot is replayed immediately without advancing time",
            listOf(listOf(1), listOf(5), listOf(5)),
            values
        )
        latest.value = listOf(6)
        runCurrent()
        latest.value = listOf(7)
        runCurrent()
        assertEquals(listOf(listOf(1), listOf(5), listOf(5), listOf(6), listOf(7)), values)
    }
    @Test
    fun daoProjectionFlow_switchesToNewDaoAndCancelsTheOldFlow() = runTest {
        val running = MutableStateFlow(false)
        val daoA = RoomLikeProjection("A")
        val daoB = RoomLikeProjection("B")
        val slot = MutableStateFlow<RoomLikeProjection?>(daoA)
        val values = mutableListOf<String>()
        backgroundScope.launch {
            slot.daoProjectionFlow(running) { dao ->
                dao.flow.map { value -> "${dao.label}:$value" }
            }.collect { values += it }
        }
        runCurrent()
        assertEquals(listOf("A:1"), values)
        assertEquals(1, daoA.queries)
        assertEquals(0, daoA.cancellations)
        slot.value = null
        runCurrent()
        assertEquals("a null slot emits nothing and keeps the current source", listOf("A:1"), values)
        assertEquals(0, daoA.cancellations)
        slot.value = daoB
        runCurrent()
        assertEquals("switching the DAO cancels the old flow and subscribes the new one", listOf("A:1", "B:1"), values)
        assertEquals(1, daoA.cancellations)
        assertEquals(1, daoB.queries)
        daoA.invalidate()
        runCurrent()
        assertEquals("invalidations of the replaced DAO no longer run queries", 1, daoA.queries)
        daoB.invalidate()
        runCurrent()
        assertEquals(listOf("A:1", "B:1", "B:2"), values)
        assertEquals(2, daoB.queries)
    }
    @Test
    fun coalescedNoteSources_backpressuresEveryTokenQueryBeforeCombine() = runTest {
        val running = MutableStateFlow(true)
        val alpha = RoomLikeProjection("alpha")
        val beta = RoomLikeProjection("beta")
        val allNotesCalls = mutableListOf<String>()
        val sources = coalescedNoteSources(
            allNotes = {
                allNotesCalls += "all"
                error("multi-token query must not read allNotes")
            },
            searchNotes = { pattern ->
                when (pattern) {
                    LibraryQueryHelpers.buildLikePattern("alpha") ->
                        alpha.flow.map { n -> listOf(NoteSummaryRow(key = "N$n")) }
                    LibraryQueryHelpers.buildLikePattern("beta") ->
                        beta.flow.map { n -> listOf(NoteSummaryRow(key = "N$n")) }
                    else -> error("unexpected pattern $pattern")
                }
            },
            syncRunning = running
        )
        val seen = mutableListOf<List<String>>()
        backgroundScope.launch {
            noteSummariesForQueryFlow(
                query = "alpha beta",
                allNotes = sources.allNotes,
                searchNotes = sources.searchNotes,
                onError = { tag, e -> error("unexpected $tag: $e") }
            ).collect { rows -> seen += rows.map { it.key } }
        }
        runCurrent()
        assertEquals(listOf(listOf("N1")), seen)
        assertEquals(1, alpha.queries)
        assertEquals(1, beta.queries)
        assertEquals(emptyList<String>(), allNotesCalls)
        repeat(20) {
            alpha.invalidate()
            beta.invalidate()
            runCurrent()
            advanceTimeBy(20)
        }
        runCurrent()
        assertEquals("twenty invalidations run at most one extra query per token", 2, alpha.queries)
        assertEquals(2, beta.queries)
        assertEquals("nothing inside the window is forwarded", listOf(listOf("N1")), seen)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(3, alpha.queries)
        assertEquals(3, beta.queries)
        assertEquals("every token advanced before the intersection", listOf("N2"), seen.last())
        running.value = false
        runCurrent()
        assertEquals(4, alpha.queries)
        assertEquals(4, beta.queries)
        assertEquals(listOf("N4"), seen.last())
        alpha.invalidate()
        beta.invalidate()
        runCurrent()
        assertEquals(5, alpha.queries)
        assertEquals(5, beta.queries)
        assertEquals(listOf("N5"), seen.last())
    }
    @Test
    fun coalescedNoteSources_coalescesTheUnfilteredNotesSource() = runTest {
        val running = MutableStateFlow(true)
        val all = RoomLikeProjection("all")
        val sources = coalescedNoteSources(
            allNotes = { all.flow.map { n -> listOf(NoteSummaryRow(key = "N$n")) } },
            searchNotes = { error("empty query must not search") },
            syncRunning = running
        )
        val seen = mutableListOf<List<String>>()
        backgroundScope.launch {
            noteSummariesForQueryFlow("", sources.allNotes, sources.searchNotes, { tag, e -> error("$tag: $e") })
                .collect { rows -> seen += rows.map { it.key } }
        }
        runCurrent()
        assertEquals(listOf(listOf("N1")), seen)
        assertEquals(1, all.queries)
        repeat(20) {
            all.invalidate()
            runCurrent()
            advanceTimeBy(20)
        }
        runCurrent()
        assertEquals("twenty invalidations run at most one extra query", 2, all.queries)
        assertEquals(listOf(listOf("N1")), seen)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(3, all.queries)
        assertEquals(listOf(listOf("N1"), listOf("N2")), seen)
        running.value = false
        runCurrent()
        assertEquals(4, all.queries)
        assertEquals(listOf(listOf("N1"), listOf("N2"), listOf("N4")), seen)
        all.invalidate()
        runCurrent()
        assertEquals(5, all.queries)
        assertEquals(listOf(listOf("N1"), listOf("N2"), listOf("N4"), listOf("N5")), seen)
    }
}
