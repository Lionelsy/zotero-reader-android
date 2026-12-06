package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Quality backlog onedrive-2, folder-only half. A local-only prefetch also stages SAF documents
 * through `resolveSafMirrorFile`, whose post-commit LRU pass runs inside the prefetch loop. It used
 * to protect only the key it had just written, so a batch that filled the cache could delete the
 * PDF the reader was showing before the batch's final bounded pass ran.
 *
 * The SAF `ContentResolver` cannot run on the plain JVM, so this class pins the two halves
 * separately: the cache manager forwards the reader's key to the local-only entry (executed here
 * with a recording double), and the file manager forwards the received set into the SAF staging
 * path (source contract, like `SafMirrorStagingContractTest`).
 */
class LocalOnlyPrefetchProtectionTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * Records what `PdfCacheManager` passes to the folder-only entry. Both OneDrive-capable entries
     * fail the test if they are reached: a folder-only batch must never ask for a download.
     */
    private class RecordingLocalMirrorResolver(
        private val cacheDir: File
    ) : OneDriveFileService, PrefetchFileResolver {
        val localPrefetchCalls = mutableListOf<Pair<String, Set<String>>>()

        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            error("a folder-only prefetch must not use ensureCachedAttachment")

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            error("a prefetch never forces a re-download")

        override fun cancelDownload(attachmentKey: String) = Unit

        override suspend fun ensureCachedForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>
        ): Result<File> = error("a folder-only prefetch must not use ensureCachedForPrefetch")

        override suspend fun ensureLocalMirrorForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>
        ): Result<File> {
            localPrefetchCalls.add(attachment.key to protectedAttachmentKeys)
            val file = File(File(cacheDir, attachment.key).apply { mkdirs() }, "Paper.pdf")
            file.writeBytes(ByteArray(PREFETCH_TEST_PDF_BYTES) { 0x25 })
            return Result.success(file)
        }
    }

    @Test
    fun folderOnlyPrefetchHandsTheReaderKeyToTheLocalMirrorEntry() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val resolver = RecordingLocalMirrorResolver(cacheDir)
        val store = FakeAttachmentCacheMetadataStore().apply {
            collectionPdfMap["COL1"] = listOf(
                pdfAttachment("FIRST001"),
                pdfAttachment("SECOND01")
            )
        }
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = store,
            prefs = AppPreferences.createForTesting(strings = strings),
            fileService = resolver,
            strings = strings
        )

        val result = manager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = false,
            protectedAttachmentKey = "READING1",
            localOnly = true,
            onProgress = { _, _ -> }
        )

        assertTrue("the batch itself must succeed: $result", result.isSuccess)
        assertEquals(
            "every folder-only resolution must carry the PDF the reader is showing",
            listOf(
                "FIRST001" to setOf("READING1"),
                "SECOND01" to setOf("READING1")
            ),
            resolver.localPrefetchCalls
        )
    }

    @Test
    fun theLocalMirrorPrefetchPathForwardsTheProtectedKeysIntoTheSafStage() {
        val source = File("src/main/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveFileManager.kt")
        assertTrue("missing source file: ${source.absolutePath}", source.exists())
        val text = source.readText().replace("\r\n", "\n")

        val start = text.indexOf("    private suspend fun resolveLocalMirrorAttachment(")
        val end = text.indexOf("    override suspend fun redownloadAttachment(", start)
        assertTrue("missing resolveLocalMirrorAttachment", start >= 0 && end > start)
        val localPath = text.substring(start, end)

        assertTrue(
            "the SAF staging call must receive the caller's protected keys, not a hardcoded empty set",
            localPath.contains("protectedAttachmentKeys = protectedAttachmentKeys")
        )
        assertFalse(
            "a hardcoded emptySet() here drops the reader's protection inside a folder-only prefetch",
            localPath.contains("protectedAttachmentKeys = emptySet()")
        )

        val interfaceStart = text.indexOf("interface PrefetchFileResolver {")
        val interfaceEnd = text.indexOf("}\n", interfaceStart)
        assertTrue("missing PrefetchFileResolver", interfaceStart >= 0 && interfaceEnd > interfaceStart)
        val interfaceBlock = text.substring(interfaceStart, interfaceEnd)
        assertTrue(
            "the folder-only entry must accept the protected keys like the OneDrive-capable one",
            interfaceBlock.contains("attachment: AttachmentEntity,\n        protectedAttachmentKeys: Set<String>")
        )

        // Passing the set out of resolveLocalMirrorAttachment is not enough: the ordinary-path
        // resolver must hand it to the SAF branch, and the SAF commit's post-commit eviction must
        // use it. Without these two forwards the reader's PDF stays unprotected and the checks
        // above still pass.
        val resolveFileStart = text.indexOf("    private suspend fun resolveLocalMirrorFile(")
        val resolveFileEnd = text.indexOf("    private suspend fun resolveSafMirrorFile(", resolveFileStart)
        assertTrue("missing resolveLocalMirrorFile", resolveFileStart >= 0 && resolveFileEnd > resolveFileStart)
        val resolveFile = text.substring(resolveFileStart, resolveFileEnd)
        assertTrue(
            "resolveLocalMirrorFile must forward the protected keys into resolveSafMirrorFile",
            resolveFile.contains("protectedAttachmentKeys = protectedAttachmentKeys")
        )
        assertFalse(
            "resolveLocalMirrorFile must not drop the protected keys before the SAF branch",
            resolveFile.contains("protectedAttachmentKeys = emptySet()")
        )

        val safStart = resolveFileEnd
        val safEnd = text.indexOf("    internal suspend fun stageMirrorCopy(", safStart)
        assertTrue("missing resolveSafMirrorFile", safStart >= 0 && safEnd > safStart)
        val safPath = text.substring(safStart, safEnd)
        assertTrue(
            "the SAF staging commit must pass the protected keys to its post-commit eviction",
            safPath.contains("additionalProtectedAttachmentKeys = protectedAttachmentKeys")
        )
        assertFalse(
            "the SAF post-commit eviction must not substitute an empty set for the protected keys",
            safPath.contains("additionalProtectedAttachmentKeys = emptySet()")
        )
    }
}
