package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * Behaviour guard for a cache resolution whose targeted invalidation suspends while the stored row
 * changes identity. The invalidated wrong-name copy is cleared exactly once, and the resolution
 * must report [CachedResolution.Miss] instead of reusing the correctly named copy under the
 * changed identity.
 */
class OneDriveCacheResolutionInvalidationTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val bytesGood = "%PDF-1.7 the good cached copy".toByteArray()
    private val bytesOther = "%PDF-1.7 some other bytes".toByteArray()

    private class MutatingClearStore(
        private val backing: FakeAttachmentCacheMetadataStore,
        private val mutate: (AttachmentEntity) -> AttachmentEntity
    ) : AttachmentCacheMetadataStore by backing {
        var clears: Int = 0
            private set

        override suspend fun clearAttachmentCache(attachmentKey: String) {
            clears++
            backing.attachments[attachmentKey] = mutate(backing.attachments.getValue(attachmentKey))
            backing.clearAttachmentCache(attachmentKey)
        }
    }

    private class Case(
        val row: AttachmentEntity,
        val paperFile: File,
        val staleFile: File,
        val store: MutatingClearStore,
        val manager: OneDriveFileManager
    )

    private fun prepareCase(
        folderName: String,
        mutate: (AttachmentEntity) -> AttachmentEntity
    ): Case {
        val cacheDir = tempFolder.newFolder(folderName)
        val keyDir = File(cacheDir, KEY).apply { mkdirs() }
        val paperFile = File(keyDir, "Paper.pdf").apply { writeBytes(bytesGood) }
        val staleFile = File(keyDir, "Stale.pdf").apply { writeBytes(bytesOther) }
        val md5Good = OneDriveFileManager.computeFileMd5Hex(paperFile)
        val row = AttachmentEntity(
            key = KEY,
            parentItemKey = "ITEM0001",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = md5Good,
            localCachePath = staleFile.absolutePath,
            remoteETag = "\"etag-1\""
        )
        val backing = FakeAttachmentCacheMetadataStore().apply { putAttachment(row) }
        val store = MutatingClearStore(backing, mutate)
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = store,
            prefs = AppPreferences.createForTesting(strings = strings),
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            strings = strings
        )
        return Case(row, paperFile, staleFile, store, manager)
    }

    private suspend fun assertMissAfterInvalidation(
        folderName: String,
        mutate: (AttachmentEntity) -> AttachmentEntity
    ) {
        val case = prepareCase(folderName, mutate)
        val result = case.manager.resolveCachedResolution(KEY, case.row)
        assertEquals(CachedResolution.Miss, result)
        assertEquals("the invalidated row must be cleared exactly once", 1, case.store.clears)
        assertFalse("the wrong-name stale copy must be deleted", case.staleFile.exists())
        assertTrue("the correctly named copy must stay untouched", case.paperFile.exists())
    }

    @Test
    fun versionChangeDuringInvalidationReturnsMiss() = runBlocking {
        assertMissAfterInvalidation("pdf_cache_version") { row ->
            row.copy(version = row.version + 1)
        }
    }

    @Test
    fun filenameOrMd5ChangeDuringInvalidationReturnsMiss() = runBlocking {
        val md5Other = md5Hex(bytesOther)
        val mutations: List<Pair<String, (AttachmentEntity) -> AttachmentEntity>> = listOf(
            "pdf_cache_filename" to { row -> row.copy(filename = "Renamed.pdf") },
            "pdf_cache_md5" to { row -> row.copy(md5 = md5Other) },
            "pdf_cache_filename_same_version" to { row ->
                row.copy(filename = "Renamed.pdf", version = row.version)
            }
        )
        mutations.forEach { (folderName, mutate) ->
            assertMissAfterInvalidation(folderName, mutate)
        }
    }

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private companion object {
        const val KEY = "RESOLV01"
    }
}
