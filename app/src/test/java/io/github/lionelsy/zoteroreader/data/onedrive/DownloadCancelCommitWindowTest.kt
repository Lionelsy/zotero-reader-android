package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A cancel that lands after the downloaded file has been committed must keep the downloaded copy
 * and only skip opening it; a cache wipe in the same window must still discard the copy and its
 * metadata row.
 */
class DownloadCancelCommitWindowTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var fileManager: OneDriveFileManager

    private val key = "CANCEL01"
    private val zoteroBytes = "%PDF-1.7\nThe copy Zotero recorded".toByteArray()
    private val remoteBytes = "%PDF-1.7\nThe copy OneDrive holds, rewritten by another tool".toByteArray()

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.newFolder("pdf_cache")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        val auth = FakeOneDriveAuthService(tokenProvider = { Result.success("test-access-token") })
        fileManager = newGraphFileManager(cacheDir, metadata, prefs, auth, server, strings)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun md5Of(bytes: ByteArray): String =
        OneDriveFileManager.computeFileMd5Hex(tempFolder.newFile().apply { writeBytes(bytes) })

    private fun registerAttachment(zoteroMd5: String) {
        metadata.putAttachment(
            AttachmentEntity(
                key = key,
                parentItemKey = "ITEM_$key",
                filename = "Paper.pdf",
                contentType = "application/pdf",
                md5 = zoteroMd5
            )
        )
    }

    private fun currentRow(): AttachmentEntity = metadata.attachments.getValue(key)

    private fun enqueueDownload(bytes: ByteArray, name: String = "Paper.pdf") {
        val path = "/download/cancel-${server.requestCount}-${bytes.size}"
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "drive-item-cancel",
                  "name": "$name",
                  "size": ${bytes.size},
                  "eTag": "\"etag-graph\"",
                  "@microsoft.graph.downloadUrl": "${server.url(path)}"
                }
                """.trimIndent()
            )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(bytes)))
    }

    /**
     * Runs [call] on the IO dispatcher, blocks it at [checkpoint], invokes [whileStalled] from the
     * test thread (cancel or cache wipe), then releases the hook and awaits the result.
     */
    private suspend fun runStalledAtCheckpoint(
        checkpoint: DownloadCommitCheckpoint,
        whileStalled: () -> Unit,
        call: suspend () -> Result<File>
    ): Result<File> = coroutineScope {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        fileManager.onDownloadCommitCheckpoint = { at ->
            if (at == checkpoint) {
                reached.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        var result: Result<File>? = null
        val job = launch(Dispatchers.IO) { result = call() }
        try {
            assertTrue("download did not reach $checkpoint", reached.await(5, TimeUnit.SECONDS))
            whileStalled()
        } finally {
            release.countDown()
        }
        withTimeout(5_000L) { job.join() }
        fileManager.onDownloadCommitCheckpoint = null
        requireNotNull(result) { "the download did not return a result" }
    }

    @Test
    fun cancellingRightAfterTheFileIsReplacedKeepsTheDownloadedCopyAndOpensNothing() = runBlocking {
        registerAttachment(md5Of(zoteroBytes))
        enqueueDownload(zoteroBytes)

        val result = runStalledAtCheckpoint(
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = { fileManager.cancelDownload(key) }
        ) {
            fileManager.ensureCachedAttachment(currentRow())
        }

        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertTrue("a cancelled download fails instead of opening", result.isFailure)
        assertTrue("the committed copy must survive the cancel: $target", target.exists())
        assertArrayEquals("the committed copy is the downloaded bytes", zoteroBytes, target.readBytes())
        assertNull("a cancelled open publishes no download state", fileManager.downloadStates.value[key])
        assertTrue(
            "the kept copy and its committed row are offline truth after the cancel",
            isOfflineTruth(currentRow(), cacheDir)
        )

        val requestsBeforeNextOpen = server.requestCount
        val reopened = fileManager.ensureCachedAttachment(currentRow())
        assertTrue("the next open is served from the kept copy: ${reopened.exceptionOrNull()}", reopened.isSuccess)
        assertArrayEquals(zoteroBytes, reopened.getOrThrow().readBytes())
        assertEquals("the next open must not download again", requestsBeforeNextOpen, server.requestCount)
        assertTrue(
            "the kept copy is reported as cached once opened",
            fileManager.downloadStates.value[key] is DownloadState.Cached
        )
    }

    @Test
    fun cancellingAfterTheCacheRowIsCommittedKeepsFileAndRow() = runBlocking {
        val zoteroMd5 = md5Of(zoteroBytes)
        registerAttachment(zoteroMd5)
        enqueueDownload(remoteBytes)

        val result = runStalledAtCheckpoint(
            checkpoint = DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN,
            whileStalled = { fileManager.cancelDownload(key) }
        ) {
            fileManager.ensureCachedAttachment(currentRow())
        }

        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertTrue("a cancelled download fails instead of opening", result.isFailure)
        assertTrue("the committed copy must survive the cancel: $target", target.exists())
        assertArrayEquals(remoteBytes, target.readBytes())
        assertEquals(
            "the cache row keeps pointing at the committed file",
            target.path,
            currentRow().localCachePath
        )
        assertEquals(
            "the accepted mismatch stays recorded on the row",
            AcceptedMd5Mismatch(zoteroMd5, md5Of(remoteBytes)),
            parseAcceptedMd5Mismatch(currentRow().remoteETag)
        )
        assertEquals(
            "the accepted mismatch is announced once",
            listOf(CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
            fileManager.cacheNotices.value.map { it.kind }
        )
        assertEquals(key, fileManager.cacheNotices.value.single().attachmentKey)
        assertNull("a cancelled open publishes no download state", fileManager.downloadStates.value[key])

        val requestsBeforeNextOpen = server.requestCount
        val reopened = fileManager.ensureCachedAttachment(currentRow())
        assertTrue("the next open uses the committed row: ${reopened.exceptionOrNull()}", reopened.isSuccess)
        assertArrayEquals(remoteBytes, reopened.getOrThrow().readBytes())
        assertEquals("the next open must not download again", requestsBeforeNextOpen, server.requestCount)
        assertEquals("the acceptance is not announced again", 1, fileManager.cacheNotices.value.size)
        assertTrue(
            "the kept copy is reported as cached once opened",
            fileManager.downloadStates.value[key] is DownloadState.Cached
        )
    }

    @Test
    fun cancellingAfterReplacingARenamedCopyKeepsItReusableByTheNextOpen() = runBlocking {
        val zoteroMd5 = md5Of(zoteroBytes)
        registerAttachment(zoteroMd5)
        val oldBytes = "%PDF-1.7\nAn older cached copy".toByteArray()
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val oldFile = File(keyDir, "Paper_old.pdf").apply { writeBytes(oldBytes) }
        metadata.putAttachment(
            currentRow().copy(
                localCachePath = oldFile.absolutePath,
                remoteETag = "\"etag-old\"",
                cachedSizeBytes = oldBytes.size.toLong()
            )
        )
        val remoteName = "Paper_new.pdf"
        enqueueDownload(zoteroBytes, name = remoteName)

        val result = runStalledAtCheckpoint(
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = { fileManager.cancelDownload(key) }
        ) {
            fileManager.ensureCachedAttachment(currentRow())
        }

        val target = File(keyDir, remoteName).canonicalFile
        assertTrue("a cancelled download fails instead of opening", result.isFailure)
        assertFalse("the old cached copy is swept", oldFile.exists())
        assertTrue("the committed copy must survive the cancel: $target", target.exists())
        assertArrayEquals(zoteroBytes, target.readBytes())
        assertEquals(
            "the cache row must point at the kept file so the next open can find it",
            target.path,
            currentRow().localCachePath
        )
        assertNull("a cancelled open publishes no download state", fileManager.downloadStates.value[key])

        val requestsBeforeNextOpen = server.requestCount
        val reopened = fileManager.ensureCachedAttachment(currentRow())
        assertTrue("the next open is served from the kept copy: ${reopened.exceptionOrNull()}", reopened.isSuccess)
        assertEquals(target.path, reopened.getOrThrow().canonicalPath)
        assertArrayEquals(zoteroBytes, reopened.getOrThrow().readBytes())
        assertEquals("the next open must not download again", requestsBeforeNextOpen, server.requestCount)
    }

    @Test
    fun aCacheWipeInTheSameWindowStillDiscardsTheCommittedCopy() = runBlocking {
        registerAttachment(md5Of(zoteroBytes))
        enqueueDownload(zoteroBytes)

        val result = try {
            runStalledAtCheckpoint(
                checkpoint = DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN,
                whileStalled = { fileManager.beginClear() }
            ) {
                fileManager.ensureCachedAttachment(currentRow())
            }
        } finally {
            fileManager.endClear()
        }

        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertTrue("the cleared download fails", result.isFailure)
        assertFalse("a cache wipe must discard the committed copy", target.exists())
        assertNull("a cache wipe clears the cache pointer", currentRow().localCachePath)
        assertNull("a cancelled open publishes no download state", fileManager.downloadStates.value[key])
        val leftovers = File(cacheDir, key).listFiles().orEmpty()
        assertTrue("the wiped key directory is left empty: ${leftovers.toList()}", leftovers.isEmpty())
    }

    @Test
    fun cancellingAMismatchRedownloadAfterCommitKeepsCopyAndReturnsCancelled() = runBlocking {
        registerAttachment(md5Of(zoteroBytes))
        enqueueDownload(zoteroBytes)

        val result = runStalledAtCheckpoint(
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = { fileManager.cancelDownload(key) }
        ) {
            fileManager.redownloadAttachment(currentRow())
        }

        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertTrue("a cancelled redownload fails instead of opening", result.isFailure)
        assertTrue(
            "a cancelled redownload reports DownloadCancelledException: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is DownloadCancelledException
        )
        assertTrue("the committed copy must survive the cancel: $target", target.exists())
        assertArrayEquals("the committed copy is the downloaded bytes", zoteroBytes, target.readBytes())
        assertEquals(
            "the cache row keeps pointing at the committed file",
            target.path,
            currentRow().localCachePath
        )
        assertNull("a cancelled redownload publishes no Cached state", fileManager.downloadStates.value[key])
        assertTrue(
            "the kept copy and its committed row are offline truth after the cancel",
            isOfflineTruth(currentRow(), cacheDir)
        )

        val requestsBeforeNextOpen = server.requestCount
        val reopened = fileManager.ensureCachedAttachmentForReader(currentRow())
        assertTrue("the next reader open is served from the kept copy: ${reopened.exceptionOrNull()}", reopened.isSuccess)
        assertArrayEquals(zoteroBytes, reopened.getOrThrow().readBytes())
        assertEquals("the next reader open must not download again", requestsBeforeNextOpen, server.requestCount)
    }
}
