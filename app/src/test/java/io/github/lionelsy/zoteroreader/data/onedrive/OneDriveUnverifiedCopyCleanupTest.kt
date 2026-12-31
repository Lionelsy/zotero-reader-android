package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearIncompleteException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * The "still open" copies staged outside `files/pdf_cache/` are wiped together with the cache,
 * including when listing or deleting fails, and a symlinked root is never followed or deleted.
 */
class OneDriveUnverifiedCopyCleanupTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var unverifiedDir: File
    private lateinit var manager: OneDriveFileManager

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        unverifiedDir = tempFolder.newFolder("unverified_local_copies")
        manager = newManager(unverifiedDir)
    }

    private fun newManager(unverifiedCopyDir: File): OneDriveFileManager =
        OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = FakeAttachmentCacheMetadataStore(),
            prefs = AppPreferences.createForTesting(strings = strings),
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            strings = strings,
            unverifiedCopyDirOverride = unverifiedCopyDir
        )

    private suspend fun stageCopy(key: String, filename: String) {
        val result = manager.stageUnverifiedLocalCopy(key, filename, isPdf = true) {
            ByteArrayInputStream("%PDF-1.7 still open local copy".toByteArray())
        }
        assertTrue("staging $filename must succeed: ${result.exceptionOrNull()}", result.isSuccess)
    }

    @Test
    fun listerFailureReportsEnumerationFailureAndClearThrowsIncomplete() = runBlocking {
        stageCopy("KEY00001", "Paper.pdf")
        stageCopy("KEY00002", "Other.pdf")
        val paper = File(File(unverifiedDir, "KEY00001"), "Paper.pdf")
        val other = File(File(unverifiedDir, "KEY00002"), "Other.pdf")
        assertTrue("both staged copies must exist before the clear", paper.exists() && other.exists())

        manager.unverifiedCopyLister = { throw IOException("list failed") }

        val report = manager.clearUnverifiedLocalCopiesWithReport()

        assertFalse("a failed listing must not be reported as complete", report.isComplete)
        assertEquals("the failed listing is an enumeration failure", 1, report.enumerationFailureCount)
        assertEquals("no deletion was attempted", 0, report.failedDeletionCount)
        assertEquals("nothing may be counted as deleted", 0, report.deletedFileCount)
        assertTrue("a failed listing must leave the first copy in place", paper.exists())
        assertTrue("a failed listing must leave the second copy in place", other.exists())

        val exception = assertThrows(PdfCacheClearIncompleteException::class.java) {
            runBlocking { manager.clearUnverifiedLocalCopies() }
        }
        assertEquals("the exception must carry the same incomplete report", report, exception.report)
    }

    @Test
    fun deleterFailureReportsIncompleteAndKeepsSurvivors() = runBlocking {
        stageCopy("KEY00001", "Paper.pdf")
        stageCopy("KEY00002", "Other.pdf")
        val paper = File(File(unverifiedDir, "KEY00001"), "Paper.pdf")
        val other = File(File(unverifiedDir, "KEY00002"), "Other.pdf")
        assertTrue("both staged copies must exist before the clear", paper.exists() && other.exists())

        manager.unverifiedCopyDeleter = { file -> if (file.name == "Paper.pdf") false else file.delete() }

        val report = manager.clearUnverifiedLocalCopiesWithReport()

        assertFalse("a refused deletion must not be reported as complete", report.isComplete)
        assertTrue("the refused deletion must be counted", report.failedDeletionCount >= 1)
        assertEquals("the other copy is still deleted", 1, report.deletedFileCount)
        assertFalse("the deletable copy must be gone", other.exists())
        assertTrue("the survivor must stay on disk", paper.exists())

        assertThrows(PdfCacheClearIncompleteException::class.java) {
            runBlocking { manager.clearUnverifiedLocalCopies() }
        }
        assertTrue("the survivor must still be on disk after the throwing clear", paper.exists())
    }

    @Test
    fun symlinkedRootIsNeverFollowedOrDeleted() = runBlocking {
        val realDir = tempFolder.newFolder("real_copies")
        val keptBytes = "%PDF-1.7 kept local copy".toByteArray()
        val kept = File(realDir, "kept.pdf").apply { writeBytes(keptBytes) }
        val link = File(tempFolder.root, "unverified_link")
        Files.createSymbolicLink(link.toPath(), realDir.toPath())
        val symlinkManager = newManager(link)

        val report = symlinkManager.clearUnverifiedLocalCopiesWithReport()

        assertTrue("leaving a symlinked root untouched is a complete clear", report.isComplete)
        assertEquals("nothing inside the symlinked root may be deleted", 0, report.deletedFileCount)
        assertTrue("the root must remain a symbolic link", Files.isSymbolicLink(link.toPath()))
        assertTrue("the target directory must stay", realDir.isDirectory)
        assertTrue("the target file must stay", kept.exists())
        assertArrayEquals("the target bytes must be untouched", keptBytes, kept.readBytes())
        assertEquals("the legacy clear also reports zero deleted files", 0, symlinkManager.clearUnverifiedLocalCopies())
    }
}
