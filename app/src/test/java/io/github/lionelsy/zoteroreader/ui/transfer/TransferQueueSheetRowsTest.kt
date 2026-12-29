package io.github.lionelsy.zoteroreader.ui.transfer

import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchState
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

class TransferQueueSheetRowsTest {

    private fun item(
        id: String,
        batchId: String? = null,
        batchIds: Set<String> = emptySet(),
        state: TransferItemState = TransferItemState.QUEUED,
        kind: TransferKind = TransferKind.TRANSLATION_BATCH,
        priority: TransferPriority = TransferPriority.USER_BATCH
    ) = TransferItemSnapshot(
        id = id,
        attachmentKey = "KEY_$id",
        displayName = "$id.pdf",
        kind = kind,
        priority = priority,
        state = state,
        batchId = batchId,
        batchIds = batchIds
    )

    private fun batch(
        id: String,
        state: TransferBatchState = TransferBatchState.RUNNING,
        completedCount: Int = 0,
        failedCount: Int = 0,
        skippedCount: Int = 0,
        totalCount: Int = 0
    ) = TransferBatchSnapshot(
        id = id,
        label = "Batch $id",
        kind = TransferKind.TRANSLATION_BATCH,
        state = state,
        completedCount = completedCount,
        failedCount = failedCount,
        skippedCount = skippedCount,
        totalCount = totalCount
    )

    @Test
    fun healthQueueSheetRows_emptySnapshotReturnsSingleEmptyRow() {
        val emptyRows = buildTransferQueueSheetRows(TransferQueueSnapshot())
        assertEquals(listOf<TransferQueueSheetRow>(TransferQueueSheetRow.Empty), emptyRows)
        assertEquals("sheet:empty", emptyRows.single().key)

        val countsOnly = TransferQueueSnapshot(
            items = emptyList(),
            batches = emptyList(),
            activeCount = 0,
            queuedCount = 0,
            failedCount = 2
        )
        assertEquals(
            listOf<TransferQueueSheetRow>(TransferQueueSheetRow.Empty),
            buildTransferQueueSheetRows(countsOnly)
        )
    }

    @Test
    fun healthQueueSheetRows_batchesAndItemsKeepBaselineOrder() {
        val firstDeclared = batch("B2")
        val secondDeclared = batch("B1")
        val inB1First = item("i1", batchId = "B1", batchIds = setOf("B1"))
        val inB2First = item("i2", batchId = "B2", batchIds = setOf("B2"))
        val inB1Second = item("i3", batchId = "B1", batchIds = setOf("B1"))
        val single = item("i4")
        val inB2Second = item("i5", batchIds = setOf("B2"))
        val snapshot = TransferQueueSnapshot(
            items = listOf(inB1First, inB2First, inB1Second, single, inB2Second),
            batches = listOf(firstDeclared, secondDeclared)
        )

        val rows = buildTransferQueueSheetRows(snapshot)

        assertEquals(
            listOf<TransferQueueSheetRow>(
                TransferQueueSheetRow.BatchesSectionTitle,
                TransferQueueSheetRow.BatchHeader(firstDeclared),
                TransferQueueSheetRow.Item(inB2First, "B2"),
                TransferQueueSheetRow.Item(inB2Second, "B2"),
                TransferQueueSheetRow.BatchHeader(secondDeclared),
                TransferQueueSheetRow.Item(inB1First, "B1"),
                TransferQueueSheetRow.Item(inB1Second, "B1"),
                TransferQueueSheetRow.SinglesSectionTitle,
                TransferQueueSheetRow.Item(single, null)
            ),
            rows
        )
        val headerIndex = rows.indexOf(TransferQueueSheetRow.BatchHeader(firstDeclared))
        val firstMemberIndex = rows.indexOf(TransferQueueSheetRow.Item(inB2First, "B2"))
        assertTrue(headerIndex >= 0 && headerIndex < firstMemberIndex)
    }

    @Test
    fun healthQueueSheetRows_batchWithNoMatchingItemsKeepsHeader() {
        val emptyBatch = batch("B-EMPTY", state = TransferBatchState.PLANNING, totalCount = 0)
        val onlyEmptyBatch = buildTransferQueueSheetRows(
            TransferQueueSnapshot(items = emptyList(), batches = listOf(emptyBatch))
        )
        assertEquals(
            listOf<TransferQueueSheetRow>(
                TransferQueueSheetRow.BatchesSectionTitle,
                TransferQueueSheetRow.BatchHeader(emptyBatch)
            ),
            onlyEmptyBatch
        )

        val populatedBatch = batch("B-LIVE", state = TransferBatchState.RUNNING, totalCount = 1)
        val member = item("m1", batchId = "B-LIVE", batchIds = setOf("B-LIVE"))
        val rows = buildTransferQueueSheetRows(
            TransferQueueSnapshot(items = listOf(member), batches = listOf(populatedBatch, emptyBatch))
        )
        assertEquals(
            listOf<TransferQueueSheetRow>(
                TransferQueueSheetRow.BatchesSectionTitle,
                TransferQueueSheetRow.BatchHeader(populatedBatch),
                TransferQueueSheetRow.Item(member, "B-LIVE"),
                TransferQueueSheetRow.BatchHeader(emptyBatch)
            ),
            rows
        )
        assertFalse(rows.contains(TransferQueueSheetRow.Empty))
        assertFalse(rows.contains(TransferQueueSheetRow.SinglesSectionTitle))
    }

    @Test
    fun healthQueueSheetRows_singleItemsSectionOnlyAfterBatches() {
        val b1 = batch("B1")
        val member = item("member", batchId = "B1", batchIds = setOf("B1"))
        val single1 = item("single-1")
        val single2 = item("single-2")

        val withSingles = buildTransferQueueSheetRows(
            TransferQueueSnapshot(items = listOf(single1, member, single2), batches = listOf(b1))
        )
        assertEquals(
            listOf<TransferQueueSheetRow>(
                TransferQueueSheetRow.BatchesSectionTitle,
                TransferQueueSheetRow.BatchHeader(b1),
                TransferQueueSheetRow.Item(member, "B1"),
                TransferQueueSheetRow.SinglesSectionTitle,
                TransferQueueSheetRow.Item(single1, null),
                TransferQueueSheetRow.Item(single2, null)
            ),
            withSingles
        )

        val withoutSingles = buildTransferQueueSheetRows(
            TransferQueueSnapshot(items = listOf(member), batches = listOf(b1))
        )
        assertEquals(
            listOf<TransferQueueSheetRow>(
                TransferQueueSheetRow.BatchesSectionTitle,
                TransferQueueSheetRow.BatchHeader(b1),
                TransferQueueSheetRow.Item(member, "B1")
            ),
            withoutSingles
        )
        assertFalse(withoutSingles.contains(TransferQueueSheetRow.SinglesSectionTitle))

        val singlesOnly = buildTransferQueueSheetRows(
            TransferQueueSnapshot(items = listOf(single1, single2), batches = emptyList())
        )
        assertEquals(
            listOf<TransferQueueSheetRow>(
                TransferQueueSheetRow.SinglesSectionTitle,
                TransferQueueSheetRow.Item(single1, null),
                TransferQueueSheetRow.Item(single2, null)
            ),
            singlesOnly
        )
        assertFalse(singlesOnly.contains(TransferQueueSheetRow.BatchesSectionTitle))
        assertFalse(singlesOnly.contains(TransferQueueSheetRow.Empty))
    }

    @Test
    fun healthQueueSheetRows_orphanBatchItemsHiddenLikeBaseline() {
        val liveBatch = batch("B-LIVE")
        val liveItem = item("live", batchId = "B-LIVE", batchIds = setOf("B-LIVE"))
        val orphanByBatchIds = item("orphan-ids", batchIds = setOf("B-GONE"))
        val orphanByBatchId = item("orphan-id", batchId = "B-MISSING")

        val rows = buildTransferQueueSheetRows(
            TransferQueueSnapshot(
                items = listOf(orphanByBatchIds, liveItem, orphanByBatchId),
                batches = listOf(liveBatch)
            )
        )
        assertEquals(
            listOf<TransferQueueSheetRow>(
                TransferQueueSheetRow.BatchesSectionTitle,
                TransferQueueSheetRow.BatchHeader(liveBatch),
                TransferQueueSheetRow.Item(liveItem, "B-LIVE")
            ),
            rows
        )
        assertFalse(rows.contains(TransferQueueSheetRow.SinglesSectionTitle))
        assertFalse(rows.any { it is TransferQueueSheetRow.Item && it.item.id != "live" })

        val onlyOrphans = buildTransferQueueSheetRows(
            TransferQueueSnapshot(
                items = listOf(orphanByBatchIds, orphanByBatchId),
                batches = listOf(liveBatch)
            )
        )
        assertEquals(
            listOf<TransferQueueSheetRow>(
                TransferQueueSheetRow.BatchesSectionTitle,
                TransferQueueSheetRow.BatchHeader(liveBatch)
            ),
            onlyOrphans
        )
    }

    @Test
    fun healthQueueSheetRows_rowKeysAreUniqueAndStable() {
        val b1 = batch("B1")
        val b2 = batch("B2")
        val shared = item("shared", batchId = "B1", batchIds = setOf("B1", "B2"))
        val b1Only = item("b1-only", batchId = "B1", batchIds = setOf("B1"))
        val b2Only = item("b2-only", batchId = "B2", batchIds = setOf("B2"))
        val single1 = item("s-1")
        val single2 = item("s-2")
        val snapshot = TransferQueueSnapshot(
            items = listOf(shared, b1Only, b2Only, single1, single2),
            batches = listOf(b1, b2)
        )

        val rows = buildTransferQueueSheetRows(snapshot)
        val keys = rows.map { it.key }

        assertEquals(
            listOf(
                "sheet:batches-title",
                "batch-header:B1",
                "batch:B1:shared",
                "batch:B1:b1-only",
                "batch-header:B2",
                "batch:B2:shared",
                "batch:B2:b2-only",
                "sheet:singles-title",
                "single:s-1",
                "single:s-2"
            ),
            keys
        )
        assertEquals("every row key must be unique for LazyColumn", rows.size, keys.toSet().size)
        assertEquals(keys, buildTransferQueueSheetRows(snapshot).map { it.key })
        assertEquals("sheet:empty", TransferQueueSheetRow.Empty.key)

        val itemRows = rows.filterIsInstance<TransferQueueSheetRow.Item>()
        val batchItemKeys = itemRows.filter { it.batchId != null }.map { it.key }
        val singleItemKeys = itemRows.filter { it.batchId == null }.map { it.key }
        assertTrue(batchItemKeys.isNotEmpty() && batchItemKeys.all { it.startsWith("batch:") })
        assertTrue(singleItemKeys.isNotEmpty() && singleItemKeys.all { it.startsWith("single:") })
        assertTrue(
            rows.filterIsInstance<TransferQueueSheetRow.BatchHeader>().all { it.key.startsWith("batch-header:") }
        )
    }

    @Test
    fun healthQueueSheetRows_itemsWithBatchIdFallbackClassifyAsBatch() {
        val b1 = batch("B1")
        val byBatchIdOnly = item("by-batch-id", batchId = "B1", batchIds = emptySet())
        val byBatchIdsOnly = item("by-batch-ids", batchIds = setOf("B1"))
        val single = item("single")

        val rows = buildTransferQueueSheetRows(
            TransferQueueSnapshot(
                items = listOf(byBatchIdOnly, byBatchIdsOnly, single),
                batches = listOf(b1)
            )
        )

        assertEquals(
            listOf<TransferQueueSheetRow>(
                TransferQueueSheetRow.BatchesSectionTitle,
                TransferQueueSheetRow.BatchHeader(b1),
                TransferQueueSheetRow.Item(byBatchIdOnly, "B1"),
                TransferQueueSheetRow.Item(byBatchIdsOnly, "B1"),
                TransferQueueSheetRow.SinglesSectionTitle,
                TransferQueueSheetRow.Item(single, null)
            ),
            rows
        )
        val itemRows = rows.filterIsInstance<TransferQueueSheetRow.Item>()
        assertEquals(listOf(single), itemRows.filter { it.batchId == null }.map { it.item })
        assertEquals(
            listOf("by-batch-id", "by-batch-ids"),
            itemRows.filter { it.batchId == "B1" }.map { it.item.id }
        )
        assertEquals("batch:B1:by-batch-id", itemRows.first().key)
    }

    @Test
    fun healthQueueSheetRows_cancelledAndWaitNoticeStatesCopyThroughUnchanged() {
        val cancelled = TransferItemSnapshot(
            id = "c-1",
            attachmentKey = "KEY_C",
            displayName = "Cancelled.pdf",
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            state = TransferItemState.CANCELLED,
            queuePosition = null,
            bytesDownloaded = 480L,
            bytesTotal = 4096L,
            failureMessage = "cancelled by user",
            retryable = false,
            batchId = "B-C",
            batchIds = setOf("B-C"),
            waitReason = "THROTTLED",
            waitRemainingMillis = 1_234L
        )
        val waiting = TransferItemSnapshot(
            id = "w-1",
            attachmentKey = "KEY_W",
            displayName = "Waiting.pdf",
            kind = TransferKind.COLLECTION_PREFETCH,
            priority = TransferPriority.PREFETCH,
            state = TransferItemState.QUEUED,
            queuePosition = 4,
            bytesDownloaded = 0L,
            bytesTotal = null,
            failureMessage = null,
            retryable = true,
            batchId = null,
            batchIds = emptySet(),
            waitReason = "THROTTLED",
            waitRemainingMillis = 2_500L
        )
        val batchSnapshot = TransferBatchSnapshot(
            id = "B-C",
            label = "Cancelled batch",
            kind = TransferKind.TRANSLATION_BATCH,
            state = TransferBatchState.CANCELLED,
            completedCount = 2,
            failedCount = 1,
            skippedCount = 3,
            totalCount = 7,
            policySummary = "budget 20 MiB"
        )
        val snapshot = TransferQueueSnapshot(
            items = listOf(cancelled, waiting),
            batches = listOf(batchSnapshot),
            activeCount = 0,
            queuedCount = 1,
            failedCount = 2,
            maintenanceEpoch = 41L
        )

        val rows = buildTransferQueueSheetRows(snapshot)

        assertEquals(
            listOf<TransferQueueSheetRow>(
                TransferQueueSheetRow.BatchesSectionTitle,
                TransferQueueSheetRow.BatchHeader(batchSnapshot),
                TransferQueueSheetRow.Item(cancelled, "B-C"),
                TransferQueueSheetRow.SinglesSectionTitle,
                TransferQueueSheetRow.Item(waiting, null)
            ),
            rows
        )

        val batchRow = rows.filterIsInstance<TransferQueueSheetRow.BatchHeader>().single()
        assertEquals(TransferBatchState.CANCELLED, batchRow.batch.state)
        assertEquals(2, batchRow.batch.completedCount)
        assertEquals(1, batchRow.batch.failedCount)
        assertEquals(3, batchRow.batch.skippedCount)
        assertEquals(7, batchRow.batch.totalCount)
        assertEquals("budget 20 MiB", batchRow.batch.policySummary)
        assertEquals(batchSnapshot, batchRow.batch)

        val itemRows = rows.filterIsInstance<TransferQueueSheetRow.Item>()
        val cancelledRow = itemRows.single { it.item.id == "c-1" }
        assertEquals("B-C", cancelledRow.batchId)
        assertEquals(TransferItemState.CANCELLED, cancelledRow.item.state)
        assertNull(cancelledRow.item.queuePosition)
        assertEquals(480L, cancelledRow.item.bytesDownloaded)
        assertEquals(4096L, cancelledRow.item.bytesTotal)
        assertEquals("cancelled by user", cancelledRow.item.failureMessage)
        assertFalse(cancelledRow.item.retryable)
        assertEquals("THROTTLED", cancelledRow.item.waitReason)
        assertEquals(1_234L, cancelledRow.item.waitRemainingMillis)
        assertEquals(cancelled, cancelledRow.item)

        val waitingRow = itemRows.single { it.item.id == "w-1" }
        assertNull(waitingRow.batchId)
        assertEquals(TransferItemState.QUEUED, waitingRow.item.state)
        assertEquals(4, waitingRow.item.queuePosition)
        assertEquals(0L, waitingRow.item.bytesDownloaded)
        assertNull(waitingRow.item.bytesTotal)
        assertTrue(waitingRow.item.retryable)
        assertEquals("THROTTLED", waitingRow.item.waitReason)
        assertEquals(2_500L, waitingRow.item.waitRemainingMillis)
        assertEquals(waiting, waitingRow.item)

        assertEquals(2, snapshot.failedCount)
    }
}
