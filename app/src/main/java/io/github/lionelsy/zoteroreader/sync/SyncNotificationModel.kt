package io.github.lionelsy.zoteroreader.sync

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress

/**
 * Pure-JVM content for the ongoing sync notification. [SyncForegroundService] only maps this
 * model onto `NotificationCompat.Builder`, so the title, body, expandable style and progress
 * state can be asserted without Android.
 */
internal data class SyncNotificationModel(
    val title: String,
    val text: String,
    val expandable: Boolean,
    val bigText: String,
    val progressPercent: Int,
    val indeterminate: Boolean,
    val cancelActionLabel: String
) {
    companion object {
        const val PROGRESS_MAX = 100
        const val ACTION_CANCEL_SYNC = "io.github.lionelsy.zoteroreader.action.CANCEL_SYNC"

        fun from(progress: SyncProgress, strings: AppStrings): SyncNotificationModel {
            val current = progress.effectiveCurrentCount
            val total = progress.effectiveTotalCount
            val text = if (total > 0) {
                strings.format(
                    R.string.sync_notification_progress,
                    current,
                    total
                )
            } else {
                strings[R.string.sync_notification_preparing]
            }
            val progressPercent = if (total > 0) {
                (current.toLong() * 100L / total).coerceIn(0L, 100L).toInt()
            } else {
                0
            }
            return SyncNotificationModel(
                title = strings[R.string.sync_notification_title],
                text = text,
                expandable = true,
                bigText = text,
                progressPercent = progressPercent,
                indeterminate = total <= 0,
                cancelActionLabel = strings[R.string.sync_notification_action_cancel]
            )
        }
    }
}

/** What [SyncForegroundService] should do with an incoming intent. */
internal enum class SyncServiceCommand {
    START,
    CANCEL,
    CANCEL_TRANSFERS,
    CANCEL_ALL
}

/** Routes the service intent action; only a notification cancel action cancels work. */
internal fun resolveSyncServiceCommand(action: String?): SyncServiceCommand = when (action) {
    SyncNotificationModel.ACTION_CANCEL_SYNC -> SyncServiceCommand.CANCEL
    io.github.lionelsy.zoteroreader.sync.transfer.TransferNotificationModel.ACTION_CANCEL_TRANSFERS ->
        SyncServiceCommand.CANCEL_TRANSFERS
    io.github.lionelsy.zoteroreader.sync.transfer.TransferNotificationModel.ACTION_CANCEL_ALL ->
        SyncServiceCommand.CANCEL_ALL
    else -> SyncServiceCommand.START
}
