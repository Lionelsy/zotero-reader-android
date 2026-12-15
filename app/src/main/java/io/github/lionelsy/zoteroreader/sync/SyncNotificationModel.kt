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
    val indeterminate: Boolean
) {
    companion object {
        const val PROGRESS_MAX = 100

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
                indeterminate = progress.totalCount <= 0
            )
        }
    }
}
