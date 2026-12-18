package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.nio.file.Files
import java.text.Normalizer

/**
 * Attachment-matching tests for `OneDriveFileManager`, following the "附件匹配" section of
 * `docs/architecture.md`: a wrong-name cache must be dropped, a matching cache reused, and SAF
 * must not pick a different file.
 *
 * Deliberately independent of `OneDriveGraphClientTest`: every case here is a counterexample
 * ("wrong-name cache must be dropped", "matching cache must survive", "SAF must not pick
 * something else"), so a regression fails by name even when the HTTP-level tests still pass.
 */
class OneDriveFileManagerAttachmentMatchTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var metadataStore: FakeAttachmentCacheMetadataStore
    private lateinit var fileManager: OneDriveFileManager

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        cacheDir = tempFolder.newFolder("pdf_cache")
        metadataStore = FakeAttachmentCacheMetadataStore()
        fileManager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = AppPreferences.createForTesting(strings = strings),
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---------------------------------------------------------------------------------------
    // resolveExistingCachedFile: targeted invalidation, matching-cache preservation, progress
    // ---------------------------------------------------------------------------------------

    @Test
    fun resolveExistingCachedFile_wrongNamedLegacyFallback_isDeletedWithOnlyItsCacheColumnsCleared_andReadingProgressKept() = runBlocking {
        val key = "OLDWRONG1"
        val wrongFile = cacheFile(key, "ActualPaper.pdf", "%PDF-1.7\nlegacy wrong fallback".toByteArray())
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_OLD1",
            filename = "MissingRenamedPaper.pdf",
            contentType = "application/pdf",
            localCachePath = wrongFile.absolutePath,
            remoteETag = "\"etag-of-the-wrong-file\"",
            cachedSizeBytes = wrongFile.length(),
            lastReadPage = 42,
            totalPages = 17
        )
        metadataStore.putAttachment(attachment)

        val resolved = fileManager.resolveExistingCachedFile(key, attachment)

        assertNull("A wrong-named legacy cache must never be reused", resolved)
        assertFalse("Only the wrong cached file may be deleted", wrongFile.exists())
        val stored = requireNotNull(metadataStore.getAttachmentByKey(key)) {
            "attachment row $key must still exist after targeted invalidation"
        }
        assertNull(stored.localCachePath)
        assertNull(stored.remoteETag)
        assertEquals(0L, stored.cachedSizeBytes)
        assertEquals("Targeted invalidation must not reset lastReadPage", 42, stored.lastReadPage)
        assertEquals("Targeted invalidation must not reset totalPages", 17, stored.totalPages)
        assertTrue(
            "Parent item flags must be refreshed so hasCachedPdf returns to false",
            "ITEM_OLD1" in metadataStore.refreshedItemKeys
        )
        assertFalse("An emptied key directory is pruned", File(cacheDir, key).exists())
    }

    @Test
    fun resolveExistingCachedFile_keepsMatchingDefaultCopy_whileDeletingWrongDbPathSibling_withZeroNetwork() = runBlocking {
        val key = "KEEPMATCH"
        val wrongBytes = "%PDF-1.7\nwrong sibling named in DB".toByteArray()
        val rightBytes = "%PDF-1.7\nthe actually expected paper".toByteArray()
        val wrongSibling = cacheFile(key, "UnrelatedArticle.pdf", wrongBytes)
        val matchingFile = cacheFile(key, "Paper.pdf", rightBytes)
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_KEEP",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = wrongSibling.absolutePath,
            cachedSizeBytes = wrongSibling.length(),
            lastReadPage = 5,
            totalPages = 9
        )
        metadataStore.putAttachment(attachment)

        // If cache resolution regressed, fail fast instead of blocking on an empty MockWebServer
        // queue: the direct lookup 404s and /children is empty. The assertions below require zero
        // requests, so any consumption of these responses is a test failure too.
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"value":[]}""")
        )

        val result = fileManager.ensureCachedAttachment(attachment)

        assertTrue("Matching cache must be reused: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(matchingFile.canonicalPath, result.getOrThrow().canonicalPath)
        assertFalse("The wrong DB-path sibling is invalidated", wrongSibling.exists())
        assertTrue("The matching default-path copy must be preserved", matchingFile.exists())
        assertArrayEquals(rightBytes, matchingFile.readBytes())
        assertEquals("A cache hit must not issue any network request", 0, server.requestCount)

        val stored = requireNotNull(metadataStore.getAttachmentByKey(key))
        assertEquals(matchingFile.canonicalPath, stored.localCachePath)
        assertEquals(rightBytes.size.toLong(), stored.cachedSizeBytes)
        assertEquals("Reusing a cache copy must not reset reading progress", 5, stored.lastReadPage)
        assertEquals("Reusing a cache copy must not reset reading progress", 9, stored.totalPages)
        assertTrue(fileManager.downloadStates.value[key] is DownloadState.Cached)
    }

    @Test
    fun resolveExistingCachedFile_acceptsR2CaseOnlyAndLegacyStemContainedCacheNames_withoutRedownload() = runBlocking {
        val r2Key = "CACHEATTR"
        val r2Bytes = "%PDF-1.7\ncase-only cached copy".toByteArray()
        val r2File = cacheFile(r2Key, "paper.pdf", r2Bytes)
        val r2Attachment = AttachmentEntity(
            key = r2Key,
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = r2File.absolutePath
        )
        metadataStore.putAttachment(r2Attachment)

        val r2Resolved = fileManager.resolveExistingCachedFile(r2Key, r2Attachment)
        assertNotNull("R2 (case-only) must count as name evidence", r2Resolved)
        assertEquals(r2File.canonicalPath, r2Resolved!!.canonicalPath)
        assertTrue("An R2 cache copy must not be deleted", r2File.exists())

        val r3Key = "CACHER300"
        val r3Bytes = "%PDF-1.7\nstem-contained cached copy".toByteArray()
        val r3File = cacheFile(r3Key, "Paper_v2.pdf", r3Bytes)
        val r3Attachment = AttachmentEntity(
            key = r3Key,
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = r3File.absolutePath
        )
        metadataStore.putAttachment(r3Attachment)

        val r3Resolved = fileManager.resolveExistingCachedFile(r3Key, r3Attachment)
        assertNotNull(
            "Legacy stem-containment cache (old R3/R4) must remain usable offline",
            r3Resolved
        )
        assertEquals(r3File.canonicalPath, r3Resolved!!.canonicalPath)
        assertTrue("A legacy stem-contained cache copy must not be deleted", r3File.exists())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun resolveExistingCachedFile_neverDeletesOrReusesAFileFromAnotherAttachmentKeyDirectory() = runBlocking {
        val otherKey = "OTHERKEY1"
        val foreignBytes = "%PDF-1.7\nbelongs to another attachment".toByteArray()
        val foreignFile = cacheFile(otherKey, "Paper.pdf", foreignBytes)
        val attachment = AttachmentEntity(
            key = "SELFKEY1",
            parentItemKey = "ITEM_SELF",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = foreignFile.absolutePath,
            cachedSizeBytes = foreignFile.length()
        )
        metadataStore.putAttachment(attachment)

        val resolved = fileManager.resolveExistingCachedFile("SELFKEY1", attachment)

        assertNull("A file in another key's directory is not this attachment's cache", resolved)
        assertTrue(
            "Files outside pdf_cache/<KEY>/ must never be deleted, even for a corrupt DB path",
            foreignFile.exists()
        )
        assertArrayEquals(foreignBytes, foreignFile.readBytes())
        val stored = requireNotNull(metadataStore.getAttachmentByKey("SELFKEY1"))
        assertNull("Only this key's cache columns are cleared", stored.localCachePath)
        assertEquals(0L, stored.cachedSizeBytes)
    }

    @Test
    fun resolveExistingCachedFile_doesNotDeleteAnotherKeysFileWhenThisKeysDirectoryIsSymlinked() = runBlocking {
        val otherKey = "OTHERKEY1"
        val victimKey = "SELFKEY1"
        val foreignBytes = "%PDF-1.7\nbelongs to another attachment".toByteArray()
        val foreignFile = cacheFile(otherKey, "Paper.pdf", foreignBytes)
        val linkedKeyDir = File(cacheDir, victimKey)
        Files.createSymbolicLink(linkedKeyDir.toPath(), foreignFile.parentFile.toPath())
        val attachment = AttachmentEntity(
            key = victimKey,
            parentItemKey = "ITEM_SELF",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = File(linkedKeyDir, "Paper.pdf").absolutePath,
            cachedSizeBytes = foreignFile.length()
        )
        metadataStore.putAttachment(attachment)

        val resolved = fileManager.resolveExistingCachedFile(victimKey, attachment)

        assertNull(
            "A symlinked key directory must not make another key's file a cache hit",
            resolved
        )
        assertTrue(
            "Resolving a symlinked key directory must never delete another key's file",
            foreignFile.exists()
        )
        assertArrayEquals(foreignBytes, foreignFile.readBytes())
        assertTrue(
            "Another key's directory must never be pruned",
            foreignFile.parentFile?.isDirectory == true
        )
        assertTrue(
            "The symlinked key directory itself must not be deleted",
            Files.isSymbolicLink(linkedKeyDir.toPath())
        )
        val stored = requireNotNull(metadataStore.getAttachmentByKey(victimKey))
        assertNull("Only this key's cache columns are cleared", stored.localCachePath)
        assertEquals(0L, stored.cachedSizeBytes)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun resolveExistingCachedFile_doesNotTreatKeyFallbackFilenameAsNameEvidence() = runBlocking {
        val key = "PaperKey"
        val fallbackFile = cacheFile(key, "$key.pdf", "%PDF-1.7\nkey fallback storage name".toByteArray())
        val attachment = AttachmentEntity(
            key = key,
            filename = "$key.pdf",
            contentType = "application/pdf",
            localCachePath = fallbackFile.absolutePath,
            cachedSizeBytes = fallbackFile.length()
        )
        metadataStore.putAttachment(attachment)

        val resolved = fileManager.resolveExistingCachedFile(key, attachment)

        assertNull("<KEY>.pdf is only a storage fallback, never name evidence", resolved)
        assertFalse("The key-fallback file must be invalidated", fallbackFile.exists())
    }

    @Test
    fun readerSwitchFastPath_neverReusesAWrongNameDbPointer() = runBlocking {
        val key = "SWITCH01"
        val wrongFile = cacheFile(key, "UnrelatedArticle.pdf", "%PDF-1.7\nwrong cache".toByteArray())
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_SWITCH",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = wrongFile.absolutePath,
            cachedSizeBytes = wrongFile.length(),
            lastReadPage = 3,
            totalPages = 11
        )
        metadataStore.putAttachment(attachment)

        // The reader switch used to trust `exists() && canRead()` plus an optional MD5, so this
        // readable but wrong-named file was opened as if it belonged to the attachment.
        assertNull(
            "the switch fast path must apply the same name/key cache contract",
            fileManager.resolveReusableCachedFile(attachment)
        )
        assertFalse("the wrong-named cache file is invalidated", wrongFile.exists())
        val stored = requireNotNull(metadataStore.getAttachmentByKey(key))
        assertNull(stored.localCachePath)
        assertEquals("Targeted invalidation keeps reading progress", 3, stored.lastReadPage)

        val expectedFile = cacheFile(key, "Paper.pdf", "%PDF-1.7\nright cache".toByteArray())
        metadataStore.putAttachment(
            stored.copy(
                localCachePath = expectedFile.absolutePath,
                cachedSizeBytes = expectedFile.length()
            )
        )
        val reused = fileManager.resolveReusableCachedFile(
            requireNotNull(metadataStore.getAttachmentByKey(key))
        )
        assertEquals(
            "a matching cache file must still be reusable without a network call",
            expectedFile.canonicalPath,
            reused?.canonicalPath
        )
        assertEquals(0, server.requestCount)
    }

    // ---------------------------------------------------------------------------------------
    // SAF selector: same AttachmentNameMatcher semantics as Graph, never "the only/first PDF"
    // ---------------------------------------------------------------------------------------

    @Test
    fun selectBestSafChild_wrongNamedPdfOnly_returnsNullInsteadOfArbitraryFile() {
        val attachment = pdfAttachment("SAFWRONG1", "MissingRenamedPaper.pdf")

        val selected = fileManager.selectBestSafChild(
            listOf(safEntry("saf-doc-1", "ActualPaper.pdf", sizeBytes = 500)),
            attachment
        )

        assertNull("SAF must not fall back to the only PDF when its name is unrelated", selected)
    }

    @Test
    fun selectBestSafChild_duplicateCaseOrNfcEquivalentNames_returnNullAsAmbiguous() {
        val caseDuplicate = pdfAttachment("SAFDUP001", "Paper.pdf")
        assertNull(
            "Two case-only copies must be ambiguous, not first-wins",
            fileManager.selectBestSafChild(
                listOf(safEntry("d1", "paper.pdf"), safEntry("d2", "PAPER.pdf")),
                caseDuplicate
            )
        )

        val nfcName = Normalizer.normalize("Café_Paper.pdf", Normalizer.Form.NFC)
        val nfdName = Normalizer.normalize("Café_Paper.pdf", Normalizer.Form.NFD)
        val nfcDuplicate = pdfAttachment("SAFDUP002", nfcName)
        assertNull(
            "NFC and NFD copies of the same name must be ambiguous, not first-wins",
            fileManager.selectBestSafChild(
                listOf(safEntry("d3", nfdName), safEntry("d4", nfcName)),
                nfcDuplicate
            )
        )
    }

    @Test
    fun selectBestSafChild_stemSimilarPdfOnly_isRefusedWithTheActualCandidateNames() {
        val attachment = pdfAttachment("SAFR4001", "Paper.pdf")
        val children = listOf(
            safEntry("big-unrelated", "OtherBig.pdf", sizeBytes = 900_000),
            safEntry("versioned", "Paper_v2.pdf", sizeBytes = 100)
        )

        val outcome = fileManager.selectBestSafChildOutcome(children, attachment)

        assertTrue(
            "A stem-contained name is similar, not proven; got: $outcome",
            outcome is OneDriveFileManager.SafeChildSelection.NoMatch
        )
        val refusal = outcome as OneDriveFileManager.SafeChildSelection.NoMatch
        assertEquals(AttachmentMatchFailureReason.WRONG_NAME_ONLY, refusal.reason)
        assertEquals(
            "The UI must be able to name the refused files",
            listOf("OtherBig.pdf", "Paper_v2.pdf"),
            refusal.candidateNames
        )
        assertNull(
            "SAF must never fall back to the largest/only similar PDF",
            fileManager.selectBestSafChild(children, attachment)
        )
    }

    @Test
    fun selectBestSafChild_stemEquivalentName_isStillSelected() {
        val attachment = pdfAttachment("SAFR3001", "Paper.pdf")

        val selected = fileManager.selectBestSafChild(
            listOf(
                safEntry("big-unrelated", "OtherBig.pdf", sizeBytes = 900_000),
                safEntry("format-only", "Paper .pdf", sizeBytes = 100)
            ),
            attachment
        )

        assertEquals(
            "Same suffix + equivalent stem (formatting only) remains safe to select",
            "format-only",
            selected?.docId
        )
    }

    @Test
    fun selectBestSafChild_twoStemSimilarCandidates_areNotBrokenBySize() {
        val attachment = pdfAttachment("SAFR4002", "Paper.pdf")

        val selected = fileManager.selectBestSafChild(
            listOf(
                safEntry("v1", "Paper_v1.pdf", sizeBytes = 100),
                safEntry("v2", "Paper_v2.pdf", sizeBytes = 200)
            ),
            attachment
        )

        assertNull("A larger similar file is not closer to the expected file", selected)
    }

    @Test
    fun selectBestSafChild_nfcExactName_isSelectedOverLargerUnrelatedPdf() {
        val nfcName = Normalizer.normalize("Café_Paper.pdf", Normalizer.Form.NFC)
        val nfdName = Normalizer.normalize("Café_Paper.pdf", Normalizer.Form.NFD)
        val attachment = pdfAttachment("SAFNFC01", nfcName)

        val selected = fileManager.selectBestSafChild(
            listOf(
                safEntry("big-unrelated", "OtherBig.pdf", sizeBytes = 900_000),
                safEntry("nfc-exact", nfdName, sizeBytes = 100)
            ),
            attachment
        )

        assertEquals("NFC-normalized exact name (R1) must win over a larger unrelated PDF", "nfc-exact", selected?.docId)
    }

    @Test
    fun selectBestSafChild_nonPdfHiddenAndFolderOnly_returnNull() {
        val attachment = pdfAttachment("SAFNOPDF", "Paper.pdf")

        assertNull(
            "A visible non-PDF must not be returned for a PDF attachment",
            fileManager.selectBestSafChild(
                listOf(safEntry("txt", "notes.txt", sizeBytes = 1_000_000, mimeType = "text/plain")),
                attachment
            )
        )
        assertNull(
            "A hidden .zotero cache file is not a candidate",
            fileManager.selectBestSafChild(
                listOf(safEntry("hidden", ".zotero-ft-cache", sizeBytes = 9_000_000, mimeType = "application/octet-stream")),
                attachment
            )
        )
        assertNull(
            "A directory named like the expected PDF is not a candidate",
            fileManager.selectBestSafChild(
                listOf(safEntry("dir", "Paper.pdf", sizeBytes = 0, mimeType = SAF_DIRECTORY_MIME)),
                attachment
            )
        )
    }

    @Test
    fun selectBestSafChild_andGraphSelector_agreeOnStemSimilarRefusalAndWrongNameRejection() {
        val renamingTarget = pdfAttachment("PARITY01", "Paper.pdf")
        val safChildren = listOf(
            safEntry("big-unrelated", "OtherBig.pdf", sizeBytes = 900_000),
            safEntry("versioned", "Paper_v2.pdf", sizeBytes = 100)
        )
        val safOutcome = fileManager.selectBestSafChildOutcome(safChildren, renamingTarget)
        val graphSelected = OneDriveGraphClient.selectBestChildOutcome(
            listOf(
                GraphDriveItemDto(
                    id = "big-unrelated",
                    name = "OtherBig.pdf",
                    size = 900_000,
                    file = GraphFileFacetDto(mimeType = "application/pdf")
                ),
                GraphDriveItemDto(
                    id = "versioned",
                    name = "Paper_v2.pdf",
                    size = 100,
                    file = GraphFileFacetDto(mimeType = "application/pdf")
                )
            ),
            renamingTarget
        )
        val safRefusal = safOutcome as OneDriveFileManager.SafeChildSelection.NoMatch
        val graphRefusal = graphSelected as ChildSelection.NoMatch
        assertEquals(
            AttachmentMatchFailureReason.WRONG_NAME_ONLY,
            safRefusal.reason
        )
        assertEquals(
            AttachmentMatchFailureReason.WRONG_NAME_ONLY,
            graphRefusal.reason
        )
        assertEquals(
            "Graph and SAF must expose the same candidate names",
            safRefusal.candidateNames,
            graphRefusal.candidateNames
        )
        assertNull(
            "SAF must refuse the same candidate set instead of diverging",
            fileManager.selectBestSafChild(safChildren, renamingTarget)
        )

        val wrongNameTarget = pdfAttachment("PARITY02", "MissingRenamedPaper.pdf")
        val graphWrongName = OneDriveGraphClient.selectBestChildOutcome(
            listOf(
                GraphDriveItemDto(
                    id = "wrong",
                    name = "ActualPaper.pdf",
                    size = 500,
                    file = GraphFileFacetDto(mimeType = "application/pdf")
                )
            ),
            wrongNameTarget
        )
        val graphWrongNameRefusal = graphWrongName as ChildSelection.NoMatch
        assertEquals(
            "Graph must report WRONG_NAME_ONLY for an unrelated PDF",
            AttachmentMatchFailureReason.WRONG_NAME_ONLY,
            graphWrongNameRefusal.reason
        )
        assertEquals(
            "The failure must name the actual candidate",
            listOf("ActualPaper.pdf"),
            graphWrongNameRefusal.candidateNames
        )
        assertNull(
            "SAF must refuse the same candidate set instead of diverging",
            fileManager.selectBestSafChild(
                listOf(safEntry("wrong", "ActualPaper.pdf", sizeBytes = 500)),
                wrongNameTarget
            )
        )
    }

    // ---------------------------------------------------------------------------------------

    private fun cacheFile(key: String, name: String, bytes: ByteArray): File {
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        return File(keyDir, name).apply { writeBytes(bytes) }
    }

    private fun pdfAttachment(key: String, filename: String): AttachmentEntity = AttachmentEntity(
        key = key,
        filename = filename,
        contentType = "application/pdf"
    )

    private fun safEntry(
        docId: String,
        displayName: String,
        sizeBytes: Long = 1_024L,
        mimeType: String = "application/pdf"
    ): OneDriveFileManager.SafChildEntry = OneDriveFileManager.SafChildEntry(
        docId = docId,
        displayName = displayName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        lastModified = 0L
    )

    private companion object {
        /** `DocumentsContract.Document.MIME_TYPE_DIR`; inlined to keep this a pure JVM test. */
        const val SAF_DIRECTORY_MIME = "vnd.android.document/directory"
    }
}
