package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceResult
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * H2-03 red-existing T14/T15/T16: cache copies left by another account must not be reused or read
 * as local content once the signed-in account changes, while a same-account unmarked legacy copy
 * at generation 0 stays usable.
 *
 * Every symbol used here exists at the baseline commit, so this file compiles against the
 * baseline: T14 and T15 fail at run time (red), and T16 is a [GREEN_GUARD] regression guard that
 * passes on the baseline and after the fix.
 */
class CacheGenerationIsolationLegacyTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(404)
        }
        cacheDir = tempFolder.newFolder("pdf_cache")
        metadata = FakeAttachmentCacheMetadataStore()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun crossAccountResidualFile_isNotReusedByNewAccount_evenWithoutMd5() = runBlocking {
        val prefs = AppPreferences.createForTesting(strings = strings).apply { zoteroUserId = "111" }
        val manager = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
        val file = File(File(cacheDir, "KEY00001").apply { mkdirs() }, "Paper.pdf").apply {
            writeBytes("old-account-pdf".toByteArray())
        }
        prefs.zoteroUserId = "222"
        val row = AttachmentEntity(
            key = "KEY00001",
            parentItemKey = "ITEM1",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = null,
            md5 = null
        )
        metadata.putAttachment(row)

        assertNull(
            "Another account's residual file must not be reused as this account's cache hit",
            manager.resolveExistingCachedFile("KEY00001", row)
        )
        assertNull(
            "A foreign residual must not gain a cached DB pointer",
            metadata.getAttachmentByKey("KEY00001")?.localCachePath
        )
        assertTrue("A foreign residual is skipped, not deleted", file.exists())
    }

    @Test
    fun crossAccountNoteImageResidual_isNotReadByNewAccount() = runBlocking {
        val prefs = AppPreferences.createForTesting(strings = strings).apply { zoteroUserId = "111" }
        val manager = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
        File(File(cacheDir, "IMGKEY01").apply { mkdirs() }, "diagram.png").apply {
            writeBytes("old-image".toByteArray())
        }
        prefs.zoteroUserId = "222"
        val row = AttachmentEntity(
            key = "IMGKEY01",
            parentItemKey = "NOTE1",
            filename = "diagram.png",
            contentType = "image/png",
            localCachePath = null,
            md5 = null
        )
        metadata.putAttachment(row)

        val result = manager.readCachedImage(row, "IMGKEY01", 5L * 1024 * 1024)

        assertTrue(
            "Another account's cached note image must not be read as a local source",
            result is NoteImageLocalSourceResult.Missing
        )
        assertEquals(NoteImageLocalSource.APP_CACHE, result.source)
    }

    /**
     * [GREEN_GUARD] Baseline-green regression guard (not red evidence): an unmarked legacy file
     * written by the same account at generation 0 stays reusable and offline-truthful when the DB
     * pointer names it, including after a simulated restart.
     */
    @Test
    fun sameAccountUnmarkedLegacyFile_isReusedAndOfflineTruthStaysTrue() = runBlocking {
        val prefs = AppPreferences.createForTesting(strings = strings).apply { zoteroUserId = "111" }
        val manager = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
        val file = File(File(cacheDir, "KEY00002").apply { mkdirs() }, "Paper.pdf").apply {
            writeBytes("legacy-same-account-pdf".toByteArray())
        }
        val row = AttachmentEntity(
            key = "KEY00002",
            parentItemKey = "ITEM1",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = file.absolutePath,
            md5 = null
        )
        metadata.putAttachment(row)

        val resolved = manager.resolveExistingCachedFile("KEY00002", row)
        assertNotNull("Same-account legacy copy must stay reusable", resolved)
        assertEquals(file.canonicalFile, resolved!!.canonicalFile)
        val pdfCache = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            fileService = manager,
            strings = strings
        )
        assertTrue("Same-account legacy copy must stay offline-truthful", pdfCache.isCachedFileUsable(row))

        val manager2 = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
        val resolvedAfterRestart = manager2.resolveExistingCachedFile("KEY00002", row)
        assertNotNull("Legacy copy must stay reusable after a restart", resolvedAfterRestart)
        assertEquals(file.canonicalFile, resolvedAfterRestart!!.canonicalFile)
        val pdfCache2 = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            fileService = manager2,
            strings = strings
        )
        assertTrue("Offline truth must stay true after a restart", pdfCache2.isCachedFileUsable(row))
    }
}
