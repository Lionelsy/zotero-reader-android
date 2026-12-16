package io.github.lionelsy.zoteroreader.ui.sidebar

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.SyncStage
import java.time.ZoneId

/** Visual role of the sidebar status dot; maps 1:1 to a `colorScheme` role (see LibrarySidebar). */
enum class SyncDotRole { RUNNING, ERROR, UNCONFIGURED, READY, NEVER_SYNCED }

/**
 * Resolved sync status for the sidebar header / footer. [headline] is always short enough for a
 * single ellipsized line; [detail] carries the actionable error text (already sanitized by the
 * sync repository before it reaches `sync_state.lastError`).
 */
data class SyncStatusPresentation(
    val isRunning: Boolean,
    val role: SyncDotRole,
    val headline: String,
    val detail: String? = null,
    val progressFraction: Float? = null
)

/**
 * Single source of truth for human-readable sync copy. The UI never renders `SyncProgress.message`
 * while a sync is running: the repository bakes counts into that sentence and the list
 * banner used to append `currentCount/totalCount` again, which is how "(2450/6259)… 2450/6259)"
 * appeared. Only the structured fields are read here.
 *
 * Pure Kotlin so JVM unit tests can lock the wording; the wording itself lives in
 * `strings_sidebar.xml` and arrives as an [AppStrings] parameter.
 */
object SyncCopy {

    /**
     * Determinate fraction only while running a stage whose counters are current
     * ([SyncStage.FETCHING_ITEMS] / [SyncStage.FETCHING_COLLECTIONS]); otherwise null
     * (indeterminate). Deletion and index-rebuild stages keep the previous item counters in
     * [SyncProgress], so rendering those would show a bogus 0 %/100 % bar.
     */
    fun progressFraction(progress: SyncProgress): Float? {
        if (!progress.isRunning || progress.totalCount <= 0) return null
        val countsAreCurrent = progress.stage == SyncStage.FETCHING_ITEMS ||
            progress.stage == SyncStage.FETCHING_COLLECTIONS
        if (!countsAreCurrent) return null
        return (progress.currentCount.toFloat() / progress.totalCount.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * Per-type breakdown for this run, e.g.「（论文 12 · 笔记 61 · 附件 10）」. Categories with a
     * zero count are omitted; returns null when nothing changed. Deletions stay outside this
     * bracket: [SyncProgress.totalCount] counts changed item keys, while
     * [SyncProgress.deletedCount] also counts collections and tombstones, so mixing both made
     * "N 处变更（… · 删除 D）" read as if the parts should sum to N.
     */
    fun changeBreakdown(progress: SyncProgress, strings: AppStrings): String? {
        val parts = buildList {
            if (progress.papersChanged > 0) add(
                strings.format(
                    R.string.sidebar_sync_copy_breakdown_papers,
                    UiCopy.formatCount(progress.papersChanged)
                )
            )
            if (progress.notesChanged > 0) add(
                strings.format(
                    R.string.sidebar_sync_copy_breakdown_notes,
                    UiCopy.formatCount(progress.notesChanged)
                )
            )
            if (progress.attachmentsChanged > 0) add(
                strings.format(
                    R.string.sidebar_sync_copy_breakdown_attachments,
                    UiCopy.formatCount(progress.attachmentsChanged)
                )
            )
            if (progress.annotationsChanged > 0) add(
                strings.format(
                    R.string.sidebar_sync_copy_breakdown_annotations,
                    UiCopy.formatCount(progress.annotationsChanged)
                )
            )
        }
        return if (parts.isEmpty()) {
            null
        } else {
            strings.format(
                R.string.sidebar_sync_copy_change_breakdown,
                parts.joinToString(" · ")
            )
        }
    }

    private fun deletionSuffix(progress: SyncProgress, strings: AppStrings): String =
        if (progress.deletedCount > 0) {
            strings.plural(
                R.plurals.sidebar_sync_copy_deletion_suffix,
                progress.deletedCount,
                UiCopy.formatCount(progress.deletedCount)
            )
        } else {
            ""
        }

    private fun skippedParseSuffix(progress: SyncProgress, strings: AppStrings): String {
        val skipped = progress.skippedParseCount.coerceAtLeast(0)
        return if (skipped > 0) {
            strings.plural(
                R.plurals.sidebar_sync_copy_skipped_parse_suffix,
                skipped,
                UiCopy.formatCount(skipped)
            )
        } else {
            ""
        }
    }

    private fun pendingParseSuffix(progress: SyncProgress, strings: AppStrings): String {
        val pending = progress.pendingParseCount.coerceAtLeast(0)
        return if (pending > 0) {
            strings.plural(
                R.plurals.sidebar_sync_copy_pending_parse_suffix,
                pending,
                UiCopy.formatCount(pending)
            )
        } else {
            ""
        }
    }

    /**
     * One-line progress caption built only from structured fields.
     *
     * [hasSyncedBefore] false (no successful sync on record) renders the first-sync wording;
     * [fullSyncRequested] true is set by callers that know the user pressed「重新拉取全部」.
     * The per-type breakdown appears only for incremental runs, where it tells the user what
     * the "83 处变更" actually contains.
     */
    fun progressLine(
        progress: SyncProgress,
        hasSyncedBefore: Boolean = true,
        fullSyncRequested: Boolean = false,
        strings: AppStrings
    ): String {
        val current = UiCopy.formatCount(progress.currentCount)
        val total = UiCopy.formatCount(progress.totalCount)
        val replayed = progress.replayedDuplicateCount.coerceAtLeast(0)
        val effectiveCurrentCount = (progress.currentCount - replayed).coerceAtLeast(0)
        val effectiveCurrent = UiCopy.formatCount(effectiveCurrentCount)
        val effectiveTotalCount = (progress.totalCount - replayed).coerceAtLeast(0)
        val effectiveTotal = UiCopy.formatCount(effectiveTotalCount)
        val pendingSuffix = pendingParseSuffix(progress, strings)
        // Retry state is orthogonal to the stage: a 429/503 can arrive while fetching collections,
        // deletions or an item batch. Keeping it stage-independent also stops every retry being
        // mislabelled as a network problem when the server actually asked us to back off.
        if (progress.retryAttempt > 0) {
            val attempt = progress.retryAttempt
            return if (progress.retryDelaySeconds > 0) {
                strings.plural(
                    R.plurals.sidebar_sync_copy_retry_with_countdown,
                    progress.retryDelaySeconds,
                    attempt,
                    progress.retryDelaySeconds
                )
            } else {
                strings.format(R.string.sidebar_sync_copy_retry, attempt)
            }
        }
        // A successful Zotero response may still carry `Backoff`; the next request waits, so the
        // caption must explain the pause instead of looking frozen.
        if (progress.cooldownSeconds > 0) {
            return strings.plural(
                R.plurals.sidebar_sync_copy_cooldown,
                progress.cooldownSeconds,
                progress.cooldownSeconds
            )
        }
        return when (progress.stage) {
            SyncStage.VALIDATING -> strings[R.string.sidebar_sync_copy_connecting]
            SyncStage.FETCHING_COLLECTIONS ->
                if (progress.totalCount > 0) {
                    strings.format(
                        R.string.sidebar_sync_copy_collections_progress,
                        current,
                        total
                    )
                } else {
                    strings[R.string.sidebar_sync_copy_collections]
                }
            SyncStage.FETCHING_ITEMS -> when {
                effectiveTotalCount <= 0 -> strings[R.string.sidebar_sync_copy_checking_updates]
                !hasSyncedBefore -> strings.format(
                    R.string.sidebar_sync_copy_first_sync_progress,
                    effectiveCurrent,
                    effectiveTotal
                ) + deletionSuffix(progress, strings) + pendingSuffix
                progress.isFullSync || fullSyncRequested ->
                    strings.format(
                        R.string.sidebar_sync_copy_full_sync_progress,
                        effectiveCurrent,
                        effectiveTotal
                    ) + deletionSuffix(progress, strings) + pendingSuffix
                else -> {
                    val breakdown = changeBreakdown(progress, strings).orEmpty()
                    strings.plural(
                        R.plurals.sidebar_sync_copy_incremental_progress,
                        effectiveTotalCount,
                        effectiveTotal,
                        breakdown,
                        effectiveCurrent
                    ) + deletionSuffix(progress, strings) + pendingSuffix
                }
            }
            SyncStage.FETCHING_DELETED -> strings[R.string.sidebar_sync_copy_fetching_deleted]
            SyncStage.REBUILDING_INDEX -> strings[R.string.sidebar_sync_copy_rebuilding_index]
            else -> strings[R.string.sidebar_sync_copy_syncing]
        }
    }

    /** Snackbar copy after a finished sync (`stage == COMPLETED`). */
    fun completionMessage(
        progress: SyncProgress,
        forceFullSync: Boolean,
        hasSyncedBefore: Boolean = true,
        strings: AppStrings
    ): String {
        val replayed = progress.replayedDuplicateCount.coerceAtLeast(0)
        val pending = progress.pendingParseCount.coerceAtLeast(0)
        val skipped = progress.skippedParseCount.coerceAtLeast(0)
        val deletedCount = progress.deletedCount
        val updated = (progress.totalCount - replayed - pending - skipped).coerceAtLeast(0)
        val updatedTotal = UiCopy.formatCount(updated)
        val deleted = UiCopy.formatCount(deletedCount)
        val deletionSuffix = deletionSuffix(progress, strings)
        val skippedSuffix = skippedParseSuffix(progress, strings)
        val pendingSuffix = pendingParseSuffix(progress, strings)
        return when {
            updated <= 0 && deletedCount <= 0 && pending <= 0 && skipped <= 0 ->
                strings[R.string.sidebar_sync_copy_up_to_date]
            // A skip-only run is not "up to date": the warning must survive.
            updated <= 0 && deletedCount <= 0 && pending <= 0 -> strings.plural(
                R.plurals.sidebar_sync_copy_completion_skipped_parse,
                skipped,
                UiCopy.formatCount(skipped)
            )
            updated <= 0 && deletedCount <= 0 && skipped <= 0 -> strings.plural(
                R.plurals.sidebar_sync_copy_completion_pending_parse,
                pending,
                UiCopy.formatCount(pending)
            )
            updated <= 0 && deletedCount <= 0 -> strings.plural(
                R.plurals.sidebar_sync_copy_completion_skipped_parse,
                skipped,
                UiCopy.formatCount(skipped)
            ) + pendingSuffix
            // A deletion-only run still changed the local library; "已是最新" would hide it.
            updated <= 0 -> strings.plural(
                R.plurals.sidebar_sync_copy_completion_deleted,
                deletedCount,
                deleted
            ) + skippedSuffix + pendingSuffix
            !hasSyncedBefore -> strings.plural(
                R.plurals.sidebar_sync_copy_completion_first_sync,
                updated,
                updatedTotal
            ) + deletionSuffix + skippedSuffix + pendingSuffix
            forceFullSync || progress.isFullSync -> strings.plural(
                R.plurals.sidebar_sync_copy_completion_full_sync,
                updated,
                updatedTotal
            ) + deletionSuffix + skippedSuffix + pendingSuffix
            else -> {
                val breakdown = changeBreakdown(progress, strings).orEmpty()
                strings.plural(
                    R.plurals.sidebar_sync_copy_completion_incremental,
                    updated,
                    updatedTotal,
                    breakdown
                ) + deletionSuffix + skippedSuffix + pendingSuffix
            }
        }
    }

    /**
     * Precedence: running > error (persisted `lastError` or transient `errorMessage`) >
     * unconfigured > ready > never synced.
     */
    fun resolve(
        progress: SyncProgress,
        lastError: String?,
        hasZoteroConfigured: Boolean,
        lastSyncTimestamp: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        strings: AppStrings
    ): SyncStatusPresentation {
        val hasSyncedBefore = lastSyncTimestamp > 0L
        if (progress.isRunning) {
            return SyncStatusPresentation(
                isRunning = true,
                role = SyncDotRole.RUNNING,
                headline = progressLine(
                    progress,
                    hasSyncedBefore = hasSyncedBefore,
                    strings = strings
                ),
                progressFraction = progressFraction(progress)
            )
        }

        val persistedError = lastError?.takeIf { it.isNotBlank() }
        val transientError = progress.errorMessage?.takeIf { it.isNotBlank() }
        if (persistedError != null || transientError != null) {
            return SyncStatusPresentation(
                isRunning = false,
                role = SyncDotRole.ERROR,
                headline = if (persistedError != null) {
                    strings[R.string.sidebar_sync_copy_state_unfinished]
                } else {
                    transientError.orEmpty()
                },
                detail = persistedError ?: transientError
            )
        }
        if (!hasZoteroConfigured) {
            return SyncStatusPresentation(
                isRunning = false,
                role = SyncDotRole.UNCONFIGURED,
                headline = strings[R.string.sidebar_sync_copy_state_unconfigured]
            )
        }
        if (hasSyncedBefore) {
            return SyncStatusPresentation(
                isRunning = false,
                role = SyncDotRole.READY,
                headline = strings.format(
                    R.string.sidebar_sync_copy_last_synced,
                    UiCopy.relativeTimeLabel(lastSyncTimestamp, nowMillis, zone, strings)
                )
            )
        }
        return SyncStatusPresentation(
            isRunning = false,
            role = SyncDotRole.NEVER_SYNCED,
            headline = strings[R.string.sidebar_sync_copy_state_never]
        )
    }
}
