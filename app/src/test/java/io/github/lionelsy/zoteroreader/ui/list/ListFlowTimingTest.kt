package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.ui.daoProjectionFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ListFlowTimingTest {

    @Test
    fun applySearchDebounce_initialAndClearedQueryAreImmediate_typingWaits250ms() = runTest {
        val source = MutableStateFlow("")
        val values = mutableListOf<String>()
        backgroundScope.launch {
            source.applySearchDebounce(250L).collect { values += it }
        }

        // First value must not wait for the debounce window.
        runCurrent()
        assertEquals(listOf(""), values)

        source.value = "a"
        advanceTimeBy(249)
        assertEquals(listOf(""), values)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("", "a"), values)

        // Intermediate keystrokes are replaced; only the latest survives the window.
        advanceTimeBy(100)
        source.value = "ab"
        advanceTimeBy(100)
        source.value = "abc"
        advanceTimeBy(250)
        runCurrent()
        assertEquals(listOf("", "a", "abc"), values)

        // Clearing the query is immediate again.
        source.value = ""
        runCurrent()
        assertEquals(listOf("", "a", "abc", ""), values)
    }

    @Test
    fun applySearchDebounce_trimsCapsAndDropsConsecutiveDuplicates() = runTest {
        val source = MutableStateFlow("")
        val values = mutableListOf<String>()
        backgroundScope.launch {
            source.applySearchDebounce(250L).collect { values += it }
        }
        runCurrent()
        assertEquals(listOf(""), values)

        source.value = "  hello  "
        advanceTimeBy(250)
        runCurrent()
        assertEquals(listOf("", "hello"), values)

        // Same mapped value: distinctUntilChanged swallows it, no re-query.
        source.value = "hello"
        advanceTimeBy(250)
        runCurrent()
        assertEquals(listOf("", "hello"), values)

        // Blank input collapses to the immediate empty query.
        source.value = "   "
        runCurrent()
        assertEquals(listOf("", "hello", ""), values)

        // 200-character cap is applied before the query reaches FTS/LIKE.
        source.value = "x".repeat(SEARCH_MAX_CHARS + 100)
        advanceTimeBy(250)
        runCurrent()
        assertEquals("x".repeat(SEARCH_MAX_CHARS + 100), values.last())
        assertEquals(4, values.size)
    }

    @Test
    fun sampleWhileRunning_forwardsFirstValueAtOnceThenAtMostOnePerWindow() = runTest {
        val running = MutableStateFlow(true)
        val source = MutableStateFlow(1)
        val values = mutableListOf<Int>()
        backgroundScope.launch {
            source.sampleWhileRunning(running, 500L).collect { values += it }
        }
        runCurrent()
        assertEquals("the first value is forwarded without waiting for a tick", listOf(1), values)

        source.value = 2
        advanceTimeBy(100)
        source.value = 3
        advanceTimeBy(100)
        source.value = 4
        runCurrent()
        assertEquals("values arriving inside the window are not forwarded yet", listOf(1), values)

        advanceTimeBy(300)
        runCurrent()
        assertEquals("the window ends by forwarding only the newest value", listOf(1, 4), values)

        // Once the sync is over, every value passes through immediately.
        running.value = false
        runCurrent()
        source.value = 5
        runCurrent()
        assertEquals(5, values.last())
        source.value = 6
        runCurrent()
        assertEquals(6, values.last())
    }

    @Test
    fun sampleWhileRunning_backpressuresRoomLikeFlowSoBurstsCollapseIntoFewQueries() = runTest {
        val running = MutableStateFlow(true)
        val invalidations = Channel<Unit>(Channel.CONFLATED)
        var queries = 0
        // Mirrors Room 2.6.1 CoroutinesRoom.createFlow: a query coroutine reads a conflated
        // observer channel and hands each result through a rendezvous result channel, while table
        // invalidations enter a conflated channel bridged to the observer.
        val roomLike = flow {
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
                }
            }
        }
        val values = mutableListOf<Int>()
        backgroundScope.launch {
            roomLike.sampleWhileRunning(running, 500L).collect { values += it }
        }
        runCurrent()
        assertEquals(listOf(1), values)
        assertEquals(1, queries)

        // Twenty table invalidations inside a single 500 ms window: the first runs one query that
        // parks on the rendezvous send; the rest collapse into the conflated channels, so only one
        // more query runs rather than one per invalidation (the old sample() ran all 21).
        repeat(20) {
            invalidations.trySend(Unit)
            runCurrent()
            advanceTimeBy(20)
        }
        runCurrent()
        assertEquals("twenty invalidations must not run a query each", 2, queries)
        assertEquals("and they must not be forwarded one by one", listOf(1), values)

        advanceTimeBy(100)
        runCurrent()
        assertEquals(
            "the window ends by delivering the parked result and querying the one collapsed signal",
            3,
            queries
        )
        assertEquals(listOf(1, 2), values)

        // Sync ends: the upstream is re-subscribed and queries a fresh snapshot immediately.
        running.value = false
        runCurrent()
        assertEquals("a fresh snapshot reaches the collector as soon as the sync ends", 4, queries)
        assertEquals(4, values.last())
        invalidations.trySend(Unit)
        runCurrent()
        assertEquals("after the sync ends every invalidation queries and passes through", 5, queries)
        assertEquals(5, values.last())
    }

    @Test
    fun healthDaoProjectionBuffer() = runTest {
        val running = MutableStateFlow(true)
        val invalidations = Channel<Unit>(Channel.CONFLATED)
        var queries = 0
        // Mirrors Room 2.6.1 CoroutinesRoom.createFlow: a query coroutine reads a conflated
        // observer channel and hands each result through a rendezvous result channel, while table
        // invalidations enter a conflated channel bridged to the observer.
        val roomLike = flow {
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
                }
            }
        }
        val values = mutableListOf<Int>()
        backgroundScope.launch {
            flowOf(Unit).daoProjectionFlow(running) { roomLike }.collect { values += it }
        }
        runCurrent()
        assertEquals(listOf(1), values)
        assertEquals(1, queries)
        // Twenty table invalidations inside a single 500 ms window: coalescing sits inside the
        // DAO branch, so the delay parks the query coroutine on the rendezvous send and the rest
        // collapse into the conflated channels instead of running one query per invalidation.
        repeat(20) {
            invalidations.trySend(Unit)
            runCurrent()
            advanceTimeBy(20)
        }
        runCurrent()
        assertEquals("twenty invalidations must not run a query each", 2, queries)
        assertEquals("and they must not be forwarded one by one", listOf(1), values)
        advanceTimeBy(100)
        runCurrent()
        assertEquals("the window ends by delivering the parked result and querying the one collapsed signal", 3, queries)
        assertEquals(listOf(1, 2), values)
        // Sync ends: the upstream is re-subscribed and queries a fresh snapshot immediately.
        running.value = false
        runCurrent()
        assertEquals("a fresh snapshot reaches the collector as soon as the sync ends", 4, queries)
        assertEquals(4, values.last())
        invalidations.trySend(Unit)
        runCurrent()
        assertEquals("after the sync ends every invalidation queries and passes through", 5, queries)
        assertEquals(5, values.last())
    }
}
