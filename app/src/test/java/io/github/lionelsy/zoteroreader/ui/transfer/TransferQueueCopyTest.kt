package io.github.lionelsy.zoteroreader.ui.transfer

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitReason
import io.github.lionelsy.zoteroreader.data.onedrive.formatDownloadWaitLabel
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferQueueCopyTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun failedOnlyQueueStaysVisibleAndOnlyCompletedBatchesNotify() {
        val failed = TransferItemSnapshot(
            id = "t1",
            attachmentKey = "A",
            displayName = "A.pdf",
            kind = TransferKind.TRANSLATION_BATCH,
            priority = io.github.lionelsy.zoteroreader.sync.transfer.TransferPriority.USER_BATCH,
            state = TransferItemState.FAILED
        )
        val failedOnly = TransferQueueSnapshot(items = listOf(failed), failedCount = 1)
        assertFalse(failedOnly.hasActiveWork)
        assertTrue("a failed terminal row must still expose the queue sheet", failedOnly.hasVisibleEntry)
        assertFalse(TransferQueueSnapshot().hasVisibleEntry)

        fun batch(state: TransferBatchState) = TransferBatchSnapshot(
            id = "b", label = "B", kind = TransferKind.TRANSLATION_BATCH, state = state,
            completedCount = 0, failedCount = 0, skippedCount = 0, totalCount = 1
        )
        assertTrue(batch(TransferBatchState.COMPLETED).shouldNotifyCompletion)
        assertTrue(batch(TransferBatchState.COMPLETED_WITH_FAILURES).shouldNotifyCompletion)
        assertFalse("cancelled batches must not post a completion notice", batch(TransferBatchState.CANCELLED).shouldNotifyCompletion)
        assertFalse(batch(TransferBatchState.RUNNING).shouldNotifyCompletion)
    }

    @Test
    fun waitReasonsAreLocalizedWithRemainingSecondsInBothLanguages() {
        listOf(chinese, english).forEach { strings ->
            val throttled = localizedTransferWaitReason("THROTTLED", 2500L, strings)
            assertEquals(
                formatDownloadWaitLabel(DownloadWaitReason.THROTTLED, 2500L, strings),
                throttled
            )
            assertFalse(throttled == "THROTTLED")
            val queued = localizedTransferWaitReason("QUEUED", 0L, strings)
            assertEquals(DownloadWaitReason.QUEUED.label(strings), queued)
            assertNull(localizedTransferWaitReason(null, 0L, strings))
            assertEquals("UNKNOWN", localizedTransferWaitReason("UNKNOWN", 0L, strings))
        }
        assertTrue(
            localizedTransferWaitReason("THROTTLED", 2500L, chinese)!!
                .contains(chinese[R.string.data_onedrive_file_wait_reason_throttled])
        )
        assertTrue(
            localizedTransferWaitReason("THROTTLED", 2500L, english)!!
                .contains(english[R.string.data_onedrive_file_wait_reason_throttled])
        )
    }
}
