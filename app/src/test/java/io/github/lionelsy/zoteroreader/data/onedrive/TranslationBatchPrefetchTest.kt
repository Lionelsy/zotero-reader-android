package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.domain.translation.TranslationSelectionPolicy
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationBatchPrefetchTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeTranslationService(
        private val cacheDir: File,
        private val mirrorDir: File,
        private val metadata: FakeAttachmentCacheMetadataStore
    ) : OneDriveFileService, PrefetchFileResolver, BudgetedPrefetchFileResolver,
        AttachmentResolutionProvenance {

        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        val calls = mutableListOf<String>()
        val failures = mutableMapOf<String, Throwable>()
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val sources = mutableMapOf<String, AttachmentResolutionSource>()
        val protectedKeysSeen = mutableListOf<Pair<String, Set<String>>>()
        var mirrorKeys: Set<String> = emptySet()

        override fun lastResolutionSource(attachmentKey: String): AttachmentResolutionSource? =
            sources[attachmentKey]

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            resolve(attachment, budget = null, mirroredAllowed = true)

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) = Unit

        override suspend fun ensureCachedForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: Long?
        ): Result<File> {
            protectedKeysSeen += attachment.key to protectedAttachmentKeys
            return resolve(attachment, budget = null, mirroredAllowed = true)
        }

        override suspend fun ensureLocalMirrorForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>
        ): Result<File> {
            protectedKeysSeen += attachment.key to protectedAttachmentKeys
            return resolve(attachment, budget = null, mirroredAllowed = false)
        }

        override suspend fun ensureCachedForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: PrefetchDownloadBudget
        ): Result<File> {
            protectedKeysSeen += attachment.key to protectedAttachmentKeys
            return resolve(attachment, budget = prefetchBudget, mirroredAllowed = true)
        }

        override suspend fun ensureLocalMirrorForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: PrefetchDownloadBudget
        ): Result<File> {
            protectedKeysSeen += attachment.key to protectedAttachmentKeys
            return resolve(attachment, budget = prefetchBudget, mirroredAllowed = false)
        }

        private suspend fun resolve(
            attachment: AttachmentEntity,
            budget: PrefetchDownloadBudget?,
            mirroredAllowed: Boolean
        ): Result<File> {
            calls += attachment.key
            gates[attachment.key]?.await()
            failures[attachment.key]?.let { return Result.failure(it) }
            val isMirror = mirroredAllowed && attachment.key in mirrorKeys
            val size = attachment.cachedSizeBytes.takeIf { it > 0L } ?: 100L
            if (!isMirror && budget != null && !budget.canFit(size)) {
                return Result.failure(PrefetchBudgetExceededException(attachment.key))
            }
            val root = if (isMirror) mirrorDir else cacheDir
            val file = File(File(root, attachment.key).apply { mkdirs() }, attachment.filename)
            file.writeBytes(ByteArray(size.toInt()) { 0x25 })
            if (isMirror) {
                sources[attachment.key] = AttachmentResolutionSource.MIRROR
            } else {
                if (metadata.attachments[attachment.key] == null) {
                    metadata.putAttachment(attachment)
                }
                metadata.updateAttachmentCache(
                    attachmentKey = attachment.key,
                    localCachePath = file.absolutePath,
                    remoteETag = "\"etag-${attachment.key}\"",
                    cachedSizeBytes = size,
                    lastOpenedAt = 1L
                )
                budget?.consume(size)
                sources[attachment.key] = AttachmentResolutionSource.CACHE
            }
            return Result.success(file)
        }
    }

    private fun attachment(
        key: String,
        filename: String,
        size: Long = 100L,
        parent: String = "ITEM0001"
    ) = AttachmentEntity(
        key = key,
        parentItemKey = parent,
        title = "Paper $key",
        filename = filename,
        contentType = "application/pdf",
        cachedSizeBytes = size
    )

    private fun target(
        attachment: AttachmentEntity,
        itemKey: String = attachment.parentItemKey ?: "ITEM0001",
        format: TranslationFormat = TranslationFormat.MONO
    ) = TranslationAttachmentTarget(
        itemKey = itemKey,
        itemTitle = "Paper $itemKey",
        attachment = attachment,
        evidence = TranslationEvidence.FILENAME_MARKER,
        format = format
    )

    private fun manager(
        cacheDir: File,
        mirrorDir: File,
        prefs: AppPreferences,
        metadata: FakeAttachmentCacheMetadataStore,
        service: FakeTranslationService,
        ioDispatcher: CoroutineDispatcher,
        coordinator: PdfTransferCoordinator? = null
    ) = PdfCacheManager(
        cacheRootDir = cacheDir,
        metadataStore = metadata,
        prefs = prefs,
        fileService = service,
        strings = strings,
        transferCoordinator = coordinator
    ).apply {
        this.ioDispatcher = ioDispatcher
    }

    @Test
    fun directBatchDownloadsBothFormatsCarriesPlanMetadataAndReportsMirrorProvenance() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        service.mirrorKeys = setOf("TRAN0102")
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler)
        )
        val mono = attachment("TRAN0101", "Paper_zh-CN_mono.pdf")
        val dual = attachment("TRAN0102", "Paper_zh-CN_dual.pdf")
        val states = mutableListOf<TranslationItemProgress>()
        val progress = mutableListOf<Pair<Int, Int>>()

        val report = manager.prefetchTranslationBatch(
            request = TranslationBatchExecutionRequest(
                targets = listOf(target(mono), target(dual, format = TranslationFormat.DUAL)),
                policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.BOTH),
                protectedAttachmentKey = "READING1",
                selectedPaperCount = 1,
                noTranslationPapers = 2,
                ambiguousPapers = 1,
                alreadyOfflineFiles = 3,
                alreadyOfflinePapers = 1
            ),
            onProgress = { completed, total, _ -> progress += completed to total },
            onItemState = { states += it }
        ).getOrThrow()

        assertEquals(1, report.selectedPaperCount)
        assertEquals(2, report.plannedFileCount)
        assertEquals(1, report.retainedCache)
        assertEquals(1, report.mirrored)
        assertEquals(2, report.succeeded)
        assertEquals(1, report.succeededPapers)
        assertEquals(2, report.noTranslationPapers)
        assertEquals(1, report.ambiguousPapers)
        assertEquals(3, report.alreadyOfflineFiles)
        assertEquals(1, report.alreadyOfflinePapers)
        assertEquals(0, report.failed)
        assertEquals(report.plannedFileCount, report.retainedCache + report.mirrored + report.evicted + report.failed + report.skippedOverLimit + report.cancelled + report.skippedUnavailable)
        assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), progress)
        assertEquals(
            listOf(
                "TRAN0101" to TranslationItemState.RUNNING,
                "TRAN0101" to TranslationItemState.SUCCEEDED,
                "TRAN0102" to TranslationItemState.RUNNING,
                "TRAN0102" to TranslationItemState.SUCCEEDED
            ),
            states.map { it.attachmentKey to it.state }
        )
        assertTrue(service.protectedKeysSeen.all { it.second == setOf("READING1") })
        val cached = metadata.getAttachmentByKey("TRAN0101")
        assertNotNull(cached?.localCachePath)
        assertTrue(File(cached!!.localCachePath!!).exists())
        assertNull("mirrored files are direct reads and get no app-cache pointer", metadata.getAttachmentByKey("TRAN0102")?.localCachePath)
    }

    @Test
    fun directBatchIsolatesFailuresAndAnAllFailedBatchReturnsTheTypedFailure() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        service.failures["TRAN0111"] = IllegalStateException("corrupt")
        val manager = manager(cacheDir, mirrorDir, prefs, metadata, service, StandardTestDispatcher(testScheduler))
        val a = attachment("TRAN0111", "A_zh-CN_mono.pdf")
        val b = attachment("TRAN0112", "B_zh-CN_mono.pdf")
        val c = attachment("TRAN0113", "C_zh-CN_mono.pdf")

        val partial = manager.prefetchTranslationBatch(
            TranslationBatchExecutionRequest(listOf(target(a), target(b), target(c))),
            onProgress = { _, _, _ -> }
        ).getOrThrow()
        assertEquals(3, partial.plannedFileCount)
        assertEquals(1, partial.failed)
        assertEquals(2, partial.retainedCache)
        assertEquals(1, partial.succeededPapers)
        assertEquals(3, service.calls.size)

        service.calls.clear()
        service.failures.clear()
        service.failures["TRAN0111"] = IllegalStateException("all broken")
        val failed = manager.prefetchTranslationBatch(
            TranslationBatchExecutionRequest(listOf(target(a))),
            onProgress = { _, _, _ -> }
        )
        assertTrue("a batch with no usable file must fail", failed.isFailure)
        assertNotNull(failed.exceptionOrNull()?.message)
    }

    @Test
    fun directSourceFailureShortCircuitsRemainingTargetsAndPreservesPartialReport() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        service.failures["TRAN0122"] = OneDriveAuthException("expired")
        val manager = manager(cacheDir, mirrorDir, prefs, metadata, service, StandardTestDispatcher(testScheduler))
        val a = attachment("TRAN0121", "A_zh-CN_mono.pdf")
        val b = attachment("TRAN0122", "B_zh-CN_mono.pdf")
        val c = attachment("TRAN0123", "C_zh-CN_mono.pdf")
        val states = mutableListOf<TranslationItemProgress>()

        val report = manager.prefetchTranslationBatch(
            TranslationBatchExecutionRequest(listOf(target(a), target(b), target(c))),
            onProgress = { _, _, _ -> },
            onItemState = { states += it }
        ).getOrThrow()

        assertEquals(listOf("TRAN0121", "TRAN0122"), service.calls)
        assertEquals(1, report.retainedCache)
        assertEquals(2, report.failed)
        assertTrue(report.stoppedBySourceFailure)
        assertEquals(3, states.count { it.state == TranslationItemState.FAILED } + states.count { it.state == TranslationItemState.SUCCEEDED })
        assertEquals(2, states.count { it.state == TranslationItemState.FAILED })

        service.calls.clear()
        service.failures.clear()
        service.failures["TRAN0121"] = OneDriveAuthException("expired")
        val allFailed = manager.prefetchTranslationBatch(
            TranslationBatchExecutionRequest(listOf(target(a), target(c))),
            onProgress = { _, _, _ -> }
        )
        assertTrue(allFailed.isFailure)
        assertTrue(allFailed.exceptionOrNull() is OneDriveAuthException)
        assertEquals(listOf("TRAN0121"), service.calls)
    }

    @Test
    fun directBatchSkipsFilesOverBudgetWithoutFailingTheReport() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        val manager = manager(cacheDir, mirrorDir, prefs, metadata, service, StandardTestDispatcher(testScheduler))
        val a = attachment("TRAN0131", "A_zh-CN_mono.pdf", size = 60L)
        val b = attachment("TRAN0132", "B_zh-CN_mono.pdf", size = 60L)
        val c = attachment("TRAN0133", "C_zh-CN_mono.pdf", size = 60L)
        val states = mutableListOf<TranslationItemProgress>()

        val report = manager.prefetchTranslationBatch(
            TranslationBatchExecutionRequest(
                targets = listOf(target(a), target(b), target(c)),
                maxNewCacheBytes = 100L
            ),
            onProgress = { _, _, _ -> },
            onItemState = { states += it }
        ).getOrThrow()

        assertEquals(3, report.plannedFileCount)
        assertEquals(1, report.retainedCache)
        assertEquals(2, report.skippedOverLimit)
        assertEquals(0, report.failed)
        assertEquals(2, states.count { it.state == TranslationItemState.SKIPPED_OVER_LIMIT })
        assertEquals(3, service.calls.size)
    }

    @Test
    fun finalEvictionReclassifiesEvictedFilesAndProtectsTheReaderAttachment() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        val manager = manager(cacheDir, mirrorDir, prefs, metadata, service, StandardTestDispatcher(testScheduler))
        manager.cacheLimitProvider = { 100L }
        val reading = attachment("TRAN0141", "Reading_zh-CN_mono.pdf", size = 100L)
        val other = attachment("TRAN0142", "Other_zh-CN_mono.pdf", size = 100L)

        val report = manager.prefetchTranslationBatch(
            TranslationBatchExecutionRequest(
                targets = listOf(target(reading), target(other)),
                protectedAttachmentKey = "TRAN0141"
            ),
            onProgress = { _, _, _ -> }
        ).getOrThrow()

        assertEquals(2, report.plannedFileCount)
        assertEquals(1, report.retainedCache + report.mirrored)
        assertEquals(1, report.evicted)
        assertEquals(0, report.failed)
        assertEquals(
            report.plannedFileCount,
            report.retainedCache + report.mirrored + report.evicted + report.failed +
                report.skippedOverLimit + report.cancelled + report.skippedUnavailable
        )
        val protectedPath = metadata.getAttachmentByKey("TRAN0141")?.localCachePath
        assertNotNull(protectedPath)
        assertTrue(File(protectedPath!!).exists())
        assertNull(metadata.getAttachmentByKey("TRAN0142")?.localCachePath)
    }

    @Test
    fun coordinatorBatchRunsThroughTheQueueAndProducesTheSameReport() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        service.mirrorKeys = setOf("TRAN0202")
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        )
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler), coordinator
        )
        val a = attachment("TRAN0201", "A_zh-CN_mono.pdf")
        val b = attachment("TRAN0202", "A_zh-CN_dual.pdf")
        val states = mutableListOf<TranslationItemProgress>()
        val deferred = async {
            manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(
                    targets = listOf(target(a), target(b, format = TranslationFormat.DUAL)),
                    policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.BOTH),
                    batchId = "batch-1",
                    batchLabel = "Selected papers"
                ),
                onProgress = { _, _, _ -> },
                onItemState = { states += it }
            )
        }
        runCurrent()
        val report = deferred.await().getOrThrow()

        assertEquals(2, report.plannedFileCount)
        assertEquals(1, report.retainedCache)
        assertEquals(1, report.mirrored)
        assertEquals(1, report.succeededPapers)
        val batch = coordinator.queue.value.batches.single()
        assertEquals("batch-1", batch.id)
        assertEquals("Selected papers", batch.label)
        assertEquals(TransferBatchState.COMPLETED, batch.state)
        assertEquals(2, batch.completedCount)
        assertEquals(2, batch.totalCount)
        assertTrue(coordinator.queue.value.items.all { it.state == TransferItemState.SUCCEEDED })
        assertEquals(2, states.count { it.state == TranslationItemState.SUCCEEDED })
    }

    @Test
    fun coordinatorBatchMarksBudgetSkipsAsSkippedInQueueAndReport() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        )
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler), coordinator
        )
        val a = attachment("TRAN0211", "A_zh-CN_mono.pdf", size = 60L)
        val b = attachment("TRAN0212", "A_zh-CN_dual.pdf", size = 60L)
        val deferred = async {
            manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(
                    targets = listOf(target(a), target(b, format = TranslationFormat.DUAL)),
                    batchId = "batch-budget",
                    maxNewCacheBytes = 100L
                ),
                onProgress = { _, _, _ -> }
            )
        }
        runCurrent()
        val report = deferred.await().getOrThrow()

        assertEquals(1, report.retainedCache)
        assertEquals(1, report.skippedOverLimit)
        val items = coordinator.queue.value.items
        assertEquals(1, items.count { it.state == TransferItemState.SUCCEEDED })
        val skipped = items.single { it.state == TransferItemState.SKIPPED }
        assertEquals("TRAN0212", skipped.attachmentKey)
        assertFalse(skipped.retryable)
        val batch = coordinator.queue.value.batches.single()
        assertEquals(1, batch.completedCount)
        assertEquals(1, batch.skippedCount)
        assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batch.state)
    }

    @Test
    fun coordinatorBatchSourceFailureSkipsQueuedItemsAndIsReported() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        service.failures["TRAN0221"] = OneDriveAuthException("expired")
        val gate = CompletableDeferred<Unit>()
        service.gates["TRAN0222"] = gate
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        )
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler), coordinator
        )
        val a = attachment("TRAN0221", "A_zh-CN_mono.pdf")
        val b = attachment("TRAN0222", "B_zh-CN_mono.pdf")
        val c = attachment("TRAN0223", "C_zh-CN_mono.pdf")
        val d = attachment("TRAN0224", "D_zh-CN_mono.pdf")
        val deferred = async {
            manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(
                    targets = listOf(target(a), target(b), target(c), target(d)),
                    batchId = "batch-source"
                ),
                onProgress = { _, _, _ -> }
            )
        }
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        val report = deferred.await().getOrThrow()

        assertEquals(1, report.retainedCache)
        assertEquals(3, report.failed)
        assertTrue(report.stoppedBySourceFailure)
        assertEquals(listOf("TRAN0221", "TRAN0222"), service.calls)
        val batch = coordinator.queue.value.batches.single()
        assertEquals(1, batch.completedCount)
        assertEquals(1, batch.failedCount)
        assertEquals(2, batch.skippedCount)
    }

    @Test
    fun coordinatorCancellationProducesACancelledReportWithoutFailure() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        service.gates["TRAN0231"] = CompletableDeferred()
        service.gates["TRAN0232"] = CompletableDeferred()
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        )
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler), coordinator
        )
        val a = attachment("TRAN0231", "A_zh-CN_mono.pdf")
        val b = attachment("TRAN0232", "B_zh-CN_mono.pdf")
        val deferred = async {
            manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(
                    targets = listOf(target(a), target(b)),
                    batchId = "batch-cancel"
                ),
                onProgress = { _, _, _ -> }
            )
        }
        runCurrent()
        coordinator.cancelAll()
        runCurrent()
        val report = deferred.await().getOrThrow()

        assertEquals(2, report.plannedFileCount)
        assertEquals(2, report.cancelled)
        assertEquals(0, report.failed)
        assertTrue(coordinator.queue.value.items.all { it.state == TransferItemState.CANCELLED })
        assertEquals(TransferBatchState.CANCELLED, coordinator.queue.value.batches.single().state)
    }

    @Test
    fun coordinatorBatchReusesRunningReaderTransferAndCountsItInReportAndQueue() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        )
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler), coordinator
        )
        val a = attachment("TRAN0251", "A_zh-CN_mono.pdf")
        val readerGate = CompletableDeferred<Unit>()
        service.gates["TRAN0251"] = readerGate
        val reader = coordinator.enqueue(
            a,
            io.github.lionelsy.zoteroreader.sync.transfer.TransferKind.READER_OPEN,
            resolver = { readerGate.await(); service.ensureCachedAttachment(a) }
        )
        runCurrent()
        val deferred = async {
            manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(
                    targets = listOf(target(a)),
                    batchId = "batch-joined"
                ),
                onProgress = { _, _, _ -> }
            )
        }
        runCurrent()
        readerGate.complete(Unit)
        runCurrent()
        val report = deferred.await().getOrThrow()
        assertEquals(1, report.plannedFileCount)
        assertEquals(1, report.retainedCache)
        assertEquals(0, report.failed)
        assertEquals(1, report.succeededPapers)
        val item = coordinator.queue.value.items.single()
        assertEquals(reader.transferId, item.id)
        assertTrue(item.belongsToBatch("batch-joined"))
        val batch = coordinator.queue.value.batches.single()
        assertEquals(TransferBatchState.COMPLETED, batch.state)
        assertEquals(1, batch.completedCount)
        assertEquals(1, batch.totalCount)
    }

    @Test
    fun coordinatorBatchEvictionIsReconciledIntoQueueStateAndNotificationCounts() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        )
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler), coordinator
        ).apply { cacheLimitProvider = { 10L } }
        val a = attachment("TRAN0261", "A_zh-CN_mono.pdf", size = 100L)
        val deferred = async {
            manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(
                    targets = listOf(target(a)),
                    batchId = "batch-evict"
                ),
                onProgress = { _, _, _ -> }
            )
        }
        runCurrent()
        val report = deferred.await().getOrThrow()
        assertEquals(1, report.evicted)
        assertEquals(0, report.retainedCache)
        val item = coordinator.queue.value.items.single()
        assertEquals("an evicted file must not stay SUCCEEDED in the queue", TransferItemState.SKIPPED, item.state)
        val batch = coordinator.queue.value.batches.single()
        assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batch.state)
        assertEquals(1, batch.skippedCount)
        assertEquals(0, batch.completedCount)
        assertTrue(batch.shouldNotifyCompletion)
    }

    @Test
    fun coordinatorAllFailedBatchPreservesAuthFailureOverLaterSourceSkips() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        service.failures["TRAN0271"] = OneDriveAuthException("expired")
        service.failures["TRAN0272"] = IllegalStateException("other")
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        )
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler), coordinator
        )
        val a = attachment("TRAN0271", "A_zh-CN_mono.pdf")
        val b = attachment("TRAN0272", "B_zh-CN_mono.pdf")
        val c = attachment("TRAN0273", "C_zh-CN_mono.pdf")
        val deferred = async {
            manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(
                    targets = listOf(target(a), target(b), target(c)),
                    batchId = "batch-auth"
                ),
                onProgress = { _, _, _ -> }
            )
        }
        runCurrent()
        val result = deferred.await()
        assertTrue(result.isFailure)
        assertTrue(
            "the auth error must drive the settings action instead of a generic wrapper",
            result.exceptionOrNull() is OneDriveAuthException
        )
    }

    @Test
    fun directLocalOnlyMissingMirrorIsSkippedUnavailableNotFailed() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = "content://tree/test"
        }
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        val a = attachment("TRAN0281", "A_zh-CN_mono.pdf")
        service.failures["TRAN0281"] = LocalMirrorAttachmentMissingException("content://tree/test", strings)
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler)
        )
        val report = manager.prefetchTranslationBatch(
            TranslationBatchExecutionRequest(
                targets = listOf(target(a)),
                localOnly = true
            ),
            onProgress = { _, _, _ -> }
        ).getOrThrow()
        assertEquals(1, report.skippedUnavailable)
        assertEquals(0, report.failed)
    }

    @Test
    fun cancellingCoordinatorBackedPrefetchCancelsQueueBatchAndBecomesIdle() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        val gate = CompletableDeferred<Unit>()
        service.gates["TRAN0291"] = gate
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        )
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler), coordinator
        )
        val a = attachment("TRAN0291", "A_zh-CN_mono.pdf")
        val deferred = async {
            manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(
                    targets = listOf(target(a)),
                    batchId = "batch-job-cancel"
                ),
                onProgress = { _, _, _ -> }
            )
        }
        runCurrent()
        assertTrue(coordinator.queue.value.hasActiveWork)
        val cancel = async { manager.cancelAllPrefetchesAndAwait(1_000L) }
        runCurrent()
        assertTrue(cancel.await())
        assertTrue(deferred.isCancelled)
        assertTrue(manager.awaitPrefetchIdle(50L))
        assertTrue("cancelled prefetch must not leave coordinator work running", !coordinator.queue.value.hasActiveWork)
        assertEquals(TransferBatchState.CANCELLED, coordinator.queue.value.batches.single().state)
    }

    @Test
    fun directCacheRemovalCancelsQueuedCoordinatorRowsForKey() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        )
        val manager = manager(
            cacheDir, mirrorDir, prefs, metadata, service,
            StandardTestDispatcher(testScheduler), coordinator
        )
        coordinator.createBatch("B", "Batch", io.github.lionelsy.zoteroreader.sync.transfer.TransferKind.TRANSLATION_BATCH)
        val gates = List(2) { CompletableDeferred<Unit>() }
        gates.forEachIndexed { index, gate ->
            coordinator.enqueue(
                attachment("SLOT$index", "Slot$index.pdf"),
                io.github.lionelsy.zoteroreader.sync.transfer.TransferKind.TRANSLATION_BATCH,
                batchId = "B",
                resolver = { gate.await(); Result.success(File(mirrorDir, "slot$index.pdf")) }
            )
        }
        var queuedResolverCalls = 0
        val target = attachment("TRAN0301", "Target_zh-CN_mono.pdf")
        val queued = coordinator.enqueue(
            target,
            io.github.lionelsy.zoteroreader.sync.transfer.TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = {
                queuedResolverCalls++
                Result.success(File(mirrorDir, target.filename))
            }
        )
        runCurrent()
        assertEquals(TransferItemState.QUEUED, coordinator.queue.value.items.first { it.attachmentKey == target.key }.state)
        manager.removeAttachmentCache(target.key)
        runCurrent()
        assertTrue(
            "direct manager removal must cancel the coordinator row for the key",
            queued.result.getCompleted().exceptionOrNull() is DownloadCancelledException
        )
        assertEquals(
            TransferItemState.CANCELLED,
            coordinator.queue.value.items.first { it.attachmentKey == target.key }.state
        )
        gates.forEach { it.complete(Unit) }
        runCurrent()
        assertEquals("cancelled key must not be downloaded after key maintenance closes", 0, queuedResolverCalls)
    }

    @Test
    fun translationBatchIsRegisteredInActivePrefetchesAndCanBeCancelledByAWipe() = runTest {
        val cacheDir = tempFolder.newFolder("cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val service = FakeTranslationService(cacheDir, mirrorDir, metadata)
        val gate = CompletableDeferred<Unit>()
        service.gates["TRAN0241"] = gate
        val manager = manager(cacheDir, mirrorDir, prefs, metadata, service, StandardTestDispatcher(testScheduler))
        val a = attachment("TRAN0241", "A_zh-CN_mono.pdf")
        val deferred = async {
            manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(listOf(target(a))),
                onProgress = { _, _, _ -> }
            )
        }
        runCurrent()
        assertFalse("a running translation batch must be visible to awaitPrefetchIdle", manager.awaitPrefetchIdle(50L))
        gate.complete(Unit)
        runCurrent()
        assertTrue(deferred.await().isSuccess)
        assertTrue(manager.awaitPrefetchIdle(50L))

        service.gates["TRAN0241"] = CompletableDeferred()
        val second = async {
            manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(listOf(target(a))),
                onProgress = { _, _, _ -> }
            )
        }
        runCurrent()
        assertTrue(manager.cancelAllPrefetchesAndAwait(1_000L))
        runCurrent()
        assertTrue(second.isCancelled)
        assertTrue(runCatching { second.await() }.isFailure)
        assertTrue("cancelled batch must leave activePrefetches in finally", manager.awaitPrefetchIdle(50L))
    }
}
