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
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
}
