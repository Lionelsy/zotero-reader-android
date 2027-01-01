package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.UNLIMITED_CACHE_LIMIT_BYTES
import io.github.lionelsy.zoteroreader.domain.translation.PaperTranslationSelection
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.domain.translation.TranslationSelectionPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TranslationBatchPlanTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class NoopFileService : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> = MutableStateFlow(emptyMap())
        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            error("unused")
        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            error("unused")
        override fun cancelDownload(attachmentKey: String) = Unit
    }

    private fun item(key: String = "ITEM0001") = ItemEntity(
        key = key,
        itemType = "journalArticle",
        title = "Paper $key"
    )

    private fun attachment(
        key: String,
        filename: String,
        itemKey: String = "ITEM0001",
        size: Long = 0L,
        cachePath: String? = null,
        tags: String = "[]"
    ) = AttachmentEntity(
        key = key,
        parentItemKey = itemKey,
        filename = filename,
        contentType = "application/pdf",
        tagsJson = tags,
        cachedSizeBytes = size,
        localCachePath = cachePath
    )

    private fun manager(
        cacheDir: File,
        prefs: AppPreferences = AppPreferences.createForTesting(strings = strings),
        metadata: FakeAttachmentCacheMetadataStore = FakeAttachmentCacheMetadataStore()
    ) = PdfCacheManager(
        cacheRootDir = cacheDir,
        metadataStore = metadata,
        prefs = prefs,
        fileService = NoopFileService(),
        strings = strings
    )

    private fun cachedFile(cacheDir: File, key: String, filename: String, bytes: Int = 100): File {
        val file = File(File(cacheDir, key).apply { mkdirs() }, filename)
        file.writeBytes(ByteArray(bytes) { 0x25 })
        return file
    }

    @Test
    fun monoFirstPlanReportsPaperAndFileDimensionsSeparately() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val paper = item()
        val original = attachment("TRAN0010", "Paper.pdf")
        val mono = attachment("TRAN0011", "Paper_zh-CN_mono.pdf", size = 1200L)
        val dual = attachment("TRAN0012", "Paper_zh-CN_dual.pdf", size = 2400L)
        val plan = manager(cacheDir).planTranslationBatch(
            TranslationBatchRequest(
                papers = listOf(TranslationPaperInput(paper, listOf(original, mono, dual))),
                policy = TranslationSelectionPolicy()
            ),
            localOnly = false
        ).getOrThrow()

        assertEquals(1, plan.selectedPaperCount)
        assertEquals(1, plan.papersWithTranslation)
        assertEquals(0, plan.papersWithoutTranslation)
        assertEquals(0, plan.papersAmbiguous)
        assertEquals(0, plan.papersAlreadyOffline)
        assertEquals("one file per paper under MONO_FIRST", 1, plan.targetFileCount)
        assertEquals(1, plan.filesToDownload)
        assertEquals(0, plan.alreadyOfflineFiles)
        assertEquals(1200L, plan.estimatedDownloadBytes)
        assertEquals(1, plan.papersToDownload)
        assertEquals(1, plan.targets.size)
        assertEquals(1, plan.downloadTargets.size)
        val target = plan.downloadTargets.single()
        assertEquals("TRAN0011", target.attachment.key)
        assertEquals(TranslationEvidence.FILENAME_MARKER, target.evidence)
        assertEquals(TranslationFormat.MONO, target.format)
        assertEquals("_zh-CN_mono", target.marker)
        assertTrue(plan.optionSummary.formatChoiceRelevant)
        assertEquals(1, plan.optionSummary.maxFilesPerPaper)
        assertEquals(TranslationDownloadScope.TRANSLATIONS_ONLY, plan.optionSummary.scope)
        assertEquals(TranslationFormatPreference.MONO_FIRST, plan.optionSummary.formatPreference)
        assertTrue(plan.preview.single() is PaperTranslationSelection.Selected)
    }

    @Test
    fun bothPreferenceCountsTwoFilesForOnePaper() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val paper = item()
        val mono = attachment("TRAN0021", "Paper_zh-CN_mono.pdf", size = 1000L)
        val dual = attachment("TRAN0022", "Paper_zh-CN_dual.pdf", size = 2000L)
        val plan = manager(cacheDir).planTranslationBatch(
            TranslationBatchRequest(
                listOf(TranslationPaperInput(paper, listOf(mono, dual))),
                TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.BOTH)
            ),
            localOnly = false
        ).getOrThrow()

        assertEquals(1, plan.selectedPaperCount)
        assertEquals(1, plan.papersWithTranslation)
        assertEquals(2, plan.targetFileCount)
        assertEquals(2, plan.filesToDownload)
        assertEquals("two files still belong to one paper", 1, plan.papersToDownload)
        assertEquals(3000L, plan.estimatedDownloadBytes)
        assertEquals(2, plan.optionSummary.maxFilesPerPaper)
        assertEquals(listOf("TRAN0021", "TRAN0022"), plan.downloadTargets.map { it.attachment.key })
        assertEquals(listOf(TranslationFormat.MONO, TranslationFormat.DUAL), plan.downloadTargets.map { it.format })
    }

    @Test
    fun missingRecordedSizeUsesTheConfiguredFallbackEstimate() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val manager = manager(cacheDir).apply { estimatedPdfBytes = 4321L }
        val plan = manager.planTranslationBatch(
            TranslationBatchRequest(
                listOf(
                    TranslationPaperInput(
                        item(),
                        listOf(attachment("TRAN0031", "Paper_zh-CN_mono.pdf"))
                    )
                )
            ),
            localOnly = false
        ).getOrThrow()
        assertEquals(4321L, plan.estimatedDownloadBytes)
    }

    @Test
    fun offlineTargetsAreFilteredWithoutUnderCountingFilesOrPapers() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val monoFile = cachedFile(cacheDir, "TRAN0041", "Paper_zh-CN_mono.pdf", 80)
        val mono = attachment(
            "TRAN0041",
            "Paper_zh-CN_mono.pdf",
            size = 80L,
            cachePath = monoFile.absolutePath
        )
        val dual = attachment("TRAN0042", "Paper_zh-CN_dual.pdf", size = 120L)
        val manager = manager(cacheDir)

        val onlyOffline = manager.planTranslationBatch(
            TranslationBatchRequest(listOf(TranslationPaperInput(item(), listOf(mono))), TranslationSelectionPolicy()),
            localOnly = false
        ).getOrThrow()
        assertEquals(1, onlyOffline.targetFileCount)
        assertEquals(0, onlyOffline.filesToDownload)
        assertEquals(1, onlyOffline.alreadyOfflineFiles)
        assertEquals(1, onlyOffline.papersAlreadyOffline)
        assertEquals(0, onlyOffline.papersToDownload)
        assertTrue(onlyOffline.downloadTargets.isEmpty())
        assertEquals(0L, onlyOffline.estimatedDownloadBytes)

        val partialBoth = manager.planTranslationBatch(
            TranslationBatchRequest(
                listOf(TranslationPaperInput(item(), listOf(mono, dual))),
                TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.BOTH)
            ),
            localOnly = false
        ).getOrThrow()
        assertEquals(2, partialBoth.targetFileCount)
        assertEquals(1, partialBoth.filesToDownload)
        assertEquals(1, partialBoth.alreadyOfflineFiles)
        assertEquals(0, partialBoth.papersAlreadyOffline)
        assertEquals(1, partialBoth.papersToDownload)
        assertEquals(listOf("TRAN0042"), partialBoth.downloadTargets.map { it.attachment.key })
        assertEquals(120L, partialBoth.estimatedDownloadBytes)
    }

    @Test
    fun budgetEstimatorUsesSharedFiniteAndUnlimitedSemanticsWithSaturation() {
        val finite = CacheBudgetEstimator.compute(
            estimatedDownloadBytes = 500,
            currentCacheBytes = 600,
            cacheLimitBytes = 1000
        )
        assertEquals(600, finite.currentCacheBytes)
        assertEquals(400, finite.availableCacheBytes)
        assertTrue(finite.exceedsCacheLimit)
        assertEquals(400L, finite.downloadBudgetBytes)

        val fits = CacheBudgetEstimator.compute(400, 600, 1000)
        assertFalse(fits.exceedsCacheLimit)

        val unlimitedSentinel = CacheBudgetEstimator.compute(500, 600, UNLIMITED_CACHE_LIMIT_BYTES)
        assertFalse(unlimitedSentinel.exceedsCacheLimit)
        assertEquals(Long.MAX_VALUE, unlimitedSentinel.availableCacheBytes)
        assertNull(unlimitedSentinel.downloadBudgetBytes)

        val zeroLimit = CacheBudgetEstimator.compute(500, 600, 0)
        assertFalse(zeroLimit.exceedsCacheLimit)
        assertNull(zeroLimit.downloadBudgetBytes)

        assertEquals(Long.MAX_VALUE, CacheBudgetEstimator.addSaturated(Long.MAX_VALUE - 5, 10))
        assertEquals(15, CacheBudgetEstimator.addSaturated(10, 5))
        assertEquals(10, CacheBudgetEstimator.addSaturated(10, -5))
        assertEquals(400L, CacheBudgetEstimator.clampToFreeNow(900, 600, 1000))
        assertEquals(900L, CacheBudgetEstimator.clampToFreeNow(900, 600, UNLIMITED_CACHE_LIMIT_BYTES))
        assertNull(CacheBudgetEstimator.clampToFreeNow(null, 600, 1000))
    }

    @Test
    fun planUsesLiveCacheSpaceAndWarnsInsteadOfSilentlyDroppingOverLimitFiles() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        cachedFile(cacheDir, "OLDF0001", "old.pdf", 60)
        val manager = manager(cacheDir).apply { cacheLimitProvider = { 100L } }
        val attachment = attachment("TRAN0051", "Paper_zh-CN_mono.pdf", size = 50L)
        val plan = manager.planTranslationBatch(
            TranslationBatchRequest(listOf(TranslationPaperInput(item(), listOf(attachment)))),
            localOnly = false
        ).getOrThrow()
        assertEquals(60L, plan.currentCacheBytes)
        assertEquals(100L, plan.cacheLimitBytes)
        assertEquals(40L, plan.availableCacheBytes)
        assertTrue(plan.exceedsCacheLimit)
        assertEquals(40L, plan.downloadBudgetBytes)
        assertEquals("over-limit files stay in the plan; execution enforces the clamped budget", 1, plan.filesToDownload)

        manager.cacheLimitProvider = { UNLIMITED_CACHE_LIMIT_BYTES }
        val unlimited = manager.planTranslationBatch(
            TranslationBatchRequest(listOf(TranslationPaperInput(item(), listOf(attachment)))),
            localOnly = false
        ).getOrThrow()
        assertFalse(unlimited.exceedsCacheLimit)
        assertEquals(Long.MAX_VALUE, unlimited.availableCacheBytes)
        assertNull(unlimited.downloadBudgetBytes)
    }

    @Test
    fun directMirrorLocalOnlyMarksMissingFilesUnavailableAndMirroredFilesOffline() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = mirrorDir.absolutePath
        }
        val manager = manager(cacheDir, prefs)
        val attachment = attachment("TRAN0061", "Paper_zh-CN_mono.pdf", size = 500L)
        val request = TranslationBatchRequest(listOf(TranslationPaperInput(item(), listOf(attachment))))

        val missing = manager.planTranslationBatch(request, localOnly = true).getOrThrow()
        assertEquals("known unavailable files are warned, not counted as queued downloads", 0, missing.filesToDownload)
        assertEquals(1, missing.unavailableInLocalFolder)
        assertEquals("folder-only missing files must not consume a download budget estimate", 0L, missing.estimatedDownloadBytes)
        assertTrue(missing.exceedsCacheLimit.not())
        assertEquals(1, missing.targetFileCount)
        assertTrue(missing.downloadTargets.isEmpty())
        assertEquals(0, missing.papersToDownload)

        val mirrorFile = File(File(mirrorDir, "TRAN0061").apply { mkdirs() }, "Paper_zh-CN_mono.pdf")
        mirrorFile.writeBytes(ByteArray(500) { 0x25 })
        val offline = manager.planTranslationBatch(request, localOnly = true).getOrThrow()
        assertEquals(0, offline.filesToDownload)
        assertEquals(0, offline.unavailableInLocalFolder)
        assertEquals(1, offline.alreadyOfflineFiles)
        assertEquals(1, offline.papersAlreadyOffline)
        assertTrue(offline.downloadTargets.isEmpty())
    }

    @Test
    fun safLocalOnlyProbeUsesTheSameUnavailableSemanticsAsExecution() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = "content://tree/test"
        }
        val probe = object : OneDriveFileService, LocalMirrorAvailabilityProbe {
            override val downloadStates: StateFlow<Map<String, DownloadState>> = MutableStateFlow(emptyMap())
            override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> = error("unused")
            override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> = error("unused")
            override fun cancelDownload(attachmentKey: String) = Unit
            override suspend fun hasLocalMirrorCopyForPrefetch(attachment: AttachmentEntity): Boolean = false
        }
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = FakeAttachmentCacheMetadataStore(),
            prefs = prefs,
            fileService = probe,
            strings = strings
        )
        val plan = manager.planTranslationBatch(
            TranslationBatchRequest(
                listOf(TranslationPaperInput(item(), listOf(attachment("TRAN0091", "Paper_zh-CN_mono.pdf", size = 500L))))
            ),
            localOnly = true
        ).getOrThrow()
        assertEquals(1, plan.unavailableInLocalFolder)
        assertEquals(0, plan.filesToDownload)
        assertTrue(plan.downloadTargets.isEmpty())
        assertEquals(0L, plan.estimatedDownloadBytes)
    }

    @Test
    fun fallbackOriginalsAreSelectedNotCountedAsSkippedAndAmbiguousOriginalsAreAmbiguous() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val manager = manager(cacheDir)
        val fallbackItem = item("ITEM0001")
        val fallbackOriginal = attachment("TRAN0071", "Paper.pdf", itemKey = "ITEM0001")
        val ambiguousItem = item("ITEM0002")
        val ambiguousA = attachment("TRAN0072", "PaperA.pdf", itemKey = "ITEM0002")
        val ambiguousB = attachment("TRAN0073", "PaperB.pdf", itemKey = "ITEM0002")
        val noPdfItem = item("ITEM0003")
        val supplement = attachment("TRAN0074", "Paper_supplementary.pdf", itemKey = "ITEM0003")

        val plan = manager.planTranslationBatch(
            TranslationBatchRequest(
                papers = listOf(
                    TranslationPaperInput(fallbackItem, listOf(fallbackOriginal)),
                    TranslationPaperInput(ambiguousItem, listOf(ambiguousA, ambiguousB)),
                    TranslationPaperInput(noPdfItem, listOf(supplement))
                ),
                policy = TranslationSelectionPolicy(scope = TranslationDownloadScope.FALLBACK_TO_ORIGINAL)
            ),
            localOnly = false
        ).getOrThrow()

        assertEquals(3, plan.selectedPaperCount)
        assertEquals(0, plan.papersWithTranslation)
        assertEquals("selected fallback original is not a no-translation skip", 1, plan.papersWithoutTranslation)
        assertEquals("two live originals are ambiguous", 1, plan.papersAmbiguous)
        assertEquals(1, plan.targetFileCount)
        assertEquals(listOf("TRAN0071"), plan.downloadTargets.map { it.attachment.key })
        assertEquals(null, plan.preview[0].let { (it as PaperTranslationSelection.Selected).evidence })
    }

    @Test
    fun allPdfsScopeIncludesEverythingAndReportsMaxFilesAsOne() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val manager = manager(cacheDir)
        val original = attachment("TRAN0081", "Paper.pdf")
        val mono = attachment("TRAN0082", "Paper_zh-CN_mono.pdf")
        val supplement = attachment("TRAN0083", "Paper_supplementary.pdf")
        val plan = manager.planTranslationBatch(
            TranslationBatchRequest(
                papers = listOf(TranslationPaperInput(item(), listOf(original, mono, supplement))),
                policy = TranslationSelectionPolicy(
                    formatPreference = TranslationFormatPreference.BOTH,
                    scope = TranslationDownloadScope.ALL_PDFS
                )
            ),
            localOnly = false
        ).getOrThrow()
        assertEquals(3, plan.targetFileCount)
        assertEquals(3, plan.filesToDownload)
        assertEquals(0, plan.papersWithoutTranslation)
        assertEquals(0, plan.papersWithTranslation)
        assertEquals(1, plan.optionSummary.maxFilesPerPaper)
        assertEquals(TranslationDownloadScope.ALL_PDFS, plan.optionSummary.scope)
    }

    @Test
    fun aDottedCapitalIInTheNameDoesNotFailTheWholeBatchPlan() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dottedItem = item("ITEM0001")
        val dottedMono = attachment("TRAN0001", "\u0130stanbul_mono.pdf", itemKey = "ITEM0001")
        val healthyItem = item("ITEM0002")
        val healthyMono = attachment("TRAN0002", "Paper_zh-CN_mono.pdf", itemKey = "ITEM0002")
        val plan = manager(cacheDir).planTranslationBatch(
            TranslationBatchRequest(
                papers = listOf(
                    TranslationPaperInput(dottedItem, listOf(dottedMono)),
                    TranslationPaperInput(healthyItem, listOf(healthyMono))
                ),
                policy = TranslationSelectionPolicy()
            ),
            localOnly = false
        ).getOrThrow()

        assertEquals(
            "a U+0130 file name must not abort planning for the whole batch",
            listOf("TRAN0001", "TRAN0002"),
            plan.downloadTargets.map { it.attachment.key }
        )
        val dottedTarget = plan.downloadTargets.first { it.attachment.key == "TRAN0001" }
        assertEquals(
            "the dotted-capital-I file is selected by its filename marker",
            TranslationEvidence.FILENAME_MARKER,
            dottedTarget.evidence
        )
        assertEquals(
            "a name with U+0130 is formatted MONO",
            TranslationFormat.MONO,
            dottedTarget.format
        )
        assertEquals(
            "the marker must be _mono from the original name, not a shifted slice",
            "_mono",
            dottedTarget.marker
        )
        val healthyTarget = plan.downloadTargets.first { it.attachment.key == "TRAN0002" }
        assertEquals(
            "the healthy paper stays selected by its filename marker",
            TranslationEvidence.FILENAME_MARKER,
            healthyTarget.evidence
        )
        assertEquals(
            "Paper_zh-CN_mono.pdf is formatted MONO",
            TranslationFormat.MONO,
            healthyTarget.format
        )
        assertEquals("_zh-CN_mono", healthyTarget.marker)
    }
}
