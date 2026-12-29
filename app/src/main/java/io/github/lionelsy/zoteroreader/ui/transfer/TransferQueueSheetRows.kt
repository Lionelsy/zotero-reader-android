package io.github.lionelsy.zoteroreader.ui.transfer

import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot

internal sealed interface TransferQueueSheetRow {
    val key: String
    data object Empty : TransferQueueSheetRow { override val key = "sheet:empty" }
    data object BatchesSectionTitle : TransferQueueSheetRow { override val key = "sheet:batches-title" }
    data class BatchHeader(val batch: TransferBatchSnapshot) : TransferQueueSheetRow { override val key get() = "batch-header:${batch.id}" }
    data class Item(val item: TransferItemSnapshot, val batchId: String?) : TransferQueueSheetRow {
        override val key get() = if (batchId != null) "batch:$batchId:${item.id}" else "single:${item.id}"
    }
    data object SinglesSectionTitle : TransferQueueSheetRow { override val key = "sheet:singles-title" }
}

internal fun buildTransferQueueSheetRows(snapshot: TransferQueueSnapshot): List<TransferQueueSheetRow> {
    if (snapshot.items.isEmpty() && snapshot.batches.isEmpty()) return listOf(TransferQueueSheetRow.Empty)
    val rows = ArrayList<TransferQueueSheetRow>(snapshot.items.size + snapshot.batches.size + 4)
    val batchItems = snapshot.items.filter { it.batchIds.isNotEmpty() || it.batchId != null }
    val singleItems = snapshot.items.filter { it.batchIds.isEmpty() && it.batchId == null }
    if (snapshot.batches.isNotEmpty()) {
        rows += TransferQueueSheetRow.BatchesSectionTitle
        snapshot.batches.forEach { batch ->
            rows += TransferQueueSheetRow.BatchHeader(batch)
            batchItems.filter { batch.id in it.batchIds || it.batchId == batch.id }.forEach { rows += TransferQueueSheetRow.Item(it, batch.id) }
        }
    }
    if (singleItems.isNotEmpty()) {
        rows += TransferQueueSheetRow.SinglesSectionTitle
        singleItems.forEach { rows += TransferQueueSheetRow.Item(it, null) }
    }
    return rows
}
