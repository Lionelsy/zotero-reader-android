package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.runBlocking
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
import java.security.MessageDigest

/**
 * H1-04 red-existing coverage for the SAF mirror path: staging must refuse a deleted start row
 * before selecting any document, and the commit must refuse a row whose version or filename
 * changed while the copy was being staged, removing the staged target.
 *
 * Only symbols present in the baseline are referenced here.
 */
class HealthSafMirrorIdentityTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var manager: OneDriveFileManager

    private val key = "KEY00001"
    private val freshBytes = "%PDF-1.7 fresh local copy".toByteArray().copyOf(PDF_SIZE)

    @Before
    fun setUp() {
        cacheDir = tempFolder.root.canonicalFile
        metadata = FakeAttachmentCacheMetadataStore()
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = "content://test/tree/root"
        }
        manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            strings = strings
        )
    }

    private fun fakeAccess(
        bytes: ByteArray = freshBytes,
        onOpen: () -> Unit = {},
        onSelect: () -> Unit = {}
    ): SafMirrorDocumentAccess = object : SafMirrorDocumentAccess {
        override suspend fun selectDocument(
            safeKey: String,
            attachment: AttachmentEntity,
            treeUriString: String,
            operation: ActiveOperation?
        ): SafMirrorDocument {
            onSelect()
            return SafMirrorDocument(
                docId = "doc-$safeKey",
                displayName = attachment.filename,
                sizeBytes = bytes.size.toLong(),
                lastModified = 1_700_000_000_000L
            )
        }

        override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream {
            onOpen()
            return ByteArrayInputStream(bytes)
        }
    }

    private fun md5Of(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun seedRow(
        filename: String = "Paper.pdf",
        version: Long = 1L,
        md5: String? = md5Of(freshBytes),
        isDeleted: Boolean = false
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM0001",
        filename = filename,
        contentType = "application/pdf",
        md5 = md5,
        version = version,
        isDeleted = isDeleted
    )

    private fun currentRow(): AttachmentEntity = metadata.attachments.getValue(key)

    private fun assertIdentityFailure(result: Result<File>, expectedReason: String) {
        assertTrue("expected a failure, got ${result.getOrNull()}", result.isFailure)
        val failure = result.exceptionOrNull()
        assertNotNull("expected a failure exception", failure)
        assertFalse("identity rejection must not be a SafeDownloadException", failure is SafeDownloadException)
        val message = failure?.message.orEmpty()
        assertTrue(
            "stable message prefix missing: $message",
            message.startsWith("Attachment publish identity changed: ")
        )
        assertTrue("expected reason $expectedReason in message: $message", message.contains(expectedReason))
    }

    private fun assertNoPartFiles() {
        val leftovers = File(cacheDir, key).listFiles()
            ?.filter { it.name.endsWith(".part", ignoreCase = true) }
            .orEmpty()
        assertTrue("no .part files may remain: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun safStagingRefusesADeletedRowAndWritesNoPointer() = runBlocking {
        val row = seedRow(isDeleted = true)
        metadata.putAttachment(row)
        var selectCalls = 0
        var openCalls = 0
        manager.safDocumentAccess = fakeAccess(
            bytes = freshBytes,
            onOpen = { openCalls++ },
            onSelect = { selectCalls++ }
        )

        val result = manager.ensureLocalMirrorAttachment(row)

        assertIdentityFailure(result, "DELETED")
        assertEquals("selectDocument must not be called for a deleted row", 0, selectCalls)
        assertEquals("openStream must not be called for a deleted row", 0, openCalls)
        assertFalse("the staged target must not exist", File(File(cacheDir, key), "Paper.pdf").exists())
        assertNoPartFiles()
        val after = currentRow()
        assertNull(after.localCachePath)
        assertNull(after.remoteETag)
        assertEquals(0L, after.cachedSizeBytes)
        assertNull("identity rejection must converge to Idle", manager.downloadStates.value[key])
        assertTrue("identity rejection must post no notice", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safStageCommitRefusesAnOldVersionAndRemovesTheStagedTarget() = runBlocking {
        val row = seedRow(version = 1L)
        metadata.putAttachment(row)
        manager.safDocumentAccess = fakeAccess(
            bytes = freshBytes,
            onOpen = { metadata.putAttachment(row.copy(version = 2L)) }
        )

        val result = manager.ensureLocalMirrorForPrefetch(row, emptySet())

        assertIdentityFailure(result, "VERSION_CHANGED")
        assertFalse(
            "the staged target must be removed after the identity rejection",
            File(File(cacheDir, key), "Paper.pdf").exists()
        )
        assertNoPartFiles()
        val after = currentRow()
        assertNull(after.localCachePath)
        assertNull(after.remoteETag)
        assertNull("identity rejection must converge to Idle", manager.downloadStates.value[key])
        assertTrue("identity rejection must post no notice", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safStageCommitRefusesARenameAndKeepsTheNewRowUnpointed() = runBlocking {
        val row = seedRow(filename = "Paper.pdf")
        metadata.putAttachment(row)
        manager.safDocumentAccess = fakeAccess(
            bytes = freshBytes,
            onOpen = { metadata.putAttachment(row.copy(filename = "Renamed.pdf")) }
        )

        val result = manager.ensureLocalMirrorAttachment(row)

        assertIdentityFailure(result, "FILENAME_CHANGED")
        assertFalse(
            "the staged target for the old filename must be removed",
            File(File(cacheDir, key), "Paper.pdf").exists()
        )
        assertNoPartFiles()
        val after = currentRow()
        assertEquals("Renamed.pdf", after.filename)
        assertNull(after.localCachePath)
        assertNull(after.remoteETag)
        assertTrue("identity rejection must post no notice", manager.cacheNotices.value.isEmpty())
        assertNull("identity rejection must converge to Idle", manager.downloadStates.value[key])
    }

    private companion object {
        const val PDF_SIZE = 59
    }
}
