package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.CacheNoticeSource

/** Wording of one cache notice in the language [strings] currently resolves to. */
internal fun cacheNoticeMessage(kind: CacheNoticeKind, strings: AppStrings): String = when (kind) {
    CacheNoticeKind.MD5_MISMATCH_ACCEPTED ->
        strings[R.string.data_onedrive_file_notice_md5_mismatch_accepted]
    CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY ->
        strings[R.string.data_onedrive_file_notice_opened_possibly_stale]
}

/**
 * Relays pending cache notices from [source] into [queue], consuming each notice once it has been
 * queued. Notices are handled oldest first; a later snapshot that still mentions an already
 * handled notice neither queues nor consumes it again.
 */
internal suspend fun relayCacheNotices(
    source: CacheNoticeSource,
    queue: SnackbarQueue,
    strings: AppStrings
) {
    var lastHandledId = Long.MIN_VALUE
    source.cacheNotices.collect { pending ->
        pending.sortedBy { it.id }.forEach { notice ->
            if (notice.id <= lastHandledId) return@forEach
            queue.enqueue(UiSnackbar(cacheNoticeMessage(notice.kind, strings)))
            lastHandledId = notice.id
            source.consumeNotice(notice.id)
        }
    }
}
