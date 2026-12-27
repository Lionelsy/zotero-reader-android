package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.transfer.AppWorkSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundWorkTracker
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferCancelReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferHandle
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferPriority
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationEvidence
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationFormat
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationSelectionPolicy
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * H1-05 red-existing boundary tests for the production prefetch coroutine working together with
 * batch closure (DESIGN-B §5.2.2 `TranslationBatchCancellationBoundaryTest`: 11 red + 1
 * GREEN_GUARD `producerCancelledWhileWaitingForTheOnlyRunningExclusiveItemCancelsIt`).
 *
 * The whole file references only symbols already present at baseline `061136c`; it compiles
 * against the baseline and fails at runtime until the H1-05 fix lands (the GREEN_GUARD test is
 * already green on baseline and only guards regressions).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TranslationBatchCancellationBoundaryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /**
     * Real [OneDriveFileManager] wrapper used as the manager's file service and resolver. Records
     * only calls that reach `real.ensureCachedForPrefetch`; [beforeReal] may short-circuit a
     * target before the real resolver, [afterReal] observes the real result before it is returned.
     */
    private class RecordingBatchPrefetchService(
        private val real: OneDriveFileManager
    ) : OneDriveFileService, PrefetchFileResolver, BudgetedPrefetchFileResolver,
        AttachmentResolutionProvenance {

        val calls = mutableListOf<String>()
        val itemStates = mutableListOf<TranslationItemProgress>()
        var beforeReal: suspend (String) -> Result<File>? = { null }
        var afterReal: suspend (String, Result<File>) -> Result<File> = { _, result -> result }

        override val downloadStates: StateFlow<Map<String, DownloadState>>
            get() = real.downloadStates

        override fun lastResolutionSource(attachmentKey: String): AttachmentResolutionSource? =
            real.lastResolutionSource(attachmentKey)

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            real.ensureCachedAttachment(attachment)

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            real.redownloadAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) {
            real.cancelDownload(attachmentKey)
        }

        override suspend fun ensureCachedForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: Long?
        ): Result<File> = resolveWithHooks(attachment.key) {
            real.ensureCachedForPrefetch(attachment, protectedAttachmentKeys, prefetchBudget)
        }

        override suspend fun ensureCachedForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: PrefetchDownloadBudget
        ): Result<File> = resolveWithHooks(attachment.key) {
            real.ensureCachedForPrefetch(attachment, protectedAttachmentKeys, prefetchBudget)
        }

        override suspend fun ensureLocalMirrorForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>
        ): Result<File> = real.ensureLocalMirrorForPrefetch(attachment, protectedAttachmentKeys)

        override suspend fun ensureLocalMirrorForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: PrefetchDownloadBudget
        ): Result<File> = real.ensureLocalMirrorForPrefetch(attachment, protectedAttachmentKeys, prefetchBudget)

        private suspend fun resolveWithHooks(
            key: String,
            realCall: suspend () -> Result<File>
        ): Result<File> {
            beforeReal(key)?.let { return it }
            calls += key
            val result = realCall()
            return afterReal(key, result)
        }
    }

    private class Fixture(
        scope: CoroutineScope,
        scheduler: TestCoroutineScheduler,
        val cacheDir: File,
        val cacheRootDir: File,
        val strings: ResourceFileAppStrings,
        val prefs: AppPreferences,
        val metadata: FakeAttachmentCacheMetadataStore,
        val recording: RecordingBatchPrefetchService
    ) {
        val gate = MaintenanceGate()
        var startAttempts = 0
        var starts = 0
        var stops = 0
        var failStartAt = 0
        var onStart: () -> Unit = {}
        val tracker = ForegroundWorkTracker(
            startService = {
                startAttempts++
                if (startAttempts == failStartAt) throw CancellationException("start boom")
                starts++
                onStart()
            },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = scope,
            fileServiceProvider = { recording },
            maintenanceGate = gate,
            workTracker = tracker
        )
        val manager = PdfCacheManager(
            cacheRootDir,
            metadata,
            prefs,
            fileService = recording,
            strings = strings,
            transferCoordinator = coordinator
        ).apply { ioDispatcher = StandardTestDispatcher(scheduler) }

        suspend fun assertSettled() {
            assertTrue("prefetch must be idle", manager.awaitPrefetchIdle(500L))
            assertEquals("no shared maintenance lease may leak", 0, gate.activeSharedCount)
            assertEquals("successful foreground starts must pair with stops", starts, stops)
            assertTrue("start attempts must cover successful starts", startAttempts >= starts)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        }
    }

    private fun TestScope.newFixture(coordinatorScope: CoroutineScope = backgroundScope): Fixture {
        val cacheDir = tempFolder.root.canonicalFile
        val cacheRootDir = cacheDir
        val strings = ResourceFileAppStrings()
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val real = newGraphFileManager(
            cacheDir = cacheDir,
            metadata = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(tokenProvider = { Result.success("test-access-token") }),
            server = server,
            strings = strings
        )
        val recording = RecordingBatchPrefetchService(real)
        return Fixture(
            scope = coordinatorScope,
            scheduler = testScheduler,
            cacheDir = cacheDir,
            cacheRootDir = cacheRootDir,
            strings = strings,
            prefs = prefs,
            metadata = metadata,
            recording = recording
        )
    }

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

    private fun targetsFor(vararg keys: String): List<TranslationAttachmentTarget> =
        keys.map { target(pdfAttachment(it)) }

    private fun batchRequest(targets: List<TranslationAttachmentTarget>) =
        TranslationBatchExecutionRequest(
            targets = targets,
            policy = TranslationSelectionPolicy(),
            batchId = null
        )

    private fun pdfBytesOf(key: String): ByteArray =
        ByteArray(PREFETCH_TEST_PDF_BYTES) { (key.hashCode() and 0xFF).toByte() }

    private fun prewrittenFileOf(cacheDir: File, key: String): File =
        File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf").apply { writeBytes(pdfBytesOf(key)) }

    private fun metadataJson(key: String, size: Int, downloadUrl: String): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            """
            {
              "id": "item-$key",
              "name": "Paper.pdf",
              "size": $size,
              "eTag": "\"etag-$key\"",
              "@microsoft.graph.downloadUrl": "$downloadUrl"
            }
            """.trimIndent()
        )

    private fun installKeyRoutedDispatcher(targetKeys: List<String>) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val key = targetKeys.firstOrNull { path.contains(it) }
                    ?: return MockResponse().setResponseCode(404)
                return if (path.startsWith("/download/")) {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytesOf(key)))
                } else {
                    metadataJson(key, PREFETCH_TEST_PDF_BYTES, server.url("/download/$key/body").toString())
                }
            }
        }
    }

    private fun assertReportConserved(report: TranslationBatchReport) {
        assertEquals(
            report.plannedFileCount,
            report.retainedCache + report.mirrored + report.evicted + report.failed +
                report.skippedOverLimit + report.skippedUnavailable + report.cancelled
        )
    }

    @Test
    fun cancelledBatchBeforeTheFirstEnqueueIsNeverEnqueuedAndReportsAllCancelled() = runTest {
        val f = newFixture()
        with(f) {
            val targets = targetsFor("T0000001", "T0000002", "T0000003")
            targets.forEach { metadata.putAttachment(it.attachment) }
            repeat(3) { index -> server.enqueuePdfDownload(index) }
            coordinator.createBatch(
                batchId = "b-early",
                label = "b-early",
                kind = TransferKind.TRANSLATION_BATCH,
                policySummary = null,
                deferFinalization = true
            )
            coordinator.cancelBatch("b-early")
            runCurrent()

            val report = manager.prefetchTranslationBatch(
                batchRequest(targets).copy(batchId = "b-early"),
                onProgress = { _, _, _ -> },
                onItemState = { recording.itemStates += it }
            ).getOrThrow()

            assertEquals(3, report.plannedFileCount)
            assertEquals(3, report.cancelled)
            assertEquals(0, report.failed)
            assertEquals(0, report.retainedCache)
            assertEquals(0, report.mirrored)
            assertFalse(report.stoppedBySourceFailure)
            assertReportConserved(report)
            assertTrue(recording.calls.isEmpty())
            assertEquals(0, server.requestCount)
            assertTrue(coordinator.queue.value.items.isEmpty())
            assertEquals(
                TransferBatchState.CANCELLED,
                coordinator.queue.value.batches.single { it.id == "b-early" }.state
            )
            assertSettled()
        }
    }

    @Test
    fun cancelDuringEnqueueStopsLaterTargetsAndCountsEveryTargetCancelled() = runTest {
        val f = newFixture()
        with(f) {
            val targets = targetsFor("T0000021", "T0000022", "T0000023")
            targets.forEach { metadata.putAttachment(it.attachment) }
            server.enqueuePdfDownload(0)
            server.enqueuePdfDownload(1)
            onStart = { if (starts == 1) coordinator.cancelBatch("b-enq") }

            val deferred = async {
                manager.prefetchTranslationBatch(
                    batchRequest(targets).copy(batchId = "b-enq"),
                    onProgress = { _, _, _ -> },
                    onItemState = { recording.itemStates += it }
                )
            }
            runCurrent()
            val report = deferred.await().getOrThrow()

            assertEquals(3, report.plannedFileCount)
            assertEquals(3, report.cancelled)
            assertEquals(0, report.failed)
            assertEquals(0, report.retainedCache)
            assertReportConserved(report)
            assertTrue(recording.calls.isEmpty())
            assertEquals(1, coordinator.queue.value.items.size)
            val onlyItem = coordinator.queue.value.items.single()
            assertEquals("T0000021", onlyItem.attachmentKey)
            assertEquals(TransferItemState.CANCELLED, onlyItem.state)
            assertTrue(
                coordinator.queue.value.items.none {
                    it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
                }
            )
            val batch = coordinator.queue.value.batches.single { it.id == "b-enq" }
            assertEquals(TransferBatchState.CANCELLED, batch.state)
            assertFalse(batch.shouldNotifyCompletion)
            assertEquals(0, server.requestCount)
            assertEquals(1, startAttempts)
            assertEquals(1, starts)
            assertEquals(1, stops)
            assertSettled()
        }
    }

    @Test
    fun cancelDuringTheLastItemsCommitConservesTheReportTotal() = runTest {
        val f = newFixture()
        with(f) {
            val firstKey = "FIRST001"
            val secondKey = "SECOND02"
            val thirdKey = "THIRD003"
            val targets = targetsFor(firstKey, secondKey, thirdKey)
            targets.forEach { metadata.putAttachment(it.attachment) }
            installKeyRoutedDispatcher(targets.map { it.attachment.key })
            prewrittenFileOf(cacheDir, firstKey)
            prewrittenFileOf(cacheDir, secondKey)
            recording.beforeReal = { key ->
                when (key) {
                    firstKey, secondKey -> Result.success(prewrittenFileOf(cacheDir, key))
                    else -> null
                }
            }
            recording.afterReal = { key, result ->
                if (key == thirdKey && result.isSuccess) {
                    coordinator.cancelBatch("b-last")
                }
                result
            }
            val progress = mutableListOf<Triple<Int, Int, String>>()

            val deferred = async {
                manager.prefetchTranslationBatch(
                    batchRequest(targets).copy(batchId = "b-last"),
                    onProgress = { done, total, key -> progress += Triple(done, total, key) },
                    onItemState = { recording.itemStates += it }
                )
            }
            runCurrent()
            val report = deferred.await().getOrThrow()
            runCurrent()

            assertEquals(3, report.plannedFileCount)
            assertEquals(2, report.retainedCache)
            assertEquals(1, report.cancelled)
            assertEquals(0, report.failed)
            assertReportConserved(report)
            assertEquals(
                TransferItemState.SUCCEEDED,
                coordinator.queue.value.items.single { it.attachmentKey == firstKey }.state
            )
            assertEquals(
                TransferItemState.SUCCEEDED,
                coordinator.queue.value.items.single { it.attachmentKey == secondKey }.state
            )
            assertEquals(
                TransferItemState.CANCELLED,
                coordinator.queue.value.items.single { it.attachmentKey == thirdKey }.state
            )
            assertEquals(
                listOf(thirdKey),
                coordinator.queue.value.items
                    .filter { it.state == TransferItemState.CANCELLED }
                    .map { it.attachmentKey }
            )
            assertEquals(listOf(thirdKey), recording.calls)
            assertEquals(2, server.requestCount)
            assertEquals(
                TransferBatchState.CANCELLED,
                coordinator.queue.value.batches.single { it.id == "b-last" }.state
            )
            assertEquals(4, progress.size)
            assertEquals(Triple(0, 3, ""), progress.first())
            assertEquals(listOf(1, 2, 3), progress.drop(1).map { it.first })
            assertEquals(listOf(firstKey, secondKey, thirdKey), progress.drop(1).map { it.third })
            assertTrue(progress.all { it.second == 3 })
            assertEquals(3, progress.last().first)
            assertSettled()
        }
    }

    @Test
    fun sourceFailureClosesLateAdmissionIntoTheSameTranslationBatch() = runTest {
        val f = newFixture()
        with(f) {
            val firstKey = "S0000001"
            val secondKey = "S0000002"
            val targets = targetsFor(firstKey, secondKey)
            targets.forEach { metadata.putAttachment(it.attachment) }
            server.enqueuePdfDownload(0)
            recording.beforeReal = { key ->
                if (key == firstKey) Result.failure(OneDriveAuthException("expired")) else null
            }
            var lateStarts = 0
            var lateHandle: TransferHandle? = null
            val deferred = async {
                manager.prefetchTranslationBatch(
                    batchRequest(targets).copy(batchId = "b-src"),
                    onProgress = { done, _, key ->
                        if (done == 1 && key == firstKey) {
                            lateHandle = coordinator.enqueue(
                                attachment = pdfAttachment("LATE-S1"),
                                kind = TransferKind.TRANSLATION_BATCH,
                                priority = TransferPriority.USER_BATCH,
                                batchId = "b-src",
                                resolver = {
                                    lateStarts++
                                    Result.success(File("health-ok-LATE-S1.pdf"))
                                }
                            )
                        }
                    },
                    onItemState = { recording.itemStates += it }
                )
            }
            runCurrent()
            val report = deferred.await().getOrThrow()
            runCurrent()

            assertEquals(2, report.plannedFileCount)
            assertEquals(1, report.retainedCache)
            assertEquals(1, report.failed)
            assertEquals(0, report.cancelled)
            assertEquals(0, report.skippedOverLimit)
            assertTrue(report.stoppedBySourceFailure)
            assertReportConserved(report)
            assertEquals(
                1,
                recording.itemStates.count { it.attachmentKey == firstKey && it.state == TranslationItemState.FAILED }
            )
            assertEquals(
                1,
                recording.itemStates.count { it.attachmentKey == secondKey && it.state == TranslationItemState.SUCCEEDED }
            )
            assertEquals(
                TransferItemState.FAILED,
                coordinator.queue.value.items.single { it.attachmentKey == firstKey }.state
            )
            assertEquals(
                TransferItemState.SUCCEEDED,
                coordinator.queue.value.items.single { it.attachmentKey == secondKey }.state
            )
            val batch = coordinator.queue.value.batches.single { it.id == "b-src" }
            assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batch.state)
            assertTrue(batch.shouldNotifyCompletion)
            val captured = lateHandle
            assertNotNull(captured)
            val late = captured!!
            assertTrue(late.result.isCompleted)
            val lateError = late.result.await().exceptionOrNull()
            assertTrue("late enqueue must fail with DownloadCancelledException", lateError is DownloadCancelledException)
            assertEquals("Download cancelled for attachment LATE-S1", lateError?.message)
            assertEquals(0, lateStarts)
            assertEquals("LATE-S1", late.attachmentKey)
            assertTrue(coordinator.queue.value.items.none { it.id == late.transferId })
            assertEquals(listOf(secondKey), recording.calls)
            assertEquals(2, server.requestCount)
            assertSettled()
        }
    }

    @Test
    fun systemTimeoutCancelsARunningTranslationBatchAndClosesLateAdmission() = runTest {
        val f = newFixture()
        with(f) {
            val firstKey = "TMOUT001"
            val secondKey = "TMOUT002"
            val targets = targetsFor(firstKey, secondKey)
            targets.forEach { metadata.putAttachment(it.attachment) }
            val resolverGates = mapOf(
                firstKey to CompletableDeferred<Unit>(),
                secondKey to CompletableDeferred<Unit>()
            )
            val entered = mutableListOf<String>()
            recording.beforeReal = { key ->
                entered += key
                resolverGates.getValue(key).await()
                null
            }
            val deferred = async {
                manager.prefetchTranslationBatch(
                    batchRequest(targets).copy(batchId = "b-timeout"),
                    onProgress = { _, _, _ -> },
                    onItemState = { recording.itemStates += it }
                )
            }
            runCurrent()
            assertEquals(2, coordinator.queue.value.activeCount)
            assertEquals(2, entered.size)
            assertEquals(setOf(firstKey, secondKey), entered.toSet())
            assertTrue(coordinator.queue.value.items.all { it.state == TransferItemState.RUNNING })

            coordinator.cancelAllForSystemTimeout()
            runCurrent()
            val report = deferred.await().getOrThrow()

            assertEquals(2, report.plannedFileCount)
            assertEquals(2, report.cancelled)
            assertEquals(0, report.failed)
            assertReportConserved(report)
            assertEquals(1, coordinator.notices.value.size)
            assertEquals(TransferCancelReason.SYSTEM_TIMEOUT, coordinator.notices.value.single().reason)
            val batch = coordinator.queue.value.batches.single { it.id == "b-timeout" }
            assertEquals(TransferBatchState.CANCELLED, batch.state)
            assertFalse(batch.shouldNotifyCompletion)
            assertTrue(
                coordinator.queue.value.items.none {
                    it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
                }
            )
            assertTrue(coordinator.queue.value.items.all { it.state == TransferItemState.CANCELLED })

            var lateStarts = 0
            val late = coordinator.enqueue(
                attachment = pdfAttachment("LATE-T1"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.USER_BATCH,
                batchId = "b-timeout",
                resolver = {
                    lateStarts++
                    Result.success(File("health-ok-LATE-T1.pdf"))
                }
            )
            runCurrent()
            assertTrue(late.result.isCompleted)
            val lateError = late.result.await().exceptionOrNull()
            assertTrue("late enqueue must fail with DownloadCancelledException", lateError is DownloadCancelledException)
            assertEquals("Download cancelled for attachment LATE-T1", lateError?.message)
            assertEquals(0, lateStarts)
            assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE-T1" })
            assertEquals(1, coordinator.notices.value.size)
            assertEquals(TransferCancelReason.SYSTEM_TIMEOUT, coordinator.notices.value.single().reason)
            assertEquals(0, server.requestCount)
            assertSettled()
        }
    }

    @Test
    fun cancellingABatchDoesNotWaitForASharedReaderTransferToFinish() = runTest {
        val f = newFixture()
        with(f) {
            val readerKey = "READER01"
            val otherKey = "OTHER001"
            val targets = targetsFor(readerKey, otherKey)
            targets.forEach { metadata.putAttachment(it.attachment) }
            val readerFile = prewrittenFileOf(cacheDir, readerKey)
            val otherFile = prewrittenFileOf(cacheDir, otherKey)
            val readerGate = CompletableDeferred<Unit>()
            var readerRuns = 0
            recording.beforeReal = { key ->
                if (key == otherKey) Result.success(otherFile) else null
            }
            val readerHandle = coordinator.enqueue(
                attachment = pdfAttachment(readerKey),
                kind = TransferKind.READER_OPEN,
                priority = TransferPriority.INTERACTIVE,
                batchId = null,
                resolver = {
                    readerRuns++
                    readerGate.await()
                    Result.success(readerFile)
                }
            )
            runCurrent()
            assertEquals(
                TransferItemState.RUNNING,
                coordinator.queue.value.items.single { it.attachmentKey == readerKey }.state
            )
            assertEquals(1, readerRuns)
            assertFalse(readerHandle.result.isCompleted)

            val deferred = async {
                manager.prefetchTranslationBatch(
                    batchRequest(targets).copy(batchId = "b-shared"),
                    onProgress = { _, _, _ -> },
                    onItemState = { recording.itemStates += it }
                )
            }
            runCurrent()
            assertEquals(
                TransferItemState.SUCCEEDED,
                coordinator.queue.value.items.single { it.attachmentKey == otherKey }.state
            )
            assertEquals(
                TransferItemState.RUNNING,
                coordinator.queue.value.items.single { it.attachmentKey == readerKey }.state
            )
            assertFalse(deferred.isCompleted)

            assertTrue(coordinator.cancelBatch("b-shared"))
            runCurrent()
            assertTrue("the batch prefetch must stop in the same runCurrent", deferred.isCompleted)
            val report = deferred.await().getOrThrow()
            assertEquals(2, report.plannedFileCount)
            assertEquals(1, report.retainedCache)
            assertEquals(1, report.cancelled)
            assertEquals(0, report.failed)
            assertReportConserved(report)
            assertEquals(
                TransferItemState.SUCCEEDED,
                coordinator.queue.value.items.single { it.attachmentKey == otherKey }.state
            )
            assertFalse("the shared reader transfer must keep running", readerHandle.result.isCompleted)
            val batch = coordinator.queue.value.batches.single { it.id == "b-shared" }
            assertEquals(TransferBatchState.CANCELLED, batch.state)
            assertFalse(batch.shouldNotifyCompletion)
            assertTrue(recording.calls.isEmpty())
            assertEquals(0, server.requestCount)

            readerGate.complete(Unit)
            runCurrent()
            assertTrue(readerHandle.result.isCompleted)
            val readerResult = readerHandle.result.await()
            assertTrue(readerResult.isSuccess)
            assertEquals(readerFile, readerResult.getOrNull())
            assertEquals(1, readerRuns)
            assertEquals(
                TransferItemState.SUCCEEDED,
                coordinator.queue.value.items.single { it.attachmentKey == readerKey }.state
            )
            assertEquals(
                TransferBatchState.CANCELLED,
                coordinator.queue.value.batches.single { it.id == "b-shared" }.state
            )
            assertEquals(0, server.requestCount)
            assertSettled()
        }
    }

    @Test
    fun cancellingAndReopeningWithANewBatchIdDownloadsEachTargetExactlyOnce() = runTest {
        val f = newFixture()
        with(f) {
            val targets = targetsFor("T0000051", "T0000052", "T0000053")
            targets.forEach { metadata.putAttachment(it.attachment) }
            val targetKeys = targets.map { it.attachment.key }
            installKeyRoutedDispatcher(targetKeys)
            coordinator.createBatch(
                batchId = "b-old",
                label = "b-old",
                kind = TransferKind.TRANSLATION_BATCH,
                policySummary = null,
                deferFinalization = true
            )
            assertFalse(coordinator.cancelBatch("b-old"))
            runCurrent()

            val deferredOld = async {
                manager.prefetchTranslationBatch(
                    batchRequest(targets).copy(batchId = "b-old"),
                    onProgress = { _, _, _ -> },
                    onItemState = { recording.itemStates += it }
                )
            }
            runCurrent()
            val reportOld = deferredOld.await().getOrThrow()
            assertEquals(3, reportOld.plannedFileCount)
            assertEquals(3, reportOld.cancelled)
            assertEquals(0, reportOld.failed)
            assertEquals(0, reportOld.retainedCache)
            assertFalse(reportOld.stoppedBySourceFailure)
            assertReportConserved(reportOld)
            assertTrue(recording.calls.isEmpty())
            assertEquals(0, server.requestCount)

            val deferredNew = async {
                manager.prefetchTranslationBatch(
                    batchRequest(targets).copy(batchId = "b-new"),
                    onProgress = { _, _, _ -> },
                    onItemState = { recording.itemStates += it }
                )
            }
            runCurrent()
            val reportNew = deferredNew.await().getOrThrow()
            runCurrent()

            assertEquals(3, reportNew.plannedFileCount)
            assertEquals(3, reportNew.retainedCache)
            assertEquals(0, reportNew.cancelled)
            assertEquals(0, reportNew.failed)
            assertReportConserved(reportNew)
            assertEquals(6, server.requestCount)
            assertEquals(3, recording.calls.size)
            assertEquals(targetKeys.toSet(), recording.calls.toSet())
            targetKeys.forEach { key ->
                assertEquals(1, recording.calls.count { it == key })
            }
            assertEquals(
                TransferBatchState.CANCELLED,
                coordinator.queue.value.batches.single { it.id == "b-old" }.state
            )
            assertEquals(
                TransferBatchState.COMPLETED,
                coordinator.queue.value.batches.single { it.id == "b-new" }.state
            )
            assertSettled()
        }
    }

    @Test
    fun producerCancelledBeforeTheFirstEnqueueCancelsTheBatchAndEnqueuesNothing() = runTest {
        val f = newFixture()
        with(f) {
            val targets = targetsFor("T0000031", "T0000032", "T0000033")
            targets.forEach { metadata.putAttachment(it.attachment) }
            repeat(3) { index -> server.enqueuePdfDownload(index) }
            var result: Result<TranslationBatchReport>? = null
            lateinit var job: Job
            job = launch {
                result = manager.prefetchTranslationBatch(
                    batchRequest(targets).copy(batchId = "b-pre"),
                    onProgress = { done, _, _ -> if (done == 0) job.cancel() },
                    onItemState = { recording.itemStates += it }
                )
            }
            runCurrent()
            job.join()
            runCurrent()

            assertTrue(job.isCancelled)
            assertTrue(recording.calls.isEmpty())
            assertEquals(0, server.requestCount)
            assertTrue(coordinator.queue.value.items.isEmpty())
            assertTrue(
                coordinator.queue.value.items.none {
                    it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
                }
            )
            val batch = coordinator.queue.value.batches.single { it.id == "b-pre" }
            assertEquals(TransferBatchState.CANCELLED, batch.state)
            assertFalse(batch.shouldNotifyCompletion)
            assertTrue("a cancelled producer must not produce a report", result == null)
            assertSettled()
        }
    }

    @Test
    fun producerCancelledDuringEnqueueCancelsTheBatchWithoutRunningResolvers() = runTest {
        val f = newFixture()
        with(f) {
            val targets = targetsFor("T0000041", "T0000042", "T0000043")
            targets.forEach { metadata.putAttachment(it.attachment) }
            var result: Result<TranslationBatchReport>? = null
            lateinit var job: Job
            onStart = { job.cancel() }
            job = launch {
                result = manager.prefetchTranslationBatch(
                    batchRequest(targets).copy(batchId = "b-enq-job"),
                    onProgress = { _, _, _ -> },
                    onItemState = { recording.itemStates += it }
                )
            }
            runCurrent()
            job.join()
            runCurrent()

            assertTrue(job.isCancelled)
            assertTrue(recording.calls.isEmpty())
            assertEquals(0, server.requestCount)
            assertEquals(1, coordinator.queue.value.items.size)
            val onlyItem = coordinator.queue.value.items.single()
            assertEquals("T0000041", onlyItem.attachmentKey)
            assertEquals(TransferItemState.CANCELLED, onlyItem.state)
            assertTrue(
                coordinator.queue.value.items.none {
                    it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
                }
            )
            val batch = coordinator.queue.value.batches.single { it.id == "b-enq-job" }
            assertEquals(TransferBatchState.CANCELLED, batch.state)
            assertFalse(batch.shouldNotifyCompletion)
            assertTrue("a cancelled producer must not produce a report", result == null)
            assertSettled()
        }
    }

    // GREEN_GUARD: baseline-green regression guard, not red evidence for Wave 2a. The baseline
    // already cancels the only exclusive item through the outer catch; the fixed implementation
    // must keep that end state after adding awaitBatchResultOrCut/ensureActive.
    @Test
    fun producerCancelledWhileWaitingForTheOnlyRunningExclusiveItemCancelsIt() = runTest {
        val f = newFixture()
        with(f) {
            val targets = targetsFor("W0000001")
            targets.forEach { metadata.putAttachment(it.attachment) }
            // Design's local deferred gate is named `resolverGate` here because `gate` is the
            // fixture's MaintenanceGate.
            val resolverGate = CompletableDeferred<Unit>()
            val beforeRealCalls = mutableListOf<String>()
            recording.beforeReal = { key ->
                beforeRealCalls += key
                resolverGate.await()
                null
            }
            var result: Result<TranslationBatchReport>? = null
            lateinit var job: Job
            job = launch {
                manager.prefetchTranslationBatch(
                    batchRequest(targets).copy(batchId = "b-wait"),
                    onProgress = { _, _, _ -> },
                    onItemState = { recording.itemStates += it }
                )
            }
            runCurrent()
            assertEquals(
                TransferItemState.RUNNING,
                coordinator.queue.value.items.single { it.attachmentKey == "W0000001" }.state
            )
            assertEquals(listOf("W0000001"), beforeRealCalls)

            job.cancel()
            runCurrent()
            job.join()
            runCurrent()

            assertTrue(job.isCancelled)
            assertEquals(listOf("W0000001"), beforeRealCalls)
            assertEquals(
                TransferItemState.CANCELLED,
                coordinator.queue.value.items.single { it.attachmentKey == "W0000001" }.state
            )
            assertTrue(
                coordinator.queue.value.items.none {
                    it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
                }
            )
            val batch = coordinator.queue.value.batches.single { it.id == "b-wait" }
            assertEquals(TransferBatchState.CANCELLED, batch.state)
            assertFalse(batch.shouldNotifyCompletion)
            assertTrue(recording.calls.isEmpty())
            assertEquals(0, server.requestCount)
            assertTrue("a cancelled producer must not produce a report", result == null)
            assertSettled()
        }
    }

    @Test
    fun reusingACompletedBatchIdReportsAllCancelledWithoutDownloading() = runTest {
        val f = newFixture()
        with(f) {
            coordinator.createBatch(
                batchId = "b-done",
                label = "b-done",
                kind = TransferKind.TRANSLATION_BATCH,
                policySummary = null,
                deferFinalization = true
            )
            val done = coordinator.enqueue(
                attachment = pdfAttachment("DONE0001"),
                kind = TransferKind.TRANSLATION_BATCH,
                batchId = "b-done",
                resolver = { Result.success(File("health-ok-DONE0001.pdf")) }
            )
            runCurrent()
            assertTrue(done.result.isCompleted)
            assertTrue(done.result.await().isSuccess)
            coordinator.finalizeBatch("b-done", emptySet())
            runCurrent()
            val doneBatch = coordinator.queue.value.batches.single { it.id == "b-done" }
            assertEquals(TransferBatchState.COMPLETED, doneBatch.state)
            val notifyBefore = doneBatch.shouldNotifyCompletion
            assertTrue(notifyBefore)

            val targets = targetsFor("T0000011", "T0000012")
            targets.forEach { metadata.putAttachment(it.attachment) }
            server.enqueuePdfDownload(0)
            server.enqueuePdfDownload(1)
            val report = manager.prefetchTranslationBatch(
                batchRequest(targets).copy(batchId = "b-done"),
                onProgress = { _, _, _ -> },
                onItemState = { recording.itemStates += it }
            ).getOrThrow()
            runCurrent()

            assertEquals(2, report.plannedFileCount)
            assertEquals(2, report.cancelled)
            assertEquals(0, report.failed)
            assertEquals(0, report.retainedCache)
            assertEquals(0, report.mirrored)
            assertFalse(report.stoppedBySourceFailure)
            assertReportConserved(report)
            assertTrue(recording.calls.isEmpty())
            assertEquals(0, server.requestCount)
            assertTrue(
                coordinator.queue.value.items.none {
                    it.attachmentKey == "T0000011" || it.attachmentKey == "T0000012"
                }
            )
            val afterBatch = coordinator.queue.value.batches.single { it.id == "b-done" }
            assertEquals(TransferBatchState.COMPLETED, afterBatch.state)
            assertEquals(notifyBefore, afterBatch.shouldNotifyCompletion)
            targets.forEach { targetItem ->
                val key = targetItem.attachment.key
                val events = recording.itemStates.filter { it.attachmentKey == key }
                assertEquals(1, events.size)
                assertEquals(TranslationItemState.CANCELLED, events.single().state)
            }
            assertSettled()
        }
    }

    @Test
    fun sourceFailureClosedBatchRejectsEveryTargetAsFailedWithoutEnqueue() = runTest {
        val f = newFixture()
        with(f) {
            coordinator.createBatch(
                batchId = "b-src",
                label = "b-src",
                kind = TransferKind.TRANSLATION_BATCH,
                policySummary = null,
                deferFinalization = true
            )
            val stop = coordinator.enqueue(
                attachment = pdfAttachment("STOP0001"),
                kind = TransferKind.TRANSLATION_BATCH,
                batchId = "b-src",
                resolver = { Result.failure(OneDriveAuthException("expired")) }
            )
            runCurrent()
            assertTrue(stop.result.isCompleted)
            assertTrue(stop.result.await().isFailure)
            assertEquals(
                TransferItemState.FAILED,
                coordinator.queue.value.items.single { it.attachmentKey == "STOP0001" }.state
            )

            val targets = targetsFor("S0000011", "S0000012")
            targets.forEach { metadata.putAttachment(it.attachment) }
            server.enqueuePdfDownload(0)
            server.enqueuePdfDownload(1)
            val result = manager.prefetchTranslationBatch(
                batchRequest(targets).copy(batchId = "b-src"),
                onProgress = { _, _, _ -> },
                onItemState = { recording.itemStates += it }
            )
            runCurrent()

            assertTrue(recording.calls.isEmpty())
            assertEquals(0, server.requestCount)
            targets.forEach { targetItem ->
                val key = targetItem.attachment.key
                val events = recording.itemStates.filter { it.attachmentKey == key }
                assertEquals(1, events.size)
                assertEquals(TranslationItemState.FAILED, events.single().state)
            }
            assertTrue(
                coordinator.queue.value.items.none {
                    it.attachmentKey == "S0000011" || it.attachmentKey == "S0000012"
                }
            )
            assertTrue("an all-failed reuse must settle as failure", result.isFailure)
            val failure = result.exceptionOrNull()
            assertTrue("an all-failed reuse wraps into SafeDownloadException, was $failure", failure is SafeDownloadException)
            assertFalse("a source-failure close must not be reported as cancellation", failure is DownloadCancelledException)
            val batch = coordinator.queue.value.batches.single { it.id == "b-src" }
            assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batch.state)
            assertTrue(batch.shouldNotifyCompletion)
            assertTrue(coordinator.notices.value.isEmpty())
            assertSettled()
        }
    }

    @Test
    fun sourceFailureWinningBetweenClosedCheckAndEnqueueClassifiesRejectedTargetAsFailed() = runTest {
        val coordinatorScope = CoroutineScope(Dispatchers.Unconfined)
        val f = newFixture(coordinatorScope)
        with(f) {
            val targets = targetsFor("R0000001", "R0000002")
            targets.forEach { metadata.putAttachment(it.attachment) }
            // The hook closes the batch by a real source-stopping resolver failure right after the
            // producer's isBatchClosed check returned false and before its enqueue takes the lock.
            manager.beforeBatchEnqueueForTest = { key ->
                if (key == "R0000001") {
                    coordinator.enqueue(
                        attachment = pdfAttachment("STOP0002"),
                        kind = TransferKind.TRANSLATION_BATCH,
                        priority = TransferPriority.USER_BATCH,
                        batchId = "b-race",
                        resolver = { Result.failure(OneDriveAuthException("expired")) }
                    )
                }
            }
            val result = manager.prefetchTranslationBatch(
                batchRequest(targets).copy(batchId = "b-race"),
                onProgress = { _, _, _ -> },
                onItemState = { recording.itemStates += it }
            )
            runCurrent()

            assertTrue(recording.calls.isEmpty())
            assertEquals(0, server.requestCount)
            targets.forEach { targetItem ->
                val key = targetItem.attachment.key
                val events = recording.itemStates.filter { it.attachmentKey == key }
                assertEquals(1, events.size)
                assertEquals(TranslationItemState.FAILED, events.single().state)
            }
            assertTrue("an all-failed admission race must settle as failure: $result", result.isFailure)
            val failure = result.exceptionOrNull()
            assertTrue("expected SafeDownloadException, was $failure", failure is SafeDownloadException)
            assertFalse(
                "a source-failure close must not be reported as cancellation",
                failure is DownloadCancelledException
            )
            val batch = coordinator.queue.value.batches.single { it.id == "b-race" }
            assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batch.state)
            assertTrue(batch.shouldNotifyCompletion)
            assertTrue(coordinator.notices.value.isEmpty())
            assertSettled()
        }
    }
}
