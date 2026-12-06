package io.github.lionelsy.zoteroreader.ui.list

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
        source.value = "x".repeat(300)
        advanceTimeBy(250)
        runCurrent()
        assertEquals("x".repeat(SEARCH_MAX_CHARS), values.last())
        assertEquals(4, values.size)
    }

    @Test
    fun sampleWhileRunning_collapsesBurstsDuringSyncAndPassesThroughAfterwards() = runTest {
        val running = MutableStateFlow(true)
        val upstream = MutableSharedFlow<Int>(extraBufferCapacity = 16)
        val values = mutableListOf<Int>()
        backgroundScope.launch {
            upstream.sampleWhileRunning(running, 500L).collect { values += it }
        }
        runCurrent()

        listOf(1, 2, 3, 4, 5).forEach { value ->
            upstream.tryEmit(value)
            advanceTimeBy(50)
        }
        runCurrent()
        assertTrue("no emission inside the first sampling window", values.isEmpty())

        // The first tick at t=500ms emits only the latest value of the burst.
        advanceTimeBy(250)
        runCurrent()
        assertEquals(listOf(5), values)

        // Once the sync is over, every value passes through immediately.
        running.value = false
        runCurrent()
        upstream.tryEmit(6)
        runCurrent()
        assertEquals(listOf(5, 6), values)
        upstream.tryEmit(7)
        runCurrent()
        upstream.tryEmit(8)
        runCurrent()
        assertEquals(listOf(5, 6, 7, 8), values)
    }

    @Test
    fun sampleWhileRunning_restartOnRunningFlipDeliversCurrentValue() = runTest {
        val source = MutableStateFlow(1)
        val running = MutableStateFlow(true)
        val values = mutableListOf<Int>()
        backgroundScope.launch {
            source.sampleWhileRunning(running, 500L).collect { values += it }
        }
        runCurrent()
        assertTrue("sampling hides the value until the first tick", values.isEmpty())

        // Flipping running re-subscribes the upstream, which re-emits the current value at once.
        running.value = false
        runCurrent()
        assertEquals(listOf(1), values)

        source.value = 2
        runCurrent()
        assertEquals(listOf(1, 2), values)
    }
}
