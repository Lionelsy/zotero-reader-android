package io.github.lionelsy.zoteroreader.data.db

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Virtual-time tests for [LastReadAtWriteCoalescer]: page changes alone must never write
 * `items.lastReadAt`; only a reading pause, the leave flush, and (outside this class) the open
 * path may do so.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LastReadAtWriteCoalescerTest {

    @Test
    fun pageChangeBurstWritesOnceAfterThePauseWindow() = runTest {
        val writes = mutableListOf<Pair<String, Long>>()
        val coalescer = LastReadAtWriteCoalescer(
            scope = backgroundScope,
            pauseMillis = 30_000L,
            clock = { testScheduler.currentTime },
            write = { key, timestamp -> writes += key to timestamp }
        )

        coalescer.onOpened("ITEM1")
        repeat(5) {
            coalescer.onPageSettled("ITEM1")
            advanceTimeBy(450)
        }
        runCurrent()
        assertTrue("flipping pages must not write items.lastReadAt", writes.isEmpty())

        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, writes.size)
        assertEquals("ITEM1", writes.single().first)
        assertEquals("the write is stamped when the pause fires", 31_800L, writes.single().second)

        // No further page changes: the pause fires exactly once, not once per page.
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, writes.size)
    }

    @Test
    fun leavingFlushesImmediatelyAndCancelsThePendingPause() = runTest {
        val writes = mutableListOf<Pair<String, Long>>()
        val coalescer = LastReadAtWriteCoalescer(
            scope = backgroundScope,
            pauseMillis = 30_000L,
            clock = { testScheduler.currentTime },
            write = { key, timestamp -> writes += key to timestamp }
        )

        coalescer.onOpened("ITEM1")
        coalescer.onPageSettled("ITEM1")
        advanceTimeBy(10_000)
        coalescer.onLeft("ITEM1")
        runCurrent()

        assertEquals(listOf("ITEM1" to 10_000L), writes)

        // The cancelled pause timer must not fire a second write.
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, writes.size)
    }

    @Test
    fun switchingItemRestartsTheTimerForTheNewSession() = runTest {
        val writes = mutableListOf<Pair<String, Long>>()
        val coalescer = LastReadAtWriteCoalescer(
            scope = backgroundScope,
            pauseMillis = 30_000L,
            clock = { testScheduler.currentTime },
            write = { key, timestamp -> writes += key to timestamp }
        )

        coalescer.onOpened("ITEM_A")
        coalescer.onPageSettled("ITEM_A")
        advanceTimeBy(20_000)
        coalescer.onPageSettled("ITEM_B")
        advanceTimeBy(20_000)
        runCurrent()
        assertTrue("ITEM_A's cancelled timer must not fire", writes.isEmpty())

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf("ITEM_B" to 50_000L), writes)
    }

    @Test
    fun openingAnotherItemFlushesThePreviousSessionExactlyOnce() = runTest {
        val writes = mutableListOf<Pair<String, Long>>()
        val coalescer = LastReadAtWriteCoalescer(
            scope = backgroundScope,
            pauseMillis = 30_000L,
            clock = { testScheduler.currentTime },
            write = { key, timestamp -> writes += key to timestamp }
        )

        coalescer.onOpened("ITEM_A")
        coalescer.onPageSettled("ITEM_A")
        advanceTimeBy(5_000)
        coalescer.onOpened("ITEM_B")
        runCurrent()
        assertEquals("the superseded session is flushed once", listOf("ITEM_A" to 5_000L), writes)

        // Re-opening the already-active item must not write a second time.
        coalescer.onOpened("ITEM_B")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, writes.size)
    }

    @Test
    fun cancelDropsThePendingPauseAndTheLeaveFlush() = runTest {
        val writes = mutableListOf<Pair<String, Long>>()
        val coalescer = LastReadAtWriteCoalescer(
            scope = backgroundScope,
            pauseMillis = 30_000L,
            clock = { testScheduler.currentTime },
            write = { key, timestamp -> writes += key to timestamp }
        )

        coalescer.onOpened("ITEM1")
        coalescer.onPageSettled("ITEM1")
        advanceTimeBy(5_000)
        // Clear-all/teardown path: forget the session without writing.
        coalescer.cancel()
        coalescer.onLeft()
        advanceTimeBy(60_000)
        runCurrent()

        assertTrue("cancel must drop both the timer and the default leave flush", writes.isEmpty())
    }

    @Test
    fun continuousReadingKeepsDeferringTheSinglePauseWriteUntilTheReaderSettles() = runTest {
        val writes = mutableListOf<Pair<String, Long>>()
        val coalescer = LastReadAtWriteCoalescer(
            scope = backgroundScope,
            pauseMillis = 30_000L,
            clock = { testScheduler.currentTime },
            write = { key, timestamp -> writes += key to timestamp }
        )

        coalescer.onOpened("ITEM1")
        // A page every 20 s for 100 s is continuous reading, not a pause: each settled page must
        // restart the 30 s window instead of accumulating one write per page.
        repeat(5) {
            coalescer.onPageSettled("ITEM1")
            advanceTimeBy(20_000)
        }
        runCurrent()
        assertTrue("no write while the reader keeps turning pages", writes.isEmpty())

        advanceTimeBy(9_999)
        runCurrent()
        assertTrue("the pause window restarts with every settled page", writes.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals("one write for the whole continuous session", 1, writes.size)
        assertEquals("ITEM1", writes.single().first)
        assertEquals("the timestamp is taken when the pause finally fires", 110_000L, writes.single().second)

        advanceTimeBy(120_000)
        runCurrent()
        assertEquals("the pause fires exactly once", 1, writes.size)
    }
}
