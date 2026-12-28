package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The invalid-attachment-key early rejection is localized on every public entry point, not only
 * on the cache path: local-only reads, the reader's unverified copy and redownload all report the
 * paired Chinese/English resource instead of the internal validation message.
 */
class OneDriveInvalidKeyEntryPointsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var folderIndex = 0

    private fun languages(): List<Pair<String, AppStrings>> = listOf(
        "chinese" to ResourceFileAppStrings(),
        "english" to EnglishTestStrings()
    )

    private fun newManager(
        strings: AppStrings,
        metadataStore: FakeAttachmentCacheMetadataStore = FakeAttachmentCacheMetadataStore()
    ): OneDriveFileManager {
        val index = folderIndex
        folderIndex += 1
        val cacheDir: File = tempFolder.newFolder("pdf_cache_$index")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        return OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            strings = strings
        )
    }

    @Test
    fun invalidAttachmentKeyIsLocalizedForLocalOnlyUnverifiedCopyAndRedownload() = runBlocking {
        for ((language, strings) in languages()) {
            val expected = strings[R.string.data_onedrive_graph_invalid_attachment_key]
            val attachment = AttachmentEntity(
                key = "../etc",
                parentItemKey = "ITEM0001",
                filename = "Paper.pdf",
                contentType = "application/pdf"
            )

            val localOnlyStore = FakeAttachmentCacheMetadataStore().apply {
                putAttachment(
                    AttachmentEntity(
                        key = "../etc",
                        filename = "Paper.pdf",
                        contentType = "application/pdf"
                    )
                )
            }
            val localOnlyManager = newManager(strings, metadataStore = localOnlyStore)
            val localOnly = localOnlyManager.ensureLocalMirrorAttachment(attachment)
            assertEquals("$language local-only", expected, localOnly.exceptionOrNull()?.message)

            val unverified = localOnlyManager.openUnverifiedLocalCopy(attachment)
            assertEquals("$language unverified copy", expected, unverified.exceptionOrNull()?.message)

            val redownloadStore = FakeAttachmentCacheMetadataStore().apply {
                putAttachment(
                    AttachmentEntity(
                        key = "../etc",
                        filename = "Paper.pdf",
                        contentType = "application/pdf"
                    )
                )
            }
            val redownloadManager = newManager(strings, metadataStore = redownloadStore)
            val redownload = redownloadManager.redownloadAttachment(attachment)
            val failure = redownload.exceptionOrNull()
            assertEquals("$language redownload", expected, failure?.message)
            assertFalse(
                "$language redownload leaked internal text",
                failure?.message.orEmpty().contains("Invalid attachment key")
            )
            val state = redownloadManager.downloadStates.value[attachment.key]
            assertTrue("$language redownload expected Failed, got $state", state is DownloadState.Failed)
            assertEquals(
                "$language redownload Failed state",
                expected,
                (state as DownloadState.Failed).message
            )
        }
    }
}
