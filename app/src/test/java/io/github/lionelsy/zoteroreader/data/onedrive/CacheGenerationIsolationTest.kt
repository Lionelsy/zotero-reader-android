package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/**
 * H2-03 cache ownership isolation across accounts and generations (T17–T21, T20b).
 *
 * A cache directory written under one account/generation must never be reused by another account
 * or a later generation; the ownership marker is written only after a committed move, and a marker
 * write failure removes the moved target instead of leaving an untagged file behind.
 */
class CacheGenerationIsolationTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache").canonicalFile
        prefs = AppPreferences.createForTesting(strings = strings)
        metadata = FakeAttachmentCacheMetadataStore()
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun fakeSafAccess(
        bytes: ByteArray,
        displayName: String = "Paper.pdf"
    ): SafMirrorDocumentAccess = object : SafMirrorDocumentAccess {
        override suspend fun selectDocument(
            safeKey: String,
            attachment: AttachmentEntity,
            treeUriString: String,
            operation: ActiveOperation?
        ): SafMirrorDocument = SafMirrorDocument(
            docId = "doc-$safeKey",
            displayName = displayName,
            sizeBytes = bytes.size.toLong(),
            lastModified = 1_700_000_000_000L
        )

        override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream =
            ByteArrayInputStream(bytes)
    }

    @Test
    fun oldGenerationMarkedResidual_isRejectedByNewAccount_andPointerStaysNull() = runBlocking {
        prefs.zoteroUserId = "111"
        val key = "KEY00001"
        val dir = File(cacheDir, key).apply { mkdirs() }
        val file = File(dir, "Paper.pdf").apply { writeBytes("%PDF-1.7 old generation".toByteArray()) }
        CacheOwnership.ensureMarker(dir, prefs)

        val token = CacheOwnership.currentToken(prefs)
        assertNotNull("a configured account has an ownership token", token)
        val tokenValue = token!!
        assertTrue(tokenValue.startsWith("v1:"))
        assertTrue(tokenValue.endsWith(":0"))
        assertEquals(tokenValue, File(dir, CacheOwnership.MARKER_FILE_NAME).readText())

        prefs.zoteroUserId = "222"
        val row = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM1",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = null,
            md5 = null
        )
        metadata.putAttachment(row)
        val manager = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
        val pdfCache = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            fileService = manager,
            strings = strings
        )

        assertNull(manager.resolveExistingCachedFile(key, row))
        assertNull(requireNotNull(metadata.getAttachmentByKey(key)).localCachePath)
        assertTrue(file.exists())
        assertFalse(pdfCache.isCachedFileUsable(row))
    }

    @Test
    fun sameAccountCurrentGenerationMarker_isReused_whileBumpedGenerationRejects() = runBlocking {
        prefs.zoteroUserId = "111"
        val key = "KEY00002"
        val dir = File(cacheDir, key).apply { mkdirs() }
        val file = File(dir, "Paper.pdf").apply { writeBytes("%PDF-1.7 same generation".toByteArray()) }
        CacheOwnership.ensureMarker(dir, prefs)
        val row = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM1",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = file.absolutePath,
            md5 = null
        )
        metadata.putAttachment(row)
        val manager = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
        val pdfCache = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            fileService = manager,
            strings = strings
        )

        assertNotNull(manager.resolveExistingCachedFile(key, row))
        assertTrue(pdfCache.isCachedFileUsable(row))

        prefs.cacheGeneration += 1L

        assertNull(manager.resolveExistingCachedFile(key, row))
        assertFalse(pdfCache.isCachedFileUsable(row))
        assertEquals(file.absolutePath, requireNotNull(metadata.getAttachmentByKey(key)).localCachePath)

        CacheOwnership.ensureMarker(dir, prefs)
        assertNotNull(manager.resolveExistingCachedFile(key, row))
        assertTrue(pdfCache.isCachedFileUsable(row))
    }

    @Test
    fun planPrefetch_doesNotCountForeignGenerationResidualAsCached() = runBlocking {
        prefs.zoteroUserId = "111"
        val dir = File(cacheDir, "PREKEY01").apply { mkdirs() }
        File(dir, "Paper.pdf").apply { writeBytes("%PDF-1.7 foreign generation".toByteArray()) }
        CacheOwnership.ensureMarker(dir, prefs)

        prefs.zoteroUserId = "222"
        val file = File(cacheDir, "PREKEY01/Paper.pdf")
        metadata.collectionPdfMap["COL1"] = listOf(
            pdfAttachment("PREKEY01", "Paper.pdf").copy(localCachePath = file.absolutePath)
        )
        val pdfCache = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            fileService = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings),
            strings = strings
        )

        val plan = pdfCache.planPrefetch("COL1", false, false).getOrThrow()

        assertEquals(0, plan.alreadyCachedCount)
        assertEquals(1, plan.toCacheCount)
    }

    @Test
    fun safStageMirrorWritesOwnershipMarker_forConfiguredAccount_andSurvivesRestart() = runBlocking {
        prefs.zoteroUserId = "111"
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val bytes = "%PDF-1.7 saf".toByteArray()
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            strings = strings
        )
        manager.safDocumentAccess = fakeSafAccess(bytes, displayName = "Paper.pdf")
        val row = AttachmentEntity(
            key = "KEY00001",
            parentItemKey = "ITEM1",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = null
        )
        metadata.putAttachment(row)

        val outcome = manager.ensureLocalMirrorForPrefetch(row, emptySet())

        assertTrue("the SAF mirror copy must resolve: ${outcome.exceptionOrNull()}", outcome.isSuccess)
        val target = File(cacheDir, "KEY00001/Paper.pdf")
        assertTrue(target.exists())
        assertTrue(target.readBytes().contentEquals(bytes))
        assertEquals(
            CacheOwnership.currentToken(prefs),
            File(target.parentFile, CacheOwnership.MARKER_FILE_NAME).readText()
        )
        assertEquals(
            listOf(".cache_owner", "Paper.pdf"),
            target.parentFile.listFiles()!!.map { it.name }.sorted()
        )
        assertEquals(
            target.absolutePath,
            requireNotNull(metadata.getAttachmentByKey("KEY00001")).localCachePath
        )

        val updatedRow = requireNotNull(metadata.getAttachmentByKey("KEY00001"))
        val manager2 = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            strings = strings
        )
        assertNotNull(manager2.resolveExistingCachedFile("KEY00001", updatedRow))

        prefs.zoteroUserId = "222"
        assertNull(manager2.resolveExistingCachedFile("KEY00001", updatedRow))
    }

    @Test
    fun safMarkerWriteFailure_removesMovedTarget_andLeavesNoUntaggedResidue() = runBlocking {
        prefs.zoteroUserId = "111"
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val keyDir = File(cacheDir, "KEY00001").apply { mkdirs() }
        // A non-empty directory at the temporary marker path makes ensureMarker fail to write the
        // marker and fail to delete the temporary path.
        File(keyDir, CacheOwnership.TEMP_MARKER_FILE_NAME).apply {
            mkdirs()
            File(this, "keep").writeText("x")
        }
        val row = AttachmentEntity(
            key = "KEY00001",
            parentItemKey = "ITEM1",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = null
        )
        metadata.putAttachment(row)
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            strings = strings
        )
        manager.safDocumentAccess = fakeSafAccess("%PDF-1.7 saf".toByteArray(), displayName = "Paper.pdf")

        val result = manager.ensureLocalMirrorForPrefetch(row, emptySet())

        assertTrue(result.isFailure)
        assertFalse(File(keyDir, "Paper.pdf").exists())
        assertFalse(File(keyDir, CacheOwnership.MARKER_FILE_NAME).exists())
        assertNull(requireNotNull(metadata.getAttachmentByKey("KEY00001")).localCachePath)
        assertTrue(keyDir.listFiles()!!.filter { it.isFile }.isEmpty())
        assertTrue(keyDir.listFiles()!!.none { it.name.endsWith(".part", ignoreCase = true) })
        assertNull(manager.resolveExistingCachedFile("KEY00001", row))
        assertEquals(listOf(CacheOwnership.TEMP_MARKER_FILE_NAME), keyDir.listFiles()!!.map { it.name })
    }

    @Test
    fun graphDownloadWritesOwnershipMarker_andSurvivesRestart() = runBlocking {
        prefs.zoteroUserId = "111"
        prefs.oneDriveBasePath = "Zotero/storage"
        val manager = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
        val row = pdfAttachment("KEY00004", "Paper.pdf")
        metadata.putAttachment(row)
        server.enqueuePdfDownload(1)

        val file = manager.ensureCachedAttachment(row).getOrThrow()

        assertEquals(
            CacheOwnership.currentToken(prefs),
            File(file.parentFile, CacheOwnership.MARKER_FILE_NAME).readText()
        )
        val requests = server.requestCount

        val manager2 = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
        val row2 = requireNotNull(metadata.getAttachmentByKey("KEY00004"))
        assertNotNull(manager2.resolveExistingCachedFile("KEY00004", row2))

        prefs.zoteroUserId = "222"
        assertNull(manager2.resolveExistingCachedFile("KEY00004", row2))
        assertEquals(requests, server.requestCount)
    }
}
