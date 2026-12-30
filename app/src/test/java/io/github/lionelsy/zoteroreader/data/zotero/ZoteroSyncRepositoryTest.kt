package io.github.lionelsy.zoteroreader.data.zotero

import androidx.sqlite.db.SupportSQLiteQuery
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentWithAnnotations
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionItemMembership
import io.github.lionelsy.zoteroreader.data.db.CollectionWithCount
import io.github.lionelsy.zoteroreader.data.db.ItemCollectionCrossRef
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.FtsNotesPageRequest
import io.github.lionelsy.zoteroreader.data.db.ItemFtsEntity
import io.github.lionelsy.zoteroreader.data.db.ItemFtsSourceRow
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemLocalStateRow
import io.github.lionelsy.zoteroreader.data.db.ItemListMetaRow
import io.github.lionelsy.zoteroreader.data.db.ItemManualTagRow
import io.github.lionelsy.zoteroreader.data.db.ItemNoteCountRow
import io.github.lionelsy.zoteroreader.data.db.ItemSearchListRow
import io.github.lionelsy.zoteroreader.data.db.ItemTagEntity
import io.github.lionelsy.zoteroreader.data.db.ItemWithDetails
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteFtsPageRow
import io.github.lionelsy.zoteroreader.data.db.NoteFtsSourceRow
import io.github.lionelsy.zoteroreader.data.db.NoteMetaWithLengths
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.db.NotesPagingMode
import io.github.lionelsy.zoteroreader.data.db.NoteWithItemInfo
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.data.db.SidebarCountsRow
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.db.SyncedRecordKeyVersion
import io.github.lionelsy.zoteroreader.data.db.TagWithCount
import io.github.lionelsy.zoteroreader.data.db.legacyCompareSqliteBinary
import io.github.lionelsy.zoteroreader.data.db.legacySqliteSubstr
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsWrite
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AccountSwitchCleanupReport
import io.github.lionelsy.zoteroreader.domain.CleanupFailureReason
import io.github.lionelsy.zoteroreader.domain.CleanupStepOutcome
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.SyncStage
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroKeySaveOutcome
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ZoteroSyncRepositoryTest {

    private val strings = ResourceFileAppStrings()
    private lateinit var server: MockWebServer
    private lateinit var dao: FakeLibraryDao
    private lateinit var prefs: AppPreferences
    private var fakeNow: Long = 1_741_000_000_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        dao = FakeLibraryDao()
        prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun createRepository(
        client: OkHttpClient = OkHttpClient(),
        onSyncCompleted: (suspend () -> Unit)? = null,
        topFirstEnabled: Boolean = false
    ): ZoteroSyncRepository = ZoteroSyncRepository(
        libraryDao = dao,
        prefs = prefs,
        okHttpClient = client,
        baseUrl = server.url("/").toString(),
        clock = { fakeNow },
        onSyncCompleted = onSyncCompleted,
        topFirstEnabled = topFirstEnabled,
        strings = strings
    )

    @Test
    fun saveVerifiedApiKey_cleanupIncompletePdfOnly_failsWithPdfLabelAndKeepsOldIdentity() = runBlocking {
        prefs.zoteroApiKey = "old-key"
        prefs.zoteroUserId = "123456"
        prefs.zoteroUsername = "Old"
        prefs.zoteroReadOnlyVerified = false
        var cleanupCalls = 0
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            clock = { fakeNow },
            strings = strings,
            onAccountSwitched = {
                cleanupCalls++
                AccountSwitchCleanupReport(
                    libraryRows = CleanupStepOutcome.Completed,
                    pdfCache = CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED),
                    stagedProgress = CleanupStepOutcome.Completed
                )
            }
        )
        val info = ZoteroKeyInfo(
            key = "new-key",
            userId = "222222",
            username = "New",
            canReadLibrary = true,
            readOnlyVerified = true
        )

        val result = repo.saveVerifiedApiKey(info, "123456")

        assertTrue("an incomplete cleanup must fail the save: $result", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue("the failure must be a ZoteroSyncException: $error", error is ZoteroSyncException)
        val message = error!!.message.orEmpty()
        val pdfLabel = strings[R.string.viewmodel_clear_step_clear_pdf_cache]
        val stagedLabel = strings[R.string.viewmodel_clear_step_discard_staged_progress]
        assertEquals(
            strings.format(R.string.data_zotero_account_switch_key_save_failed_cleanup_incomplete, pdfLabel),
            message
        )
        assertTrue(
            "the message must name the PDF cache step: $message",
            message.contains(pdfLabel)
        )
        assertFalse(
            "the message must not name the staged progress step: $message",
            message.contains(stagedLabel)
        )
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals("old-key", prefs.zoteroApiKey)
        assertEquals("Old", prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
        assertEquals(1, cleanupCalls)
    }

    @Test
    fun saveVerifiedApiKey_cleanupIncompleteStagedOnly_failsWithStagedLabel() = runBlocking {
        prefs.zoteroApiKey = "old-key"
        prefs.zoteroUserId = "123456"
        prefs.zoteroUsername = "Old"
        prefs.zoteroReadOnlyVerified = false
        var cleanupCalls = 0
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            clock = { fakeNow },
            strings = strings,
            onAccountSwitched = {
                cleanupCalls++
                AccountSwitchCleanupReport(
                    libraryRows = CleanupStepOutcome.Completed,
                    pdfCache = CleanupStepOutcome.Completed,
                    stagedProgress = CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED)
                )
            }
        )
        val info = ZoteroKeyInfo(
            key = "new-key",
            userId = "222222",
            username = "New",
            canReadLibrary = true,
            readOnlyVerified = true
        )

        val result = repo.saveVerifiedApiKey(info, "123456")

        assertTrue("an incomplete cleanup must fail the save: $result", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue("the failure must be a ZoteroSyncException: $error", error is ZoteroSyncException)
        val message = error!!.message.orEmpty()
        val pdfLabel = strings[R.string.viewmodel_clear_step_clear_pdf_cache]
        val stagedLabel = strings[R.string.viewmodel_clear_step_discard_staged_progress]
        assertEquals(
            strings.format(R.string.data_zotero_account_switch_key_save_failed_cleanup_incomplete, stagedLabel),
            message
        )
        assertTrue(
            "the message must name the staged progress step: $message",
            message.contains(stagedLabel)
        )
        assertFalse(
            "the message must not name the PDF cache step: $message",
            message.contains(pdfLabel)
        )
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals("old-key", prefs.zoteroApiKey)
        assertEquals("Old", prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
        assertEquals(1, cleanupCalls)
    }

    @Test
    fun saveVerifiedApiKey_cleanupFailure_leavesOldIdentityAndRetrySucceeds() = runBlocking {
        prefs.zoteroApiKey = "old-key"
        prefs.zoteroUserId = "123456"
        prefs.zoteroUsername = "Old"
        prefs.zoteroReadOnlyVerified = false
        var cleanupCalls = 0
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            clock = { fakeNow },
            strings = strings,
            onAccountSwitched = {
                cleanupCalls++
                if (cleanupCalls == 1) {
                    AccountSwitchCleanupReport(
                        libraryRows = CleanupStepOutcome.Completed,
                        pdfCache = CleanupStepOutcome.Failed(CleanupFailureReason.ENUMERATION_FAILED),
                        stagedProgress = CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED)
                    )
                } else {
                    AccountSwitchCleanupReport(
                        libraryRows = CleanupStepOutcome.Completed,
                        pdfCache = CleanupStepOutcome.Completed,
                        stagedProgress = CleanupStepOutcome.AlreadyClean
                    )
                }
            }
        )
        val info = ZoteroKeyInfo(
            key = "new-key",
            userId = "222222",
            username = "New",
            canReadLibrary = true,
            readOnlyVerified = true
        )

        val first = repo.saveVerifiedApiKey(info, "123456")

        assertTrue("the first save with incomplete cleanup must fail: $first", first.isFailure)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals("old-key", prefs.zoteroApiKey)
        assertEquals("Old", prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
        assertEquals(1, cleanupCalls)

        val second = repo.saveVerifiedApiKey(info, "123456")

        assertEquals(
            Result.success(ZoteroKeySaveOutcome.Saved(info, switchedAccount = true)),
            second
        )
        assertEquals("new-key", prefs.zoteroApiKey)
        assertEquals("222222", prefs.zoteroUserId)
        assertEquals("New", prefs.zoteroUsername)
        assertTrue(prefs.zoteroReadOnlyVerified)
        assertEquals(2, cleanupCalls)
    }

    @Test
    fun saveVerifiedApiKey_errorFromCleanup_isRethrownAndKeepsOldIdentity() {
        prefs.zoteroApiKey = "old-key"
        prefs.zoteroUserId = "123456"
        prefs.zoteroUsername = "Old"
        prefs.zoteroReadOnlyVerified = false
        var cleanupCalls = 0
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            clock = { fakeNow },
            strings = strings,
            onAccountSwitched = {
                cleanupCalls++
                throw AssertionError("boom")
            }
        )
        val info = ZoteroKeyInfo(
            key = "new-key",
            userId = "222222",
            username = "New",
            canReadLibrary = true,
            readOnlyVerified = true
        )

        val error = assertThrows(AssertionError::class.java) {
            runBlocking { repo.saveVerifiedApiKey(info, "123456") }
        }

        assertEquals("boom", error.message)
        assertEquals(1, cleanupCalls)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals("old-key", prefs.zoteroApiKey)
        assertEquals("Old", prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
    }

    @Test
    fun zoteroApi_declaresOnlyGetEndpointsAndInterceptorBlocksMutatingMethods() {
        val methods = ZoteroApi::class.java.declaredMethods
        assertTrue(methods.isNotEmpty())
        for (method in methods) {
            assertNotNull("Expected @GET on ${method.name}", method.getAnnotation(GET::class.java))
            assertNull("Forbidden @POST on ${method.name}", method.getAnnotation(POST::class.java))
            assertNull("Forbidden @PUT on ${method.name}", method.getAnnotation(PUT::class.java))
            assertNull("Forbidden @PATCH on ${method.name}", method.getAnnotation(PATCH::class.java))
            assertNull("Forbidden @DELETE on ${method.name}", method.getAnnotation(DELETE::class.java))
        }

        val guardedClient = OkHttpClient.Builder()
            .addInterceptor(ZoteroReadOnlyHeaderInterceptor())
            .build()
        val postRequest = Request.Builder()
            .url(server.url("/users/123/items"))
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()

        try {
            guardedClient.newCall(postRequest).execute().use { }
            fail("Expected read-only interceptor to block POST request")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("read-only", ignoreCase = true))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun verifyAndSaveApiKey_verifiesReadOnlyKeyAndNeverLogsSecretHeader() = runBlocking {
        val logLines = mutableListOf<String>()
        val loggingInterceptor = HttpLoggingInterceptor { message -> logLines.add(message) }.apply {
            level = HttpLoggingInterceptor.Level.HEADERS
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(loggingInterceptor)
            .build()
        val repo = createRepository(client)

        val secretKey = "SUPER_SECRET_READONLY_KEY_9999"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "key": "$secretKey",
                      "userID": 123456,
                      "username": "test-user",
                      "access": {
                        "user": {
                          "library": true,
                          "notes": true,
                          "write": false
                        }
                      }
                    }
                    """.trimIndent()
                )
        )

        // Step 1 (verify) writes nothing; step 2 (save) stores what step 1 accepted.
        val verified = repo.verifyApiKey(secretKey)
        assertTrue(verified.isSuccess)
        val keyInfo = verified.getOrThrow()
        assertEquals("123456", keyInfo.userId)
        assertEquals("test-user", keyInfo.username)
        assertTrue(keyInfo.canReadLibrary)
        assertFalse(keyInfo.hasWriteAccess)
        assertTrue(keyInfo.readOnlyVerified)
        assertNull("verifying alone must not store the Key", prefs.zoteroApiKey)

        val result = repo.saveVerifiedApiKey(keyInfo, confirmedSwitchFromUserId = null)
        assertTrue(result.isSuccess)
        assertEquals(
            ZoteroKeySaveOutcome.Saved(keyInfo, switchedAccount = false),
            result.getOrThrow()
        )

        assertEquals(secretKey, prefs.zoteroApiKey)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals("test-user", prefs.zoteroUsername)
        assertTrue(prefs.zoteroReadOnlyVerified)

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/keys/current", req.path)
        assertEquals("3", req.getHeader("Zotero-API-Version"))
        assertEquals(secretKey, req.getHeader("Zotero-API-Key"))

        // Crucial security check: API key value must NEVER appear in OkHttp logs.
        assertTrue(logLines.none { it.contains(secretKey) })
    }

    @Test
    fun verifyAndSaveApiKey_detectsWritableKeyAndRejectsUnauthorizedOrUnreadableKey() = runBlocking {
        val repo = createRepository()

        // 1. Key with write access: connects, but readOnlyVerified = false so UI warns user
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "key": "WRITABLE_KEY_1111",
                      "userID": 123456,
                      "username": "test-user",
                      "access": {
                        "user": {
                          "library": true,
                          "write": true
                        }
                      }
                    }
                    """.trimIndent()
                )
        )
        val writableVerified = repo.verifyApiKey("WRITABLE_KEY_1111")
        assertTrue(writableVerified.isSuccess)
        assertTrue(writableVerified.getOrThrow().hasWriteAccess)
        assertFalse(writableVerified.getOrThrow().readOnlyVerified)
        val writableResult = repo.saveVerifiedApiKey(writableVerified.getOrThrow(), confirmedSwitchFromUserId = null)
        assertTrue(writableResult.isSuccess)
        assertFalse(prefs.zoteroReadOnlyVerified)

        // 2. Key lacking library read permission: rejected without overwriting stored key
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "key": "NO_READ_KEY_2222",
                      "userID": 123456,
                      "username": "test-user",
                      "access": {
                        "user": {
                          "library": false,
                          "write": false
                        }
                      }
                    }
                    """.trimIndent()
                )
        )
        val unreadableResult = repo.verifyApiKey("NO_READ_KEY_2222")
        assertTrue(unreadableResult.isFailure)
        assertEquals("WRITABLE_KEY_1111", prefs.zoteroApiKey)

        // 3. HTTP 403 error must fail cleanly without leaking key in error message
        server.enqueue(MockResponse().setResponseCode(403).setBody("Forbidden"))
        val forbiddenKey = "FORBIDDEN_SECRET_KEY_3333"
        val forbiddenResult = repo.verifyApiKey(forbiddenKey)
        assertTrue(forbiddenResult.isFailure)
        assertFalse(forbiddenResult.exceptionOrNull()?.message.orEmpty().contains(forbiddenKey))
    }

    @Test
    fun syncLibrary_fullSyncPaginatesCollectionsSyncsAllEntitiesAndBuildsFts() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FULL"
        prefs.zoteroUserId = "123456"
        val repo = createRepository()

        enqueueFullSyncResponses()

        val result = repo.syncLibrary(forceFullSync = false)
        assertTrue("Expected full sync success: ${result.exceptionOrNull()}", result.isSuccess)

        // Verify all requests are strictly GET with Zotero-API-Version: 3
        val reqColPage1 = server.takeRequest()
        assertEquals("GET", reqColPage1.method)
        assertEquals("3", reqColPage1.getHeader("Zotero-API-Version"))
        assertEquals("/users/123456/collections", reqColPage1.requestUrl?.encodedPath)
        assertEquals("0", reqColPage1.requestUrl?.queryParameter("since"))
        assertEquals("100", reqColPage1.requestUrl?.queryParameter("limit"))
        assertEquals("0", reqColPage1.requestUrl?.queryParameter("start"))

        val reqColPage2 = server.takeRequest()
        assertEquals("GET", reqColPage2.method)
        assertEquals("1", reqColPage2.requestUrl?.queryParameter("start"))

        // `/deleted` runs unconditionally (even at watermark 0) and BEFORE the item batches.
        val reqDeleted = server.takeRequest()
        assertEquals("GET", reqDeleted.method)
        assertEquals("/users/123456/deleted", reqDeleted.requestUrl?.encodedPath)
        assertEquals("0", reqDeleted.requestUrl?.queryParameter("since"))

        val reqVersions = server.takeRequest()
        assertEquals("GET", reqVersions.method)
        assertEquals("/users/123456/items", reqVersions.requestUrl?.encodedPath)
        assertEquals("0", reqVersions.requestUrl?.queryParameter("since"))
        assertEquals("versions", reqVersions.requestUrl?.queryParameter("format"))
        // Trashed items MUST be included so `deleted: true` reaches the parser (issue #1).
        assertEquals("1", reqVersions.requestUrl?.queryParameter("includeTrashed"))

        val reqBatch = server.takeRequest()
        assertEquals("GET", reqBatch.method)
        assertEquals("1", reqBatch.requestUrl?.queryParameter("includeTrashed"))
        val requestedKeys = reqBatch.requestUrl?.queryParameter("itemKey").orEmpty().split(",")
        assertEquals(5, requestedKeys.size)

        // Collections(2 pages) + /deleted + versions + one 50-key batch
        assertEquals(5, server.requestCount)

        // Collections hierarchy verified
        assertEquals(2, dao.collections.size)
        assertNull(dao.collections.getValue("COLROOT1").parentKey)
        assertEquals("COLROOT1", dao.collections.getValue("COLSUB01").parentKey)

        // Item, tags, collections, flags verified
        val item = dao.items.getValue("ITEM0001")
        assertEquals("Shin et al.", item.creatorsSummary)
        assertEquals("arXiv", item.publicationTitle)
        assertEquals("2025", item.year)
        assertTrue(item.hasPdfAttachment)
        assertTrue(item.hasBilingualDualPdf)
        assertFalse(item.hasCachedPdf)

        // Attachments verified
        assertTrue(dao.attachments.getValue("ATTDUAL1").isBilingualDual)
        assertFalse(dao.attachments.getValue("ATTORIG1").isBilingualDual)

        // Note & Annotation verified
        val note = dao.notes.getValue("NOTE0001")
        assertEquals("ITEM0001", note.parentItemKey)
        assertEquals("Claude 精读笔记", note.title)
        assertTrue(note.plainText.contains("动态草稿调度"))
        assertEquals("ATTORIG1", dao.annotations.getValue("ANN00001").parentAttachmentKey)

        // FTS index built with merged title + tags + note plainText
        assertEquals(1, dao.ftsEntries.size)
        val fts = dao.ftsEntries.single()
        assertEquals("ITEM0001", fts.itemKey)
        assertTrue(fts.tagsText.contains("Speculative Decoding"))
        assertTrue(fts.notesText.contains("动态草稿调度"))
        // A fresh install writes every author into the new column on its very first sync.
        assertTrue(fts.creatorsText.contains("Shin, Seungwoo"))
        assertTrue(fts.creatorsText.contains("Minsoo Kim"))
        assertTrue(fts.creatorsText.contains("Jaehoon Lee"))

        // SyncState & progress verified
        val state = dao.getSyncState()
        assertNotNull(state)
        assertEquals(100L, state!!.libraryVersion)
        assertEquals(100L, state.lastCollectionVersion)
        assertEquals(1, state.totalItemsSynced)
        assertEquals(fakeNow, state.lastSyncTimestamp)
        assertNull(state.lastError)

        assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
        assertFalse(repo.syncProgress.value.isRunning)
    }

    @Test
    fun syncLibrary_incrementalSyncPreservesLocalPdfCacheAndLastReadPage() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_INC"
        prefs.zoteroUserId = "123456"
        val repo = createRepository()

        // Step 1: Initial full sync (v100)
        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        repeat(5) { server.takeRequest() }

        // Step 2: Simulate local PDF download + reading progress + read flag
        val cachedPath = "/data/user/0/io.github.lionelsy.zoteroreader/files/pdf_cache/ATTDUAL1_Shin_2025_zh-CN_dual.pdf"
        val etag = "\"etag-onedrive-123\""
        val cachedBytes = 3_456_789L
        val readTimestamp = 1_741_111_111_000L

        dao.updateAttachmentCache(
            attachmentKey = "ATTDUAL1",
            localCachePath = cachedPath,
            remoteETag = etag,
            cachedSizeBytes = cachedBytes,
            lastOpenedAt = readTimestamp - 10_000L
        )
        dao.updateReadProgress(
            attachmentKey = "ATTDUAL1",
            lastReadPage = 14,
            totalPages = 28,
            lastOpenedAt = readTimestamp
        )
        dao.markItemRead(itemKey = "ITEM0001", isRead = true, lastReadAt = readTimestamp)
        dao.refreshAllItemAttachmentFlags()

        // Step 3: Incremental sync (v100 -> v105) updates remote metadata for ITEM0001 and ATTDUAL1
        fakeNow = 1_741_222_222_000L
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "105")
                .setBody("[]")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "105")
                .setBody("""{"collections": [], "items": []}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "105")
                .setBody("""{"ITEM0001": 105, "ATTDUAL1": 105}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "105")
                .setBody(
                    """
                    [
                      {
                        "key": "ITEM0001",
                        "version": 105,
                        "data": {
                          "key": "ITEM0001",
                          "version": 105,
                          "itemType": "preprint",
                          "title": "Adaptive Speculative Decoding (Camera-Ready)",
                          "creators": [
                            {"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"},
                            {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"},
                            {"creatorType": "author", "firstName": "Jaehoon", "lastName": "Lee"}
                          ],
                          "repository": "arXiv",
                          "date": "2025-02-18",
                          "collections": ["COLSUB01"],
                          "tags": [{"tag": "Speculative Decoding"}, {"tag": "Camera-Ready"}]
                        }
                      },
                      {
                        "key": "ATTDUAL1",
                        "version": 105,
                        "data": {
                          "key": "ATTDUAL1",
                          "version": 105,
                          "itemType": "attachment",
                          "parentItem": "ITEM0001",
                          "linkMode": "imported_file",
                          "title": "双语对照 PDF（已修订元数据）",
                          "filename": "Shin_2025_zh-CN_dual.pdf",
                          "contentType": "application/pdf",
                          "md5": "initial_md5_v100",
                          "mtime": 1741200000000,
                          "tags": [{"tag": "BabelDOC_translated"}]
                        }
                      }
                    ]
                    """.trimIndent()
                )
        )

        val incResult = repo.syncLibrary(forceFullSync = false)
        assertTrue("Expected incremental sync success: ${incResult.exceptionOrNull()}", incResult.isSuccess)

        val colReq = server.takeRequest()
        assertEquals("100", colReq.requestUrl?.queryParameter("since"))
        val delReq = server.takeRequest()
        assertEquals("/users/123456/deleted", delReq.requestUrl?.encodedPath)
        assertEquals("100", delReq.requestUrl?.queryParameter("since"))
        val verReq = server.takeRequest()
        assertEquals("100", verReq.requestUrl?.queryParameter("since"))
        server.takeRequest() // itemKey batch

        // Remote metadata updated
        val updatedItem = dao.items.getValue("ITEM0001")
        assertEquals("Adaptive Speculative Decoding (Camera-Ready)", updatedItem.title)
        assertEquals(105L, updatedItem.version)

        val updatedAtt = dao.attachments.getValue("ATTDUAL1")
        assertEquals("双语对照 PDF（已修订元数据）", updatedAtt.title)
        assertEquals("initial_md5_v100", updatedAtt.md5)
        assertEquals(105L, updatedAtt.version)

        // Local cache, reading progress & read status MUST remain intact!
        assertEquals(cachedPath, updatedAtt.localCachePath)
        assertEquals(etag, updatedAtt.remoteETag)
        assertEquals(cachedBytes, updatedAtt.cachedSizeBytes)
        assertEquals(readTimestamp, updatedAtt.lastOpenedAt)
        assertEquals(14, updatedAtt.lastReadPage)
        assertEquals(28, updatedAtt.totalPages)

        assertTrue(updatedItem.isRead)
        assertEquals(readTimestamp, updatedItem.lastReadAt)
        assertTrue(updatedItem.hasCachedPdf)
        assertTrue(updatedItem.hasBilingualDualPdf)

        // SyncState advanced to 105 and FTS refreshed with new title & tag
        assertEquals(105L, dao.getSyncState()!!.libraryVersion)
        val fts = dao.ftsEntries.single()
        assertEquals("Adaptive Speculative Decoding (Camera-Ready)", fts.title)
        assertTrue(fts.tagsText.contains("Camera-Ready"))
    }

    @Test
    fun syncLibrary_deleteSyncMarksCollectionsItemsNotesAttachmentsAndAnnotationsDeleted() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_DEL"
        prefs.zoteroUserId = "123456"
        val repo = createRepository()

        // Seed existing local library at v100
        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        repeat(5) { server.takeRequest() }

        // Add a second item locally that will be deleted remotely
        dao.upsertItems(
            listOf(
                ItemEntity(
                    key = "ITEM0002",
                    itemType = "journalArticle",
                    title = "Paper To Be Deleted",
                    version = 100L
                )
            )
        )
        dao.upsertItemTags(listOf(ItemTagEntity("ITEM0002", "Obsolete", false)))
        dao.upsertItemCollectionCrossRefs(listOf(ItemCollectionCrossRef("ITEM0002", "COLSUB01")))

        // Incremental sync v100 -> v110 with PHP-style empty array `[]` for versions.
        // `/deleted` comes second (before versions) and is unconditional.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "110")
                .setBody("[]")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "110")
                .setBody(
                    """
                    {
                      "collections": ["COLSUB01"],
                      "items": ["ITEM0002", "ATTDUAL1", "NOTE0001", "ANN00001"]
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "110")
                .setBody("[]")
        )

        val delResult = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(delResult.isSuccess)
        // collections(1) + items(4) tombstones applied in this run.
        assertEquals(5, delResult.getOrThrow().deletedCount)

        assertTrue(dao.collections.getValue("COLSUB01").isDeleted)
        assertFalse(dao.collections.getValue("COLROOT1").isDeleted)
        assertTrue(dao.items.getValue("ITEM0002").deleted)
        assertFalse(dao.items.getValue("ITEM0001").deleted)
        assertTrue(dao.attachments.getValue("ATTDUAL1").isDeleted)
        assertFalse(dao.attachments.getValue("ATTORIG1").isDeleted)
        assertTrue(dao.notes.getValue("NOTE0001").isDeleted)
        assertTrue(dao.annotations.getValue("ANN00001").isDeleted)

        // Deleted item's tags and collection links removed
        assertTrue(dao.itemTags.values.none { it.itemKey == "ITEM0002" })
        assertTrue(dao.itemCollections.none { it.itemKey == "ITEM0002" })

        // ITEM0001 loses bilingual dual flag once ATTDUAL1 is deleted, but keeps ATTORIG1 PDF flag
        val survivingItem = dao.items.getValue("ITEM0001")
        assertTrue(survivingItem.hasPdfAttachment)
        assertFalse(survivingItem.hasBilingualDualPdf)

        // FTS contains only ITEM0001 and excludes deleted NOTE0001 text
        assertEquals(1, dao.ftsEntries.size)
        assertEquals("ITEM0001", dao.ftsEntries.single().itemKey)
        assertFalse(dao.ftsEntries.single().notesText.contains("动态草稿调度"))

        assertEquals(110L, dao.getSyncState()!!.libraryVersion)
        assertEquals(1, dao.getSyncState()!!.totalItemsSynced)
    }

    @Test
    fun syncLibrary_batchesItemKeyRequestsAtMost50KeysPerCall() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_BATCH"
        prefs.zoteroUserId = "123456"
        val repo = createRepository()

        val allKeys = (1..55).map { idx -> "KEY%05d".format(idx) }
        val versionsJson = allKeys.joinToString(prefix = "{", postfix = "}") { "\"$it\": 10" }

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "10")
                .setBody("[]")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "10")
                .setBody("""{"collections":[],"items":[]}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "10")
                .setBody(versionsJson)
        )
        // Batch 1 (50 keys) and Batch 2 (5 keys)
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))

        val result = repo.syncLibrary()
        assertTrue(result.isSuccess)

        server.takeRequest() // collections
        server.takeRequest() // deleted
        server.takeRequest() // versions
        val batch1Req = server.takeRequest()
        val batch2Req = server.takeRequest()

        val batch1Keys = batch1Req.requestUrl?.queryParameter("itemKey").orEmpty().split(",")
        val batch2Keys = batch2Req.requestUrl?.queryParameter("itemKey").orEmpty().split(",")
        assertEquals(50, batch1Keys.size)
        assertEquals(5, batch2Keys.size)
        assertEquals(allKeys, batch1Keys + batch2Keys)
        assertEquals("1", batch1Req.requestUrl?.queryParameter("includeTrashed"))
    }

    // -------------------------------------------------------------------------
    // Trash (deleted: true) propagation — issue #1
    // -------------------------------------------------------------------------

    @Test
    fun syncLibrary_marksTrashedItemsDeletedLocally_whenRemoteDeletedFlagArrivesViaIncludeTrashed() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_TRASH"
        prefs.zoteroUserId = "123456"
        val repo = createRepository()

        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        repeat(5) { server.takeRequest() }
        assertFalse(dao.items.getValue("ITEM0001").isTrashed)

        // Remote moves ITEM0001 to trash (version bumps) -> /deleted is NOT used for trash,
        // only `deleted: true` inside the item payload carries it.
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Last-Modified-Version", "120").setBody("[]")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "120")
                .setBody("""{"collections": [], "items": []}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "120")
                .setBody("""{"ITEM0001": 120, "ATTDUAL1": 120}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "120")
                .setBody(
                    """
                    [
                      {"key": "ITEM0001", "version": 120, "data": {"key": "ITEM0001", "version": 120, "itemType": "preprint", "title": "Adaptive Speculative Decoding", "deleted": true}},
                      {"key": "ATTDUAL1", "version": 120, "data": {"key": "ATTDUAL1", "version": 120, "itemType": "attachment", "parentItem": "ITEM0001", "linkMode": "imported_file", "filename": "Shin_2025_zh-CN_dual.pdf", "contentType": "application/pdf", "deleted": true}}
                    ]
                    """.trimIndent()
                )
        )

        assertTrue(repo.syncLibrary(forceFullSync = false).isSuccess)
        repeat(4) { server.takeRequest() }

        assertTrue("Trashed item must be flagged isTrashed", dao.items.getValue("ITEM0001").isTrashed)
        assertTrue("Trashed attachment must be flagged isDeleted", dao.attachments.getValue("ATTDUAL1").isDeleted)
        // Active-item queries exclude trashed rows.
        assertTrue(dao.observeAllItems().first().none { it.key == "ITEM0001" })
        assertEquals(120L, dao.getSyncState()!!.libraryVersion)
    }

    @Test
    fun syncLibrary_forceFullSyncAlsoCorrectsTrashState_becauseSince0UpsertsTrashedPayloads() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_TRASH_FULL"
        prefs.zoteroUserId = "123456"
        val repo = createRepository()

        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        repeat(5) { server.takeRequest() }

        // Later, remote trashes ITEM0001; user triggers forceFullSync (since=0 for items).
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Last-Modified-Version", "130").setBody("[]")
        )
        // `/deleted` also replays from version 0 on an explicit full re-fetch, so tombstones
        // older than the persisted watermark are re-applied (idempotently).
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Last-Modified-Version", "130").setBody("""{"collections": [], "items": []}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "130")
                .setBody("""{"ITEM0001": 130, "ATTORIG1": 130, "ATTDUAL1": 130, "NOTE0001": 130, "ANN00001": 130}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "130")
                .setBody(
                    """
                    [
                      {"key": "ITEM0001", "version": 130, "data": {"key": "ITEM0001", "version": 130, "itemType": "preprint", "title": "Adaptive Speculative Decoding", "deleted": true}},
                      {"key": "ATTORIG1", "version": 130, "data": {"key": "ATTORIG1", "version": 130, "itemType": "attachment", "parentItem": "ITEM0001", "linkMode": "imported_url", "filename": "Shin_2025.pdf", "contentType": "application/pdf"}},
                      {"key": "ATTDUAL1", "version": 130, "data": {"key": "ATTDUAL1", "version": 130, "itemType": "attachment", "parentItem": "ITEM0001", "linkMode": "imported_file", "filename": "Shin_2025_zh-CN_dual.pdf", "contentType": "application/pdf"}},
                      {"key": "NOTE0001", "version": 130, "data": {"key": "NOTE0001", "version": 130, "itemType": "note", "parentItem": "ITEM0001", "note": "<p>x</p>"}},
                      {"key": "ANN00001", "version": 130, "data": {"key": "ANN00001", "version": 130, "itemType": "annotation", "parentItem": "ATTORIG1", "annotationType": "highlight", "annotationText": "t", "annotationSortIndex": "00003|000100|00010"}}
                    ]
                    """.trimIndent()
                )
        )

        assertTrue(repo.syncLibrary(forceFullSync = true).isSuccess)
        assertTrue(dao.items.getValue("ITEM0001").isTrashed)
    }

    // -------------------------------------------------------------------------
    // Attachment cache invalidation on MD5 / filename change — issues #3 & #14
    // -------------------------------------------------------------------------

    @Test
    fun syncLibrary_invalidatesLocalCacheAndReportsStalePaths_whenRemoteMd5Changes() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_MD5"
        prefs.zoteroUserId = "123456"
        val invalidated = mutableListOf<String>()
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            clock = { fakeNow },
            strings = strings,
            onInvalidateCachedFiles = { paths -> invalidated.addAll(paths) }
        )

        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        repeat(5) { server.takeRequest() }

        val cachedPath = "/data/user/0/io.github.lionelsy.zoteroreader/files/pdf_cache/ATTDUAL1/Shin_2025_zh-CN_dual.pdf"
        dao.updateAttachmentCache("ATTDUAL1", cachedPath, "\"e1\"", 1000L, 10L)
        dao.updateReadProgress("ATTDUAL1", lastReadPage = 7, totalPages = 28, lastOpenedAt = 20L)
        val md5Before = dao.attachments.getValue("ATTDUAL1").md5
        assertEquals("initial_md5_v100", md5Before)

        // Remote file replaced -> md5 changes (filename unchanged).
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Last-Modified-Version", "140").setBody("[]")
        )
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Last-Modified-Version", "140").setBody("""{"collections": [], "items": []}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "140")
                .setBody("""{"ATTDUAL1": 140}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "140")
                .setBody(
                    """
                    [{"key": "ATTDUAL1", "version": 140, "data": {"key": "ATTDUAL1", "version": 140, "itemType": "attachment", "parentItem": "ITEM0001", "linkMode": "imported_file", "filename": "Shin_2025_zh-CN_dual.pdf", "contentType": "application/pdf", "md5": "replaced_md5_v140"}}]
                    """.trimIndent()
                )
        )

        assertTrue(repo.syncLibrary(forceFullSync = false).isSuccess)
        repeat(4) { server.takeRequest() }

        val updated = dao.attachments.getValue("ATTDUAL1")
        assertEquals("replaced_md5_v140", updated.md5)
        assertNull("Stale cached file pointer must be cleared", updated.localCachePath)
        assertEquals(0L, updated.cachedSizeBytes)
        assertEquals(listOf(cachedPath), invalidated)
        // Reading progress is retained because the filename is unchanged (same paper, new file).
        assertEquals(7, updated.lastReadPage)
    }

    @Test
    fun syncLibrary_keepsCache_whenMd5Unchanged_andReportsStalePath_whenDeleted() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_MD5_KEEP"
        prefs.zoteroUserId = "123456"
        val invalidated = mutableListOf<String>()
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            clock = { fakeNow },
            strings = strings,
            onInvalidateCachedFiles = { paths -> invalidated.addAll(paths) }
        )

        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        repeat(5) { server.takeRequest() }

        val cachedPath = "/data/user/0/io.github.lionelsy.zoteroreader/files/pdf_cache/ATTORIG1/Shin_2025.pdf"
        dao.updateAttachmentCache("ATTORIG1", cachedPath, "\"e2\"", 2000L, 30L)

        // Metadata-only change (title), same md5 (none) & filename -> cache must be kept.
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Last-Modified-Version", "150").setBody("[]")
        )
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Last-Modified-Version", "150").setBody("""{"collections": [], "items": []}""")
        )
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Last-Modified-Version", "150").setBody("""{"ATTORIG1": 150}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "150")
                .setBody(
                    """
                    [{"key": "ATTORIG1", "version": 150, "data": {"key": "ATTORIG1", "version": 150, "itemType": "attachment", "parentItem": "ITEM0001", "linkMode": "imported_url", "title": "Full Text PDF (renamed title)", "filename": "Shin_2025.pdf", "contentType": "application/pdf"}}]
                    """.trimIndent()
                )
        )
        assertTrue(repo.syncLibrary(forceFullSync = false).isSuccess)
        repeat(4) { server.takeRequest() }
        assertEquals(cachedPath, dao.attachments.getValue("ATTORIG1").localCachePath)
        assertTrue(invalidated.isEmpty())

        // Now the attachment is permanently deleted remotely -> /deleted path must report the stale path.
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Last-Modified-Version", "160").setBody("[]")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "160")
                .setBody("""{"collections": [], "items": ["ATTORIG1"]}""")
        )
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Last-Modified-Version", "160").setBody("[]")
        )
        assertTrue(repo.syncLibrary(forceFullSync = false).isSuccess)
        repeat(3) { server.takeRequest() }
        assertTrue(dao.attachments.getValue("ATTORIG1").isDeleted)
        assertEquals(listOf(cachedPath), invalidated)
    }

    // -------------------------------------------------------------------------
    // API key validation is serialized with sync — issue #2
    // -------------------------------------------------------------------------

    @Test
    fun verifyAndSaveApiKey_waitsForInFlightSync_andClearsCacheOnlyOnConfirmedAccountSwitch() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_MUTEX"
        prefs.zoteroUserId = "123456"
        var cacheCleared = 0
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            clock = { fakeNow },
            strings = strings,
            onAccountSwitched = { cacheCleared++; AccountSwitchCleanupReport() }
        )

        // Slow first collections response keeps syncLibrary holding syncMutex while validate starts.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "100")
                .setBodyDelay(350, TimeUnit.MILLISECONDS)
                .setBody("[]")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "100")
                .setBody("""{"collections":[],"items":[]}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "100")
                .setBody("""{"ITEM0001": 100}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "100")
                .setBody(
                    """
                    [{"key": "ITEM0001", "version": 100, "data": {"key": "ITEM0001", "version": 100, "itemType": "preprint", "title": "Account 1 Paper"}}]
                    """.trimIndent()
                )
        )
        // Last response is for verifyApiKey (/keys/current) AFTER sync completes.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {"key": "NEW_ACCOUNT_KEY", "userID": 999999, "username": "other", "access": {"user": {"library": true, "write": false}}}
                    """.trimIndent()
                )
        )

        val syncJob = async { repo.syncLibrary(forceFullSync = false) }
        withTimeout(5_000L) { while (server.requestCount < 1) delay(10L) }

        val verifyJob = async { repo.verifyApiKey("NEW_ACCOUNT_KEY") }
        val syncResult = syncJob.await()
        val verified = verifyJob.await()

        assertTrue("Sync must succeed first: ${syncResult.exceptionOrNull()}", syncResult.isSuccess)
        assertTrue("Validation must succeed after sync: ${verified.exceptionOrNull()}", verified.isSuccess)

        val req1 = server.takeRequest(5, TimeUnit.SECONDS)!!
        val req2 = server.takeRequest(5, TimeUnit.SECONDS)!!
        val req3 = server.takeRequest(5, TimeUnit.SECONDS)!!
        val req4 = server.takeRequest(5, TimeUnit.SECONDS)!!
        val req5 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/users/123456/collections", req1.requestUrl?.encodedPath)
        assertEquals("/users/123456/deleted", req2.requestUrl?.encodedPath)
        assertEquals("/users/123456/items", req3.requestUrl?.encodedPath)
        assertEquals("/users/123456/items", req4.requestUrl?.encodedPath)
        assertEquals("/keys/current", req5.requestUrl?.encodedPath)

        // Verifying ran strictly AFTER syncLibrary released syncMutex, and by itself it stored
        // nothing of the new account and cleared nothing of the old one.
        val keyInfo = verified.getOrThrow()
        assertEquals("NEW_ACCOUNT_KEY", keyInfo.key)
        assertEquals("RO_KEY_MUTEX", prefs.zoteroApiKey)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals(0, cacheCleared)
        assertEquals("The synced rows must survive verification", 1, dao.items.size)
        assertNotNull(dao.getSyncState())

        // The Key belongs to another account (999999): without the user's confirmation it is not
        // stored, and the old account's rows, watermark and PDF cache are left alone.
        // As if a full pull had been interrupted before: its retry record sits next to the error.
        prefs.lastSyncFailureWasFullRefetch = true
        val unconfirmed = repo.saveVerifiedApiKey(keyInfo, confirmedSwitchFromUserId = null)
        val asked = unconfirmed.getOrThrow() as ZoteroKeySaveOutcome.ConfirmationRequired
        assertEquals("the question names the account whose data the switch would delete", "123456", asked.currentUserId)
        assertEquals("RO_KEY_MUTEX", prefs.zoteroApiKey)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals(0, cacheCleared)
        assertEquals(1, dao.items.size)
        assertNotNull(dao.getSyncState())
        assertTrue("Nothing of the old account's sync state goes before the consent", prefs.lastSyncFailureWasFullRefetch)

        // A consent is worth only the account it names: one given for any other account is
        // refused exactly like no consent, and still nothing changes.
        val foreignConsent = repo.saveVerifiedApiKey(keyInfo, confirmedSwitchFromUserId = "555555")
        assertEquals(
            ZoteroKeySaveOutcome.ConfirmationRequired(currentUserId = "123456", currentUsername = null),
            foreignConsent.getOrThrow()
        )
        assertEquals("RO_KEY_MUTEX", prefs.zoteroApiKey)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals(0, cacheCleared)
        assertEquals(1, dao.items.size)
        assertNotNull(dao.getSyncState())
        assertTrue(prefs.lastSyncFailureWasFullRefetch)

        // Only a consent naming the configured account switches: the wipe is clean because it ran
        // after the sync released the mutex, so old account data/sync_state did not bleed back in.
        prefs.parseFailureCounts = mapOf("BROKEN1" to 1)
        prefs.parseFailureAppliedThroughVersion = 110L
        val saved = repo.saveVerifiedApiKey(keyInfo, confirmedSwitchFromUserId = "123456")
        assertEquals(
            ZoteroKeySaveOutcome.Saved(keyInfo, switchedAccount = true),
            saved.getOrThrow()
        )

        assertEquals("999999", prefs.zoteroUserId)
        assertEquals(1, cacheCleared)
        assertTrue("Library rows wiped on account switch", dao.items.isEmpty())
        assertNull(dao.getSyncState())
        assertTrue("Parse-failure streaks belong to the cleared account", prefs.parseFailureCounts.isEmpty())
        assertEquals(
            "The applied-through baseline belongs to the cleared account",
            0L,
            prefs.parseFailureAppliedThroughVersion
        )
        assertFalse(
            "The record describes the sync state of the account that was cleared",
            prefs.lastSyncFailureWasFullRefetch
        )
    }

    @Test
    fun withSyncLock_waitsForAnInFlightSync_thenClearsTheLibraryAfterItCommits() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_SYNC_LOCK"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val events = CopyOnWriteArrayList<String>()
        val requestArrived = CompletableDeferred<Unit>()
        val responseGate = CountDownLatch(1)
        val itemRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.complete(Unit)
                responseGate.await(5, TimeUnit.SECONDS)
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/deleted") -> emptyDeletedResponse(100)
                    path.endsWith("/items") && itemRequests.incrementAndGet() > 1 ->
                        jsonResponse(100, batchBody(listOf("ITEM0001" to 100)))
                    path.endsWith("/items") -> jsonResponse(100, """{"ITEM0001": 100}""")
                    else -> jsonResponse(100, "[]")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            onSyncCompleted = { events += "sync-committed" }
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        val syncJob = async { repo.syncLibrary(forceFullSync = false) }
        withTimeout(5_000L) { requestArrived.await() }
        // UNDISPATCHED runs until the first suspension: the lock is held by the in-flight sync,
        // so the wipe must suspend here instead of touching the library while sync is still open.
        val clearJob = async(start = CoroutineStart.UNDISPATCHED) {
            repo.withSyncLock {
                events += "cleared"
                dao.clearAllLibraryData()
                prefs.parseFailureCounts = emptyMap()
                prefs.lastSyncFailureWasFullRefetch = false
            }
        }
        val clearedWhileSyncWasBlocked = events.contains("cleared")
        responseGate.countDown()
        val syncResult = syncJob.await()
        clearJob.await()

        assertTrue("Sync must succeed: ${syncResult.exceptionOrNull()}", syncResult.isSuccess)
        assertFalse(
            "the wipe must wait for the in-flight sync to release the lock",
            clearedWhileSyncWasBlocked
        )
        assertEquals(listOf("sync-committed", "cleared"), events.toList())
        assertTrue("the library dropped after the sync must stay empty", dao.items.isEmpty())
        assertNull("the wipe takes the sync state with it", dao.getSyncState())
    }

    @Test
    fun saveVerifiedApiKey_sameAccountOrFirstKey_needsNoConfirmationAndClearsNothing() = runBlocking {
        var cacheCleared = 0
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            clock = { fakeNow },
            strings = strings,
            onAccountSwitched = { cacheCleared++; AccountSwitchCleanupReport() }
        )
        fun keyJson(userId: Int, username: String) =
            """{"key":"SAME-$userId","userID":$userId,"username":"$username","access":{"user":{"library":true,"write":false}}}"""

        // 1. First Key on this device (no account configured): nothing of another account exists.
        assertNull(prefs.zoteroUserId)
        server.enqueue(MockResponse().setResponseCode(200).setBody(keyJson(123456, "alice")))
        val first = repo.verifyApiKey("SAME-123456").getOrThrow()
        assertEquals(
            ZoteroKeySaveOutcome.Saved(first, switchedAccount = false),
            repo.saveVerifiedApiKey(first, confirmedSwitchFromUserId = null).getOrThrow()
        )
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals(0, cacheCleared)

        // 2. Another Key of the same account: still no switch, nothing cleared.
        server.enqueue(MockResponse().setResponseCode(200).setBody(keyJson(123456, "alice")))
        val rotated = repo.verifyApiKey("ROTATED-123456").getOrThrow()
        assertEquals(
            ZoteroKeySaveOutcome.Saved(rotated, switchedAccount = false),
            repo.saveVerifiedApiKey(rotated, confirmedSwitchFromUserId = null).getOrThrow()
        )
        assertEquals("ROTATED-123456", prefs.zoteroApiKey)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals("alice", prefs.zoteroUsername)
        assertTrue(prefs.zoteroReadOnlyVerified)
        assertEquals(0, cacheCleared)

        // The save step only stores a report verification could have produced: a Key without
        // library access, or with no Key / user at all, is refused without touching the prefs.
        val forged = ZoteroKeyInfo(
            userId = "999999",
            username = "someone-else",
            key = "NEVER_VERIFIED",
            canReadLibrary = false
        )
        assertTrue(repo.saveVerifiedApiKey(forged, confirmedSwitchFromUserId = "123456").isFailure)
        assertTrue(
            repo.saveVerifiedApiKey(forged.copy(canReadLibrary = true, key = ""), confirmedSwitchFromUserId = "123456").isFailure
        )
        assertEquals("ROTATED-123456", prefs.zoteroApiKey)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals(0, cacheCleared)
    }

    // -------------------------------------------------------------------------
    // A failed save is reported, never thrown — and never leaves the UI waiting
    // -------------------------------------------------------------------------

    private val foreignKeyInfo = ZoteroKeyInfo(
        userId = "999999",
        username = "other",
        key = "NEW_ACCOUNT_KEY",
        canReadLibrary = true
    )

    @Test
    fun saveVerifiedApiKey_aClearThatFails_comesBackAsFailure_withNothingChanged() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FAIL"
        prefs.zoteroUserId = "123456"
        var cacheCleared = 0
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            clock = { fakeNow },
            strings = strings,
            onAccountSwitched = { cacheCleared++; AccountSwitchCleanupReport() }
        )
        // Like a full disk: the first statement of the clear transaction fails, so Room rolls
        // back and every row of the previous account is still there.
        dao.failNextClearWith = IllegalStateException("disk I/O error (code 1222)")

        val result = repo.saveVerifiedApiKey(foreignKeyInfo, confirmedSwitchFromUserId = "123456")

        val error = result.exceptionOrNull()
        assertTrue("a failed save must be a failure, not an exception: $result", error is ZoteroSyncException)
        // The message is all the UI may show: it states what was left untouched and carries no
        // raw database text.
        assertEquals(
            strings[R.string.data_zotero_account_switch_key_save_failed_nothing_changed],
            error!!.message
        )
        assertNull(error.cause)
        assertFalse(error.message.orEmpty().contains("disk I/O error"))
        assertEquals("RO_KEY_FAIL", prefs.zoteroApiKey)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals(0, cacheCleared)
    }

    @Test
    fun saveVerifiedApiKey_aFailureAfterTheClear_saysThatTheLocalDataIsAlreadyGone() = runBlocking {
        val general = FailableGeneralPrefsStore()
        prefs = AppPreferences.createForTesting(generalStore = general, strings = ResourceFileAppStrings())
        prefs.zoteroApiKey = "RO_KEY_FAIL"
        prefs.zoteroUserId = "123456"
        var cacheCleared = 0
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            baseUrl = server.url("/").toString(),
            clock = { fakeNow },
            strings = strings,
            onAccountSwitched = { cacheCleared++; AccountSwitchCleanupReport() }
        )
        // The wipe and the cache clear succeed; writing the account that goes with the Key then
        // fails (one string write still goes through: the parse-failure counts).
        general.stringWritesBeforeFailure = 1

        val result = repo.saveVerifiedApiKey(foreignKeyInfo, confirmedSwitchFromUserId = "123456")

        val error = result.exceptionOrNull()
        assertTrue("a failed save must be a failure, not an exception: $result", error is ZoteroSyncException)
        // The switch is half done, and saying only "failed" would hide the loss.
        assertEquals(ZoteroAccountSwitchCopy.keySaveFailedAfterClear(strings), error!!.message)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals(1, cacheCleared)
    }

    /**
     * An in-memory general store that writes normally until it is armed: once
     * [stringWritesBeforeFailure] is set, that many string writes still succeed and every later
     * one fails, like a preferences file that can no longer be written.
     */
    private class FailableGeneralPrefsStore(
        private val backing: GeneralPrefsStore = InMemoryGeneralPrefsStore()
    ) : GeneralPrefsStore by backing {
        var stringWritesBeforeFailure: Int? = null

        override fun putString(key: String, value: String?) {
            val remaining = stringWritesBeforeFailure
            if (remaining != null) {
                if (remaining <= 0) throw IllegalStateException("Preference write failed")
                stringWritesBeforeFailure = remaining - 1
            }
            backing.putString(key, value)
        }

        override fun writeDurably(write: GeneralPrefsWrite): Boolean = try {
            write.strings.forEach { (k, v) -> if (v == null) backing.removeKeys(k) else putString(k, v) }
            write.booleans.forEach { (k, v) -> if (v == null) backing.removeKeys(k) else putBoolean(k, v) }
            write.longs.forEach { (k, v) -> if (v == null) backing.removeKeys(k) else putLong(k, v) }
            true
        } catch (_: Exception) {
            false
        }
    }

    // -------------------------------------------------------------------------
    // Security Hardening: No Redirect Leak, No Exception Cause Secret Leak,
    // Strict Numeric User ID Validation
    // -------------------------------------------------------------------------

    @Test
    fun verifyApiKey_malformedKeyResponse_neverLeaksKeyInExceptionChain() = runBlocking {
        val repo = createRepository()
        val secretKey = "SUPER_SECRET_LEAK_GUARD_8888"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"key":"$secretKey","userID":123456,"broken""")
        )

        val result = repo.verifyApiKey(secretKey)
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull()
        assertNotNull(err)
        assertNull("Raw SerializationException cause must be stripped", err!!.cause)
        assertFalse(err.message.orEmpty().contains(secretKey))
        assertFalse(err.toString().contains(secretKey))
        assertFalse(repo.syncProgress.value.errorMessage.orEmpty().contains(secretKey))
        assertNull(prefs.zoteroApiKey)
    }

    @Test
    fun verifyApiKey_rejectsNonNumericUserIdWithoutOverwritingPrefs() = runBlocking {
        prefs.zoteroApiKey = "EXISTING_GOOD_KEY"
        prefs.zoteroUserId = "123456"
        val repo = createRepository()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"key":"BAD_UID_KEY","userID":"../evil","username":"bad","access":{"user":{"library":true,"write":false}}}""")
        )

        val result = repo.verifyApiKey("BAD_UID_KEY")
        assertTrue(result.isFailure)
        assertNull(result.exceptionOrNull()?.cause)
        assertEquals("EXISTING_GOOD_KEY", prefs.zoteroApiKey)
        assertEquals("123456", prefs.zoteroUserId)
    }

    @Test
    fun zoteroClient_crossHostRedirectIsNotFollowedEvenWhenCallerEnablesRedirects() = runBlocking {
        val foreignServer = MockWebServer()
        foreignServer.start()
        try {
            val redirectEnabledClient = OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            val repo = createRepository(client = redirectEnabledClient)

            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", foreignServer.url("/keys/current").toString())
            )

            val secretKey = "NO_REDIRECT_SECRET_KEY_7777"
            val result = repo.verifyApiKey(secretKey)
            assertTrue(result.isFailure)
            assertEquals("Zotero-API-Key must NEVER be forwarded to redirect target", 0, foreignServer.requestCount)
            val errMsg = result.exceptionOrNull()?.message.orEmpty()
            assertEquals(strings[R.string.data_zotero_sync_http_request_failed], errMsg)
            assertFalse("User-facing copy must not leak transport details: $errMsg", errMsg.contains("302"))
            assertFalse("User-facing copy must not leak HTTP jargon: $errMsg", errMsg.contains("HTTP"))
            assertFalse(errMsg.contains(secretKey))
        } finally {
            foreignServer.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // Large Library Stress Test (2,600 papers, special tags, >2MB HTML notes,
    // cyclic collections, NO OneDrive configured)
    // -------------------------------------------------------------------------

    @Test
    fun syncLibrary_largeLibrary2600Items_withHugeNotesCyclesSpecialTagsAndNoOneDrive() = runBlocking {
        // Explicitly verify OneDrive is completely unconfigured.
        assertNull(prefs.oneDriveClientId)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertEquals("", prefs.localStorageMirrorPath)

        prefs.zoteroApiKey = "RO_KEY_LARGE_2600"
        prefs.zoteroUserId = "654321"
        val repo = createRepository()

        // 1. Collections page: 30 nested collections including a 3-node cycle and a self-loop
        val colJsonEntries = buildList {
            add("""{"key":"COL_ROOT","version":200,"data":{"key":"COL_ROOT","version":200,"name":"World Models","parentCollection":false}}""")
            for (i in 1..25) {
                val parent = if (i == 1) "COL_ROOT" else "COL_%02d".format(i - 1)
                add("""{"key":"COL_%02d","version":200,"data":{"key":"COL_%02d","version":200,"name":"Sub $i","parentCollection":"$parent"}}""".format(i, i))
            }
            add("""{"key":"COL_CYC_A","version":200,"data":{"key":"COL_CYC_A","version":200,"name":"Cycle A","parentCollection":"COL_CYC_C"}}""")
            add("""{"key":"COL_CYC_B","version":200,"data":{"key":"COL_CYC_B","version":200,"name":"Cycle B","parentCollection":"COL_CYC_A"}}""")
            add("""{"key":"COL_CYC_C","version":200,"data":{"key":"COL_CYC_C","version":200,"name":"Cycle C","parentCollection":"COL_CYC_B"}}""")
            add("""{"key":"COL_SELF","version":200,"data":{"key":"COL_SELF","version":200,"name":"Self Loop","parentCollection":"COL_SELF"}}""")
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "200")
                .addHeader("Total-Results", colJsonEntries.size.toString())
                .setBody(colJsonEntries.joinToString(prefix = "[", postfix = "]"))
        )

        // 1b. /deleted is unconditional and runs before the item batches.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "200")
                .setBody("""{"collections":[],"items":[]}""")
        )

        // 2. Versions map: 2,600 items + 5 oversized 2.8MB base64 notes + 50 attachments = 2,655 keys
        val totalPapers = 2_600
        val paperKeys = (1..totalPapers).map { idx -> "PAPER%04d".format(idx) }
        val hugeNoteKeys = (1..5).map { idx -> "HNOTE%03d".format(idx) }
        val attKeys = (1..50).map { idx -> "ATTPDF%03d".format(idx) }
        val allKeys = paperKeys + hugeNoteKeys + attKeys
        val versionsBody = allKeys.joinToString(prefix = "{", postfix = "}") { "\"$it\": 200" }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "200")
                .setBody(versionsBody)
        )

        // 3. Enqueue 50-key item batches (with PHP `"meta": []`, `#世界模型` tags, `filter_box` tag, and 2.8MB notes)
        val hugeBase64 = "B".repeat(2_800_000)
        for (chunk in allKeys.chunked(ZoteroApiConstants.ITEM_KEY_BATCH_SIZE)) {
            val batchJson = chunk.joinToString(prefix = "[", postfix = "]") { key ->
                when {
                    key.startsWith("PAPER") -> {
                        val idx = key.removePrefix("PAPER").toInt()
                        val colKey = if (idx % 3 == 0) "COL_CYC_A" else "COL_%02d".format((idx % 25) + 1)
                        val dateAdded = "2025-05-%02dT00:00:00Z".format((idx % 28) + 1)
                        val extraTag = if (idx == 1) """,{"tag":"filter_box"}""" else ""
                        """
                        {
                          "key": "$key",
                          "version": 200,
                          "meta": [],
                          "data": {
                            "key": "$key",
                            "version": 200,
                            "itemType": "journalArticle",
                            "title": "World Model Paper #$idx (#世界模型)",
                            "creators": [{"creatorType": "author", "firstName": "Alice", "lastName": "Researcher$idx"}],
                            "publicationTitle": "NeurIPS 2025",
                            "date": "2025-05-01",
                            "dateAdded": "$dateAdded",
                            "collections": ["$colKey"],
                            "tags": [{"tag": "#世界模型"}, {"tag": "AutoTag$idx", "type": 1}$extraTag]
                          }
                        }
                        """.trimIndent()
                    }
                    key.startsWith("HNOTE") -> {
                        val idx = key.removePrefix("HNOTE").toInt()
                        val parent = "PAPER%04d".format(idx)
                        val noteHtml = "<h1>超大笔记 $idx</h1><p>关键检索词：世界模型基准</p><img src=\\\"data:image/png;base64,$hugeBase64\\\" />"
                        """
                        {
                          "key": "$key",
                          "version": 200,
                          "meta": [],
                          "data": {
                            "key": "$key",
                            "version": 200,
                            "itemType": "note",
                            "parentItem": "$parent",
                            "note": "$noteHtml",
                            "dateAdded": "2025-05-10T00:00:00Z",
                            "dateModified": "2025-05-10T01:00:00Z"
                          }
                        }
                        """.trimIndent()
                    }
                    else -> {
                        val idx = key.removePrefix("ATTPDF").toInt()
                        val parent = "PAPER%04d".format(idx)
                        val dualSuffix = if (idx % 2 == 0) "_zh-CN_dual.pdf" else ".pdf"
                        """
                        {
                          "key": "$key",
                          "version": 200,
                          "meta": [],
                          "data": {
                            "key": "$key",
                            "version": 200,
                            "itemType": "attachment",
                            "parentItem": "$parent",
                            "linkMode": "imported_file",
                            "filename": "Paper_$idx$dualSuffix",
                            "contentType": "application/pdf",
                            "tags": []
                          }
                        }
                        """.trimIndent()
                    }
                }
            }
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Last-Modified-Version", "200")
                    .setBody(batchJson)
            )
        }

        val result = repo.syncLibrary(forceFullSync = false)
        assertTrue("Expected 2,600-item pure Zotero sync to succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
        assertEquals(totalPapers, dao.countActiveItems())
        assertEquals(totalPapers, dao.getSyncState()?.totalItemsSynced)
        assertEquals(200L, dao.getSyncState()?.libraryVersion)
        assertEquals(5, dao.notes.size)
        assertEquals(50, dao.attachments.size)
        assertEquals(totalPapers, dao.ftsEntries.size)

        // Verify lightweight FTS rebuild & active item count avoided full-table materialization.
        assertEquals("rebuildFtsIndex must not load full NoteEntity rows", 0, dao.getAllActiveNotesCalls)
        assertEquals("syncLibrary must use SQL COUNT(*) instead of getAllActiveItems()", 0, dao.getAllActiveItemsCalls)

        // Verify huge notes were sanitized safely and indexed for FTS without base64 bloat.
        val hugeNote = dao.notes.getValue("HNOTE001")
        assertTrue(hugeNote.htmlContent.length <= ZoteroJsonParser.MAX_STORED_NOTE_HTML_CHARS)
        assertTrue(hugeNote.plainText.contains("世界模型基准"))
        assertFalse(hugeNote.plainText.contains("BBBB".repeat(16)))
        val ftsPaper1 = dao.ftsEntries.first { it.itemKey == "PAPER0001" }
        assertTrue(ftsPaper1.tagsText.contains("#世界模型"))
        assertTrue(ftsPaper1.notesText.contains("世界模型基准"))

        // Verify self-loop collection was sanitized and cyclic collections traverse safely.
        assertNull(dao.collections.getValue("COL_SELF").parentKey)
        val cycleTree = dao.getCollectionTreeKeys("COL_CYC_A")
        assertEquals(setOf("COL_CYC_A", "COL_CYC_B", "COL_CYC_C"), cycleTree.toSet())

        // Verify OneDrive stayed completely untouched.
        assertNull(prefs.oneDriveClientId)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
    }

    // -------------------------------------------------------------------------
    // Incremental sync: retry, checkpoint/resume, watermark monotonicity,
    // trash/deleted ordering, incremental FTS equivalence
    // -------------------------------------------------------------------------

    @Test
    fun syncLibrary_http429HonoursRetryAfterAndRecovers() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_429"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            maxRetries = 6,
            minDelayMs = 10L,
            baseDelayMs = 10L,
            // Deliberately far below the 1-second Retry-After. The elapsed-time assertion below
            // then distinguishes "header honoured" from "clamped to the 100ms local ceiling".
            maxDelayMs = 100L,
            minRequestIntervalMs = 0L
        )

        val keys = (0 until 60).map { idx -> "R%03d".format(idx) }
        val versionsJson = keys.mapIndexed { idx, key -> "\"$key\": ${200 + idx}" }
            .joinToString(prefix = "{", postfix = "}")
        val firstChunk = keys.take(50).mapIndexed { idx, key -> key to (200 + idx) }
        val secondChunk = keys.drop(50).mapIndexed { idx, key -> key to (250 + idx) }

        server.enqueue(jsonResponse(300, "[]"))
        server.enqueue(emptyDeletedResponse(300))
        server.enqueue(jsonResponse(300, versionsJson))
        server.enqueue(
            MockResponse().setResponseCode(429).addHeader("Retry-After", "1").setBody("slow down")
        )
        server.enqueue(jsonResponse(300, batchBody(firstChunk)))
        server.enqueue(jsonResponse(300, batchBody(secondChunk)))

        val seen = mutableListOf<SyncProgress>()
        val collector = launch(Dispatchers.Unconfined) {
            repo.syncProgress.collect { seen.add(it) }
        }
        val startedAtNanos = System.nanoTime()
        val result: Result<SyncOutcome> = try {
            repo.syncLibraryWithResult(forceFullSync = false)
        } finally {
            collector.cancel()
        }
        val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L

        assertTrue("Expected success after 429 retry: ${result.exceptionOrNull()}", result.isSuccess)
        // The 429 asked for 1s; a base-delay fallback would have waited only ~10ms.
        assertTrue("Expected Retry-After to be honoured (elapsed ${elapsedMs}ms)", elapsedMs >= 900L)
        assertEquals(6, server.requestCount)

        val requests = (1..6).map { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertEquals("/users/123456/collections", requests[0].requestUrl?.encodedPath)
        assertEquals("/users/123456/deleted", requests[1].requestUrl?.encodedPath)
        assertEquals("/users/123456/items", requests[2].requestUrl?.encodedPath)
        assertEquals("/users/123456/items", requests[3].requestUrl?.encodedPath)
        assertEquals("/users/123456/items", requests[4].requestUrl?.encodedPath)
        assertEquals("/users/123456/items", requests[5].requestUrl?.encodedPath)
        // The retry re-issues the exact same key batch (no keys skipped, no duplicates).
        assertEquals(
            requests[3].requestUrl?.queryParameter("itemKey"),
            requests[4].requestUrl?.queryParameter("itemKey")
        )
        assertEquals("RO_KEY_429", requests[4].getHeader("Zotero-API-Key"))

        assertTrue(
            "Expected a rate-limit retry overlay, got: ${seen.map { it.message }.distinct()}",
            seen.any {
                it.retryAttempt == 1 &&
                    it.retryDelaySeconds == 1 &&
                    it.message == strings.plural(
                        R.plurals.data_zotero_sync_retry_rate_limited,
                        1,
                        1,
                        1,
                        6
                    )
            }
        )

        val progress = repo.syncProgress.value
        assertEquals(SyncStage.COMPLETED, progress.stage)
        assertFalse(progress.isRunning)
        assertEquals(0, progress.retryAttempt)
        assertEquals(60, progress.currentCount)
        assertEquals(60, progress.totalCount)
        assertEquals(
            60,
            progress.papersChanged + progress.notesChanged +
                progress.attachmentsChanged + progress.annotationsChanged
        )
        assertTrue(progress.isFullSync)
        assertEquals(0L, progress.fromVersion)
        assertEquals(300L, progress.toVersion)
        assertEquals(300L, dao.getSyncState()!!.libraryVersion)

        val outcome = result.getOrThrow()
        assertEquals(60, outcome.processedCount)
        assertEquals(60, outcome.changedTotal)
        assertEquals(0L, outcome.fromVersion)
        assertEquals(300L, outcome.toVersion)
    }

    @Test
    fun syncLibrary_http503HonoursBackoffHeaderWhenRetryAfterIsMissing() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_BACKOFF"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            maxRetries = 2,
            minDelayMs = 10L,
            baseDelayMs = 10L,
            // Deliberately far below the 1-second server hint: a server hint must not be
            // clamped to the local exponential ceiling, or the next request hits early.
            maxDelayMs = 100L,
            minRequestIntervalMs = 0L
        )

        server.enqueue(jsonResponse(150, "[]"))
        server.enqueue(emptyDeletedResponse(150))
        server.enqueue(jsonResponse(150, """{"ITEM0001": 150}"""))
        // 503 without Retry-After: the Zotero `Backoff` header is the only server hint.
        server.enqueue(
            MockResponse().setResponseCode(503).addHeader("Backoff", "1").setBody("busy")
        )
        server.enqueue(jsonResponse(200, batchBody(listOf("ITEM0001" to 150))))

        val seen = mutableListOf<SyncProgress>()
        val collector = launch(Dispatchers.Unconfined) {
            repo.syncProgress.collect { seen.add(it) }
        }
        val startedAtNanos = System.nanoTime()
        val result: Result<SyncOutcome> = try {
            repo.syncLibraryWithResult(forceFullSync = false)
        } finally {
            collector.cancel()
        }
        val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L

        assertTrue("Expected success after 503 retry: ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue("Expected Backoff to be honoured (elapsed ${elapsedMs}ms)", elapsedMs >= 900L)
        assertTrue(
            "Expected a server-busy retry overlay, got: ${seen.map { it.message }.distinct()}",
            seen.any {
                it.retryAttempt == 1 &&
                    it.retryDelaySeconds == 1 &&
                    it.message == strings.plural(
                        R.plurals.data_zotero_sync_retry_server_busy,
                        1,
                        1,
                        1,
                        2
                    )
            }
        )
        assertEquals(5, server.requestCount)
        assertEquals(150L, dao.getSyncState()!!.libraryVersion)
    }

    @Test
    fun syncLibrary_successBackoffIsVisibleAndHonoured() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_SUCCESS_BACKOFF"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            minDelayMs = 10L,
            baseDelayMs = 10L,
            maxDelayMs = 1_500L,
            minRequestIntervalMs = 0L
        )

        // Zotero may put Backoff on a successful response; the next request must wait and the
        // UI must show a cooldown instead of a frozen progress line.
        server.enqueue(jsonResponse(200, "[]").addHeader("Backoff", "1"))
        server.enqueue(emptyDeletedResponse(200))
        server.enqueue(jsonResponse(200, """{"ITEM0001": 150}"""))
        server.enqueue(jsonResponse(200, batchBody(listOf("ITEM0001" to 150))))

        val seen = mutableListOf<SyncProgress>()
        val collector = launch(Dispatchers.Unconfined) {
            repo.syncProgress.collect { seen.add(it) }
        }
        val startedAtNanos = System.nanoTime()
        val result: Result<SyncOutcome> = try {
            repo.syncLibraryWithResult(forceFullSync = false)
        } finally {
            collector.cancel()
        }
        val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L

        assertTrue("Expected successful sync: ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue("Expected successful Backoff to be honoured (elapsed ${elapsedMs}ms)", elapsedMs >= 900L)
        assertTrue(
            "Expected a visible cooldown overlay, got: ${seen.map { it.message }.distinct()}",
            seen.any {
                it.cooldownSeconds == 1 &&
                    it.message == strings[R.string.data_zotero_sync_cooldown]
            }
        )
        assertEquals(4, server.requestCount)
    }

    @Test
    fun syncLibrary_successBackoffCooldownIsNotClearedByNextProgress() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_SUCCESS_BACKOFF_CONTINUOUS"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            minDelayMs = 10L,
            baseDelayMs = 10L,
            maxDelayMs = 1_500L,
            minRequestIntervalMs = 0L
        )

        // The successful collections response asks for a one-second cooldown. The overlay must
        // stay visible for the whole wait instead of being overwritten by the next stage line.
        server.enqueue(jsonResponse(200, "[]").addHeader("Backoff", "1"))
        server.enqueue(emptyDeletedResponse(200))
        server.enqueue(jsonResponse(200, """{"ITEM0001": 150}"""))
        server.enqueue(jsonResponse(200, batchBody(listOf("ITEM0001" to 150))))

        val seen = mutableListOf<Pair<SyncProgress, Long>>()
        val collector = launch(Dispatchers.Unconfined) {
            repo.syncProgress.collect { seen.add(it to System.nanoTime()) }
        }
        val result: Result<SyncOutcome> = try {
            repo.syncLibraryWithResult(forceFullSync = false)
        } finally {
            collector.cancel()
        }

        assertTrue("Expected successful sync: ${result.exceptionOrNull()}", result.isSuccess)
        val cooldownMessage = strings[R.string.data_zotero_sync_cooldown]
        assertTrue(
            "Expected a visible 1s cooldown overlay, got: ${seen.map { it.first.message }.distinct()}",
            seen.any {
                it.first.cooldownSeconds == 1 && it.first.message == cooldownMessage
            }
        )

        val cooldownEmissions = seen.withIndex().filter { it.value.first.cooldownSeconds > 0 }
        assertTrue("Expected at least one cooldown emission", cooldownEmissions.isNotEmpty())
        for ((index, emission) in cooldownEmissions) {
            val cleared = seen.drop(index + 1).firstOrNull { it.first.cooldownSeconds == 0 }
            assertNotNull("Cooldown overlay was never cleared", cleared)
            val gapMs = (cleared!!.second - emission.second) / 1_000_000L
            assertTrue(
                "Cooldown overlay cleared after ${gapMs}ms instead of the ~1s Backoff wait; " +
                    "observed stages: ${seen.map { "${it.first.stage}:${it.first.cooldownSeconds}" }}",
                gapMs >= 800L
            )
        }
        assertEquals(4, server.requestCount)
    }

    @Test
    fun syncLibrary_successBackoffBeyondCeilingFailsFastInsteadOfHittingServerEarly() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_SUCCESS_BACKOFF_LONG"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            minDelayMs = 10L,
            baseDelayMs = 10L,
            maxDelayMs = 100L,
            maxServerHintSeconds = 5L,
            minRequestIntervalMs = 0L
        )

        server.enqueue(jsonResponse(200, "[]").addHeader("Backoff", "120"))

        val result = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertEquals(
            "Expected a cooldown-too-long message, got: $message",
            strings.format(
                R.string.data_zotero_sync_failed,
                strings[R.string.data_zotero_sync_cooldown_too_long]
            ),
            message
        )
        assertFalse("User copy must not leak HTTP status", message.contains("HTTP"))
        assertEquals("Must not issue the next request early", 1, server.requestCount)
    }

    @Test
    fun syncLibrary_http429WithTooLongRetryAfterFailsFastAndKeepsWatermark() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_429_LONG"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            minDelayMs = 10L,
            baseDelayMs = 10L,
            maxDelayMs = 50L,
            minRequestIntervalMs = 0L
        )

        server.enqueue(jsonResponse(200, "[]"))
        server.enqueue(emptyDeletedResponse(200))
        server.enqueue(jsonResponse(200, """{"R000": 150}"""))
        server.enqueue(
            MockResponse().setResponseCode(429).addHeader("Retry-After", "120").setBody("too long")
        )

        val result = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(result.isFailure)
        assertEquals(4, server.requestCount)

        val progress = repo.syncProgress.value
        assertEquals(SyncStage.ERROR, progress.stage)
        assertFalse(progress.isRunning)
        val failedRateLimited = strings.format(
            R.string.data_zotero_sync_failed,
            strings[R.string.data_zotero_sync_http_rate_limited]
        )
        assertEquals(
            "Expected rate-limit wording without HTTP jargon: ${progress.message}",
            failedRateLimited,
            progress.message
        )
        assertFalse(
            "HTTP codes are diagnostics, not user-facing vocabulary: ${progress.message}",
            progress.message.contains("HTTP")
        )
        assertTrue(
            progress.message.startsWith(
                strings.raw(R.string.data_zotero_sync_failed).substringBefore("%1\$s")
            )
        )
        assertEquals(0L, dao.getSyncState()!!.libraryVersion)
        assertNotNull(dao.getSyncState()!!.lastError)
    }

    @Test
    fun syncLibrary_longSuccessBackoffIsRememberedAndBlocksTheNextAttempt() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_LONG_BACKOFF"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            minDelayMs = 10L,
            baseDelayMs = 10L,
            maxDelayMs = 100L,
            maxServerHintSeconds = 5L,
            minRequestIntervalMs = 0L
        )
        var fakeNanos = 0L
        repo.nanoTime = { fakeNanos }

        server.enqueue(jsonResponse(200, "[]").addHeader("Backoff", "120"))
        val first = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(first.isFailure)
        assertEquals(1, server.requestCount)
        assertEquals(
            strings[R.string.data_zotero_sync_cooldown_too_long],
            dao.getSyncState()!!.lastError
        )

        // Still well inside the 120s the server asked for: the next attempt must fail fast
        // without issuing a request, and report the remaining time.
        fakeNanos += 30_000L * 1_000_000L
        fakeNow += 30_000L
        server.enqueue(jsonResponse(150, "[]"))
        server.enqueue(emptyDeletedResponse(150))
        server.enqueue(jsonResponse(150, "{}"))

        val second = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("Second attempt must fail during the cooldown: $second", second.isFailure)
        assertEquals("Cooldown must not issue any request", 1, server.requestCount)
        val message = second.exceptionOrNull()?.message.orEmpty()
        assertTrue("Expected remaining cooldown in message, got: $message", message.contains("90"))
        assertTrue(
            "Expected the sync-failed prefix, got: $message",
            message.startsWith(strings.raw(R.string.data_zotero_sync_failed).substringBefore("%1\$s"))
        )
        val progress = repo.syncProgress.value
        assertEquals(SyncStage.ERROR, progress.stage)
        assertFalse(progress.isRunning)
        assertEquals(message, progress.message)
        assertEquals(message, progress.errorMessage)
        assertEquals(
            "Early exit must not overwrite the first failure's reason",
            strings[R.string.data_zotero_sync_cooldown_too_long],
            dao.getSyncState()!!.lastError
        )

        // Once the server's requested wait has elapsed the next run is allowed through.
        fakeNanos += 91_000L * 1_000_000L
        fakeNow += 91_000L
        server.enqueue(jsonResponse(150, "[]"))
        server.enqueue(emptyDeletedResponse(150))
        server.enqueue(jsonResponse(150, "{}"))

        val third = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("Run after the cooldown must succeed: ${third.exceptionOrNull()}", third.isSuccess)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun syncLibrary_longRetryAfterOn429IsRememberedAndBlocksTheNextAttempt() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_LONG_RETRY_AFTER"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            minDelayMs = 10L,
            baseDelayMs = 10L,
            maxDelayMs = 100L,
            maxServerHintSeconds = 5L,
            minRequestIntervalMs = 0L
        )
        var fakeNanos = 0L
        repo.nanoTime = { fakeNanos }

        server.enqueue(jsonResponse(150, "[]"))
        server.enqueue(emptyDeletedResponse(150))
        server.enqueue(jsonResponse(150, """{"R000": 150}"""))
        server.enqueue(
            MockResponse().setResponseCode(429).addHeader("Retry-After", "120").setBody("slow down")
        )

        val first = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(first.isFailure)
        assertEquals(4, server.requestCount)
        assertEquals(
            strings[R.string.data_zotero_sync_http_rate_limited],
            dao.getSyncState()!!.lastError
        )

        fakeNanos += 10_000L * 1_000_000L
        fakeNow += 10_000L
        server.enqueue(jsonResponse(150, "[]"))
        server.enqueue(emptyDeletedResponse(150))
        server.enqueue(jsonResponse(150, "{}"))

        val second = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("Second attempt must fail during the cooldown: $second", second.isFailure)
        assertEquals("Cooldown must not issue any request", 4, server.requestCount)
        val message = second.exceptionOrNull()?.message.orEmpty()
        assertTrue("Expected remaining cooldown in message, got: $message", message.contains("110"))
        assertTrue(
            "Expected the sync-failed prefix, got: $message",
            message.startsWith(strings.raw(R.string.data_zotero_sync_failed).substringBefore("%1\$s"))
        )
        val progress = repo.syncProgress.value
        assertEquals(SyncStage.ERROR, progress.stage)
        assertFalse(progress.isRunning)
        assertEquals(message, progress.message)
        assertEquals(message, progress.errorMessage)
        assertEquals(
            "Early exit must not overwrite the first failure's reason",
            strings[R.string.data_zotero_sync_http_rate_limited],
            dao.getSyncState()!!.lastError
        )

        fakeNanos += 111_000L * 1_000_000L
        fakeNow += 111_000L
        server.enqueue(jsonResponse(150, "[]"))
        server.enqueue(emptyDeletedResponse(150))
        server.enqueue(jsonResponse(150, "{}"))

        val third = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("Run after the cooldown must succeed: ${third.exceptionOrNull()}", third.isSuccess)
        assertEquals(7, server.requestCount)
    }

    @Test
    fun syncLibrary_serverHintAtCeilingIsNotRememberedAsLongCooldown() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_BACKOFF_AT_CEILING"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            minDelayMs = 10L,
            baseDelayMs = 10L,
            maxDelayMs = 100L,
            maxServerHintSeconds = 1L,
            minRequestIntervalMs = 0L
        )

        server.enqueue(jsonResponse(150, "[]").addHeader("Backoff", "1"))
        server.enqueue(emptyDeletedResponse(150))
        server.enqueue(jsonResponse(150, "{}"))

        val first = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("Hint at the ceiling must be accepted: ${first.exceptionOrNull()}", first.isSuccess)
        assertEquals(3, server.requestCount)

        server.enqueue(jsonResponse(150, "[]"))
        server.enqueue(emptyDeletedResponse(150))
        server.enqueue(jsonResponse(150, "{}"))

        val second = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(
            "Hint at the ceiling must not block the next run: ${second.exceptionOrNull()}",
            second.isSuccess
        )
        assertEquals(6, server.requestCount)
    }

    @Test
    fun syncLibrary_networkFailureMidway_savesCheckpointAndResumesWithoutRefetch() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_RESUME"
        prefs.zoteroUserId = "123456"
        // Simulate a mid-sync network drop deterministically at the HTTP-client layer. MockWebServer
        // socket policies are unreliable on a pooled keep-alive connection (DISCONNECT_AT_START is
        // ignored and yields an empty 200), so fail the second item batch with an IOException
        // before it reaches the server: the repository must retry it and then fail.
        val networkDropEnabled = AtomicBoolean(true)
        val failedAttempts = AtomicInteger()
        val flakyClient = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val request = chain.request()
                val itemKeys = request.url.queryParameter("itemKey").orEmpty()
                if (networkDropEnabled.get() && "K050" in itemKeys) {
                    failedAttempts.incrementAndGet()
                    throw IOException("simulated network drop")
                }
                chain.proceed(request)
            }
            .build()
        val repo = createRepository(flakyClient)
        repo.retryPolicy = SyncRetryPolicy(
            maxRetries = 6,
            minDelayMs = 5L,
            baseDelayMs = 5L,
            maxDelayMs = 20L,
            minRequestIntervalMs = 0L
        )

        val keys = (0 until 120).map { idx -> "K%03d".format(idx) }
        val versionsJson = keys.mapIndexed { idx, key -> "\"$key\": ${1000 + idx}" }
            .joinToString(prefix = "{", postfix = "}")

        server.enqueue(jsonResponse(3000, "[]"))
        server.enqueue(emptyDeletedResponse(3000))
        server.enqueue(jsonResponse(3000, versionsJson))
        server.enqueue(
            jsonResponse(3000, batchBody(keys.take(50).mapIndexed { i, key -> key to (1000 + i) }))
        )

        val first = repo.syncLibrary(forceFullSync = false)
        assertTrue("Expected interrupted sync to fail: $first", first.isFailure)
        // The dropped batch was attempted once plus `maxRetries` (6) times and never hit the server.
        assertEquals(7, failedAttempts.get())
        assertEquals(4, server.requestCount)
        repeat(4) { server.takeRequest(5, TimeUnit.SECONDS) }
        networkDropEnabled.set(false)

        val stateAfterFirst = dao.getSyncState()!!
        // Only the persisted prefix counts: next unpersisted version 1050 -> checkpoint 1049.
        assertEquals(1049L, stateAfterFirst.libraryVersion)
        assertEquals(0L, stateAfterFirst.lastSyncTimestamp)
        assertNotNull(stateAfterFirst.lastError)

        val progressAfterFirst = repo.syncProgress.value
        assertEquals(SyncStage.ERROR, progressAfterFirst.stage)
        assertFalse(progressAfterFirst.isRunning)
        assertEquals(50, progressAfterFirst.currentCount)
        assertEquals(120, progressAfterFirst.totalCount)
        assertEquals(
            strings[R.string.data_zotero_sync_connection_failed]
                .let { failure ->
                    strings.format(
                        R.string.data_zotero_sync_incomplete_progress_saved,
                        50,
                        120,
                        failure
                    )
                },
            progressAfterFirst.message
        )
        assertEquals(1049L, progressAfterFirst.toVersion)
        assertFalse(
            "A routine sync that failed is not a re-fetch everything; Retry must stay incremental",
            prefs.lastSyncFailureWasFullRefetch
        )

        // Second run resumes from 1049 and only re-fetches the 70 unpersisted keys.
        fakeNow = 1_741_333_333_000L
        val remaining = keys.drop(50)
        val remainingVersions = remaining.mapIndexed { idx, key -> "\"$key\": ${1050 + idx}" }
            .joinToString(prefix = "{", postfix = "}")
        server.enqueue(jsonResponse(3000, "[]"))
        server.enqueue(emptyDeletedResponse(3000))
        server.enqueue(jsonResponse(3000, remainingVersions))
        server.enqueue(
            jsonResponse(3000, batchBody(remaining.take(50).mapIndexed { i, key -> key to (1050 + i) }))
        )
        server.enqueue(
            jsonResponse(3000, batchBody(remaining.drop(50).mapIndexed { i, key -> key to (1100 + i) }))
        )

        val second = repo.syncLibrary(forceFullSync = false)
        assertTrue("Expected resumed sync success: ${second.exceptionOrNull()}", second.isSuccess)

        val secondRun = (1..5).map { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertEquals("/users/123456/collections", secondRun[0].requestUrl?.encodedPath)
        assertEquals("/users/123456/deleted", secondRun[1].requestUrl?.encodedPath)
        assertEquals("1049", secondRun[2].requestUrl?.queryParameter("since"))
        val resumedKeys = (
            secondRun[3].requestUrl?.queryParameter("itemKey").orEmpty() + "," +
                secondRun[4].requestUrl?.queryParameter("itemKey").orEmpty()
            ).split(",")
        assertEquals(remaining, resumedKeys)
        assertTrue(resumedKeys.none { it in keys.take(50) })

        val finalState = dao.getSyncState()!!
        assertEquals(3000L, finalState.libraryVersion)
        assertNull(finalState.lastError)
        assertEquals(fakeNow, finalState.lastSyncTimestamp)
        assertEquals(120, dao.items.size)
    }

    @Test
    fun syncLibrary_watermarkNeverRegresses_acrossLowerHeadersFailuresAndCheckpoints() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_WM"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            maxRetries = 6,
            minDelayMs = 5L,
            baseDelayMs = 5L,
            maxDelayMs = 20L,
            minRequestIntervalMs = 0L
        )

        // (a) Seed at v100.
        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        repeat(5) { server.takeRequest(5, TimeUnit.SECONDS) }
        val seededAt = dao.getSyncState()!!.lastSyncTimestamp

        // (b) Server reports a LOWER version than the persisted watermark -> never regress.
        server.enqueue(jsonResponse(90, "[]"))
        server.enqueue(emptyDeletedResponse(90))
        server.enqueue(jsonResponse(90, "[]"))
        assertTrue(repo.syncLibrary().isSuccess)
        assertEquals(100L, dao.getSyncState()!!.libraryVersion)
        // Drain this run so the request-index assertions in (e) only see (e)'s own requests.
        repeat(3) { server.takeRequest(5, TimeUnit.SECONDS) }

        // (c) Deterministic failure keeps the watermark and the last successful timestamp.
        server.enqueue(jsonResponse(100, "[]"))
        server.enqueue(emptyDeletedResponse(100))
        server.enqueue(MockResponse().setResponseCode(401).setBody("denied"))
        assertTrue(repo.syncLibrary().isFailure)
        val afterFailure = dao.getSyncState()!!
        assertEquals(100L, afterFailure.libraryVersion)
        assertEquals(seededAt, afterFailure.lastSyncTimestamp)
        assertNotNull(afterFailure.lastError)
        repeat(3) { server.takeRequest(5, TimeUnit.SECONDS) }

        // (d) 50 keys persist, the 51st batch fails -> checkpoint = min(200 - 1, 300) = 199.
        val headKeys = (1..50).map { idx -> "W%03d".format(idx) }
        val tailKey = "W051"
        val versionedKeys = headKeys.mapIndexed { idx, key -> key to (150 + idx) } + (tailKey to 200)
        val versionsJson = versionedKeys.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        server.enqueue(jsonResponse(300, "[]"))
        server.enqueue(emptyDeletedResponse(300))
        server.enqueue(jsonResponse(300, versionsJson))
        server.enqueue(jsonResponse(300, batchBody(versionedKeys.take(50))))
        repeat(7) { server.enqueue(MockResponse().setResponseCode(500).setBody("boom")) }

        assertTrue(repo.syncLibrary(forceFullSync = false).isFailure)
        val afterCheckpointFailure = dao.getSyncState()!!
        // NOT the pre-run 100: the catch path re-reads the row written by the persisted batch.
        assertEquals(199L, afterCheckpointFailure.libraryVersion)
        assertEquals(seededAt, afterCheckpointFailure.lastSyncTimestamp)
        repeat(11) { server.takeRequest(5, TimeUnit.SECONDS) }

        // (e) Resume from 199 and request only the tail key.
        server.enqueue(jsonResponse(300, "[]"))
        server.enqueue(emptyDeletedResponse(300))
        server.enqueue(jsonResponse(300, """{"$tailKey": 200}"""))
        server.enqueue(jsonResponse(300, batchBody(listOf(tailKey to 200))))
        assertTrue(repo.syncLibrary(forceFullSync = false).isSuccess)

        val resumeRun = (1..4).map { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertEquals("199", resumeRun[2].requestUrl?.queryParameter("since"))
        assertEquals(tailKey, resumeRun[3].requestUrl?.queryParameter("itemKey"))
        assertEquals(300L, dao.getSyncState()!!.libraryVersion)
    }

    @Test
    fun syncLibrary_trashViaVersionsPayload_andDeletedRunsFirstEvenAtZeroWatermark() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_TRASH_ORDER"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        // `enqueueFullSyncResponses()` paginates collections (Total-Results: 2), so run 1 is:
        // collections page 1 -> collections page 2 -> /deleted -> versions -> one item batch.
        // `/deleted` must still come BEFORE every item batch even at watermark 0.
        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        val firstRun = (1..5).map { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertEquals("/users/123456/collections", firstRun[0].requestUrl?.encodedPath)
        assertEquals("0", firstRun[0].requestUrl?.queryParameter("start"))
        assertEquals("/users/123456/collections", firstRun[1].requestUrl?.encodedPath)
        assertEquals("1", firstRun[1].requestUrl?.queryParameter("start"))
        assertEquals("/users/123456/deleted", firstRun[2].requestUrl?.encodedPath)
        assertEquals("0", firstRun[2].requestUrl?.queryParameter("since"))
        assertEquals("/users/123456/items", firstRun[3].requestUrl?.encodedPath)
        assertEquals("versions", firstRun[3].requestUrl?.queryParameter("format"))
        assertEquals("/users/123456/items", firstRun[4].requestUrl?.encodedPath)
        assertEquals(100L, dao.getSyncState()!!.libraryVersion)

        // Run 2: trash ITEM0001 + ATTDUAL1 through `deleted: true` payloads.
        server.enqueue(jsonResponse(120, "[]"))
        server.enqueue(emptyDeletedResponse(120))
        server.enqueue(jsonResponse(120, """{"ITEM0001": 120, "ATTDUAL1": 120}"""))
        server.enqueue(
            jsonResponse(
                120,
                """
                [
                  {"key": "ITEM0001", "version": 120, "data": {"key": "ITEM0001", "version": 120, "itemType": "preprint", "title": "Adaptive Speculative Decoding", "deleted": true}},
                  {"key": "ATTDUAL1", "version": 120, "data": {"key": "ATTDUAL1", "version": 120, "itemType": "attachment", "parentItem": "ITEM0001", "linkMode": "imported_file", "filename": "Shin_2025_zh-CN_dual.pdf", "contentType": "application/pdf", "deleted": true}}
                ]
                """.trimIndent()
            )
        )
        assertTrue(repo.syncLibrary().isSuccess)
        assertTrue(dao.items.getValue("ITEM0001").isTrashed)
        assertTrue(dao.attachments.getValue("ATTDUAL1").isDeleted)
        assertTrue(dao.ftsEntries.none { it.itemKey == "ITEM0001" })
        val afterTrash = dao.items.getValue("ITEM0001")
        assertTrue("ATTORIG1 is still active", afterTrash.hasPdfAttachment)
        assertFalse("ATTDUAL1 is trashed", afterTrash.hasBilingualDualPdf)
        assertEquals(120L, dao.getSyncState()!!.libraryVersion)

        // Run 3: restore both.
        server.enqueue(jsonResponse(130, "[]"))
        server.enqueue(emptyDeletedResponse(130))
        server.enqueue(jsonResponse(130, """{"ITEM0001": 130, "ATTDUAL1": 130}"""))
        server.enqueue(
            jsonResponse(
                130,
                """
                [
                  {"key": "ITEM0001", "version": 130, "data": {"key": "ITEM0001", "version": 130, "itemType": "preprint", "title": "Adaptive Speculative Decoding Restored", "tags": [{"tag": "Restored"}]}},
                  {"key": "ATTDUAL1", "version": 130, "data": {"key": "ATTDUAL1", "version": 130, "itemType": "attachment", "parentItem": "ITEM0001", "linkMode": "imported_file", "filename": "Shin_2025_zh-CN_dual.pdf", "contentType": "application/pdf", "tags": [{"tag": "BabelDOC_translated"}]}}
                ]
                """.trimIndent()
            )
        )
        assertTrue(repo.syncLibrary().isSuccess)
        assertFalse(dao.items.getValue("ITEM0001").isTrashed)
        val restoredFts = dao.ftsEntries.single { it.itemKey == "ITEM0001" }
        assertEquals("Adaptive Speculative Decoding Restored", restoredFts.title)
        assertTrue(restoredFts.tagsText.contains("Restored"))
        assertEquals(130L, dao.getSyncState()!!.libraryVersion)

        // Run 4: permanently delete NOTE0001; an unknown key must be a harmless no-op.
        server.enqueue(jsonResponse(140, "[]"))
        server.enqueue(
            jsonResponse(140, """{"collections":[],"items":["NOTE0001","GHOST000"]}""")
        )
        server.enqueue(jsonResponse(140, "[]"))
        assertTrue(repo.syncLibrary().isSuccess)
        assertTrue(dao.notes.getValue("NOTE0001").isDeleted)
        val parentFts = dao.ftsEntries.single { it.itemKey == "ITEM0001" }
        assertFalse(parentFts.notesText.contains("动态草稿调度"))
        assertEquals(140L, dao.getSyncState()!!.libraryVersion)
    }

    @Test
    fun syncLibrary_incrementalFtsIndexEqualsFullRebuild() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FTS_EQ"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        repeat(5) { server.takeRequest(5, TimeUnit.SECONDS) }
        assertIncrementalFtsMatchesFullRebuild()

        // 1. Rename + retag ITEM0001.
        runIncrementalSync(
            repo = repo,
            version = 200,
            versionsBody = """{"ITEM0001": 200}""",
            batchJson = """[{"key":"ITEM0001","version":200,"data":{"key":"ITEM0001","version":200,"itemType":"preprint","title":"Renamed Paper","creators":[{"creatorType":"author","lastName":"Shin"}],"tags":[{"tag":"Renamed"},{"tag":"Second"}]}}]"""
        )
        val renamed = dao.ftsEntries.single { it.itemKey == "ITEM0001" }
        assertEquals("Renamed Paper", renamed.title)
        assertTrue(renamed.tagsText.contains("Renamed"))
        assertIncrementalFtsMatchesFullRebuild()

        // 2. Add a second note under ITEM0001.
        runIncrementalSync(
            repo = repo,
            version = 201,
            versionsBody = """{"NOTE0002": 201}""",
            batchJson = """[{"key":"NOTE0002","version":201,"data":{"key":"NOTE0002","version":201,"itemType":"note","parentItem":"ITEM0001","note":"<p>Second note body</p>"}}]"""
        )
        assertTrue(
            dao.ftsEntries.single { it.itemKey == "ITEM0001" }.notesText.contains("Second note body")
        )
        assertIncrementalFtsMatchesFullRebuild()

        // 3. Add an attachment (must not alter the FTS row content beyond a no-op rebuild).
        runIncrementalSync(
            repo = repo,
            version = 202,
            versionsBody = """{"ATTNEW": 202}""",
            batchJson = """[{"key":"ATTNEW","version":202,"data":{"key":"ATTNEW","version":202,"itemType":"attachment","parentItem":"ITEM0001","linkMode":"imported_file","filename":"new.pdf","contentType":"application/pdf"}}]"""
        )
        assertTrue(dao.items.getValue("ITEM0001").hasPdfAttachment)
        assertIncrementalFtsMatchesFullRebuild()

        // 4. Trash ITEM0001 -> its FTS row disappears.
        runIncrementalSync(
            repo = repo,
            version = 203,
            versionsBody = """{"ITEM0001": 203}""",
            batchJson = """[{"key":"ITEM0001","version":203,"data":{"key":"ITEM0001","version":203,"itemType":"preprint","title":"Renamed Paper","deleted":true}}]"""
        )
        assertTrue(dao.ftsEntries.none { it.itemKey == "ITEM0001" })
        assertIncrementalFtsMatchesFullRebuild()

        // 5. Restore it -> row comes back with the restored metadata.
        runIncrementalSync(
            repo = repo,
            version = 204,
            versionsBody = """{"ITEM0001": 204}""",
            batchJson = """[{"key":"ITEM0001","version":204,"data":{"key":"ITEM0001","version":204,"itemType":"preprint","title":"Restored Paper","tags":[{"tag":"Restored"}]}}]"""
        )
        val restored = dao.ftsEntries.single { it.itemKey == "ITEM0001" }
        assertEquals("Restored Paper", restored.title)
        assertTrue(restored.notesText.contains("Second note body"))
        assertIncrementalFtsMatchesFullRebuild()

        // 6. Permanently delete NOTE0002 through /deleted -> parent FTS row is refreshed.
        server.enqueue(jsonResponse(205, "[]"))
        server.enqueue(jsonResponse(205, """{"collections":[],"items":["NOTE0002"]}"""))
        server.enqueue(jsonResponse(205, "[]"))
        assertTrue(repo.syncLibrary(forceFullSync = false).isSuccess)
        val parentAfterNoteDeletion = dao.ftsEntries.single { it.itemKey == "ITEM0001" }
        assertFalse(parentAfterNoteDeletion.notesText.contains("Second note body"))
        assertTrue(parentAfterNoteDeletion.notesText.contains("动态草稿调度"))
        assertIncrementalFtsMatchesFullRebuild()
    }

    @Test
    fun syncLibrary_movingNoteToAnotherParentRefreshesOldParentFts() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_MOVE_NOTE"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        repeat(5) { server.takeRequest(5, TimeUnit.SECONDS) }
        assertTrue(
            dao.ftsEntries.single { it.itemKey == "ITEM0001" }.notesText.contains("动态草稿调度")
        )

        runIncrementalSync(
            repo = repo,
            version = 200,
            versionsBody = """{"ITEM0002": 200}""",
            batchJson = """[{"key":"ITEM0002","version":200,"data":{"key":"ITEM0002","version":200,"itemType":"journalArticle","title":"Second Paper"}}]"""
        )

        runIncrementalSync(
            repo = repo,
            version = 201,
            versionsBody = """{"NOTE0001": 201}""",
            batchJson = """[{"key":"NOTE0001","version":201,"data":{"key":"NOTE0001","version":201,"itemType":"note","parentItem":"ITEM0002","note":"<h2>Claude 精读笔记</h2><p>核心思想：动态草稿调度。</p>","dateAdded":"2025-02-20T00:00:00Z","dateModified":"2025-02-20T01:00:00Z"}}]"""
        )

        val oldParentFts = dao.ftsEntries.single { it.itemKey == "ITEM0001" }
        assertFalse(
            "Moving a note away must clear its text from the old parent's FTS row; got ${oldParentFts.notesText}",
            oldParentFts.notesText.contains("动态草稿调度")
        )
        val newParentFts = dao.ftsEntries.single { it.itemKey == "ITEM0002" }
        assertTrue(
            "The new parent's FTS row must index the moved note; got ${newParentFts.notesText}",
            newParentFts.notesText.contains("动态草稿调度")
        )
        assertIncrementalFtsMatchesFullRebuild()
    }

    @Test
    fun syncLibrary_movingAttachmentsToAnotherParentRefreshesOldParentFlags() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_MOVE_ATT"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        enqueueFullSyncResponses()
        assertTrue(repo.syncLibrary().isSuccess)
        repeat(5) { server.takeRequest(5, TimeUnit.SECONDS) }

        val cachedPath =
            "/data/user/0/io.github.lionelsy.zoteroreader/files/pdf_cache/ATTORIG1/Shin_2025.pdf"
        dao.updateAttachmentCache("ATTORIG1", cachedPath, "\"e2\"", 2000L, 30L)
        dao.refreshItemAttachmentFlags("ITEM0001")
        val seededParent = dao.items.getValue("ITEM0001")
        assertTrue(seededParent.hasPdfAttachment)
        assertTrue(seededParent.hasBilingualDualPdf)
        assertTrue(seededParent.hasCachedPdf)

        runIncrementalSync(
            repo = repo,
            version = 200,
            versionsBody = """{"ITEM0002": 200}""",
            batchJson = """[{"key":"ITEM0002","version":200,"data":{"key":"ITEM0002","version":200,"itemType":"journalArticle","title":"Second Paper"}}]"""
        )

        runIncrementalSync(
            repo = repo,
            version = 201,
            versionsBody = """{"ATTORIG1": 201, "ATTDUAL1": 201}""",
            batchJson = """
                [
                  {"key":"ATTORIG1","version":201,"data":{"key":"ATTORIG1","version":201,"itemType":"attachment","parentItem":"ITEM0002","linkMode":"imported_url","title":"Full Text PDF","filename":"Shin_2025.pdf","contentType":"application/pdf","tags":[]}},
                  {"key":"ATTDUAL1","version":201,"data":{"key":"ATTDUAL1","version":201,"itemType":"attachment","parentItem":"ITEM0002","linkMode":"imported_file","title":"双语对照 PDF","filename":"Shin_2025_zh-CN_dual.pdf","contentType":"application/pdf","md5":"initial_md5_v100","mtime":1740000000000,"tags":[{"tag":"BabelDOC_translated"}]}}
                ]
            """.trimIndent()
        )

        val oldParent = dao.items.getValue("ITEM0001")
        assertFalse(
            "Old parent must lose hasPdfAttachment after all attachments move away",
            oldParent.hasPdfAttachment
        )
        assertFalse(
            "Old parent must lose hasBilingualDualPdf after the dual attachment moves away",
            oldParent.hasBilingualDualPdf
        )
        assertFalse(
            "Old parent must lose hasCachedPdf after the cached attachment moves away",
            oldParent.hasCachedPdf
        )
        val newParent = dao.items.getValue("ITEM0002")
        assertTrue("New parent must gain hasPdfAttachment", newParent.hasPdfAttachment)
        assertTrue("New parent must gain hasBilingualDualPdf", newParent.hasBilingualDualPdf)
        assertTrue("New parent must gain hasCachedPdf", newParent.hasCachedPdf)
        assertEquals(cachedPath, dao.attachments.getValue("ATTORIG1").localCachePath)
    }

    @Test
    fun syncLibrary_zeroChangeIncrementalSkipsDerivedWorkAndSaysUpToDate() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_NOOP"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        server.enqueue(jsonResponse(100, "[]"))
        server.enqueue(emptyDeletedResponse(100))
        server.enqueue(jsonResponse(100, "[]"))

        val result = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(result.isSuccess)
        assertEquals(3, server.requestCount)
        assertEquals(0, dao.refreshAllCalls)
        assertEquals(0, dao.rebuildFtsCalls)

        val progress = repo.syncProgress.value
        assertEquals(SyncStage.COMPLETED, progress.stage)
        assertEquals(0, progress.totalCount)
        assertEquals(0, progress.currentCount)
        assertEquals(strings[R.string.data_zotero_sync_library_up_to_date], progress.message)
        assertFalse(progress.isFullSync)
        assertEquals(100L, progress.fromVersion)
        assertEquals(100L, progress.toVersion)

        val outcome = result.getOrThrow()
        assertFalse(outcome.isFullSync)
        assertEquals(0, outcome.processedCount)
        assertEquals(0, outcome.changedTotal)
        assertEquals(100L, outcome.toVersion)
    }

    @Test
    fun syncLibrary_callsOnSyncCompletedExactlyOnceAfterASuccessfulRun() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CALLBACK"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        var calls = 0
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            onSyncCompleted = { calls++ }
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        server.enqueue(jsonResponse(100, "[]"))
        server.enqueue(emptyDeletedResponse(100))
        server.enqueue(jsonResponse(100, "[]"))

        assertTrue(repo.syncLibraryWithResult(forceFullSync = false).isSuccess)
        assertEquals(1, calls)
        assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
    }

    @Test
    fun syncLibrary_aThrowingOnSyncCompletedNeverFailsTheSuccessfulRun() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CALLBACK"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            onSyncCompleted = { throw IllegalStateException("staged progress unreadable") }
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        server.enqueue(jsonResponse(100, "[]"))
        server.enqueue(emptyDeletedResponse(100))
        server.enqueue(jsonResponse(100, "[]"))

        val result = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("a restore failure must not fail the sync that committed", result.isSuccess)
        assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
        assertEquals(100L, dao.getSyncState()!!.libraryVersion)
    }

    @Test
    fun syncLibrary_aFailedRunNeverCallsOnSyncCompleted() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CALLBACK"
        prefs.zoteroUserId = "123456"
        var calls = 0
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            onSyncCompleted = { calls++ }
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        server.enqueue(jsonResponse(100, "[]"))
        server.enqueue(emptyDeletedResponse(100))
        server.enqueue(MockResponse().setResponseCode(401).setBody("denied"))

        assertTrue(repo.syncLibrary(forceFullSync = false).isFailure)
        assertEquals(0, calls)
    }

    @Test
    fun syncLibrary_aRunWithoutAKeyNeverCallsOnSyncCompleted() = runBlocking {
        prefs.zoteroApiKey = null
        var calls = 0
        val repo = createRepository(onSyncCompleted = { calls++ })

        assertTrue(repo.syncLibrary(forceFullSync = false).isFailure)
        assertEquals(0, calls)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun syncLibrary_aCancelledRunNeverCallsOnSyncCompleted() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CANCEL"
        prefs.zoteroUserId = "123456"
        var calls = 0
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            onSyncCompleted = { calls++ }
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)
        server.enqueue(jsonResponse(300, "[]").addHeader("Backoff", "30"))

        val job = launch(Dispatchers.IO) {
            runCatching { repo.syncLibraryWithResult(forceFullSync = false) }
        }
        withTimeout(5_000L) { while (server.requestCount < 1) delay(10L) }
        withTimeout(10_000L) { job.cancelAndJoin() }

        assertTrue(job.isCancelled)
        assertEquals(0, calls)
    }

    @Test
    fun syncLibraryWithResult_reportsPerTypeCountsAndHumanReadableMessage() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_OUTCOME"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, """{"OUTP01": 110, "OUTA01": 110}"""))
        server.enqueue(
            jsonResponse(
                110,
                """
                [
                  {"key":"OUTP01","version":110,"data":{"key":"OUTP01","version":110,"itemType":"journalArticle","title":"Outcome Paper","tags":[{"tag":"T1"}]}},
                  {"key":"OUTA01","version":110,"data":{"key":"OUTA01","version":110,"itemType":"attachment","parentItem":"OUTP01","linkMode":"imported_file","filename":"out.pdf","contentType":"application/pdf"}}
                ]
                """.trimIndent()
            )
        )

        val result = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(result.isSuccess)
        val outcome = result.getOrThrow()
        assertFalse(outcome.isFullSync)
        assertEquals(1, outcome.papersChanged)
        assertEquals(0, outcome.notesChanged)
        assertEquals(1, outcome.attachmentsChanged)
        assertEquals(0, outcome.annotationsChanged)
        assertEquals(2, outcome.processedCount)
        assertEquals(2, outcome.changedTotal)
        assertEquals(100L, outcome.fromVersion)
        assertEquals(110L, outcome.toVersion)
        assertEquals(1, outcome.totalActiveItems)

        val progress = repo.syncProgress.value
        val expectedBreakdown = listOf(
            strings.format(R.string.data_zotero_sync_breakdown_papers, 1),
            strings.format(R.string.data_zotero_sync_breakdown_attachments, 1)
        ).joinToString(" · ")
        assertEquals(
            "Expected per-type breakdown, got: ${progress.message}",
            strings.plural(R.plurals.data_zotero_sync_completed_changes, 2, 2) +
                strings.format(R.string.data_zotero_sync_breakdown_wrapper, expectedBreakdown),
            progress.message
        )
        assertTrue(
            progress.message.contains(strings.format(R.string.data_zotero_sync_breakdown_papers, 1))
        )
        assertTrue(
            progress.message.contains(
                strings.format(R.string.data_zotero_sync_breakdown_attachments, 1)
            )
        )
        assertFalse(progress.message.contains("文献与附件"))
        assertFalse("The banner appends counts; message must not duplicate them", progress.message.contains("2/2"))
        assertFalse(progress.isFullSync)
    }

    @Test
    fun syncLibrary_malformedRecordIsQuarantinedOnlyAfterRepeatedFailures() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_PARSE_QUARANTINE"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        repeat(3) {
            server.enqueue(jsonResponse(110, "[]")) // collections
            server.enqueue(emptyDeletedResponse(110))
            server.enqueue(jsonResponse(110, """{"BROKEN1": 110, "GOOD001": 110}"""))
            server.enqueue(
                jsonResponse(
                    110,
                    """
                    [
                      {"key":"BROKEN1","version":110},
                      {"key":"GOOD001","version":110,"data":{"key":"GOOD001","version":110,"itemType":"journalArticle","title":"Healthy Sibling"}}
                    ]
                    """.trimIndent()
                )
            )
        }

        // Runs 1-2: the checkpoint must stay below the failed record so it is re-fetched.
        val first = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()
        assertEquals(0, first.skippedParseCount)
        assertEquals(1, first.papersChanged)
        assertEquals(1, repo.syncProgress.value.pendingParseCount)
        assertEquals(110L, prefs.parseFailureAppliedThroughVersion)
        assertEquals(109L, dao.getSyncState()!!.libraryVersion)

        val second = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()
        assertEquals(0, second.skippedParseCount)
        assertEquals(0, second.papersChanged)
        val secondProgress = repo.syncProgress.value
        assertEquals(1, secondProgress.replayedDuplicateCount)
        assertEquals(1, secondProgress.pendingParseCount)
        assertEquals(110L, prefs.parseFailureAppliedThroughVersion)
        assertEquals(109L, dao.getSyncState()!!.libraryVersion)

        // Run 3: the failure budget is exhausted, the record is quarantined, the watermark
        // advances, and the skip is surfaced instead of pinning the library forever.
        val third = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()
        assertEquals(1, third.skippedParseCount)
        assertEquals(0, third.papersChanged)
        assertEquals(110L, dao.getSyncState()!!.libraryVersion)
        assertTrue(dao.items.containsKey("GOOD001"))
        assertFalse(dao.items.containsKey("BROKEN1"))
        // The quarantined record is part of the changed-key total and the healthy sibling is a
        // replay of an already applied change: completion arithmetic must report only the skip.
        val thirdProgress = repo.syncProgress.value
        assertEquals(2, thirdProgress.totalCount)
        assertEquals(1, thirdProgress.skippedParseCount)
        assertEquals(0, thirdProgress.pendingParseCount)
        assertEquals(1, thirdProgress.replayedDuplicateCount)
        assertEquals(0L, prefs.parseFailureAppliedThroughVersion)
        assertEquals(
            "A skip-only run must not claim an update: ${thirdProgress.message}",
            strings.plural(R.plurals.data_zotero_sync_completed_with_skipped, 1, 1),
            thirdProgress.message
        )
    }

    @Test
    fun syncLibrary_firstParseFailureReportsPendingCountAndPersistsAppliedThroughVersion() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_PARSE_PENDING"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)
        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, """{"BROKEN1": 110, "GOOD001": 110}"""))
        server.enqueue(
            jsonResponse(
                110,
                """
                [
                  {"key":"BROKEN1","version":110},
                  {"key":"GOOD001","version":110,"data":{"key":"GOOD001","version":110,"itemType":"journalArticle","title":"Healthy Sibling"}}
                ]
                """.trimIndent()
            )
        )

        val outcome = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(1, outcome.papersChanged)
        assertEquals(0, outcome.skippedParseCount)
        val progress = repo.syncProgress.value
        assertEquals(1, progress.pendingParseCount)
        assertEquals(0, progress.skippedParseCount)
        assertEquals(0, progress.replayedDuplicateCount)
        assertEquals(110L, prefs.parseFailureAppliedThroughVersion)
        assertEquals(109L, dao.getSyncState()!!.libraryVersion)
        assertEquals(mapOf("BROKEN1" to 1), prefs.parseFailureCounts)
        val breakdown = strings.format(R.string.data_zotero_sync_breakdown_papers, 1)
        assertEquals(
            "first failure must surface a weak hint instead of a silent skip: ${progress.message}",
            strings.plural(R.plurals.data_zotero_sync_completed_changes, 1, 1) +
                strings.format(R.string.data_zotero_sync_breakdown_wrapper, breakdown) +
                strings.plural(R.plurals.data_zotero_sync_pending_parse_suffix, 1, 1),
            progress.message
        )
    }

    @Test
    fun syncLibrary_parseFailureRetryDedupesReplayedRecordsAndClearsAppliedThroughOnQuarantine() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_PARSE_REPLAY"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val versionsBody = """{"BROKEN1": 110, "GOOD001": 110}"""
        val batchBody = """
            [
              {"key":"BROKEN1","version":110},
              {"key":"GOOD001","version":110,"data":{"key":"GOOD001","version":110,"itemType":"journalArticle","title":"Healthy Sibling"}}
            ]
        """.trimIndent()
        fun enqueueRun() {
            server.enqueue(jsonResponse(110, "[]"))
            server.enqueue(emptyDeletedResponse(110))
            server.enqueue(jsonResponse(110, versionsBody))
            server.enqueue(jsonResponse(110, batchBody))
        }
        fun newRepo(): ZoteroSyncRepository =
            createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build()).also { repo ->
                repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)
            }

        val firstRepo = newRepo()
        enqueueRun()
        val first = firstRepo.syncLibraryWithResult(forceFullSync = false).getOrThrow()
        assertEquals(1, first.papersChanged)
        assertEquals(1, firstRepo.syncProgress.value.pendingParseCount)
        assertEquals(110L, prefs.parseFailureAppliedThroughVersion)
        assertEquals(109L, dao.getSyncState()!!.libraryVersion)

        // New repository instances stand for process restarts: the baseline must live in prefs.
        val secondRepo = newRepo()
        enqueueRun()
        val second = secondRepo.syncLibraryWithResult(forceFullSync = false).getOrThrow()
        assertEquals(
            "a replayed record already persisted in the first run must not be counted again",
            0,
            second.papersChanged
        )
        val secondProgress = secondRepo.syncProgress.value
        assertEquals(1, secondProgress.replayedDuplicateCount)
        assertEquals(1, secondProgress.pendingParseCount)
        assertEquals(0, secondProgress.skippedParseCount)
        assertEquals(
            "duplicate replay must keep the applied-through baseline instead of clearing it",
            110L,
            prefs.parseFailureAppliedThroughVersion
        )
        assertEquals(109L, dao.getSyncState()!!.libraryVersion)
        assertEquals(mapOf("BROKEN1" to 2), prefs.parseFailureCounts)

        val thirdRepo = newRepo()
        enqueueRun()
        val third = thirdRepo.syncLibraryWithResult(forceFullSync = false).getOrThrow()
        assertEquals(1, third.skippedParseCount)
        assertEquals(0, third.papersChanged)
        val thirdProgress = thirdRepo.syncProgress.value
        assertEquals(1, thirdProgress.skippedParseCount)
        assertEquals(0, thirdProgress.pendingParseCount)
        assertEquals(
            "the already persisted record is still deduplicated on the quarantine run",
            1,
            thirdProgress.replayedDuplicateCount
        )
        assertEquals(
            "a completed run with no pending failure must clear the applied-through baseline",
            0L,
            prefs.parseFailureAppliedThroughVersion
        )
        assertEquals(110L, dao.getSyncState()!!.libraryVersion)
        assertTrue(dao.items.containsKey("GOOD001"))
        assertFalse(dao.items.containsKey("BROKEN1"))
    }

    @Test
    fun syncLibrary_healedParseFailureCountsOnceWithoutDoubleCountingPersistedSiblings() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_PARSE_HEALED"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)
        val versionsBody = """{"BROKEN1": 110, "GOOD001": 110}"""
        val brokenBatch = """
            [
              {"key":"BROKEN1","version":110},
              {"key":"GOOD001","version":110,"data":{"key":"GOOD001","version":110,"itemType":"journalArticle","title":"Healthy Sibling"}}
            ]
        """.trimIndent()
        val healedBatch = """
            [
              {"key":"BROKEN1","version":110,"data":{"key":"BROKEN1","version":110,"itemType":"journalArticle","title":"Healed Record"}},
              {"key":"GOOD001","version":110,"data":{"key":"GOOD001","version":110,"itemType":"journalArticle","title":"Healthy Sibling"}}
            ]
        """.trimIndent()

        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, versionsBody))
        server.enqueue(jsonResponse(110, brokenBatch))
        val first = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()
        assertEquals(1, first.papersChanged)
        assertEquals(1, repo.syncProgress.value.pendingParseCount)
        assertEquals(110L, prefs.parseFailureAppliedThroughVersion)

        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, versionsBody))
        server.enqueue(jsonResponse(110, healedBatch))
        val second = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals("the healed record must count as the single new change", 1, second.papersChanged)
        assertEquals(0, second.skippedParseCount)
        val progress = repo.syncProgress.value
        assertEquals(0, progress.pendingParseCount)
        assertEquals(1, progress.replayedDuplicateCount)
        assertEquals(0L, prefs.parseFailureAppliedThroughVersion)
        assertTrue(prefs.parseFailureCounts.isEmpty())
        assertEquals(110L, dao.getSyncState()!!.libraryVersion)
        assertTrue(dao.items.containsKey("BROKEN1"))
        assertTrue(dao.items.containsKey("GOOD001"))
    }

    @Test
    fun syncLibrary_failedRunWithPendingParseFailureKeepsConfirmedMaxAppliedVersion() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_PARSE_FAILED"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val healthyKeys = (111..160).map { "K$it" to it }
        val versionsJson = (listOf("BROKEN1" to 110) + healthyKeys)
            .joinToString(prefix = "{", postfix = "}") { (key, version) ->
                "\"$key\": $version"
            }
        val firstBatchJson = buildString {
            append("[{\"key\":\"BROKEN1\",\"version\":110}")
            for ((key, version) in healthyKeys.take(49)) {
                append(",").append(minimalItemJson(key, version))
            }
            append("]")
        }
        val repo = failFastRepository()
        server.enqueue(jsonResponse(160, "[]"))
        server.enqueue(emptyDeletedResponse(160))
        server.enqueue(jsonResponse(160, versionsJson))
        server.enqueue(jsonResponse(160, firstBatchJson))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val result = repo.syncLibraryWithResult(forceFullSync = false)

        assertTrue("the second batch failure must fail the run: $result", result.isFailure)
        assertEquals(mapOf("BROKEN1" to 1), prefs.parseFailureCounts)
        assertEquals(
            "a failed run with a pending parse failure keeps this run's confirmed max version",
            159L,
            prefs.parseFailureAppliedThroughVersion
        )
        assertEquals(1, repo.syncProgress.value.pendingParseCount)
    }

    @Test
    fun syncLibrary_failedRunWithoutPendingParseFailureClearsAppliedThroughBaseline() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_PARSE_CLEAR_ON_FAIL"
        prefs.zoteroUserId = "123456"
        prefs.parseFailureAppliedThroughVersion = 110L
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val repo = failFastRepository()
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val result = repo.syncLibraryWithResult(forceFullSync = false)

        assertTrue("the collections failure must fail the run: $result", result.isFailure)
        assertEquals(0L, prefs.parseFailureAppliedThroughVersion)
    }

    @Test
    fun syncLibrary_healedUnidentifiedParseFailureCountsTheNewRecordInsteadOfDuplicate() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_UNIDENTIFIED_HEAL"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val versionsBody = """{"BROKEN1": 110, "GOOD001": 110}"""
        val brokenBatch = """
            [
              {"version":110},
              {"key":"GOOD001","version":110,"data":{"key":"GOOD001","version":110,"itemType":"journalArticle","title":"Healthy Sibling"}}
            ]
        """.trimIndent()
        val healedBatch = """
            [
              {"key":"BROKEN1","version":110,"data":{"key":"BROKEN1","version":110,"itemType":"journalArticle","title":"Healed Record"}},
              {"key":"GOOD001","version":110,"data":{"key":"GOOD001","version":110,"itemType":"journalArticle","title":"Healthy Sibling"}}
            ]
        """.trimIndent()
        fun newRepo(): ZoteroSyncRepository =
            createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build()).also { repo ->
                repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)
            }

        val firstRepo = newRepo()
        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, versionsBody))
        server.enqueue(jsonResponse(110, brokenBatch))
        val first = firstRepo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(1, first.papersChanged)
        assertEquals(1, first.pendingParseCount)
        assertEquals(110L, prefs.parseFailureAppliedThroughVersion)
        assertEquals(109L, dao.getSyncState()!!.libraryVersion)
        assertEquals(setOf("GOOD001"), dao.items.keys)
        assertTrue(
            "the unidentified failure must keep its synthetic pending key",
            prefs.parseFailureCounts.containsKey("__unidentified_BROKEN1_GOOD001")
        )

        val secondRepo = newRepo()
        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, versionsBody))
        server.enqueue(jsonResponse(110, healedBatch))
        val second = secondRepo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(
            "the healed record was never persisted, so it must count as one new paper",
            1,
            second.papersChanged
        )
        assertEquals(1, second.replayedDuplicateCount)
        assertEquals(0, second.pendingParseCount)
        val progress = secondRepo.syncProgress.value
        assertEquals(1, progress.replayedDuplicateCount)
        assertEquals(0, progress.pendingParseCount)
        assertEquals(
            "a healed record must not be reported as up to date: ${progress.message}",
            strings.plural(R.plurals.data_zotero_sync_completed_changes, 1, 1) +
                strings.format(
                    R.string.data_zotero_sync_breakdown_wrapper,
                    strings.format(R.string.data_zotero_sync_breakdown_papers, 1)
                ),
            progress.message
        )
        assertEquals(0L, prefs.parseFailureAppliedThroughVersion)
        assertTrue(prefs.parseFailureCounts.isEmpty())
        assertEquals(110L, dao.getSyncState()!!.libraryVersion)
        assertEquals(setOf("BROKEN1", "GOOD001"), dao.items.keys)
    }

    @Test
    fun syncLibrary_sameVersionKeyInUnprocessedBatchStillCountsAfterCancelledPendingRun() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_SAME_VERSION_CANCEL"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val healthyKeys = (1..50).map { "K" + it.toString().padStart(3, '0') }
        val allKeys = listOf("BROKEN1") + healthyKeys
        val versionsJson = allKeys.joinToString(prefix = "{", postfix = "}") { key ->
            "\"$key\": 110"
        }
        val firstBatchJson = buildString {
            append("[{\"key\":\"BROKEN1\",\"version\":110}")
            for (key in healthyKeys.take(49)) {
                append(",").append(minimalItemJson(key, 110))
            }
            append("]")
        }
        fun newRepo(): ZoteroSyncRepository =
            createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build()).also { repo ->
                repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)
            }

        val firstRepo = newRepo()
        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, versionsJson))
        server.enqueue(jsonResponse(110, firstBatchJson).addHeader("Backoff", "30"))

        var thrown: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                firstRepo.syncLibraryWithResult(forceFullSync = false)
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        withTimeout(10_000L) { while (firstRepo.syncProgress.value.currentCount < 50) delay(10L) }
        withTimeout(10_000L) { job.cancelAndJoin() }

        assertTrue("the first run must be cancelled", job.isCancelled)
        assertTrue(
            "cancellation must propagate through the repository, got: $thrown",
            thrown is CancellationException
        )
        assertEquals("cancellation must not request the second batch", 4, server.requestCount)
        assertEquals(109L, dao.getSyncState()!!.libraryVersion)
        assertEquals(49, dao.items.size)
        assertFalse(dao.items.containsKey("BROKEN1"))
        assertFalse(dao.items.containsKey("K050"))
        assertEquals(mapOf("BROKEN1" to 1), prefs.parseFailureCounts)
        assertEquals(
            "the cancelled pending run records a baseline that includes the unprocessed key's version",
            110L,
            prefs.parseFailureAppliedThroughVersion
        )

        val secondRepo = newRepo()
        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, versionsJson))
        server.enqueue(
            jsonResponse(
                110,
                batchBody(
                    listOf("BROKEN1" to 110) + healthyKeys.take(49).map { it to 110 }
                )
            )
        )
        server.enqueue(jsonResponse(110, "[${minimalItemJson("K050", 110)}]"))
        val second = secondRepo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(
            "the healed record and the never-persisted same-version key must both count",
            2,
            second.papersChanged
        )
        assertEquals(49, second.replayedDuplicateCount)
        assertEquals(0, second.pendingParseCount)
        assertEquals(110L, second.toVersion)
        val progress = secondRepo.syncProgress.value
        assertEquals(49, progress.replayedDuplicateCount)
        assertEquals(
            "the second run must report the two new papers, not up to date: ${progress.message}",
            strings.plural(R.plurals.data_zotero_sync_completed_changes, 2, 2) +
                strings.format(
                    R.string.data_zotero_sync_breakdown_wrapper,
                    strings.format(R.string.data_zotero_sync_breakdown_papers, 2)
                ),
            progress.message
        )
        assertEquals(0L, prefs.parseFailureAppliedThroughVersion)
        assertTrue(prefs.parseFailureCounts.isEmpty())
        assertEquals(110L, dao.getSyncState()!!.libraryVersion)
        assertTrue(dao.items.containsKey("BROKEN1"))
        assertTrue(dao.items.containsKey("K050"))
    }

    @Test
    fun syncLibrary_sameVersionKeyInUnprocessedBatchStillCountsAfterFailedPendingRun() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_SAME_VERSION_FAIL"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val healthyKeys = (1..50).map { "K" + it.toString().padStart(3, '0') }
        val allKeys = listOf("BROKEN1") + healthyKeys
        val versionsJson = allKeys.joinToString(prefix = "{", postfix = "}") { key ->
            "\"$key\": 110"
        }
        val firstBatchJson = buildString {
            append("[{\"key\":\"BROKEN1\",\"version\":110}")
            for (key in healthyKeys.take(49)) {
                append(",").append(minimalItemJson(key, 110))
            }
            append("]")
        }

        val firstRepo = failFastRepository()
        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, versionsJson))
        server.enqueue(jsonResponse(110, firstBatchJson))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val failed = firstRepo.syncLibraryWithResult(forceFullSync = false)

        assertTrue("the second batch failure must fail the run: $failed", failed.isFailure)
        assertEquals(109L, dao.getSyncState()!!.libraryVersion)
        assertEquals(49, dao.items.size)
        assertFalse(dao.items.containsKey("BROKEN1"))
        assertFalse(dao.items.containsKey("K050"))
        assertEquals(mapOf("BROKEN1" to 1), prefs.parseFailureCounts)
        assertEquals(
            "the failed pending run records a baseline that includes the unprocessed key's version",
            110L,
            prefs.parseFailureAppliedThroughVersion
        )

        val secondRepo = failFastRepository()
        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, versionsJson))
        server.enqueue(
            jsonResponse(
                110,
                batchBody(
                    listOf("BROKEN1" to 110) + healthyKeys.take(49).map { it to 110 }
                )
            )
        )
        server.enqueue(jsonResponse(110, "[${minimalItemJson("K050", 110)}]"))
        val second = secondRepo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(
            "the healed record and the never-persisted same-version key must both count",
            2,
            second.papersChanged
        )
        assertEquals(49, second.replayedDuplicateCount)
        assertEquals(0, second.pendingParseCount)
        assertEquals(110L, second.toVersion)
        assertEquals(0L, prefs.parseFailureAppliedThroughVersion)
        assertTrue(prefs.parseFailureCounts.isEmpty())
        assertEquals(110L, dao.getSyncState()!!.libraryVersion)
        assertTrue(dao.items.containsKey("BROKEN1"))
        assertTrue(dao.items.containsKey("K050"))
    }

    @Test
    fun syncLibrary_failedRunWhosePersistedBatchWasAllReplaysReportsPlainFailure() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FAIL_ALL_REPLAY"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val healthyKeys = (1..50).map { "K" + it.toString().padStart(3, '0') }
        val versionsJson = buildString {
            append("{")
            healthyKeys.forEachIndexed { idx, key ->
                if (idx > 0) append(",")
                append("\"$key\": 110")
            }
            append(",\"BROKEN1\": 111}")
        }
        val healthyBatch = batchBody(healthyKeys.map { it to 110 })

        // First run persists 50 papers and leaves BROKEN1 pending; max applied version is 110.
        val firstRepo = failFastRepository()
        server.enqueue(jsonResponse(120, "[]"))
        server.enqueue(emptyDeletedResponse(120))
        server.enqueue(jsonResponse(120, versionsJson))
        server.enqueue(jsonResponse(120, healthyBatch))
        server.enqueue(jsonResponse(120, "[{\"key\":\"BROKEN1\",\"version\":111}]"))
        val first = firstRepo.syncLibraryWithResult(forceFullSync = false).getOrThrow()
        assertEquals(50, first.papersChanged)
        assertEquals(1, first.pendingParseCount)
        assertEquals(110L, prefs.parseFailureAppliedThroughVersion)

        // Second run re-fetches the same keys: its persisted batch is 50 replays, then it fails.
        val secondRepo = failFastRepository()
        server.enqueue(jsonResponse(120, "[]"))
        server.enqueue(emptyDeletedResponse(120))
        server.enqueue(jsonResponse(120, versionsJson))
        server.enqueue(jsonResponse(120, healthyBatch))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val failed = secondRepo.syncLibraryWithResult(forceFullSync = false)

        assertTrue("the second run must fail: $failed", failed.isFailure)
        val progress = secondRepo.syncProgress.value
        assertEquals(SyncStage.ERROR, progress.stage)
        assertEquals(50, progress.currentCount)
        assertEquals(51, progress.totalCount)
        assertEquals(50, progress.replayedDuplicateCount)
        assertEquals(0, progress.effectiveCurrentCount)
        assertEquals(1, progress.effectiveTotalCount)
        val reason = strings[R.string.data_zotero_sync_http_server_unavailable]
        val expected = strings.format(R.string.data_zotero_sync_failed, reason)
        assertEquals(
            "a run with no effective progress must not claim saved progress",
            expected,
            failed.exceptionOrNull()?.message
        )
        assertEquals(expected, progress.message)
        assertEquals(expected, progress.errorMessage)
        assertEquals(reason, dao.getSyncState()!!.lastError)
    }

    @Test
    fun syncLibrary_failedRunWithReplayedDuplicatesReportsEffectiveCounts() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FAIL_PARTIAL_REPLAY"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val healthyKeys = (1..50).map { "K" + it.toString().padStart(3, '0') }
        val allKeys = listOf("BROKEN1") + healthyKeys
        val versionsJson = allKeys.joinToString(prefix = "{", postfix = "}") { key ->
            "\"$key\": 110"
        }
        val firstBatchJson = buildString {
            append("[{\"key\":\"BROKEN1\",\"version\":110}")
            for (key in healthyKeys.take(49)) {
                append(",").append(minimalItemJson(key, 110))
            }
            append("]")
        }

        // First run persists the 49 healthy siblings and leaves BROKEN1 pending, then fails.
        val firstRepo = failFastRepository()
        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, versionsJson))
        server.enqueue(jsonResponse(110, firstBatchJson))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val first = firstRepo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("the first run must fail: $first", first.isFailure)
        assertEquals(49, dao.items.size)
        assertEquals(110L, prefs.parseFailureAppliedThroughVersion)

        // Second run replays 49 of the 50 processed keys, then fails on the second batch.
        val secondRepo = failFastRepository()
        server.enqueue(jsonResponse(110, "[]"))
        server.enqueue(emptyDeletedResponse(110))
        server.enqueue(jsonResponse(110, versionsJson))
        server.enqueue(jsonResponse(110, firstBatchJson))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val failed = secondRepo.syncLibraryWithResult(forceFullSync = false)

        assertTrue("the second run must fail: $failed", failed.isFailure)
        val progress = secondRepo.syncProgress.value
        assertEquals(SyncStage.ERROR, progress.stage)
        assertEquals(50, progress.currentCount)
        assertEquals(51, progress.totalCount)
        assertEquals(49, progress.replayedDuplicateCount)
        assertEquals(1, progress.effectiveCurrentCount)
        assertEquals(2, progress.effectiveTotalCount)
        val reason = strings[R.string.data_zotero_sync_http_server_unavailable]
        val expected = strings.format(
            R.string.data_zotero_sync_incomplete_progress_saved,
            1,
            2,
            reason
        )
        assertEquals(
            "failure copy must exclude replayed duplicates from both counts",
            expected,
            failed.exceptionOrNull()?.message
        )
        assertEquals(expected, progress.message)
        assertEquals(expected, progress.errorMessage)
    }

    @Test
    fun syncLibrary_topFirstPrefetchIgnoresMalformedRecordAndLeavesItToTheAuthoritativeBatches() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_TOP_FIRST"
        prefs.zoteroUserId = "123456"
        val healthyKeys = (1..499).map { "ITEM" + it.toString().padStart(4, '0') }
        val versionsJson = buildString {
            append("{\"BROKEN1\":10")
            for (key in healthyKeys) append(",\"$key\":100")
            append("}")
        }
        val firstTopPageBody = buildString {
            append("[{\"key\":\"BROKEN1\",\"version\":10}")
            for (key in healthyKeys.take(99)) append(",").append(minimalItemJson(key, 100))
            append("]")
        }
        val secondTopPageBody = "[${minimalItemJson("ITEM0100", 100)}]"
        val topRequests = CopyOnWriteArrayList<RecordedRequest>()
        val batchKeyLists = CopyOnWriteArrayList<List<String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(100, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(100)
                    path.endsWith("/items/top") -> {
                        topRequests.add(request)
                        when (url?.queryParameter("start")) {
                            "0" -> jsonResponse(100, firstTopPageBody)
                                .addHeader("Total-Results", "101")
                            "100" -> jsonResponse(100, secondTopPageBody)
                                .addHeader("Total-Results", "101")
                            else -> jsonResponse(100, "[]")
                                .addHeader("Total-Results", "101")
                        }
                    }
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(100, versionsJson)
                        } else {
                            val itemKeys = url?.queryParameter("itemKey").orEmpty()
                            if (itemKeys.isEmpty()) {
                                MockResponse().setResponseCode(400).setBody("unexpected item request")
                            } else {
                                val keys = itemKeys.split(",")
                                batchKeyLists.add(keys)
                                val body = keys.joinToString(prefix = "[", postfix = "]") { key ->
                                    if (key == "BROKEN1") {
                                        """{"key":"BROKEN1","version":10}"""
                                    } else {
                                        minimalItemJson(key, 100)
                                    }
                                }
                                jsonResponse(100, body)
                            }
                        }
                    }
                    else -> MockResponse().setResponseCode(400)
                        .setBody("unexpected request: ${request.path}")
                }
            }
        }

        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        val outcome = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        // The prefetch ran and advanced its offset by the raw element count, including the failed
        // record: using parsed.items.size would have requested start=99 instead of start=100.
        assertEquals(listOf("0", "100"), topRequests.map { it.requestUrl?.queryParameter("start") })
        for (request in topRequests) {
            assertEquals("0", request.requestUrl?.queryParameter("since"))
            assertEquals("100", request.requestUrl?.queryParameter("limit"))
            assertEquals("1", request.requestUrl?.queryParameter("includeTrashed"))
        }

        // The prefetch persists only healthy siblings from each page and keeps paging after the
        // malformed record; the authoritative loop skips every key the prefetch already persisted
        // and only requests the malformed key plus the 399 keys the two top pages never covered.
        val remainingKeys = healthyKeys.drop(100)
        assertEquals(10, dao.persistedItemKeyBatches.size)
        assertEquals(healthyKeys.take(99), dao.persistedItemKeyBatches[0])
        assertEquals(listOf("ITEM0100"), dao.persistedItemKeyBatches[1])
        assertFalse(dao.persistedItemKeyBatches[0].contains("BROKEN1"))
        assertEquals(remainingKeys, dao.persistedItemKeyBatches.drop(2).flatten())
        assertEquals(499, dao.itemWriteCounts.size)
        assertEquals("every healthy item is written once", setOf(1), dao.itemWriteCounts.values.toSet())
        assertEquals(1, dao.itemWriteCounts.getValue("ITEM0001"))
        assertEquals(1, dao.itemWriteCounts.getValue("ITEM0100"))
        assertEquals(1, dao.itemWriteCounts.getValue("ITEM0101"))

        // The authoritative loop requests BROKEN1 and the keys the prefetch did not persist; the
        // 100 keys already written from /items/top are not requested again.
        assertEquals(9, batchKeyLists.size)
        assertEquals(listOf("BROKEN1"), batchKeyLists.first())
        assertEquals(400, batchKeyLists.flatten().size)
        assertEquals(setOf("BROKEN1") + remainingKeys.toSet(), batchKeyLists.flatten().toSet())

        assertEquals(500, outcome.changedTotal)
        assertEquals(500, outcome.processedCount)
        assertEquals(499, outcome.papersChanged)
        assertEquals(0, outcome.skippedParseCount)
        assertEquals(1, outcome.pendingParseCount)
        // The malformed record's version 10 holds the watermark at 9 on its first failure, and
        // the failure is counted once by the authoritative batch: the prefetch neither advanced
        // the checkpoint nor counted a skip.
        assertEquals(9L, outcome.toVersion)
        assertEquals(9L, dao.getSyncState()!!.libraryVersion)
        assertEquals(499, dao.items.size)
        assertFalse(dao.items.containsKey("BROKEN1"))
        assertEquals(mapOf("BROKEN1" to 1), prefs.parseFailureCounts)
        val progress = repo.syncProgress.value
        assertEquals(SyncStage.COMPLETED, progress.stage)
        assertEquals(0, progress.skippedParseCount)
        assertEquals(1, progress.pendingParseCount)
        assertEquals(0, progress.replayedDuplicateCount)
    }

    // -------------------------------------------------------------------------
    // Full-sync self-heal & cancellation — a retry must not report false success
    // -------------------------------------------------------------------------

    @Test
    fun syncLibrary_forceFullSyncRepairsItemBelowWatermarkAfterInterruptedFullPull() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FULL_HEAL"
        prefs.zoteroUserId = "123456"
        // Fixture: a watermark already exists (v300) and ITEMNEW (v300) is present locally, but
        // the older ITEMOLD (v50, below the watermark) is missing because the previous full pull
        // was interrupted before its only item batch could be persisted.
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 300L,
                lastCollectionVersion = 300L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 1
            )
        )
        dao.upsertItems(
            listOf(
                ItemEntity(
                    key = "ITEMNEW",
                    itemType = "journalArticle",
                    title = "Paper already above the watermark",
                    version = 300L
                )
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            maxRetries = 0,
            minDelayMs = 1L,
            baseDelayMs = 1L,
            maxDelayMs = 5L,
            minRequestIntervalMs = 0L
        )

        // ---- Attempt 1: the full pull is interrupted on the item batch ------------------
        server.enqueue(jsonResponse(320, "[]")) // collections, since=0
        server.enqueue(emptyDeletedResponse(320)) // /deleted, since=0
        server.enqueue(jsonResponse(320, """{"ITEMOLD": 50, "ITEMNEW": 320}"""))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val interrupted = repo.syncLibraryWithResult(forceFullSync = true)
        assertTrue("The first full pull must fail: $interrupted", interrupted.isFailure)

        val firstRun = (1..4).map { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertEquals("/users/123456/collections", firstRun[0].requestUrl?.encodedPath)
        assertEquals("A forced full pull must re-read collections from version 0", "0", firstRun[0].requestUrl?.queryParameter("since"))
        assertEquals("/users/123456/deleted", firstRun[1].requestUrl?.encodedPath)
        assertEquals("A forced full pull must replay tombstones from version 0", "0", firstRun[1].requestUrl?.queryParameter("since"))
        assertEquals("/users/123456/items", firstRun[2].requestUrl?.encodedPath)
        assertEquals("A forced full pull must re-read item versions from version 0", "0", firstRun[2].requestUrl?.queryParameter("since"))
        assertEquals(
            "The interrupted batch must already contain the below-watermark key",
            listOf("ITEMOLD", "ITEMNEW"),
            firstRun[3].requestUrl?.queryParameter("itemKey").orEmpty().split(",")
        )

        assertFalse("ITEMOLD is the missing fixture row, not a persisted row", dao.items.containsKey("ITEMOLD"))
        val afterInterruption = dao.getSyncState()!!
        assertEquals(
            "An interrupted full pull must not invent a higher checkpoint",
            300L,
            afterInterruption.libraryVersion
        )
        assertEquals(5_000L, afterInterruption.lastSyncTimestamp)
        assertNotNull(afterInterruption.lastError)
        assertTrue(
            "The error of an interrupted full pull must be recorded as one",
            prefs.lastSyncFailureWasFullRefetch
        )
        assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
        assertFalse(repo.syncProgress.value.isRunning)

        // ---- Attempt 2: retrying the full pull heals the below-watermark item -----------
        fakeNow = 1_741_444_444_000L
        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(jsonResponse(320, """{"ITEMOLD": 50, "ITEMNEW": 320}"""))
        server.enqueue(jsonResponse(320, batchBody(listOf("ITEMOLD" to 50, "ITEMNEW" to 320))))

        val healed = repo.syncLibraryWithResult(forceFullSync = true)
        assertTrue("Retried full pull must succeed: ${healed.exceptionOrNull()}", healed.isSuccess)
        val outcome = healed.getOrThrow()
        assertTrue(outcome.isFullSync)
        assertEquals(300L, outcome.fromVersion)
        assertEquals(320L, outcome.toVersion)
        assertEquals(2, outcome.processedCount)

        val healingRun = (1..4).map { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertEquals("0", healingRun[0].requestUrl?.queryParameter("since"))
        assertEquals("0", healingRun[1].requestUrl?.queryParameter("since"))
        assertEquals("0", healingRun[2].requestUrl?.queryParameter("since"))
        assertEquals(
            listOf("ITEMOLD", "ITEMNEW"),
            healingRun[3].requestUrl?.queryParameter("itemKey").orEmpty().split(",")
        )

        val healedItem = dao.items.getValue("ITEMOLD")
        assertEquals("Paper ITEMOLD", healedItem.title)
        assertEquals(50L, healedItem.version)
        assertEquals("Paper ITEMNEW", dao.items.getValue("ITEMNEW").title)
        assertEquals(320L, dao.items.getValue("ITEMNEW").version)
        assertNotNull(
            "The repaired item must be searchable",
            dao.ftsEntries.firstOrNull { it.itemKey == "ITEMOLD" }
        )

        val finalState = dao.getSyncState()!!
        assertEquals(320L, finalState.libraryVersion)
        assertEquals(320L, finalState.lastCollectionVersion)
        assertEquals(fakeNow, finalState.lastSyncTimestamp)
        assertNull(finalState.lastError)
        assertFalse(
            "The completed run took the error; its record must go with it",
            prefs.lastSyncFailureWasFullRefetch
        )
        assertEquals(2, finalState.totalItemsSynced)
        assertEquals("An explicit full pull pays for the full self-heal once", 1, dao.refreshAllCalls)
        assertEquals(1, dao.rebuildFtsCalls)

        val progress = repo.syncProgress.value
        assertEquals(SyncStage.COMPLETED, progress.stage)
        assertTrue(progress.isFullSync)
        assertNull(progress.errorMessage)
        assertEquals(300L, progress.fromVersion)
        assertEquals(320L, progress.toVersion)
    }

    // -------------------------------------------------------------------------
    // Retry of an interrupted "re-fetch everything" after the process is gone
    // (`AppPreferences.lastSyncFailureWasFullRefetch`)
    // -------------------------------------------------------------------------

    @Test
    fun syncLibrary_interruptedFullRefetch_isRecordedNextToItsError_andRetriedFromScratchAfterRestart() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FULL_RETRY"
        prefs.zoteroUserId = "123456"
        // A watermark is on record and every key sits below it. Only a full pull re-reads them: an
        // incremental run asks for the changes since the watermark, finds none and reports the
        // library up to date.
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 300L,
                lastCollectionVersion = 300L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 1
            )
        )
        val keys = (0 until 60).map { idx -> "K%03d".format(idx) }
        val versions = keys.mapIndexed { idx, key -> key to (idx + 1).toLong() }
        val versionsJson = versions.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        val batches = listOf(
            versions.take(50).map { (key, version) -> key to version.toInt() },
            versions.drop(50).map { (key, version) -> key to version.toInt() }
        )
        val repo = failFastRepository()

        // ---- Attempt 1: "re-fetch everything" persists its first batch, then fails ----------
        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(jsonResponse(320, versionsJson))
        server.enqueue(jsonResponse(320, batchBody(batches[0])))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val interrupted = repo.syncLibraryWithResult(forceFullSync = true)
        assertTrue("The full pull must fail: $interrupted", interrupted.isFailure)
        repeat(5) { server.takeRequest(5, TimeUnit.SECONDS) }

        val reason = strings[R.string.data_zotero_sync_http_server_unavailable]
        val notice = strings.format(R.string.data_zotero_sync_full_refetch_incomplete, 50, 60, reason)
        assertEquals(notice, interrupted.exceptionOrNull()?.message)
        assertEquals(
            "The persistent strips show the sentence the run failed with",
            notice,
            dao.getSyncState()!!.lastError
        )
        assertEquals(notice, repo.syncProgress.value.message)
        assertTrue(
            "A full pull must not promise the saved progress of a sync that resumes",
            notice != strings.format(R.string.data_zotero_sync_incomplete_progress_saved, 50, 60, reason)
        )
        // The progress of a full pull is no checkpoint: the watermark is exactly where it was.
        assertEquals(300L, dao.getSyncState()!!.libraryVersion)
        assertEquals(5_000L, dao.getSyncState()!!.lastSyncTimestamp)
        assertTrue(
            "The repository must record that this error was left by a full pull",
            prefs.lastSyncFailureWasFullRefetch
        )

        // ---- The process is killed here. A new one has no in-memory evidence at all: ---------
        // the repository's progress is the default value and the ViewModel has not requested
        // anything yet. What is left is the error, and the record written next to it.
        val restarted = failFastRepository()
        assertEquals(SyncProgress(), restarted.syncProgress.value)
        val retryAsFullPull = MainViewModel.nextSyncRetryMode(
            lastRequestedFullSync = null,
            failedProgressIsFullSync = restarted.syncProgress.value
                .let { it.errorMessage != null && it.isFullSync },
            persistedFailureIsFullRefetch = prefs.lastSyncFailureWasFullRefetch
        )
        assertTrue("After a restart Retry must still replay the full pull", retryAsFullPull)
        assertFalse(
            "Without the record the very same inputs degrade the retry to an incremental run",
            MainViewModel.nextSyncRetryMode(
                lastRequestedFullSync = null,
                failedProgressIsFullSync = false,
                persistedFailureIsFullRefetch = false
            )
        )

        // ---- Attempt 2: Retry replays the full pull from version 0 --------------------------
        fakeNow = 1_741_555_555_000L
        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(jsonResponse(320, versionsJson))
        server.enqueue(jsonResponse(320, batchBody(batches[0])))
        server.enqueue(jsonResponse(320, batchBody(batches[1])))

        val retried = restarted.syncLibraryWithResult(forceFullSync = retryAsFullPull)
        assertTrue("The retried full pull must succeed: ${retried.exceptionOrNull()}", retried.isSuccess)
        assertTrue(retried.getOrThrow().isFullSync)

        val retryRun = (1..5).map { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertEquals("/users/123456/collections", retryRun[0].requestUrl?.encodedPath)
        assertEquals("0", retryRun[0].requestUrl?.queryParameter("since"))
        assertEquals("/users/123456/deleted", retryRun[1].requestUrl?.encodedPath)
        assertEquals("0", retryRun[1].requestUrl?.queryParameter("since"))
        assertEquals("/users/123456/items", retryRun[2].requestUrl?.encodedPath)
        assertEquals(
            "A retried full pull re-reads the item versions from version 0",
            "0",
            retryRun[2].requestUrl?.queryParameter("since")
        )
        assertEquals(
            "The first batch starts again at the very first key; nothing of the interrupted " +
                "attempt is reused as a starting point",
            batches[0].map { it.first },
            retryRun[3].requestUrl?.queryParameter("itemKey").orEmpty().split(",")
        )
        assertEquals(
            batches[1].map { it.first },
            retryRun[4].requestUrl?.queryParameter("itemKey").orEmpty().split(",")
        )

        assertEquals(60, dao.items.size)
        val finalState = dao.getSyncState()!!
        assertEquals(320L, finalState.libraryVersion)
        assertNull(finalState.lastError)
        assertFalse(
            "The completed run took the error; its record went with it",
            prefs.lastSyncFailureWasFullRefetch
        )
        // The retried run ends as a completed full pull: its completion line is the full-pull one,
        // followed by the per-type breakdown of the 60 papers it persisted.
        assertEquals(
            strings.plural(R.plurals.data_zotero_sync_full_refetch_completed, 60, "60") +
                strings.format(
                    R.string.data_zotero_sync_breakdown_wrapper,
                    strings.format(R.string.data_zotero_sync_breakdown_papers, 60)
                ),
            restarted.syncProgress.value.message
        )
    }

    @Test
    fun syncLibrary_fullRefetchFailingBeforeItsFirstBatch_isRecordedToo_andAnOrdinarySyncStillRunsIncrementally() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FULL_EARLY_FAIL"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 300L,
                lastCollectionVersion = 300L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 1
            )
        )
        val repo = failFastRepository()

        // ---- "re-fetch everything" fails on its very first item batch: nothing was persisted --
        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(jsonResponse(320, """{"ITEMOLD": 50}"""))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val interrupted = repo.syncLibraryWithResult(forceFullSync = true)
        assertTrue("The full pull must fail: $interrupted", interrupted.isFailure)
        repeat(4) { server.takeRequest(5, TimeUnit.SECONDS) }

        val reason = strings[R.string.data_zotero_sync_http_server_unavailable]
        val notice = strings.format(R.string.data_zotero_sync_full_refetch_failed, reason)
        assertEquals(
            "With nothing persisted there are no counts; the notice still says what a retry does",
            notice,
            interrupted.exceptionOrNull()?.message
        )
        assertEquals(notice, dao.getSyncState()!!.lastError)
        assertTrue(prefs.lastSyncFailureWasFullRefetch)
        assertEquals(300L, dao.getSyncState()!!.libraryVersion)

        // After a restart nothing in memory says so; the record does.
        val restarted = failFastRepository()
        assertEquals(SyncProgress(), restarted.syncProgress.value)
        assertTrue(
            MainViewModel.nextSyncRetryMode(
                lastRequestedFullSync = null,
                failedProgressIsFullSync = false,
                persistedFailureIsFullRefetch = prefs.lastSyncFailureWasFullRefetch
            )
        )

        // ---- An ordinary sync still runs incrementally: it asks for the changes since the -----
        // watermark, finds none and reports the library up to date. It does not finish the pull,
        // so the reminder stays: the error and, with it, the record that makes "Retry" replay
        // the pull. ITEMOLD is not repaired that way.
        fakeNow = 1_741_666_666_000L
        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(jsonResponse(320, "{}"))

        val ordinary = restarted.syncLibrary(forceFullSync = false)
        assertTrue("Expected the ordinary sync to succeed: ${ordinary.exceptionOrNull()}", ordinary.isSuccess)
        val ordinaryRun = (1..3).map { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertEquals("/users/123456/collections", ordinaryRun[0].requestUrl?.encodedPath)
        assertNotEquals("0", ordinaryRun[0].requestUrl?.queryParameter("since"))
        assertEquals("/users/123456/deleted", ordinaryRun[1].requestUrl?.encodedPath)
        assertEquals("300", ordinaryRun[1].requestUrl?.queryParameter("since"))
        assertEquals("/users/123456/items", ordinaryRun[2].requestUrl?.encodedPath)
        assertEquals("300", ordinaryRun[2].requestUrl?.queryParameter("since"))
        assertEquals(
            strings[R.string.data_zotero_sync_library_up_to_date],
            restarted.syncProgress.value.message
        )
        assertFalse("An incremental run does not repair a below-watermark row", dao.items.containsKey("ITEMOLD"))
        // The run succeeded as itself: the row says so, and nothing calls it a failure.
        assertEquals(320L, dao.getSyncState()!!.libraryVersion)
        assertEquals(1_741_666_666_000L, dao.getSyncState()!!.lastSyncTimestamp)
        assertEquals(SyncStage.COMPLETED, restarted.syncProgress.value.stage)
        assertNull(restarted.syncProgress.value.errorMessage)
        assertEquals(
            "The pull's error stays. Only its stale reason goes: that belonged to the run that " +
                "failed, and this one succeeded",
            strings[R.string.data_zotero_sync_full_refetch_unfinished],
            dao.getSyncState()!!.lastError
        )
        assertTrue(
            "The record stays with the error, so Retry still replays the full pull",
            prefs.lastSyncFailureWasFullRefetch
        )

        // ---- Dropping the pull is what takes the reminder off, and nothing else with it -------
        val afterAnotherRestart = failFastRepository()
        assertTrue(afterAnotherRestart.abandonPendingFullRefetch())
        assertNull("The error is gone", dao.getSyncState()!!.lastError)
        assertFalse("and its record with it", prefs.lastSyncFailureWasFullRefetch)
        assertEquals(
            "The watermark is not the pull's to take back",
            320L,
            dao.getSyncState()!!.libraryVersion
        )
        assertEquals(1_741_666_666_000L, dao.getSyncState()!!.lastSyncTimestamp)

        // Nothing is left to drop, and a second tap says so rather than claiming a success.
        assertFalse(afterAnotherRestart.abandonPendingFullRefetch())
        assertNull(dao.getSyncState()!!.lastError)

        // From here on a routine failure is its own again: its sentence, its bare reason on
        // record, and a routine retry.
        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val failedRoutine = afterAnotherRestart.syncLibrary(forceFullSync = false)
        assertTrue("Expected the routine sync to fail: $failedRoutine", failedRoutine.isFailure)
        repeat(3) { server.takeRequest(5, TimeUnit.SECONDS) }
        assertEquals(
            strings.format(R.string.data_zotero_sync_failed, reason),
            failedRoutine.exceptionOrNull()?.message
        )
        assertEquals(reason, dao.getSyncState()!!.lastError)
        assertFalse(prefs.lastSyncFailureWasFullRefetch)
        // A routine failure is not a pending pull: there is nothing to drop and the error stays.
        assertFalse(afterAnotherRestart.abandonPendingFullRefetch())
        assertEquals(reason, dao.getSyncState()!!.lastError)
    }

    @Test
    fun syncLibrary_routineRunFailingWhileAFullRefetchIsPending_isReportedAsThatPulls() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FULL_PENDING_THEN_FAIL"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 300L,
                lastCollectionVersion = 300L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 1
            )
        )
        val repo = failFastRepository()

        // ---- "re-fetch everything" fails before its first batch ------------------------------
        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(jsonResponse(320, """{"ITEMOLD": 50}"""))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        assertTrue(repo.syncLibraryWithResult(forceFullSync = true).isFailure)
        repeat(4) { server.takeRequest(5, TimeUnit.SECONDS) }
        val firstReason = strings[R.string.data_zotero_sync_http_server_unavailable]
        assertEquals(
            strings.format(R.string.data_zotero_sync_full_refetch_failed, firstReason),
            dao.getSyncState()!!.lastError
        )

        // ---- A routine sync fails too, for another reason -------------------------------------
        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(MockResponse().setResponseCode(403).setBody("forbidden"))

        val routine = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("Expected the routine sync to fail: $routine", routine.isFailure)
        val routineRun = (1..3).map { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertEquals(
            "A pending pull does not turn the routine sync into a full one",
            "300",
            routineRun[2].requestUrl?.queryParameter("since")
        )

        // "Retry" replays the pull for as long as it is pending, so the sentence the user reads
        // has to be the pull's, carrying the reason of the run that just failed. The routine
        // sentence would promise a saved checkpoint and an incremental retry, neither of which
        // the Retry button then performs.
        val secondReason = strings[R.string.data_zotero_sync_http_unauthorized]
        assertNotEquals(firstReason, secondReason)
        val notice = strings.format(R.string.data_zotero_sync_full_refetch_failed, secondReason)
        assertEquals(notice, routine.exceptionOrNull()?.message)
        assertEquals("The reason on record follows the latest failure", notice, dao.getSyncState()!!.lastError)
        assertEquals(notice, repo.syncProgress.value.errorMessage)
        assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
        assertFalse("The run itself was a routine one", repo.syncProgress.value.isFullSync)
        assertTrue("The pull is still pending", prefs.lastSyncFailureWasFullRefetch)
        assertEquals("The failed routine run left the watermark where it was", 300L, dao.getSyncState()!!.libraryVersion)
        assertTrue(
            MainViewModel.nextSyncRetryMode(
                lastRequestedFullSync = false,
                failedProgressIsFullSync = repo.syncProgress.value
                    .let { it.errorMessage != null && it.isFullSync },
                persistedFailureIsFullRefetch = prefs.lastSyncFailureWasFullRefetch
            )
        )
    }

    @Test
    fun syncLibrary_routineRunSucceedingWhileAFullRefetchIsPending_keepsTheRecordAcrossRestart_andRetryStillReplaysThePull() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FULL_PENDING_THEN_OK"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 300L,
                lastCollectionVersion = 300L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 1
            )
        )
        val repo = failFastRepository()

        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(jsonResponse(320, """{"ITEMOLD": 50}"""))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        assertTrue(repo.syncLibraryWithResult(forceFullSync = true).isFailure)
        repeat(4) { server.takeRequest(5, TimeUnit.SECONDS) }

        // A routine sync applies one real change above the watermark: the pending pull neither
        // blocks it nor turns it into a full one.
        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(jsonResponse(320, """{"KNEW": 305}"""))
        server.enqueue(jsonResponse(320, batchBody(listOf("KNEW" to 305))))

        val routine = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("Expected the routine sync to succeed: ${routine.exceptionOrNull()}", routine.isSuccess)
        assertEquals("collections, /deleted, versions, one batch", 8, server.requestCount)
        val outcome = routine.getOrThrow()
        assertFalse(outcome.isFullSync)
        assertEquals(320L, outcome.toVersion)
        assertTrue("The change above the watermark was applied", dao.items.containsKey("KNEW"))
        assertFalse("The below-watermark row still waits for the pull", dao.items.containsKey("ITEMOLD"))

        val state = dao.getSyncState()!!
        assertEquals(320L, state.libraryVersion)
        assertEquals(
            strings[R.string.data_zotero_sync_full_refetch_unfinished],
            state.lastError
        )
        assertTrue(prefs.lastSyncFailureWasFullRefetch)

        // After a process restart the reminder reads the same, and so does the retry decision.
        val restarted = failFastRepository()
        assertTrue(MainViewModel.isFullRefetchPending(state.lastError, prefs.lastSyncFailureWasFullRefetch))
        assertTrue(
            MainViewModel.nextSyncRetryMode(
                lastRequestedFullSync = null,
                failedProgressIsFullSync = false,
                persistedFailureIsFullRefetch = prefs.lastSyncFailureWasFullRefetch
            )
        )
    }

    @Test
    fun fullRefetchRecordWithoutAnErrorIsNoPendingPull_andDroppingItWritesNoSyncState() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_RECORD_WITHOUT_ERROR"
        prefs.zoteroUserId = "123456"
        // The repository never writes the record without the error it describes. Should one
        // survive anyway, it must not speak for an error that is not there.
        prefs.lastSyncFailureWasFullRefetch = true
        val repo = failFastRepository()

        assertFalse("Nothing is on record to drop", repo.abandonPendingFullRefetch())
        assertNull("No sync state existed; dropping the pull must not invent one", dao.getSyncState())

        // A routine failure is reported as its own, and the stray record goes with it.
        server.enqueue(jsonResponse(320, "[]"))
        server.enqueue(emptyDeletedResponse(320))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val failed = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(failed.isFailure)
        repeat(3) { server.takeRequest(5, TimeUnit.SECONDS) }
        val reason = strings[R.string.data_zotero_sync_http_server_unavailable]
        assertEquals(strings.format(R.string.data_zotero_sync_failed, reason), failed.exceptionOrNull()?.message)
        assertEquals(reason, dao.getSyncState()!!.lastError)
        assertFalse(prefs.lastSyncFailureWasFullRefetch)
        assertFalse(MainViewModel.isFullRefetchPending(reason, prefs.lastSyncFailureWasFullRefetch))
    }

    @Test
    fun syncLibrary_failedIncrementalRun_isNotRecordedAsAFullRefetch_notEvenAFirstSync() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_INCREMENTAL_FAIL"
        prefs.zoteroUserId = "123456"
        val keys = (0 until 60).map { idx -> "K%03d".format(idx) }
        val repo = failFastRepository()
        val reason = strings[R.string.data_zotero_sync_http_server_unavailable]

        /** One routine sync over [keys] that persists its first batch and fails on the second. */
        suspend fun assertRoutineFailureIsResumable(label: String, firstVersion: Int) {
            val versions = keys.mapIndexed { idx, key -> key to (firstVersion + idx).toLong() }
            val versionsJson = versions.joinToString(prefix = "{", postfix = "}") { (key, version) ->
                "\"$key\": $version"
            }
            server.enqueue(jsonResponse(firstVersion + 100, "[]"))
            server.enqueue(emptyDeletedResponse(firstVersion + 100))
            server.enqueue(jsonResponse(firstVersion + 100, versionsJson))
            server.enqueue(
                jsonResponse(
                    firstVersion + 100,
                    batchBody(versions.take(50).map { (key, version) -> key to version.toInt() })
                )
            )
            server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

            val failed = repo.syncLibraryWithResult(forceFullSync = false)
            assertTrue("$label must fail: $failed", failed.isFailure)
            repeat(5) { server.takeRequest(5, TimeUnit.SECONDS) }

            assertEquals(
                "$label resumes from its checkpoint, so its notice may say so",
                strings.format(R.string.data_zotero_sync_incomplete_progress_saved, 50, 60, reason),
                failed.exceptionOrNull()?.message
            )
            // As for every resumable sync, the error put on record stays the bare reason.
            assertEquals(reason, dao.getSyncState()!!.lastError)
            assertEquals(
                "$label kept its checkpoint (the first persisted batch)",
                (firstVersion + 49).toLong(),
                dao.getSyncState()!!.libraryVersion
            )
            assertFalse(
                "$label is not a re-fetch everything; Retry must not turn into one",
                prefs.lastSyncFailureWasFullRefetch
            )
            assertFalse(
                "$label: after a restart its retry stays incremental",
                MainViewModel.nextSyncRetryMode(
                    lastRequestedFullSync = null,
                    failedProgressIsFullSync = false,
                    persistedFailureIsFullRefetch = prefs.lastSyncFailureWasFullRefetch
                )
            )
        }

        // A plain incremental sync: the watermark is 100 and the versions start at 101.
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 1
            )
        )
        assertRoutineFailureIsResumable(label = "An incremental sync", firstVersion = 101)

        // A first sync has no watermark, so the run reports isFullSync = true although nobody
        // asked for a full pull: a retry of it is still a full pull on the server.
        dao.clearAllLibraryData()
        assertTrue(dao.items.isEmpty())
        assertNull(dao.getSyncState())
        assertRoutineFailureIsResumable(label = "A first sync", firstVersion = 1)
    }

    @Test
    fun syncLibrary_cancellationMidRunDoesNotReportCompletionOrAdvanceWatermark() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CANCEL"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 7
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        // The successful first page asks for a 30s cooldown. The next request therefore parks in
        // a cancellable `delay`, which is where this test cancels the run; no second request is
        // ever dispatched and the test does not have to wait for the cooldown.
        server.enqueue(jsonResponse(300, "[]").addHeader("Backoff", "30"))

        var syncReturnedNormally = false
        var thrown: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                repo.syncLibraryWithResult(forceFullSync = false)
                syncReturnedNormally = true
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        withTimeout(5_000L) { while (server.requestCount < 1) delay(10L) }
        withTimeout(10_000L) { job.cancelAndJoin() }

        assertTrue("The cancelled sync must be a cancelled Job", job.isCancelled)
        assertTrue(
            "Cancellation must propagate through the repository, got: $thrown",
            thrown is CancellationException
        )
        assertFalse("A cancelled run must never hand back a sync Result", syncReturnedNormally)
        assertEquals("Cancellation must not let the next request escape", 1, server.requestCount)

        val progress = repo.syncProgress.value
        assertFalse("Cancel must not leave the run marked as running", progress.isRunning)
        assertTrue(
            "Cancel must not fabricate a completed run, got ${progress.stage}",
            progress.stage == SyncStage.FETCHING_COLLECTIONS || progress.stage == SyncStage.FETCHING_DELETED
        )
        assertNull("User-initiated cancel is not an error", progress.errorMessage)
        val completedPrefix = strings.pluralForms("data_zotero_sync_completed_changes")
            .getValue("other")
            .substringBefore("%1\$s")
            .substringBefore("：")
        val upToDateSuffix = strings[R.string.data_zotero_sync_library_up_to_date]
            .substringAfter("文库")
        val refetchPrefix = strings.pluralForms("data_zotero_sync_full_refetch_completed")
            .getValue("other")
            .substringBefore("，")
        assertFalse(progress.message.contains(completedPrefix))
        assertFalse(progress.message.contains(upToDateSuffix))
        assertFalse(progress.message.contains(refetchPrefix))

        val state = dao.getSyncState()!!
        assertEquals("A cancelled run must not advance the library watermark", 100L, state.libraryVersion)
        assertEquals(100L, state.lastCollectionVersion)
        assertEquals(
            "A cancelled run must not claim a successful sync timestamp",
            5_000L,
            state.lastSyncTimestamp
        )
        assertNull(state.lastError)
        assertTrue(dao.collections.isEmpty())
        assertTrue(dao.items.isEmpty())
        assertEquals(0, dao.refreshAllCalls)
        assertEquals(0, dao.rebuildFtsCalls)
    }

    @Test
    fun syncLibrary_cancelledMidRunPersistsParseFailureCount() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CANCEL_PARSE"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        // Batch 1 has 50 keys, versions 110..159: version 110 is malformed and the 49 others are
        // healthy. One key (version 160) remains for a second batch that is never requested.
        val versionEntries = mutableListOf("BROKEN1" to 110)
        for (version in 111..160) versionEntries += "K$version" to version
        val versionsJson = versionEntries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        val firstBatchJson = mutableListOf("""{"key":"BROKEN1","version":110}""")
        for (version in 111..159) firstBatchJson += minimalItemJson("K$version", version)

        server.enqueue(jsonResponse(100, "[]")) // collections
        server.enqueue(emptyDeletedResponse(300)) // /deleted
        server.enqueue(jsonResponse(300, versionsJson)) // changed keys
        // The first batch asks for a 30s cooldown, so the next request parks in a cancellable
        // `delay`; cancelling there lets the test finish without waiting for the cooldown.
        server.enqueue(
            jsonResponse(300, firstBatchJson.joinToString(prefix = "[", postfix = "]"))
                .addHeader("Backoff", "30")
        )

        var syncReturnedNormally = false
        var thrown: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                repo.syncLibraryWithResult(forceFullSync = false)
                syncReturnedNormally = true
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        // Progress moves only after the batch transaction and its watermarks are persisted.
        withTimeout(10_000L) { while (repo.syncProgress.value.currentCount < 50) delay(10L) }
        withTimeout(10_000L) { job.cancelAndJoin() }

        assertTrue("The cancelled sync must be a cancelled Job", job.isCancelled)
        assertTrue(
            "Cancellation must propagate through the repository, got: $thrown",
            thrown is CancellationException
        )
        assertFalse("A cancelled run must never hand back a sync Result", syncReturnedNormally)
        assertEquals("Cancellation must not let the second batch escape", 4, server.requestCount)

        val state = dao.getSyncState()!!
        assertEquals(
            "The first batch keeps its failure-capped checkpoint",
            109L,
            state.libraryVersion
        )
        assertEquals(100L, state.lastCollectionVersion)
        assertEquals(
            "A cancelled run must not claim a successful sync timestamp",
            5_000L,
            state.lastSyncTimestamp
        )
        assertNull(state.lastError)
        assertEquals("Only the healthy records of the first batch are persisted", 49, dao.items.size)
        assertFalse(dao.items.containsKey("BROKEN1"))

        val progress = repo.syncProgress.value
        assertFalse("Cancel must not leave the run marked as running", progress.isRunning)
        assertNull("User-initiated cancel is not an error", progress.errorMessage)
        assertEquals(
            "Cancelling after a persisted batch must keep that batch's parse-failure count",
            mapOf("BROKEN1" to 1),
            prefs.parseFailureCounts
        )
        assertEquals(
            "A cancelled run with a pending parse failure keeps this run's confirmed max version",
            159L,
            prefs.parseFailureAppliedThroughVersion
        )
    }

    @Test
    fun syncLibrary_cancelledMidRunPersistsClearedParseFailureCounts() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CANCEL_PARSE_CLEAR"
        prefs.zoteroUserId = "123456"
        prefs.parseFailureCounts = mapOf("K111" to 2, "OUTSIDE1" to 1)
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 0
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        // Batch 1 has 50 healthy keys, versions 110..159; one key (version 160) remains for a
        // second batch that is never requested. K111 was in the failure streak and now parses;
        // OUTSIDE1 is untouched by this run.
        val versionsJson = (110..160).joinToString(prefix = "{", postfix = "}") { version ->
            "\"K$version\": $version"
        }
        val firstBatchJson = (110..159).joinToString(prefix = "[", postfix = "]") { version ->
            minimalItemJson("K$version", version)
        }

        server.enqueue(jsonResponse(100, "[]")) // collections
        server.enqueue(emptyDeletedResponse(300)) // /deleted
        server.enqueue(jsonResponse(300, versionsJson)) // changed keys
        server.enqueue(jsonResponse(300, firstBatchJson).addHeader("Backoff", "30"))

        var syncReturnedNormally = false
        var thrown: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                repo.syncLibraryWithResult(forceFullSync = false)
                syncReturnedNormally = true
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        withTimeout(10_000L) { while (repo.syncProgress.value.currentCount < 50) delay(10L) }
        withTimeout(10_000L) { job.cancelAndJoin() }

        assertTrue("The cancelled sync must be a cancelled Job", job.isCancelled)
        assertTrue(
            "Cancellation must propagate through the repository, got: $thrown",
            thrown is CancellationException
        )
        assertFalse("A cancelled run must never hand back a sync Result", syncReturnedNormally)
        assertEquals("Cancellation must not let the second batch escape", 4, server.requestCount)

        val state = dao.getSyncState()!!
        assertEquals("The healthy first batch advances the watermark", 159L, state.libraryVersion)
        assertEquals(100L, state.lastCollectionVersion)
        assertEquals(
            "A cancelled run must not claim a successful sync timestamp",
            5_000L,
            state.lastSyncTimestamp
        )
        assertNull(state.lastError)
        assertEquals("All records of the first batch are persisted", 50, dao.items.size)

        val progress = repo.syncProgress.value
        assertFalse("Cancel must not leave the run marked as running", progress.isRunning)
        assertNull("User-initiated cancel is not an error", progress.errorMessage)
        assertEquals(
            "Cancelling after a persisted batch must keep the cleared streak on record",
            mapOf("OUTSIDE1" to 1),
            prefs.parseFailureCounts
        )
    }

    @Test
    fun syncLibrary_cancelDuringRetryWaitClearsRetryOverlayAndDoesNotRetryAgain() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CANCEL_RETRY_WAIT"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 7
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            maxRetries = 3,
            minDelayMs = 30_000L,
            baseDelayMs = 30_000L,
            maxDelayMs = 30_000L,
            minRequestIntervalMs = 0L,
            maxServerHintSeconds = 60L
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .addHeader("Retry-After", "30")
                .setBody("server busy")
        )

        var returnedResult: Result<SyncOutcome>? = null
        var thrown: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                returnedResult = repo.syncLibraryWithResult(forceFullSync = false)
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        withTimeout(5_000L) {
            while (
                repo.syncProgress.value.retryAttempt != 1 ||
                repo.syncProgress.value.retryDelaySeconds != 30
            ) {
                delay(10L)
            }
        }
        withTimeout(5_000L) { job.cancelAndJoin() }

        assertTrue("The cancelled sync must be a cancelled Job", job.isCancelled)
        assertTrue(
            "Cancellation must propagate through the repository, got: $thrown",
            thrown is CancellationException
        )
        assertNull("A cancelled run must never hand back a sync Result", returnedResult)
        assertEquals("Cancellation must not let the retry escape", 1, server.requestCount)

        val progress = repo.syncProgress.value
        assertFalse("Cancel must not leave the run marked as running", progress.isRunning)
        assertNull("User-initiated cancel is not an error", progress.errorMessage)
        assertEquals("Cancel must clear the retry attempt overlay", 0, progress.retryAttempt)
        assertEquals("Cancel must clear the retry delay overlay", 0, progress.retryDelaySeconds)
        assertEquals("Cancel must clear the cooldown overlay", 0, progress.cooldownSeconds)
        assertEquals("Cancel must clear the retry message", "", progress.message)

        val state = dao.getSyncState()!!
        assertNull(state.lastError)
        assertEquals("A cancelled run must not advance the library watermark", 100L, state.libraryVersion)
        assertEquals(100L, state.lastCollectionVersion)
        assertEquals(5_000L, state.lastSyncTimestamp)
    }

    @Test
    fun syncLibrary_cancelDuringCooldownWaitClearsCooldownOverlay() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CANCEL_COOLDOWN_WAIT"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 7
            )
        )
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            minRequestIntervalMs = 0L,
            maxServerHintSeconds = 60L
        )
        server.enqueue(jsonResponse(300, "[]").addHeader("Backoff", "30"))

        var returnedResult: Result<SyncOutcome>? = null
        var thrown: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                returnedResult = repo.syncLibraryWithResult(forceFullSync = false)
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        withTimeout(5_000L) {
            while (repo.syncProgress.value.cooldownSeconds != 30) {
                delay(10L)
            }
        }
        withTimeout(5_000L) { job.cancelAndJoin() }

        assertTrue("The cancelled sync must be a cancelled Job", job.isCancelled)
        assertTrue(
            "Cancellation must propagate through the repository, got: $thrown",
            thrown is CancellationException
        )
        assertNull("A cancelled run must never hand back a sync Result", returnedResult)
        assertEquals("Cancellation must not let the next request escape", 1, server.requestCount)

        val progress = repo.syncProgress.value
        assertFalse("Cancel must not leave the run marked as running", progress.isRunning)
        assertEquals("Cancel must clear the cooldown overlay", 0, progress.cooldownSeconds)
        assertEquals("Cancel must clear the retry attempt overlay", 0, progress.retryAttempt)
        assertEquals("Cancel must clear the retry delay overlay", 0, progress.retryDelaySeconds)
        assertEquals("Cancel must clear the cooldown message", "", progress.message)
        assertNull("User-initiated cancel is not an error", progress.errorMessage)

        val state = dao.getSyncState()!!
        assertNull(state.lastError)
        assertEquals("A cancelled run must not advance the library watermark", 100L, state.libraryVersion)
        assertEquals(100L, state.lastCollectionVersion)
        assertEquals(5_000L, state.lastSyncTimestamp)
    }

    // -------------------------------------------------------------------------
    // First-sync speed: the tests below count requests, writes and SQL scans so
    // duplicate work stays removed without relying on wall-clock timings.
    // -------------------------------------------------------------------------

    @Test
    fun syncLibrary_forceFullSyncSkipsTopItemsPrefetchAndWritesEachItemOnce() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FORCE_NO_TOP"
        prefs.zoteroUserId = "123456"
        val keys = (1..500).map { "ITEM" + it.toString().padStart(4, '0') }
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 1
            )
        )
        dao.upsertItems(
            listOf(
                ItemEntity(
                    key = keys.first(),
                    itemType = "journalArticle",
                    title = "Existing paper",
                    version = 100L
                )
            )
        )
        dao.itemWriteCounts.clear()
        val versionsJson = keys.joinToString(prefix = "{", postfix = "}") { "\"$it\": 200" }
        val topRequests = CopyOnWriteArrayList<RecordedRequest>()
        val batchKeyLists = CopyOnWriteArrayList<List<String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(200, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(200)
                    path.endsWith("/items/top") -> {
                        topRequests.add(request)
                        val start = url?.queryParameter("start")?.toIntOrNull() ?: 0
                        val pageKeys = keys.drop(start).take(100)
                        jsonResponse(
                            200,
                            pageKeys.joinToString(prefix = "[", postfix = "]") { minimalItemJson(it, 200) }
                        ).addHeader("Total-Results", keys.size.toString())
                    }
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(200, versionsJson)
                        } else {
                            val requested = url?.queryParameter("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotEmpty() }
                            batchKeyLists.add(requested)
                            jsonResponse(
                                200,
                                requested.joinToString(prefix = "[", postfix = "]") { minimalItemJson(it, 200) }
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        val outcome = repo.syncLibraryWithResult(forceFullSync = true).getOrThrow()

        assertEquals(
            "an explicit full re-fetch already has the library on screen and must not pre-read /items/top",
            emptyList<RecordedRequest>(),
            topRequests
        )
        assertEquals(500, outcome.papersChanged)
        assertEquals(500, outcome.processedCount)
        assertEquals(200L, outcome.toVersion)
        assertEquals("the authoritative loop still fetches every key of a full re-fetch", 500, batchKeyLists.flatten().size)
        assertEquals("every item is written once, not once by /items/top and once by the batches", setOf(1), dao.itemWriteCounts.values.toSet())
    }

    @Test
    fun syncLibrary_firstSyncWithExistingActiveItemsSkipsTopItemsPrefetch() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FIRST_WITH_LOCAL"
        prefs.zoteroUserId = "123456"
        val keys = (1..500).map { "ITEM" + it.toString().padStart(4, '0') }
        // No sync_state yet, but a previous interrupted run already left an active row behind:
        // this is not the empty-library first sync that pre-reads /items/top.
        dao.upsertItems(
            listOf(ItemEntity(key = keys.first(), itemType = "journalArticle", title = "Earlier row", version = 1L))
        )
        dao.itemWriteCounts.clear()
        val versionsJson = keys.joinToString(prefix = "{", postfix = "}") { "\"$it\": 200" }
        val topRequests = CopyOnWriteArrayList<RecordedRequest>()
        val batchKeyLists = CopyOnWriteArrayList<List<String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(200, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(200)
                    path.endsWith("/items/top") -> {
                        topRequests.add(request)
                        val start = url?.queryParameter("start")?.toIntOrNull() ?: 0
                        val pageKeys = keys.drop(start).take(100)
                        jsonResponse(
                            200,
                            pageKeys.joinToString(prefix = "[", postfix = "]") { minimalItemJson(it, 200) }
                        ).addHeader("Total-Results", keys.size.toString())
                    }
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(200, versionsJson)
                        } else {
                            val requested = url?.queryParameter("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotEmpty() }
                            batchKeyLists.add(requested)
                            jsonResponse(
                                200,
                                requested.joinToString(prefix = "[", postfix = "]") { minimalItemJson(it, 200) }
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        val outcome = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(
            "only a first sync into an empty local library pre-reads /items/top",
            emptyList<RecordedRequest>(),
            topRequests
        )
        assertEquals(500, batchKeyLists.flatten().size)
        assertEquals(500, outcome.papersChanged)
        assertEquals(setOf(1), dao.itemWriteCounts.values.toSet())
    }

    @Test
    fun syncLibrary_forceFullSyncOnAnEmptyLibrarySkipsTopItemsPrefetch() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FORCE_EMPTY_NO_TOP"
        prefs.zoteroUserId = "123456"
        val keys = (1..500).map { "EMP%04d".format(it) }
        val versionsJson = keys.joinToString(prefix = "{", postfix = "}") { "\"$it\": 200" }
        val topRequests = CopyOnWriteArrayList<RecordedRequest>()
        val batchKeyLists = CopyOnWriteArrayList<List<String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(200, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(200)
                    path.endsWith("/items/top") -> {
                        topRequests.add(request)
                        jsonResponse(
                            200,
                            keys.take(100).joinToString(prefix = "[", postfix = "]") {
                                minimalItemJson(it, 200)
                            }
                        ).addHeader("Total-Results", keys.size.toString())
                    }
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(200, versionsJson)
                        } else {
                            val requested = url?.queryParameter("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotEmpty() }
                            batchKeyLists.add(requested)
                            jsonResponse(
                                200,
                                requested.joinToString(prefix = "[", postfix = "]") { minimalItemJson(it, 200) }
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        val outcome = repo.syncLibraryWithResult(forceFullSync = true).getOrThrow()

        assertEquals(
            "forceFullSync must skip /items/top even when the local library is empty",
            emptyList<RecordedRequest>(),
            topRequests
        )
        assertEquals(500, batchKeyLists.flatten().size)
        assertEquals(500, outcome.papersChanged)
        assertEquals(setOf(1), dao.itemWriteCounts.values.toSet())
        assertEquals(500, dao.ftsEntries.size)
        assertEquals(1, dao.rebuildFtsCalls)
    }

    @Test
    fun syncLibrary_firstSyncBelowTopPrefetchThresholdSkipsTopItemsPrefetch() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_BELOW_TOP_THRESHOLD"
        prefs.zoteroUserId = "123456"
        val keys = (1..499).map { "LOW%04d".format(it) }
        val versionsJson = keys.joinToString(prefix = "{", postfix = "}") { "\"$it\": 200" }
        val topRequests = CopyOnWriteArrayList<RecordedRequest>()
        val batchKeyLists = CopyOnWriteArrayList<List<String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(200, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(200)
                    path.endsWith("/items/top") -> {
                        topRequests.add(request)
                        jsonResponse(
                            200,
                            keys.take(100).joinToString(prefix = "[", postfix = "]") {
                                minimalItemJson(it, 200)
                            }
                        ).addHeader("Total-Results", keys.size.toString())
                    }
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(200, versionsJson)
                        } else {
                            val requested = url?.queryParameter("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotEmpty() }
                            batchKeyLists.add(requested)
                            jsonResponse(
                                200,
                                requested.joinToString(prefix = "[", postfix = "]") { minimalItemJson(it, 200) }
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        val outcome = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(
            "499 keys are below the 500-key prefetch threshold",
            emptyList<RecordedRequest>(),
            topRequests
        )
        assertEquals(499, batchKeyLists.flatten().size)
        assertEquals(499, outcome.papersChanged)
        assertEquals(setOf(1), dao.itemWriteCounts.values.toSet())
        assertEquals(499, dao.ftsEntries.size)
        assertEquals(1, dao.rebuildFtsCalls)
    }

    @Test
    fun syncLibrary_firstSyncWithOnlyDeletedOrTrashedRowsStillPreReadsTopItems() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_ONLY_INACTIVE_ROWS"
        prefs.zoteroUserId = "123456"
        val keys = (1..500).map { "ACT%04d".format(it) }
        val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        dao.upsertItems(
            listOf(
                ItemEntity(
                    key = "DELETED1",
                    itemType = "journalArticle",
                    title = "Deleted row",
                    version = 1L,
                    deleted = true
                ),
                ItemEntity(
                    key = "TRASHED1",
                    itemType = "journalArticle",
                    title = "Trashed row",
                    version = 1L,
                    isTrashed = true
                )
            )
        )
        dao.itemWriteCounts.clear()
        val topRequests = CopyOnWriteArrayList<RecordedRequest>()
        val batchKeyLists = CopyOnWriteArrayList<List<String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(500, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(500)
                    path.endsWith("/items/top") -> {
                        topRequests.add(request)
                        jsonResponse(
                            500,
                            keys.joinToString(prefix = "[", postfix = "]") {
                                minimalItemJson(it, versionOf.getValue(it))
                            }
                        ).addHeader("Total-Results", keys.size.toString())
                    }
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(500, versionsJson)
                        } else {
                            val requested = url?.queryParameter("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotEmpty() }
                            batchKeyLists.add(requested)
                            jsonResponse(
                                500,
                                requested.joinToString(prefix = "[", postfix = "]") {
                                    minimalItemJson(it, versionOf.getValue(it))
                                }
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        val outcome = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(listOf("0"), topRequests.map { it.requestUrl?.queryParameter("start") })
        assertTrue("only inactive rows exist locally, so top items come from the prefetch", batchKeyLists.isEmpty())
        assertEquals(500, outcome.papersChanged)
        assertEquals(500L, dao.getSyncState()!!.libraryVersion)
        assertEquals(keys.toSet(), dao.ftsEntries.map { it.itemKey }.toSet())
        assertTrue(keys.all { dao.itemWriteCounts[it] == 1 })
        assertFalse(dao.ftsRebuildPending)
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals(0, dao.ftsDeleteScanCalls)
    }

    @Test
    fun syncLibrary_firstSyncSkipsTopPersistedItemsAndKeepsTheirCheckpointPositions() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_TOP_SKIP"
        prefs.zoteroUserId = "123456"
        val topKeys = (1..100).map { "TOP%04d".format(it) }
        val childKeys = (1..400).map { "CHD%04d".format(it) }
        val versionOf: Map<String, Int> =
            topKeys.mapIndexed { index, key -> key to index + 1 }.toMap() +
                childKeys.mapIndexed { index, key -> key to index + 101 }.toMap()
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        val topRequests = CopyOnWriteArrayList<RecordedRequest>()
        val batchKeyLists = CopyOnWriteArrayList<List<String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(500, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(500)
                    path.endsWith("/items/top") -> {
                        topRequests.add(request)
                        jsonResponse(
                            500,
                            topKeys.joinToString(prefix = "[", postfix = "]") {
                                minimalItemJson(it, versionOf.getValue(it))
                            }
                        ).addHeader("Total-Results", topKeys.size.toString())
                    }
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(500, versionsJson)
                        } else {
                            val requested = url?.queryParameter("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotEmpty() }
                            batchKeyLists.add(requested)
                            if (requested.any { it.startsWith("CHD") }) {
                                MockResponse().setResponseCode(500).setBody("boom")
                            } else {
                                jsonResponse(
                                    500,
                                    requested.joinToString(prefix = "[", postfix = "]") {
                                        minimalItemJson(it, versionOf.getValue(it))
                                    }
                                )
                            }
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(
            maxRetries = 0,
            minDelayMs = 1L,
            baseDelayMs = 1L,
            maxDelayMs = 5L,
            minRequestIntervalMs = 0L
        )

        val result = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("the run stops at the failing child batch: $result", result.isFailure)

        assertEquals(
            "the prefetch reads /items/top once instead of a page per 100 top items",
            listOf("0"),
            topRequests.map { it.requestUrl?.queryParameter("start") }
        )
        assertEquals(
            "all 100 top items came from /items/top, so only the first unpersisted child batch is requested",
            1,
            batchKeyLists.size
        )
        assertEquals(childKeys.take(50), batchKeyLists.single())
        assertEquals("only the /items/top page is written", 1, dao.persistedItemKeyBatches.size)
        assertEquals(100, dao.items.size)
        assertTrue("top-persisted items are not rewritten by the authoritative loop", dao.itemWriteCounts.values.all { it == 1 })
        assertEquals(
            "skipped keys keep their positions in sortedKeys: the checkpoint stops just below the first unpersisted child version",
            100L,
            dao.getSyncState()!!.libraryVersion
        )
        assertEquals("the failure cleanup rebuilt FTS for the already persisted top items", topKeys.toSet(), dao.ftsEntries.map { it.itemKey }.toSet())
        assertFalse("the rebuild also cleared the pending marker", dao.ftsRebuildPending)
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals("no batch scanned or deleted from the FTS index", 0, dao.ftsDeleteScanCalls)
    }

    @Test
    fun syncLibrary_firstSyncRefetchesTopPersistedItemWhoseVersionChanged() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_TOP_VERSION_CHANGED"
        prefs.zoteroUserId = "123456"
        val topKeys = (1..100).map { "TOP%04d".format(it) }
        val childKeys = (1..400).map { "CHD%04d".format(it) }
        val changedKey = topKeys.first()
        // The /items/top page shows the changed item at its old version; format=versions already
        // reports the newer one, so the authoritative loop must fetch that single key.
        val versionOf: Map<String, Int> =
            topKeys.associateWith { 100 } +
                mapOf(changedKey to 101) +
                childKeys.associateWith { 200 }
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        val batchKeyLists = CopyOnWriteArrayList<List<String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(200, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(200)
                    path.endsWith("/items/top") -> jsonResponse(
                        200,
                        topKeys.joinToString(prefix = "[", postfix = "]") { minimalItemJson(it, 100) }
                    ).addHeader("Total-Results", topKeys.size.toString())
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(200, versionsJson)
                        } else {
                            val requested = url?.queryParameter("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotEmpty() }
                            batchKeyLists.add(requested)
                            jsonResponse(
                                200,
                                requested.joinToString(prefix = "[", postfix = "]") {
                                    minimalItemJson(it, versionOf.getValue(it))
                                }
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        val outcome = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(500, outcome.papersChanged)
        assertEquals(200L, outcome.toVersion)
        assertEquals("only the changed top key plus the 400 children are requested", 9, batchKeyLists.size)
        assertEquals(listOf(changedKey), batchKeyLists.first())
        assertEquals(setOf(changedKey) + childKeys.toSet(), batchKeyLists.flatten().toSet())
        assertEquals(401, batchKeyLists.flatten().size)
        assertEquals(101L, dao.items.getValue(changedKey).version)
        assertEquals("the changed item is written by /items/top and again at its newer version", 2, dao.itemWriteCounts.getValue(changedKey))
        assertTrue(
            "every unchanged top item is written once",
            topKeys.drop(1).all { dao.itemWriteCounts.getValue(it) == 1 }
        )
        assertEquals(500, dao.ftsEntries.size)
        assertEquals(1, dao.rebuildFtsCalls)
        assertFalse(dao.ftsRebuildPending)
        assertEquals(0, dao.ftsDeleteScanCalls)
    }

    @Test
    fun syncLibrary_allTopPersistedFirstSyncAdvancesWatermarkEvenWithoutVersionHeaders() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_TOP_NO_HEADER"
        prefs.zoteroUserId = "123456"
        val keys = (1..500).map { "HDR%04d".format(it) }
        val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        val batchRequests = CopyOnWriteArrayList<RecordedRequest>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> MockResponse().setResponseCode(200).setBody("[]")
                    path.endsWith("/deleted") -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"collections":[],"items":[],"searches":[],"tags":[]}""")
                    path.endsWith("/items/top") -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Total-Results", keys.size.toString())
                        .setBody(
                            keys.joinToString(prefix = "[", postfix = "]") {
                                minimalItemJson(it, versionOf.getValue(it))
                            }
                        )
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            MockResponse().setResponseCode(200).setBody(versionsJson)
                        } else {
                            batchRequests.add(request)
                            MockResponse().setResponseCode(400).setBody("top-persisted keys must not be fetched")
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        val outcome = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertTrue("all 500 top items were persisted by the prefetch", batchRequests.isEmpty())
        assertEquals(500, dao.items.size)
        assertEquals(setOf(1), dao.itemWriteCounts.values.toSet())
        assertEquals(500, outcome.changedTotal)
        assertEquals(500, outcome.processedCount)
        assertEquals(500, outcome.papersChanged)
        assertEquals("the watermark reaches the highest persisted listed version", 500L, outcome.toVersion)
        assertEquals(500L, dao.getSyncState()!!.libraryVersion)
        assertEquals(500, dao.ftsEntries.size)
        assertEquals(1, dao.rebuildFtsCalls)
        assertFalse(dao.ftsRebuildPending)
        assertEquals(0, dao.ftsDeleteScanCalls)
    }

    @Test
    fun syncLibrary_firstSyncCountsOverlappingTopPagesOnce() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_TOP_OVERLAP"
        prefs.zoteroUserId = "123456"
        val keys = (1..600).map { "DUP%04d".format(it) }
        val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        val topStarts = CopyOnWriteArrayList<String>()
        val batchKeyLists = CopyOnWriteArrayList<List<String>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(600, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(600)
                    path.endsWith("/items/top") -> {
                        val start = url?.queryParameter("start")?.toIntOrNull() ?: 0
                        topStarts.add(start.toString())
                        // Page two slides back by one record, so DUP0100 is returned twice and
                        // DUP0200 is missing from the prefetch and must be fetched by the loop.
                        val indices = if (start == 100) {
                            99 until 199
                        } else {
                            start until (start + 100)
                        }
                        jsonResponse(
                            600,
                            indices.joinToString(prefix = "[", postfix = "]") { index ->
                                minimalItemJson(keys[index], versionOf.getValue(keys[index]))
                            }
                        ).addHeader("Total-Results", keys.size.toString())
                    }
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(600, versionsJson)
                        } else {
                            val requested = url?.queryParameter("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotEmpty() }
                            batchKeyLists.add(requested)
                            jsonResponse(
                                600,
                                requested.joinToString(prefix = "[", postfix = "]") {
                                    minimalItemJson(it, versionOf.getValue(it))
                                }
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        val outcome = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(listOf("0", "100", "200", "300", "400", "500"), topStarts)
        assertEquals("the one key missing from /items/top is fetched by the authoritative loop", listOf(keys[199]), batchKeyLists.flatten())
        assertEquals("a key repeated across pages is counted once", 600, outcome.papersChanged)
        assertEquals(600, outcome.processedCount)
        assertEquals(600L, dao.getSyncState()!!.libraryVersion)
        assertEquals(600, dao.ftsEntries.size)
        assertEquals(1, dao.rebuildFtsCalls)
        assertFalse(dao.ftsRebuildPending)
        assertEquals(0, dao.ftsDeleteScanCalls)
    }

    @Test
    fun syncLibrary_cancelledDuringTopPrefetchRebuildsFtsForPersistedPage() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CANCEL_TOP_PREFETCH"
        prefs.zoteroUserId = "123456"
        val keys = (1..500).map { "TOP%04d".format(it) }
        val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        val topStarts = CopyOnWriteArrayList<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(500, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(500)
                    path.endsWith("/items/top") -> {
                        val start = url?.queryParameter("start") ?: ""
                        topStarts.add(start)
                        if (start == "0") {
                            jsonResponse(
                                500,
                                keys.take(100).joinToString(prefix = "[", postfix = "]") {
                                    minimalItemJson(it, versionOf.getValue(it))
                                }
                            ).addHeader("Total-Results", keys.size.toString())
                                .addHeader("Backoff", "30")
                        } else {
                            MockResponse().setResponseCode(400).setBody("top page 2 must not be requested")
                        }
                    }
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(500, versionsJson)
                        } else {
                            MockResponse().setResponseCode(400).setBody("no batch may run before cancellation")
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = createRepository(
            OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
            topFirstEnabled = true
        )
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        var syncReturnedNormally = false
        var thrown: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                repo.syncLibraryWithResult(forceFullSync = false)
                syncReturnedNormally = true
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        withTimeout(10_000L) {
            while (repo.syncProgress.value.cooldownSeconds != 30) delay(10L)
        }
        withTimeout(10_000L) { job.cancelAndJoin() }

        assertTrue("The cancelled sync must be a cancelled Job", job.isCancelled)
        assertTrue("Cancellation must propagate through the repository, got: $thrown", thrown is CancellationException)
        assertFalse("A cancelled run must never hand back a sync Result", syncReturnedNormally)
        assertEquals("the prefetch was cancelled before requesting the second page", listOf("0"), topStarts)
        assertEquals(4, server.requestCount)
        assertEquals(100, dao.items.size)
        assertEquals(
            "the cancel cleanup must leave the top page persisted before cancellation searchable",
            keys.take(100).toSet(),
            dao.ftsEntries.map { it.itemKey }.toSet()
        )
        assertFalse("the cleanup rebuild clears the pending marker", dao.ftsRebuildPending)
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals("the prefetch persisted without scanning FTS per page", 0, dao.ftsDeleteScanCalls)
        assertEquals("cancellation must not advance the library watermark", 0L, dao.getSyncState()?.libraryVersion ?: 0L)
    }

    @Test
    fun syncLibrary_firstSyncDefersBatchFtsMaintenanceToASingleRebuild() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FIRST_FTS_DEFERRED"
        prefs.zoteroUserId = "123456"
        val keys = (1..120).map { "FTS%04d".format(it) }
        val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        server.enqueue(jsonResponse(120, "[]"))
        server.enqueue(emptyDeletedResponse(120))
        server.enqueue(jsonResponse(120, versionsJson))
        keys.chunked(ZoteroApiConstants.ITEM_KEY_BATCH_SIZE).forEach { chunk ->
            server.enqueue(
                jsonResponse(
                    120,
                    chunk.joinToString(prefix = "[", postfix = "]") { minimalItemJson(it, versionOf.getValue(it)) }
                )
            )
        }
        val repo = failFastRepository()

        val outcome = repo.syncLibraryWithResult(forceFullSync = false).getOrThrow()

        assertEquals(120, outcome.papersChanged)
        assertEquals(120L, outcome.toVersion)
        assertEquals("batches must not delete/rebuild FTS rows one by one", 0, dao.ftsDeleteScanCalls)
        assertEquals(3, dao.callLog.count { it == "markFtsRebuildPending" })
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals("the deferred index is rebuilt after the last batch", "rebuildFts", dao.callLog.last())
        assertEquals(keys.toSet(), dao.ftsEntries.map { it.itemKey }.toSet())
        assertFalse(dao.ftsRebuildPending)
        assertEquals("a first sync still does not refresh every attachment flag", 0, dao.refreshAllCalls)
    }

    @Test
    fun syncLibrary_forceFullSyncDefersBatchFtsMaintenanceToASingleRebuild() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FULL_FTS_DEFERRED"
        prefs.zoteroUserId = "123456"
        val keys = (1..120).map { "FTS%04d".format(it) }
        val versionOf = keys.mapIndexed { index, key -> key to index + 101 }.toMap()
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 1
            )
        )
        dao.upsertItems(
            listOf(ItemEntity(key = keys.first(), itemType = "journalArticle", title = "Paper FTS0001", version = 50L))
        )
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        server.enqueue(jsonResponse(220, "[]"))
        server.enqueue(emptyDeletedResponse(220))
        server.enqueue(jsonResponse(220, versionsJson))
        keys.chunked(ZoteroApiConstants.ITEM_KEY_BATCH_SIZE).forEach { chunk ->
            server.enqueue(
                jsonResponse(
                    220,
                    chunk.joinToString(prefix = "[", postfix = "]") { minimalItemJson(it, versionOf.getValue(it)) }
                )
            )
        }
        val repo = failFastRepository()

        val outcome = repo.syncLibraryWithResult(forceFullSync = true).getOrThrow()

        assertTrue(outcome.isFullSync)
        assertEquals(100L, outcome.fromVersion)
        assertEquals(220L, outcome.toVersion)
        assertEquals("batches must not delete/rebuild FTS rows one by one", 0, dao.ftsDeleteScanCalls)
        assertEquals(3, dao.callLog.count { it == "markFtsRebuildPending" })
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals(1, dao.refreshAllCalls)
        assertEquals("rebuildFts", dao.callLog.last())
        assertEquals(keys.toSet(), dao.ftsEntries.map { it.itemKey }.toSet())
        assertFalse(dao.ftsRebuildPending)
    }

    @Test
    fun syncLibrary_forceFullSyncDefersFtsMaintenanceInDeletedTransactionToo() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FULL_DELETE_FTS_DEFERRED"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 100L,
                lastCollectionVersion = 100L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 1
            )
        )
        dao.upsertItems(
            listOf(
                ItemEntity(
                    key = "DEL00001",
                    itemType = "journalArticle",
                    title = "Paper to delete",
                    version = 50L
                )
            )
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(120, "[]")
                    path.endsWith("/deleted") -> jsonResponse(
                        120,
                        """{"collections":[],"items":["DEL00001"],"searches":[],"tags":[]}"""
                    )
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(120, "{}")
                        } else {
                            MockResponse().setResponseCode(400).setBody("deletion-only run must not fetch batches")
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val repo = failFastRepository()

        val outcome = repo.syncLibraryWithResult(forceFullSync = true).getOrThrow()

        assertTrue(outcome.isFullSync)
        assertEquals(1, outcome.deletedCount)
        assertEquals(120L, outcome.toVersion)
        assertTrue(dao.items.getValue("DEL00001").deleted)
        assertEquals("the deletion transaction must not scan FTS rows during a full sync", 0, dao.ftsDeleteScanCalls)
        assertEquals(1, dao.callLog.count { it == "markFtsRebuildPending" })
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals(1, dao.refreshAllCalls)
        assertTrue(dao.ftsEntries.none { it.itemKey == "DEL00001" })
        assertFalse(dao.ftsRebuildPending)
        assertEquals(120L, dao.getSyncState()!!.libraryVersion)
    }

    @Test
    fun syncLibrary_cancelledFullSyncRebuildsFtsForPersistedBatches() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CANCEL_FTS"
        prefs.zoteroUserId = "123456"
        val keys = (1..60).map { "CAN%04d".format(it) }
        val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        val firstBatchBody = keys.take(50).joinToString(prefix = "[", postfix = "]") {
            minimalItemJson(it, versionOf.getValue(it))
        }
        server.enqueue(jsonResponse(60, "[]"))
        server.enqueue(emptyDeletedResponse(60))
        server.enqueue(jsonResponse(60, versionsJson))
        // The successful first batch asks for a 30 s cooldown, so the second batch parks in a
        // cancellable delay; cancelling there leaves exactly one persisted batch behind.
        server.enqueue(jsonResponse(60, firstBatchBody).addHeader("Backoff", "30"))
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

        var syncReturnedNormally = false
        var thrown: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try {
                repo.syncLibraryWithResult(forceFullSync = false)
                syncReturnedNormally = true
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        withTimeout(10_000L) { while (repo.syncProgress.value.currentCount < 50) delay(10L) }
        withTimeout(10_000L) { job.cancelAndJoin() }

        assertTrue("The cancelled sync must be a cancelled Job", job.isCancelled)
        assertTrue("Cancellation must propagate through the repository, got: $thrown", thrown is CancellationException)
        assertFalse("A cancelled run must never hand back a sync Result", syncReturnedNormally)
        assertEquals(4, server.requestCount)
        assertEquals(50, dao.items.size)
        assertEquals(50L, dao.getSyncState()!!.libraryVersion)
        assertEquals(
            "the cancel cleanup must leave every persisted item searchable",
            keys.take(50).toSet(),
            dao.ftsEntries.map { it.itemKey }.toSet()
        )
        assertFalse("the cleanup rebuild clears the pending marker", dao.ftsRebuildPending)
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals(0, dao.ftsDeleteScanCalls)
    }

    @Test
    fun syncLibrary_cancelledRightAfterDeferredBatchCommitRepairsFtsFromMarker() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_CANCEL_AFTER_COMMIT"
        prefs.zoteroUserId = "123456"
        val keys = (1..60).map { "CMC%04d".format(it) }
        val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        val firstBatchBody = keys.take(50).joinToString(prefix = "[", postfix = "]") {
            minimalItemJson(it, versionOf.getValue(it))
        }
        server.enqueue(jsonResponse(60, "[]"))
        server.enqueue(emptyDeletedResponse(60))
        server.enqueue(jsonResponse(60, versionsJson))
        server.enqueue(jsonResponse(60, firstBatchBody))
        dao.cancelAfterPersistCommit = true
        val repo = failFastRepository()

        val thrown = runCatching { repo.syncLibraryWithResult(forceFullSync = false) }.exceptionOrNull()

        assertTrue("The simulated post-commit cancellation must propagate, got: $thrown", thrown is CancellationException)
        assertEquals(4, server.requestCount)
        assertEquals(50, dao.items.size)
        assertEquals(
            "cancellation before the checkpoint write leaves the watermark at its previous value",
            0L,
            dao.getSyncState()?.libraryVersion ?: 0L
        )
        assertEquals(
            "the marker left by the committed batch must drive the cleanup rebuild",
            keys.take(50).toSet(),
            dao.ftsEntries.map { it.itemKey }.toSet()
        )
        assertFalse("the cleanup rebuild clears the pending marker", dao.ftsRebuildPending)
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals(0, dao.ftsDeleteScanCalls)
    }

    @Test
    fun syncLibrary_failedFullSyncRebuildsFtsForPersistedBatches() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FAILED_FTS"
        prefs.zoteroUserId = "123456"
        val keys = (1..60).map { "FLR%04d".format(it) }
        val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
        val versionsJson = versionOf.entries.joinToString(prefix = "{", postfix = "}") { (key, version) ->
            "\"$key\": $version"
        }
        val firstBatchBody = keys.take(50).joinToString(prefix = "[", postfix = "]") {
            minimalItemJson(it, versionOf.getValue(it))
        }
        server.enqueue(jsonResponse(60, "[]"))
        server.enqueue(emptyDeletedResponse(60))
        server.enqueue(jsonResponse(60, versionsJson))
        server.enqueue(jsonResponse(60, firstBatchBody))
        server.enqueue(MockResponse().setResponseCode(500).setBody("network down"))
        val repo = failFastRepository()

        val result = repo.syncLibraryWithResult(forceFullSync = false)

        assertTrue("The second batch must fail: $result", result.isFailure)
        assertEquals(50, dao.items.size)
        assertEquals(50L, dao.getSyncState()!!.libraryVersion)
        assertNotNull(dao.getSyncState()!!.lastError)
        assertEquals(
            "a failed full sync must leave every persisted item searchable",
            keys.take(50).toSet(),
            dao.ftsEntries.map { it.itemKey }.toSet()
        )
        assertFalse("the cleanup rebuild clears the pending marker", dao.ftsRebuildPending)
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals(0, dao.ftsDeleteScanCalls)
    }

    @Test
    fun syncLibrary_repairsAPendingFtsRebuildBeforeDoingNetworkWork() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_FTS_REPAIR"
        prefs.zoteroUserId = "123456"
        dao.upsertSyncState(
            SyncStateEntity(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = 500L,
                lastCollectionVersion = 500L,
                lastSyncTimestamp = 5_000L,
                totalItemsSynced = 1
            )
        )
        dao.upsertItems(
            listOf(
                ItemEntity(
                    key = "CRASH1",
                    itemType = "journalArticle",
                    title = "Paper CRASH1",
                    version = 50L
                )
            )
        )
        // What a process killed in the middle of a full sync leaves behind: rows but no FTS rows.
        dao.ftsEntries.clear()
        dao.ftsRebuildPending = true

        val firstRequestState = CopyOnWriteArrayList<Triple<Int, Boolean, Set<String>>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (firstRequestState.isEmpty()) {
                    firstRequestState.add(
                        Triple(
                            dao.rebuildFtsCalls,
                            dao.ftsRebuildPending,
                            dao.ftsEntries.map { it.itemKey }.toSet()
                        )
                    )
                }
                return MockResponse().setResponseCode(500).setBody("offline")
            }
        }
        val repo = failFastRepository()

        val offlineAttempt = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(offlineAttempt.isFailure)
        assertEquals(
            "the pending index is repaired before the first request, even when that request fails",
            Triple(1, false, setOf("CRASH1")),
            firstRequestState.single()
        )
        assertEquals(
            "the pending index is repaired before the first request, even when that request fails",
            1,
            dao.rebuildFtsCalls
        )
        assertEquals(setOf("CRASH1"), dao.ftsEntries.map { it.itemKey }.toSet())
        assertFalse(dao.ftsRebuildPending)

        // A later incremental sync that finds no changes must not rebuild the index again.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(501, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(501)
                    path.endsWith("/items") -> jsonResponse(501, "{}")
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
        val recovered = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("incremental sync after the repair must succeed: ${recovered.exceptionOrNull()}", recovered.isSuccess)
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals(setOf("CRASH1"), dao.ftsEntries.map { it.itemKey }.toSet())
    }

    @Test
    fun syncLibrary_repairsPendingFtsEvenWhenApiKeyIsMissing() = runBlocking {
        prefs.zoteroApiKey = ""
        prefs.zoteroUserId = "123456"
        dao.upsertItems(
            listOf(
                ItemEntity(
                    key = "CRASH1",
                    itemType = "journalArticle",
                    title = "Paper CRASH1",
                    version = 50L
                )
            )
        )
        dao.ftsEntries.clear()
        dao.ftsRebuildPending = true
        val repo = failFastRepository()

        val result = repo.syncLibraryWithResult(forceFullSync = false)

        assertTrue("a missing API key still fails the sync: $result", result.isFailure)
        assertEquals("no network request may be attempted without an API key", 0, server.requestCount)
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals(setOf("CRASH1"), dao.ftsEntries.map { it.itemKey }.toSet())
        assertFalse(dao.ftsRebuildPending)
    }

    @Test
    fun syncLibrary_repairsPendingFtsEvenDuringLongServerCooldown() = runBlocking {
        prefs.zoteroApiKey = "RO_KEY_COOLDOWN_REPAIR"
        prefs.zoteroUserId = "123456"
        val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.retryPolicy = SyncRetryPolicy(
            minDelayMs = 10L,
            baseDelayMs = 10L,
            maxDelayMs = 100L,
            maxServerHintSeconds = 5L,
            minRequestIntervalMs = 0L
        )
        var fakeNanos = 0L
        repo.nanoTime = { fakeNanos }

        server.enqueue(jsonResponse(200, "[]").addHeader("Backoff", "120"))
        val first = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue(first.isFailure)
        assertEquals(1, server.requestCount)

        // Simulate a process killed mid-full-sync after the long hint was remembered.
        dao.upsertItems(
            listOf(
                ItemEntity(
                    key = "CRASH1",
                    itemType = "journalArticle",
                    title = "Paper CRASH1",
                    version = 50L
                )
            )
        )
        dao.ftsEntries.clear()
        dao.ftsRebuildPending = true
        fakeNanos += 30_000L * 1_000_000L
        fakeNow += 30_000L

        val second = repo.syncLibraryWithResult(forceFullSync = false)

        assertTrue("the cooldown early exit still fails the sync: $second", second.isFailure)
        assertEquals("Cooldown must not issue any request", 1, server.requestCount)
        assertTrue("Expected remaining cooldown in message, got: ${second.exceptionOrNull()?.message}", second.exceptionOrNull()?.message.orEmpty().contains("90"))
        assertEquals(1, dao.rebuildFtsCalls)
        assertEquals(setOf("CRASH1"), dao.ftsEntries.map { it.itemKey }.toSet())
        assertFalse(dao.ftsRebuildPending)
    }

    // -------------------------------------------------------------------------
    // Shared Test Fixtures
    // -------------------------------------------------------------------------

    /**
     * A repository whose requests are not retried, so an HTTP 5xx fails the run at once. A new
     * instance also stands for a new process: it starts with the default progress while the fake
     * DAO and the preferences (what is persisted) are shared with the previous one.
     */
    private fun failFastRepository(): ZoteroSyncRepository =
        createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build()).also { repo ->
            repo.retryPolicy = SyncRetryPolicy(
                maxRetries = 0,
                minDelayMs = 1L,
                baseDelayMs = 1L,
                maxDelayMs = 5L,
                minRequestIntervalMs = 0L
            )
        }

    private fun jsonResponse(version: Int, body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .addHeader("Last-Modified-Version", version.toString())
            .setBody(body)

    private fun emptyDeletedResponse(version: Int): MockResponse =
        jsonResponse(version, """{"collections":[],"items":[]}""")

    private fun minimalItemJson(key: String, version: Int): String =
        """{"key":"$key","version":$version,"data":{"key":"$key","version":$version,"itemType":"journalArticle","title":"Paper $key"}}"""

    private fun batchBody(entries: List<Pair<String, Int>>): String =
        entries.joinToString(prefix = "[", postfix = "]") { (key, version) ->
            minimalItemJson(key, version)
        }

    /**
     * Performs one incremental sync (collections -> /deleted -> versions -> one batch) and
     * asserts the run did NOT fall back to the full derived-data rebuild.
     */
    private suspend fun runIncrementalSync(
        repo: ZoteroSyncRepository,
        version: Int,
        versionsBody: String,
        batchJson: String
    ) {
        val rebuildCallsBefore = dao.rebuildFtsCalls
        val refreshAllCallsBefore = dao.refreshAllCalls
        server.enqueue(jsonResponse(version, "[]"))
        server.enqueue(emptyDeletedResponse(version))
        server.enqueue(jsonResponse(version, versionsBody))
        server.enqueue(jsonResponse(version, batchJson))

        val result = repo.syncLibraryWithResult(forceFullSync = false)
        assertTrue("Incremental sync failed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(
            "Incremental sync must not run the full FTS rebuild",
            rebuildCallsBefore,
            dao.rebuildFtsCalls
        )
        assertEquals(
            "Incremental sync must not refresh every attachment flag",
            refreshAllCallsBefore,
            dao.refreshAllCalls
        )
    }

    /** Snapshots incremental FTS rows, rebuilds from scratch, and requires byte equality. */
    private suspend fun assertIncrementalFtsMatchesFullRebuild() {
        val incremental = dao.ftsEntries.sortedBy { it.itemKey }
        dao.rebuildFtsIndex()
        val full = dao.ftsEntries.sortedBy { it.itemKey }
        assertEquals(
            "Incremental FTS rows must equal a full rebuild",
            full,
            incremental
        )
    }

    private fun enqueueFullSyncResponses() {
        // Collections page 1 (Total-Results: 2 triggers automatic pagination to page 2)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "100")
                .addHeader("Total-Results", "2")
                .setBody(
                    """
                    [
                      {
                        "key": "COLROOT1",
                        "version": 100,
                        "data": {
                          "key": "COLROOT1",
                          "version": 100,
                          "name": "LLM Inference",
                          "parentCollection": false
                        }
                      }
                    ]
                    """.trimIndent()
                )
        )
        // Collections page 2
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "100")
                .addHeader("Total-Results", "2")
                .setBody(
                    """
                    [
                      {
                        "key": "COLSUB01",
                        "version": 100,
                        "data": {
                          "key": "COLSUB01",
                          "version": 100,
                          "name": "Speculative Decoding",
                          "parentCollection": "COLROOT1"
                        }
                      }
                    ]
                    """.trimIndent()
                )
        )
        // Remote deletions. `/deleted` is unconditional and runs BEFORE any item batch because
        // its Last-Modified-Version is the upper bound for every later checkpoint.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "100")
                .setBody("""{"collections":[],"items":[]}""")
        )
        // Item versions
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "100")
                .setBody(
                    """
                    {
                      "ITEM0001": 100,
                      "ATTORIG1": 100,
                      "ATTDUAL1": 100,
                      "NOTE0001": 100,
                      "ANN00001": 100
                    }
                    """.trimIndent()
                )
        )
        // Item batch payload
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Last-Modified-Version", "100")
                .setBody(
                    """
                    [
                      {
                        "key": "ITEM0001",
                        "version": 100,
                        "data": {
                          "key": "ITEM0001",
                          "version": 100,
                          "itemType": "preprint",
                          "title": "Adaptive Speculative Decoding",
                          "creators": [
                            {"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"},
                            {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"},
                            {"creatorType": "author", "firstName": "Jaehoon", "lastName": "Lee"}
                          ],
                          "repository": "arXiv",
                          "date": "2025-02-18",
                          "DOI": "10.48550/arXiv.2502.12345",
                          "extra": "Citation Key: shin2025adaptive",
                          "collections": ["COLSUB01"],
                          "tags": [
                            {"tag": "Speculative Decoding"},
                            {"tag": "cs.CL", "type": 1}
                          ]
                        }
                      },
                      {
                        "key": "ATTORIG1",
                        "version": 100,
                        "data": {
                          "key": "ATTORIG1",
                          "version": 100,
                          "itemType": "attachment",
                          "parentItem": "ITEM0001",
                          "linkMode": "imported_url",
                          "title": "Full Text PDF",
                          "filename": "Shin_2025.pdf",
                          "contentType": "application/pdf",
                          "tags": []
                        }
                      },
                      {
                        "key": "ATTDUAL1",
                        "version": 100,
                        "data": {
                          "key": "ATTDUAL1",
                          "version": 100,
                          "itemType": "attachment",
                          "parentItem": "ITEM0001",
                          "linkMode": "imported_file",
                          "title": "双语对照 PDF",
                          "filename": "Shin_2025_zh-CN_dual.pdf",
                          "contentType": "application/pdf",
                          "md5": "initial_md5_v100",
                          "mtime": 1740000000000,
                          "tags": [{"tag": "BabelDOC_translated"}]
                        }
                      },
                      {
                        "key": "NOTE0001",
                        "version": 100,
                        "data": {
                          "key": "NOTE0001",
                          "version": 100,
                          "itemType": "note",
                          "parentItem": "ITEM0001",
                          "note": "<h2>Claude 精读笔记</h2><p>核心思想：动态草稿调度。</p>",
                          "dateAdded": "2025-02-20T00:00:00Z",
                          "dateModified": "2025-02-20T01:00:00Z"
                        }
                      },
                      {
                        "key": "ANN00001",
                        "version": 100,
                        "data": {
                          "key": "ANN00001",
                          "version": 100,
                          "itemType": "annotation",
                          "parentItem": "ATTORIG1",
                          "annotationType": "highlight",
                          "annotationText": "2.4x speedup on long context",
                          "annotationComment": "核心实验结果",
                          "annotationColor": "#ffd400",
                          "annotationPageLabel": "4",
                          "annotationSortIndex": "00003|000100|00010"
                        }
                      }
                    ]
                    """.trimIndent()
                )
        )
    }

    /**
     * Pure-JVM in-memory [LibraryDao] subclass that inherits all real transactional
     * merge methods (`upsertItemsPreservingLocalState`, `upsertAttachmentsPreservingCache`,
     * `replaceItemRelations`, `markKeysDeleted`, `rebuildFtsIndex`, `clearAllLibraryData`)
     * directly from [LibraryDao].
     */
    internal class FakeLibraryDao : LibraryDao() {
        val collections = LinkedHashMap<String, CollectionEntity>()
        val items = LinkedHashMap<String, ItemEntity>()
        val itemCollections = LinkedHashSet<ItemCollectionCrossRef>()
        val itemTags = LinkedHashMap<Pair<String, String>, ItemTagEntity>()
        val notes = LinkedHashMap<String, NoteEntity>()
        val attachments = LinkedHashMap<String, AttachmentEntity>()
        val bilingualPairs = LinkedHashMap<String, BilingualPairEntity>()
        val annotations = LinkedHashMap<String, AnnotationEntity>()
        val ftsEntries = mutableListOf<ItemFtsEntity>()
        val persistedItemKeyBatches = CopyOnWriteArrayList<List<String>>()
        var syncState: SyncStateEntity? = null
        var getAllActiveItemsCalls: Int = 0
        var getAllActiveNotesCalls: Int = 0
        var refreshAllCalls: Int = 0
        var rebuildFtsCalls: Int = 0

        /** One-shot failures thrown at the start of rebuildFtsIndex(), before calling super. */
        val rebuildFailures = ArrayDeque<Throwable>()

        /** 1-based isFtsRebuildPending() call count and a one-shot failure at that call index. */
        var pendingMarkerCheckCalls: Int = 0
        var failPendingMarkerCheckOnCall: Int? = null
        var failNextPendingMarkerCheckWith: Throwable? = null

        /** Times `DELETE FROM item_fts WHERE itemKey IN (...)` ran, and the keys it scanned. */
        var ftsDeleteScanCalls: Int = 0
        var ftsDeleteScanKeyCount: Int = 0

        /** The marker row [LibraryDao.markFtsRebuildPending] writes; `DELETE FROM item_fts` removes it. */
        var ftsRebuildPending: Boolean = false

        /** Green-phase FTS paging counters; legacy queries stay counted for the red guards. */
        var getAllActiveItemsForFtsCalls: Int = 0
        var getAllItemTagsCalls: Int = 0
        var getAllActiveNotesForFtsCalls: Int = 0
        var getActiveNotesForFtsByParentsChunkCalls: Int = 0
        var getActiveItemsForFtsByKeysChunkCalls: Int = 0
        var itemsPageCalls: Int = 0
        var notesPageCalls: Int = 0
        var ftsInsertCalls: Int = 0
        var maxFtsItemTagsKeysPerQuery: Int = 0
        var maxFtsActiveItemsKeysPerQuery: Int = 0
        var maxFtsNotesParentsPerQuery: Int = 0
        var maxFtsNotesPageRows: Int = 0
        var maxFtsInsertBatchEntries: Int = 0
        var maxFtsItemsPageRows: Int = 0
        var ftsInsertObservedEntriesTotal: Int = 0
        val deleteChunkSizes = mutableListOf<Int>()
        val deleteChunkKeys = mutableListOf<List<String>>()

        /** Rebuild rollback hook: an insert writes first, then throws while a rebuild is running. */
        var ftsRebuildInProgress: Boolean = false
        var failNextRebuildInsertWith: Throwable? = null

        /**
         * Stable insertion-order note row ids (1..n) assigned once per note key, and the paging
         * mode used by [fetchActiveNotesForFtsPage] (primary OFFSET or keyset cursor).
         */
        val noteRowIds = HashMap<String, Long>()
        private var nextNoteRowId = 0L
        var notesPagingMode: NotesPagingMode = NotesPagingMode.PRIMARY_OFFSET

        /** Order of the derived-data and write calls the tests reason about. */
        val callLog = CopyOnWriteArrayList<String>()

        /** Times each item row was written, to show nothing is written twice. */
        val itemWriteCounts = LinkedHashMap<String, Int>()

        /** When set, the next library clear fails at its first statement, like a full disk. */
        var failNextClearWith: Throwable? = null

        /**
         * One-shot failure thrown at the start of [persistSyncBatchAndMaintainDerivedState],
         * before the batch is recorded or written; consumed on first use. Default null keeps
         * every existing test's behavior unchanged.
         */
        var failNextPersistWith: Throwable? = null

        /**
         * One-shot failure thrown when [upsertSyncState] receives a state matching
         * [failUpsertSyncStateWhen] (or always when that predicate is null), before the state is
         * written; used to fail or cancel a run inside the final commit window after the
         * end-of-full-sync FTS rebuild has already succeeded. Default null keeps existing tests
         * unchanged.
         */
        var failNextUpsertSyncStateWith: Throwable? = null
        var failUpsertSyncStateWhen: ((SyncStateEntity) -> Boolean)? = null

        /** One-shot failure thrown at the start of getSyncState(); consumed on first use. */
        var failNextGetSyncStateWith: Throwable? = null

        /** Simulates cancellation right after a batch transaction commits, before callers resume. */
        var cancelAfterPersistCommit: Boolean = false

        private fun ItemEntity.toListRow(): ItemListRow = ItemListRow(
            key = key,
            itemType = itemType,
            title = title,
            creatorsSummary = creatorsSummary,
            date = date,
            year = year,
            publicationTitle = publicationTitle,
            dateAdded = dateAdded,
            dateModified = dateModified,
            isRead = isRead,
            lastReadAt = lastReadAt,
            hasPdfAttachment = hasPdfAttachment,
            hasBilingualDualPdf = hasBilingualDualPdf,
            hasCachedPdf = hasCachedPdf
        )

        private fun NoteEntity.toSummaryRow(): NoteSummaryRow = NoteSummaryRow(
            key = key,
            parentItemKey = parentItemKey,
            title = title,
            previewText = plainText.take(500),
            dateAdded = dateAdded,
            dateModified = dateModified,
            parentItemTitle = parentItemKey
                ?.let { items[it] }
                ?.takeIf { !it.deleted && !it.isTrashed }
                ?.title
        )

        override fun observeAllItems(): Flow<List<ItemEntity>> =
            flowOf(items.values.filter { !it.deleted && !it.isTrashed })

        override fun observeItemsByCollection(collectionKey: String): Flow<List<ItemEntity>> {
            val keys = itemCollections.filter { it.collectionKey == collectionKey }.map { it.itemKey }.toSet()
            return flowOf(items.values.filter { it.key in keys && !it.deleted && !it.isTrashed })
        }

        override fun observeItemsByCollectionsChunk(collectionKeys: List<String>): Flow<List<ItemEntity>> {
            require(collectionKeys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${collectionKeys.size}" }
            val colSet = collectionKeys.toSet()
            val keys = itemCollections.filter { it.collectionKey in colSet }.map { it.itemKey }.toSet()
            return flowOf(items.values.filter { it.key in keys && !it.deleted && !it.isTrashed })
        }

        override fun observeItemsByCollectionRecursive(rootCollectionKey: String): Flow<List<ItemEntity>> {
            val treeKeys = LibraryQueryHelpers.collectSubcollectionKeys(
                rootCollectionKey,
                collections.values.toList()
            )
            return observeItemsByCollections(treeKeys)
        }

        override fun observeItemsByTag(tag: String): Flow<List<ItemEntity>> {
            val keys = itemTags.values.filter { it.tag == tag }.map { it.itemKey }.toSet()
            return flowOf(items.values.filter { it.key in keys && !it.deleted && !it.isTrashed })
        }

        override fun observeUnreadItems(): Flow<List<ItemEntity>> =
            flowOf(items.values.filter { !it.isRead && !it.deleted && !it.isTrashed })

        override fun observeRecentlyReadItems(limit: Int): Flow<List<ItemEntity>> =
            flowOf(
                items.values
                    .filter { it.lastReadAt > 0 && !it.deleted && !it.isTrashed }
                    .sortedByDescending { it.lastReadAt }
                    .take(limit)
            )

        override fun observeCachedItems(): Flow<List<ItemEntity>> {
            val itemKeys = attachments.values
                .filter { it.isCachedLocally() && !it.isDeleted }
                .mapNotNull { it.parentItemKey }
                .toSet()
            return flowOf(items.values.filter { it.key in itemKeys && !it.deleted && !it.isTrashed })
        }

        override fun observeAllNotes(): Flow<List<NoteEntity>> =
            flowOf(notes.values.filter { !it.isDeleted })

        override fun observeAllNotesWithItemInfo(): Flow<List<NoteWithItemInfo>> =
            flowOf(
                notes.values.filter { !it.isDeleted }.map { note ->
                    val parentTitle = note.parentItemKey
                        ?.let { items[it] }
                        ?.takeIf { !it.deleted && !it.isTrashed }
                        ?.title
                    NoteWithItemInfo(note, parentTitle)
                }
            )

        override fun observeStandaloneNotes(): Flow<List<NoteEntity>> =
            flowOf(notes.values.filter { it.parentItemKey == null && !it.isDeleted })

        override fun observeNotesForItem(itemKey: String): Flow<List<NoteEntity>> =
            flowOf(notes.values.filter { it.parentItemKey == itemKey && !it.isDeleted })

        override fun searchItemsFts(ftsQuery: String): Flow<List<ItemEntity>> = flowOf(emptyList())

        override fun searchItemsLike(pattern: String): Flow<List<ItemEntity>> = flowOf(emptyList())

        override fun observeItemWithDetails(itemKey: String): Flow<ItemWithDetails?> =
            flowOf(buildItemWithDetails(itemKey))

        override suspend fun getItemWithDetails(itemKey: String): ItemWithDetails? =
            buildItemWithDetails(itemKey)

        override fun observeAllItemsCount(): Flow<Int> =
            flowOf(items.values.count { !it.deleted && !it.isTrashed })

        override fun observeUnreadItemsCount(): Flow<Int> =
            flowOf(items.values.count { !it.isRead && !it.deleted && !it.isTrashed })

        override fun observeRecentlyReadItemsCount(limit: Int): Flow<Int> =
            flowOf(minOf(limit, items.values.count { it.lastReadAt > 0 && !it.deleted && !it.isTrashed }))

        override fun observeCachedItemsCount(): Flow<Int> {
            val itemKeys = attachments.values
                .filter { it.isCachedLocally() && !it.isDeleted }
                .mapNotNull { it.parentItemKey }
                .toSet()
            return flowOf(items.values.count { it.key in itemKeys && !it.deleted && !it.isTrashed })
        }

        override fun observeAllNotesCount(): Flow<Int> =
            flowOf(notes.values.count { !it.isDeleted })

        override suspend fun countActiveItems(): Int =
            items.values.count { !it.deleted && !it.isTrashed }

        override fun observeNoteCountsByItem(): Flow<List<ItemNoteCountRow>> =
            flowOf(
                notes.values
                    .filter { !it.isDeleted && !it.parentItemKey.isNullOrBlank() }
                    .groupingBy { it.parentItemKey!! }
                    .eachCount()
                    .map { (itemKey, count) -> ItemNoteCountRow(itemKey, count) }
            )

        override fun observeManualItemTags(): Flow<List<ItemManualTagRow>> =
            flowOf(
                itemTags.values
                    .filter { !it.isAutomatic && items[it.itemKey]?.let { i -> !i.deleted && !i.isTrashed } == true }
                    .map { ItemManualTagRow(it.itemKey, it.tag) }
            )

        override fun observeAllItemListRows(): Flow<List<ItemListRow>> =
            flowOf(items.values.filter { !it.deleted && !it.isTrashed }.map { it.toListRow() })

        override fun observeUnreadItemListRows(): Flow<List<ItemListRow>> =
            flowOf(items.values.filter { !it.isRead && !it.deleted && !it.isTrashed }.map { it.toListRow() })

        override fun observeRecentlyReadItemListRows(limit: Int): Flow<List<ItemListRow>> =
            flowOf(
                items.values
                    .filter { it.lastReadAt > 0 && !it.deleted && !it.isTrashed }
                    .sortedByDescending { it.lastReadAt }
                    .take(limit)
                    .map { it.toListRow() }
            )

        override fun observeCachedItemListRows(): Flow<List<ItemListRow>> {
            val itemKeys = attachments.values
                .filter { it.isCachedLocally() && !it.isDeleted }
                .mapNotNull { it.parentItemKey }
                .toSet()
            return flowOf(
                items.values
                    .filter { it.key in itemKeys && !it.deleted && !it.isTrashed }
                    .map { it.toListRow() }
            )
        }

        override fun observeItemListRowsByCollectionRecursive(rootCollectionKey: String): Flow<List<ItemListRow>> {
            val treeKeys = LibraryQueryHelpers.collectSubcollectionKeys(
                rootCollectionKey,
                collections.values.toList()
            ).toSet()
            val itemKeys = itemCollections.filter { it.collectionKey in treeKeys }.map { it.itemKey }.toSet()
            return flowOf(
                items.values
                    .filter { it.key in itemKeys && !it.deleted && !it.isTrashed }
                    .map { it.toListRow() }
            )
        }

        override fun observeItemListRowsByTag(tag: String, includeAutomatic: Boolean): Flow<List<ItemListRow>> {
            val keys = itemTags.values
                .filter { it.tag == tag && (includeAutomatic || !it.isAutomatic) }
                .map { it.itemKey }
                .toSet()
            return flowOf(
                items.values
                    .filter { it.key in keys && !it.deleted && !it.isTrashed }
                    .map { it.toListRow() }
            )
        }

        override fun searchItemListRowsFts(ftsQuery: String): Flow<List<ItemSearchListRow>> = flowOf(emptyList())

        override fun searchItemListRowsLike(pattern: String): Flow<List<ItemSearchListRow>> = flowOf(emptyList())

        override fun searchItemListRowsLikeTerms(query: SupportSQLiteQuery): Flow<List<ItemSearchListRow>> = flowOf(emptyList())

        override fun searchNoteSummariesByTerms(query: SupportSQLiteQuery): Flow<List<NoteSummaryRow>> = flowOf(emptyList())

        override fun observeAllNoteSummaries(): Flow<List<NoteSummaryRow>> =
            flowOf(notes.values.filter { !it.isDeleted }.map { it.toSummaryRow() })

        override fun searchNoteSummaries(pattern: String): Flow<List<NoteSummaryRow>> {
            val needle = pattern.removePrefix("%").removeSuffix("%")
            return flowOf(
                notes.values.filter { !it.isDeleted }.filter { n ->
                    n.plainText.contains(needle, ignoreCase = true) ||
                        n.title.contains(needle, ignoreCase = true) ||
                        n.parentItemKey?.let { items[it]?.takeIf { i -> !i.deleted && !i.isTrashed }?.title }
                            ?.contains(needle, ignoreCase = true) == true
                }.map { it.toSummaryRow() }
            )
        }

        override fun observeNoteSummariesForItem(itemKey: String): Flow<List<NoteSummaryRow>> =
            flowOf(notes.values.filter { it.parentItemKey == itemKey && !it.isDeleted }.map { it.toSummaryRow() })

        override fun observeItemCoreDetails(itemKey: String): Flow<ItemCoreDetails?> =
            flowOf(buildItemCoreDetails(itemKey))

        override suspend fun getItemCoreDetails(itemKey: String): ItemCoreDetails? =
            buildItemCoreDetails(itemKey)

        override fun observeContinueReadingTargetLive(
            itemKey: String,
            attachmentKey: String
        ): Flow<Boolean> {
            val item = items[itemKey]
            val attachment = attachments[attachmentKey]
            return flowOf(
                item != null && !item.deleted && !item.isTrashed &&
                    attachment != null &&
                    attachment.parentItemKey == itemKey &&
                    !attachment.isDeleted &&
                    attachment.isPdf()
            )
        }

        override suspend fun getNoteMetaWithLengths(noteKey: String): NoteMetaWithLengths? {
            val note = notes[noteKey] ?: return null
            return NoteMetaWithLengths(
                key = note.key,
                parentItemKey = note.parentItemKey,
                title = note.title,
                dateAdded = note.dateAdded,
                dateModified = note.dateModified,
                version = note.version,
                isDeleted = note.isDeleted,
                htmlLength = note.htmlContent.length,
                plainTextLength = note.plainText.length
            )
        }

        override suspend fun getNoteByKeyDirect(noteKey: String): NoteEntity? = notes[noteKey]

        override suspend fun getNoteVersionsByKeys(keys: List<String>): List<SyncedRecordKeyVersion> {
            require(keys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${keys.size}" }
            return keys.mapNotNull { key ->
                notes[key]?.let { SyncedRecordKeyVersion(it.key, it.version) }
            }
        }

        override suspend fun getNoteHtmlChunk(noteKey: String, offset: Int, length: Int): String? {
            val html = notes[noteKey]?.htmlContent ?: return null
            val start = (offset - 1).coerceAtLeast(0)
            if (start >= html.length) return ""
            val end = minOf(html.length, start + length)
            return html.substring(start, end)
        }

        override suspend fun getNotePlainTextChunk(noteKey: String, offset: Int, length: Int): String? {
            val plain = notes[noteKey]?.plainText ?: return null
            val start = (offset - 1).coerceAtLeast(0)
            if (start >= plain.length) return ""
            val end = minOf(plain.length, start + length)
            return plain.substring(start, end)
        }

        private fun buildItemCoreDetails(itemKey: String): ItemCoreDetails? {
            val item = items[itemKey]?.takeIf { !it.deleted && !it.isTrashed } ?: return null
            val itemAtts = attachments.values
                .filter { it.parentItemKey == itemKey }
                .map { att ->
                    AttachmentWithAnnotations(
                        attachment = att,
                        annotations = annotations.values.filter { it.parentAttachmentKey == att.key }
                    )
                }
            val tags = itemTags.values.filter { it.itemKey == itemKey }
            val cols = itemCollections
                .filter { it.itemKey == itemKey }
                .mapNotNull { collections[it.collectionKey] }
            return ItemCoreDetails(item, itemAtts, tags, cols)
        }

        private fun buildItemWithDetails(itemKey: String): ItemWithDetails? {
            val item = items[itemKey]?.takeIf { !it.deleted && !it.isTrashed } ?: return null
            val itemAtts = attachments.values
                .filter { it.parentItemKey == itemKey }
                .map { att ->
                    AttachmentWithAnnotations(
                        attachment = att,
                        annotations = annotations.values.filter { it.parentAttachmentKey == att.key }
                    )
                }
            val itemNotes = notes.values.filter { it.parentItemKey == itemKey }
            val tags = itemTags.values.filter { it.itemKey == itemKey }
            val cols = itemCollections
                .filter { it.itemKey == itemKey }
                .mapNotNull { collections[it.collectionKey] }
            return ItemWithDetails(item, itemAtts, itemNotes, tags, cols)
        }

        override fun observeAllCollections(): Flow<List<CollectionEntity>> =
            flowOf(collections.values.filter { !it.isDeleted })

        override suspend fun getAllCollections(): List<CollectionEntity> =
            collections.values.filter { !it.isDeleted }

        override fun observeCollectionsWithCount(): Flow<List<CollectionWithCount>> = flowOf(emptyList())

        override fun observeActiveCollectionItemMemberships(): Flow<List<CollectionItemMembership>> =
            flowOf(emptyList())

        override fun observeTags(includeAutomatic: Boolean): Flow<List<TagWithCount>> = flowOf(emptyList())

        override fun observeAttachmentsForItem(itemKey: String): Flow<List<AttachmentEntity>> =
            flowOf(attachments.values.filter { it.parentItemKey == itemKey && !it.isDeleted })

        override fun observeAttachmentByKey(attachmentKey: String): Flow<AttachmentEntity?> =
            flowOf(attachments[attachmentKey])

        override fun observeBilingualPair(itemKey: String): Flow<BilingualPairEntity?> =
            flowOf(bilingualPairs[itemKey])

        override suspend fun getBilingualPair(itemKey: String): BilingualPairEntity? =
            bilingualPairs[itemKey]

        override suspend fun upsertBilingualPair(pair: BilingualPairEntity) {
            bilingualPairs[pair.itemKey] = pair
        }

        override suspend fun deleteBilingualPair(itemKey: String) {
            bilingualPairs.remove(itemKey)
        }

        override suspend fun deleteAllBilingualPairs() {
            bilingualPairs.clear()
        }

        override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? =
            attachments[attachmentKey]

        override suspend fun getAttachmentsByKeys(keys: List<String>): List<AttachmentEntity> {
            require(keys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${keys.size}" }
            return keys.mapNotNull { attachments[it] }
        }

        override suspend fun getAttachmentsForItem(itemKey: String): List<AttachmentEntity> =
            attachments.values.filter { it.parentItemKey == itemKey && !it.isDeleted }

        override suspend fun getAttachmentsForItemsChunk(itemKeys: List<String>): List<AttachmentEntity> {
            require(itemKeys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${itemKeys.size}" }
            val wanted = itemKeys.toSet()
            return attachments.values
                .filter { it.parentItemKey in wanted }
                .sortedWith(compareBy<AttachmentEntity> { it.parentItemKey.orEmpty() }.thenBy { it.key })
        }

        override suspend fun getBilingualPairsForItemsChunk(itemKeys: List<String>): List<BilingualPairEntity> {
            require(itemKeys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${itemKeys.size}" }
            val wanted = itemKeys.toSet()
            return bilingualPairs.values.filter { it.itemKey in wanted }
        }

        override suspend fun getItemsWithReadTimestamps(): List<ReadingProgressItemRow> =
            items.values
                .filter { it.lastReadAt > 0 }
                .sortedBy { it.key }
                .map { ReadingProgressItemRow(it.key, it.isRead, it.lastReadAt) }

        override suspend fun getAttachmentsWithReadingPosition(): List<ReadingProgressAttachmentRow> =
            attachments.values
                .filter { it.lastReadPage > 0 }
                .sortedBy { it.key }
                .map { ReadingProgressAttachmentRow(it.key, it.lastReadPage, it.totalPages) }

        override suspend fun getItemsWithReadStateChunk(keys: List<String>): List<ReadingProgressItemRow> =
            keys.mapNotNull { key ->
                items[key]?.let { ReadingProgressItemRow(it.key, it.isRead, it.lastReadAt) }
            }

        override suspend fun getAttachmentPageStatesChunk(keys: List<String>): List<ReadingProgressAttachmentRow> =
            keys.mapNotNull { key ->
                attachments[key]?.let {
                    ReadingProgressAttachmentRow(it.key, it.lastReadPage, it.totalPages)
                }
            }

        override suspend fun applyImportedItemProgress(
            itemKey: String,
            isRead: Boolean,
            lastReadAt: Long
        ): Int {
            val item = items[itemKey] ?: return 0
            if (item.lastReadAt != 0L) return 0
            items[itemKey] = item.copy(isRead = isRead, lastReadAt = lastReadAt)
            return 1
        }

        override suspend fun applyImportedAttachmentProgress(
            attachmentKey: String,
            lastReadPage: Int,
            totalPages: Int
        ): Int {
            val attachment = attachments[attachmentKey] ?: return 0
            if (attachment.lastReadPage != 0) return 0
            attachments[attachmentKey] = attachment.copy(
                lastReadPage = lastReadPage,
                totalPages = if (totalPages > 0) totalPages else attachment.totalPages
            )
            return 1
        }

        override suspend fun getPdfAttachmentsInCollectionsChunk(collectionKeys: List<String>): List<AttachmentEntity> {
            require(collectionKeys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${collectionKeys.size}" }
            val colSet = collectionKeys.toSet()
            val itemKeys = itemCollections.filter { it.collectionKey in colSet }.map { it.itemKey }.toSet()
            return attachments.values.filter {
                it.parentItemKey in itemKeys && !it.isDeleted && it.isPdf()
            }
        }

        override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> =
            attachments.values
                .filter { it.isCachedLocally() && !it.isDeleted }
                .sortedWith(compareBy<AttachmentEntity> { it.lastOpenedAt }.thenBy { it.key })

        override fun observeCachedAttachments(): Flow<List<AttachmentEntity>> =
            flowOf(
                attachments.values
                    .filter { it.isCachedLocally() && !it.isDeleted }
                    .sortedByDescending { it.lastOpenedAt }
            )

        override suspend fun getTotalCachedBytes(): Long =
            attachments.values
                .filter { it.isCachedLocally() && !it.isDeleted }
                .sumOf { it.cachedSizeBytes }

        override suspend fun getCachedFileCount(): Int =
            attachments.values.count { it.isCachedLocally() && !it.isDeleted }

        override suspend fun updateAttachmentCache(
            attachmentKey: String,
            localCachePath: String?,
            remoteETag: String?,
            cachedSizeBytes: Long,
            lastOpenedAt: Long
        ) {
            val existing = attachments[attachmentKey] ?: return
            attachments[attachmentKey] = existing.copy(
                localCachePath = localCachePath,
                remoteETag = remoteETag,
                cachedSizeBytes = cachedSizeBytes,
                lastOpenedAt = if (lastOpenedAt > 0L) lastOpenedAt else existing.lastOpenedAt
            )
        }

        override suspend fun updateAttachmentCacheIfIdentityMatches(
            attachmentKey: String,
            localCachePath: String?,
            remoteETag: String?,
            cachedSizeBytes: Long,
            lastOpenedAt: Long,
            expectedVersion: Long,
            expectedFilename: String,
            expectedMd5: String
        ): Int = synchronized(attachments) {
            val existing = attachments[attachmentKey] ?: return@synchronized 0
            if (existing.isDeleted) return@synchronized 0
            if (existing.version != expectedVersion) return@synchronized 0
            if (existing.filename != expectedFilename) return@synchronized 0
            val normalizedExpected = io.github.lionelsy.zoteroreader.data.onedrive.normalizePublishMd5(expectedMd5)
            val normalizedStored = io.github.lionelsy.zoteroreader.data.onedrive.normalizePublishMd5(existing.md5)
            if (normalizedStored != normalizedExpected) return@synchronized 0
            attachments[attachmentKey] = existing.copy(
                localCachePath = localCachePath,
                remoteETag = remoteETag,
                cachedSizeBytes = cachedSizeBytes,
                lastOpenedAt = if (lastOpenedAt > 0L) lastOpenedAt else existing.lastOpenedAt
            )
            1
        }

        override suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long) {
            val existing = attachments[attachmentKey] ?: return
            attachments[attachmentKey] = existing.copy(lastOpenedAt = lastOpenedAt)
        }

        override suspend fun updateReadProgress(
            attachmentKey: String,
            lastReadPage: Int,
            totalPages: Int,
            lastOpenedAt: Long
        ) {
            val existing = attachments[attachmentKey] ?: return
            attachments[attachmentKey] = existing.copy(
                lastReadPage = lastReadPage,
                totalPages = if (totalPages > 0) totalPages else existing.totalPages,
                lastOpenedAt = if (lastOpenedAt > 0L) lastOpenedAt else existing.lastOpenedAt
            )
        }

        override suspend fun clearAttachmentCache(attachmentKey: String) {
            val existing = attachments[attachmentKey] ?: return
            attachments[attachmentKey] = existing.copy(
                localCachePath = null,
                remoteETag = null,
                cachedSizeBytes = 0L
            )
        }

        override suspend fun clearAttachmentCacheIfPathMatches(
            attachmentKey: String,
            expectedPath: String
        ): Int {
            val existing = attachments[attachmentKey] ?: return 0
            if (existing.localCachePath != expectedPath) return 0
            clearAttachmentCache(attachmentKey)
            return 1
        }

        override suspend fun clearAllAttachmentCaches() {
            attachments.keys.toList().forEach { clearAttachmentCache(it) }
        }

        override fun observeAnnotationsForAttachment(attachmentKey: String): Flow<List<AnnotationEntity>> =
            flowOf(annotations.values.filter { it.parentAttachmentKey == attachmentKey && !it.isDeleted })

        override fun observeAnnotationsForItem(itemKey: String): Flow<List<AnnotationEntity>> {
            val attKeys = attachments.values
                .filter { it.parentItemKey == itemKey && !it.isDeleted }
                .map { it.key }
                .toSet()
            return flowOf(
                annotations.values
                    .filter { it.parentAttachmentKey in attKeys && !it.isDeleted }
                    .sortedBy { it.sortIndex }
            )
        }

        override suspend fun getItemsByKeys(keys: List<String>): List<ItemEntity> {
            require(keys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${keys.size}" }
            return keys.mapNotNull { items[it] }
        }

        override suspend fun getItemLocalStatesByKeys(keys: List<String>): List<ItemLocalStateRow> {
            require(keys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${keys.size}" }
            return keys.mapNotNull { k ->
                items[k]?.let { ItemLocalStateRow(it.key, it.isRead, it.lastReadAt, it.hasPdfAttachment, it.hasBilingualDualPdf, it.hasCachedPdf) }
            }
        }

        override suspend fun getAnnotationVersionsByKeys(
            keys: List<String>
        ): List<SyncedRecordKeyVersion> {
            require(keys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${keys.size}" }
            return keys.mapNotNull { key ->
                annotations[key]?.let { SyncedRecordKeyVersion(it.key, it.version) }
            }
        }

        override suspend fun getAllActiveItems(): List<ItemEntity> {
            getAllActiveItemsCalls++
            return items.values.filter { !it.deleted && !it.isTrashed }
        }

        override suspend fun getAllItemTags(): List<ItemTagEntity> {
            getAllItemTagsCalls++
            return itemTags.values.toList()
        }

        override suspend fun getAllActiveNotes(): List<NoteEntity> {
            getAllActiveNotesCalls++
            return notes.values.filter { !it.isDeleted }
        }

        override suspend fun getAllActiveItemsForFts(): List<ItemFtsSourceRow> {
            getAllActiveItemsForFtsCalls++
            return items.values
                .filter { !it.deleted && !it.isTrashed }
                .map {
                    ItemFtsSourceRow(
                        key = it.key,
                        title = it.title,
                        creatorsSummary = it.creatorsSummary,
                        creatorsJson = it.creatorsJson,
                        publicationTitle = it.publicationTitle,
                        abstractNote = it.abstractNote.take(8_000)
                    )
                }
        }

        override suspend fun getAllActiveNotesForFts(): List<NoteFtsSourceRow> {
            getAllActiveNotesForFtsCalls++
            return notes.values
                .filter { !it.isDeleted && it.parentItemKey != null }
                .map {
                    NoteFtsSourceRow(
                        parentItemKey = it.parentItemKey,
                        title = it.title,
                        plainText = it.plainText.take(32_000)
                    )
                }
        }

        override suspend fun markItemRead(itemKey: String, isRead: Boolean, lastReadAt: Long) {
            val existing = items[itemKey] ?: return
            items[itemKey] = existing.copy(
                isRead = isRead,
                lastReadAt = if (lastReadAt > 0L) lastReadAt else existing.lastReadAt
            )
        }

        override suspend fun toggleItemRead(itemKey: String, lastReadAt: Long): Int {
            val existing = items[itemKey] ?: return 0
            val nextRead = !existing.isRead
            items[itemKey] = existing.copy(
                isRead = nextRead,
                lastReadAt = if (nextRead) lastReadAt else existing.lastReadAt
            )
            return 1
        }

        override suspend fun refreshItemAttachmentFlags(itemKey: String) {
            val existing = items[itemKey] ?: return
            val activeAtts = attachments.values.filter { it.parentItemKey == itemKey && !it.isDeleted }
            items[itemKey] = existing.copy(
                hasPdfAttachment = activeAtts.any { it.isPdf() },
                hasBilingualDualPdf = activeAtts.any { it.isBilingualDual },
                hasCachedPdf = activeAtts.any { it.isCachedLocally() }
            )
        }

        override suspend fun refreshAllItemAttachmentFlags() {
            refreshAllCalls++
            items.keys.toList().forEach { refreshItemAttachmentFlags(it) }
        }

        // The real `refreshAttachmentFlagsForItems` / `rebuildFtsIndexForItems`
        // implementations are inherited from [LibraryDao] so the incremental-vs-full FTS
        // equivalence test exercises real code; only their abstract primitives are faked below.
        // `persistSyncBatchAndMaintainDerivedState` runs the inherited implementation after
        // recording which item keys each batch persisted.
        override suspend fun persistSyncBatchAndMaintainDerivedState(
            items: List<ItemEntity>,
            itemKeysForRelations: List<String>,
            collectionRefs: List<ItemCollectionCrossRef>,
            tags: List<ItemTagEntity>,
            attachments: List<AttachmentEntity>,
            notes: List<NoteEntity>,
            annotations: List<AnnotationEntity>,
            maintainFts: Boolean
        ): List<String> {
            failNextPersistWith?.let { failure ->
                failNextPersistWith = null
                throw failure
            }
            persistedItemKeyBatches.add(items.map { it.key })
            callLog.add("persist")
            val invalidatedPaths = super.persistSyncBatchAndMaintainDerivedState(
                items = items,
                itemKeysForRelations = itemKeysForRelations,
                collectionRefs = collectionRefs,
                tags = tags,
                attachments = attachments,
                notes = notes,
                annotations = annotations,
                maintainFts = maintainFts
            )
            if (cancelAfterPersistCommit) {
                cancelAfterPersistCommit = false
                throw CancellationException("simulated cancellation after batch commit")
            }
            return invalidatedPaths
        }

        override suspend fun deleteFtsEntriesForItemsChunk(itemKeys: List<String>) {
            require(itemKeys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${itemKeys.size}" }
            ftsDeleteScanCalls++
            ftsDeleteScanKeyCount += itemKeys.size
            deleteChunkSizes.add(itemKeys.size)
            deleteChunkKeys.add(itemKeys.toList())
            val wanted = itemKeys.toSet()
            ftsEntries.removeAll { it.itemKey in wanted }
        }

        /**
         * Stable insertion-order note row ids: the first page call assigns 1..n following
         * [notes] insertion order; existing ids never change, deleted notes keep theirs, and a
         * value update keeps the note's id.
         */
        private fun ensureNoteRowIdsAssigned() {
            for (key in notes.keys) {
                if (noteRowIds[key] == null) {
                    noteRowIds[key] = ++nextNoteRowId
                }
            }
        }

        private fun activeFtsItemsSorted(): List<ItemEntity> =
            items.values
                .filter { !it.deleted && !it.isTrashed }
                .sortedWith(Comparator<ItemEntity> { a, b -> legacyCompareSqliteBinary(a.key, b.key) })

        private fun ItemEntity.toFtsSourceRow(): ItemFtsSourceRow = ItemFtsSourceRow(
            key = key,
            title = title,
            creatorsSummary = creatorsSummary,
            creatorsJson = creatorsJson,
            publicationTitle = publicationTitle,
            abstractNote = legacySqliteSubstr(abstractNote, 8_000)
        )

        /**
         * Shared notes page computation for both the `@Query`-shaped entry point and the
         * adapter override: active notes of the requested parents, projected with SQLite
         * SUBSTR semantics, ordered by (SQLite BINARY parent, stable rowId). In
         * [NotesPagingMode.PRIMARY_OFFSET] the request window is `drop(offset).take(limit)`;
         * in [NotesPagingMode.KEYSET] rows must be strictly past the `(afterParentKey,
         * afterRowId)` cursor. Both modes yield the same rows on the same ordered fixture.
         */
        private fun activeNotesForParentsPage(request: FtsNotesPageRequest): List<NoteFtsPageRow> {
            require(request.parentItemKeys.size + 2 <= 999) {
                "SQLite 999 bind-parameter limit exceeded: ${request.parentItemKeys.size + 2}"
            }
            ensureNoteRowIdsAssigned()
            val parentSet = request.parentItemKeys.toSet()
            val ordered = notes.values
                .mapNotNull { note ->
                    val parent = note.parentItemKey
                    if (note.isDeleted || parent == null || parent !in parentSet) {
                        return@mapNotNull null
                    }
                    NoteFtsPageRow(
                        parentItemKey = parent,
                        title = note.title,
                        plainText = legacySqliteSubstr(note.plainText, 32_000),
                        rowId = noteRowIds.getValue(note.key)
                    )
                }
                .sortedWith(Comparator<NoteFtsPageRow> { a, b ->
                    val byParent = legacyCompareSqliteBinary(
                        a.parentItemKey.orEmpty(),
                        b.parentItemKey.orEmpty()
                    )
                    if (byParent != 0) byParent else a.rowId.compareTo(b.rowId)
                })
            return when (notesPagingMode) {
                NotesPagingMode.PRIMARY_OFFSET -> ordered.drop(request.offset).take(request.limit)
                NotesPagingMode.KEYSET -> ordered
                    .filter { row ->
                        val parent = row.parentItemKey.orEmpty()
                        legacyCompareSqliteBinary(parent, request.afterParentKey) > 0 ||
                            (parent == request.afterParentKey && row.rowId > request.afterRowId)
                    }
                    .take(request.limit)
            }
        }

        override suspend fun getActiveItemsForFtsFirstPage(limit: Int): List<ItemFtsSourceRow> {
            itemsPageCalls++
            val page = activeFtsItemsSorted().take(limit).map { it.toFtsSourceRow() }
            maxFtsItemsPageRows = maxOf(maxFtsItemsPageRows, page.size)
            return page
        }

        override suspend fun getActiveItemsForFtsAfterKey(
            afterKey: String,
            limit: Int
        ): List<ItemFtsSourceRow> {
            itemsPageCalls++
            val page = activeFtsItemsSorted()
                .filter { legacyCompareSqliteBinary(it.key, afterKey) > 0 }
                .take(limit)
                .map { it.toFtsSourceRow() }
            maxFtsItemsPageRows = maxOf(maxFtsItemsPageRows, page.size)
            return page
        }

        override suspend fun getActiveNotesForFtsPage(
            parentItemKeys: List<String>,
            limit: Int,
            offset: Int
        ): List<NoteFtsPageRow> = activeNotesForParentsPage(
            FtsNotesPageRequest(
                parentItemKeys = parentItemKeys,
                limit = limit,
                offset = offset
            )
        )

        override suspend fun fetchActiveNotesForFtsPage(
            request: FtsNotesPageRequest
        ): List<NoteFtsPageRow> {
            notesPageCalls++
            maxFtsNotesParentsPerQuery = maxOf(maxFtsNotesParentsPerQuery, request.parentItemKeys.size)
            val page = activeNotesForParentsPage(request)
            maxFtsNotesPageRows = maxOf(maxFtsNotesPageRows, page.size)
            return page
        }

        override suspend fun getActiveItemsForFtsByKeysChunk(itemKeys: List<String>): List<ItemFtsSourceRow> {
            require(itemKeys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${itemKeys.size}" }
            getActiveItemsForFtsByKeysChunkCalls++
            maxFtsActiveItemsKeysPerQuery = maxOf(maxFtsActiveItemsKeysPerQuery, itemKeys.size)
            val wanted = itemKeys.toSet()
            return activeFtsItemsSorted()
                .filter { it.key in wanted }
                .map { it.toFtsSourceRow() }
        }

        override suspend fun getActiveNotesForFtsByParentsChunk(
            parentItemKeys: List<String>
        ): List<NoteFtsSourceRow> {
            getActiveNotesForFtsByParentsChunkCalls++
            require(parentItemKeys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${parentItemKeys.size}" }
            val wanted = parentItemKeys.toSet()
            return notes.values
                .filter { !it.isDeleted && it.parentItemKey in wanted }
                .map {
                    NoteFtsSourceRow(
                        parentItemKey = it.parentItemKey,
                        title = it.title,
                        plainText = it.plainText.take(32_000)
                    )
                }
        }

        override suspend fun getItemTagsForItemsChunk(itemKeys: List<String>): List<ItemTagEntity> {
            require(itemKeys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${itemKeys.size}" }
            maxFtsItemTagsKeysPerQuery = maxOf(maxFtsItemTagsKeysPerQuery, itemKeys.size)
            val wanted = itemKeys.toSet()
            return itemTags.values
                .filter { it.itemKey in wanted }
                .sortedWith(Comparator<ItemTagEntity> { a, b ->
                    val byItem = legacyCompareSqliteBinary(a.itemKey, b.itemKey)
                    if (byItem != 0) byItem else legacyCompareSqliteBinary(a.tag, b.tag)
                })
        }

        override suspend fun getNoteParentItemKeysChunk(noteKeys: List<String>): List<String> {
            require(noteKeys.size <= 999) { "SQLite 999 bind-parameter limit exceeded: ${noteKeys.size}" }
            val wanted = noteKeys.toSet()
            return notes.values
                .filter { it.key in wanted }
                .mapNotNull { it.parentItemKey?.takeIf { parent -> parent.isNotBlank() } }
                .distinct()
        }

        override fun observeSidebarCounts(limit: Int): Flow<SidebarCountsRow> =
            flowOf(
                SidebarCountsRow(
                    allItems = items.values.count { !it.deleted && !it.isTrashed },
                    unreadItems = items.values.count { !it.isRead && !it.deleted && !it.isTrashed },
                    recentlyReadItems = items.values
                        .count { it.lastReadAt > 0 && !it.deleted && !it.isTrashed }
                        .coerceAtMost(limit),
                    cachedItems = attachments.values
                        .filter { it.isCachedLocally() && !it.isDeleted }
                        .mapNotNull { it.parentItemKey }
                        .filter { key -> items[key]?.let { !it.deleted && !it.isTrashed } == true }
                        .distinct()
                        .size,
                    allNotes = notes.values.count { !it.isDeleted }
                )
            )

        override fun observeListItemMeta(): Flow<List<ItemListMetaRow>> =
            flowOf(
                items.values
                    .filter { !it.deleted && !it.isTrashed }
                    .map { item ->
                        ItemListMetaRow(
                            itemKey = item.key,
                            noteCount = notes.values.count {
                                it.parentItemKey == item.key && !it.isDeleted
                            },
                            manualTagsText = itemTags.values
                                .filter { it.itemKey == item.key && !it.isAutomatic }
                                .joinToString("\n") { it.tag }
                        )
                    }
            )

        override suspend fun rebuildFtsIndex() {
            currentCoroutineContext().ensureActive()
            rebuildFtsCalls++
            callLog.add("rebuildFts")
            val failure = rebuildFailures.removeFirstOrNull()
            if (failure != null) throw failure
            val entriesBefore = ftsEntries.toList()
            val pendingBefore = ftsRebuildPending
            ftsRebuildInProgress = true
            try {
                super.rebuildFtsIndex()
            } catch (t: Throwable) {
                // Like Room's @Transaction rollback: restore the pre-rebuild rows and marker.
                ftsEntries.clear()
                ftsEntries.addAll(entriesBefore)
                ftsRebuildPending = pendingBefore
                throw t
            } finally {
                ftsRebuildInProgress = false
            }
        }

        override suspend fun markFtsRebuildPending() {
            ftsRebuildPending = true
            callLog.add("markFtsRebuildPending")
        }

        override suspend fun isFtsRebuildPending(): Boolean {
            pendingMarkerCheckCalls++
            if (failPendingMarkerCheckOnCall == pendingMarkerCheckCalls) {
                failPendingMarkerCheckOnCall = null
                failNextPendingMarkerCheckWith?.let { failure ->
                    failNextPendingMarkerCheckWith = null
                    throw failure
                }
            }
            return ftsRebuildPending
        }

        override fun observeSyncState(): Flow<SyncStateEntity?> = flowOf(syncState)

        override suspend fun getSyncState(): SyncStateEntity? {
            failNextGetSyncStateWith?.let { failure ->
                failNextGetSyncStateWith = null
                throw failure
            }
            return syncState
        }

        override suspend fun upsertSyncState(state: SyncStateEntity) {
            val failure = failNextUpsertSyncStateWith
            val matches = failure != null && (failUpsertSyncStateWhen?.invoke(state) ?: true)
            if (failure != null && matches) {
                failNextUpsertSyncStateWith = null
                failUpsertSyncStateWhen = null
                throw failure
            }
            syncState = state
        }

        override suspend fun upsertCollections(collections: List<CollectionEntity>) {
            collections.forEach { this.collections[it.key] = it }
        }

        override suspend fun upsertItems(items: List<ItemEntity>) {
            items.forEach {
                this.items[it.key] = it
                itemWriteCounts[it.key] = (itemWriteCounts[it.key] ?: 0) + 1
            }
        }

        override suspend fun upsertItemCollectionCrossRefs(refs: List<ItemCollectionCrossRef>) {
            itemCollections.addAll(refs)
        }

        override suspend fun deleteCollectionsForItemsChunk(itemKeys: List<String>) {
            val keySet = itemKeys.toSet()
            itemCollections.removeAll { it.itemKey in keySet }
        }

        override suspend fun upsertItemTags(tags: List<ItemTagEntity>) {
            tags.forEach { itemTags[it.itemKey to it.tag] = it }
        }

        override suspend fun deleteTagsForItemsChunk(itemKeys: List<String>) {
            val keySet = itemKeys.toSet()
            itemTags.keys.removeAll { it.first in keySet }
        }

        override suspend fun upsertNotes(notes: List<NoteEntity>) {
            notes.forEach { this.notes[it.key] = it }
        }

        override suspend fun upsertAttachments(attachments: List<AttachmentEntity>) {
            attachments.forEach { this.attachments[it.key] = it }
        }

        override suspend fun upsertAnnotations(annotations: List<AnnotationEntity>) {
            annotations.forEach { this.annotations[it.key] = it }
        }

        override suspend fun markCollectionsDeletedChunk(keys: List<String>) {
            keys.forEach { key ->
                collections[key]?.let { collections[key] = it.copy(isDeleted = true) }
            }
        }

        override suspend fun markItemsDeletedChunk(keys: List<String>) {
            keys.forEach { key ->
                items[key]?.let { items[key] = it.copy(deleted = true) }
            }
        }

        override suspend fun markNotesDeletedChunk(keys: List<String>) {
            keys.forEach { key ->
                notes[key]?.let { notes[key] = it.copy(isDeleted = true) }
            }
        }

        override suspend fun markAttachmentsDeletedChunk(keys: List<String>) {
            keys.forEach { key ->
                attachments[key]?.let { attachments[key] = it.copy(isDeleted = true) }
            }
        }

        override suspend fun markAnnotationsDeletedChunk(keys: List<String>) {
            keys.forEach { key ->
                annotations[key]?.let { annotations[key] = it.copy(isDeleted = true) }
            }
        }

        override suspend fun deleteAllFts() {
            failNextClearWith?.let { failure ->
                failNextClearWith = null
                throw failure
            }
            ftsEntries.clear()
            // `DELETE FROM item_fts` takes the marker row with everything else.
            ftsRebuildPending = false
        }

        override suspend fun insertFtsEntries(entries: List<ItemFtsEntity>) {
            ftsInsertCalls++
            ftsInsertObservedEntriesTotal += entries.size
            maxFtsInsertBatchEntries = maxOf(maxFtsInsertBatchEntries, entries.size)
            ftsEntries.addAll(entries)
            if (ftsRebuildInProgress) {
                failNextRebuildInsertWith?.let { failure ->
                    failNextRebuildInsertWith = null
                    throw failure
                }
            }
        }

        override suspend fun deleteAllCollections() {
            collections.clear()
        }

        override suspend fun deleteAllItems() {
            items.clear()
        }

        override suspend fun deleteAllItemCollections() {
            itemCollections.clear()
        }

        override suspend fun deleteAllItemTags() {
            itemTags.clear()
        }

        override suspend fun deleteAllNotes() {
            notes.clear()
        }

        override suspend fun deleteAllAttachments() {
            attachments.clear()
        }

        override suspend fun deleteAllAnnotations() {
            annotations.clear()
        }

        override suspend fun deleteSyncState() {
            syncState = null
        }
    }
}
