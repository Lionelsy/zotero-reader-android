package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * The default [SafMirrorDocumentAccess] on a plain JVM: availability follows the tree override,
 * selection and opening run through that override, and without a context or override selection
 * returns null while opening fails with an I/O error.
 */
class OneDriveDefaultSafMirrorDocumentAccessTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var manager: OneDriveFileManager
    private lateinit var tree: CountingSafTreeQuery

    private val key = "KEY00001"

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        tree = CountingSafTreeQuery()
        manager = newManager()
    }

    private fun newManager(): OneDriveFileManager =
        OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = FakeAttachmentCacheMetadataStore(),
            prefs = safTestPreferences(strings),
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            strings = strings
        )

    @Test
    fun defaultAccessAvailabilityFollowsTreeOverride() {
        assertFalse(
            "without a context or a tree override the default SAF access is unavailable",
            manager.safDocumentAccess.isAvailable
        )
        manager.safTreeQueryOverride = tree
        assertTrue(
            "a tree override makes the default SAF access available",
            manager.safDocumentAccess.isAvailable
        )
        manager.safTreeQueryOverride = null
        assertFalse(
            "clearing the tree override makes the default SAF access unavailable again",
            manager.safDocumentAccess.isAvailable
        )
    }

    @Test
    fun defaultAccessSelectsAndOpensThroughTreeOverride() = runBlocking {
        val bytes = "%PDF-1.7 SAF mirror document".toByteArray()
        tree.seedKeyDir(SAF_TEST_TREE_URI, key, "dir-$key")
        tree.seedDocument(
            SAF_TEST_TREE_URI,
            "dir-$key",
            "doc-1",
            filename = "Paper.pdf",
            bytes = bytes
        )
        manager.safTreeQueryOverride = tree

        val selected = manager.safDocumentAccess.selectDocument(key, pdfAttachment(key), SAF_TEST_TREE_URI, null)

        assertNotNull("the seeded document must be selected", selected)
        val doc = selected!!
        assertEquals("doc-1", doc.docId)
        assertEquals("Paper.pdf", doc.displayName)
        assertEquals(bytes.size.toLong(), doc.sizeBytes)
        val opened = manager.safDocumentAccess.openStream(SAF_TEST_TREE_URI, doc).use { it.readBytes() }
        assertArrayEquals("the document bytes must round-trip through the tree override", bytes, opened)
        assertTrue(
            "opening must go through the tree override",
            tree.openCalls.contains(SAF_TEST_TREE_URI to "doc-1")
        )
        assertTrue(
            "selection must query the mirrored key directory through the tree override",
            tree.keyDirCalls.isNotEmpty()
        )
    }

    @Test
    fun withoutOverrideOrContextSelectReturnsNullAndOpenThrows() = runBlocking {
        val fresh = newManager()
        val attachment = pdfAttachment(key)
        val doc = SafMirrorDocument("doc-1", "Paper.pdf", 59L, SAF_TEST_LAST_MODIFIED)

        assertNull(
            "without a context or a tree override there is no SAF document to select",
            fresh.safDocumentAccess.selectDocument(key, attachment, SAF_TEST_TREE_URI, null)
        )
        assertEquals(
            "revalidation without a tree query keeps the caller's document",
            doc,
            fresh.safDocumentAccess.revalidateDocument(key, attachment, SAF_TEST_TREE_URI, doc, null)
        )
        val failure = assertThrows(IOException::class.java) {
            fresh.safDocumentAccess.openStream(SAF_TEST_TREE_URI, doc)
        }
        assertNotNull("opening without a tree query must fail with an I/O error", failure)
    }
}
