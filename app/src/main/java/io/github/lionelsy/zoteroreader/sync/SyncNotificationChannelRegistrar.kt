package io.github.lionelsy.zoteroreader.sync

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings

/** Plain-JVM description of the sync notification channel. */
internal data class SyncNotificationChannelSpec(
    val id: String,
    val name: String,
    val description: String
)

/** Destination that turns a [SyncNotificationChannelSpec] into a platform channel. */
internal fun interface SyncNotificationChannelSink {
    fun createNotificationChannel(channel: SyncNotificationChannelSpec)
}

/**
 * Builds the sync channel from the current language whenever a sync starts. Android updates an
 * existing channel's name and description when it is created again with the same id, so
 * registering on every start (not only in `onCreate`) keeps the system settings page in the
 * current language.
 */
internal object SyncNotificationChannelRegistrar {
    const val CHANNEL_ID = "zotero_sync"

    fun register(strings: AppStrings, sink: SyncNotificationChannelSink) {
        sink.createNotificationChannel(
            SyncNotificationChannelSpec(
                id = CHANNEL_ID,
                name = strings[R.string.sync_notification_channel_name],
                description = strings[R.string.sync_notification_channel_description]
            )
        )
    }
}
