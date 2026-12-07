package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

/**
 * The reader's "仍打开" answer to a local copy that contradicts Zotero's checksum.
 *
 * The SAF `ContentResolver` only exists on a device, so the selection half stays in
 * `SafMirrorStagingContractTest`'s territory; this class drives the half that can run for real:
 * a fake document stream (the same seam `SafMirrorStagingTest` uses for `stageMirrorCopy`) and
 * real temporary directories. It pins what "still open" must and must not create:
 *
 *  - the copy lands under the temporary directory, never in `files/pdf_cache/`;
 *  - no attachment row gains a cache path or eTag, and no LRU query runs;
 *  - every call re-copies the document, so an old "仍打开" copy cannot outlive a changed file;
 *  - a directly readable local folder hands back its own file, with no copy at all.
 */
class UnverifiedLocalCopyTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var unverifiedDir: File
    private lateinit var metadataStore: FakeAttachmentCacheMetadataStore
    private lateinit var prefs: AppPreferences
    private lateinit var manager: OneDriveFileManager

    private val localBytes = "%PDF-1.7 the file the local folder really holds".toByteArray()
    private val cachedBytes = "%PDF-1.7 the verified app-private copy".toByteArray()

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        unverifiedDir = tempFolder.newFolder("unverified_local_copies")
        metadataStore = FakeAttachmentCacheMetadataStore()
        prefs = AppPreferences.createForTesting(strings = strings)
        manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            strings = strings,
            unverifiedCopyDirOverride = unverifiedDir
        )
    }

    private fun attachment(
        key: String = KEY,
        filename: String = "Paper.pdf",
        localCachePath: String? = null,
        remoteETag: String? = null
    ) = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM0001",
        filename = filename,
        contentType = "application/pdf",
        md5 = "0123456789abcdef0123456789abcdef",
        localCachePath = localCachePath,
        remoteETag = remoteETag,
        cachedSizeBytes = if (localCachePath != null) cachedBytes.size.toLong() else 0L,
        lastOpenedAt = 1_700_000_000_000L
    )

    /** Every file under [root], relative to it, so "no new file" is comparable as a whole. */
    private fun snapshot(root: File): List<String> =
        root.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .sorted()
            .toList()

    private fun keyDir(): File = File(unverifiedDir, KEY)

    @Test
    fun aDirectlyReadableLocalFileIsHandedBackItselfWithoutACopy() = runBlocking {
        val mirrorRoot = tempFolder.newFolder("mirror")
        val keyDir = File(mirrorRoot, KEY).apply { mkdirs() }
        val localFile = File(keyDir, "Paper.pdf").apply { writeBytes(localBytes) }
        prefs.localStorageMirrorPath = mirrorRoot.absolutePath

        val result = manager.openUnverifiedLocalCopy(attachment())

        val file = result.getOrNull()
        assertNotNull("the directly readable local file must open", file)
        assertEquals(
            "a plain filesystem mirror is read where it is, not copied",
            localFile.canonicalPath,
            file!!.canonicalPath
        )
        assertArrayEquals(localBytes, file.readBytes())
        assertTrue("no temporary copy may be created", snapshot(unverifiedDir).isEmpty())
        assertTrue("pdf_cache must not gain a file", snapshot(cacheDir).isEmpty())
        assertTrue("the attachment table must not be written", metadataStore.attachments.isEmpty())
    }

    @Test
    fun stillOpenCopiesOutsidePdfCacheAndWritesNoCacheMetadata() = runBlocking {
        val cachedCopy = File(File(cacheDir, KEY).apply { mkdirs() }, "Paper.pdf")
            .apply { writeBytes(cachedBytes) }
        metadataStore.putAttachment(
            attachment(localCachePath = cachedCopy.absolutePath, remoteETag = "saf:1700000000000:1234")
        )
        val storedRow = metadataStore.attachments.getValue(KEY)
        val cacheBefore = snapshot(cacheDir)

        val result = manager.stageUnverifiedLocalCopy(
            safeKey = KEY,
            filename = "Paper.pdf",
            isPdf = true,
            openStream = { ByteArrayInputStream(localBytes) }
        )

        val staged = result.getOrNull()
        assertNotNull("the local document must be copied for the reader", staged)
        assertTrue(
            "the copy must live under the temporary directory, not pdf_cache",
            staged!!.canonicalPath.startsWith(unverifiedDir.canonicalPath + File.separator)
        )
        assertArrayEquals("the reader gets the local bytes, not the cached ones", localBytes, staged.readBytes())
        assertEquals(
            "pdf_cache keeps exactly the files it had",
            cacheBefore,
            snapshot(cacheDir)
        )
        assertArrayEquals("an existing cached file is never overwritten", cachedBytes, cachedCopy.readBytes())
        assertEquals(
            "no cache path/eTag/size/open time may be written",
            storedRow,
            metadataStore.attachments.getValue(KEY)
        )
        assertTrue("no cache eviction/LRU query may run", metadataStore.lruQueryCount == 0)
        assertTrue("no item attachment flags need refreshing", metadataStore.refreshedItemKeys.isEmpty())
        assertEquals(
            "the key directory holds the copy and no .part leftover",
            listOf("Paper.pdf"),
            keyDir().listFiles().orEmpty().map { it.name }.sorted()
        )
    }

    @Test
    fun everyStillOpenRecopiesTheDocumentSoAChangedFileIsNotServedStale() = runBlocking {
        val first = "%PDF-1.7 first attempt".toByteArray()
        val second = "%PDF-1.7 the user replaced the file".toByteArray()

        val firstResult = manager.stageUnverifiedLocalCopy(KEY, "Paper.pdf", isPdf = true) {
            ByteArrayInputStream(first)
        }
        assertArrayEquals(first, firstResult.getOrThrow().readBytes())
        val secondResult = manager.stageUnverifiedLocalCopy(KEY, "Paper.pdf", isPdf = true) {
            ByteArrayInputStream(second)
        }

        assertArrayEquals(
            "the next open must re-copy instead of reusing the previous 'still open' file",
            second,
            secondResult.getOrThrow().readBytes()
        )
        assertEquals(
            "the replacement is atomic: one final file and no .part",
            listOf("Paper.pdf"),
            keyDir().listFiles().orEmpty().map { it.name }.sorted()
        )
    }

    @Test
    fun anEmptyOrFailingDocumentNeverHandsAFileToTheReader() = runBlocking {
        val empty = manager.stageUnverifiedLocalCopy(KEY, "Paper.pdf", isPdf = true) {
            ByteArrayInputStream(ByteArray(0))
        }
        assertTrue("an empty local file cannot be opened", empty.isFailure)

        val failing = manager.stageUnverifiedLocalCopy(KEY, "Paper.pdf", isPdf = true) {
            throw java.io.IOException("provider read failed")
        }
        assertTrue("a failing provider read is a failure, not a partial file", failing.isFailure)

        assertFalse("nothing may be left behind", keyDir().exists() && keyDir().listFiles().orEmpty().isNotEmpty())
    }

    @Test
    fun clearUnverifiedLocalCopiesDeletesEveryTemporaryCopyAndLeavesTheCacheAlone() = runBlocking {
        val cached = File(File(cacheDir, KEY).apply { mkdirs() }, "Paper.pdf")
            .apply { writeBytes(cachedBytes) }
        manager.stageUnverifiedLocalCopy(KEY, "Paper.pdf", isPdf = true) {
            ByteArrayInputStream(localBytes)
        }
        manager.stageUnverifiedLocalCopy("KEY00002", "Other.pdf", isPdf = true) {
            ByteArrayInputStream(localBytes)
        }

        val deleted = manager.clearUnverifiedLocalCopies()

        assertEquals("both temporary copies are counted", 2, deleted)
        assertTrue("no 仍打开 copy may survive the wipe", snapshot(unverifiedDir).isEmpty())
        assertFalse(unverifiedDir.exists())
        assertTrue("files/pdf_cache is the cache wipe's business, not this hook's", cached.exists())
        assertArrayEquals(cachedBytes, cached.readBytes())
    }

    private companion object {
        const val KEY = "KEY00001"
    }
}
