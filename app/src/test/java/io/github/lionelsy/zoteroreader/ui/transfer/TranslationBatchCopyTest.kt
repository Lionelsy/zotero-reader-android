package io.github.lionelsy.zoteroreader.ui.transfer

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchReport
import io.github.lionelsy.zoteroreader.ui.BATCH_CONFIRM_DEBOUNCE_MS
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationBatchCopyTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private fun report(
        selectedPaperCount: Int = 1,
        plannedFileCount: Int = 0,
        noTranslationPapers: Int = 0,
        ambiguousPapers: Int = 0,
        alreadyOfflineFiles: Int = 0,
        retainedCache: Int = 0,
        mirrored: Int = 0,
        evicted: Int = 0,
        failed: Int = 0,
        skippedOverLimit: Int = 0,
        cancelled: Int = 0,
        stoppedBySourceFailure: Boolean = false,
        skippedUnavailable: Int = 0,
        alreadyOfflinePapers: Int = 0,
        succeededPapers: Int = 0
    ) = TranslationBatchReport(
        selectedPaperCount = selectedPaperCount,
        plannedFileCount = plannedFileCount,
        noTranslationPapers = noTranslationPapers,
        ambiguousPapers = ambiguousPapers,
        alreadyOfflineFiles = alreadyOfflineFiles,
        retainedCache = retainedCache,
        mirrored = mirrored,
        evicted = evicted,
        failed = failed,
        skippedOverLimit = skippedOverLimit,
        cancelled = cancelled,
        stoppedBySourceFailure = stoppedBySourceFailure,
        skippedUnavailable = skippedUnavailable,
        alreadyOfflinePapers = alreadyOfflinePapers,
        succeededPapers = succeededPapers
    )

    @Test
    fun chineseSummarySeparatesPapersAndFilesAndListsEverySkipCategory() {
        val summary = translationBatchSummary(
            "已选 3 篇",
            report(
                selectedPaperCount = 3,
                plannedFileCount = 5,
                retainedCache = 2,
                mirrored = 1,
                succeededPapers = 2,
                failed = 1,
                evicted = 1,
                skippedOverLimit = 1,
                skippedUnavailable = 1,
                cancelled = 1,
                noTranslationPapers = 2,
                ambiguousPapers = 1,
                alreadyOfflinePapers = 1
            ),
            chinese
        )
        assertTrue(summary.startsWith("翻译版下载「已选 3 篇」："))
        assertEquals(
            chinese.format(R.string.translation_batch_summary_success, 2, 3),
            "已离线 2 篇（3 个文件）"
        )
        assertTrue(summary.contains(chinese.format(R.string.translation_batch_summary_success, 2, 3)))
        assertTrue(summary.contains(chinese.format(R.string.translation_batch_summary_failed, 1)))
        assertTrue(summary.contains(chinese.format(R.string.translation_batch_summary_evicted, 1)))
        assertTrue(summary.contains(chinese.format(R.string.translation_batch_summary_skipped_limit, 1)))
        assertTrue(summary.contains(chinese.format(R.string.translation_batch_summary_skipped_unavailable, 1)))
        assertTrue(summary.contains(chinese.format(R.string.translation_batch_summary_cancelled, 1)))
        assertTrue(summary.contains(chinese.format(R.string.translation_batch_summary_skipped_no_translation, 2)))
        assertTrue(summary.contains(chinese.format(R.string.translation_batch_summary_skipped_ambiguous, 1)))
        assertTrue(summary.contains(chinese.format(R.string.translation_batch_summary_skipped_offline, 1)))
        assertTrue(summary.contains("；"))
    }

    @Test
    fun skippedOnlySummaryIsNotAFailureAndEmptySummarySaysNothingToDownload() {
        val skipped = translationBatchSummary(
            "Collection A",
            report(selectedPaperCount = 2, noTranslationPapers = 1, ambiguousPapers = 1, alreadyOfflinePapers = 1),
            chinese
        )
        assertTrue(skipped.contains(chinese.format(R.string.translation_batch_summary_skipped_no_translation, 1)))
        assertTrue(skipped.contains(chinese.format(R.string.translation_batch_summary_skipped_ambiguous, 1)))
        assertTrue(skipped.contains(chinese.format(R.string.translation_batch_summary_skipped_offline, 1)))
        assertFalse(skipped.contains(chinese.format(R.string.translation_batch_summary_failed, 1)))

        val empty = translationBatchSummary("Collection A", report(), chinese)
        assertTrue(empty.contains(chinese[R.string.translation_batch_summary_nothing]))
    }

    @Test
    fun englishSummaryUsesEnglishCopyAndItsQuotedSeparator() {
        val summary = translationBatchSummary(
            "3 selected",
            report(
                selectedPaperCount = 3,
                plannedFileCount = 2,
                retainedCache = 2,
                succeededPapers = 1,
                failed = 1,
                noTranslationPapers = 1
            ),
            english
        )
        assertTrue(summary.startsWith("Translation download \"3 selected\": "))
        assertTrue(summary.contains(english.format(R.string.translation_batch_summary_success, 1, 2)))
        assertTrue(summary.contains(english.format(R.string.translation_batch_summary_failed, 1)))
        assertEquals("; ", english[R.string.translation_batch_summary_separator])
        assertTrue(summary.contains(english[R.string.translation_batch_summary_separator]))
        assertTrue(summary.contains(english.format(R.string.translation_batch_summary_skipped_no_translation, 1)))
    }

    @Test
    fun confirmCardCanStartOnlyWithAConfirmedUpdatablePlanContainingTargets() {
        val plan = io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchPlan(
            selectedPaperCount = 1,
            papersWithTranslation = 1,
            papersWithoutTranslation = 0,
            papersAmbiguous = 0,
            papersAlreadyOffline = 0,
            targetFileCount = 1,
            filesToDownload = 1,
            alreadyOfflineFiles = 0,
            estimatedDownloadBytes = 100,
            currentCacheBytes = 0,
            cacheLimitBytes = 0,
            availableCacheBytes = Long.MAX_VALUE,
            exceedsCacheLimit = false,
            downloadBudgetBytes = null,
            optionSummary = io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchOptionSummary(
                scope = TranslationDownloadScope.TRANSLATIONS_ONLY,
                formatPreference = TranslationFormatPreference.MONO_FIRST
            ),
            preview = emptyList(),
            downloadTargets = listOf(
                io.github.lionelsy.zoteroreader.data.onedrive.TranslationAttachmentTarget(
                    itemKey = "ITEM0001",
                    itemTitle = "Paper",
                    attachment = io.github.lionelsy.zoteroreader.data.db.AttachmentEntity(
                        key = "TRAN0001",
                        parentItemKey = "ITEM0001",
                        filename = "Paper_zh-CN_mono.pdf",
                        contentType = "application/pdf"
                    ),
                    evidence = io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence.FILENAME_MARKER,
                    format = io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat.MONO
                )
            )
        )
        val base = BatchDownloadConfirmState(
            requestId = 1L,
            sourceLabel = "3 selected",
            plan = plan,
            scope = TranslationDownloadScope.TRANSLATIONS_ONLY,
            formatPreference = TranslationFormatPreference.MONO_FIRST
        )
        assertTrue(base.canStart)
        assertFalse(base.copy(updating = true).canStart)
        assertFalse(base.copy(errorMessage = "failed").canStart)
        assertFalse(base.copy(plan = plan.copy(downloadTargets = emptyList())).canStart)
        assertEquals(1_000L, BATCH_CONFIRM_DEBOUNCE_MS)
    }
}
