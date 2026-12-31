package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * The orphan `.part` sweep only deletes regular stale files inside the cache root: a symbolic
 * link that looks old enough is skipped and neither the link nor its target is removed.
 */
class OneDriveOrphanPartSymlinkTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings)
    }

    private fun newManager(): OneDriveFileManager =
        OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = FakeAttachmentCacheMetadataStore(),
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            strings = strings
        )

    @Test
    fun sweepNeverDeletesSymlinkedPartFilesOrTheirTargets() = runBlocking {
        val now = 1_700_000_000_000L
        val oldMillis = now - 12 * 60 * 60 * 1000L
        val manager = newManager().apply { clock = { now } }

        val keyDir = File(cacheDir, "KEY00001").apply { mkdirs() }
        val outsideDir = tempFolder.newFolder("outside")
        val targetBytes = "%PDF-1.7 outside the cache".toByteArray()
        val target = File(outsideDir, "Secret.pdf").apply { writeBytes(targetBytes) }
        val link = File(keyDir, "Paper.pdf.deadbeef.part")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        assertTrue("the link target mtime must be settable", target.setLastModified(oldMillis))

        assertTrue("the staged entry must be a symbolic link", Files.isSymbolicLink(link.toPath()))
        assertTrue(
            "the link must look old enough to be an orphan so the guard is exercised",
            now - link.lastModified() >= ORPHAN_PART_MIN_AGE_MS
        )

        val controlDir = File(cacheDir, "KEY00002").apply { mkdirs() }
        val control = File(controlDir, "Paper.pdf.1a2b3c4d.part")
            .apply { writeBytes("%PDF-1.7 interrupted download".toByteArray()) }
        assertTrue("the control part mtime must be settable", control.setLastModified(oldMillis))

        val deleted = manager.sweepOrphanPartFiles()

        assertEquals("only the plain old .part file may be swept", 1, deleted)
        assertTrue("the symbolic link itself must survive", Files.isSymbolicLink(link.toPath()))
        assertTrue("the link target must survive", target.exists())
        assertArrayEquals("the link target bytes must be untouched", targetBytes, target.readBytes())
        assertFalse("the ordinary old .part file must be deleted", control.exists())
    }
}
