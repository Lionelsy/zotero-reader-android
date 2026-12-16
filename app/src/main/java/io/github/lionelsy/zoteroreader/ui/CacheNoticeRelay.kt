package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.CacheNoticeSource

/** Wording of one cache notice in the language [strings] currently resolves to. */
internal fun cacheNoticeMessage(kind: CacheNoticeKind, strings: AppStrings): String = ""

/**
 * Relays pending cache notices from [source] into [queue], consuming each notice once it has been
 * queued. Empty API skeleton: the red tests expect this to fail until the relay is implemented.
 */
internal suspend fun relayCacheNotices(
    source: CacheNoticeSource,
    queue: SnackbarQueue,
    strings: AppStrings
) = Unit
