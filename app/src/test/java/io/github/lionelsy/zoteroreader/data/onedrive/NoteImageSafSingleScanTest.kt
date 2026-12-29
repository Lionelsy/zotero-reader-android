package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Note image SAF mirror scan behavior tests.
 *
 * These tests drive the real NoteImageLocalResolver over the real [OneDriveFileManager] and the
 * injected [CountingSafTreeQuery]. They cover the shared single root scan for up to 32 images,
 * the 32-image cap, invalid-key rejection before any tree access, revalidation of a changed or
 * missing image document, the per-image byte limit, and direct-folder images never touching the
 * SAF tree.
 */
class NoteImageSafSingleScanTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val pngBytes: ByteArray = safTestPng(width = 1, height = 1, totalBytes = 33, fill = 7)

    private fun newHarness(
        name: String,
        dispatcher: CoroutineDispatcher,
        tree: CountingSafTreeQuery = CountingSafTreeQuery(),
        graphBaseUrl: String = OneDriveGraphClient.DEFAULT_GRAPH_BASE_URL
    ): SafMirrorTestHarness = SafMirrorTestHarness(
        cacheDir = tempFolder.newFolder("note_cache_$name"),
        dispatcher = dispatcher,
        tree = tree,
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build(),
        graphBaseUrl = graphBaseUrl
    )

    private fun rowsFor(keys: List<String>): Map<String, AttachmentEntity> =
        keys.associateWith { key ->
            safTestNoteImageAttachment(key = key, filename = "diagram.png")
        }

    private fun cacheFiles(root: File): List<File> =
        root.walkTopDown().filter { it.isFile }.toList()

    private fun startedGraphServer(): MockWebServer {
        val server = MockWebServer()
        server.start()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(404)
        }
        return server
    }

    @Test
    fun thirtyTwoNoteImagesShareOneRootScan() = runTest {
        val server = startedGraphServer()
        try {
            val testDispatcher = StandardTestDispatcher(testScheduler)
            val tree = CountingSafTreeQuery()
            val harness = newHarness("d1", testDispatcher, tree, server.url("/").toString())
            val keys = (1..32).map { "IMG" + it.toString().padStart(5, '0') }
            tree.seedDecoyDirs(harness.treeUri, 10_000)
            keys.forEach { key ->
                tree.seedNoteImage(
                    treeUri = harness.treeUri,
                    key = key,
                    filename = "diagram.png",
                    bytes = pngBytes,
                    lastModified = SAF_TEST_LAST_MODIFIED,
                    docId = "doc-$key",
                    dirDocId = "dir-$key"
                )
            }
            val rows = rowsFor(keys)
            rows.values.forEach { harness.metadata.putAttachment(it) }
            val source = SafMirrorNoteImageMetadataSource(rows)
            val resolver = harness.noteImageResolver(source)

            val results = resolver.resolve(keys)

            assertEquals(32, results.size)
            keys.forEach { key ->
                val result = results.getValue(key)
                assertTrue("expected Available for $key, was $result", result is NoteImageLocalResult.Available)
                val available = result as NoteImageLocalResult.Available
                assertEquals(NoteImageLocalSource.SAF_MIRROR, available.source)
                assertArrayEquals("bytes for $key", pngBytes, available.bytes)
            }
            assertEquals("the root directory must be enumerated once", 1, tree.rootCalls.size)
            assertEquals(32, tree.keyDirCalls.size)
            assertEquals(32, tree.metadataCalls.size)
            assertEquals(32, tree.openCalls.size)
            assertTrue("no note image may be written into the cache", cacheFiles(harness.cacheDir).isEmpty())
            assertEquals("metadata rows must stay untouched", rows, harness.metadata.attachments.toMap())
            assertEquals("no Graph request may be made", 0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun thirtyThirdKeyIsStillRejectedAsTooManyImages() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val harness = newHarness("d2", testDispatcher, tree)
        val keys = (1..33).map { "IMG" + it.toString().padStart(5, '0') }
        keys.forEach { key ->
            tree.seedNoteImage(
                treeUri = harness.treeUri,
                key = key,
                filename = "diagram.png",
                bytes = pngBytes,
                lastModified = SAF_TEST_LAST_MODIFIED,
                docId = "doc-$key",
                dirDocId = "dir-$key"
            )
        }
        val rows = rowsFor(keys)
        rows.values.forEach { harness.metadata.putAttachment(it) }
        val resolver = harness.noteImageResolver(SafMirrorNoteImageMetadataSource(rows))

        val results = resolver.resolve(keys)

        assertEquals(33, results.size)
        keys.take(32).forEach { key ->
            val result = results.getValue(key)
            assertTrue("expected Available for $key, was $result", result is NoteImageLocalResult.Available)
            assertEquals(NoteImageLocalSource.SAF_MIRROR, (result as NoteImageLocalResult.Available).source)
        }
        val rejected = results.getValue(keys[32])
        assertTrue("expected Unavailable for the 33rd key, was $rejected", rejected is NoteImageLocalResult.Unavailable)
        assertEquals(
            NoteImageUnavailableReason.TOO_MANY_IMAGES,
            (rejected as NoteImageLocalResult.Unavailable).reason
        )
        assertEquals("the root directory must be enumerated once", 1, tree.rootCalls.size)
        assertEquals(32, tree.keyDirCalls.size)
        assertEquals(32, tree.openCalls.size)
        assertTrue(
            "the 33rd key must not have its tree access performed",
            tree.keyDirCalls.none { it.second == "dir-${keys[32]}" }
        )
    }

    @Test
    fun invalidKeyIsRejectedBeforeAnyTreeAccess() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val harness = newHarness("d3", testDispatcher, tree)
        val validKey = "IMG00001"
        tree.seedNoteImage(
            treeUri = harness.treeUri,
            key = validKey,
            filename = "diagram.png",
            bytes = pngBytes,
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc-$validKey",
            dirDocId = "dir-$validKey"
        )
        val row = safTestNoteImageAttachment(key = validKey, filename = "diagram.png")
        harness.metadata.putAttachment(row)
        val source = SafMirrorNoteImageMetadataSource(mapOf(validKey to row))
        val resolver = harness.noteImageResolver(source)
        val invalidKeys = listOf("BAD/KEY", "..", "A".repeat(65), "")
        val allKeys = invalidKeys + validKey

        val results = resolver.resolve(allKeys)

        assertEquals(allKeys.size, results.size)
        invalidKeys.forEach { key ->
            val result = results.getValue(key)
            assertTrue("expected Unavailable for invalid key '$key', was $result", result is NoteImageLocalResult.Unavailable)
            assertEquals(
                NoteImageUnavailableReason.INVALID_KEY,
                (result as NoteImageLocalResult.Unavailable).reason
            )
        }
        val validResult = results.getValue(validKey)
        assertTrue("expected Available for the valid key, was $validResult", validResult is NoteImageLocalResult.Available)
        val available = validResult as NoteImageLocalResult.Available
        assertEquals(NoteImageLocalSource.SAF_MIRROR, available.source)
        assertArrayEquals(pngBytes, available.bytes)
        assertEquals("invalid keys must not reach metadata loading", listOf(validKey), source.requestedKeys)
        assertEquals(listOf(listOf(validKey)), source.loadCalls)
        assertEquals(1, tree.rootCalls.size)
        assertEquals(1, tree.keyDirCalls.size)
        assertEquals("dir-$validKey", tree.keyDirCalls.single().second)
        assertEquals(1, tree.metadataCalls.size)
        assertEquals(1, tree.openCalls.size)
    }

    @Test
    fun revalidationMismatchRecoversFromFreshKeyDirectoryAndHonorsMaxBytes() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val key = "IMG00001"
        val dirDocId = "dir-$key"

        // A revised document whose announced size exceeds the per-image byte limit must fail
        // before any stream is opened and without rescanning the root directory.
        val treeOversize = CountingSafTreeQuery()
        val harnessOversize = newHarness("d4a", testDispatcher, treeOversize)
        treeOversize.seedNoteImage(
            treeUri = harnessOversize.treeUri,
            key = key,
            filename = "diagram.png",
            bytes = safTestPng(width = 1, height = 1, totalBytes = 70, fill = 1),
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = dirDocId
        )
        val entry1 = requireNotNull(treeOversize.metadata["doc1"])
        val oversizedBytes = 6L * 1024L * 1024L
        val oversizedEntry = OneDriveFileManager.SafChildEntry(
            docId = "doc2",
            displayName = "diagram.png",
            mimeType = SAF_TEST_IMAGE_MIME,
            sizeBytes = oversizedBytes,
            lastModified = SAF_TEST_LAST_MODIFIED
        )
        treeOversize.onKeyDirChildren = {
            treeOversize.metadata["doc1"] = entry1.copy(sizeBytes = oversizedBytes)
            treeOversize.setKeyDirChildren(harnessOversize.treeUri, dirDocId, listOf(oversizedEntry))
        }
        val oversizeRow = safTestNoteImageAttachment(key = key, filename = "diagram.png")
        harnessOversize.metadata.putAttachment(oversizeRow)
        val resolverOversize = harnessOversize.noteImageResolver(
            SafMirrorNoteImageMetadataSource(mapOf(key to oversizeRow))
        )

        val oversizeResult = resolverOversize.resolveOne(key)

        assertTrue(
            "expected Unavailable for an oversized revised document, was $oversizeResult",
            oversizeResult is NoteImageLocalResult.Unavailable
        )
        assertEquals(
            NoteImageUnavailableReason.IMAGE_TOO_LARGE,
            (oversizeResult as NoteImageLocalResult.Unavailable).reason
        )
        assertTrue("an oversized document must fail before opening the stream", treeOversize.openCalls.isEmpty())
        assertEquals(2, treeOversize.keyDirCalls.size)
        assertEquals(1, treeOversize.rootCalls.size)

        // A missing metadata row plus a fresh key directory holding another document: the resolver
        // must reuse the fresh document's bytes and docId instead of the stale selection.
        val treeFresh = CountingSafTreeQuery()
        val harnessFresh = newHarness("d4b", testDispatcher, treeFresh)
        val doc2Bytes = safTestPng(width = 1, height = 1, totalBytes = 70, fill = 2)
        treeFresh.seedNoteImage(
            treeUri = harnessFresh.treeUri,
            key = key,
            filename = "diagram.png",
            bytes = safTestPng(width = 1, height = 1, totalBytes = 70, fill = 1),
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = dirDocId
        )
        val doc2Entry = OneDriveFileManager.SafChildEntry(
            docId = "doc2",
            displayName = "diagram.png",
            mimeType = SAF_TEST_IMAGE_MIME,
            sizeBytes = doc2Bytes.size.toLong(),
            lastModified = SAF_TEST_LAST_MODIFIED
        )
        treeFresh.blobs["doc2"] = doc2Bytes
        treeFresh.onKeyDirChildren = {
            treeFresh.metadata.remove("doc1")
            treeFresh.setKeyDirChildren(harnessFresh.treeUri, dirDocId, listOf(doc2Entry))
        }
        val freshRow = safTestNoteImageAttachment(key = key, filename = "diagram.png")
        harnessFresh.metadata.putAttachment(freshRow)
        val resolverFresh = harnessFresh.noteImageResolver(
            SafMirrorNoteImageMetadataSource(mapOf(key to freshRow))
        )

        val freshResult = resolverFresh.resolveOne(key)

        assertTrue("expected Available from the fresh document, was $freshResult", freshResult is NoteImageLocalResult.Available)
        val available = freshResult as NoteImageLocalResult.Available
        assertEquals(NoteImageLocalSource.SAF_MIRROR, available.source)
        assertArrayEquals(doc2Bytes, available.bytes)
        assertEquals("doc2", treeFresh.openCalls.last().second)
    }

    @Test
    fun revalidationMissingDocumentFallsBackToCacheThenMissing() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val harness = newHarness("d5", testDispatcher, tree)
        val key = "IMG00001"
        val dirDocId = "dir-$key"
        tree.seedNoteImage(
            treeUri = harness.treeUri,
            key = key,
            filename = "diagram.png",
            bytes = pngBytes,
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = dirDocId
        )
        tree.onKeyDirChildren = {
            tree.metadata.remove("doc1")
            tree.setKeyDirChildren(harness.treeUri, dirDocId, emptyList())
        }
        val row = safTestNoteImageAttachment(key = key, filename = "diagram.png")
        harness.metadata.putAttachment(row)
        val resolver = harness.noteImageResolver(SafMirrorNoteImageMetadataSource(mapOf(key to row)))

        val result = resolver.resolveOne(key)

        assertTrue("expected Unavailable when the document disappears, was $result", result is NoteImageLocalResult.Unavailable)
        assertEquals(
            NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND,
            (result as NoteImageLocalResult.Unavailable).reason
        )
        assertTrue("a missing document must not be opened", tree.openCalls.isEmpty())
        assertEquals(2, tree.keyDirCalls.size)
        assertTrue("no cache file may be written", cacheFiles(harness.cacheDir).isEmpty())
    }

    @Test
    fun directMirrorNoteImagesNeverScanSafTree() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val harness = newHarness("d6", testDispatcher, tree)
        val mirrorRoot = tempFolder.newFolder("direct_mirror")
        val key = "IMG00001"
        File(File(mirrorRoot, key).apply { mkdirs() }, "diagram.png").writeBytes(pngBytes)
        harness.prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        val row = safTestNoteImageAttachment(key = key, filename = "diagram.png")
        harness.metadata.putAttachment(row)
        val resolver = harness.noteImageResolver(SafMirrorNoteImageMetadataSource(mapOf(key to row)))

        val result = resolver.resolveOne(key)

        assertTrue("expected Available from the direct mirror, was $result", result is NoteImageLocalResult.Available)
        val available = result as NoteImageLocalResult.Available
        assertEquals(NoteImageLocalSource.DIRECT_MIRROR, available.source)
        assertArrayEquals(pngBytes, available.bytes)
        assertTrue("the SAF root must not be enumerated for a direct mirror", tree.rootCalls.isEmpty())
        assertTrue("no SAF key directory may be queried for a direct mirror", tree.keyDirCalls.isEmpty())
    }
}
