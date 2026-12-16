package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.sync.SyncCancelReason
import io.github.lionelsy.zoteroreader.sync.SyncCancellationNoticeSource

/** Wording of one sync cancellation notice in the language [strings] currently resolves to. */
internal fun syncCancellationMessage(reason: SyncCancelReason, strings: AppStrings): String =
    when (reason) {
        SyncCancelReason.USER -> strings[R.string.viewmodel_zotero_sync_cancelled]
        SyncCancelReason.SYSTEM_TIMEOUT -> strings[R.string.viewmodel_zotero_sync_timed_out]
    }

/**
 * Relays pending sync cancellation notices from [source] into [queue], consuming each notice once
 * it has been handled. Notices are handled oldest first; a later snapshot that still mentions an
 * already handled notice neither queues nor consumes it again. While a clear-all is running the
 * notice is consumed without a snackbar: the wipe reports its own outcome.
 */
internal suspend fun relaySyncCancellationNotices(
    source: SyncCancellationNoticeSource,
    queue: SnackbarQueue,
    strings: AppStrings,
    isClearingAllData: () -> Boolean = { false }
) {
    var lastHandledId = Long.MIN_VALUE
    source.cancellationNotices.collect { pending ->
        pending.sortedBy { it.id }.forEach { notice ->
            if (notice.id <= lastHandledId) return@forEach
            lastHandledId = notice.id
            if (!isClearingAllData()) {
                queue.enqueue(UiSnackbar(syncCancellationMessage(notice.reason, strings)))
            }
            source.consumeNotice(notice.id)
        }
    }
}
