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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

/**
 * A Graph 401 that survives the token refresh reaches the caller as a sanitized
 * [SafeDownloadException]: allowlisted text only. The text says the sign-in is no longer valid,
 * and the UI used to find that out by searching for that wording. The type has to carry it now.
 */
class GraphUnauthorizedKeepsTypeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val strings = ResourceFileAppStrings()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun a401ThatSurvivesTheTokenRefresh_isReportedAsASignInFailure_notOnlyAsWording() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache_unauthorized")
        val metadataStore = FakeAttachmentCacheMetadataStore()
        val authService = FakeOneDriveAuthService(
            tokenProvider = { Result.success("stale-token") },
            forceRefreshProvider = { Result.success("refreshed-token") }
        )
        val prefs = AppPreferences.createForTesting(strings = strings)
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = authService,
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
        val attachment = AttachmentEntity(
            key = "UNAUTH01",
            parentItemKey = "ITEM01",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        // 1. Metadata lookup succeeds and returns a pre-signed download URL.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":"item-unauth","name":"Paper.pdf","size":1234,"eTag":"\"e\"",""" +
                    """"@microsoft.graph.downloadUrl":"${server.url("/download/paper.pdf")}"}"""
            )
        )
        // 2. The pre-signed URL is refused.
        server.enqueue(MockResponse().setResponseCode(401))
        // 3. The authenticated /content fallback is refused with the token at hand.
        server.enqueue(MockResponse().setResponseCode(401))
        // 4. It is refused again with the refreshed token: only a new sign-in helps.
        server.enqueue(MockResponse().setResponseCode(401))

        val result = manager.ensureCachedAttachment(attachment)

        val failure = result.exceptionOrNull()
        assertTrue("expected the sanitized download failure, got $failure", failure is SafeDownloadException)
        failure as SafeDownloadException
        assertEquals(
            "the wording is the allowlisted message, as before",
            strings[R.string.data_onedrive_file_auth_failed_sign_in_again_unauthorized],
            failure.message
        )
        assertTrue(
            "the fact that only a new sign-in fixes it must travel with the sanitized failure",
            failure.requiresOneDriveSignIn
        )
        assertEquals("exactly one refresh attempt before giving in", 1, authService.forceRefreshCount)
        assertEquals(
            "the published state carries the same message",
            strings[R.string.data_onedrive_file_auth_failed_sign_in_again_unauthorized],
            (manager.downloadStates.value["UNAUTH01"] as? DownloadState.Failed)?.message
        )
    }
}
