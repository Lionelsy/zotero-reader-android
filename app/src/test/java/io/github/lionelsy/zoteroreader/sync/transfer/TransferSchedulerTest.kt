package io.github.lionelsy.zoteroreader.sync.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferSchedulerTest {

    private fun request(
        id: String,
        key: String = "K_$id",
        priority: TransferPriority = TransferPriority.PREFETCH,
        kind: TransferKind = TransferKind.COLLECTION_PREFETCH,
        batchId: String? = null
    ) = TransferScheduler.Request(id, key, priority, kind, batchId)

    @Test
    fun higherPriorityQueuedWorkRunsBeforeOlderLowerPriorityWork() {
        val scheduler = TransferScheduler()
        scheduler.submit(request("prefetch", priority = TransferPriority.PREFETCH))
        scheduler.submit(request("batch", priority = TransferPriority.USER_BATCH))
        scheduler.submit(request("interactive", priority = TransferPriority.INTERACTIVE))

        assertEquals(listOf("interactive", "batch", "prefetch"), listOf(
            scheduler.startNext()?.request?.id,
            scheduler.startNext()?.request?.id,
            scheduler.startNext()?.request?.id
        ))
    }

    @Test
    fun samePriorityIsFifoWithinItsBucket() {
        val scheduler = TransferScheduler()
        scheduler.submit(request("a", priority = TransferPriority.INTERACTIVE))
        scheduler.submit(request("b", priority = TransferPriority.INTERACTIVE))
        scheduler.submit(request("c", priority = TransferPriority.INTERACTIVE))
        assertEquals(listOf("a", "b", "c"), listOf(
            scheduler.startNext()?.request?.id,
            scheduler.startNext()?.request?.id,
            scheduler.startNext()?.request?.id
        ))
    }

    @Test
    fun interactiveWorkCanUseTheThirdSlotReservedFromBatchWork() {
        val scheduler = TransferScheduler()
        scheduler.submit(request("b1", priority = TransferPriority.USER_BATCH))
        scheduler.submit(request("b2", priority = TransferPriority.USER_BATCH))
        scheduler.submit(request("b3", priority = TransferPriority.USER_BATCH))
        assertEquals("b1", scheduler.startNext()?.request?.id)
        assertEquals("b2", scheduler.startNext()?.request?.id)
        assertNull("batch work is capped at 2 even while the third slot is free", scheduler.startNext())
        scheduler.submit(request("i1", priority = TransferPriority.INTERACTIVE))
        assertEquals(
            "interactive work takes the reserved third slot",
            "i1",
            scheduler.startNext()?.request?.id
        )
        assertNull("three interactive/batch slots are now full", scheduler.startNext())
        assertTrue(scheduler.isQueued("b3"))
        assertEquals(mapOf("b3" to 1), scheduler.queuePositions())
    }

    @Test
    fun interactiveWorkMayFillAllThreeSlots() {
        val scheduler = TransferScheduler()
        repeat(4) { scheduler.submit(request("i$it", priority = TransferPriority.INTERACTIVE)) }
        assertEquals(3, (0 until 3).count { scheduler.startNext() != null })
        assertNull(scheduler.startNext())
        assertTrue(scheduler.isQueued("i3"))
    }

    @Test
    fun duplicateSubmissionKeepsTheOriginalAndCanPromoteItsPriority() {
        val scheduler = TransferScheduler()
        scheduler.submit(request("first", key = "K", priority = TransferPriority.PREFETCH))
        scheduler.submit(request("second", key = "K", priority = TransferPriority.PREFETCH))
        val outcome = scheduler.submit(request("promoted", key = "K", priority = TransferPriority.INTERACTIVE))
        assertTrue(outcome is TransferScheduler.SubmitOutcome.Existing)
        val existing = outcome as TransferScheduler.SubmitOutcome.Existing
        assertEquals("first", existing.id)
        assertTrue(existing.promoted)
        assertEquals(1, scheduler.queuedCount())
        val next = scheduler.startNext()!!
        assertEquals("first", next.request.id)
        assertEquals(TransferPriority.INTERACTIVE, next.request.priority)
    }

    @Test
    fun finishAndQueuedRemovalUpdatePositionsAndBatchQueries() {
        val scheduler = TransferScheduler()
        scheduler.submit(request("a", batchId = "B"))
        scheduler.submit(request("b", batchId = "B"))
        scheduler.submit(request("c", batchId = "C"))
        val a = scheduler.startNext()!!
        assertEquals("a", a.request.id)
        assertTrue(scheduler.isActive("a"))
        assertTrue(scheduler.finish("a"))
        assertFalse(scheduler.isActive("a"))
        assertEquals(listOf("b"), scheduler.removeQueuedForBatch("B").map { it.request.id })
        assertFalse(scheduler.isQueued("b"))
        assertEquals(listOf("c"), scheduler.removeQueued("c")?.let { listOf(it.request.id) })
        assertFalse(scheduler.isQueued("c"))
        assertEquals(0, scheduler.queuedCount())
        assertEquals(0, scheduler.activeCount())
        assertTrue(scheduler.clearAll().isEmpty())
    }
}
