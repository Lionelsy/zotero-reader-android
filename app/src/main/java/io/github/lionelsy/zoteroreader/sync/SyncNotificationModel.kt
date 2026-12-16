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
            val text = if (progress.totalCount > 0) {
                strings.format(
                    R.string.sync_notification_progress,
                    progress.currentCount,
                    progress.totalCount
                )
            } else {
                strings[R.string.sync_notification_preparing]
            }
            val progressPercent = if (progress.totalCount > 0) {
                (progress.currentCount * 100 / progress.totalCount).coerceIn(0, 100)
            } else {
                0
            }
            return SyncNotificationModel(
                title = strings[R.string.sync_notification_title],
                text = text,
                expandable = true,
                bigText = text,
                progressPercent = progressPercent,
                indeterminate = progress.totalCount <= 0,
                cancelActionLabel = strings[R.string.sync_notification_action_cancel]
            )
        }
    }
}

/** What [SyncForegroundService] should do with an incoming intent. */
internal enum class SyncServiceCommand {
    START,
    CANCEL
}

/** Routes the service intent action; only the notification's cancel action cancels the run. */
internal fun resolveSyncServiceCommand(action: String?): SyncServiceCommand =
    if (action == SyncNotificationModel.ACTION_CANCEL_SYNC) {
        SyncServiceCommand.CANCEL
    } else {
        SyncServiceCommand.START
    }
