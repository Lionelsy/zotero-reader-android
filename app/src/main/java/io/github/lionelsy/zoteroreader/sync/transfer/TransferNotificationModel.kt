package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.sync.SyncNotificationModel

enum class TransferNotificationAction {
    CANCEL_SYNC,
    CANCEL_TRANSFERS,
    CANCEL_ALL
}

/**
 * Pure-JVM content for the single merged foreground notification. The Android service only maps
 * these fields onto `NotificationCompat.Builder`; all wording, progress and the cancel action are
 * decided here so the three states can be asserted without Android.
 */
data class TransferNotificationModel(
    val title: String,
    val text: String,
    val expandable: Boolean,
    val bigText: String,
    val progressPercent: Int,
    val indeterminate: Boolean,
    val cancelActionLabel: String,
    val action: TransferNotificationAction
) {
    companion object {
        const val ACTION_CANCEL_TRANSFERS =
            "io.github.lionelsy.zoteroreader.action.CANCEL_TRANSFERS"
        const val ACTION_CANCEL_ALL =
            "io.github.lionelsy.zoteroreader.action.CANCEL_ALL"

        fun from(
            work: AppWorkSnapshot,
            syncProgress: SyncProgress,
            queue: TransferQueueSnapshot,
            strings: AppStrings
        ): TransferNotificationModel {
            val syncActive = work.syncActive
            val pdfActive = work.transferActive
            return when {
                syncActive && pdfActive -> {
                    val current = syncProgress.effectiveCurrentCount
                    val total = syncProgress.effectiveTotalCount
                    val syncLine = if (total > 0) {
                        strings.format(
                            R.string.transfer_notification_sync_line,
                            current.toString(),
                            total.toString()
                        )
                    } else {
                        strings[R.string.transfer_notification_sync_preparing]
                    }
                    val completed = completedPdfCount(queue)
                    val pdfTotal = totalPdfCount(queue)
                    val pdfLine = strings.format(
                        R.string.transfer_notification_pdf_line,
                        completed.toString(),
                        pdfTotal.toString(),
                        queue.queuedCount.toString()
                    )
                    val percent = if (total > 0) {
                        (current.toLong() * 100L / total).coerceIn(0L, 100L).toInt()
                    } else {
                        0
                    }
                    TransferNotificationModel(
                        title = strings[R.string.transfer_notification_title_sync_and_pdf],
                        text = syncLine,
                        expandable = true,
                        bigText = "$syncLine\n$pdfLine",
                        progressPercent = percent,
                        indeterminate = total <= 0,
                        cancelActionLabel = strings[R.string.transfer_notification_action_cancel_all],
                        action = TransferNotificationAction.CANCEL_ALL
                    )
                }

                pdfActive -> {
                    val completed = completedPdfCount(queue)
                    val total = totalPdfCount(queue)
                    val text = if (queue.activeCount > 0) {
                        strings.format(
                            R.string.transfer_notification_pdf_progress,
                            completed.toString(),
                            total.toString(),
                            queue.activeCount.toString(),
                            queue.queuedCount.toString()
                        )
                    } else {
                        strings.format(
                            R.string.transfer_notification_pdf_progress_no_active,
                            completed.toString(),
                            total.toString(),
                            queue.queuedCount.toString()
                        )
                    }
                    val percent = if (total > 0) {
                        (completed.toLong() * 100L / total).coerceIn(0L, 100L).toInt()
                    } else {
                        0
                    }
                    TransferNotificationModel(
                        title = strings[R.string.transfer_notification_title_pdf],
                        text = text,
                        expandable = true,
                        bigText = text,
                        progressPercent = percent,
                        indeterminate = total <= 0,
                        cancelActionLabel = strings[R.string.transfer_notification_action_cancel_download],
                        action = TransferNotificationAction.CANCEL_TRANSFERS
                    )
                }

                else -> {
                    // Sync-only keeps the exact legacy sync notification semantics.
                    val legacy = SyncNotificationModel.from(syncProgress, strings)
                    TransferNotificationModel(
                        title = legacy.title,
                        text = legacy.text,
                        expandable = legacy.expandable,
                        bigText = legacy.bigText,
                        progressPercent = legacy.progressPercent,
                        indeterminate = legacy.indeterminate,
                        cancelActionLabel = legacy.cancelActionLabel,
                        action = TransferNotificationAction.CANCEL_SYNC
                    )
                }
            }
        }

        private fun completedPdfCount(queue: TransferQueueSnapshot): Int =
            queue.items.count { it.state == TransferItemState.SUCCEEDED }

        private fun totalPdfCount(queue: TransferQueueSnapshot): Int =
            queue.items.count { it.state != TransferItemState.CANCELLED && it.state != TransferItemState.SKIPPED }
    }
}
