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
import org.junit.Assert.assertTrue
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
        val upstream = MutableSharedFlow<List<Int>>(extraBufferCapacity = 16)
        val running = MutableStateFlow(true)
        val values = mutableListOf<List<Int>>()
        backgroundScope.launch {
            upstream.coalesceDuringSync(running).collect { values += it }
        }
        runCurrent()

        listOf(1, 2, 3, 4, 5).forEach { value ->
            upstream.tryEmit(listOf(value))
            advanceTimeBy(50)
        }
        runCurrent()
        assertTrue("nothing inside the first sampling window", values.isEmpty())

        // The tick at 500 ms emits only the newest projection, not five list rebuilds.
        advanceTimeBy(250)
        runCurrent()
        assertEquals(listOf(listOf(5)), values)

        // After the sync flag drops, the upstream is re-subscribed and values pass immediately.
        running.value = false
        runCurrent()
        upstream.tryEmit(listOf(6))
        runCurrent()
        upstream.tryEmit(listOf(7))
        runCurrent()
        assertEquals(listOf(listOf(5), listOf(6), listOf(7)), values)
    }
}
