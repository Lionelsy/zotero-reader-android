package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.domain.translation.PaperTranslationSelection
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.domain.translation.TranslationSelectionPolicy

/** One active paper with all its attachments and optional manual original/translation pair. */
data class TranslationPaperInput(
    val item: ItemEntity,
    val attachments: List<AttachmentEntity>,
    val manualPair: BilingualPairEntity? = null
)

data class TranslationBatchRequest(
    val papers: List<TranslationPaperInput>,
    val policy: TranslationSelectionPolicy = TranslationSelectionPolicy()
)

/** One concrete PDF selected for a translation batch. */
data class TranslationAttachmentTarget(
    val itemKey: String,
    val itemTitle: String,
    val attachment: AttachmentEntity,
    val evidence: TranslationEvidence?,
    val format: TranslationFormat,
    val marker: String? = null
)

data class TranslationBatchOptionSummary(
    val scope: TranslationDownloadScope = TranslationDownloadScope.TRANSLATIONS_ONLY,
    val formatPreference: TranslationFormatPreference = TranslationFormatPreference.MONO_FIRST,
    /** True when the format-preference pill is relevant to this batch (multiple formats exist). */
    val formatChoiceRelevant: Boolean = false,
    /** 2 when the policy can download mono and dual for one paper, otherwise 1. */
    val maxFilesPerPaper: Int = 1
)

/**
 * Pre-download plan for one translation batch. Paper counts are paper-dimension values; every
 * `*Files`/`targetFileCount`/`filesToDownload`/`alreadyOfflineFiles` field is file-dimension.
 */
data class TranslationBatchPlan(
    val selectedPaperCount: Int,
    val papersWithTranslation: Int,
    val papersWithoutTranslation: Int,
    val papersAmbiguous: Int,
    val papersAlreadyOffline: Int,
    val targetFileCount: Int,
    val filesToDownload: Int,
    val alreadyOfflineFiles: Int,
    val estimatedDownloadBytes: Long,
    val currentCacheBytes: Long,
    val cacheLimitBytes: Long,
    val availableCacheBytes: Long,
    val exceedsCacheLimit: Boolean,
    val downloadBudgetBytes: Long?,
    val optionSummary: TranslationBatchOptionSummary,
    val preview: List<PaperTranslationSelection>,
    val targets: List<TranslationAttachmentTarget> = emptyList(),
    val downloadTargets: List<TranslationAttachmentTarget> = emptyList(),
    val unavailableInLocalFolder: Int = 0
) {
    /** Papers that have at least one file left to download (excludes already-offline-only papers). */
    val papersToDownload: Int
        get() = downloadTargets.map { it.itemKey }.distinct().size
}

enum class TranslationItemState {
    QUEUED,
    RUNNING,
    SKIPPED_OFFLINE,
    SKIPPED_OVER_LIMIT,
    SKIPPED_UNAVAILABLE,
    SUCCEEDED,
    FAILED,
    CANCELLED
}

data class TranslationItemProgress(
    val itemKey: String,
    val attachmentKey: String,
    val state: TranslationItemState,
    val message: String? = null
)

data class TranslationBatchExecutionRequest(
    val targets: List<TranslationAttachmentTarget>,
    val policy: TranslationSelectionPolicy = TranslationSelectionPolicy(),
    val batchId: String? = null,
    val batchLabel: String? = null,
    val localOnly: Boolean = false,
    val protectedAttachmentKey: String? = null,
    /** Resolves the reader's current attachment key again at final eviction time. */
    val protectedAttachmentKeyProvider: (() -> String?)? = null,
    val maxNewCacheBytes: Long? = null,
    val selectedPaperCount: Int = targets.map { it.itemKey }.distinct().size,
    val noTranslationPapers: Int = 0,
    val ambiguousPapers: Int = 0,
    val alreadyOfflineFiles: Int = 0,
    val alreadyOfflinePapers: Int = 0
)

/**
 * Final result of one translation batch. File counts are on the file dimension and always
 * classify every planned target: `retainedCache + mirrored + evicted + failed + skippedOverLimit
 * + skippedUnavailable + cancelled == plannedFileCount`. `noTranslationPapers` /
 * `ambiguousPapers` / `alreadyOfflineFiles` are carried from the plan, not file outcomes.
 */
data class TranslationBatchReport(
    val selectedPaperCount: Int,
    val plannedFileCount: Int,
    val noTranslationPapers: Int,
    val ambiguousPapers: Int,
    val alreadyOfflineFiles: Int,
    val retainedCache: Int,
    val mirrored: Int,
    val evicted: Int,
    val failed: Int,
    val skippedOverLimit: Int,
    val cancelled: Int,
    val stoppedBySourceFailure: Boolean = false,
    val skippedUnavailable: Int = 0,
    val alreadyOfflinePapers: Int = 0,
    val succeededPapers: Int = 0
) {
    val succeeded: Int get() = retainedCache + mirrored
}

/** Optional service contract implemented by [PdfCacheManager]. */
interface TranslationBatchPrefetchService {
    suspend fun planTranslationBatch(
        request: TranslationBatchRequest,
        localOnly: Boolean
    ): Result<TranslationBatchPlan>

    suspend fun prefetchTranslationBatch(
        request: TranslationBatchExecutionRequest,
        onProgress: (completed: Int, total: Int, itemKey: String) -> Unit,
        onItemState: (TranslationItemProgress) -> Unit = {}
    ): Result<TranslationBatchReport>
}
