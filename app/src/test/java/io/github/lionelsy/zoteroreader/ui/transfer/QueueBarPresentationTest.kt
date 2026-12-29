package io.github.lionelsy.zoteroreader.ui.transfer

import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferPriority
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueBarPresentationTest {
    private val failure = TransferItemSnapshot(
        id = "t1",
        attachmentKey = "a",
        displayName = "a.pdf",
        kind = TransferKind.TRANSLATION_BATCH,
        priority = TransferPriority.USER_BATCH,
        state = TransferItemState.FAILED,
        retryable = true
    )
    private val done = failure.copy(id = "t2", state = TransferItemState.SUCCEEDED)
    private val failedOnly = TransferQueueSnapshot(
        items = listOf(failure, done),
        failedCount = 1,
        maintenanceEpoch = 7
    )

    @Test
    fun successfulCancelledAndSkippedHistoryDoesNotLeaveAnEmptyBar() {
        assertNull(queueBarPresentation(TransferQueueSnapshot()))
        for (state in listOf(TransferItemState.SUCCEEDED, TransferItemState.CANCELLED, TransferItemState.SKIPPED)) {
            assertNull(queueBarPresentation(TransferQueueSnapshot(items = listOf(done.copy(state = state)))))
        }
    }

    @Test
    fun progressBelongsToPendingAndRunningItemsOnlyEvenWhenFailuresCoexist() {
        for ((running, queued) in listOf(0 to 4, 2 to 0, 2 to 5)) {
            val snapshot = failedOnly.copy(activeCount = running, queuedCount = queued)
            val bar = requireNotNull(queueBarPresentation(snapshot))
            assertTrue(bar.showProgress)
            assertEquals(running, bar.running)
            assertEquals(queued, bar.queued)
            assertEquals(running + queued, bar.activeTotal)
            assertNull(bar.retryId)
        }
    }

    @Test
    fun aUniqueRetryableFailureGetsASeparateActionUntilItStartsRunningAgain() {
        val bar = requireNotNull(queueBarPresentation(failedOnly))
        assertFalse(bar.showProgress)
        assertEquals(1, bar.failed)
        assertEquals("t1", bar.retryId)
        assertTrue(canRetryFromQueueBar(failedOnly, 7, "t1"))
        assertFalse(canRetryFromQueueBar(failedOnly, 6, "t1"))
        assertFalse(canRetryFromQueueBar(failedOnly, 7, "stale"))
        val retried = TransferQueueSnapshot(
            items = listOf(failure.copy(state = TransferItemState.RUNNING)), activeCount = 1, maintenanceEpoch = 7
        )
        assertFalse(canRetryFromQueueBar(retried, 7, "t1"))
        assertTrue(requireNotNull(queueBarPresentation(retried)).showProgress)
    }

    @Test
    fun missingAmbiguousOrNonRetryableRowsStayStaticWithOnlyTheSheetEntry() {
        val second = failure.copy(id = "t3")
        for (snapshot in listOf(
            failedOnly.copy(items = emptyList()),
            failedOnly.copy(items = listOf(done)),
            failedOnly.copy(items = listOf(failure.copy(retryable = false))),
            failedOnly.copy(items = listOf(failure.copy(id = ""))),
            failedOnly.copy(items = listOf(failure, second)),
            failedOnly.copy(items = listOf(failure, second.copy(retryable = false)), failedCount = 2)
        )) {
            val bar = requireNotNull(queueBarPresentation(snapshot))
            assertFalse(bar.showProgress)
            assertEquals(snapshot.failedCount, bar.failed)
            assertNull(bar.retryId)
            assertFalse(canRetryFromQueueBar(snapshot, 7, "t1"))
        }
    }

    @Test
    fun activeAndOversizedQueuesDoNotEnumerateHistoryForTheDock() {
        for (length in listOf(8, 5_000)) {
            val items = object : AbstractList<TransferItemSnapshot>() {
                override val size = length
                override fun get(index: Int): TransferItemSnapshot = error("Unexpected item access at $index")
            }
            val snapshot = failedOnly.copy(items = items)
            val active = requireNotNull(queueBarPresentation(snapshot.copy(queuedCount = length - 1)))
            assertTrue(active.showProgress)
            if (length == 5_000) {
                val terminal = requireNotNull(queueBarPresentation(snapshot))
                assertFalse(terminal.showProgress)
                assertNull(terminal.retryId)
            }
        }
    }
}
