package io.github.lionelsy.zoteroreader.ui.transfer

import io.github.lionelsy.zoteroreader.sync.transfer.MAX_RETAINED_TERMINAL_ENTRIES
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot

/** A visible summary always opens the sheet. Only a unique, retained failure has a shortcut. */
internal data class QueueBarPresentation(
    val running: Int,
    val queued: Int,
    val failed: Int,
    val retryId: String?
) {
    val activeTotal: Int get() = running + queued
    val showProgress: Boolean get() = activeTotal > 0
}

internal fun queueBarPresentation(snapshot: TransferQueueSnapshot): QueueBarPresentation? {
    if (!snapshot.hasVisibleEntry) return null
    // Never enumerate a live queue. Shared batch entries and followers can survive terminal
    // trimming, so even a failed-only snapshot may exceed the coordinator's history budget.
    val retryId = if (!snapshot.hasActiveWork && snapshot.failedCount == 1 &&
        snapshot.items.size <= MAX_RETAINED_TERMINAL_ENTRIES
    ) {
        snapshot.items.singleOrNull { it.state == TransferItemState.FAILED }
            ?.takeIf { it.retryable && it.id.isNotBlank() }?.id
    } else {
        null
    }
    return QueueBarPresentation(snapshot.activeCount, snapshot.queuedCount, snapshot.failedCount, retryId)
}

/** Check the current snapshot at dispatch, not the snapshot captured during composition. */
internal fun canRetryFromQueueBar(
    snapshot: TransferQueueSnapshot,
    displayedEpoch: Long,
    transferId: String
): Boolean = snapshot.maintenanceEpoch == displayedEpoch && queueBarPresentation(snapshot)?.retryId == transferId
