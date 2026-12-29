package io.github.lionelsy.zoteroreader.data.db

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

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

    @Test
    fun throwingWriteDoesNotEscalateToTheBareScope() = runTest {
        val scopeErrors = mutableListOf<Throwable>()
        val scope = bareScope(testScheduler, scopeErrors)
        try {
            val coalescer = LastReadAtWriteCoalescer(
                scope = scope,
                pauseMillis = 30_000L,
                clock = { testScheduler.currentTime },
                write = { _, _ -> throw IOException("No space left on device") }
            )

            try {
                coalescer.onOpened("ITEM1")
                coalescer.onLeft("ITEM1")
                runCurrent()
            } catch (escaped: Throwable) {
                fail("write failure escaped the coalescer: $escaped")
            }

            assertTrue(
                "a handled write failure must not reach the bare scope",
                scopeErrors.isEmpty()
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedPauseWriteIsReportedToTheHandlerAndTheCoalescerStaysUsable() = runTest {
        val scopeErrors = mutableListOf<Throwable>()
        val reported = mutableListOf<Throwable>()
        val scope = bareScope(testScheduler, scopeErrors)
        try {
            val boom = IOException("No space left on device")
            val writes = mutableListOf<Pair<String, Long>>()
            var attempts = 0
            val coalescer = LastReadAtWriteCoalescer(
                scope = scope,
                pauseMillis = 30_000L,
                clock = { testScheduler.currentTime },
                write = { key, timestamp ->
                    attempts += 1
                    if (attempts == 1) throw boom
                    writes += key to timestamp
                },
                errorHandler = CoroutineExceptionHandler { _, throwable -> reported += throwable }
            )

            coalescer.onOpened("ITEM1")
            coalescer.onPageSettled("ITEM1")
            advanceTimeBy(30_000)
            runCurrent()

            assertEquals(listOf<Throwable>(boom), reported)
            assertTrue(
                "the failed write must not escape to the bare scope",
                scopeErrors.isEmpty()
            )
            assertTrue("the failed pause write must not count as a success", writes.isEmpty())

            coalescer.onPageSettled("ITEM1")
            advanceTimeBy(30_000)
            runCurrent()

            assertEquals(listOf("ITEM1" to 60_000L), writes)
            assertEquals("the failure is reported once, not on every later write", 1, reported.size)
            assertTrue(scopeErrors.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedLeaveFlushIsReportedToTheHandler() = runTest {
        val scopeErrors = mutableListOf<Throwable>()
        val reported = mutableListOf<Throwable>()
        val scope = bareScope(testScheduler, scopeErrors)
        try {
            val boom = IOException("No space left on device")
            val coalescer = LastReadAtWriteCoalescer(
                scope = scope,
                pauseMillis = 30_000L,
                clock = { testScheduler.currentTime },
                write = { _, _ -> throw boom },
                errorHandler = CoroutineExceptionHandler { _, throwable -> reported += throwable }
            )

            coalescer.onOpened("ITEM1")
            coalescer.onLeft("ITEM1")
            runCurrent()

            assertEquals(listOf<Throwable>(boom), reported)
            assertTrue(
                "the failed leave flush must not escape to the bare scope",
                scopeErrors.isEmpty()
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedSupersededSessionFlushIsReportedToTheHandler() = runTest {
        val scopeErrors = mutableListOf<Throwable>()
        val reported = mutableListOf<Throwable>()
        val scope = bareScope(testScheduler, scopeErrors)
        try {
            val boom = IOException("No space left on device")
            val attempted = mutableListOf<String>()
            val coalescer = LastReadAtWriteCoalescer(
                scope = scope,
                pauseMillis = 30_000L,
                clock = { testScheduler.currentTime },
                write = { key, _ ->
                    attempted += key
                    throw boom
                },
                errorHandler = CoroutineExceptionHandler { _, throwable -> reported += throwable }
            )

            coalescer.onOpened("ITEM1")
            coalescer.onOpened("ITEM2")
            runCurrent()

            assertEquals(listOf("ITEM1"), attempted)
            assertEquals(listOf<Throwable>(boom), reported)
            assertTrue(
                "the failed superseded-session flush must not escape to the bare scope",
                scopeErrors.isEmpty()
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellingDuringAWriteIsNotReportedAsAnError() = runTest {
        val scopeErrors = mutableListOf<Throwable>()
        val reported = mutableListOf<Throwable>()
        val scope = bareScope(testScheduler, scopeErrors)
        try {
            val coalescer = LastReadAtWriteCoalescer(
                scope = scope,
                pauseMillis = 30_000L,
                clock = { testScheduler.currentTime },
                write = { _, _ -> throw CancellationException("scope cancelled") },
                errorHandler = CoroutineExceptionHandler { _, throwable -> reported += throwable }
            )

            coalescer.onOpened("ITEM1")
            coalescer.onLeft("ITEM1")
            runCurrent()

            assertTrue("cancellation must not be reported as an error", reported.isEmpty())
            assertTrue("cancellation must not escape to the bare scope", scopeErrors.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    private fun bareScope(
        scheduler: TestCoroutineScheduler,
        scopeErrors: MutableList<Throwable>
    ): CoroutineScope = CoroutineScope(
        SupervisorJob() +
            StandardTestDispatcher(scheduler) +
            CoroutineExceptionHandler { _, throwable -> scopeErrors += throwable }
    )
}
