package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Quality backlog onedrive-3, executed half: the SAF staging decision runs on real files with a
 * fake document stream (the `ContentResolver` itself only exists on a device).
 *
 * The old path copied the local file into a `.part` and moved it over whatever `pdf_cache/<KEY>/`
 * already held, checking only that the copy was non-empty. With a local folder and OneDrive both
 * configured, the copy "重新下载" had just repaired was replaced by the stale or truncated local
 * file again on every ordinary open.
 *
 * Rules, stated once for all cases in this class:
 *
 *  1. A copy that was downloaded from OneDrive is only replaced by a local file that matches
 *     Zotero's checksum; without a checksum the local file can never displace it
 *     (`decideMirrorStage`).
 *  2. With a checksum, only the checksum decides (`judgeStagedMirrorCopy`).
 *  3. Without a checksum, a copy whose length contradicts the provider's announcement only
 *     protects a cached copy that already exists; it is staged when there is nothing to protect.
 *  4. Whatever is refused leaves the existing copy untouched and no `.part` behind
 *     (`stageMirrorCopy`).
 */
class SafMirrorStagingTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var keyDir: File
    private lateinit var manager: OneDriveFileManager

    /** A copy of the document that is exactly as long as the provider announced. */
    private val repaired = "%PDF-1.7 repaired from OneDrive".toByteArray()

    /** An older version of the same paper, as an out-of-date local folder holds it. */
    private val stale = "%PDF-1.7 old version in the local folder".toByteArray()

    private val referenceCounter = AtomicInteger()

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        keyDir = File(cacheDir, "KEY00001").apply { mkdirs() }
        manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = FakeAttachmentCacheMetadataStore(),
            prefs = AppPreferences.createForTesting(strings = strings),
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            strings = strings
        )
    }

    private fun md5Of(bytes: ByteArray): String =
        OneDriveFileManager.computeFileMd5Hex(
            tempFolder.newFile("ref-${referenceCounter.incrementAndGet()}.pdf").apply { writeBytes(bytes) }
        )

    private suspend fun stage(
        stream: () -> InputStream,
        target: File,
        announcedBytes: Long,
        expectedMd5: String?,
        hasExistingCopy: Boolean
    ): MirrorStageOutcome = manager.stageMirrorCopy(
        openStream = stream,
        partFile = File(keyDir, "Paper.pdf.abcdef12.part"),
        targetFile = target,
        announcedBytes = announcedBytes,
        documentLastModified = 1_700_000_000_000L,
        expectedMd5 = expectedMd5,
        hasExistingCopy = hasExistingCopy,
        operation = ActiveOperation("KEY00001"),
        safeKey = "KEY00001"
    )

    private fun keyDirEntries(): List<String> = keyDir.listFiles().orEmpty().map { it.name }.sorted()

    // ---------------------------------------------------------------------------------------
    // decideMirrorStage / isRemoteDownloadStamp
    // ---------------------------------------------------------------------------------------

    @Test
    fun remoteDownloadStampIsAnyRecordedETagExceptASafOne() {
        assertFalse("no recorded eTag means the origin is unknown", isRemoteDownloadStamp(null))
        assertFalse(isRemoteDownloadStamp(""))
        assertFalse(isRemoteDownloadStamp("   "))
        assertFalse(isRemoteDownloadStamp("saf:1700000000000:1234"))
        assertTrue(isRemoteDownloadStamp("\"etag-v1\""))
    }

    @Test
    fun aOneDriveCopyIsNeverDisplacedByALocalFileWithoutAChecksumToCompare() {
        assertEquals(
            "no checksum: the local file can be proven neither equal nor newer",
            MirrorStageDecision.KEEP_EXISTING_COPY,
            decideMirrorStage(expectedMd5 = null, existingCopyIsRemoteDownload = true)
        )
        assertEquals(
            "with a checksum the staged copy can be compared, so it is staged and judged",
            MirrorStageDecision.STAGE_AND_VERIFY,
            decideMirrorStage(expectedMd5 = "0123456789abcdef0123456789abcdef", existingCopyIsRemoteDownload = true)
        )
        assertEquals(
            "a copy staged from the folder itself follows the folder (and so does no copy at all)",
            MirrorStageDecision.STAGE_AND_VERIFY,
            decideMirrorStage(expectedMd5 = null, existingCopyIsRemoteDownload = false)
        )
    }

    // ---------------------------------------------------------------------------------------
    // judgeStagedMirrorCopy
    // ---------------------------------------------------------------------------------------

    @Test
    fun withAChecksumOnlyTheChecksumDecides() {
        val expected = "0123456789abcdef0123456789abcdef"
        val other = "fedcba9876543210fedcba9876543210"

        assertEquals(
            "a matching copy is complete whatever the provider announced",
            MirrorStageOutcome.REPLACED,
            judgeStagedMirrorCopy(400L, 1_000L, expected, expected.uppercase(), hasExistingCopy = true)
        )
        assertEquals(
            "a differing copy is refused even when no cached copy exists",
            MirrorStageOutcome.CHECKSUM_MISMATCH,
            judgeStagedMirrorCopy(400L, 400L, expected, other, hasExistingCopy = false)
        )
        assertEquals(
            "and it never replaces a cached copy",
            MirrorStageOutcome.CHECKSUM_MISMATCH,
            judgeStagedMirrorCopy(400L, 400L, expected, other, hasExistingCopy = true)
        )
        assertEquals(
            "a copy that could not be hashed is not trusted over a cached copy",
            MirrorStageOutcome.KEPT_EXISTING_COPY,
            judgeStagedMirrorCopy(400L, 400L, expected, stagedMd5 = null, hasExistingCopy = true)
        )
        assertEquals(
            "and is not committed when there is nothing to fall back to",
            MirrorStageOutcome.COPY_FAILED,
            judgeStagedMirrorCopy(400L, 400L, expected, stagedMd5 = null, hasExistingCopy = false)
        )
    }

    @Test
    fun withoutAChecksumTheAnnouncedLengthOnlyProtectsAnExistingCopy() {
        assertEquals(
            "same length: staged as before",
            MirrorStageOutcome.REPLACED,
            judgeStagedMirrorCopy(400L, 400L, expectedMd5 = null, stagedMd5 = null, hasExistingCopy = true)
        )
        assertEquals(
            "a different length is no proof of anything, but a cached copy is kept",
            MirrorStageOutcome.KEPT_EXISTING_COPY,
            judgeStagedMirrorCopy(400L, 1_000L, expectedMd5 = null, stagedMd5 = null, hasExistingCopy = true)
        )
        assertEquals(
            "with nothing to protect the copy is staged exactly as before",
            MirrorStageOutcome.REPLACED,
            judgeStagedMirrorCopy(400L, 1_000L, expectedMd5 = null, stagedMd5 = null, hasExistingCopy = false)
        )
        assertEquals(
            "a provider that announces no length cannot contradict the copy",
            MirrorStageOutcome.REPLACED,
            judgeStagedMirrorCopy(400L, 0L, expectedMd5 = null, stagedMd5 = null, hasExistingCopy = true)
        )
    }

    // ---------------------------------------------------------------------------------------
    // stageMirrorCopy on real files
    // ---------------------------------------------------------------------------------------

    @Test
    fun repairedOneDriveCopyIsNotOverwrittenByALocalFileWithAnotherChecksum() = runBlocking {
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(repaired) }

        val outcome = stage(
            stream = { ByteArrayInputStream(stale) },
            target = target,
            announcedBytes = stale.size.toLong(),
            expectedMd5 = md5Of(repaired),
            hasExistingCopy = true
        )

        assertEquals(MirrorStageOutcome.CHECKSUM_MISMATCH, outcome)
        assertArrayEquals("the repaired copy must keep its bytes", repaired, target.readBytes())
        assertEquals("the refused .part must be gone", listOf("Paper.pdf"), keyDirEntries())
    }

    @Test
    fun aShortReadKeepsTheExistingCopyWhenThereIsNoChecksum() = runBlocking {
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(repaired) }

        val outcome = stage(
            stream = { ByteArrayInputStream(stale) },
            target = target,
            announcedBytes = repaired.size.toLong() + 10_000L,
            expectedMd5 = null,
            hasExistingCopy = true
        )

        assertEquals(MirrorStageOutcome.KEPT_EXISTING_COPY, outcome)
        assertArrayEquals(repaired, target.readBytes())
        assertEquals(listOf("Paper.pdf"), keyDirEntries())
    }

    @Test
    fun aMatchingLocalFileReplacesTheCopyAndTakesTheDocumentTimestamp() = runBlocking {
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(repaired) }
        val fresh = "%PDF-1.7 new revision, checksum recorded by Zotero".toByteArray()

        val outcome = stage(
            stream = { ByteArrayInputStream(fresh) },
            target = target,
            announcedBytes = fresh.size.toLong(),
            expectedMd5 = md5Of(fresh),
            hasExistingCopy = true
        )

        assertEquals(MirrorStageOutcome.REPLACED, outcome)
        assertArrayEquals(fresh, target.readBytes())
        assertEquals(1_700_000_000_000L, target.lastModified())
        assertEquals(listOf("Paper.pdf"), keyDirEntries())
    }

    @Test
    fun theChecksumOutranksAWrongAnnouncedLength() = runBlocking {
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(stale) }

        val outcome = stage(
            stream = { ByteArrayInputStream(repaired) },
            target = target,
            announcedBytes = repaired.size.toLong() + 10_000L,
            expectedMd5 = md5Of(repaired),
            hasExistingCopy = true
        )

        assertEquals(MirrorStageOutcome.REPLACED, outcome)
        assertArrayEquals(repaired, target.readBytes())
    }

    @Test
    fun withoutAChecksumAndWithoutACachedCopyTheCopyIsStagedAsBefore() = runBlocking {
        val target = File(keyDir, "Paper.pdf")

        val outcome = stage(
            stream = { ByteArrayInputStream(stale) },
            target = target,
            announcedBytes = stale.size.toLong(),
            expectedMd5 = null,
            hasExistingCopy = false
        )

        assertEquals(MirrorStageOutcome.REPLACED, outcome)
        assertArrayEquals(stale, target.readBytes())
        assertEquals(1_700_000_000_000L, target.lastModified())
    }

    @Test
    fun aFirstCopyWithAnotherChecksumIsNeverStaged() = runBlocking {
        val target = File(keyDir, "Paper.pdf")

        val outcome = stage(
            stream = { ByteArrayInputStream(stale) },
            target = target,
            announcedBytes = stale.size.toLong(),
            expectedMd5 = md5Of(repaired),
            hasExistingCopy = false
        )

        assertEquals(MirrorStageOutcome.CHECKSUM_MISMATCH, outcome)
        assertFalse("a refused copy must not become the cached copy", target.exists())
        assertTrue("nothing may be left in the key directory", keyDirEntries().isEmpty())
    }

    @Test
    fun anUnreadableDocumentStagesNothing() = runBlocking {
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(repaired) }

        val outcome = stage(
            stream = { throw IOException("provider is gone") },
            target = target,
            announcedBytes = repaired.size.toLong(),
            expectedMd5 = null,
            hasExistingCopy = true
        )

        assertEquals(MirrorStageOutcome.COPY_FAILED, outcome)
        assertArrayEquals(repaired, target.readBytes())
        assertEquals(listOf("Paper.pdf"), keyDirEntries())
    }

    @Test
    fun anEmptyDocumentStagesNothing() = runBlocking {
        val target = File(keyDir, "Paper.pdf")

        val outcome = stage(
            stream = { ByteArrayInputStream(ByteArray(0)) },
            target = target,
            announcedBytes = 0L,
            expectedMd5 = null,
            hasExistingCopy = false
        )

        assertEquals(MirrorStageOutcome.COPY_FAILED, outcome)
        assertFalse(target.exists())
        assertTrue(keyDirEntries().isEmpty())
    }

    @Test
    fun mismatchCarriesItsOwnReasonNotTheNotFoundOne() {
        val mismatch = LocalMirrorCopyMismatchException(strings)

        assertEquals(
            strings[R.string.data_onedrive_file_mirror_copy_mismatch_exception],
            mismatch.message
        )
        assertEquals(
            "the prefetch reports the mismatch with its explanation",
            strings[R.string.data_onedrive_file_local_folder_copy_mismatch],
            safeDownloadFailureMessage(mismatch, strings)
        )
        assertFalse(
            "a checksum mismatch must not be reported as a missing file",
            mismatch is LocalMirrorAttachmentMissingException
        )
    }
}
