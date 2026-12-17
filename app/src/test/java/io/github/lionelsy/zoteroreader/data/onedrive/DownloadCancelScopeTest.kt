package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Scoped cancellation for [OneDriveFileManager]: cancelling one operation for a key must not
 * cancel another operation already running or queued for the same attachment.
 */
class DownloadCancelScopeTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var prefs: AppPreferences
    private lateinit var fileManager: OneDriveFileManager

    private val key = "SCOPE001"
    private val activeBytes = "%PDF-1.7\nThe active transfer".toByteArray()
    private val queuedBytes = "%PDF-1.7\nThe queued transfer".toByteArray()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        cacheDir = tempFolder.newFolder("pdf_cache")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        this.prefs = prefs
        metadata = FakeAttachmentCacheMetadataStore()
        metadata.putAttachment(
            AttachmentEntity(
                key = key,
                parentItemKey = "ITEM_$key",
                filename = "Paper.pdf",
                contentType = "application/pdf"
            )
        )
        fileManager = newGraphFileManager(
            cacheDir = cacheDir,
            metadata = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(tokenProvider = { Result.success("test-access-token") }),
            server = server,
            strings = strings
        )
    }

    @After
    fun tearDown() {
        fileManager.cancelDownload(key)
        server.shutdown()
    }

    private fun attachment(): AttachmentEntity = metadata.attachments.getValue(key)

    private fun metadataResponse(downloadPath: String, size: Int): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            """
            {
              "id": "scope-item",
              "name": "Paper.pdf",
              "size": $size,
              "eTag": "\"etag-scope\"",
              "@microsoft.graph.downloadUrl": "${server.url(downloadPath)}"
            }
            """.trimIndent()
        )

    private suspend fun captureOutcome(block: suspend () -> Result<File>): Result<File> =
        try {
            block()
        } catch (ce: CancellationException) {
            Result.failure(ce)
        }

    @Test
    fun cancellingTheQueuedOperationLeavesTheActiveDownloadAndItsStateIntact() = runBlocking {
        val activeStarted = CountDownLatch(1)
        val releaseActive = CountDownLatch(1)
        val metadataRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/download/active") -> {
                        activeStarted.countDown()
                        releaseActive.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(200).setBody(Buffer().write(activeBytes))
                    }
                    path.startsWith("/download/queued") ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(queuedBytes))
                    else -> {
                        val index = metadataRequests.getAndIncrement()
                        if (index == 0) {
                            metadataResponse("/download/active", activeBytes.size)
                        } else {
                            metadataResponse("/download/queued", queuedBytes.size)
                        }
                    }
                }
            }
        }

        val activeOutcome = CompletableDeferred<Result<File>>()
        val activeJob = launch(Dispatchers.IO) {
            activeOutcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }
        assertTrue("the active download must reach the server", activeStarted.await(5, TimeUnit.SECONDS))

        val queuedOutcome = CompletableDeferred<Result<File>>()
        val queuedJob = launch(start = CoroutineStart.UNDISPATCHED) {
            queuedOutcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }
        try {
            assertTrue(
                "cancelOperation must hit the queued operation",
                fileManager.cancelOperation(key, queuedJob)
            )
            assertNotNull(
                "cancelling a queued operation must not clear the active download state",
                fileManager.downloadStates.value[key]
            )
        } finally {
            releaseActive.countDown()
        }

        withTimeout(5_000L) { activeJob.join() }
        val activeResult = activeOutcome.await()
        assertTrue(
            "the active download must still succeed: ${activeResult.exceptionOrNull()}",
            activeResult.isSuccess
        )
        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertTrue("the active download must land on disk: $target", target.exists())
        assertArrayEquals(activeBytes, target.readBytes())
        assertTrue(
            "the active download publishes Cached after completion: ${fileManager.downloadStates.value[key]}",
            fileManager.downloadStates.value[key] is DownloadState.Cached
        )

        withTimeout(5_000L) { queuedJob.join() }
        val queuedResult = queuedOutcome.await()
        assertTrue("the cancelled queued operation must fail: $queuedResult", queuedResult.isFailure)
    }

    private suspend fun assertQueuedOperationSurvives(
        cancelActive: (OneDriveFileManager, Job) -> Unit
    ) = coroutineScope {
        val activeStarted = CountDownLatch(1)
        val metadataRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/download/active") -> {
                        activeStarted.countDown()
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    path.startsWith("/download/queued") ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(queuedBytes))
                    else -> {
                        val index = metadataRequests.getAndIncrement()
                        if (index == 0) {
                            metadataResponse("/download/active", activeBytes.size)
                        } else {
                            metadataResponse("/download/queued", queuedBytes.size)
                        }
                    }
                }
            }
        }

        val activeOutcome = CompletableDeferred<Result<File>>()
        val activeJob = launch(Dispatchers.IO) {
            activeOutcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }
        assertTrue("the active download must reach the server", activeStarted.await(5, TimeUnit.SECONDS))

        val queuedOutcome = CompletableDeferred<Result<File>>()
        val queuedJob = launch(start = CoroutineStart.UNDISPATCHED) {
            queuedOutcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }

        cancelActive(fileManager, activeJob)
        withTimeout(5_000L) { activeJob.join() }
        withTimeout(5_000L) { queuedJob.join() }

        val activeResult = activeOutcome.await()
        assertTrue(
            "the active operation must be cancelled: ${activeResult.exceptionOrNull()}",
            activeResult.isFailure
        )
        val queuedResult = queuedOutcome.await()
        assertTrue(
            "the queued operation must still succeed: ${queuedResult.exceptionOrNull()}",
            queuedResult.isSuccess
        )
        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertTrue("the queued download must land on disk: $target", target.exists())
        assertArrayEquals(queuedBytes, target.readBytes())
        assertTrue(
            "the queued download publishes Cached: ${fileManager.downloadStates.value[key]}",
            fileManager.downloadStates.value[key] is DownloadState.Cached
        )
        assertTrue(
            "no operation may remain: ${fileManager.activeOperationKeys()}",
            fileManager.activeOperationKeys().isEmpty()
        )
    }

    @Test
    fun cancellingTheActiveOperationByJobKeepsTheQueuedOperationAlive() = runBlocking {
        assertQueuedOperationSurvives { manager, activeJob ->
            assertTrue("cancelOperation must hit the active operation", manager.cancelOperation(key, activeJob))
        }
    }

    @Test
    fun cancellingTheActiveDownloadKeepsTheQueuedOperationAlive() = runBlocking {
        assertQueuedOperationSurvives { manager, _ ->
            assertTrue("cancelActiveDownload must hit the active transfer", manager.cancelActiveDownload(key))
        }
    }

    @Test
    fun cancellingOperationsOwnedByTheActiveJobKeepsTheQueuedOperationAlive() = runBlocking {
        assertQueuedOperationSurvives { manager, activeJob ->
            assertEquals(
                "the active job owns exactly one operation",
                1,
                manager.cancelOperationsOwnedBy(activeJob)
            )
        }
    }

    @Test
    fun cancellingWithAnUnrelatedJobReportsNoHitAndLeavesTheActiveDownloadRunning() = runBlocking {
        val activeStarted = CountDownLatch(1)
        val releaseActive = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return if (path.startsWith("/download/active")) {
                    activeStarted.countDown()
                    releaseActive.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setBody(Buffer().write(activeBytes))
                } else {
                    metadataResponse("/download/active", activeBytes.size)
                }
            }
        }

        val activeOutcome = CompletableDeferred<Result<File>>()
        val activeJob = launch(Dispatchers.IO) {
            activeOutcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }
        assertTrue("the active download must reach the server", activeStarted.await(5, TimeUnit.SECONDS))
        try {
            assertFalse(
                "an unrelated job owns no operation for the key",
                fileManager.cancelOperation(key, Job())
            )
            assertNotNull(
                "an unmatched scoped cancel must not clear the active download state",
                fileManager.downloadStates.value[key]
            )
        } finally {
            releaseActive.countDown()
        }

        withTimeout(5_000L) { activeJob.join() }
        val activeResult = activeOutcome.await()
        assertTrue(
            "the active download must still succeed: ${activeResult.exceptionOrNull()}",
            activeResult.isSuccess
        )
        assertTrue(
            "the active download publishes Cached: ${fileManager.downloadStates.value[key]}",
            fileManager.downloadStates.value[key] is DownloadState.Cached
        )
    }

    @Test
    fun cancellingOperationsOwnedByAParentJobStopsAChildCoroutineOperation() = runBlocking {
        val activeStarted = CountDownLatch(1)
        val metadataRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/download/active") -> {
                        activeStarted.countDown()
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    path.startsWith("/download/queued") ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(queuedBytes))
                    else -> {
                        val index = metadataRequests.getAndIncrement()
                        if (index == 0) {
                            metadataResponse("/download/active", activeBytes.size)
                        } else {
                            metadataResponse("/download/queued", queuedBytes.size)
                        }
                    }
                }
            }
        }

        val activeOutcome = CompletableDeferred<Result<File>>()
        val activeJob = launch(Dispatchers.IO) {
            withContext(Dispatchers.Default) {
                activeOutcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
            }
        }
        assertTrue("the active download must reach the server", activeStarted.await(5, TimeUnit.SECONDS))
        val queuedOutcome = CompletableDeferred<Result<File>>()
        val queuedJob = launch(start = CoroutineStart.UNDISPATCHED) {
            queuedOutcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }

        assertEquals(
            "the parent job owns the child coroutine's operation",
            1,
            fileManager.cancelOperationsOwnedBy(activeJob)
        )
        withTimeout(5_000L) { activeJob.join() }
        withTimeout(5_000L) { queuedJob.join() }

        assertTrue("the child operation must be cancelled", activeOutcome.await().isFailure)
        val queuedResult = queuedOutcome.await()
        assertTrue(
            "a queued operation owned by another job must survive: ${queuedResult.exceptionOrNull()}",
            queuedResult.isSuccess
        )
        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertTrue("the queued download must land on disk: $target", target.exists())
        assertArrayEquals(queuedBytes, target.readBytes())
        assertTrue(
            "the queued download publishes Cached: ${fileManager.downloadStates.value[key]}",
            fileManager.downloadStates.value[key] is DownloadState.Cached
        )
    }

    @Test
    fun cancellingTheActiveOperationAtTheCommitWindowKeepsTheCommittedCopyAsOfflineTruth() = runBlocking {
        server.enqueue(metadataResponse("/download/commit", activeBytes.size))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(activeBytes)))
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        fileManager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.FILE_REPLACED) {
                reached.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }

        val outcome = CompletableDeferred<Result<File>>()
        val operationJob = launch(Dispatchers.IO) {
            outcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }
        try {
            assertTrue("download did not reach the commit window", reached.await(5, TimeUnit.SECONDS))
            assertTrue(
                "cancelOperation must hit the committing operation",
                fileManager.cancelOperation(key, operationJob)
            )
        } finally {
            release.countDown()
        }
        withTimeout(5_000L) { operationJob.join() }
        fileManager.onDownloadCommitCheckpoint = null

        val result = outcome.await()
        assertTrue("a cancelled open must fail instead of opening", result.isFailure)
        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertTrue("the committed copy must survive the scoped cancel: $target", target.exists())
        assertArrayEquals(activeBytes, target.readBytes())
        assertEquals(
            "the committed row must point at the kept copy",
            target.path,
            attachment().localCachePath
        )
        assertTrue(
            "the kept copy and its committed row are offline truth after the scoped cancel",
            isOfflineTruth(attachment(), cacheDir)
        )
        assertNull("a cancelled open publishes no download state", fileManager.downloadStates.value[key])
    }

    @Test
    fun wholeKeyCancelDownloadStillStopsActiveAndQueuedOperationsAndResetsState() = runBlocking {
        val activeStarted = CountDownLatch(1)
        val metadataRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/download/active") -> {
                        activeStarted.countDown()
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    path.startsWith("/download/queued") ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(queuedBytes))
                    else -> {
                        val index = metadataRequests.getAndIncrement()
                        if (index == 0) {
                            metadataResponse("/download/active", activeBytes.size)
                        } else {
                            metadataResponse("/download/queued", queuedBytes.size)
                        }
                    }
                }
            }
        }

        val activeOutcome = CompletableDeferred<Result<File>>()
        val activeJob = launch(Dispatchers.IO) {
            activeOutcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }
        assertTrue("the active download must reach the server", activeStarted.await(5, TimeUnit.SECONDS))
        val queuedOutcome = CompletableDeferred<Result<File>>()
        val queuedJob = launch(start = CoroutineStart.UNDISPATCHED) {
            queuedOutcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }

        fileManager.cancelDownload(key)
        withTimeout(5_000L) { activeJob.join() }
        withTimeout(5_000L) { queuedJob.join() }

        assertTrue(activeOutcome.await().isFailure)
        assertTrue(queuedOutcome.await().isFailure)
        assertNull(
            "whole-key cancel resets the published state to Idle",
            fileManager.downloadStates.value[key]
        )
        assertTrue(fileManager.activeOperationKeys().isEmpty())
    }

    private fun newManagerWithCancelListener(onCanceled: () -> Unit): OneDriveFileManager {
        val listener = object : EventListener() {
            override fun canceled(call: Call) {
                onCanceled()
            }
        }
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .eventListener(listener)
            .build()
        fileManager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(
                tokenProvider = { Result.success("test-access-token") }
            ),
            okHttpClient = client,
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
        return fileManager
    }

    private fun configureSingleActiveDownloadDispatcher(started: CountDownLatch) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return if (path.startsWith("/download/a")) {
                    started.countDown()
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else {
                    metadataResponse("/download/a", activeBytes.size)
                }
            }
        }
    }

    @Test
    fun scopedCancelOperationKeepsStateOfNewerConcurrentOperation() = runBlocking {
        val aDownloadStarted = CountDownLatch(1)
        val cancelEntered = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        val bMetadataArrived = CountDownLatch(1)
        val releaseBMetadata = CountDownLatch(1)
        val metadataRequests = AtomicInteger(0)
        val newerBytes = "%PDF-1.7\nThe newer concurrent transfer".toByteArray()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/download/a") -> {
                        aDownloadStarted.countDown()
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    path.startsWith("/download/b") ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(newerBytes))
                    else -> {
                        if (metadataRequests.getAndIncrement() == 0) {
                            metadataResponse("/download/a", activeBytes.size)
                        } else {
                            bMetadataArrived.countDown()
                            releaseBMetadata.await(10, TimeUnit.SECONDS)
                            metadataResponse("/download/b", newerBytes.size)
                        }
                    }
                }
            }
        }
        val manager = newManagerWithCancelListener {
            cancelEntered.countDown()
            releaseCancel.await(10, TimeUnit.SECONDS)
        }
        val aOutcome = CompletableDeferred<Result<File>>()
        val aJob = launch(Dispatchers.IO) {
            aOutcome.complete(captureOutcome { manager.ensureCachedAttachment(attachment()) })
        }
        try {
            assertTrue(
                "the first download must reach the server",
                aDownloadStarted.await(5, TimeUnit.SECONDS)
            )
            val cancelResult = CompletableDeferred<Boolean>()
            val cancelJob = launch(Dispatchers.IO) {
                cancelResult.complete(manager.cancelOperation(key, aJob))
            }
            assertTrue(
                "the scoped cancel must reach the OkHttp cancel callback",
                cancelEntered.await(5, TimeUnit.SECONDS)
            )
            withTimeout(5_000L) { aJob.join() }
            assertTrue("the cancelled operation must fail", aOutcome.await().isFailure)

            val bOutcome = CompletableDeferred<Result<File>>()
            val bJob = launch(Dispatchers.IO) {
                bOutcome.complete(captureOutcome { manager.ensureCachedAttachment(attachment()) })
            }
            assertTrue(
                "the newer operation must reach the graph lookup",
                bMetadataArrived.await(5, TimeUnit.SECONDS)
            )
            assertTrue(
                "the newer operation publishes Downloading before the old cancel resumes: " +
                    "${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Downloading
            )

            releaseCancel.countDown()
            withTimeout(5_000L) { cancelJob.join() }
            assertTrue(
                "cancelOperation must report the cancelled operation",
                cancelResult.await()
            )
            assertTrue(
                "the old scoped cancel must not clear the newer operation's Downloading state: " +
                    "${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Downloading
            )

            releaseBMetadata.countDown()
            withTimeout(5_000L) { bJob.join() }
            val bResult = bOutcome.await()
            assertTrue(
                "the newer operation must still succeed: ${bResult.exceptionOrNull()}",
                bResult.isSuccess
            )
            val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
            assertTrue("the newer download must land on disk: $target", target.exists())
            assertArrayEquals(newerBytes, target.readBytes())
            assertTrue(
                "the newer download publishes Cached: ${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Cached
            )
        } finally {
            releaseBMetadata.countDown()
            releaseCancel.countDown()
        }
    }

    @Test
    fun scopedCancelOperationKeepsCompletedStateOfNewerOperation() = runBlocking {
        val aDownloadStarted = CountDownLatch(1)
        val cancelEntered = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        val metadataRequests = AtomicInteger(0)
        val newerBytes = "%PDF-1.7\nThe newer completed transfer".toByteArray()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/download/a") -> {
                        aDownloadStarted.countDown()
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    path.startsWith("/download/b") ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(newerBytes))
                    else -> {
                        if (metadataRequests.getAndIncrement() == 0) {
                            metadataResponse("/download/a", activeBytes.size)
                        } else {
                            metadataResponse("/download/b", newerBytes.size)
                        }
                    }
                }
            }
        }
        val manager = newManagerWithCancelListener {
            cancelEntered.countDown()
            releaseCancel.await(10, TimeUnit.SECONDS)
        }
        val aOutcome = CompletableDeferred<Result<File>>()
        val aJob = launch(Dispatchers.IO) {
            aOutcome.complete(captureOutcome { manager.ensureCachedAttachment(attachment()) })
        }
        try {
            assertTrue(
                "the first download must reach the server",
                aDownloadStarted.await(5, TimeUnit.SECONDS)
            )
            val cancelResult = CompletableDeferred<Boolean>()
            val cancelJob = launch(Dispatchers.IO) {
                cancelResult.complete(manager.cancelOperation(key, aJob))
            }
            assertTrue(
                "the scoped cancel must reach the OkHttp cancel callback",
                cancelEntered.await(5, TimeUnit.SECONDS)
            )
            withTimeout(5_000L) { aJob.join() }
            assertTrue("the cancelled operation must fail", aOutcome.await().isFailure)

            val bOutcome = CompletableDeferred<Result<File>>()
            val bJob = launch(Dispatchers.IO) {
                bOutcome.complete(captureOutcome { manager.ensureCachedAttachment(attachment()) })
            }
            withTimeout(5_000L) { bJob.join() }
            val bResult = bOutcome.await()
            assertTrue(
                "the newer operation must complete while the old cancel is blocked: " +
                    "${bResult.exceptionOrNull()}",
                bResult.isSuccess
            )
            assertTrue(
                "the newer operation publishes Cached before the old cancel resumes: " +
                    "${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Cached
            )
            assertTrue(
                "the newer operation must have unregistered: ${manager.activeOperationKeys()}",
                manager.activeOperationKeys().isEmpty()
            )

            releaseCancel.countDown()
            withTimeout(5_000L) { cancelJob.join() }
            assertTrue(
                "cancelOperation must report the cancelled operation",
                cancelResult.await()
            )
            assertTrue(
                "the old scoped cancel must not clear the newer operation's Cached state: " +
                    "${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Cached
            )
            val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
            assertTrue("the newer download must land on disk: $target", target.exists())
            assertArrayEquals(newerBytes, target.readBytes())
        } finally {
            releaseCancel.countDown()
        }
    }

    @Test
    fun scopedCancelActiveDownloadKeepsStateOfNewerOperation() = runBlocking {
        val aDownloadStarted = CountDownLatch(1)
        val cancelEntered = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        val bMetadataArrived = CountDownLatch(1)
        val releaseBMetadata = CountDownLatch(1)
        val metadataRequests = AtomicInteger(0)
        val newerBytes = "%PDF-1.7\nThe newer active-cancel transfer".toByteArray()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/download/a") -> {
                        aDownloadStarted.countDown()
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    path.startsWith("/download/b") ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(newerBytes))
                    else -> {
                        if (metadataRequests.getAndIncrement() == 0) {
                            metadataResponse("/download/a", activeBytes.size)
                        } else {
                            bMetadataArrived.countDown()
                            releaseBMetadata.await(10, TimeUnit.SECONDS)
                            metadataResponse("/download/b", newerBytes.size)
                        }
                    }
                }
            }
        }
        val manager = newManagerWithCancelListener {
            cancelEntered.countDown()
            releaseCancel.await(10, TimeUnit.SECONDS)
        }
        val aOutcome = CompletableDeferred<Result<File>>()
        val aJob = launch(Dispatchers.IO) {
            aOutcome.complete(captureOutcome { manager.ensureCachedAttachment(attachment()) })
        }
        try {
            assertTrue(
                "the active download must reach the server",
                aDownloadStarted.await(5, TimeUnit.SECONDS)
            )
            val cancelResult = CompletableDeferred<Boolean>()
            val cancelJob = launch(Dispatchers.IO) {
                cancelResult.complete(manager.cancelActiveDownload(key))
            }
            assertTrue(
                "the active-download cancel must reach the OkHttp cancel callback",
                cancelEntered.await(5, TimeUnit.SECONDS)
            )
            withTimeout(5_000L) { aJob.join() }
            assertTrue("the cancelled operation must fail", aOutcome.await().isFailure)

            val bOutcome = CompletableDeferred<Result<File>>()
            val bJob = launch(Dispatchers.IO) {
                bOutcome.complete(captureOutcome { manager.ensureCachedAttachment(attachment()) })
            }
            assertTrue(
                "the newer operation must reach the graph lookup",
                bMetadataArrived.await(5, TimeUnit.SECONDS)
            )
            assertTrue(
                "the newer operation publishes Downloading before the old cancel resumes: " +
                    "${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Downloading
            )

            releaseCancel.countDown()
            withTimeout(5_000L) { cancelJob.join() }
            assertTrue(
                "cancelActiveDownload must report the cancelled transfer",
                cancelResult.await()
            )
            assertTrue(
                "the old active-download cancel must not clear the newer operation's state: " +
                    "${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Downloading
            )

            releaseBMetadata.countDown()
            withTimeout(5_000L) { bJob.join() }
            val bResult = bOutcome.await()
            assertTrue(
                "the newer operation must still succeed: ${bResult.exceptionOrNull()}",
                bResult.isSuccess
            )
            val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
            assertTrue("the newer download must land on disk: $target", target.exists())
            assertArrayEquals(newerBytes, target.readBytes())
            assertTrue(
                "the newer download publishes Cached: ${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Cached
            )
        } finally {
            releaseBMetadata.countDown()
            releaseCancel.countDown()
        }
    }

    @Test
    fun scopedCancelOperationsOwnedByKeepsStateOfNewerOperation() = runBlocking {
        val aDownloadStarted = CountDownLatch(1)
        val cancelEntered = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        val bMetadataArrived = CountDownLatch(1)
        val releaseBMetadata = CountDownLatch(1)
        val metadataRequests = AtomicInteger(0)
        val newerBytes = "%PDF-1.7\nThe newer owned-job transfer".toByteArray()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/download/a") -> {
                        aDownloadStarted.countDown()
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    path.startsWith("/download/b") ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(newerBytes))
                    else -> {
                        if (metadataRequests.getAndIncrement() == 0) {
                            metadataResponse("/download/a", activeBytes.size)
                        } else {
                            bMetadataArrived.countDown()
                            releaseBMetadata.await(10, TimeUnit.SECONDS)
                            metadataResponse("/download/b", newerBytes.size)
                        }
                    }
                }
            }
        }
        val manager = newManagerWithCancelListener {
            cancelEntered.countDown()
            releaseCancel.await(10, TimeUnit.SECONDS)
        }
        val aOutcome = CompletableDeferred<Result<File>>()
        val aJob = launch(Dispatchers.IO) {
            aOutcome.complete(captureOutcome { manager.ensureCachedAttachment(attachment()) })
        }
        try {
            assertTrue(
                "the owned download must reach the server",
                aDownloadStarted.await(5, TimeUnit.SECONDS)
            )
            val cancelResult = CompletableDeferred<Int>()
            val cancelJob = launch(Dispatchers.IO) {
                cancelResult.complete(manager.cancelOperationsOwnedBy(aJob))
            }
            assertTrue(
                "the owned-job cancel must reach the OkHttp cancel callback",
                cancelEntered.await(5, TimeUnit.SECONDS)
            )
            withTimeout(5_000L) { aJob.join() }
            assertTrue("the cancelled operation must fail", aOutcome.await().isFailure)

            val bOutcome = CompletableDeferred<Result<File>>()
            val bJob = launch(Dispatchers.IO) {
                bOutcome.complete(captureOutcome { manager.ensureCachedAttachment(attachment()) })
            }
            assertTrue(
                "the newer operation must reach the graph lookup",
                bMetadataArrived.await(5, TimeUnit.SECONDS)
            )
            assertTrue(
                "the newer operation publishes Downloading before the old cancel resumes: " +
                    "${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Downloading
            )

            releaseCancel.countDown()
            withTimeout(5_000L) { cancelJob.join() }
            assertEquals(
                "cancelOperationsOwnedBy must report the one cancelled operation",
                1,
                cancelResult.await()
            )
            assertTrue(
                "the old owned-job cancel must not clear the newer operation's state: " +
                    "${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Downloading
            )

            releaseBMetadata.countDown()
            withTimeout(5_000L) { bJob.join() }
            val bResult = bOutcome.await()
            assertTrue(
                "the newer operation must still succeed: ${bResult.exceptionOrNull()}",
                bResult.isSuccess
            )
            val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
            assertTrue("the newer download must land on disk: $target", target.exists())
            assertArrayEquals(newerBytes, target.readBytes())
            assertTrue(
                "the newer download publishes Cached: ${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Cached
            )
        } finally {
            releaseBMetadata.countDown()
            releaseCancel.countDown()
        }
    }

    @Test
    fun cancellingOnlyActiveOperationPublishesIdle() = runBlocking {
        val started = CountDownLatch(1)
        configureSingleActiveDownloadDispatcher(started)
        val outcome = CompletableDeferred<Result<File>>()
        val job = launch(Dispatchers.IO) {
            outcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }
        try {
            assertTrue(
                "the active download must reach the server",
                started.await(5, TimeUnit.SECONDS)
            )
            assertTrue(
                "cancelOperation must hit the only active operation",
                fileManager.cancelOperation(key, job)
            )
            assertNull(
                "cancelling the only active operation clears its state",
                fileManager.downloadStates.value[key]
            )
            withTimeout(5_000L) { job.join() }
            assertTrue("the cancelled operation must fail", outcome.await().isFailure)
            assertNull(
                "the cancelled operation must leave the state idle",
                fileManager.downloadStates.value[key]
            )
        } finally {
            fileManager.cancelDownload(key)
        }
    }

    @Test
    fun cancellingOnlyActiveDownloadPublishesIdle() = runBlocking {
        val started = CountDownLatch(1)
        configureSingleActiveDownloadDispatcher(started)
        val outcome = CompletableDeferred<Result<File>>()
        val job = launch(Dispatchers.IO) {
            outcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }
        try {
            assertTrue(
                "the active download must reach the server",
                started.await(5, TimeUnit.SECONDS)
            )
            assertTrue(
                "cancelActiveDownload must hit the only active transfer",
                fileManager.cancelActiveDownload(key)
            )
            assertNull(
                "cancelling the only active download clears its state",
                fileManager.downloadStates.value[key]
            )
            withTimeout(5_000L) { job.join() }
            assertTrue("the cancelled operation must fail", outcome.await().isFailure)
            assertNull(
                "the cancelled operation must leave the state idle",
                fileManager.downloadStates.value[key]
            )
        } finally {
            fileManager.cancelDownload(key)
        }
    }

    @Test
    fun cancellingOperationsOwnedByPublishesIdleForSingleOperation() = runBlocking {
        val started = CountDownLatch(1)
        configureSingleActiveDownloadDispatcher(started)
        val outcome = CompletableDeferred<Result<File>>()
        val job = launch(Dispatchers.IO) {
            outcome.complete(captureOutcome { fileManager.ensureCachedAttachment(attachment()) })
        }
        try {
            assertTrue(
                "the active download must reach the server",
                started.await(5, TimeUnit.SECONDS)
            )
            assertEquals(
                "the active job owns exactly one operation",
                1,
                fileManager.cancelOperationsOwnedBy(job)
            )
            assertNull(
                "cancelling the only owned operation clears its state",
                fileManager.downloadStates.value[key]
            )
            withTimeout(5_000L) { job.join() }
            assertTrue("the cancelled operation must fail", outcome.await().isFailure)
            assertNull(
                "the cancelled operation must leave the state idle",
                fileManager.downloadStates.value[key]
            )
        } finally {
            fileManager.cancelDownload(key)
        }
    }
}
