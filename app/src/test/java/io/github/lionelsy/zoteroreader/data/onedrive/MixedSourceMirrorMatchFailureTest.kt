package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Mixed-source resolution: a local folder and OneDrive are both configured, and the local folder
 * refuses the match (for example `WRONG_NAME_ONLY` with the actual candidates). The OneDrive
 * attempt may still succeed; when it fails, the user must still see why the local folder was
 * refused instead of a generic OneDrive error, and the typed local-mirror failure must survive.
 */
class MixedSourceMirrorMatchFailureTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private var folderIndex = 0

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private data class Scenario(
        val strings: AppStrings,
        val manager: OneDriveFileManager,
        val prefs: AppPreferences,
        val metadata: FakeAttachmentCacheMetadataStore
    )

    private fun languages(): List<Pair<String, AppStrings>> = listOf(
        "chinese" to ResourceFileAppStrings(),
        "english" to EnglishTestStrings()
    )

    private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private fun newCacheDir(): File {
        val index = folderIndex
        folderIndex += 1
        return tempFolder.newFolder("pdf_cache_$index")
    }

    private fun newScenario(
        strings: AppStrings,
        okHttpClient: OkHttpClient = defaultClient()
    ): Scenario {
        val cacheDir = newCacheDir()
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = "content://test/tree/root"
            oneDriveBasePath = "Zotero/storage"
        }
        val metadata = FakeAttachmentCacheMetadataStore()
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = okHttpClient,
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
        return Scenario(strings, manager, prefs, metadata)
    }

    private fun installLocalMirrorMatchFailure(
        scenario: Scenario,
        onSelect: () -> Unit = {}
    ): LocalMirrorMatchException {
        val exception = LocalMirrorMatchException(
            reason = AttachmentMatchFailureReason.WRONG_NAME_ONLY,
            candidateNames = listOf("Paper_v2.pdf"),
            isPdf = true,
            strings = scenario.strings
        )
        scenario.manager.safDocumentAccess = object : SafMirrorDocumentAccess {
            override suspend fun selectDocument(
                safeKey: String,
                attachment: AttachmentEntity,
                treeUriString: String,
                operation: ActiveOperation?
            ): SafMirrorDocument? {
                onSelect()
                throw exception
            }

            override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream =
                error("openStream must not be called when the local folder refuses the match")
        }
        return exception
    }

    private fun attachment(
        key: String,
        filename: String = "Paper.pdf",
        cachedSizeBytes: Long = 0L
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM0001",
        filename = filename,
        contentType = "application/pdf",
        cachedSizeBytes = cachedSizeBytes
    )

    private fun expectedMatchMessage(strings: AppStrings): String =
        OneDriveGraphClient.matchFailureMessage(
            reason = AttachmentMatchFailureReason.WRONG_NAME_ONLY,
            isPdf = true,
            candidateNames = listOf("Paper_v2.pdf"),
            strings = strings
        )

    private fun assertLocalMirrorMatchFailurePreserved(
        scenario: Scenario,
        key: String,
        result: Result<File>,
        expectedMessage: String
    ) {
        val failure = result.exceptionOrNull()
        assertTrue(
            "Expected LocalMirrorMatchException, got: $failure",
            failure is LocalMirrorMatchException
        )
        val localFailure = failure as LocalMirrorMatchException
        assertEquals(AttachmentMatchFailureReason.WRONG_NAME_ONLY, localFailure.reason)
        assertEquals(listOf("Paper_v2.pdf"), localFailure.candidateNames)
        assertTrue("isPdf must be preserved", localFailure.isPdf)
        assertEquals(expectedMessage, localFailure.message)
        assertTrue(
            "the candidate name must stay in the failure message",
            localFailure.message.orEmpty().contains("Paper_v2.pdf")
        )

        val state = scenario.manager.downloadStates.value[key]
        assertTrue("Expected DownloadState.Failed, got: $state", state is DownloadState.Failed)
        val failed = state as DownloadState.Failed
        assertEquals(key, failed.attachmentKey)
        assertEquals(expectedMessage, failed.message)
        assertTrue(
            "the candidate name must stay in the failed state message",
            failed.message.contains("Paper_v2.pdf")
        )
    }

    @Test
    fun graph404_preservesTheLocalMirrorMatchFailureInChinese() = runBlocking {
        val scenario = newScenario(ResourceFileAppStrings())
        var selects = 0
        installLocalMirrorMatchFailure(scenario) { selects++ }
        val key = "MIX404A1"
        val attachment = attachment(key)
        scenario.metadata.putAttachment(attachment)
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))

        val result = scenario.manager.ensureCachedAttachment(attachment)

        assertLocalMirrorMatchFailurePreserved(
            scenario = scenario,
            key = key,
            result = result,
            expectedMessage = expectedMatchMessage(scenario.strings)
        )
        val failed = scenario.manager.downloadStates.value[key] as DownloadState.Failed
        assertTrue("A Graph 404 keeps the OneDrive failure's isNotFound flag", failed.isNotFound)
        assertEquals("The local folder must be consulted first", 1, selects)
        assertEquals(
            "Direct lookup and the /children fallback must both reach Graph",
            2,
            server.requestCount
        )
        val firstRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(firstRequest)
        assertTrue(
            "the request must target the configured OneDrive path, got ${firstRequest!!.path}",
            firstRequest.path.orEmpty().startsWith("/v1.0/me/drive/root:/Zotero/storage/$key/")
        )
    }

    @Test
    fun graph500_preservesTheLocalMirrorMatchFailureInEnglish() = runBlocking {
        val scenario = newScenario(EnglishTestStrings())
        installLocalMirrorMatchFailure(scenario)
        val key = "MIX500EN"
        val attachment = attachment(key)
        scenario.metadata.putAttachment(attachment)
        server.enqueue(MockResponse().setResponseCode(500).setBody("internal error"))

        val result = scenario.manager.ensureCachedAttachmentForReader(attachment)

        assertLocalMirrorMatchFailurePreserved(
            scenario = scenario,
            key = key,
            result = result,
            expectedMessage = expectedMatchMessage(scenario.strings)
        )
        val failed = scenario.manager.downloadStates.value[key] as DownloadState.Failed
        assertFalse("A 500 is not a not-found outcome", failed.isNotFound)
        assertEquals("Only the direct lookup may be attempted", 1, server.requestCount)
        val request = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(request)
        assertTrue(
            "the request must target the configured OneDrive path, got ${request!!.path}",
            request.path.orEmpty().startsWith("/v1.0/me/drive/root:/Zotero/storage/$key/")
        )
    }

    @Test
    fun graphNetworkFailure_preservesTheLocalMirrorMatchFailureInBothLanguages() {
        for ((language, strings) in languages()) {
            val dnsCalls = AtomicInteger()
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        dnsCalls.incrementAndGet()
                        throw UnknownHostException("network access is disabled in this test")
                    }
                })
                .build()
            val scenario = newScenario(strings, client)
            installLocalMirrorMatchFailure(scenario)
            val key = "MIXNET01"
            val attachment = attachment(key)
            scenario.metadata.putAttachment(attachment)

            val result = runBlocking { scenario.manager.ensureCachedAttachment(attachment) }

            assertLocalMirrorMatchFailurePreserved(
                scenario = scenario,
                key = key,
                result = result,
                expectedMessage = expectedMatchMessage(strings)
            )
            val failed = scenario.manager.downloadStates.value[key] as DownloadState.Failed
            assertFalse("A network failure is not a not-found outcome", failed.isNotFound)
            assertTrue("$language: OneDrive resolution must be attempted", dnsCalls.get() > 0)
        }
    }

    @Test
    fun oneDriveSuccess_stillDownloadsAndCachesDespiteTheLocalMirrorMatchFailure() = runBlocking {
        val scenario = newScenario(ResourceFileAppStrings())
        var selects = 0
        installLocalMirrorMatchFailure(scenario) { selects++ }
        val key = "MIXOK001"
        val attachment = attachment(key)
        scenario.metadata.putAttachment(attachment)
        val pdfBytes = "%PDF-1.7\nOneDrive copy wins when it succeeds".toByteArray()
        val downloadUrl = server.url("/download/mix-ok").toString()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "mix-ok-item",
                  "name": "Paper.pdf",
                  "size": ${pdfBytes.size},
                  "eTag": "\"etag-mix-ok\"",
                  "@microsoft.graph.downloadUrl": "$downloadUrl"
                }
                """.trimIndent()
            )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        val result = scenario.manager.ensureCachedAttachment(attachment)

        assertTrue("Expected download success, got: ${result.exceptionOrNull()}", result.isSuccess)
        val cachedFile = result.getOrThrow()
        assertArrayEquals(pdfBytes, cachedFile.readBytes())
        val state = scenario.manager.downloadStates.value[key]
        assertTrue("Expected DownloadState.Cached, got: $state", state is DownloadState.Cached)
        val cachedState = state as DownloadState.Cached
        assertEquals(cachedFile.absolutePath, cachedState.localFile.absolutePath)
        assertEquals(pdfBytes.size.toLong(), cachedState.sizeBytes)
        assertEquals(1, selects)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun prefetchBudgetSkip_winsOverTheLocalMirrorMatchFailure() = runBlocking {
        val scenario = newScenario(ResourceFileAppStrings())
        installLocalMirrorMatchFailure(scenario)
        val key = "MIXBUD01"
        val attachment = attachment(key)
        scenario.metadata.putAttachment(attachment)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "mix-budget-item",
                  "name": "Paper.pdf",
                  "size": 2048,
                  "file": {}
                }
                """.trimIndent()
            )
        )

        val result = scenario.manager.ensureCachedForPrefetch(
            attachment = attachment,
            protectedAttachmentKeys = emptySet(),
            prefetchBudget = 0L
        )

        val failure = result.exceptionOrNull()
        assertTrue(
            "A prefetch budget skip is a control-flow exception, got: $failure",
            failure is PrefetchBudgetExceededException
        )
        assertFalse(failure is LocalMirrorMatchException)
        assertEquals("zero balance must win before any metadata request", 0, server.requestCount)
    }

    @Test
    fun localMirrorMatchExceptionMessageNamesItsCandidatesInBothLanguages() {
        for ((language, strings) in languages()) {
            val exception = LocalMirrorMatchException(
                reason = AttachmentMatchFailureReason.WRONG_NAME_ONLY,
                candidateNames = listOf("Paper_v2.pdf"),
                isPdf = true,
                strings = strings
            )
            val expected = expectedMatchMessage(strings)
            assertEquals(
                "$language: the exception message must name the candidates",
                expected,
                exception.message
            )
            assertTrue(
                "$language: the candidate must stay visible in the exception message",
                exception.message.orEmpty().contains("Paper_v2.pdf")
            )
        }
    }
}
