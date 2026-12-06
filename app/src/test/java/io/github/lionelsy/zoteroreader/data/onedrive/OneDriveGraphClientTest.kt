package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.Normalizer
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class OneDriveGraphClientTest {

    private val strings = ResourceFileAppStrings()

    private fun wrongNamePdfMessage(vararg candidateNames: String): String =
        strings[R.string.data_onedrive_graph_match_wrong_name_pdf] +
            strings[R.string.data_onedrive_graph_match_candidates_prefix] +
            candidateNames.joinToString(
                strings[R.string.data_onedrive_graph_candidate_list_separator]
            ) +
            strings[R.string.data_onedrive_graph_match_sentence_end]

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadataStore: FakeAttachmentCacheMetadataStore
    private lateinit var authService: FakeOneDriveAuthService
    private lateinit var fileManager: OneDriveFileManager

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadataStore = FakeAttachmentCacheMetadataStore()
        authService = FakeOneDriveAuthService()
        fileManager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = authService,
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun pathSegmentEncoding_handlesChineseSpacesAndColons_whilePreservingSlashes() {
        val encodedBase = OneDrivePathEncoder.encodeRelativePath("我的文献/Zotero storage")
        assertEquals(
            "%E6%88%91%E7%9A%84%E6%96%87%E7%8C%AE/Zotero%20storage",
            encodedBase
        )

        val encodedFilename = OneDrivePathEncoder.encodeSegment("深度学习: Survey 2026_v1.pdf")
        assertEquals(
            "%E6%B7%B1%E5%BA%A6%E5%AD%A6%E4%B9%A0%3A%20Survey%202026_v1.pdf",
            encodedFilename
        )
        assertFalse(encodedFilename.contains("+"))
        assertFalse(encodedFilename.contains(":"))

        val directUrl = fileManager.graphClient.buildDirectItemUrl(
            basePath = "Zotero/storage",
            attachmentKey = "AB12CD34",
            filename = "论文: Part 1.pdf"
        )
        assertTrue(
            directUrl.endsWith(
                "/v1.0/me/drive/root:/Zotero/storage/AB12CD34/%E8%AE%BA%E6%96%87%3A%20Part%201.pdf"
            )
        )
    }

    @Test
    fun primaryDirectPathHit_downloadsViaPreSignedUrl_updatesMetadata_andCachesForNextOpen() = runBlocking {
        val pdfBytes = "%PDF-1.7\nMock paper content with Chinese/Colon filename".toByteArray()
        val downloadUrl = server.url("/download/temp-signed-blob?tempauth=secret-sig").toString()
        val attachment = AttachmentEntity(
            key = "KEY12345",
            parentItemKey = "ITEM0001",
            filename = "论文: Attention Is All You Need.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "id": "drive-item-1",
                      "name": "论文: Attention Is All You Need.pdf",
                      "size": ${pdfBytes.size},
                      "eTag": "\"etag-v1\"",
                      "@microsoft.graph.downloadUrl": "$downloadUrl"
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(pdfBytes))
        )

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue("Expected success, got: ${result.exceptionOrNull()}", result.isSuccess)
        val cachedFile = result.getOrThrow()
        assertTrue(cachedFile.exists())
        assertArrayEquals(pdfBytes, cachedFile.readBytes())

        // Verify no leftover .part files exist.
        val leftoverParts = cacheDir.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.toList()
        assertTrue("No .part files should remain", leftoverParts.isEmpty())

        // Verify Graph lookup request encoded Chinese/colon/space segments properly and sent Bearer auth.
        val lookupRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(lookupRequest)
        assertEquals(
            "/v1.0/me/drive/root:/Zotero/storage/KEY12345/%E8%AE%BA%E6%96%87%3A%20Attention%20Is%20All%20You%20Need.pdf",
            lookupRequest!!.path
        )
        assertEquals("Bearer test-access-token", lookupRequest.getHeader("Authorization"))

        // Verify pre-signed download request did NOT leak Graph Authorization header.
        val downloadRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(downloadRequest)
        assertEquals("/download/temp-signed-blob?tempauth=secret-sig", downloadRequest!!.path)
        assertNull(downloadRequest.getHeader("Authorization"))

        // Verify DB cache fields & parent item flag updated.
        val stored = metadataStore.getAttachmentByKey("KEY12345")
        assertNotNull(stored)
        assertEquals(cachedFile.absolutePath, stored!!.localCachePath)
        assertEquals("\"etag-v1\"", stored.remoteETag)
        assertEquals(pdfBytes.size.toLong(), stored.cachedSizeBytes)
        assertTrue(stored.lastOpenedAt > 0L)
        assertTrue("ITEM0001" in metadataStore.refreshedItemKeys)

        // Second call should hit local cache immediately without making any network requests.
        val countBeforeSecondCall = server.requestCount
        val secondResult = fileManager.ensureCachedAttachment(stored)
        assertTrue(secondResult.isSuccess)
        assertEquals(cachedFile.canonicalPath, secondResult.getOrThrow().canonicalPath)
        assertEquals(countBeforeSecondCall, server.requestCount)
    }

    @Test
    fun primaryPath404_fallsBackToChildren_filtersZoteroHiddenFiles_andRejectsRenamedPdf() = runBlocking {
        val pdfBytes = "%PDF-1.7\nRecovered via children fallback".toByteArray()
        val downloadUrl = server.url("/download/fallback-pdf").toString()
        val attachment = AttachmentEntity(
            key = "FALL4040",
            parentItemKey = "ITEM0002",
            filename = "MissingRenamedPaper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        // 1. Direct path -> 404
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"code":"itemNotFound"}}"""))
        // 2. /children contains huge hidden .zotero-* files and .DS_Store plus real PDF
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "value": [
                        {"id": "h1", "name": ".zotero-ft-cache", "size": 9999999, "file": {}},
                        {"id": "h2", "name": ".zotero-reader-state", "size": 8888888, "file": {}},
                        {"id": "h3", "name": ".zotero-sdt-cache", "size": 7777777, "file": {}},
                        {"id": "h4", "name": ".DS_Store", "size": 6666666, "file": {}},
                        {"id": "txt1", "name": "notes.txt", "size": 500000, "file": {}},
                        {"id": "pdf1", "name": "ActualPaper.pdf", "size": ${pdfBytes.size}, "eTag": "\"etag-pdf\"", "file": {}, "@microsoft.graph.downloadUrl": "$downloadUrl"}
                      ]
                    }
                    """.trimIndent()
                )
        )
        // 3. Binary PDF stream: must stay unconsumed because the only PDF has the wrong name.
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        val result = fileManager.ensureCachedAttachment(attachment)
        val failure = result.exceptionOrNull()
        assertTrue(
            "Renamed PDF must not be auto-selected; got success: ${result.getOrNull()}",
            failure is FileNotFoundException
        )
        // Contract §4.3: a single ActualPaper.pdf is WRONG_NAME_ONLY for MissingRenamedPaper.pdf,
        // and the message must name the refused candidate instead of hiding it.
        assertEquals(
            wrongNamePdfMessage("ActualPaper.pdf"),
            failure?.message
        )

        val req1 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1.0/me/drive/root:/Zotero/storage/FALL4040/MissingRenamedPaper.pdf", req1.path)
        val req2 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1.0/me/drive/root:/Zotero/storage/FALL4040:/children", req2.path)
        // Contract §5.2: no download request, no cache row and no .part file on a failed match.
        assertEquals(2, server.requestCount)
        assertNull(server.takeRequest(1, TimeUnit.SECONDS))
        val stored = metadataStore.getAttachmentByKey("FALL4040")
        assertNotNull(stored)
        val storedRow = requireNotNull(stored) { "attachment row FALL4040 must exist" }
        assertNull(storedRow.localCachePath)
        assertEquals(0L, storedRow.cachedSizeBytes)
        assertTrue(
            "No .part files may remain after a failed match",
            cacheDir.walkTopDown().none { it.isFile && it.name.endsWith(".part") }
        )
        // Contract §11.3: a name-match failure must surface as Failed(isNotFound = true), never
        // as a cached/offline success.
        val failedState = fileManager.downloadStates.value["FALL4040"] as? DownloadState.Failed
        assertNotNull("A failed match must publish a Failed download state", failedState)
        assertTrue("A name mismatch must be reported as not-found", failedState!!.isNotFound)
        assertEquals(failure?.message, failedState.message)
    }

    @Test
    fun primaryPath404_twoNfcIdenticalCopiesOfTheSameName_areAmbiguousAndNoCopyIsDownloaded() = runBlocking {
        val attachment = AttachmentEntity(
            key = "DUPNFC01",
            parentItemKey = "ITEM_DUP1",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "value": [
                        {"id": "copy-a", "name": "Paper.pdf", "size": 100, "file": {}},
                        {"id": "copy-b", "name": "Paper.pdf", "size": 200, "file": {}}
                      ]
                    }
                    """.trimIndent()
                )
        )
        // Queued only so an erroneous first-copy pick would visibly consume a download.
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write("%PDF-1.7\nwrong copy".toByteArray())))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertNameMatchFailedWithoutDownload(
            attachmentKey = "DUPNFC01",
            failure = result.exceptionOrNull(),
            expectedMessage = strings[R.string.data_onedrive_graph_match_ambiguous]
        )
        assertEquals("Only the direct 404 and the /children lookup may be issued", 2, server.requestCount)
        server.takeRequest(5, TimeUnit.SECONDS) // direct lookup
        server.takeRequest(5, TimeUnit.SECONDS) // /children
        assertNull("No download may follow an ambiguous match", server.takeRequest(1, TimeUnit.SECONDS))
    }

    @Test
    fun primaryPath404_caseOnlyDuplicates_areAmbiguousBecauseBothNormalizeToTheSameName() = runBlocking {
        val attachment = AttachmentEntity(
            key = "CASEDUP1",
            parentItemKey = "ITEM_DUP2",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "value": [
                        {"id": "lower-a", "name": "paper.pdf", "size": 120, "file": {}},
                        {"id": "upper-b", "name": "PAPER.pdf", "size": 340, "file": {}}
                      ]
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write("%PDF-1.7\nwrong case copy".toByteArray())))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertNameMatchFailedWithoutDownload(
            attachmentKey = "CASEDUP1",
            failure = result.exceptionOrNull(),
            expectedMessage = strings[R.string.data_onedrive_graph_match_ambiguous]
        )
        assertEquals(2, server.requestCount)
        server.takeRequest(5, TimeUnit.SECONDS) // direct lookup
        server.takeRequest(5, TimeUnit.SECONDS) // /children
        assertNull("No download may follow an ambiguous match", server.takeRequest(1, TimeUnit.SECONDS))
    }

    @Test
    fun primaryPath404_nfcAndNfdCopiesOfSameAccentedName_areAmbiguousInsteadOfPickingFirst() = runBlocking {
        val nfcName = Normalizer.normalize("Café_Paper.pdf", Normalizer.Form.NFC)
        val nfdName = Normalizer.normalize("Café_Paper.pdf", Normalizer.Form.NFD)
        val attachment = AttachmentEntity(
            key = "NPFDUP01",
            parentItemKey = "ITEM_DUP3",
            filename = nfcName,
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "value": [
                        {"id": "nfd-copy", "name": "$nfdName", "size": 110, "file": {}},
                        {"id": "nfc-copy", "name": "$nfcName", "size": 220, "file": {}}
                      ]
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write("%PDF-1.7\nwrong nfc copy".toByteArray())))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertNameMatchFailedWithoutDownload(
            attachmentKey = "NPFDUP01",
            failure = result.exceptionOrNull(),
            expectedMessage = strings[R.string.data_onedrive_graph_match_ambiguous]
        )
        assertEquals(2, server.requestCount)
        server.takeRequest(5, TimeUnit.SECONDS) // direct lookup
        server.takeRequest(5, TimeUnit.SECONDS) // /children
        assertNull("No download may follow an ambiguous match", server.takeRequest(1, TimeUnit.SECONDS))
    }

    @Test
    fun primaryPath404_onlyNonPdfFiles_reportsNonPdfOnlyAndNeverDownloadsTheLargestTextFile() = runBlocking {
        val attachment = AttachmentEntity(
            key = "NONPDF01",
            parentItemKey = "ITEM_NONPDF",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "value": [
                        {"id": "hidden-big", "name": ".zotero-ft-cache", "size": 9000000, "file": {}},
                        {"id": "txt-big", "name": "notes.txt", "size": 1000000, "file": {}},
                        {"id": "md-small", "name": "README.md", "size": 10, "file": {}}
                      ]
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write("plain text".toByteArray())))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertNameMatchFailedWithoutDownload(
            attachmentKey = "NONPDF01",
            failure = result.exceptionOrNull(),
            expectedMessage = strings[R.string.data_onedrive_graph_match_no_pdf]
        )
        assertEquals("No /content request may be issued for a non-PDF candidate", 2, server.requestCount)
        server.takeRequest(5, TimeUnit.SECONDS) // direct lookup
        server.takeRequest(5, TimeUnit.SECONDS) // /children
        assertNull("No non-PDF download may follow a refused match", server.takeRequest(1, TimeUnit.SECONDS))
    }

    @Test
    fun primaryPath404_stemContainedPdfOnly_isWrongNameOnly_namesTheCandidate_andNeverDownloads() = runBlocking {
        val attachment = AttachmentEntity(
            key = "R4SIMIL1",
            parentItemKey = "ITEM_R4",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "value": [
                        {"id": "other-big", "name": "OtherBig.pdf", "size": 900000, "file": {}},
                        {"id": "paper-v2", "name": "Paper_v2.pdf", "size": 120, "file": {}}
                      ]
                    }
                    """.trimIndent()
                )
        )
        // Queued only so an erroneous selection would visibly consume a download.
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write("%PDF-1.7\nwrong file".toByteArray())))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertNameMatchFailedWithoutDownload(
            attachmentKey = "R4SIMIL1",
            failure = result.exceptionOrNull(),
            expectedMessage = wrongNamePdfMessage("OtherBig.pdf", "Paper_v2.pdf")
        )
        assertEquals("Only the direct 404 and the /children lookup may be issued", 2, server.requestCount)
        server.takeRequest(5, TimeUnit.SECONDS) // direct lookup
        server.takeRequest(5, TimeUnit.SECONDS) // /children
        assertNull("A stem-similar PDF must never be downloaded automatically", server.takeRequest(1, TimeUnit.SECONDS))
    }

    @Test
    fun primaryPath404_stemSimilarCandidatesOfDifferentSizes_areNotTieBrokenBySize() = runBlocking {
        val attachment = AttachmentEntity(
            key = "R4SIZE01",
            parentItemKey = "ITEM_R4SIZE",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "value": [
                        {"id": "v1", "name": "Paper_v1.pdf", "size": 100, "file": {}},
                        {"id": "v2", "name": "Paper_v2.pdf", "size": 200, "file": {}}
                      ]
                    }
                    """.trimIndent()
                )
        )

        val result = fileManager.ensureCachedAttachment(attachment)
        assertNameMatchFailedWithoutDownload(
            attachmentKey = "R4SIZE01",
            failure = result.exceptionOrNull(),
            expectedMessage = wrongNamePdfMessage("Paper_v1.pdf", "Paper_v2.pdf")
        )
        assertEquals("No download may follow a refused similar-name match", 2, server.requestCount)
    }

    @Test
    fun primaryPath404_stemEquivalentName_isStillSelected() = runBlocking {
        val pdfBytes = "%PDF-1.7\nformat-only stem difference".toByteArray()
        val attachment = AttachmentEntity(
            key = "R3EQUIV1",
            parentItemKey = "ITEM_R3EQ",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "value": [
                        {"id": "other-big", "name": "OtherBig.pdf", "size": 900000, "file": {}},
                        {"id": "paper-space", "name": "Paper .pdf", "size": ${pdfBytes.size}, "file": {}}
                      ]
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue(
            "Same suffix + equivalent stem (inner space only) must remain selectable: ${result.exceptionOrNull()}",
            result.isSuccess
        )
        assertEquals("Paper .pdf", result.getOrThrow().name)
        server.takeRequest(5, TimeUnit.SECONDS) // direct 404
        server.takeRequest(5, TimeUnit.SECONDS) // /children
        val contentReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1.0/me/drive/items/paper-space/content", contentReq.path)
        assertEquals("Only direct lookup, /children and one download may be issued", 3, server.requestCount)
    }

    @Test
    fun childrenSelection_prioritizesNfcNormalizedExactName_andFallsBackToContentEndpoint() = runBlocking {
        val nfdFilename = Normalizer.normalize("Café_Paper.pdf", Normalizer.Form.NFD)
        val nfcFilename = Normalizer.normalize("Café_Paper.pdf", Normalizer.Form.NFC)
        val pdfBytes = "%PDF-1.7\nContent endpoint fallback".toByteArray()

        val attachment = AttachmentEntity(
            key = "NFCKEY01",
            filename = nfcFilename,
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        // Direct lookup 404
        server.enqueue(MockResponse().setResponseCode(404))
        // /children has NFD-encoded name without @microsoft.graph.downloadUrl plus a larger unrelated PDF
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "value": [
                        {"id": "other-big", "name": "OtherBig.pdf", "size": 900000, "file": {}},
                        {"id": "nfc-target-id", "name": "$nfdFilename", "size": ${pdfBytes.size}, "file": {}}
                      ]
                    }
                    """.trimIndent()
                )
        )
        // Fallback /me/drive/items/{id}/content
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue(result.isSuccess)
        assertEquals(nfdFilename, result.getOrThrow().name)
        assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())
        assertTrue(fileManager.downloadStates.value["NFCKEY01"] is DownloadState.Cached)

        server.takeRequest(5, TimeUnit.SECONDS) // direct
        server.takeRequest(5, TimeUnit.SECONDS) // children
        val contentReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1.0/me/drive/items/nfc-target-id/content", contentReq.path)
        assertEquals("Bearer test-access-token", contentReq.getHeader("Authorization"))
        assertEquals("NFC exact hit must trigger exactly one download", 3, server.requestCount)
    }

    @Test
    fun cancelDownload_abortsInFlightStream_andCleansUpTempPartFile() = runBlocking {
        val largePayload = ByteArray(256 * 1024) { 'P'.code.toByte() }
        val downloadUrl = server.url("/download/slow-pdf").toString()
        val attachment = AttachmentEntity(
            key = "CANCEL01",
            filename = "LargeBook.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "id": "slow-item",
                      "name": "LargeBook.pdf",
                      "size": ${largePayload.size},
                      "@microsoft.graph.downloadUrl": "$downloadUrl"
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(largePayload))
                .throttleBody(8 * 1024L, 150L, TimeUnit.MILLISECONDS)
        )

        val deferred = async {
            fileManager.ensureCachedAttachment(attachment)
        }

        // Wait until streaming has genuinely started and emitted progress > 0 bytes.
        withTimeout(5_000L) {
            fileManager.downloadStates.first { states ->
                val st = states["CANCEL01"]
                st is DownloadState.Downloading && st.bytesRead > 0L
            }
        }

        fileManager.cancelDownload("CANCEL01")

        val result = deferred.await()
        assertTrue("Expected cancelled download to fail", result.isFailure)
        assertNull(
            "Download state should be cleared after cancel",
            fileManager.downloadStates.value["CANCEL01"]
        )

        val remainingFiles = cacheDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue(
            "No .part or final files should remain after cancellation, found: $remainingFiles",
            remainingFiles.isEmpty()
        )
    }

    @Test
    fun localStorageMirror_returnsReadOnlyMirrorFileWithoutNetworkCall() = runBlocking {
        val mirrorRoot = tempFolder.newFolder("local_mirror")
        val mirrorKeyDir = File(mirrorRoot, "MIRROR01").apply { mkdirs() }
        val mirrorPdf = File(mirrorKeyDir, "Paper.pdf").apply {
            writeText("%PDF-1.7\nLocal mirrored file")
        }

        prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        val attachment = AttachmentEntity(
            key = "MIRROR01",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue(result.isSuccess)
        assertEquals(mirrorPdf.canonicalPath, result.getOrThrow().canonicalPath)
        assertEquals(0, server.requestCount)
        // Mirror files must NOT be recorded as evictable app-cache paths.
        assertNull(metadataStore.getAttachmentByKey("MIRROR01")?.localCachePath)
    }

    @Test
    fun pathTraversalInputs_areRejected() = runBlocking {
        val badAttachment = AttachmentEntity(
            key = "../etc",
            filename = "passwd",
            contentType = "application/pdf"
        )
        val result = fileManager.ensureCachedAttachment(badAttachment)
        assertTrue(result.isFailure)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun cachedFileWithMismatchedMd5_isEvictedAndRedownloadedFromOneDrive() = runBlocking {
        val staleBytes = "%PDF-1.7\nOld stale PDF content".toByteArray()
        val freshBytes = "%PDF-1.7\nFreshly updated remote PDF content".toByteArray()
        val keyDir = File(cacheDir, "MD5KEY01").apply { mkdirs() }
        val staleFile = File(keyDir, "Paper.pdf").apply { writeBytes(staleBytes) }
        val freshMd5 = OneDriveFileManager.computeFileMd5Hex(
            tempFolder.newFile("fresh_ref.pdf").apply { writeBytes(freshBytes) }
        )

        val attachment = AttachmentEntity(
            key = "MD5KEY01",
            parentItemKey = "ITEM_MD5",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = freshMd5,
            localCachePath = staleFile.absolutePath,
            cachedSizeBytes = staleBytes.size.toLong()
        )
        metadataStore.putAttachment(attachment)

        val downloadUrl = server.url("/download/fresh-pdf").toString()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "id": "drive-md5-item",
                      "name": "Paper.pdf",
                      "size": ${freshBytes.size},
                      "eTag": "\"etag-v2\"",
                      "@microsoft.graph.downloadUrl": "$downloadUrl"
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(freshBytes)))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue("Expected MD5 mismatch re-download to succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(freshBytes, result.getOrThrow().readBytes())
        assertEquals(2, server.requestCount)

        // Subsequent open matches expected MD5 and hits local cache with 0 extra network requests.
        val second = fileManager.ensureCachedAttachment(metadataStore.getAttachmentByKey("MD5KEY01")!!)
        assertTrue(second.isSuccess)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun preSignedDownloadUrl401_fallsBackToContentEndpoint_andRefreshesTokenViaAuthServiceInterface() = runBlocking {
        val pdfBytes = "%PDF-1.7\nRecovered after presigned 401 and token refresh".toByteArray()
        val expiredPreSignedUrl = server.url("/download/expired-presigned").toString()

        val customAuth = FakeOneDriveAuthService(
            tokenProvider = { Result.success("stale-token") },
            forceRefreshProvider = { Result.success("refreshed-token") }
        )
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = customAuth,
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )

        val attachment = AttachmentEntity(
            key = "PRESIGN1",
            parentItemKey = "ITEM_PS",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        // 1. Metadata lookup succeeds and returns an expired pre-signed download URL.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "id": "item-presign-id",
                      "name": "Paper.pdf",
                      "size": ${pdfBytes.size},
                      "eTag": "\"etag-ps\"",
                      "@microsoft.graph.downloadUrl": "$expiredPreSignedUrl"
                    }
                    """.trimIndent()
                )
        )
        // 2. Pre-signed URL returns 401 Unauthorized.
        server.enqueue(MockResponse().setResponseCode(401))
        // 3. Fallback /me/drive/items/{id}/content returns 401 with stale token.
        server.enqueue(MockResponse().setResponseCode(401))
        // 4. After authService.forceRefreshAccessToken(), /content retry succeeds with refreshed token.
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        val result = manager.ensureCachedAttachment(attachment)
        assertTrue("Expected fallback + token refresh success: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())
        assertEquals(1, customAuth.forceRefreshCount)

        server.takeRequest(5, TimeUnit.SECONDS) // lookup
        val preSignedReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/download/expired-presigned", preSignedReq.path)
        assertNull(preSignedReq.getHeader("Authorization"))

        val contentAttempt1 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1.0/me/drive/items/item-presign-id/content", contentAttempt1.path)
        assertEquals("Bearer stale-token", contentAttempt1.getHeader("Authorization"))

        val contentAttempt2 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1.0/me/drive/items/item-presign-id/content", contentAttempt2.path)
        assertEquals("Bearer refreshed-token", contentAttempt2.getHeader("Authorization"))
    }

    @Test
    fun download_sweepsStaleRenamedSiblingFileInsideKeyDirectory() = runBlocking {
        val keyDir = File(cacheDir, "RENAME01").apply { mkdirs() }
        val orphanedOldFile = File(keyDir, "OldName.pdf").apply { writeText("old") }
        val freshBytes = "%PDF-1.7\nRenamed PDF".toByteArray()
        val downloadUrl = server.url("/download/renamed").toString()

        // Simulate DB already having localCachePath = null after sync detected filename rename.
        val attachment = AttachmentEntity(
            key = "RENAME01",
            parentItemKey = "ITEM_REN",
            filename = "NewName.pdf",
            contentType = "application/pdf",
            localCachePath = null
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "id": "ren-id",
                      "name": "NewName.pdf",
                      "size": ${freshBytes.size},
                      "@microsoft.graph.downloadUrl": "$downloadUrl"
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(freshBytes)))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue(result.isSuccess)
        assertEquals("NewName.pdf", result.getOrThrow().name)
        assertFalse("Orphaned old renamed file must be deleted", orphanedOldFile.exists())
    }

    @Test
    fun preSignedDownloadUrl_httpPrivateOrMalformed_fallsBackToContentEndpoint() = runBlocking {
        assertTrue(
            OneDriveGraphClient.isAcceptablePreSignedDownloadUrl(
                "https://public.bn.files.1drv.com/y4mExample?tempauth=abc"
            )
        )

        val rejectedUrls = listOf(
            "http://public.bn.files.1drv.com/x",
            "https://127.0.0.1/x",
            "https://10.0.0.1/x",
            "https://host.local/x",
            "https://user:pw@host.example/x",
            "//host.example/x",
            "javascript:alert(1)",
            ""
        )

        rejectedUrls.forEachIndexed { idx, badUrl ->
            assertFalse("Expected URL to be rejected: $badUrl", OneDriveGraphClient.isAcceptablePreSignedDownloadUrl(badUrl))
            val pdfBytes = "%PDF-1.7\nFallback payload $idx".toByteArray()
            val key = "BADURL0$idx"
            val attachment = AttachmentEntity(
                key = key,
                filename = "Paper_$idx.pdf",
                contentType = "application/pdf"
            )
            metadataStore.putAttachment(attachment)

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "id": "item-bad-$idx",
                          "name": "Paper_$idx.pdf",
                          "size": ${pdfBytes.size},
                          "@microsoft.graph.downloadUrl": "$badUrl"
                        }
                        """.trimIndent()
                    )
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

            val result = fileManager.ensureCachedAttachment(attachment)
            assertTrue("Expected fallback download to succeed for $badUrl: ${result.exceptionOrNull()}", result.isSuccess)

            server.takeRequest(5, TimeUnit.SECONDS) // metadata lookup
            val downloadReq = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/v1.0/me/drive/items/item-bad-$idx/content", downloadReq.path)
            assertEquals("Bearer test-access-token", downloadReq.getHeader("Authorization"))
        }
    }

    @Test
    fun buildItemContentUrl_rejectsDotAndSlashSegments() {
        val badIds = listOf("", "   ", ".", "..", "a/b", "a\\b")
        for (badId in badIds) {
            val failed = runCatching { fileManager.graphClient.buildItemContentUrl(badId) }.isFailure
            assertTrue("Expected buildItemContentUrl to reject: '$badId'", failed)
        }
    }

    @Test
    fun graphClient_bearerHeaderNeverSentToForeignOriginOnRedirect() = runBlocking {
        val foreignServer = MockWebServer()
        foreignServer.start()
        try {
            val pdfBytes = "%PDF-1.7\nRedirected blob".toByteArray()
            val attachment = AttachmentEntity(
                key = "REDIR001",
                filename = "Redirected.pdf",
                contentType = "application/pdf"
            )
            metadataStore.putAttachment(attachment)

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"id":"redir-item-1","name":"Redirected.pdf","size":${pdfBytes.size}}""")
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", foreignServer.url("/blob/redirected.pdf").toString())
            )
            foreignServer.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(pdfBytes))
            )

            val result = fileManager.ensureCachedAttachment(attachment)
            assertTrue("Expected redirected download to succeed: ${result.exceptionOrNull()}", result.isSuccess)
            assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())

            val foreignReq = foreignServer.takeRequest(5, TimeUnit.SECONDS)!!
            assertNull(
                "Bearer Authorization header must be stripped on cross-origin redirect",
                foreignReq.getHeader("Authorization")
            )
        } finally {
            foreignServer.shutdown()
        }
    }

    @Test
    fun downloadFailure_neverLeaksPreSignedUrlSecretsInStateOrException() = runBlocking {
        val sanitizedDirect = safeDownloadFailureMessage(
            RuntimeException("Failed fetching https://dl.1drv.com/item?tempauth=SECRETSAS_777"),
            strings
        )
        assertFalse(sanitizedDirect.contains("SECRETSAS_777"))
        assertFalse(sanitizedDirect.contains("tempauth"))

        val secretUrl = server.url("/download/blob?tempauth=SECRETSAS_999").toString()
        val attachment = AttachmentEntity(
            key = "FAILKEY1",
            filename = "Fail.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "id": "fail-item-1",
                      "name": "Fail.pdf",
                      "size": 100,
                      "@microsoft.graph.downloadUrl": "$secretUrl"
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(MockResponse().setResponseCode(500).setBody("internal error"))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue(result.isFailure)
        val errMsg = result.exceptionOrNull()?.message.orEmpty()
        assertFalse(errMsg.contains("SECRETSAS_999"))
        assertFalse(errMsg.contains("tempauth"))

        val state = fileManager.downloadStates.value["FAILKEY1"] as? DownloadState.Failed
        assertNotNull(state)
        assertFalse(state!!.message.contains("SECRETSAS_999"))
        assertFalse(state.message.contains("tempauth"))
    }

    @Test
    fun unconfiguredOneDrive_ensureCachedAttachment_returnsFriendlyErrorWithoutNetworkCall() = runBlocking {
        val freshPrefs = AppPreferences.createForTesting(strings = strings)
        val realAuth = OneDriveAuthManager(
            prefs = freshPrefs,
            okHttpClient = OkHttpClient(),
            tokenEndpoint = server.url("/token").toString(),
            graphMeEndpoint = server.url("/me").toString(),
            strings = strings
        )
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = freshPrefs,
            authService = realAuth,
            okHttpClient = OkHttpClient(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )

        val attachment = AttachmentEntity(
            key = "UNCONF01",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        val result = manager.ensureCachedAttachment(attachment)
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("not_configured", err!!.oauthError)
        assertEquals(0, server.requestCount)

        val failedState = manager.downloadStates.value["UNCONF01"] as? DownloadState.Failed
        assertNotNull(failedState)
        assertTrue(failedState!!.message.contains(strings[R.string.data_onedrive_auth_one_drive_not_configured_before_download]))
    }

    // ---------------------------------------------------------------------------------------------
    // Bounded whole-file retry, Graph throttling (429/503 + Retry-After) and progress throttling
    // ---------------------------------------------------------------------------------------------

    @Test
    fun transientDownloadRetryDelayMs_classifiesTransportThrottleAndTerminalFailures() {
        // Transport-level transient failures -> fixed 1s whole-file replay delay.
        assertEquals(
            1_000L,
            OneDriveFileManager.transientDownloadRetryDelayMs(SocketTimeoutException("timed out"))
        )
        assertEquals(
            1_000L,
            OneDriveFileManager.transientDownloadRetryDelayMs(UnknownHostException("dl.1drv.com"))
        )
        assertEquals(
            1_000L,
            OneDriveFileManager.transientDownloadRetryDelayMs(IOException("unexpected end of stream"))
        )

        // Graph throttling honours the full Retry-After (default 5s, 1s floor). A 60s server wait
        // must stay 60s - it used to be clamped to MAX_THROTTLE_WAIT_SECONDS (30s), which re-sent
        // the request 30s early.
        assertEquals(5_000L, OneDriveFileManager.transientDownloadRetryDelayMs(GraphDownloadHttpException(429, null)))
        assertEquals(3_000L, OneDriveFileManager.transientDownloadRetryDelayMs(GraphDownloadHttpException(503, 3L)))
        assertEquals(60_000L, OneDriveFileManager.transientDownloadRetryDelayMs(GraphDownloadHttpException(503, 60L)))
        assertEquals(120_000L, OneDriveFileManager.transientDownloadRetryDelayMs(GraphDownloadHttpException(429, 120L)))
        // A server wait above the configured cap is NOT shortened: the retry is abandoned.
        assertNull(OneDriveFileManager.transientDownloadRetryDelayMs(GraphDownloadHttpException(503, 121L)))
        assertNull(
            OneDriveFileManager.transientDownloadRetryDelayMs(
                GraphDownloadHttpException(429, 60L),
                maxThrottleWaitSeconds = 30L
            )
        )
        assertEquals(
            30_000L,
            OneDriveFileManager.transientDownloadRetryDelayMs(
                GraphDownloadHttpException(503, 30L),
                maxThrottleWaitSeconds = 30L
            )
        )
        // Direct policy: a missing header falls back to 5s; 0/negative Retry-After is floored to
        // 1s (never "retry now"); the cap itself is floored at 1s.
        assertEquals(5_000L, OneDriveFileManager.throttleWaitMillis(null, 120L))
        assertEquals(1_000L, OneDriveFileManager.throttleWaitMillis(0L, 120L))
        assertEquals(1_000L, OneDriveFileManager.throttleWaitMillis(-5L, 120L))
        assertNull(OneDriveFileManager.throttleWaitMillis(null, 0L))

        // Everything else is terminal: no replay, surface to the user unchanged.
        val terminalFailures = listOf<Throwable>(
            GraphDownloadHttpException(500, null),
            GraphDownloadHttpException(404, null),
            PreSignedUrlExpiredException(401),
            GraphUnauthorizedException(),
            OneDriveAuthException(strings[R.string.data_onedrive_auth_one_drive_not_configured_before_download]),
            SafeDownloadException(strings[R.string.data_onedrive_file_download_failed_retry]),
            FileNotFoundException("missing"),
            DownloadCancelledException("KEY1"),
            CancellationException("cancelled"),
            RuntimeException("boom")
        )
        terminalFailures.forEach { failure ->
            assertNull(
                "Expected a terminal failure (no replay) for ${failure.javaClass.simpleName}",
                OneDriveFileManager.transientDownloadRetryDelayMs(failure)
            )
        }
    }

    @Test
    fun progressReporting_isThrottledToCoarseSteps() = runBlocking {
        val payload = ByteArray(1 shl 20) { 'T'.code.toByte() }
        val partFile = File(cacheDir, "throttle-probe.part")
        val reports = mutableListOf<Long>()
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))

        try {
            val bytes = fileManager.graphClient.downloadToPartFile(
                item = GraphDriveItemDto(id = "probe-item", name = "Probe.pdf", size = payload.size.toLong()),
                accessToken = "test-access-token",
                partFile = partFile,
                handle = ActiveDownloadHandle("PROBE01"),
                onProgress = { bytesRead, _ -> reports.add(bytesRead) }
            )
            assertEquals(payload.size.toLong(), bytes)
        } finally {
            partFile.delete()
        }

        assertEquals("First report is always 0 bytes", 0L, reports.first())
        assertEquals("Last report is the final byte count", payload.size.toLong(), reports.last())
        // The old 64 KiB / 50 ms thresholds produced ~17 reports for a 1 MiB body.
        assertTrue("Progress reports should be coalesced, got ${reports.size}", reports.size in 3..8)
    }

    @Test
    fun transientStreamDisconnect_retriesWholeFileOnceAndSucceeds() = runBlocking {
        val pdfBytes = "%PDF-1.7\nRecovered after a transient stream disconnect".toByteArray()
        val attachment = AttachmentEntity(
            key = "RETRY001",
            parentItemKey = "ITEM_RETRY",
            filename = "Flaky.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(driveItemJson("flaky-item", "Flaky.pdf", pdfBytes, "/download/flaky"))
        // 1st download attempt: the connection is dropped part-way through the response body.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(pdfBytes))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )
        // 2nd attempt (whole file again): complete body.
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue("Expected one whole-file replay to succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())
        assertEquals("lookup + 2 download attempts", 3, server.requestCount)

        val leftoverParts = cacheDir.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.toList()
        assertTrue("No .part files should remain after a successful replay: $leftoverParts", leftoverParts.isEmpty())
        assertTrue(fileManager.downloadStates.value["RETRY001"] is DownloadState.Cached)
    }

    @Test
    fun persistentDisconnect_reportsSafeFailureAndCleansPartFile() = runBlocking {
        val pdfBytes = "%PDF-1.7\nNever arrives".toByteArray()
        val attachment = AttachmentEntity(
            key = "RETRY002",
            parentItemKey = "ITEM_RETRY2",
            filename = "Never.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "id": "never-item",
                      "name": "Never.pdf",
                      "size": ${pdfBytes.size},
                      "@microsoft.graph.downloadUrl": "${server.url("/download/blob?tempauth=SECRETSAS_RETRY_555")}"
                    }
                    """.trimIndent()
                )
        )
        repeat(OneDriveFileManager.MAX_TRANSIENT_DOWNLOAD_ATTEMPTS) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(pdfBytes))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            )
        }

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue(result.isFailure)
        assertEquals(3, server.requestCount)

        val failed = fileManager.downloadStates.value["RETRY002"] as? DownloadState.Failed
        assertNotNull("A persistent disconnect must end in Failed, not hang in Downloading", failed)
        assertFalse(failed!!.message.contains("SECRETSAS_RETRY_555"))
        assertFalse(failed.message.contains("tempauth"))
        assertFalse(failed.message.contains("http://"))

        val remainingFiles = cacheDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue("No .part and no final file may remain: $remainingFiles", remainingFiles.isEmpty())
    }

    @Test
    fun graphLookup429_honoursRetryAfterAndRetriesLookupOnce() = runBlocking {
        val pdfBytes = "%PDF-1.7\nServed after a throttled lookup".toByteArray()
        val attachment = AttachmentEntity(
            key = "THROTTLE1",
            parentItemKey = "ITEM_THROTTLE",
            filename = "Throttled.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "1").setBody("""{"error":{"code":"tooManyRequests"}}"""))
        server.enqueue(driveItemJson("throttle-item", "Throttled.pdf", pdfBytes, "/download/after-throttle"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue("Expected the lookup to be retried after Retry-After: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())
        assertEquals("throttled lookup + retried lookup + download", 3, server.requestCount)
    }

    @Test
    fun graphLookup429_persisting_reportsThrottledMessageWithoutSecrets() = runBlocking {
        val attachment = AttachmentEntity(
            key = "THROTTLE2",
            parentItemKey = "ITEM_THROTTLE2",
            filename = "StillThrottled.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        repeat(1 + OneDriveFileManager.MAX_THROTTLED_RESOLVE_RETRIES) {
            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "1"))
        }

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue(result.isFailure)
        assertEquals("initial lookup + exactly one throttled replay", 2, server.requestCount)

        val failed = fileManager.downloadStates.value["THROTTLE2"] as? DownloadState.Failed
        assertNotNull(failed)
        assertEquals(strings[R.string.data_onedrive_file_resolve_throttled], failed!!.message)
        assertFalse(failed.message.contains("HTTP"))
        assertFalse(failed.message.contains("http"))
        assertFalse(result.exceptionOrNull()?.message.orEmpty().contains("HTTP 429"))
    }

    @Test
    fun graphLookup429_withRetryAfter60_isNotResentBefore60Seconds() = runTest {
        // Virtual time: the download coroutine's delay() runs on the test scheduler, so a 60s
        // Retry-After costs no wall-clock time while still being asserted exactly.
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val pdfBytes = "%PDF-1.7\nServed only after the full Retry-After".toByteArray()
        val attachment = AttachmentEntity(
            key = "THROTTLE60",
            parentItemKey = "ITEM_THROTTLE60",
            filename = "Sixty.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "60"))
        server.enqueue(driveItemJson("throttle60-item", "Sixty.pdf", pdfBytes, "/download/after-60"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        var resentBefore60s = false
        val watcher = launch {
            // One virtual millisecond before the server's deadline the lookup must not have been
            // re-sent; the old 30s clamp would have made this true at ~30s.
            delay(59_999L)
            resentBefore60s = server.requestCount > 1
        }

        val result = fileManager.ensureCachedAttachment(attachment)
        watcher.join()

        assertTrue("Expected success after the full Retry-After: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())
        assertFalse("429 lookup was re-sent before the 60s Retry-After elapsed", resentBefore60s)
        assertEquals("throttled lookup + retried lookup + download", 3, server.requestCount)
    }

    @Test
    fun graphLookup429_retryAfterAboveConfiguredCap_failsInsteadOfResendingEarly() = runTest {
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.maxThrottleWaitSeconds = 30L
        val attachment = AttachmentEntity(
            key = "THROTTLE63",
            parentItemKey = "ITEM_THROTTLE63",
            filename = "Capped.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        // Only the throttled answer is queued: any re-send would show up as requestCount == 2.
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "60"))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue(result.isFailure)
        assertEquals("Server asked for 60s but the cap is 30s: no retry, never a 30s re-send", 1, server.requestCount)
        val failed = fileManager.downloadStates.value["THROTTLE63"] as? DownloadState.Failed
        assertNotNull(failed)
        assertEquals(strings[R.string.data_onedrive_file_resolve_throttled], failed!!.message)
    }

    @Test
    fun download503_withRetryAfter60_isNotRetriedBefore60Seconds() = runTest {
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val pdfBytes = "%PDF-1.7\nDownload served after the full Retry-After".toByteArray()
        val attachment = AttachmentEntity(
            key = "THROTTLE62",
            parentItemKey = "ITEM_THROTTLE62",
            filename = "SixtyTwo.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(driveItemJson("throttle62-item", "SixtyTwo.pdf", pdfBytes, "/download/after-503"))
        server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "60"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        var retriedBefore60s = false
        val watcher = launch {
            delay(59_999L)
            // requestCount == 2 means lookup + first download attempt; a replay would be the 3rd.
            retriedBefore60s = server.requestCount > 2
        }

        val result = fileManager.ensureCachedAttachment(attachment)
        watcher.join()

        assertTrue("Expected success after the full Retry-After: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())
        assertFalse("503 download was replayed before the 60s Retry-After elapsed", retriedBefore60s)
        assertEquals("lookup + throttled download + replayed download", 3, server.requestCount)
    }

    @Test
    fun graphLookup503_withRetryAfter60_isNotResentBefore60Seconds() = runTest {
        // 503 is the second Graph throttling status; this pins the lookup path for it just like
        // the 429 test above. A clamp back to 30s would make requestCount > 1 at 59,999 ms.
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val pdfBytes = "%PDF-1.7\nServed only after the full 503 lookup Retry-After".toByteArray()
        val attachment = AttachmentEntity(
            key = "THROTTLE65",
            parentItemKey = "ITEM_THROTTLE65",
            filename = "SixtyFive.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "60"))
        server.enqueue(driveItemJson("throttle65-item", "SixtyFive.pdf", pdfBytes, "/download/after-503-lookup"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        var resentBefore60s = false
        val watcher = launch {
            delay(59_999L)
            // requestCount == 1 means only the throttled lookup has been sent.
            resentBefore60s = server.requestCount > 1
        }

        val result = fileManager.ensureCachedAttachment(attachment)
        watcher.join()

        assertTrue("Expected success after the full 503 Retry-After: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())
        assertFalse("503 lookup was re-sent before the 60s Retry-After elapsed", resentBefore60s)
        assertEquals("throttled lookup + retried lookup + download", 3, server.requestCount)
    }

    @Test
    fun download429_withRetryAfter60_isNotRetriedBefore60Seconds() = runTest {
        // The retry loop must honour Retry-After for download 429 as well, not only 503.
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val pdfBytes = "%PDF-1.7\nDownload served after the full 429 Retry-After".toByteArray()
        val attachment = AttachmentEntity(
            key = "THROTTLE64",
            parentItemKey = "ITEM_THROTTLE64",
            filename = "SixtyFour.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(driveItemJson("throttle64-item", "SixtyFour.pdf", pdfBytes, "/download/after-429"))
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "60"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        var retriedBefore60s = false
        val watcher = launch {
            delay(59_999L)
            // requestCount == 2 means lookup + first (throttled) download attempt.
            retriedBefore60s = server.requestCount > 2
        }

        val result = fileManager.ensureCachedAttachment(attachment)
        watcher.join()

        assertTrue("Expected success after the full 429 Retry-After: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())
        assertFalse("429 download was replayed before the 60s Retry-After elapsed", retriedBefore60s)
        assertEquals("lookup + throttled download + replayed download", 3, server.requestCount)
    }

    @Test
    fun graphLookup429_waitIsCancellableBeforeRetryAfterElapses() = runTest {
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val attachment = AttachmentEntity(
            key = "THROTTLE61",
            parentItemKey = "ITEM_THROTTLE61",
            filename = "CancelWhileWaiting.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "60"))

        val pending = async { fileManager.ensureCachedAttachment(attachment) }
        advanceTimeBy(5_000L)
        assertEquals(1, server.requestCount)

        fileManager.cancelDownload("THROTTLE61")
        advanceUntilIdle()

        val result = pending.await()
        assertTrue(result.isFailure)
        assertTrue(
            "Expected DownloadCancelledException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is DownloadCancelledException
        )
        assertEquals("No request may be sent after the wait was cancelled", 1, server.requestCount)
        val virtualNowMs = testScheduler.currentTime
        assertTrue(
            "Cancellation must not wait out the full Retry-After (virtual now=${virtualNowMs}ms)",
            virtualNowMs < 60_000L
        )
        assertNull("Cancelled download must leave no Downloading/Failed state", fileManager.downloadStates.value["THROTTLE61"])
    }

    @Test
    fun parseRetryAfterSeconds_acceptsIntegerSecondsOnly() {
        assertEquals(1L, OneDriveGraphClient.parseRetryAfterSeconds("1"))
        assertEquals(30L, OneDriveGraphClient.parseRetryAfterSeconds(" 30 "))
        // HTTP-date form is deliberately not parsed (device-clock independent): fall back to default.
        assertNull(OneDriveGraphClient.parseRetryAfterSeconds("Wed, 21 Oct 2015 07:28:00 GMT"))
        assertNull(OneDriveGraphClient.parseRetryAfterSeconds(null))
        assertNull(OneDriveGraphClient.parseRetryAfterSeconds(""))
        assertNull(OneDriveGraphClient.parseRetryAfterSeconds("-5"))
        assertEquals(0L, OneDriveGraphClient.parseRetryAfterSeconds("0"))
    }

    // ---------------------------------------------------------------------------------------
    // Read-only guard: only GET may leave through the OneDrive Graph client
    // ---------------------------------------------------------------------------------------

    /** Runs [block], which must fail with the read-only refusal; returns the refusal message. */
    private fun assertBlockedByReadOnlyGuard(method: String, block: () -> Unit): String {
        try {
            block()
            fail("Expected the read-only guard to block $method")
        } catch (blocked: IOException) {
            assertTrue(
                "$method must be refused by the read-only guard, got: $blocked",
                blocked.message.orEmpty().contains("read-only", ignoreCase = true)
            )
            assertTrue("the refusal names the method", blocked.message.orEmpty().contains(method))
            return blocked.message.orEmpty()
        }
        throw AssertionError("unreachable")
    }

    @Test
    fun graphClient_blocksEveryNonGetRequestBeforeItReachesTheNetwork() {
        val graphUrl = server.url("/v1.0/me/drive/root:/Zotero/storage/KEY12345").toString()
        val graphHttpClient = fileManager.graphClient.graphHttpClient

        for (method in listOf("POST", "PUT", "PATCH", "DELETE", "HEAD")) {
            val body = if (method == "DELETE" || method == "HEAD") {
                null
            } else {
                "{}".toRequestBody("application/json".toMediaType())
            }
            val request = Request.Builder().url(graphUrl).method(method, body).build()
            assertBlockedByReadOnlyGuard(method) {
                graphHttpClient.newCall(request).execute().use { }
            }
        }
        assertEquals("a refused request never reaches the wire", 0, server.requestCount)

        // GET is what the client is for, and it is unaffected.
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"item-1"}"""))
        graphHttpClient.newCall(Request.Builder().url(graphUrl).get().build()).execute().use { response ->
            assertEquals(200, response.code)
        }
        assertEquals(1, server.requestCount)
        assertEquals("GET", server.takeRequest(5, TimeUnit.SECONDS)!!.method)
    }

    @Test
    fun graphClient_blocksNonGetToGraphMicrosoftComItself() {
        // The production base URL on a client that cannot open a socket: if the guard were missing
        // the failure would be the socket error, not the read-only refusal.
        val productionClient = OneDriveGraphClient(okHttpClient = offlineClient(), strings = strings)
        assertEquals("https://graph.microsoft.com/v1.0/", productionClient.v1BaseUrl)

        assertBlockedByReadOnlyGuard("DELETE") {
            productionClient.graphHttpClient
                .newCall(
                    Request.Builder()
                        .url("https://graph.microsoft.com/v1.0/me/drive/items/abc")
                        .delete()
                        .build()
                )
                .execute()
                .use { }
        }
    }

    @Test
    fun graphClient_refusalCarriesTheMethodOnly_neverThePreSignedUrl() {
        val client = OneDriveGraphClient(okHttpClient = offlineClient(), strings = strings)
        val secretUrl = "https://public.bn.files.1drv.com/y4mSecretPath?tempauth=SECRETSAS_123"

        val refusal = assertBlockedByReadOnlyGuard("PUT") {
            client.graphHttpClient
                .newCall(
                    Request.Builder()
                        .url(secretUrl)
                        .put("x".toRequestBody())
                        .build()
                )
                .execute()
                .use { }
        }
        // A pre-signed URL is a credential in itself; the refusal carries the method only.
        assertFalse(refusal.contains("SECRETSAS_123"))
        assertFalse(refusal.contains("tempauth"))
        assertFalse(refusal.contains("y4mSecretPath"))
        assertFalse(refusal.contains("1drv.com"))
    }

    @Test
    fun graphClient_guardAlsoSitsInFrontOfTheWire_soALaterInterceptorCannotTurnAGetIntoAMutation() {
        // An interceptor registered after the client was built runs behind the application-layer
        // guard. The network-layer guard still refuses what it produces.
        val smuggler = fileManager.graphClient.graphHttpClient.newBuilder()
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().delete().build())
            }
            .build()

        assertBlockedByReadOnlyGuard("DELETE") {
            smuggler
                .newCall(Request.Builder().url(server.url("/v1.0/me/drive")).get().build())
                .execute()
                .use { }
        }
        assertEquals("the network-layer guard stopped it before the wire", 0, server.requestCount)
    }

    @Test
    fun readOnlyGuard_leavesPreSignedDownloadsUntouched() = runBlocking {
        val pdfBytes = "%PDF-1.7\nPre-signed payload".toByteArray()
        val attachment = AttachmentEntity(
            key = "PRESIGN1",
            filename = "Pre-signed.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(driveItemJson("presign-item", "Pre-signed.pdf", pdfBytes, "/download/presigned?tempauth=presigned-sig"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        val result = fileManager.ensureCachedAttachment(attachment)
        assertTrue("Expected the pre-signed download to succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())

        val lookup = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", lookup.method)
        assertEquals("Bearer test-access-token", lookup.getHeader("Authorization"))
        // The pre-signed download is a plain GET without the Graph Bearer header, exactly as before.
        val download = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", download.method)
        assertEquals("/download/presigned?tempauth=presigned-sig", download.path)
        assertNull(download.getHeader("Authorization"))
    }

    @Test
    fun readOnlyGuard_leavesTheCrossOriginRedirectOfContentUntouched() = runBlocking {
        // Production shape of a download: GET /content on Graph -> 302 -> a pre-signed URL on a CDN.
        val foreignServer = MockWebServer()
        foreignServer.start()
        try {
            val pdfBytes = "%PDF-1.7\nRedirected blob".toByteArray()
            val attachment = AttachmentEntity(
                key = "REDIR002",
                filename = "Redirected.pdf",
                contentType = "application/pdf"
            )
            metadataStore.putAttachment(attachment)

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"id":"redir-item-2","name":"Redirected.pdf","size":${pdfBytes.size}}""")
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", foreignServer.url("/blob/redirected.pdf").toString())
            )
            foreignServer.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(pdfBytes))
            )

            val result = fileManager.ensureCachedAttachment(attachment)
            assertTrue("Expected the redirected download to succeed: ${result.exceptionOrNull()}", result.isSuccess)
            assertArrayEquals(pdfBytes, result.getOrThrow().readBytes())

            val lookup = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("GET", lookup.method)
            val content = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("GET", content.method)
            assertEquals("/v1.0/me/drive/items/redir-item-2/content", content.path)
            // The redirect target is another origin and still a GET: untouched by the guard.
            val foreignReq = foreignServer.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("GET", foreignReq.method)
            assertNull(foreignReq.getHeader("Authorization"))

            // The guard is about the method, not the host: that origin gets no mutation through.
            assertBlockedByReadOnlyGuard("PUT") {
                fileManager.graphClient.graphHttpClient
                    .newCall(
                        Request.Builder()
                            .url(foreignServer.url("/blob/redirected.pdf"))
                            .put("x".toRequestBody())
                            .build()
                    )
                    .execute()
                    .use { }
            }
            assertEquals(1, foreignServer.requestCount)
        } finally {
            foreignServer.shutdown()
        }
    }

    /** An OkHttp client that cannot open a socket: a guard that fails shows up as the wrong failure. */
    private fun offlineClient(): OkHttpClient = OkHttpClient.Builder()
        .callTimeout(5, TimeUnit.SECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                throw UnknownHostException("network access is disabled in this test")
        })
        .build()

    @Test
    fun onedriveCallSitesAreAllGet_andBothGraphClientsCarryTheGuard() {
        fun source(relativePath: String): String {
            val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
            assertTrue("missing source file: ${file.absolutePath}", file.exists())
            return file.readText().replace("\r\n", "\n")
        }

        fun blockBetween(text: String, startMarker: String, endMarker: String): String {
            val start = text.indexOf(startMarker)
            assertTrue("missing source marker: $startMarker", start >= 0)
            val end = text.indexOf(endMarker, start + startMarker.length)
            assertTrue("missing end marker after $startMarker: $endMarker", end > start)
            return text.substring(start, end)
        }

        val graphClient = source("data/onedrive/OneDriveGraphClient.kt")
        val authManager = source("data/onedrive/OneDriveAuthManager.kt")

        // The Graph client has three call sites (direct lookup, /children, download), all GET.
        assertEquals(3, Regex("""\.get\(\)""").findAll(graphClient).count())
        for (verb in listOf("post", "put", "patch", "head")) {
            assertFalse(
                "OneDriveGraphClient must not build a $verb request",
                Regex("""\.$verb\(""").containsMatchIn(graphClient)
            )
        }
        // The only `.delete()` is the cancelled download's temporary file, not an HTTP method.
        assertEquals(
            "only the download handle may call delete(), and only on its file",
            listOf("file.delete()"),
            Regex("""\b[A-Za-z_]+\.delete\(\)""").findAll(graphClient).map { it.value }.toList()
        )

        // In the auth manager the single POST is the /token request; the Graph /me call is a GET.
        val tokenRequest = blockBetween(
            authManager,
            "private fun executeTokenRequest(",
            "private fun fetchUserProfile("
        )
        val profileRequest = blockBetween(
            authManager,
            "private fun fetchUserProfile(",
            "private sealed interface PkceConsumptionResult"
        )
        assertEquals(1, Regex("""\.post\(""").findAll(authManager).count())
        assertTrue(".post( belongs to the /token request only", tokenRequest.contains(".post(formBody)"))
        assertEquals(1, Regex("""\.get\(\)""").findAll(authManager).count())
        assertTrue("the /me request is a GET", profileRequest.contains(".get()"))

        // Both Graph clients are wired with the guard on the application and the network layer…
        listOf(
            "internal val graphHttpClient: OkHttpClient = okHttpClient.newBuilder()" to graphClient,
            "internal val graphMeHttpClient: OkHttpClient = okHttpClient.newBuilder()" to authManager
        ).forEach { (marker, text) ->
            val builder = blockBetween(text, marker, ".build()")
            assertTrue("$marker: application-layer guard", builder.contains(".addInterceptor(GraphReadOnlyInterceptor())"))
            assertTrue("$marker: network-layer guard", builder.contains(".addNetworkInterceptor(GraphReadOnlyInterceptor())"))
        }
        // …while the token client keeps the POST it exists for.
        val tokenClient = blockBetween(
            authManager,
            "internal val tokenHttpClient: OkHttpClient = okHttpClient.newBuilder()",
            ".build()"
        )
        assertFalse(tokenClient.contains("GraphReadOnlyInterceptor"))
    }

    /**
     * Contract §11.3: a "must fail" match case has to prove four things, not just `isFailure`:
     * no wrong file was returned, no download/cache row was created, no `.part` was left behind,
     * and the published state is `Failed(isNotFound = true)` with the reason-specific message.
     * Callers still assert the exact request count for their own fixture.
     */
    private suspend fun assertNameMatchFailedWithoutDownload(
        attachmentKey: String,
        failure: Throwable?,
        expectedMessage: String
    ) {
        assertTrue(
            "Expected a not-found failure instead of a selected file; got: $failure",
            failure is FileNotFoundException
        )
        assertEquals(expectedMessage, failure?.message)

        val state = fileManager.downloadStates.value[attachmentKey] as? DownloadState.Failed
        assertNotNull("A failed match must publish a Failed download state", state)
        assertTrue("A name-match failure must be reported as not-found", state!!.isNotFound)
        assertEquals(expectedMessage, state.message)

        val row = requireNotNull(metadataStore.getAttachmentByKey(attachmentKey)) {
            "attachment row $attachmentKey must exist"
        }
        assertNull("A failed match must not record a local cache path", row.localCachePath)
        assertEquals("A failed match must not record cached bytes", 0L, row.cachedSizeBytes)
        assertTrue(
            "No .part files may remain after a failed match",
            cacheDir.walkTopDown().none { it.isFile && it.name.endsWith(".part") }
        )
    }

    private fun driveItemJson(id: String, name: String, content: ByteArray, downloadPath: String): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            """
            {
              "id": "$id",
              "name": "$name",
              "size": ${content.size},
              "@microsoft.graph.downloadUrl": "${server.url(downloadPath)}"
            }
            """.trimIndent()
        )
}
