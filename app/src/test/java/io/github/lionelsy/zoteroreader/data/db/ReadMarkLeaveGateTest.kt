package io.github.lionelsy.zoteroreader.data.db

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H3-03 red-existing coverage for the read-mark leave gate in [LastReadAtWriteCoalescer]:
 * `onLeft` may flush `items.lastReadAt` only once for a session armed by a verified `onOpened`.
 * Failed or unverified sessions, a mismatched explicit key, a page settle without a verified
 * open and a second leave after the session closed must never write.
 *
 * Only baseline symbols are used, so this file compiles against the baseline and all four
 * methods fail at run time until the `onLeft` gate lands.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReadMarkLeaveGateTest {

    private fun TestScope.leaveGateCoalescer(
        writes: MutableList<Pair<String, Long>>
    ): LastReadAtWriteCoalescer = LastReadAtWriteCoalescer(
        scope = backgroundScope,
        pauseMillis = 30_000L,
        clock = { testScheduler.currentTime },
        write = { key, timestamp -> writes += key to timestamp }
    )

    /**
     * RED (red-existing): leaving with a key that was never armed by a verified open must not
     * write a read mark. The baseline writes `("ITEM_FAILED", 0L)` unconditionally.
     */
    @Test
    fun leaveWithoutAnyVerifiedOpenDoesNotWriteReadMark() = runTest {
        val writes = mutableListOf<Pair<String, Long>>()
        val coalescer = leaveGateCoalescer(writes)

        coalescer.onLeft("ITEM_FAILED")
        runCurrent()

        assertTrue("a leave without any verified open must not write a read mark", writes.isEmpty())
    }

    /**
     * RED (red-existing): leaving with an explicit key that differs from the opened item must
     * not write; the baseline never checks `activeItemKey` and writes `ITEM_FAILED`.
     */
    @Test
    fun leaveWithExplicitKeyDifferentFromTheOpenedItemDoesNotWrite() = runTest {
        val writes = mutableListOf<Pair<String, Long>>()
        val coalescer = leaveGateCoalescer(writes)

        coalescer.onOpened("ITEM_OPEN")
        coalescer.onLeft("ITEM_FAILED")
        runCurrent()

        assertTrue("a mismatched explicit leave key must not write a read mark", writes.isEmpty())
    }

    /**
     * RED (red-existing): a page settle alone never arms the verified-open gate. The baseline
     * writes `ITEM_PAGE`; the 30 s virtual-time advance covers a zombie pause timer that a fixed
     * `onLeft` must cancel.
     */
    @Test
    fun leaveAfterOnlyAPageSettleWithoutVerifiedOpenDoesNotWrite() = runTest {
        val writes = mutableListOf<Pair<String, Long>>()
        val coalescer = leaveGateCoalescer(writes)

        coalescer.onPageSettled("ITEM_PAGE")
        coalescer.onLeft("ITEM_PAGE")
        advanceTimeBy(30_000)
        runCurrent()

        assertTrue("a page settle alone must not arm the leave flush", writes.isEmpty())
    }

    /**
     * RED (red-existing): a verified open flushes exactly once on leave; the baseline lets the
     * second explicit leave write the same item again.
     */
    @Test
    fun leaveAfterVerifiedOpenFlushesOnceAndAClosedSessionCannotFlushAgain() = runTest {
        val writes = mutableListOf<Pair<String, Long>>()
        val coalescer = leaveGateCoalescer(writes)

        coalescer.onOpened("ITEM_OK")
        coalescer.onLeft("ITEM_OK")
        runCurrent()
        assertEquals(listOf("ITEM_OK" to 0L), writes)

        coalescer.onLeft("ITEM_OK")
        runCurrent()
        assertEquals("a closed session must not flush a second time", 1, writes.size)
    }
}
