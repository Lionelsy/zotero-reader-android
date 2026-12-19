package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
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
}
