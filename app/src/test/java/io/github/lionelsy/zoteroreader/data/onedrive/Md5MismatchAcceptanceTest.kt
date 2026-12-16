package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.io.IOException

/**
 * A OneDrive copy whose MD5 contradicts Zotero's record is opened, remembered and not downloaded
 * again; a copy that contradicts Zotero is replaced before it is deleted, so a failed refresh
 * still opens the old file; a truncated download is never committed.
 */
class Md5MismatchAcceptanceTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var fileManager: OneDriveFileManager
    private var online = true

    private val key = "MD5ACC01"
    private val zoteroBytes = "%PDF-1.7\nThe copy Zotero recorded".toByteArray()
    private val remoteBytes = "%PDF-1.7\nThe copy OneDrive holds, rewritten by another tool".toByteArray()
    private val oldBytes = "%PDF-1.7\nAn older copy saved on this device".toByteArray()

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.newFolder("pdf_cache")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        val auth = FakeOneDriveAuthService(
            tokenProvider = {
                if (online) Result.success("test-access-token") else Result.failure(IOException("offline"))
            }
        )
        fileManager = newGraphFileManager(cacheDir, metadata, prefs, auth, server, strings)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun md5Of(bytes: ByteArray): String =
        OneDriveFileManager.computeFileMd5Hex(tempFolder.newFile().apply { writeBytes(bytes) })

    private fun registerAttachment(zoteroMd5: String?): AttachmentEntity {
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_$key",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = zoteroMd5
        )
        metadata.putAttachment(attachment)
        return attachment
    }

    private fun currentRow(): AttachmentEntity = metadata.attachments.getValue(key)

    /** Graph lookup plus pre-signed download; [announcedSize] defaults to the real length. */
    private fun enqueueDownload(bytes: ByteArray, announcedSize: Long = bytes.size.toLong(), withLookup: Boolean = true) {
        val path = "/download/md5-acc-${server.requestCount}-${bytes.size}"
        if (withLookup) {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "id": "drive-item-md5",
                      "name": "Paper.pdf",
                      "size": $announcedSize,
                      "eTag": "\"etag-graph\"",
                      "@microsoft.graph.downloadUrl": "${server.url(path)}"
                    }
                    """.trimIndent()
                )
            )
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(bytes)))
    }

    /** A copy saved earlier whose bytes are not what Zotero recorded. */
    private fun seedStaleCopy(zoteroMd5: String): File {
        val file = File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf").apply { writeBytes(oldBytes) }
        metadata.putAttachment(
            AttachmentEntity(
                key = key,
                parentItemKey = "ITEM_$key",
                filename = "Paper.pdf",
                contentType = "application/pdf",
                md5 = zoteroMd5,
                localCachePath = file.absolutePath,
                remoteETag = "\"etag-old\"",
                cachedSizeBytes = oldBytes.size.toLong(),
                lastOpenedAt = 5L
            )
        )
        return file
    }

    @Test
    fun mismatchingDownloadIsOpenedRememberedAndNotDownloadedAgain() = runBlocking {
        val zoteroMd5 = md5Of(zoteroBytes)
        registerAttachment(zoteroMd5)
        enqueueDownload(remoteBytes)

        val first = fileManager.ensureCachedAttachment(currentRow())
        assertTrue("first open: ${first.exceptionOrNull()}", first.isSuccess)
        assertArrayEquals(remoteBytes, first.getOrThrow().readBytes())
        assertEquals(2, server.requestCount)
        assertEquals(listOf(CacheNoticeKind.MD5_MISMATCH_ACCEPTED), fileManager.cacheNotices.value.map { it.kind })
        assertEquals(key, fileManager.cacheNotices.value.single().attachmentKey)
        assertEquals(
            AcceptedMd5Mismatch(zoteroMd5, md5Of(remoteBytes)),
            parseAcceptedMd5Mismatch(currentRow().remoteETag)
        )

        val second = fileManager.ensureCachedAttachment(currentRow())
        assertTrue(second.isSuccess)
        assertArrayEquals(remoteBytes, second.getOrThrow().readBytes())
        assertEquals("no second download", 2, server.requestCount)
        assertEquals("the mismatch is announced once", 1, fileManager.cacheNotices.value.size)

        // A prefetch honours the acceptance as well.
        val prefetched = fileManager.ensureCachedForPrefetch(currentRow(), emptySet())
        assertTrue(prefetched.isSuccess)
        assertEquals(2, server.requestCount)
        assertEquals(1, fileManager.cacheNotices.value.size)
    }

    @Test
    fun aChangedZoteroMd5EndsTheAcceptanceAndTheNextOpenDownloadsAgain() = runBlocking {
        registerAttachment(md5Of(zoteroBytes))
        enqueueDownload(remoteBytes)
        assertTrue(fileManager.ensureCachedAttachment(currentRow()).isSuccess)
        assertEquals(2, server.requestCount)

        // Zotero synced a new version: its MD5 now equals what OneDrive serves next.
        val newerBytes = "%PDF-1.7\nThe newer version".toByteArray()
        metadata.putAttachment(currentRow().copy(md5 = md5Of(newerBytes)))
        enqueueDownload(newerBytes)

        val reopened = fileManager.ensureCachedAttachment(currentRow())
        assertTrue(reopened.isSuccess)
        assertArrayEquals(newerBytes, reopened.getOrThrow().readBytes())
        assertEquals("the new Zotero MD5 triggers one fresh download", 4, server.requestCount)
        assertNull("a matching copy carries no acceptance", parseAcceptedMd5Mismatch(currentRow().remoteETag))
        assertEquals("no new notice for a matching copy", 1, fileManager.cacheNotices.value.size)
    }

    @Test
    fun anAcceptedCopyThatChangedOnDiskIsNotTrustedAnyMore() = runBlocking {
        registerAttachment(md5Of(zoteroBytes))
        enqueueDownload(remoteBytes)
        val file = fileManager.ensureCachedAttachment(currentRow()).getOrThrow()

        file.writeBytes("%PDF-1.7\nSomething else wrote here".toByteArray())
        assertTrue(file.setLastModified(file.lastModified() + 5_000L))
        enqueueDownload(remoteBytes)

        assertTrue(fileManager.ensureCachedAttachment(currentRow()).isSuccess)
        assertEquals("the changed file is refreshed", 4, server.requestCount)
    }

    @Test
    fun failedRefreshOpensTheOldCopyAndLeavesItAndItsMetadataAlone() = runBlocking {
        val file = seedStaleCopy(md5Of(zoteroBytes))
        online = false

        val result = fileManager.ensureCachedAttachment(currentRow())
        assertTrue("old copy opens: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(file.absolutePath, result.getOrThrow().absolutePath)
        assertArrayEquals(oldBytes, file.readBytes())
        assertEquals(file.absolutePath, currentRow().localCachePath)
        assertEquals("\"etag-old\"", currentRow().remoteETag)
        assertEquals(oldBytes.size.toLong(), currentRow().cachedSizeBytes)
        assertEquals(0, server.requestCount)
        assertEquals(listOf(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY), fileManager.cacheNotices.value.map { it.kind })

        // A second stale open while the notice is still pending is deduplicated by attachment
        // and kind: it does not stack another entry.
        val pending = fileManager.cacheNotices.value.single()
        assertTrue(fileManager.ensureCachedAttachment(currentRow()).isSuccess)
        assertEquals(1, fileManager.cacheNotices.value.size)
        assertEquals(pending, fileManager.cacheNotices.value.single())

        // Once consumed, a later stale open announces it again.
        fileManager.consumeNotice(pending.id)
        assertTrue(fileManager.ensureCachedAttachment(currentRow()).isSuccess)
        val reposted = fileManager.cacheNotices.value.single()
        assertEquals(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY, reposted.kind)
        assertTrue(reposted.id > pending.id)
    }

    @Test
    fun differentKindsForTheSameAttachmentAreNotDeduplicatedTogether() = runBlocking {
        val file = seedStaleCopy(md5Of(zoteroBytes))
        online = false
        assertTrue(fileManager.ensureCachedAttachment(currentRow()).isSuccess)
        assertEquals(
            listOf(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY),
            fileManager.cacheNotices.value.map { it.kind }
        )

        online = true
        enqueueDownload(remoteBytes)
        val refreshed = fileManager.ensureCachedAttachment(currentRow())
        assertTrue("refresh: ${refreshed.exceptionOrNull()}", refreshed.isSuccess)
        assertArrayEquals(remoteBytes, file.readBytes())
        assertEquals(
            listOf(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY, CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
            fileManager.cacheNotices.value.map { it.kind }
        )
        assertTrue(fileManager.cacheNotices.value.all { it.attachmentKey == key })
        assertEquals(2, fileManager.cacheNotices.value.map { it.id }.distinct().size)
    }

    @Test
    fun aCancelledRefreshNeitherOpensNorDeletesTheOldCopy() = runBlocking {
        val file = seedStaleCopy(md5Of(zoteroBytes))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "drive-item-md5",
                  "name": "Paper.pdf",
                  "size": ${remoteBytes.size},
                  "eTag": "\"etag-graph\"",
                  "@microsoft.graph.downloadUrl": "${server.url("/download/stalled")}"
                }
                """.trimIndent()
            )
        )
        // The download request connects but the server never answers: only cancelling the call
        // releases the client.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        var result: Result<File>? = null
        val job = launch(Dispatchers.IO) { result = fileManager.ensureCachedAttachment(currentRow()) }
        withTimeout(3_000L) {
            while (server.requestCount < 2) delay(20)
        }
        delay(200L)
        fileManager.cancelDownload(key)
        withTimeout(2_500L) { job.join() }

        assertTrue("the cancelled refresh opens nothing", result?.isFailure == true)
        assertArrayEquals(oldBytes, file.readBytes())
        assertEquals(file.absolutePath, currentRow().localCachePath)
        assertEquals("\"etag-old\"", currentRow().remoteETag)
        assertEquals("nothing is said about a copy that was not opened", 0, fileManager.cacheNotices.value.size)
        val partial = File(cacheDir, key).walkTopDown().filter { it.name.endsWith(".part") }.toList()
        assertTrue("no partial download is left behind: $partial", partial.isEmpty())
    }

    @Test
    fun serverErrorAlsoFallsBackToTheOldCopy() = runBlocking {
        val file = seedStaleCopy(md5Of(zoteroBytes))
        server.enqueue(MockResponse().setResponseCode(500))

        val result = fileManager.ensureCachedAttachment(currentRow())
        assertTrue(result.isSuccess)
        assertArrayEquals(oldBytes, result.getOrThrow().readBytes())
        assertTrue(file.exists())
        assertEquals(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY, fileManager.cacheNotices.value.single().kind)
    }

    @Test
    fun aPrefetchKeepsTheOldCopyWithoutAnOpenNotice() = runBlocking {
        val file = seedStaleCopy(md5Of(zoteroBytes))
        online = false

        val result = fileManager.ensureCachedForPrefetch(currentRow(), emptySet())
        assertTrue(result.isSuccess)
        assertTrue(file.exists())
        assertEquals(5L, currentRow().lastOpenedAt)
        assertTrue("nothing was opened, so there is nothing to announce", fileManager.cacheNotices.value.isEmpty())
    }

    @Test
    fun aPrefetchsFirstDownloadOfAMismatchingFileIsAnnouncedToo() = runBlocking {
        val zoteroMd5 = md5Of(zoteroBytes)
        registerAttachment(zoteroMd5)
        enqueueDownload(remoteBytes)

        val result = fileManager.ensureCachedForPrefetch(currentRow(), emptySet())
        assertTrue("prefetch download: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(remoteBytes, result.getOrThrow().readBytes())
        assertEquals(2, server.requestCount)
        assertEquals("a prefetch must not look like a read", 0L, currentRow().lastOpenedAt)
        assertEquals(
            listOf(CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
            fileManager.cacheNotices.value.map { it.kind }
        )
        assertEquals(key, fileManager.cacheNotices.value.single().attachmentKey)
        assertEquals(
            AcceptedMd5Mismatch(zoteroMd5, md5Of(remoteBytes)),
            parseAcceptedMd5Mismatch(currentRow().remoteETag)
        )
    }

    @Test
    fun successfulRefreshReplacesTheOldCopy() = runBlocking {
        val file = seedStaleCopy(md5Of(zoteroBytes))
        enqueueDownload(zoteroBytes)

        val result = fileManager.ensureCachedAttachment(currentRow())
        assertTrue(result.isSuccess)
        assertEquals(file.absolutePath, result.getOrThrow().absolutePath)
        assertArrayEquals("the new bytes replaced the old file", zoteroBytes, file.readBytes())
        assertEquals(2, server.requestCount)
        assertEquals("\"etag-graph\"", currentRow().remoteETag)
        assertTrue(fileManager.cacheNotices.value.isEmpty())
        assertEquals(1, File(cacheDir, key).listFiles()!!.size)
    }

    @Test
    fun truncatedDownloadIsNotCommittedAndTreatedAsATransientFailure() = runBlocking {
        registerAttachment(md5Of(zoteroBytes))
        // Graph announces more bytes than arrive, on both attempts.
        enqueueDownload(remoteBytes, announcedSize = remoteBytes.size + 500L)
        enqueueDownload(remoteBytes, announcedSize = remoteBytes.size + 500L, withLookup = false)

        val result = fileManager.ensureCachedAttachment(currentRow())
        assertTrue(result.isFailure)
        assertEquals("one lookup, then the bounded replay of the whole download", 3, server.requestCount)
        assertNull(currentRow().localCachePath)
        val leftovers = File(cacheDir, key).listFiles().orEmpty()
        assertTrue("no committed file and no .part leftover: ${leftovers.toList()}", leftovers.isEmpty())
        assertTrue(fileManager.cacheNotices.value.isEmpty())
    }

    @Test
    fun aDownloadLongerThanAnnouncedIsNotCommittedEither() = runBlocking {
        registerAttachment(md5Of(zoteroBytes))
        // Graph announces fewer bytes than arrive: this is not the file that was described, on
        // both attempts.
        enqueueDownload(remoteBytes, announcedSize = remoteBytes.size - 10L)
        enqueueDownload(remoteBytes, announcedSize = remoteBytes.size - 10L, withLookup = false)

        val result = fileManager.ensureCachedAttachment(currentRow())
        assertTrue(result.isFailure)
        assertNull(currentRow().localCachePath)
        val leftovers = File(cacheDir, key).listFiles().orEmpty()
        assertTrue("no committed file and no .part leftover: ${leftovers.toList()}", leftovers.isEmpty())
        assertTrue(fileManager.cacheNotices.value.isEmpty())
    }

    @Test
    fun truncatedDownloadStillOpensTheOldCopy() = runBlocking {
        val file = seedStaleCopy(md5Of(zoteroBytes))
        enqueueDownload(remoteBytes, announcedSize = remoteBytes.size + 500L)
        enqueueDownload(remoteBytes, announcedSize = remoteBytes.size + 500L, withLookup = false)

        val result = fileManager.ensureCachedAttachment(currentRow())
        assertTrue(result.isSuccess)
        assertArrayEquals(oldBytes, file.readBytes())
        assertEquals(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY, fileManager.cacheNotices.value.single().kind)
    }

    @Test
    fun unknownAnnouncedSizeIsNotTreatedAsATruncatedDownload() = runBlocking {
        val zoteroMd5 = md5Of(zoteroBytes)
        registerAttachment(zoteroMd5)
        enqueueDownload(zoteroBytes, announcedSize = 0L)

        val result = fileManager.ensureCachedAttachment(currentRow())
        assertTrue("unknown size is not a truncation: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(zoteroBytes, result.getOrThrow().readBytes())
        assertEquals("one lookup and one download, no replay", 2, server.requestCount)
        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertEquals(target.path, currentRow().localCachePath)
        assertEquals(zoteroBytes.size.toLong(), currentRow().cachedSizeBytes)
        assertTrue(fileManager.cacheNotices.value.isEmpty())
    }

    @Test
    fun matchingMd5BehavesAsBefore() = runBlocking {
        registerAttachment(md5Of(zoteroBytes))
        enqueueDownload(zoteroBytes)

        val first = fileManager.ensureCachedAttachment(currentRow())
        assertTrue(first.isSuccess)
        assertEquals(2, server.requestCount)
        assertEquals("\"etag-graph\"", currentRow().remoteETag)
        assertTrue(fileManager.cacheNotices.value.isEmpty())

        assertTrue(fileManager.ensureCachedAttachment(currentRow()).isSuccess)
        assertEquals(2, server.requestCount)
        assertTrue(fileManager.cacheNotices.value.isEmpty())
    }

    @Test
    fun noZoteroMd5BehavesAsBefore() = runBlocking {
        registerAttachment(null)
        enqueueDownload(remoteBytes)

        assertTrue(fileManager.ensureCachedAttachment(currentRow()).isSuccess)
        assertEquals(2, server.requestCount)
        assertEquals("\"etag-graph\"", currentRow().remoteETag)
        assertTrue(fileManager.cacheNotices.value.isEmpty())

        assertTrue(fileManager.ensureCachedAttachment(currentRow()).isSuccess)
        assertEquals(2, server.requestCount)
        assertTrue(fileManager.cacheNotices.value.isEmpty())
    }

    @Test
    fun pendingNoticesForEveryAttachmentStayUntilConsumed() = runBlocking {
        val zoteroMd5 = md5Of(zoteroBytes)
        repeat(10) { index ->
            val noticeKey = "MD5BND%02d".format(index + 1)
            metadata.putAttachment(
                AttachmentEntity(
                    key = noticeKey,
                    parentItemKey = "ITEM_$noticeKey",
                    filename = "Paper.pdf",
                    contentType = "application/pdf",
                    md5 = zoteroMd5
                )
            )
            enqueueDownload(remoteBytes)
            val result = fileManager.ensureCachedAttachment(metadata.attachments.getValue(noticeKey))
            assertTrue("download ${index + 1}: ${result.exceptionOrNull()}", result.isSuccess)
        }

        val pending = fileManager.cacheNotices.value
        assertEquals("every pending notice is kept until consumed", 10, pending.size)
        assertEquals((1L..10L).toList(), pending.map { it.id })
        assertEquals(
            (1..10).map { "MD5BND%02d".format(it) },
            pending.map { it.attachmentKey }
        )
        assertTrue(pending.all { it.kind == CacheNoticeKind.MD5_MISMATCH_ACCEPTED })
    }

    @Test
    fun noticesStayUntilConsumedAndDoNotComeBack() = runBlocking {
        registerAttachment(md5Of(zoteroBytes))
        enqueueDownload(remoteBytes)
        assertTrue(fileManager.ensureCachedAttachment(currentRow()).isSuccess)

        // Not consumed: still there however often it is read.
        val notice = fileManager.cacheNotices.value.single()
        assertEquals(notice, fileManager.cacheNotices.value.single())
        assertEquals(CacheNoticeKind.MD5_MISMATCH_ACCEPTED, notice.kind)
        assertEquals(key, notice.attachmentKey)
        assertTrue(notice.id > 0L)

        fileManager.consumeNotice(notice.id + 1_000L)
        assertEquals("an unknown id changes nothing", 1, fileManager.cacheNotices.value.size)

        fileManager.consumeNotice(notice.id)
        assertTrue(fileManager.cacheNotices.value.isEmpty())

        assertTrue(fileManager.ensureCachedAttachment(currentRow()).isSuccess)
        assertTrue("an accepted mismatch is not announced again", fileManager.cacheNotices.value.isEmpty())
    }

    @Test
    fun theMismatchStampIsStillARemoteDownloadStampButSafStampsAreNot() {
        val zoteroMd5 = md5Of(zoteroBytes)
        val fileMd5 = md5Of(remoteBytes)
        val stamp = encodeAcceptedMd5Mismatch(zoteroMd5.uppercase(), fileMd5)

        assertTrue(isRemoteDownloadStamp(stamp))
        assertFalse(isRemoteDownloadStamp("${SAF_ETAG_PREFIX}1700000000:42"))
        assertTrue(isRemoteDownloadStamp("\"etag-graph\""))
        assertFalse(isRemoteDownloadStamp(null))
        assertEquals(AcceptedMd5Mismatch(zoteroMd5, fileMd5), parseAcceptedMd5Mismatch(stamp))
        assertNull("a Graph eTag is never an acceptance", parseAcceptedMd5Mismatch("\"{ABC},3\""))
        assertNull(parseAcceptedMd5Mismatch("${MD5_MISMATCH_ETAG_PREFIX}nothex:$fileMd5"))
        assertNull(parseAcceptedMd5Mismatch("${MD5_MISMATCH_ETAG_PREFIX}$zoteroMd5"))
        assertNotNull(parseAcceptedMd5Mismatch(stamp))
    }
}
