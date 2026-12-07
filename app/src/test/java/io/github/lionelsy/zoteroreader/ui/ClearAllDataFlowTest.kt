package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.FakeAttachmentCacheMetadataStore
import io.github.lionelsy.zoteroreader.data.onedrive.FakeOneDriveAuthService
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthManager
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.onedrive.PdfCacheManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Independent clear-all race tests: writers must be stopped before the wipe, and a late result
 * must not write back.
 *
 * [MainViewModel] cannot be instantiated on the plain JVM: its constructor requires a concrete
 * `ZoteroOdApplication`, a Room [io.github.lionelsy.zoteroreader.data.db.AppDatabase] and the whole dependency
 * graph, and the project deliberately has no Robolectric/androidTest substitute (see
 * `SyncRetryFlowTest`'s class comment). These tests therefore pin the *real* building blocks the
 * clear-all flow is made of, each with a controllable suspension point:
 *
 *  - [ClearAllWriters.stopAll] (`MainViewModel.kt:220-261`): cancel first, then join, so a writer
 *    whose blocking network/SAF call ignored `cancel()` has already written before the wipe runs.
 *  - [isStaleClearResult] (`MainViewModel.kt:193-198`): the generation guard every write-back site
 *    uses (`MainViewModel.kt:832-848, 1281, 1389, 1452, 1583, 1624`).
 *  - [OneDriveAuthManager] (the real class): a token exchange parked on the wire, then `signOut()`
 *    + `clearAllSecrets()`, then release. The generation/client-ID commit guard
 *    (`OneDriveAuthManager.kt:504-568`) must discard the late tokens/profile.
 *  - [OneDriveFileManager] + [PdfCacheManager] (real classes): a download parked in
 *    `getValidAccessToken()`; `clearAllCache()` (`PdfCacheManager.kt:173-213`) must freeze +
 *    quiesce it before deleting, so the released download cannot recreate
 *    `files/pdf_cache/<KEY>/` or the `attachments.localCachePath` pointer
 *    (`OneDriveFileManager.kt:1454-1477`).
 *
 * The Room `sync_state` watermark and the repository's Key persistence are not reachable without a
 * `LibraryDao`/`AppDatabase` implementation; the writer-registry test models those two writes with
 * the same production barrier (`ClearAllWriters`) and generation policy. The app-level OAuth
 * exchange is not a `ClearAllWriters` member either (MainViewModel awaits it with
 * `application.awaitOAuthCallbacksIdle()`, `MainViewModel.kt:1826-1837`); it is registered in that
 * test to exercise the same join-before-wipe barrier, while the real exchange is covered by
 * [lateOAuthCodeExchange_cannotWriteTokensProfileOrAccountState_afterClearAll].
 * Everything else asserted here runs against production code.
 */
class ClearAllDataFlowTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---------------------------------------------------------------------------------------
    // 1) OAuth callback: old token response released after the wipe
    // ---------------------------------------------------------------------------------------

    @Test
    fun lateOAuthCodeExchange_cannotWriteTokensProfileOrAccountState_afterClearAll() = runBlocking {
        val tokenGate = CountDownLatch(1)
        val tokenRequestReached = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/token" -> {
                        tokenRequestReached.countDown()
                        if (!tokenGate.await(10, TimeUnit.SECONDS)) {
                            return MockResponse().setResponseCode(504).setBody("""{"error":"timeout"}""")
                        }
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "token_type": "Bearer",
                              "expires_in": 3600,
                              "access_token": "LATE-ACCESS-TOKEN",
                              "refresh_token": "LATE-REFRESH-TOKEN",
                              "scope": "Files.Read User.Read offline_access"
                            }
                            """.trimIndent()
                        )
                    }
                    path == "/v1.0/me" -> MockResponse().setResponseCode(200).setBody(
                        """{"displayName":"Late User","mail":"late@example.com"}"""
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings())
        val authManager = OneDriveAuthManager(
            prefs = prefs,
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
            tokenEndpoint = server.url("/token").toString(),
            graphMeEndpoint = server.url("/v1.0/me").toString(),
            strings = ResourceFileAppStrings()
        )
        try {
            authManager.buildAuthorizeUrl("client-clear-race").getOrThrow()
            // A pre-existing identity must not be resurrected by the late profile response.
            prefs.oneDriveAccountEmail = "previous@example.com"
            prefs.oneDriveAccountDisplayName = "Previous User"
            val state = requireNotNull(prefs.oneDriveOAuthState)

            val exchange = async(Dispatchers.IO) {
                authManager.handleAuthCallbackUrl(
                    "zoterood://oauth/callback?code=AUTH-CODE&state=$state"
                )
            }
            assertTrue("token exchange must be parked on the wire", tokenRequestReached.await(10, TimeUnit.SECONDS))

            // Clear-all order (MainViewModel.kt:1851-1862): signOut then clearAllSecrets.
            authManager.signOut()
            val wipe = prefs.clearAllSecrets()
            assertTrue("in-memory secret wipe must succeed", wipe.isSuccess)
            assertNull(prefs.oneDriveAccessToken)
            assertNull(prefs.oneDriveRefreshToken)

            // Release the old response only after the wipe has completed.
            tokenGate.countDown()
            val result = exchange.await()

            assertTrue("a post-clear exchange must fail, not report a new session", result.isFailure)
            assertEquals(
                "session_invalidated",
                (result.exceptionOrNull() as? OneDriveAuthException)?.oauthError
            )
            assertTrue(
                "the token and /me responses must really have been served to the late exchange",
                server.requestCount >= 2
            )
            assertNull("access token must not be written back", prefs.oneDriveAccessToken)
            assertNull("refresh token must not be written back", prefs.oneDriveRefreshToken)
            assertEquals(0L, prefs.oneDriveTokenExpiresAt)
            assertNull(prefs.oneDriveAccountEmail)
            assertNull(prefs.oneDriveAccountDisplayName)
            assertFalse("account state must stay signed out", authManager.accountState.value.isSignedIn)

            val snapshot = prefs.settingsFlow.value
            assertFalse("UI snapshot must not claim a token", snapshot.hasOneDriveToken)
            assertNull("UI snapshot must not expose late PII", snapshot.oneDriveAccountEmail)
        } finally {
            tokenGate.countDown()
        }
    }

    // ---------------------------------------------------------------------------------------
    // 2) Download: old download released after the cache wipe
    // ---------------------------------------------------------------------------------------

    @Test
    fun gatedDownload_cannotRecreateCacheFileOrPointer_afterClearAllCache() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache_download_race")
        val metadataStore = FakeAttachmentCacheMetadataStore()
        val tokenEntered = CompletableDeferred<Unit>()
        val tokenGate = CompletableDeferred<Unit>()
        val authService = FakeOneDriveAuthService(
            tokenProvider = {
                tokenEntered.complete(Unit)
                tokenGate.await()
                Result.success("test-access-token")
            }
        )
        val pdfBytes = "%PDF-1.7\nlate download payload".toByteArray()
        val downloadUrl = server.url("/download/late.pdf").toString()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":"race-item","name":"Raced.pdf","size":${pdfBytes.size},"@microsoft.graph.downloadUrl":"$downloadUrl"}"""
            )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pdfBytes)))

        val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings())
        val fileManager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = authService,
            okHttpClient = OkHttpClient(),
            graphBaseUrl = server.url("/").toString(),
            strings = ResourceFileAppStrings()
        )
        val cacheManager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = fileManager,
            strings = ResourceFileAppStrings()
        )
        // Run the wipe inline up to its first real suspension so the assertions below are not
        // timing-dependent.
        cacheManager.ioDispatcher = Dispatchers.Unconfined

        val attachment = AttachmentEntity(
            key = "RACE01",
            parentItemKey = "ITEM01",
            filename = "Raced.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        val download = async(Dispatchers.IO) {
            fileManager.ensureCachedAttachment(attachment)
        }
        try {
            // The writer has registered its ActiveOperation and is parked inside the blocking
            // section (token acquisition). This is the "可控挂起点" for the download.
            withTimeout(10_000L) { tokenEntered.await() }

            val clear = async(start = CoroutineStart.UNDISPATCHED) {
                cacheManager.clearAllCache()
            }
            assertFalse(
                "clearAllCache must wait for the in-flight download writer before returning",
                clear.isCompleted
            )

            // Release the old response only after the wipe asked every writer to stop.
            tokenGate.complete(Unit)
            val downloadResult = download.await()
            val clearedFiles = clear.await()

            assertTrue("the released download must be refused", downloadResult.isFailure)
            assertTrue(
                "a clear must surface as DownloadCancelledException, not as a successful cache hit",
                downloadResult.exceptionOrNull() is DownloadCancelledException
            )
            assertEquals("nothing existed before the wipe, so nothing can be counted", 0, clearedFiles)
            assertNull("download state must not stay Cached", fileManager.downloadStates.value["RACE01"])
            assertFalse(
                "no cache file may survive the wipe",
                cacheDir.walkTopDown().any { it.isFile }
            )
            assertNull(
                "no cache pointer may be written back",
                metadataStore.getAttachmentByKey("RACE01")?.localCachePath
            )
            assertEquals(
                0L,
                metadataStore.getAttachmentByKey("RACE01")?.cachedSizeBytes ?: -1L
            )
        } finally {
            tokenGate.complete(Unit)
        }
    }

    // ---------------------------------------------------------------------------------------
    // 3) Writer registry: sync / Key validation / PDF open / callback all joined before wipe
    // ---------------------------------------------------------------------------------------

    @Test
    fun clearStopsAndJoinsEveryRegisteredWriterBeforeWipingAllWriteTargets() = runBlocking {
        val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings())
        prefs.zoteroApiKey = "OLD-KEY"
        prefs.zoteroUserId = "OLD-USER"
        prefs.oneDriveAccessToken = "OLD-ACCESS"
        prefs.oneDriveRefreshToken = "OLD-REFRESH"
        prefs.oneDriveAccountEmail = "old@example.com"

        val cacheDir = tempFolder.newFolder("pdf_cache_writer_race")
        File(cacheDir, "RACE01/paper.pdf").apply {
            parentFile?.mkdirs()
            writeText("%PDF-1.7\nold cached copy")
        }

        val epoch = AtomicLong(0L)
        val clearing = MutableStateFlow(false)
        // Models sync_state.libraryVersion (Room is not available on the JVM test classpath).
        val watermark = AtomicLong(1_000L)
        // Models attachments.localCachePath/cachedSizeBytes after a download commit.
        val cachePointer = AtomicLong(2_000L)
        // Models _zoteroKeyValidation / the OAuth "connected" banner.
        val uiState = MutableStateFlow("idle")

        val writers = ClearAllWriters()
        val gate = CountDownLatch(1)
        val started = CountDownLatch(4)
        val clearStarted = CountDownLatch(1)
        val cancelRequests = Collections.synchronizedList(mutableListOf<String>())
        val events = Collections.synchronizedList(mutableListOf<String>())
        // Counted from inside stopAll, after it snapshotted and cancelled the writers: proves the
        // clear is already waiting in the join before the "old responses" are released.
        val writersCancelled = CountDownLatch(1)

        try {
            coroutineScope {
                fun startWriter(
                    scope: CoroutineScope,
                    name: String,
                    attachmentKey: String?,
                    persist: () -> Unit,
                    uiOnSuccess: String? = null
                ) {
                    val startedEpoch = epoch.get()
                    val startedWhileClearing = clearing.value
                    val job = scope.launch(Dispatchers.IO) {
                        started.countDown()
                        // Blocking network / SAF copy section: Job.cancel() cannot interrupt it.
                        gate.await()
                        persist()
                        // The real call sites consult the generation before touching UI state.
                        if (!isStaleClearResult(
                                resultEpoch = startedEpoch,
                                currentEpoch = epoch.get(),
                                startedWhileClearing = startedWhileClearing,
                                clearingNow = clearing.value
                            )
                        ) {
                            uiOnSuccess?.let { uiState.value = it }
                        }
                    }
                    writers.track(name, job, attachmentKey)
                    job.invokeOnCompletion { writers.untrack(job) }
                }

                try {
                startWriter(this, "sync", null, { watermark.set(9_999L) })
                startWriter(
                    this,
                    "zotero-key-validation",
                    null,
                    { prefs.zoteroApiKey = "LATE-KEY" },
                    uiOnSuccess = "key-success"
                )
                startWriter(
                    this,
                    "pdf-open:RACE01",
                    "RACE01",
                    {
                        File(cacheDir, "RACE01/late.pdf").apply {
                            parentFile?.mkdirs()
                            writeText("%PDF-1.7\nlate download")
                        }
                        cachePointer.set(3_000L)
                    }
                )
                startWriter(
                    this,
                    "oauth-callback",
                    null,
                    { prefs.oneDriveAccessToken = "LATE-TOKEN" },
                    uiOnSuccess = "connected"
                )

                assertTrue("all four writers must be registered", started.await(10, TimeUnit.SECONDS))

                val clear = async(Dispatchers.Default) {
                    clearing.value = true
                    epoch.incrementAndGet()
                    clearStarted.countDown()
                    val stopped = writers.stopAll { attachmentKey ->
                        cancelRequests.add(attachmentKey)
                        writersCancelled.countDown()
                    }
                    events.add("writers-joined")
                    val wipe = prefs.clearAllSecrets()
                    assertTrue("the credential wipe must succeed", wipe.isSuccess)
                    watermark.set(0L)
                    cachePointer.set(0L)
                    cacheDir.deleteRecursively()
                    events.add("wiped")
                    stopped
                }

                assertTrue("clear must have bumped the generation", clearStarted.await(10, TimeUnit.SECONDS))
                assertTrue(
                    "clear must have snapshotted and cancelled the registered writers",
                    writersCancelled.await(10, TimeUnit.SECONDS)
                )
                assertFalse(
                    "clear must not reach the wipe while a registered writer is still blocked",
                    clear.isCompleted
                )

                // Release the "old responses" while the clear is waiting in stopAll.
                events.add("released")
                gate.countDown()

                val stopped = clear.await()

                assertEquals(
                    "every writer kind that can write credentials/cache/watermark must be joined",
                    setOf("sync", "zotero-key-validation", "pdf-open:RACE01", "oauth-callback"),
                    stopped.toSet()
                )
                assertEquals(
                    "the attachment-keyed writer must have its download cancelled before the join",
                    listOf("RACE01"),
                    cancelRequests.toList()
                )
                assertTrue(
                    "the wipe must run after the writer release (cancel-and-join barrier)",
                    events.indexOf("released") in 0 until events.indexOf("wiped")
                )

                // Credentials (real AppPreferences) must be gone even though the late writes landed.
                assertNull(prefs.zoteroApiKey)
                assertNull(prefs.zoteroUserId)
                assertNull(prefs.oneDriveAccessToken)
                assertNull(prefs.oneDriveRefreshToken)
                assertNull(prefs.oneDriveAccountEmail)
                assertFalse(prefs.settingsFlow.value.hasZoteroApiKey)
                assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
                // Watermark / cache pointer / cache file / UI state.
                assertEquals("watermark must not survive the wipe", 0L, watermark.get())
                assertEquals("cache pointer must not survive the wipe", 0L, cachePointer.get())
                assertFalse(
                    "no cache file may survive the wipe",
                    cacheDir.exists() && cacheDir.walkTopDown().any { it.isFile }
                )
                assertEquals("a stale success must not reopen the UI", "idle", uiState.value)
                } finally {
                    // Never leave the four blocked writers (or coroutineScope) hanging on a failure.
                    gate.countDown()
                }
            }
        } finally {
            gate.countDown()
        }
    }

    // ---------------------------------------------------------------------------------------
    // 4) Generation policy shared by every write-back site
    // ---------------------------------------------------------------------------------------

    @Test
    fun clearGenerationMarksEveryPreClearOrInFlightResultStale() {
        assertFalse(isStaleClearResult(resultEpoch = 0L, currentEpoch = 0L))
        assertTrue(
            "a writer that started before the clear is stale after the bump",
            isStaleClearResult(resultEpoch = 0L, currentEpoch = 1L)
        )
        assertTrue(
            "a callback submitted during the wipe window is stale even with the current epoch",
            isStaleClearResult(
                resultEpoch = 1L,
                currentEpoch = 1L,
                startedWhileClearing = true
            )
        )
        assertTrue(
            "a result arriving while the wipe is still running is stale",
            isStaleClearResult(resultEpoch = 1L, currentEpoch = 1L, clearingNow = true)
        )
        assertFalse(
            "only a current-generation result after the wipe may write back",
            isStaleClearResult(resultEpoch = 1L, currentEpoch = 1L)
        )
        assertTrue(
            "a second clear must also invalidate results from the first clear's window",
            isStaleClearResult(resultEpoch = 1L, currentEpoch = 2L)
        )
    }
}
