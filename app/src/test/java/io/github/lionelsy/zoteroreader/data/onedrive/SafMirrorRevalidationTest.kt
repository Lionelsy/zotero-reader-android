package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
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
 * SAF mirror revalidation behavior tests.
 *
 * These tests drive the real [OneDriveFileManager] and [PdfCacheManager] through the injected
 * [CountingSafTreeQuery]. They cover light single-document revalidation before staging or opening,
 * fresh key-directory reselection on a mismatch, permission revocation before metadata reads or
 * stream opens, zero Graph requests on a revoked local source, and one metadata revalidation per
 * opened document.
 */
class SafMirrorRevalidationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun pdfRow(
        key: String = KEY,
        filename: String = "Paper.pdf"
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM0001",
        filename = filename,
        contentType = "application/pdf",
        version = 1L
    )

    private fun newHarness(
        name: String,
        dispatcher: CoroutineDispatcher,
        tree: CountingSafTreeQuery = CountingSafTreeQuery(),
        graphBaseUrl: String = OneDriveGraphClient.DEFAULT_GRAPH_BASE_URL
    ): SafMirrorTestHarness = SafMirrorTestHarness(
        cacheDir = tempFolder.newFolder("pdf_cache_$name"),
        dispatcher = dispatcher,
        tree = tree,
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build(),
        graphBaseUrl = graphBaseUrl
    )

    private fun filesUnder(root: File): List<File> =
        root.walkTopDown().filter { it.isFile }.toList()

    private fun partFilesUnder(root: File): List<File> =
        filesUnder(root).filter { it.name.endsWith(".part", ignoreCase = true) }

    private suspend fun prefetchLocal(harness: SafMirrorTestHarness): Result<PrefetchReport> =
        harness.cacheManager.prefetchCollectionWithReport(
            collectionKey = COLLECTION_KEY,
            includeSubcollections = false,
            protectedAttachmentKey = null,
            localOnly = true,
            maxNewCacheBytes = null,
            onProgress = { _, _ -> }
        )

    private suspend fun <T> withScanScope(
        harness: SafMirrorTestHarness,
        keys: Collection<String>,
        block: suspend () -> T
    ): T {
        val scope = harness.openScanScope(keys)
        return try {
            scope.run(block)
        } finally {
            scope.close()
        }
    }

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
    fun scopedRevalidationMismatchReselectsFromFreshKeyDirectoryAndUsesFreshSizeForBudgetAndEtag() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val harness = newHarness("c1", testDispatcher)
        val tree = harness.tree
        val doc1Bytes = safPdfDocumentBytes(100)
        val doc2Bytes = ByteArray(120) { 0x41 }
        tree.seedPdf(
            treeUri = harness.treeUri,
            key = KEY,
            filename = "Paper.pdf",
            bytes = doc1Bytes,
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = DIR_ID
        )
        val entry1 = requireNotNull(tree.metadata["doc1"])
        val entry2 = OneDriveFileManager.SafChildEntry(
            docId = "doc2",
            displayName = "Paper.pdf",
            mimeType = SAF_TEST_PDF_MIME,
            sizeBytes = doc2Bytes.size.toLong(),
            lastModified = SAF_TEST_LAST_MODIFIED
        )
        tree.blobs["doc2"] = doc2Bytes
        tree.onKeyDirChildren = {
            tree.metadata["doc1"] = entry1.copy(sizeBytes = doc2Bytes.size.toLong())
            tree.setKeyDirChildren(harness.treeUri, DIR_ID, listOf(entry2))
        }
        val row = pdfRow()
        harness.metadata.putAttachment(row)
        harness.metadata.collectionPdfMap[COLLECTION_KEY] = listOf(row)

        val result = prefetchLocal(harness)
        val report = result.getOrThrow()

        assertEquals(1, report.mirrored)
        assertEquals(2, tree.keyDirCalls.size)
        assertEquals("doc2", tree.openCalls.last().second)
        val updated = harness.metadata.attachments.getValue(KEY)
        assertEquals("saf:1700000000000:120", updated.remoteETag)
        assertEquals(120L, updated.cachedSizeBytes)
        val staged = File(File(harness.cacheDir, KEY), "Paper.pdf")
        assertTrue("the revised document must be staged at the cache target", staged.isFile)
        assertArrayEquals(doc2Bytes, staged.readBytes())
        assertEquals("the root directory must be enumerated once", 1, tree.rootCalls.size)
        assertTrue("no .part files may remain", partFilesUnder(harness.cacheDir).isEmpty())
    }

    @Test
    fun scopedRevalidationMismatchWithGoneDocumentFallsBackAsMissingWithoutPartFile() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val harness = newHarness("c2", testDispatcher)
        val tree = harness.tree
        tree.seedPdf(
            treeUri = harness.treeUri,
            key = KEY,
            filename = "Paper.pdf",
            bytes = safPdfDocumentBytes(100),
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = DIR_ID
        )
        tree.onKeyDirChildren = {
            tree.metadata.remove("doc1")
            tree.setKeyDirChildren(harness.treeUri, DIR_ID, emptyList())
        }
        val row = pdfRow()
        harness.metadata.putAttachment(row)

        val result = withScanScope(harness, listOf(KEY)) {
            harness.manager.ensureLocalMirrorForPrefetch(row, emptySet())
        }

        assertTrue("expected a failure result, was $result", result.isFailure)
        assertTrue(
            "expected LocalMirrorAttachmentMissingException, was ${result.exceptionOrNull()}",
            result.exceptionOrNull() is LocalMirrorAttachmentMissingException
        )
        assertTrue("a missing document must not be opened", tree.openCalls.isEmpty())
        assertEquals(2, tree.keyDirCalls.size)
        assertEquals(1, tree.rootCalls.size)
        assertTrue("no cache file may be written", filesUnder(harness.cacheDir).isEmpty())
        assertTrue("no .part file may be left behind", partFilesUnder(harness.cacheDir).isEmpty())
    }

    @Test
    fun unknownZeroMetadataValuesAreNotComparedAndDoNotReselect() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val harness = newHarness("c3", testDispatcher)
        val tree = harness.tree
        tree.seedPdf(
            treeUri = harness.treeUri,
            key = KEY,
            filename = "Paper.pdf",
            bytes = safPdfDocumentBytes(100),
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = DIR_ID
        )
        val entry1 = requireNotNull(tree.metadata["doc1"])
        tree.metadata["doc1"] = entry1.copy(sizeBytes = 0L, lastModified = 0L)
        val row = pdfRow()
        harness.metadata.putAttachment(row)
        harness.metadata.collectionPdfMap[COLLECTION_KEY] = listOf(row)

        val result = prefetchLocal(harness)
        val report = result.getOrThrow()

        assertEquals(1, report.mirrored)
        assertEquals("unknown zero metadata values must not trigger reselection", 1, tree.keyDirCalls.size)
        assertEquals(1, tree.openCalls.size)
        val updated = harness.metadata.attachments.getValue(KEY)
        assertEquals("saf:1700000000000:100", updated.remoteETag)
        assertEquals(100L, updated.cachedSizeBytes)
    }

    @Test
    fun revalidationRunsBeforeAlreadyFreshAndEtagDecision() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val harness = newHarness("c4", testDispatcher)
        val tree = harness.tree
        val doc1Bytes = safPdfDocumentBytes(100)
        val doc2Bytes = ByteArray(100) { 0x42 }
        tree.seedPdf(
            treeUri = harness.treeUri,
            key = KEY,
            filename = "Paper.pdf",
            bytes = doc1Bytes,
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = DIR_ID
        )
        val entry1 = requireNotNull(tree.metadata["doc1"])
        val revisedLastModified = 1_800_000_000_000L
        val entry2 = OneDriveFileManager.SafChildEntry(
            docId = "doc2",
            displayName = "Paper.pdf",
            mimeType = SAF_TEST_PDF_MIME,
            sizeBytes = doc2Bytes.size.toLong(),
            lastModified = revisedLastModified
        )
        tree.blobs["doc2"] = doc2Bytes
        tree.onKeyDirChildren = {
            tree.metadata["doc1"] = entry1.copy(lastModified = revisedLastModified)
            tree.setKeyDirChildren(harness.treeUri, DIR_ID, listOf(entry2))
        }
        val target = File(File(harness.cacheDir, KEY).apply { mkdirs() }, "Paper.pdf").apply {
            writeBytes(doc1Bytes)
        }
        assertTrue("test setup must age the existing staged copy", target.setLastModified(1_750_000_000_000L))
        val row = pdfRow().copy(
            localCachePath = target.absolutePath,
            remoteETag = "saf:1700000000000:100",
            cachedSizeBytes = 100L
        )
        harness.metadata.putAttachment(row)
        harness.metadata.collectionPdfMap[COLLECTION_KEY] = listOf(row)

        val result = prefetchLocal(harness)
        val report = result.getOrThrow()

        assertEquals(1, report.mirrored)
        assertEquals("the revised document must be staged instead of treated as fresh", 1, tree.openCalls.size)
        val updated = harness.metadata.attachments.getValue(KEY)
        assertEquals("saf:1800000000000:100", updated.remoteETag)
        assertEquals(100L, updated.cachedSizeBytes)
    }

    @Test
    fun openUnverifiedLocalCopyRevalidatesBeforeStaging() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)

        // Missing metadata and an empty key directory: revalidation falls back to a full reselect
        // and reports the typed missing failure without opening any stream or leaving files.
        val treeMissing = CountingSafTreeQuery()
        val harnessMissing = newHarness("c5a", testDispatcher, treeMissing)
        treeMissing.seedPdf(
            treeUri = harnessMissing.treeUri,
            key = KEY,
            filename = "Paper.pdf",
            bytes = safPdfDocumentBytes(100),
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = DIR_ID
        )
        treeMissing.onKeyDirChildren = {
            treeMissing.metadata.remove("doc1")
            treeMissing.setKeyDirChildren(harnessMissing.treeUri, DIR_ID, emptyList())
        }
        val missingResult = harnessMissing.manager.openUnverifiedLocalCopy(pdfRow())

        assertTrue("expected a failure result, was $missingResult", missingResult.isFailure)
        assertTrue(
            "expected LocalMirrorAttachmentMissingException, was ${missingResult.exceptionOrNull()}",
            missingResult.exceptionOrNull() is LocalMirrorAttachmentMissingException
        )
        assertTrue("a missing document must not be opened", treeMissing.openCalls.isEmpty())
        assertTrue(
            "the unverified copy directory must stay empty",
            harnessMissing.unverifiedCopyDir.listFiles().orEmpty().isEmpty()
        )
        assertEquals(2, treeMissing.keyDirCalls.size)
        assertEquals(2, treeMissing.rootCalls.size)

        // Case-only match initially selects fresh.pdf; after revalidation the key directory holds
        // Fresh.pdf, which is selected and copied with its own name and bytes.
        val treeCase = CountingSafTreeQuery()
        val harnessCase = newHarness("c5b", testDispatcher, treeCase)
        val doc2Bytes = ByteArray(120) { 0x43 }
        treeCase.seedPdf(
            treeUri = harnessCase.treeUri,
            key = KEY,
            filename = "fresh.pdf",
            bytes = safPdfDocumentBytes(100),
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = DIR_ID
        )
        val entry2 = OneDriveFileManager.SafChildEntry(
            docId = "doc2",
            displayName = "Fresh.pdf",
            mimeType = SAF_TEST_PDF_MIME,
            sizeBytes = doc2Bytes.size.toLong(),
            lastModified = SAF_TEST_LAST_MODIFIED
        )
        treeCase.blobs["doc2"] = doc2Bytes
        treeCase.onKeyDirChildren = {
            treeCase.metadata.remove("doc1")
            treeCase.setKeyDirChildren(harnessCase.treeUri, DIR_ID, listOf(entry2))
        }
        val caseResult = harnessCase.manager.openUnverifiedLocalCopy(pdfRow(filename = "Fresh.pdf"))

        assertTrue("expected a copied file, was $caseResult", caseResult.isSuccess)
        val copied = caseResult.getOrThrow()
        assertArrayEquals(doc2Bytes, copied.readBytes())
        assertEquals("Fresh.pdf", copied.name)
        assertEquals("doc2", treeCase.openCalls.last().second)
        assertEquals(2, treeCase.keyDirCalls.size)
        assertEquals(2, treeCase.rootCalls.size)
    }

    @Test
    fun unscopedRevalidationReselectsOnceAndMapsRefusalToMissing() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val harness = newHarness("c6", testDispatcher)
        val tree = harness.tree
        tree.seedPdf(
            treeUri = harness.treeUri,
            key = KEY,
            filename = "Paper.pdf",
            bytes = safPdfDocumentBytes(100),
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = DIR_ID
        )
        val entry1 = requireNotNull(tree.metadata["doc1"])
        val wrongEntry = OneDriveFileManager.SafChildEntry(
            docId = "doc2",
            displayName = "Other.pdf",
            mimeType = SAF_TEST_PDF_MIME,
            sizeBytes = 120L,
            lastModified = SAF_TEST_LAST_MODIFIED
        )
        tree.onKeyDirChildren = {
            tree.metadata["doc1"] = entry1.copy(docId = "doc-renamed", displayName = "Renamed.pdf")
            tree.setKeyDirChildren(harness.treeUri, DIR_ID, listOf(wrongEntry))
        }
        val row = pdfRow()
        harness.metadata.putAttachment(row)

        val result = harness.manager.ensureLocalMirrorForPrefetch(row, emptySet())

        assertTrue("expected a failure result, was $result", result.isFailure)
        assertTrue(
            "a refused reselect must map to LocalMirrorAttachmentMissingException, was ${result.exceptionOrNull()}",
            result.exceptionOrNull() is LocalMirrorAttachmentMissingException
        )
        assertEquals(2, tree.rootCalls.size)
        assertEquals(2, tree.keyDirCalls.size)
        assertTrue(tree.openCalls.isEmpty())
    }

    @Test
    fun unscopedRevalidationPermissionRevocationThrowsTypedWithZeroGraphRequests() = runTest {
        val server = startedGraphServer()
        try {
            val testDispatcher = StandardTestDispatcher(testScheduler)

            // Revocation right after the key-directory listing: the revalidation entry check fails
            // before any metadata row is queried.
            val treeEntry = CountingSafTreeQuery().apply { revokeAfterKeyDirChildren = true }
            val harnessEntry = newHarness("c7a", testDispatcher, treeEntry, server.url("/").toString())
            treeEntry.seedPdf(
                treeUri = harnessEntry.treeUri,
                key = KEY,
                filename = "Paper.pdf",
                bytes = safPdfDocumentBytes(100),
                lastModified = SAF_TEST_LAST_MODIFIED,
                docId = "doc1",
                dirDocId = DIR_ID
            )
            val rowEntry = pdfRow()
            harnessEntry.metadata.putAttachment(rowEntry)
            val entryResult = harnessEntry.manager.ensureCachedAttachment(rowEntry)

            assertTrue("expected a failure result, was $entryResult", entryResult.isFailure)
            assertTrue(
                "expected LocalMirrorPermissionRevokedException, was ${entryResult.exceptionOrNull()}",
                entryResult.exceptionOrNull() is LocalMirrorPermissionRevokedException
            )
            assertTrue(treeEntry.metadataCalls.isEmpty())
            assertEquals(1, treeEntry.keyDirCalls.size)
            assertEquals(1, treeEntry.rootCalls.size)
            assertTrue(treeEntry.openCalls.isEmpty())
            assertEquals(0, server.requestCount)
            assertTrue("no cache file may be written", filesUnder(harnessEntry.cacheDir).isEmpty())
            assertTrue("no .part file may be left behind", partFilesUnder(harnessEntry.cacheDir).isEmpty())

            // Revocation after the metadata fallback tries to reselect: the fallback's permission
            // check throws the same typed failure after one metadata query.
            val treeFallback = CountingSafTreeQuery()
            var grantCalls = 0
            treeFallback.readGrant = { ++grantCalls <= 2 }
            treeFallback.onKeyDirChildren = { treeFallback.metadata.remove("doc1") }
            val harnessFallback = newHarness("c7b", testDispatcher, treeFallback, server.url("/").toString())
            treeFallback.seedPdf(
                treeUri = harnessFallback.treeUri,
                key = KEY,
                filename = "Paper.pdf",
                bytes = safPdfDocumentBytes(100),
                lastModified = SAF_TEST_LAST_MODIFIED,
                docId = "doc1",
                dirDocId = DIR_ID
            )
            val rowFallback = pdfRow()
            harnessFallback.metadata.putAttachment(rowFallback)
            val fallbackResult = harnessFallback.manager.ensureCachedAttachment(rowFallback)

            assertTrue("expected a failure result, was $fallbackResult", fallbackResult.isFailure)
            assertTrue(
                "expected LocalMirrorPermissionRevokedException, was ${fallbackResult.exceptionOrNull()}",
                fallbackResult.exceptionOrNull() is LocalMirrorPermissionRevokedException
            )
            assertEquals(1, treeFallback.metadataCalls.size)
            assertEquals(1, treeFallback.keyDirCalls.size)
            assertEquals(1, treeFallback.rootCalls.size)
            assertTrue(treeFallback.openCalls.isEmpty())
            assertEquals(0, server.requestCount)
            assertTrue("no cache file may be written", filesUnder(harnessFallback.cacheDir).isEmpty())
            assertTrue("no .part file may be left behind", partFilesUnder(harnessFallback.cacheDir).isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun eachOpenedDocumentCostsExactlyOneMetadataRevalidationRow() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val harness = newHarness("c8", testDispatcher)
        val tree = harness.tree
        val keys = (1..100).map { "KEY" + it.toString().padStart(5, '0') }
        val rows = keys.map { key ->
            tree.seedPdf(
                treeUri = harness.treeUri,
                key = key,
                filename = "Paper.pdf",
                bytes = safPdfDocumentBytes(59),
                lastModified = SAF_TEST_LAST_MODIFIED,
                docId = "doc-$key",
                dirDocId = "dir-$key"
            )
            pdfRow(key).also { harness.metadata.putAttachment(it) }
        }
        harness.metadata.collectionPdfMap[COLLECTION_KEY] = rows

        val result = prefetchLocal(harness)
        val report = result.getOrThrow()

        assertEquals(100, report.mirrored)
        assertEquals("the root directory must be enumerated once", 1, tree.rootCalls.size)
        assertEquals(100, tree.keyDirCalls.size)
        assertEquals(100, tree.metadataCalls.size)
        val metadataByDocId = tree.metadataCalls.groupingBy { it.second }.eachCount()
        assertEquals(100, metadataByDocId.size)
        assertTrue(
            "every selected document must be revalidated exactly once",
            metadataByDocId.values.all { it == 1 }
        )
        assertEquals(keys.map { "doc-$it" }.toSet(), metadataByDocId.keys)
    }

    @Test
    fun scopedRevalidationPermissionRevocationBeforeOpenFailsTypedWithoutOpeningStream() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery().apply { revokeAfterKeyDirChildren = true }
        val harness = newHarness("c9", testDispatcher, tree)
        tree.seedPdf(
            treeUri = harness.treeUri,
            key = KEY,
            filename = "Paper.pdf",
            bytes = safPdfDocumentBytes(100),
            lastModified = SAF_TEST_LAST_MODIFIED,
            docId = "doc1",
            dirDocId = DIR_ID
        )
        val row = pdfRow()
        harness.metadata.putAttachment(row)
        harness.metadata.collectionPdfMap[COLLECTION_KEY] = listOf(row)

        val result = prefetchLocal(harness)

        assertTrue("expected a batch failure, was $result", result.isFailure)
        assertTrue(
            "expected LocalMirrorPermissionRevokedException, was ${result.exceptionOrNull()}",
            result.exceptionOrNull() is LocalMirrorPermissionRevokedException
        )
        assertTrue("a revoked stream must not be opened", tree.openCalls.isEmpty())
        assertTrue("no metadata row may be queried after revocation", tree.metadataCalls.isEmpty())
        assertEquals(1, tree.rootCalls.size)
        assertEquals(1, tree.keyDirCalls.size)
        assertTrue("no cache file may be written", filesUnder(harness.cacheDir).isEmpty())
    }

    private companion object {
        const val KEY = "KEY00001"
        const val DIR_ID = "dir-KEY00001"
        const val COLLECTION_KEY = "COLL1"
    }
}
