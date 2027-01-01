package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNoticeSource
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitReason
import io.github.lionelsy.zoteroreader.data.onedrive.FakeAttachmentCacheMetadataStore
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.PdfCacheManager
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchBudgetExceededException
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchFileResolver
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationAttachmentTarget
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchExecutionRequest
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationItemProgress
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationItemState
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import io.github.lionelsy.zoteroreader.domain.translation.TranslationSelectionPolicy
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Behavior and cost-bound tests for the transfer queue: batch publish scopes, snapshot builds,
 * terminal-history trimming, resolver release and retry, progress/wait burst coalescing and the
 * production translation-batch retry path. All assertions are deterministic counts, states and
 * data values on a fixed publish clock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HealthQueueCostTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun attachment(key: String, title: String = "Paper $key") = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        title = title,
        filename = "$key.pdf",
        contentType = "application/pdf"
    )

    private class BurstFakeFileService : OneDriveFileService, DownloadWaitNoticeSource {
        val states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
        val waits = MutableStateFlow<Map<String, DownloadWaitNotice>>(emptyMap())
        override val downloadStates: StateFlow<Map<String, DownloadState>> = states
        override val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>> = waits

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.success(File("/tmp/${attachment.key}.pdf"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.success(File("/tmp/${attachment.key}.pdf"))

        override fun cancelDownload(attachmentKey: String) = Unit
    }

    private class ProductionBatchFakeFileService(
        private val filesByKey: Map<String, File>,
        private val failOnceKey: String
    ) : OneDriveFileService, PrefetchFileResolver {
        val attemptsByKey = HashMap<String, Int>()
        var defaultResolveCalls = 0

        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow<Map<String, DownloadState>>(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
            defaultResolveCalls++
            return Result.failure(
                IllegalStateException("default resolve must not be used for ${attachment.key}")
            )
        }

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) = Unit

        override suspend fun ensureCachedForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: Long?
        ): Result<File> {
            val attempt = (attemptsByKey[attachment.key] ?: 0) + 1
            attemptsByKey[attachment.key] = attempt
            return if (attachment.key == failOnceKey && attempt == 1) {
                Result.failure(IOException("transient graph failure"))
            } else {
                Result.success(filesByKey.getValue(attachment.key))
            }
        }

        override suspend fun ensureLocalMirrorForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>
        ): Result<File> = Result.failure(IllegalStateException("local mirror must not be used"))
    }

    private fun TestScope.newCoordinator(): PdfTransferCoordinator =
        PdfTransferCoordinator(scope = backgroundScope).apply { publishClock = { 0L } }

    /**
     * Creates a batch "B", resets publish metrics after [PdfTransferCoordinator.createBatch], then
     * enqueues [n] interactive batch items inside one publish scope.
     */
    private suspend fun TestScope.scopedBatchCoordinator(n: Int): PdfTransferCoordinator {
        val coordinator = newCoordinator()
        coordinator.createBatch(
            batchId = "B",
            label = "B",
            kind = TransferKind.TRANSLATION_BATCH
        )
        coordinator.resetQueuePublishMetricsForTest()
        coordinator.withBatchPublishScope {
            repeat(n) { index ->
                coordinator.enqueue(
                    attachment = attachment("A$index"),
                    kind = TransferKind.TRANSLATION_BATCH,
                    priority = TransferPriority.INTERACTIVE,
                    batchId = "B",
                    resolver = { awaitCancellation() }
                )
            }
        }
        return coordinator
    }

    @Test
    fun healthQueueCostBatchScope100PublishesBounded() = runTest {
        val n = 100
        val coordinator = scopedBatchCoordinator(n)

        val metrics = coordinator.queuePublishMetrics()
        assertEquals(2, metrics.publishCount)
        assertTrue(metrics.publishCount <= 4)
        assertEquals(n + 1, metrics.itemSnapshotBuildCount)
        assertEquals(101, metrics.itemSnapshotBuildCount)
        assertTrue(metrics.itemSnapshotBuildCount <= n + 16)
        assertEquals(n + 1, metrics.publishedItemRows)
        assertEquals(101, metrics.publishedItemRows)
        assertTrue(metrics.publishedItemRows <= n + 8)

        val snapshot = coordinator.queue.value
        assertEquals(n, snapshot.items.size)
        assertEquals(
            listOf("A0", "A1", "A2"),
            snapshot.items.filter { it.state == TransferItemState.RUNNING }.map { it.attachmentKey }
        )
        val queued = snapshot.items.filter { it.state == TransferItemState.QUEUED }
        assertEquals(n - 3, queued.size)
        assertEquals((1..(n - 3)).toList(), queued.map { it.queuePosition })
        val batch = snapshot.batches.single { it.id == "B" }
        assertEquals(n, batch.totalCount)
        assertEquals(TransferBatchState.RUNNING, batch.state)

        coordinator.cancelAll()
        runCurrent()
    }

    @Test
    fun healthQueueCostBatchScope1000PublishesBounded() = runTest {
        val n = 1000
        val coordinator = scopedBatchCoordinator(n)

        val metrics = coordinator.queuePublishMetrics()
        assertEquals(2, metrics.publishCount)
        assertTrue(metrics.publishCount <= 4)
        assertEquals(n + 1, metrics.itemSnapshotBuildCount)
        assertEquals(1001, metrics.itemSnapshotBuildCount)
        assertTrue(metrics.itemSnapshotBuildCount <= n + 16)
        assertEquals(n + 1, metrics.publishedItemRows)
        assertEquals(1001, metrics.publishedItemRows)
        assertTrue(metrics.publishedItemRows <= n + 8)

        val snapshot = coordinator.queue.value
        assertEquals(n, snapshot.items.size)
        assertEquals(
            listOf("A0", "A1", "A2"),
            snapshot.items.filter { it.state == TransferItemState.RUNNING }.map { it.attachmentKey }
        )
        val queued = snapshot.items.filter { it.state == TransferItemState.QUEUED }
        assertEquals(n - 3, queued.size)
        assertEquals((1..(n - 3)).toList(), queued.map { it.queuePosition })
        val batch = snapshot.batches.single { it.id == "B" }
        assertEquals(n, batch.totalCount)
        assertEquals(TransferBatchState.RUNNING, batch.state)

        coordinator.cancelAll()
        runCurrent()
    }

    @Test
    fun healthQueueCostBatchScope5000PublishesBounded() = runTest {
        val n = 5000
        val coordinator = scopedBatchCoordinator(n)

        val metrics = coordinator.queuePublishMetrics()
        assertEquals(2, metrics.publishCount)
        assertTrue(metrics.publishCount <= 4)
        assertEquals(n + 1, metrics.itemSnapshotBuildCount)
        assertEquals(5001, metrics.itemSnapshotBuildCount)
        assertTrue(metrics.itemSnapshotBuildCount <= n + 16)
        assertEquals(n + 1, metrics.publishedItemRows)
        assertEquals(5001, metrics.publishedItemRows)
        assertTrue(metrics.publishedItemRows <= n + 8)

        val snapshot = coordinator.queue.value
        assertEquals(n, snapshot.items.size)
        assertEquals(
            listOf("A0", "A1", "A2"),
            snapshot.items.filter { it.state == TransferItemState.RUNNING }.map { it.attachmentKey }
        )
        val queued = snapshot.items.filter { it.state == TransferItemState.QUEUED }
        assertEquals(n - 3, queued.size)
        assertEquals((1..(n - 3)).toList(), queued.map { it.queuePosition })
        val batch = snapshot.batches.single { it.id == "B" }
        assertEquals(n, batch.totalCount)
        assertEquals(TransferBatchState.RUNNING, batch.state)

        coordinator.cancelAll()
        runCurrent()
    }

    @Test
    fun healthQueueCostOutsideScopeEnqueueStaysSynchronouslyVisibleAndLinear() = runTest {
        val n = 100
        val coordinator = newCoordinator()
        coordinator.resetQueuePublishMetricsForTest()

        repeat(n) { index ->
            coordinator.enqueue(
                attachment = attachment("E$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                resolver = { awaitCancellation() }
            )
            val items = coordinator.queue.value.items
            assertEquals(index + 1, items.size)
            val row = items.single { it.attachmentKey == "E$index" }
            if (index < 3) {
                assertEquals(TransferItemState.RUNNING, row.state)
                assertNull(row.queuePosition)
            } else {
                assertEquals(TransferItemState.QUEUED, row.state)
                assertEquals(index - 2, row.queuePosition)
            }
        }

        val metrics = coordinator.queuePublishMetrics()
        assertEquals(104, metrics.publishCount)
        assertEquals(n + 4, metrics.publishCount)
        assertTrue(metrics.publishCount <= n + 4)
        assertEquals(104, metrics.itemSnapshotBuildCount)
        assertEquals(n + 4, metrics.itemSnapshotBuildCount)
        assertEquals(5057, metrics.publishedItemRows)
        assertEquals(n * (n + 1) / 2 + 7, metrics.publishedItemRows)
        assertTrue(metrics.publishedItemRows <= n * (n + 1) / 2 + 8)

        val snapshot = coordinator.queue.value
        assertEquals(n, snapshot.items.size)
        assertEquals(
            listOf("E0", "E1", "E2"),
            snapshot.items.filter { it.state == TransferItemState.RUNNING }.map { it.attachmentKey }
        )
        assertEquals(
            (1..(n - 3)).toList(),
            snapshot.items.filter { it.state == TransferItemState.QUEUED }.map { it.queuePosition }
        )

        coordinator.cancelAll()
        runCurrent()
    }

    @Test
    fun healthQueueCostPublicApiEnqueueSnapshotBuildsStayLinear() = runTest {
        val n = 200
        val coordinator = newCoordinator()
        coordinator.resetQueuePublishMetricsForTest()

        repeat(n) { index ->
            coordinator.enqueue(
                attachment = attachment("L$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                resolver = { awaitCancellation() }
            )
        }

        val metrics = coordinator.queuePublishMetrics()
        assertEquals(n + 4, metrics.itemSnapshotBuildCount)
        assertEquals(204, metrics.itemSnapshotBuildCount)
        assertTrue(metrics.itemSnapshotBuildCount <= n + 4)
        assertTrue(metrics.itemSnapshotBuildCount < n * 2)
        assertEquals(n * (n + 1) / 2 + 7, metrics.publishedItemRows)
        assertEquals(20107, metrics.publishedItemRows)
        assertTrue(metrics.publishedItemRows <= n * (n + 1) / 2 + 8)
        assertEquals(n + 4, metrics.publishCount)

        coordinator.cancelAll()
        runCurrent()
    }

    @Test
    fun healthQueueCostCancelLargeQueueRespondsWithBoundedPublications() = runTest {
        val total = 5000
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        ).apply { publishClock = { 0L } }

        val handles = ArrayList<TransferHandle>(total)
        repeat(total) { index ->
            handles += coordinator.enqueue(
                attachment = attachment("C$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                resolver = { awaitCancellation() }
            )
        }
        val beforeCancel = coordinator.queue.value
        assertEquals(3, beforeCancel.activeCount)
        assertEquals(
            (1..(total - 3)).toList(),
            beforeCancel.items.filter { it.state == TransferItemState.QUEUED }.map { it.queuePosition }
        )

        coordinator.resetQueuePublishMetricsForTest()
        coordinator.cancelAll()

        val queuedHandles = handles.drop(3)
        assertEquals(total - 3, queuedHandles.size)
        assertTrue(
            "queued handles must complete as soon as cancelAll returns",
            queuedHandles.all { it.result.isCompleted }
        )

        runCurrent()

        val metrics = coordinator.queuePublishMetrics()
        assertTrue(metrics.publishCount <= 4)
        assertEquals(4, metrics.publishCount)
        assertEquals(total, metrics.resolverReleaseCount)
        assertEquals(0, coordinator.activeResolverCountForTest())
        val snapshot = coordinator.queue.value
        assertEquals(256, snapshot.items.size)
        assertTrue(snapshot.items.all { it.state == TransferItemState.CANCELLED })
        assertFalse(snapshot.hasActiveWork)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(1, starts)
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun healthQueueCostTerminalStatesReleaseResolvers() = runTest {
        val coordinator = newCoordinator()

        val okHandle = coordinator.enqueue(
            attachment = attachment("OK"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { Result.success(File("/tmp/ok.pdf")) }
        )
        runCurrent()
        assertEquals(
            TransferItemState.SUCCEEDED,
            coordinator.queue.value.items.single { it.attachmentKey == "OK" }.state
        )
        assertEquals(1, coordinator.queuePublishMetrics().resolverReleaseCount)
        assertEquals(0, coordinator.activeResolverCountForTest())
        assertNotNull(okHandle)

        var factoryCreates = 0
        val neverResolver: suspend () -> Result<File> =
            { Result.success(File("/tmp/never.pdf")) }
        val failingFactory = TransferRetryResolverFactory { _ ->
            factoryCreates++
            neverResolver
        }
        val badHandle = coordinator.enqueue(
            attachment = attachment("BAD"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { Result.failure(OneDriveAuthException("expired")) },
            retryResolverFactory = failingFactory
        )
        runCurrent()
        assertEquals(
            TransferItemState.FAILED,
            coordinator.queue.value.items.single { it.attachmentKey == "BAD" }.state
        )
        assertEquals(0, coordinator.activeRetryFactoryCountForTest())
        assertEquals(0, factoryCreates)
        assertNull(coordinator.retryItem(badHandle.transferId))
        assertEquals(2, coordinator.queuePublishMetrics().resolverReleaseCount)

        val skipHandle = coordinator.enqueue(
            attachment = attachment("SKIP"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { Result.failure(PrefetchBudgetExceededException("SKIP")) }
        )
        runCurrent()
        assertEquals(
            TransferItemState.SKIPPED,
            coordinator.queue.value.items.single { it.attachmentKey == "SKIP" }.state
        )
        assertEquals(3, coordinator.queuePublishMetrics().resolverReleaseCount)
        assertNotNull(skipHandle)

        val gate = CompletableDeferred<Result<File>>()
        val cancelHandle = coordinator.enqueue(
            attachment = attachment("CANCEL"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { gate.await() }
        )
        runCurrent()
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.attachmentKey == "CANCEL" }.state
        )
        assertTrue(cancelHandle.cancelItem())
        runCurrent()
        assertEquals(
            TransferItemState.CANCELLED,
            coordinator.queue.value.items.single { it.attachmentKey == "CANCEL" }.state
        )

        assertEquals(0, coordinator.activeResolverCountForTest())
        assertEquals(0, coordinator.activeRetryFactoryCountForTest())
        assertEquals(4, coordinator.queuePublishMetrics().resolverReleaseCount)
    }

    @Test
    fun healthQueueCostRetryableFailureReleasesHeavyResolverAndRebuilds() = runTest {
        val coordinator = newCoordinator()
        val rebuiltFile = File("/tmp/rebuilt-retry.pdf")
        var heavyCalls = 0
        var factoryCreates = 0
        var rebuiltCalls = 0
        val rebuiltResolver: suspend () -> Result<File> = {
            rebuiltCalls++
            Result.success(rebuiltFile)
        }
        val factory = TransferRetryResolverFactory { _ ->
            factoryCreates++
            rebuiltResolver
        }

        val handle = coordinator.enqueue(
            attachment = attachment("RETRY"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = {
                heavyCalls++
                Result.failure(IOException("transient failure"))
            },
            retryResolverFactory = factory
        )
        runCurrent()

        val failedItem = coordinator.queue.value.items.single { it.attachmentKey == "RETRY" }
        assertEquals(TransferItemState.FAILED, failedItem.state)
        assertTrue(failedItem.retryable)
        assertEquals(0, coordinator.activeResolverCountForTest())
        assertEquals(1, coordinator.activeRetryFactoryCountForTest())
        assertTrue(coordinator.queuePublishMetrics().resolverReleaseCount >= 1)
        assertEquals(1, coordinator.queuePublishMetrics().resolverReleaseCount)
        assertEquals(1, heavyCalls)

        val retried = coordinator.retryItem(handle.transferId)
        assertNotNull(retried)
        val retriedHandle = retried!!
        runCurrent()

        assertEquals(handle.transferId, retriedHandle.transferId)
        assertTrue(retriedHandle.result.isCompleted)
        assertTrue(retriedHandle.result.getCompleted().isSuccess)
        assertEquals(rebuiltFile, retriedHandle.result.getCompleted().getOrNull())
        assertEquals(1, factoryCreates)
        assertEquals(1, rebuiltCalls)
        assertEquals("the released heavy resolver must not run again", 1, heavyCalls)
        assertEquals(0, coordinator.activeResolverCountForTest())
        assertEquals(0, coordinator.activeRetryFactoryCountForTest())
        assertEquals(2, coordinator.queuePublishMetrics().resolverReleaseCount)
    }

    @Test
    fun healthQueueCostLegacyRetryableFailureKeepsResolverForRetry() = runTest {
        val coordinator = newCoordinator()
        val file = File("/tmp/legacy-retry.pdf")
        var attempts = 0

        val handle = coordinator.enqueue(
            attachment = attachment("LEGACY"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = {
                attempts++
                if (attempts == 1) {
                    Result.failure(IOException("transient failure"))
                } else {
                    Result.success(file)
                }
            }
        )
        runCurrent()

        val failedItem = coordinator.queue.value.items.single { it.attachmentKey == "LEGACY" }
        assertEquals(TransferItemState.FAILED, failedItem.state)
        assertTrue(failedItem.retryable)
        assertEquals(
            "a legacy retryable lambda stays retained for retryItem",
            1,
            coordinator.activeResolverCountForTest()
        )
        assertEquals(0, coordinator.queuePublishMetrics().resolverReleaseCount)
        assertEquals(1, attempts)

        val retried = coordinator.retryItem(handle.transferId)
        assertNotNull(retried)
        val retriedHandle = retried!!
        runCurrent()

        assertTrue(retriedHandle.result.isCompleted)
        assertTrue(retriedHandle.result.getCompleted().isSuccess)
        assertEquals(file, retriedHandle.result.getCompleted().getOrNull())
        assertEquals(2, attempts)
        assertEquals(0, coordinator.activeResolverCountForTest())
        assertEquals(1, coordinator.queuePublishMetrics().resolverReleaseCount)
    }

    @Test
    fun healthQueueCostQueuedInteractiveConflictJoinSwapsRetryResolverFactoryWithResolver() = runTest {
        val coordinator = newCoordinator()

        // Batch (with retry factory) converted by a queued reader-open must keep the reader
        // resolver for retry and drop the stale prefetch factory.
        val blockersA = (0 until 3).map { index ->
            coordinator.enqueue(
                attachment = attachment("BLKA$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                resolver = { awaitCancellation() }
            )
        }
        runCurrent()
        var staleFactoryCreates = 0
        var batchHeavyCalls = 0
        val staleFactory = TransferRetryResolverFactory { _ ->
            staleFactoryCreates++
            { Result.success(File("/tmp/stale-prefetch-retry.pdf")) }
        }
        coordinator.enqueue(
            attachment = attachment("JOINA"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = {
                batchHeavyCalls++
                Result.failure(IOException("batch should not run after conversion"))
            },
            retryResolverFactory = staleFactory
        )
        var readerAttempts = 0
        val readerFile = File("/tmp/reader-join-retry.pdf")
        val readerJoined = coordinator.enqueue(
            attachment = attachment("JOINA"),
            kind = TransferKind.READER_OPEN,
            priority = TransferPriority.INTERACTIVE,
            resolver = {
                readerAttempts++
                if (readerAttempts == 1) Result.failure(IOException("transient reader failure"))
                else Result.success(readerFile)
            }
        )
        assertEquals(
            "queued batch entry must convert to the interactive kind",
            TransferKind.READER_OPEN,
            coordinator.queue.value.items.single { it.attachmentKey == "JOINA" }.kind
        )
        blockersA.forEach { assertTrue(it.cancelItem()) }
        runCurrent()

        val readerFailed = coordinator.queue.value.items.single { it.attachmentKey == "JOINA" }
        assertEquals(TransferItemState.FAILED, readerFailed.state)
        assertTrue(readerFailed.retryable)
        assertEquals(0, staleFactoryCreates)
        assertEquals(0, batchHeavyCalls)
        assertEquals(1, readerAttempts)
        assertEquals(1, coordinator.activeResolverCountForTest())
        assertEquals(0, coordinator.activeRetryFactoryCountForTest())

        val readerRetried = coordinator.retryItem(readerJoined.transferId)
        assertNotNull(readerRetried)
        runCurrent()
        assertEquals("retry must reuse the interactive resolver, not the batch factory", 2, readerAttempts)
        assertEquals(0, staleFactoryCreates)
        assertEquals(0, batchHeavyCalls)
        assertTrue(readerRetried!!.result.getCompleted().isSuccess)
        assertEquals(readerFile, readerRetried.result.getCompleted().getOrNull())
        assertEquals(0, coordinator.activeResolverCountForTest())

        // An interactive queued entry converted by a batch enqueue must keep the batch factory so
        // the heavy batch resolver is released on retryable failure and rebuilt lightly on retry.
        val blockersB = (0 until 3).map { index ->
            coordinator.enqueue(
                attachment = attachment("BLKB$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                resolver = { awaitCancellation() }
            )
        }
        runCurrent()
        var redownloadCalls = 0
        val redownloadJoined = coordinator.enqueue(
            attachment = attachment("JOINB"),
            kind = TransferKind.REDOWNLOAD,
            priority = TransferPriority.INTERACTIVE,
            redownload = true,
            resolver = {
                redownloadCalls++
                Result.success(File("/tmp/redownload-join.pdf"))
            }
        )
        var batchFactoryCreates = 0
        var batchFactoryRetryCalls = 0
        val rebuiltFile = File("/tmp/batch-join-retry.pdf")
        var convertedBatchCalls = 0
        val batchRetryFactory = TransferRetryResolverFactory { _ ->
            batchFactoryCreates++
            {
                batchFactoryRetryCalls++
                Result.success(rebuiltFile)
            }
        }
        coordinator.enqueue(
            attachment = attachment("JOINB"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = {
                convertedBatchCalls++
                Result.failure(IOException("transient batch failure"))
            },
            retryResolverFactory = batchRetryFactory
        )
        assertEquals(
            "queued redownload entry must convert to the batch kind",
            TransferKind.TRANSLATION_BATCH,
            coordinator.queue.value.items.single { it.attachmentKey == "JOINB" }.kind
        )
        blockersB.forEach { assertTrue(it.cancelItem()) }
        runCurrent()

        val batchFailed = coordinator.queue.value.items.single { it.attachmentKey == "JOINB" }
        assertEquals(TransferItemState.FAILED, batchFailed.state)
        assertTrue(batchFailed.retryable)
        assertEquals(0, redownloadCalls)
        assertEquals(1, convertedBatchCalls)
        assertEquals(0, coordinator.activeResolverCountForTest())
        assertEquals(1, coordinator.activeRetryFactoryCountForTest())
        assertEquals(0, batchFactoryCreates)

        val batchRetried = coordinator.retryItem(redownloadJoined.transferId)
        assertNotNull(batchRetried)
        runCurrent()
        assertEquals(1, batchFactoryCreates)
        assertEquals(1, batchFactoryRetryCalls)
        assertEquals("released heavy batch resolver must not run again on retry", 1, convertedBatchCalls)
        assertEquals(0, redownloadCalls)
        assertTrue(batchRetried!!.result.getCompleted().isSuccess)
        assertEquals(rebuiltFile, batchRetried.result.getCompleted().getOrNull())
        assertEquals(0, coordinator.activeResolverCountForTest())
        assertEquals(0, coordinator.activeRetryFactoryCountForTest())
    }

    @Test
    fun healthQueueCostTerminalHistoryIsCappedAndRetainsNewest() = runTest {
        val coordinator = newCoordinator()
        val handles = ArrayList<TransferHandle>(301)

        repeat(300) { index ->
            handles += coordinator.enqueue(
                attachment = attachment("S$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                resolver = { Result.success(File("/tmp/s-success.pdf")) }
            )
        }
        handles += coordinator.enqueue(
            attachment = attachment("F300"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { Result.failure(OneDriveAuthException("expired")) }
        )
        runCurrent()

        val snapshot = coordinator.queue.value
        val metrics = coordinator.queuePublishMetrics()
        assertEquals(256, snapshot.items.size)
        assertEquals(45, metrics.trimmedTerminalCount)
        assertEquals(1, snapshot.failedCount)
        assertEquals(
            (45 until 300).map { "S$it" } + "F300",
            snapshot.items.map { it.attachmentKey }
        )
        assertEquals(TransferItemState.FAILED, snapshot.items.last().state)
        assertTrue(snapshot.items.none { it.attachmentKey == "S0" })

        val trimmedHandle = handles.first()
        val reEnqueued = coordinator.enqueue(
            attachment = attachment("S0"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { Result.success(File("/tmp/s000-again.pdf")) }
        )
        runCurrent()
        assertNotEquals(trimmedHandle.transferId, reEnqueued.transferId)
        assertTrue(reEnqueued.result.isCompleted)
        assertTrue(reEnqueued.result.getCompleted().isSuccess)
        val after = coordinator.queue.value
        assertEquals(256, after.items.size)
        val newest = after.items.last()
        assertEquals("S0", newest.attachmentKey)
        assertEquals(reEnqueued.transferId, newest.id)
        assertEquals(TransferItemState.SUCCEEDED, newest.state)
        assertEquals(46, coordinator.queuePublishMetrics().trimmedTerminalCount)
    }

    @Test
    fun healthQueueCostActiveEntriesSurviveTrimAndFailureCountsStayExact() = runTest {
        val coordinator = newCoordinator()

        repeat(270) { index ->
            val failure = index % 27 == 0
            coordinator.enqueue(
                attachment = attachment("M$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                resolver = {
                    if (failure) {
                        Result.failure(OneDriveAuthException("expired"))
                    } else {
                        Result.success(File("/tmp/m-success.pdf"))
                    }
                }
            )
        }
        runCurrent()

        assertEquals(14, coordinator.queuePublishMetrics().trimmedTerminalCount)
        assertEquals(256, coordinator.queue.value.items.size)
        assertEquals(10, coordinator.queue.value.failedCount)

        val liveGate0 = CompletableDeferred<Result<File>>()
        val liveGate1 = CompletableDeferred<Result<File>>()
        val live0 = coordinator.enqueue(
            attachment = attachment("LIVE0"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { liveGate0.await() }
        )
        val live1 = coordinator.enqueue(
            attachment = attachment("LIVE1"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { liveGate1.await() }
        )
        runCurrent()

        val snapshot = coordinator.queue.value
        assertEquals(258, snapshot.items.size)
        val liveRows = snapshot.items.filter {
            it.attachmentKey == "LIVE0" || it.attachmentKey == "LIVE1"
        }
        assertEquals(listOf("LIVE0", "LIVE1"), liveRows.map { it.attachmentKey })
        assertTrue(liveRows.all { it.state == TransferItemState.RUNNING })
        assertTrue(liveRows.all { it.queuePosition == null })
        assertEquals(setOf(live0.transferId, live1.transferId), liveRows.map { it.id }.toSet())
        assertEquals(10, snapshot.failedCount)
        val failedRows = snapshot.items.count { it.state == TransferItemState.FAILED }
        assertEquals(9, failedRows)
        assertTrue("trimmed failures still count in failedCount", snapshot.failedCount > failedRows)
        assertTrue(snapshot.hasVisibleEntry)
        assertTrue(snapshot.hasActiveWork)

        liveGate0.complete(Result.success(File("/tmp/live0.pdf")))
        liveGate1.complete(Result.success(File("/tmp/live1.pdf")))
        runCurrent()
    }

    @Test
    fun healthQueueCostBatchCountersSurviveTrimAndFinalizeReconciliation() = runTest {
        val coordinator = newCoordinator()

        // Part 1: deferred batch of 300 successes trims 44 rows, then finalize reconciles the first 50 keys.
        coordinator.createBatch(
            batchId = "B",
            label = "B",
            kind = TransferKind.TRANSLATION_BATCH,
            deferFinalization = true
        )
        repeat(300) { index ->
            coordinator.enqueue(
                attachment = attachment("T$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                batchId = "B",
                resolver = { Result.success(File("/tmp/t-success.pdf")) }
            )
        }
        runCurrent()

        assertEquals(44, coordinator.queuePublishMetrics().trimmedTerminalCount)
        assertEquals(256, coordinator.queue.value.items.size)
        val beforeFinalize = coordinator.queue.value.batches.single { it.id == "B" }
        assertEquals(300, beforeFinalize.totalCount)
        assertEquals(300, beforeFinalize.completedCount)

        val evictedKeys = (0 until 50).map { "T$it" }.toSet()
        coordinator.finalizeBatch("B", evictedKeys)
        val afterFinalize = coordinator.queue.value.batches.single { it.id == "B" }
        assertEquals(250, afterFinalize.completedCount)
        assertEquals(50, afterFinalize.skippedCount)
        assertEquals(300, afterFinalize.totalCount)
        assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, afterFinalize.state)

        coordinator.clearFinished()
        assertTrue(coordinator.queue.value.batches.isEmpty())
        assertTrue(coordinator.queue.value.items.isEmpty())
        assertEquals(0, coordinator.queue.value.failedCount)

        // Part 2, sequence A: joining a batch before its record exists still counts every member.
        val gateA = CompletableDeferred<Result<File>>()
        val gateB = CompletableDeferred<Result<File>>()
        val handleA = coordinator.enqueue(
            attachment = attachment("A"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { gateA.await() }
        )
        val joinedA = coordinator.enqueue(
            attachment = attachment("A"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            batchId = "X"
        )
        assertEquals(handleA.transferId, joinedA.transferId)
        coordinator.enqueue(
            attachment = attachment("B"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            batchId = "X",
            resolver = { gateB.await() }
        )
        runCurrent()

        val batchX = coordinator.queue.value.batches.single { it.id == "X" }
        assertEquals(2, batchX.totalCount)
        assertEquals(TransferBatchState.RUNNING, batchX.state)

        gateA.complete(Result.success(File("/tmp/a.pdf")))
        runCurrent()
        val batchXAfterA = coordinator.queue.value.batches.single { it.id == "X" }
        assertEquals(TransferBatchState.RUNNING, batchXAfterA.state)
        assertEquals(1, batchXAfterA.completedCount)
        assertEquals(2, batchXAfterA.totalCount)
        assertEquals(
            TransferItemState.SUCCEEDED,
            coordinator.queue.value.items.single { it.attachmentKey == "A" }.state
        )
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.attachmentKey == "B" }.state
        )

        coordinator.clearFinished()
        val batchXAfterClear = coordinator.queue.value.batches.single { it.id == "X" }
        assertEquals(2, batchXAfterClear.totalCount)
        assertEquals(TransferBatchState.RUNNING, batchXAfterClear.state)

        gateB.complete(Result.success(File("/tmp/b.pdf")))
        runCurrent()
        coordinator.clearFinished()
        assertTrue(coordinator.queue.value.batches.none { it.id == "X" })

        // Part 3, sequence B: joining first and then creating the deferred batch backfills one member.
        val gateA2 = CompletableDeferred<Result<File>>()
        val firstA2 = coordinator.enqueue(
            attachment = attachment("A2"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { gateA2.await() }
        )
        val joinedA2 = coordinator.enqueue(
            attachment = attachment("A2"),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            batchId = "Y"
        )
        assertEquals(firstA2.transferId, joinedA2.transferId)
        coordinator.createBatch(
            batchId = "Y",
            label = "L",
            kind = TransferKind.TRANSLATION_BATCH,
            deferFinalization = true
        )

        val batchY = coordinator.queue.value.batches.single { it.id == "Y" }
        assertEquals(1, batchY.totalCount)
        assertEquals(TransferBatchState.RUNNING, batchY.state)

        coordinator.clearFinished()
        val batchYAfterClear = coordinator.queue.value.batches.single { it.id == "Y" }
        assertEquals(1, batchYAfterClear.totalCount)
        assertEquals(TransferBatchState.RUNNING, batchYAfterClear.state)

        gateA2.complete(Result.success(File("/tmp/a2.pdf")))
        runCurrent()
        coordinator.finalizeBatch("Y", emptySet())
        coordinator.clearFinished()
    }

    @Test
    fun healthQueueCostProgressBurstCoalescesAndFlushesFinalBytes() = runTest {
        val key = "PROGRESS01"
        val service = BurstFakeFileService()
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        ).apply { publishClock = { 0L } }
        val gate = CompletableDeferred<Result<File>>()

        coordinator.enqueue(
            attachment = attachment(key),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { gate.await() }
        )
        runCurrent()
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.attachmentKey == key }.state
        )
        coordinator.resetQueuePublishMetricsForTest()

        for (i in 0..1000) {
            service.states.value = mapOf(
                key to DownloadState.Downloading(
                    attachmentKey = key,
                    bytesRead = i.toLong(),
                    totalBytes = 1000L
                )
            )
            runCurrent()
        }

        val metrics = coordinator.queuePublishMetrics()
        assertEquals(2, metrics.publishCount)
        assertTrue(metrics.publishCount <= 4)
        val item = coordinator.queue.value.items.single { it.attachmentKey == key }
        assertEquals(1000L, item.bytesDownloaded)
        assertEquals(1000L, item.bytesTotal)
        assertEquals(TransferItemState.RUNNING, item.state)

        gate.complete(Result.success(File("/tmp/progress.pdf")))
        runCurrent()
    }

    @Test
    fun healthQueueCostWaitNoticeBurstCoalescesAndFlushesFinalNotice() = runTest {
        val key = "WAIT01"
        val service = BurstFakeFileService()
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        ).apply { publishClock = { 0L } }
        val gate = CompletableDeferred<Result<File>>()

        coordinator.enqueue(
            attachment = attachment(key),
            kind = TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { gate.await() }
        )
        runCurrent()
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.attachmentKey == key }.state
        )
        coordinator.resetQueuePublishMetricsForTest()

        service.waits.value = mapOf(
            key to DownloadWaitNotice(
                attachmentKey = key,
                reason = DownloadWaitReason.THROTTLED,
                attempt = 1,
                totalMillis = 10_000L,
                remainingMillis = 9_900L
            )
        )
        runCurrent()
        val afterFirst = coordinator.queue.value.items.single { it.attachmentKey == key }
        assertEquals("THROTTLED", afterFirst.waitReason)
        assertEquals(9_900L, afterFirst.waitRemainingMillis)

        for (step in 1..1000) {
            service.waits.value = mapOf(
                key to DownloadWaitNotice(
                    attachmentKey = key,
                    reason = DownloadWaitReason.THROTTLED,
                    attempt = 1,
                    totalMillis = 10_000L,
                    remainingMillis = 9_900L - step
                )
            )
            runCurrent()
        }
        val coalesced = coordinator.queue.value.items.single { it.attachmentKey == key }
        assertEquals("THROTTLED", coalesced.waitReason)
        assertEquals(1, coordinator.queuePublishMetrics().publishCount)

        service.waits.value = emptyMap()
        runCurrent()

        val metrics = coordinator.queuePublishMetrics()
        assertEquals(2, metrics.publishCount)
        assertTrue(metrics.publishCount <= 4)
        val finalItem = coordinator.queue.value.items.single { it.attachmentKey == key }
        assertNull(finalItem.waitReason)
        assertEquals(0L, finalItem.waitRemainingMillis)

        gate.complete(Result.success(File("/tmp/wait.pdf")))
        runCurrent()
    }

    @Test
    fun healthQueueCostScopeCloseFlushesTrailingProgress() = runTest {
        val key = "SCOPE-TRAIL"
        val service = BurstFakeFileService()
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        ).apply { publishClock = { 0L } }
        val gate = CompletableDeferred<Result<File>>()

        val scope = coordinator.openBatchPublishScope()
        try {
            coordinator.enqueue(
                attachment = attachment(key),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                resolver = { gate.await() }
            )
            runCurrent()
            coordinator.resetQueuePublishMetricsForTest()
            for (bytes in listOf(100L, 400L, 900L)) {
                service.states.value = mapOf(
                    key to DownloadState.Downloading(
                        attachmentKey = key,
                        bytesRead = bytes,
                        totalBytes = 1000L
                    )
                )
                runCurrent()
            }
            val beforeClose = coordinator.queue.value.items.single { it.attachmentKey == key }
            assertEquals(0L, beforeClose.bytesDownloaded)
            assertNull(beforeClose.bytesTotal)
            scope.close()
        } finally {
            scope.close()
        }

        val metrics = coordinator.queuePublishMetrics()
        assertEquals(1, metrics.publishCount)
        assertTrue(metrics.publishCount <= 4)
        val flushed = coordinator.queue.value.items.single { it.attachmentKey == key }
        assertEquals(900L, flushed.bytesDownloaded)
        assertEquals(1000L, flushed.bytesTotal)
        assertEquals(TransferItemState.RUNNING, flushed.state)

        gate.complete(Result.success(File("/tmp/scope-trail.pdf")))
        runCurrent()
    }

    @Test
    fun healthQueueCostProductionBatchRetryRebuildsResolverWithoutHeavyClosure() = runTest {
        val storageDir = tempFolder.newFolder("storage")
        val cacheRootDir = tempFolder.newFolder("pdf-cache")
        val pdfBytes = ByteArray(64) { 0x25 }
        val fileByKey = mapOf(
            "PB1" to File(storageDir, "PB1.pdf").apply { writeBytes(pdfBytes) },
            "PB2" to File(storageDir, "PB2.pdf").apply { writeBytes(pdfBytes) }
        )
        val service = ProductionBatchFakeFileService(fileByKey, failOnceKey = "PB1")
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        ).apply { publishClock = { 0L } }
        val strings = ResourceFileAppStrings()
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val manager = PdfCacheManager(
            cacheRootDir,
            metadata,
            prefs,
            service,
            strings,
            coordinator
        )
        manager.ioDispatcher = StandardTestDispatcher(testScheduler)

        val targets = listOf("PB1", "PB2").map { key ->
            TranslationAttachmentTarget(
                itemKey = "ITEM_$key",
                itemTitle = "Paper $key",
                attachment = attachment(key),
                evidence = TranslationEvidence.FILENAME_MARKER,
                format = TranslationFormat.MONO
            )
        }
        val request = TranslationBatchExecutionRequest(
            targets = targets,
            policy = TranslationSelectionPolicy(),
            batchId = "prod-batch"
        )
        val progressEvents = mutableListOf<TranslationItemProgress>()
        val deferred = async {
            manager.prefetchTranslationBatch(
                request = request,
                onProgress = { _, _, _ -> },
                onItemState = { progressEvents += it }
            )
        }
        runCurrent()
        val report = deferred.await().getOrThrow()
        runCurrent()

        assertEquals(2, report.plannedFileCount)
        assertEquals(1, report.retainedCache)
        assertEquals(0, report.mirrored)
        assertEquals(1, report.failed)
        assertEquals(0, report.cancelled)
        assertFalse(report.stoppedBySourceFailure)
        assertEquals(4, progressEvents.size)
        assertEquals(
            1,
            progressEvents.count {
                it.attachmentKey == "PB1" && it.state == TranslationItemState.FAILED
            }
        )
        assertEquals(
            1,
            progressEvents.count {
                it.attachmentKey == "PB2" && it.state == TranslationItemState.SUCCEEDED
            }
        )
        assertEquals(0, coordinator.activeResolverCountForTest())
        assertTrue(coordinator.activeRetryFactoryCountForTest() >= 1)
        assertEquals(1, coordinator.activeRetryFactoryCountForTest())
        val failedItem = coordinator.queue.value.items.single { it.attachmentKey == "PB1" }
        assertEquals(TransferItemState.FAILED, failedItem.state)
        assertTrue(failedItem.retryable)
        assertEquals(
            TransferItemState.SUCCEEDED,
            coordinator.queue.value.items.single { it.attachmentKey == "PB2" }.state
        )
        val eventsAfterBatch = progressEvents.toList()
        assertEquals(1, service.attemptsByKey["PB1"])
        assertEquals(1, service.attemptsByKey["PB2"])

        val retried = coordinator.retryItem(failedItem.id)
        assertNotNull(retried)
        val retriedHandle = retried!!
        runCurrent()

        assertTrue(retriedHandle.result.isCompleted)
        assertTrue(retriedHandle.result.getCompleted().isSuccess)
        assertEquals(fileByKey.getValue("PB1"), retriedHandle.result.getCompleted().getOrNull())
        assertEquals(2, service.attemptsByKey["PB1"])
        assertEquals(1, service.attemptsByKey["PB2"])
        assertEquals(0, service.defaultResolveCalls)
        assertEquals(0, coordinator.activeResolverCountForTest())
        assertEquals(0, coordinator.activeRetryFactoryCountForTest())
        assertEquals(eventsAfterBatch, progressEvents)
        assertTrue(
            progressEvents.none {
                it.attachmentKey == "PB1" && it.state == TranslationItemState.SUCCEEDED
            }
        )
        assertEquals(
            TransferItemState.SUCCEEDED,
            coordinator.queue.value.items.single { it.attachmentKey == "PB1" }.state
        )
        assertEquals(
            TransferItemState.SUCCEEDED,
            coordinator.queue.value.items.single { it.attachmentKey == "PB2" }.state
        )
    }
}
