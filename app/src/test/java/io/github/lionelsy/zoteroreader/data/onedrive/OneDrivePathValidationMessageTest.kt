package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * User-facing path validation failures from the OneDrive client. The internal English validation
 * strings (`Invalid filename segment`, `Invalid attachment key for path addressing`, ...) must
 * never reach the snackbar or the inline `DownloadState.Failed` detail; every validation reason
 * has its own localized Chinese and English resource, and invalid input is rejected before any
 * Graph request is made.
 */
class OneDrivePathValidationMessageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private var folderIndex = 0

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // Validation failures must not reach the network. A queued response keeps a regression
        // from hanging on an empty MockWebServer queue, while requestCount still fails the test.
        repeat(16) {
            server.enqueue(MockResponse().setResponseCode(500).setBody("validation failures must not reach Graph"))
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun languages(): List<Pair<String, AppStrings>> = listOf(
        "chinese" to ResourceFileAppStrings(),
        "english" to EnglishTestStrings()
    )

    private fun newCacheDir(): File {
        val index = folderIndex
        folderIndex += 1
        return tempFolder.newFolder("pdf_cache_$index")
    }

    private fun newManager(
        strings: AppStrings,
        basePath: String = "Zotero/storage",
        metadataStore: FakeAttachmentCacheMetadataStore = FakeAttachmentCacheMetadataStore()
    ): OneDriveFileManager {
        val cacheDir = newCacheDir()
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = basePath
        }
        return OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
    }

    private fun assertFailedWithLocalizedMessage(
        language: String,
        case: String,
        manager: OneDriveFileManager,
        attachmentKey: String,
        result: Result<File>,
        expected: String,
        forbidden: List<String>,
        expectedSettingsFix: Boolean = false
    ) {
        val failure = result.exceptionOrNull()
        assertNotNull("$language $case: expected a failure", failure)
        assertEquals("$language $case: failure message", expected, failure!!.message)
        val safeFailure = failure as? SafeDownloadException
        assertTrue(
            "$language $case: expected a sanitized download failure, got ${failure?.javaClass?.name}",
            safeFailure != null
        )
        assertEquals(
            "$language $case: OneDrive base-path settings fact",
            expectedSettingsFix,
            safeFailure?.requiresOneDrivePathSettings
        )
        val state = manager.downloadStates.value[attachmentKey]
        assertTrue("$language $case: expected DownloadState.Failed, got $state", state is DownloadState.Failed)
        val failed = state as DownloadState.Failed
        assertEquals("$language $case: Failed state message", expected, failed.message)
        forbidden.forEach { internalMessage ->
            assertFalse(
                "$language $case: failure message leaked internal text: $internalMessage",
                failure.message.orEmpty().contains(internalMessage)
            )
            assertFalse(
                "$language $case: Failed state message leaked internal text: $internalMessage",
                failed.message.contains(internalMessage)
            )
        }
    }

    @Test
    fun invalidFilenameReportsLocalizedMessageWithoutNetwork() = runBlocking {
        for ((language, strings) in languages()) {
            for (filename in listOf("Bad/Name.pdf", "Bad\\Name.pdf")) {
                val key = "BADFILE1"
                val attachment = AttachmentEntity(
                    key = key,
                    parentItemKey = "ITEM0001",
                    filename = filename,
                    contentType = "application/pdf"
                )
                val store = FakeAttachmentCacheMetadataStore().apply { putAttachment(attachment) }
                val manager = newManager(strings, metadataStore = store)

                val result = manager.ensureCachedAttachment(attachment)

                assertFailedWithLocalizedMessage(
                    language = language,
                    case = "filename=$filename",
                    manager = manager,
                    attachmentKey = key,
                    result = result,
                    expected = strings[R.string.data_onedrive_graph_invalid_filename],
                    forbidden = listOf("Invalid filename segment")
                )
            }
        }
        assertEquals("Invalid names must be rejected before any Graph request", 0, server.requestCount)
    }

    @Test
    fun invalidBasePathReportsLocalizedMessageForDirectAndChildrenLookupWithoutNetwork() = runBlocking {
        val cases = listOf(
            Triple(
                "Zotero\\storage",
                R.string.data_onedrive_graph_invalid_path_characters,
                "Invalid characters in OneDrive path"
            ),
            Triple(
                "Zotero/../escape",
                R.string.data_onedrive_graph_path_traversal_segment,
                "Path traversal segment is not allowed"
            )
        )
        for ((language, strings) in languages()) {
            for ((basePath, expectedResource, forbidden) in cases) {
                // A non-empty filename reaches buildDirectItemUrl; an empty filename reaches
                // buildChildrenUrl. Both catches must localize the invalid base path.
                for (filename in listOf("Paper.pdf", "")) {
                    val key = "BADPATH1"
                    val attachment = AttachmentEntity(
                        key = key,
                        parentItemKey = "ITEM0001",
                        filename = filename,
                        contentType = "application/pdf"
                    )
                    val store = FakeAttachmentCacheMetadataStore().apply { putAttachment(attachment) }
                    val manager = newManager(strings, basePath = basePath, metadataStore = store)

                    val result = manager.ensureCachedAttachment(attachment)

                    assertFailedWithLocalizedMessage(
                        language = language,
                        case = "basePath=$basePath filename='$filename'",
                        manager = manager,
                        attachmentKey = key,
                        result = result,
                        expected = strings[expectedResource],
                        forbidden = listOf(forbidden),
                        expectedSettingsFix = true
                    )
                }
            }
        }
        assertEquals("Invalid base paths must be rejected before any Graph request", 0, server.requestCount)
    }

    @Test
    fun invalidAttachmentKeyReportsLocalizedMessageWithoutNetwork() = runBlocking {
        for ((language, strings) in languages()) {
            val key = "../etc"
            val attachment = AttachmentEntity(
                key = key,
                parentItemKey = "ITEM0001",
                filename = "Paper.pdf",
                contentType = "application/pdf"
            )
            val store = FakeAttachmentCacheMetadataStore().apply { putAttachment(attachment) }
            val manager = newManager(strings, metadataStore = store)

            val result = manager.ensureCachedAttachment(attachment)

            assertFailedWithLocalizedMessage(
                language = language,
                case = "key=$key",
                manager = manager,
                attachmentKey = key,
                result = result,
                expected = strings[R.string.data_onedrive_graph_invalid_attachment_key],
                forbidden = listOf("Invalid attachment key for path addressing")
            )
        }
        assertEquals("Invalid attachment keys must be rejected before any Graph request", 0, server.requestCount)
    }

    private data class PathFailureCase(
        val label: String,
        val expectedResource: Int,
        val forbiddenInternalMessage: String,
        val action: () -> Any?
    )

    @Test
    fun safeDownloadFailureMessageMapsEveryPathValidationReasonInBothLanguages() {
        for ((language, strings) in languages()) {
            val manager = newManager(strings)
            val cases = listOf(
                PathFailureCase(
                    label = "encodeRelativePath(blank)",
                    expectedResource = R.string.data_onedrive_graph_empty_base_path,
                    forbiddenInternalMessage = "OneDrive base path must not be empty",
                    action = { OneDrivePathEncoder.encodeRelativePath("  ") }
                ),
                PathFailureCase(
                    label = "encodeRelativePath(backslash)",
                    expectedResource = R.string.data_onedrive_graph_invalid_path_characters,
                    forbiddenInternalMessage = "Invalid characters in OneDrive path",
                    action = { OneDrivePathEncoder.encodeRelativePath("a\\b") }
                ),
                PathFailureCase(
                    label = "encodeRelativePath(traversal)",
                    expectedResource = R.string.data_onedrive_graph_path_traversal_segment,
                    forbiddenInternalMessage = "Path traversal segment is not allowed",
                    action = { OneDrivePathEncoder.encodeRelativePath("a/../b") }
                ),
                PathFailureCase(
                    label = "validateRemoteFilename(blank)",
                    expectedResource = R.string.data_onedrive_graph_empty_filename,
                    forbiddenInternalMessage = "Filename must not be empty",
                    action = { OneDrivePathEncoder.validateRemoteFilename("  ") }
                ),
                PathFailureCase(
                    label = "validateRemoteFilename(separator)",
                    expectedResource = R.string.data_onedrive_graph_invalid_filename,
                    forbiddenInternalMessage = "Invalid filename segment",
                    action = { OneDrivePathEncoder.validateRemoteFilename("Bad/Name.pdf") }
                ),
                PathFailureCase(
                    label = "validateAttachmentKey(traversal)",
                    expectedResource = R.string.data_onedrive_graph_invalid_attachment_key,
                    forbiddenInternalMessage = "Invalid attachment key for path addressing",
                    action = { OneDrivePathEncoder.validateAttachmentKey("../x") }
                ),
                PathFailureCase(
                    label = "buildItemContentUrl(blank)",
                    expectedResource = R.string.data_onedrive_graph_invalid_item_id,
                    forbiddenInternalMessage = "Invalid OneDrive item ID",
                    action = { manager.graphClient.buildItemContentUrl("") }
                )
            )
            for (entry in cases) {
                val thrown = runCatching { entry.action() }.exceptionOrNull()
                assertTrue(
                    "$language ${entry.label}: expected IllegalArgumentException, got $thrown",
                    thrown is IllegalArgumentException
                )
                val actual = safeDownloadFailureMessage(thrown!!, strings)
                assertEquals("$language ${entry.label}", strings[entry.expectedResource], actual)
                assertFalse(
                    "$language ${entry.label} leaked internal text: $actual",
                    actual.contains(entry.forbiddenInternalMessage)
                )
            }
        }
    }
}
