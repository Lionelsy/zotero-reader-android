package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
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

    private fun observingStream(
        bytes: ByteArray,
        chunkSize: Int,
        onBeforeRead: () -> Unit = {}
    ): InputStream = object : InputStream() {
        private val source = ByteArrayInputStream(bytes)
        override fun read(): Int = source.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            onBeforeRead()
            if (source.available() == 0) return -1
            val count = minOf(len, chunkSize, source.available())
            return source.read(b, off, count)
        }
    }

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

    @Test
    fun stageMirrorCopy_publishesLocalCopyProgressForKnownTotalAndEndsCached() = runBlocking {
        manager.progressStateIntervalMs = 0L
        val key = "KEY00001"
        val bytes = ByteArray(48 * 1024) { 'A'.code.toByte() }
        val target = File(keyDir, "Paper.pdf")
        var stateInOpen: DownloadState? = null
        val observed = mutableListOf<DownloadState?>()

        val outcome = stage(
            stream = {
                stateInOpen = manager.downloadStates.value[key]
                observingStream(bytes, 16 * 1024) { observed += manager.downloadStates.value[key] }
            },
            target = target,
            announcedBytes = bytes.size.toLong(),
            expectedMd5 = null,
            hasExistingCopy = false
        )

        assertEquals(MirrorStageOutcome.REPLACED, outcome)
        assertArrayEquals(bytes, target.readBytes())
        val initial = stateInOpen as? DownloadState.Downloading
        assertNotNull("the SAF copy must publish Downloading before opening the stream", initial)
        assertTrue("the copy progress must be marked as a local copy", initial!!.isLocalCopy)
        assertEquals(bytes.size.toLong(), initial.totalBytes)
        assertEquals(0L, initial.bytesRead)
        assertEquals(0f, initial.progress!!, 0f)
        val downloads = observed.filterIsInstance<DownloadState.Downloading>()
        assertEquals(
            "known-total local copies publish each chunk when the throttle window is open",
            listOf(0L, 16_384L, 32_768L, 49_152L),
            downloads.map { it.bytesRead }
        )
        assertTrue(downloads.all { it.isLocalCopy && it.totalBytes == bytes.size.toLong() })
        val finalState = manager.downloadStates.value[key]
        assertTrue("success must converge to Cached, got $finalState", finalState is DownloadState.Cached)
        assertEquals(target.absolutePath, (finalState as DownloadState.Cached).localFile.absolutePath)
    }

    @Test
    fun stageMirrorCopy_throttlesLocalCopyProgressInsideWindowButKeepsCompletionMilestone() = runBlocking {
        manager.progressStateIntervalMs = 60_000L
        val key = "KEY00001"
        val bytes = ByteArray(48 * 1024) { 'B'.code.toByte() }
        val target = File(keyDir, "Paper.pdf")
        var stateInOpen: DownloadState? = null
        val observed = mutableListOf<DownloadState?>()

        val outcome = stage(
            stream = {
                stateInOpen = manager.downloadStates.value[key]
                observingStream(bytes, 16 * 1024) { observed += manager.downloadStates.value[key] }
            },
            target = target,
            announcedBytes = bytes.size.toLong(),
            expectedMd5 = null,
            hasExistingCopy = false
        )

        assertEquals(MirrorStageOutcome.REPLACED, outcome)
        val initial = stateInOpen as? DownloadState.Downloading
        assertNotNull(initial)
        assertTrue(initial!!.isLocalCopy)
        assertEquals(0L, initial.bytesRead)
        val downloads = observed.filterIsInstance<DownloadState.Downloading>()
        assertEquals("every read must observe a local-copy progress state", 4, downloads.size)
        assertEquals(0L, downloads.first().bytesRead)
        assertEquals(
            "100% milestone is never merged away",
            bytes.size.toLong(),
            downloads.last().bytesRead
        )
        val values = downloads.map { it.bytesRead }
        assertTrue(
            "intermediate chunks inside the throttle window must be merged, got $values",
            values.distinct().size < 4
        )
        assertTrue(
            "at most one intermediate value may be published inside one window, got $values",
            values.filter { it in 1 until bytes.size.toLong() }.distinct().size <= 1
        )
        assertTrue(downloads.all { it.isLocalCopy && it.totalBytes == bytes.size.toLong() })
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
    }

    @Test
    fun stageMirrorCopy_publishesUnknownTotalLocalCopyProgressWithIndeterminateFraction() = runBlocking {
        manager.progressStateIntervalMs = 0L
        val key = "KEY00001"
        val bytes = ByteArray(48 * 1024) { 'C'.code.toByte() }
        val target = File(keyDir, "Paper.pdf")
        var stateInOpen: DownloadState? = null
        val observed = mutableListOf<DownloadState?>()

        val outcome = stage(
            stream = {
                stateInOpen = manager.downloadStates.value[key]
                observingStream(bytes, 16 * 1024) { observed += manager.downloadStates.value[key] }
            },
            target = target,
            announcedBytes = 0L,
            expectedMd5 = null,
            hasExistingCopy = false
        )

        assertEquals(MirrorStageOutcome.REPLACED, outcome)
        val initial = stateInOpen as? DownloadState.Downloading
        assertNotNull(initial)
        assertTrue(initial!!.isLocalCopy)
        assertEquals("unknown total is encoded as -1", -1L, initial.totalBytes)
        assertNull("unknown total has no determinate fraction", initial.progress)
        val downloads = observed.filterIsInstance<DownloadState.Downloading>()
        assertEquals(listOf(0L, 16_384L, 32_768L, 49_152L), downloads.map { it.bytesRead })
        assertTrue(downloads.all { it.isLocalCopy && it.totalBytes == -1L && it.progress == null })
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
    }

    @Test
    fun stageMirrorCopy_failedReadPublishesProgressAndConvergesToIdle() = runBlocking {
        manager.progressStateIntervalMs = 0L
        val key = "KEY00001"
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(repaired) }
        val chunk = ByteArray(16 * 1024) { 'D'.code.toByte() }
        var stateInOpen: DownloadState? = null
        val observed = mutableListOf<DownloadState?>()
        var reads = 0

        val outcome = stage(
            stream = {
                stateInOpen = manager.downloadStates.value[key]
                object : InputStream() {
                    private val first = ByteArrayInputStream(chunk)
                    override fun read(): Int = first.read()
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        observed += manager.downloadStates.value[key]
                        reads++
                        if (reads > 1) throw IOException("provider is gone")
                        return first.read(b, off, minOf(len, chunk.size))
                    }
                }
            },
            target = target,
            announcedBytes = 64L * 1024L,
            expectedMd5 = null,
            hasExistingCopy = true
        )

        assertEquals(MirrorStageOutcome.COPY_FAILED, outcome)
        assertArrayEquals(repaired, target.readBytes())
        assertEquals(listOf("Paper.pdf"), keyDirEntries())
        val initial = stateInOpen as? DownloadState.Downloading
        assertNotNull(initial)
        assertTrue(initial!!.isLocalCopy)
        assertTrue(
            "progress must have been published before the read failed",
            observed.any { it is DownloadState.Downloading }
        )
        assertNull("failure must converge to Idle", manager.downloadStates.value[key])
    }

    @Test
    fun stageMirrorCopy_checksumMismatchPublishesProgressAndConvergesToIdle() = runBlocking {
        manager.progressStateIntervalMs = 0L
        val key = "KEY00001"
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(repaired) }
        var stateInOpen: DownloadState? = null

        val outcome = stage(
            stream = {
                stateInOpen = manager.downloadStates.value[key]
                observingStream(stale, 8) {}
            },
            target = target,
            announcedBytes = stale.size.toLong(),
            expectedMd5 = md5Of(repaired),
            hasExistingCopy = true
        )

        assertEquals(MirrorStageOutcome.CHECKSUM_MISMATCH, outcome)
        assertArrayEquals(repaired, target.readBytes())
        assertEquals(listOf("Paper.pdf"), keyDirEntries())
        val initial = stateInOpen as? DownloadState.Downloading
        assertNotNull(initial)
        assertTrue(initial!!.isLocalCopy)
        assertEquals(stale.size.toLong(), initial.totalBytes)
        assertNull("checksum mismatch must converge to Idle", manager.downloadStates.value[key])
    }

    @Test
    fun stageMirrorCopy_keptExistingCopyPublishesProgressAndConvergesToIdle() = runBlocking {
        manager.progressStateIntervalMs = 0L
        val key = "KEY00001"
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(repaired) }
        val announcedBytes = repaired.size.toLong() + 10_000L
        var stateInOpen: DownloadState? = null

        val outcome = stage(
            stream = {
                stateInOpen = manager.downloadStates.value[key]
                observingStream(stale, 8) {}
            },
            target = target,
            announcedBytes = announcedBytes,
            expectedMd5 = null,
            hasExistingCopy = true
        )

        assertEquals(MirrorStageOutcome.KEPT_EXISTING_COPY, outcome)
        assertArrayEquals(repaired, target.readBytes())
        assertEquals(listOf("Paper.pdf"), keyDirEntries())
        val initial = stateInOpen as? DownloadState.Downloading
        assertNotNull(initial)
        assertTrue(initial!!.isLocalCopy)
        assertEquals(announcedBytes, initial.totalBytes)
        assertNull("a kept existing copy must converge to Idle", manager.downloadStates.value[key])
    }

    @Test
    fun stageMirrorCopy_exceptionBeforeReadingPublishesProgressAndConvergesToIdle() = runBlocking {
        manager.progressStateIntervalMs = 0L
        val key = "KEY00001"
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(repaired) }
        var stateInOpen: DownloadState? = null

        val outcome = stage(
            stream = {
                stateInOpen = manager.downloadStates.value[key]
                throw IOException("provider is gone")
            },
            target = target,
            announcedBytes = repaired.size.toLong(),
            expectedMd5 = null,
            hasExistingCopy = true
        )

        assertEquals(MirrorStageOutcome.COPY_FAILED, outcome)
        assertArrayEquals(repaired, target.readBytes())
        assertEquals(listOf("Paper.pdf"), keyDirEntries())
        val initial = stateInOpen as? DownloadState.Downloading
        assertNotNull(initial)
        assertTrue(initial!!.isLocalCopy)
        assertEquals(repaired.size.toLong(), initial.totalBytes)
        assertNull("an exception must converge to Idle", manager.downloadStates.value[key])
    }

    @Test
    fun stageMirrorCopy_withoutOwnerJob_cancelActiveDownloadAbortsAndCleansPart() = runBlocking {
        manager.progressStateIntervalMs = 0L
        val key = "KEY00001"
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(repaired) }
        val bytes = ByteArray(64 * 1024) { 'E'.code.toByte() }
        var cancelResult: Boolean? = null
        var stateAtFirstRead: DownloadState? = null

        var thrown: Throwable? = null
        var outcome: MirrorStageOutcome? = null
        try {
            outcome = stage(
                stream = {
                    observingStream(bytes, 16 * 1024) {
                        if (cancelResult == null) {
                            stateAtFirstRead = manager.downloadStates.value[key]
                            cancelResult = manager.cancelActiveDownload(key)
                        }
                    }
                },
                target = target,
                announcedBytes = bytes.size.toLong(),
                expectedMd5 = null,
                hasExistingCopy = true
            )
        } catch (t: Throwable) {
            thrown = t
        }

        assertTrue(
            "cancelActiveDownload must find the staging handle without an ownerJob",
            cancelResult == true
        )
        assertTrue(
            "the copy must end with DownloadCancelledException, got outcome=$outcome thrown=$thrown",
            thrown is DownloadCancelledException
        )
        assertArrayEquals("the existing target stays untouched", repaired, target.readBytes())
        assertEquals("the cancelled .part must be cleaned up", listOf("Paper.pdf"), keyDirEntries())
        assertNull("cancelling must converge to Idle", manager.downloadStates.value[key])
        val firstState = stateAtFirstRead as? DownloadState.Downloading
        assertNotNull("local-copy progress must be published before cancellation", firstState)
        assertTrue(firstState!!.isLocalCopy)
    }
}
