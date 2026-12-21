package io.github.lionelsy.zoteroreader.ui.transfer

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchReport
import io.github.lionelsy.zoteroreader.domain.AppStrings

/**
 * User-facing completion summary for a translation batch. Paper-dimension and file-dimension
 * counts are kept distinct; skipped papers are never reported as failures.
 */
internal fun translationBatchSummary(
    sourceLabel: String,
    report: TranslationBatchReport,
    strings: AppStrings
): String {
    val parts = buildList {
        if (report.succeeded > 0) {
            add(
                strings.format(
                    R.string.translation_batch_summary_success,
                    report.succeededPapers,
                    report.succeeded
                )
            )
        }
        if (report.evicted > 0) {
            add(strings.format(R.string.translation_batch_summary_evicted, report.evicted))
        }
        if (report.failed > 0) {
            add(strings.format(R.string.translation_batch_summary_failed, report.failed))
        }
        if (report.skippedOverLimit > 0) {
            add(strings.format(R.string.translation_batch_summary_skipped_limit, report.skippedOverLimit))
        }
        if (report.skippedUnavailable > 0) {
            add(
                strings.format(
                    R.string.translation_batch_summary_skipped_unavailable,
                    report.skippedUnavailable
                )
            )
        }
        if (report.cancelled > 0) {
            add(strings.format(R.string.translation_batch_summary_cancelled, report.cancelled))
        }
        if (report.noTranslationPapers > 0) {
            add(
                strings.format(
                    R.string.translation_batch_summary_skipped_no_translation,
                    report.noTranslationPapers
                )
            )
        }
        if (report.ambiguousPapers > 0) {
            add(
                strings.format(
                    R.string.translation_batch_summary_skipped_ambiguous,
                    report.ambiguousPapers
                )
            )
        }
        if (report.alreadyOfflinePapers > 0) {
            add(
                strings.format(
                    R.string.translation_batch_summary_skipped_offline,
                    report.alreadyOfflinePapers
                )
            )
        }
        if (isEmpty()) {
            add(strings[R.string.translation_batch_summary_nothing])
        }
    }
    return strings.format(
        R.string.translation_batch_summary_header,
        sourceLabel,
        parts.joinToString(strings[R.string.translation_batch_summary_separator])
    )
}
