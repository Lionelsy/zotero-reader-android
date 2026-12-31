package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchPlan
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReport
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import io.github.lionelsy.zoteroreader.ui.detail.formatBytes
import io.github.lionelsy.zoteroreader.sync.transfer.TransferCancelReason
import io.github.lionelsy.zoteroreader.util.ExternalPdfOpener

internal fun transferCancelNoticeMessage(
    notice: io.github.lionelsy.zoteroreader.sync.transfer.TransferNotice,
    strings: AppStrings
): String = when (notice.reason) {
    TransferCancelReason.SYSTEM_TIMEOUT -> strings[R.string.transfer_system_timeout_notice]
    else -> strings[R.string.viewmodel_prefetch_cancelled]
}

/** User-facing summary of a completed prefetch; testable without Android/Room. */
internal fun prefetchSummary(collectionName: String, report: PrefetchReport, strings: AppStrings): String {
    val parts = buildList {
        add(
            strings.plural(
                R.plurals.viewmodel_prefetch_summary_available,
                report.available,
                report.available,
                report.retainedCache,
                report.mirrored
            )
        )
        if (report.evicted > 0) {
            add(strings.plural(R.plurals.viewmodel_prefetch_summary_evicted, report.evicted, report.evicted))
        }
        if (report.failed > 0) {
            add(strings.plural(R.plurals.viewmodel_prefetch_summary_failed, report.failed, report.failed))
        }
        if (report.skippedOverLimit > 0) {
            add(
                strings.plural(
                    R.plurals.viewmodel_prefetch_summary_skipped_limit,
                    report.skippedOverLimit,
                    report.skippedOverLimit
                )
            )
        }
    }
    return strings.format(
        R.string.viewmodel_prefetch_summary_header,
        collectionName,
        parts.joinToString(strings[R.string.viewmodel_prefetch_summary_separator])
    )
}

/**
 * User-facing prompt shown before a prefetch whose estimated download volume exceeds the cache
 * budget; the completed message fills R.string.viewmodel_prefetch_limit_prompt with the
 * collection name, [PrefetchPlan.toCacheCount], and the formatted estimated and available sizes.
 */
internal fun prefetchLimitPromptMessage(
    collectionName: String,
    plan: PrefetchPlan,
    strings: AppStrings
): String = strings.format(
    R.string.viewmodel_prefetch_limit_prompt,
    collectionName,
    plan.toCacheCount,
    formatBytes(plan.estimatedDownloadBytes),
    formatBytes(plan.availableCacheBytes)
)

/**
 * The user's own sign-out of OneDrive, and what to tell them about it.
 *
 * This goes through [OneDriveAuthService.signOutForGood], never through plain `signOut()`: only
 * the button in Settings is a deletion the user asked for, and only that one may cost the saved
 * credentials when the secure store cannot write it. The plain confirmation is the whole truth
 * while the store kept persisting, and when it was not persisting and nothing readable was left
 * behind by an earlier launch: then this sign-out changed nothing a later launch could read.
 * When it had to give that up, the Zotero Key will be asked for again, the sign-out may even come
 * back with the next launch, and the notice stays on screen until it is dismissed, ahead of
 * whatever else is waiting: it is the only place that says so at the moment, and the storage
 * diagnostics in Settings do not survive a restart.
 */
internal suspend fun signOutOneDriveFromSettings(
    auth: OneDriveAuthService,
    strings: AppStrings
): UiSnackbar {
    val outcome = auth.signOutForGood()
    val template = when (outcome) {
        OneDriveSignOut.SIGNED_OUT -> return UiSnackbar(strings[R.string.viewmodel_onedrive_signed_out])
        OneDriveSignOut.SAVED_CREDENTIALS_CLEARED -> R.string.viewmodel_onedrive_signed_out_storage_cleared
        OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND -> R.string.viewmodel_onedrive_signed_out_storage_left_behind
        OneDriveSignOut.SAVED_CREDENTIALS_LEFT_UNRECORDED ->
            R.string.viewmodel_onedrive_signed_out_storage_left_unrecorded
    }
    // The last two differ only in what the next launch will do, which is whether the disk took the
    // record of the wipe. A retry is promised only while that is known to be on the disk.
    val retry = when (outcome) {
        OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND -> R.string.viewmodel_onedrive_sign_out_retry_promised
        OneDriveSignOut.SAVED_CREDENTIALS_LEFT_UNRECORDED -> R.string.viewmodel_onedrive_sign_out_retry_not_promised
        else -> null
    }
    val message = if (retry != null) strings.format(template, strings[retry]) else strings[template]
    return UiSnackbar(message = message, persistent = true, mustRead = true)
}

/**
 * Hands the Settings sign-out report to the snackbar queue. Kept apart from [MainViewModel] so the
 * hand-off can run on the plain JVM, where the ViewModel cannot be built.
 */
internal suspend fun enqueueOneDriveSignOutNotice(
    auth: OneDriveAuthService,
    strings: AppStrings,
    queue: SnackbarQueue
) {
    queue.enqueue(signOutOneDriveFromSettings(auth, strings))
}

/**
 * Where [MainViewModel.openExternalUrl] sends one address, decided before any Intent is built.
 *
 * A note's `mailto:` link must keep its scheme: prefixing it with `https://` produced
 * `https://mailto:…`, which no app can open. It is only accepted after the mail-specific
 * validation in [ExternalPdfOpener.openEmail]. Everything without an `http(s)` scheme is accepted
 * only as a bare DOI, a `doi:` value or a bare domain, which the opener resolves to `https://`;
 * every other scheme is rejected without being rewritten.
 */
internal sealed interface ExternalUrlOpenPlan {
    data class Web(val url: String) : ExternalUrlOpenPlan
    data class Email(val mailtoUrl: String) : ExternalUrlOpenPlan
    data object Unsupported : ExternalUrlOpenPlan
}

internal fun resolveExternalUrlOpenPlan(raw: String): ExternalUrlOpenPlan {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ExternalUrlOpenPlan.Unsupported
    val mailto = ExternalPdfOpener.normalizeSafeMailtoUrl(trimmed)
    if (mailto != null) return ExternalUrlOpenPlan.Email(mailto)
    if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        return ExternalUrlOpenPlan.Web(trimmed)
    }
    val normalized = ExternalPdfOpener.normalizeSafeExternalUrl(trimmed)
        ?: return ExternalUrlOpenPlan.Unsupported
    return ExternalUrlOpenPlan.Web(normalized)
}
