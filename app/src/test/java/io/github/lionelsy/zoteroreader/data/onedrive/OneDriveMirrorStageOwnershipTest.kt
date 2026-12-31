package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A staging copy from the local folder that settles late must never overwrite the state of a
 * newer Graph download that took over the same attachment key while the staging copy was blocked.
 */
class OneDriveMirrorStageOwnershipTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun blockingStream(
        bytes: ByteArray,
        blocked: CountDownLatch,
        release: CountDownLatch
    ): InputStream = object : InputStream() {
        private var reads = 0

        override fun read(): Int = throw UnsupportedOperationException("bulk reads expected")

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            reads++
            if (reads == 1) {
                val count = minOf(len, bytes.size)
                bytes.copyInto(b, off, 0, count)
                return count
            }
            blocked.countDown()
            release.await(10, TimeUnit.SECONDS)
            return -1
        }
    }

    private suspend fun captureDownload(block: suspend () -> Result<File>): Result<File> =
        try {
            block()
        } catch (ce: CancellationException) {
            Result.failure(ce)
        } catch (t: Throwable) {
            Result.failure(t)
        }

    @Test
    fun olderFailingStageDoesNotOverwriteNewerGraphDownloadState() = runBlocking {
        val key = "KEY00001"
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val partFile = File(keyDir, "Paper.pdf.a1b2c3d4.part")
        val targetFile = File(keyDir, "Paper.pdf")
        val bytesA = "%PDF-1.7 stale local folder copy".toByteArray()
        val bytesB = "%PDF-1.7 graph owner".toByteArray()

        val aBlocked = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val bAtCommit = CountDownLatch(1)
        val releaseB = CountDownLatch(1)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return if (path.startsWith("/download/")) {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(bytesB))
                } else {
                    MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "id": "graph-owner-item",
                          "name": "Paper.pdf",
                          "size": ${bytesB.size},
                          "eTag": "\"etag-graph-owner\"",
                          "@microsoft.graph.downloadUrl": "${server.url("/download/owner")}"
                        }
                        """.trimIndent()
                    )
                }
            }
        }
        server.start()
        val metadata = FakeAttachmentCacheMetadataStore().apply { putAttachment(pdfAttachment(key)) }
        val manager = newGraphFileManager(
            cacheDir = cacheDir,
            metadata = metadata,
            prefs = AppPreferences.createForTesting(strings = strings),
            authService = FakeOneDriveAuthService(),
            server = server,
            strings = strings
        )

        val aResult = CompletableDeferred<Result<MirrorStageOutcome>>()
        val bResult = CompletableDeferred<Result<File>>()
        val aJob = launch(Dispatchers.IO) {
            aResult.complete(
                runCatching {
                    manager.stageMirrorCopy(
                        openStream = { blockingStream(bytesA, aBlocked, releaseA) },
                        partFile = partFile,
                        targetFile = targetFile,
                        announcedBytes = bytesA.size.toLong(),
                        documentLastModified = 1_700_000_000_000L,
                        expectedMd5 = "0".repeat(32),
                        hasExistingCopy = false,
                        operation = ActiveOperation(key),
                        safeKey = key
                    )
                }
            )
        }
        var bJob: Job? = null
        try {
            assertTrue(
                "the stale staging copy must block in its second read",
                aBlocked.await(5, TimeUnit.SECONDS)
            )

            manager.onDownloadCommitCheckpoint = { checkpoint ->
                if (checkpoint == DownloadCommitCheckpoint.FILE_REPLACED) {
                    bAtCommit.countDown()
                    releaseB.await(10, TimeUnit.SECONDS)
                }
            }
            val jobB = launch(Dispatchers.IO) {
                bResult.complete(captureDownload { manager.ensureCachedAttachment(pdfAttachment(key)) })
            }
            bJob = jobB
            assertTrue(
                "the Graph download must reach its commit window",
                bAtCommit.await(10, TimeUnit.SECONDS)
            )

            val before = manager.downloadStates.value[key]
            assertTrue(
                "the Graph download owns the key's Downloading state: $before",
                before is DownloadState.Downloading
            )
            assertFalse(
                "the newer state belongs to the Graph download, not the local copy",
                (before as DownloadState.Downloading).isLocalCopy
            )

            releaseA.countDown()
            withTimeout(5_000L) { aJob.join() }
            val aOutcome = aResult.await().getOrThrow()
            assertNotEquals("the stale staging copy must be refused", MirrorStageOutcome.REPLACED, aOutcome)
            assertEquals(
                "a refused staging copy must not overwrite the newer Downloading state",
                before,
                manager.downloadStates.value[key]
            )

            releaseB.countDown()
            withTimeout(5_000L) { jobB.join() }
            val bDownload = bResult.await()
            assertTrue("the Graph download must succeed: ${bDownload.exceptionOrNull()}", bDownload.isSuccess)
            val cached = manager.downloadStates.value[key]
            assertTrue("the Graph download must publish Cached: $cached", cached is DownloadState.Cached)
            assertEquals(
                "the cached file must be the Graph download's target",
                targetFile.canonicalFile,
                (cached as DownloadState.Cached).localFile.canonicalFile
            )
            assertArrayEquals("the target must hold the Graph bytes", bytesB, targetFile.readBytes())
            val storedPath = metadata.attachments.getValue(key).localCachePath
            assertNotNull("the row must point at the committed copy", storedPath)
            assertEquals(
                "the metadata pointer must name the committed target",
                targetFile.canonicalFile,
                File(storedPath!!).canonicalFile
            )
        } finally {
            releaseA.countDown()
            releaseB.countDown()
            aJob.cancel()
            bJob?.cancel()
            server.shutdown()
        }
    }
}
