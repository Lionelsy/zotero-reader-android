package io.github.lionelsy.zoteroreader.data.db

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * red-newapi tests for H3-04: one version-consistent note snapshot or an explicit failure
 * ([NoteLoadResult]), bounded retries and deterministic caps (4,000,000 HTML code points with one
 * truncation notice, 500,000 plain-text code points) via [readNoteSnapshot].
 */
class NoteLoadResultConsistencyTest {

    private val strings = ResourceFileAppStrings()

    private fun note(
        html: String,
        key: String = "N",
        plain: String = "",
        version: Long = 1L,
        title: String = "note"
    ): NoteEntity = NoteEntity(
        key = key,
        parentItemKey = "ITEM1",
        title = title,
        htmlContent = html,
        plainText = plain,
        dateAdded = "2024-01-01",
        dateModified = "2024-01-02",
        version = version,
        isDeleted = false
    )

    private fun assertLoaded(result: NoteLoadResult): NoteEntity {
        assertTrue("Expected NoteLoadResult.Loaded but was $result", result is NoteLoadResult.Loaded)
        return (result as NoteLoadResult.Loaded).note
    }

    /**
     * Per-file read fixture. The shared [LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao]
     * is a final class in the baseline test sources, so this private adapter wraps one instance and
     * applies the counters/hooks around the same four read entry points that
     * [LibraryDao.loadNoteSafelyOutcome] wires into [readNoteSnapshot].
     */
    private class HookedNoteDao(
        private val afterHtmlChunk: (HookedNoteDao, Int) -> Unit = { _, _ -> },
        private val afterPlainChunk: (HookedNoteDao, Int) -> Unit = { _, _ -> }
    ) {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        val notes: LinkedHashMap<String, NoteEntity> get() = dao.notes

        var metaReadCalls: Int = 0
            private set
        var directReadCalls: Int = 0
            private set
        var htmlChunkCalls: Int = 0
            private set
        var plainChunkCalls: Int = 0
            private set

        suspend fun upsertNotes(notes: List<NoteEntity>) {
            dao.upsertNotes(notes)
        }

        suspend fun getNoteMetaWithLengths(noteKey: String): NoteMetaWithLengths? {
            metaReadCalls++
            return dao.getNoteMetaWithLengths(noteKey)
        }

        suspend fun getNoteByKeyDirect(noteKey: String): NoteEntity? {
            directReadCalls++
            return dao.getNoteByKeyDirect(noteKey)
        }

        suspend fun getNoteHtmlChunk(noteKey: String, offset: Int, length: Int): String? {
            htmlChunkCalls++
            val piece = dao.getNoteHtmlChunk(noteKey, offset, length)
            afterHtmlChunk(this, htmlChunkCalls)
            return piece
        }

        suspend fun getNotePlainTextChunk(noteKey: String, offset: Int, length: Int): String? {
            plainChunkCalls++
            val piece = dao.getNotePlainTextChunk(noteKey, offset, length)
            afterPlainChunk(this, plainChunkCalls)
            return piece
        }

        suspend fun loadNoteSafelyOutcome(noteKey: String, strings: AppStrings): NoteLoadResult =
            readNoteSnapshot(
                noteKey = noteKey,
                readMeta = { key -> getNoteMetaWithLengths(key) },
                readDirect = { key -> getNoteByKeyDirect(key) },
                readHtmlChunk = { key, offset, length -> getNoteHtmlChunk(key, offset, length) },
                readPlainTextChunk = { key, offset, length -> getNotePlainTextChunk(key, offset, length) },
                truncatedHtmlNotice = strings[R.string.reader_note_truncated_notice_html],
                maxAttempts = LibraryDao.NOTE_LOAD_MAX_ATTEMPTS
            )
    }

    @Test
    fun versionChangeAcrossHtmlChunksRetriesToNewConsistentVersion() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { h, index ->
            if (index == 1) {
                h.notes["N"] = h.notes.getValue("N").copy(
                    htmlContent = "B".repeat(400_001),
                    version = 2L,
                    title = "v2"
                )
            }
        })
        dao.upsertNotes(listOf(note(html = "A".repeat(400_001), title = "v1")))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals("B".repeat(400_001), loaded.htmlContent)
        assertEquals(2L, loaded.version)
        assertEquals("v2", loaded.title)
        assertEquals(4, dao.metaReadCalls)
        assertEquals(6, dao.htmlChunkCalls)
        assertFalse(loaded.htmlContent.contains('A'))
    }

    @Test
    fun lengthGrowthDuringHtmlChunksRetriesToGrownVersion() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { h, index ->
            if (index == 1) {
                h.notes["N"] = h.notes.getValue("N").copy(
                    htmlContent = "D".repeat(650_000),
                    version = 3L
                )
            }
        })
        dao.upsertNotes(listOf(note(html = "A".repeat(400_001), title = "v1")))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals("D".repeat(650_000), loaded.htmlContent)
        assertEquals(3L, loaded.version)
        assertEquals(4, dao.metaReadCalls)
        assertEquals(7, dao.htmlChunkCalls)
    }

    @Test
    fun sameVersionLengthChangeRetriesOnLengthMismatch() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { h, index ->
            if (index == 1) {
                h.notes["N"] = h.notes.getValue("N").copy(htmlContent = "D".repeat(650_000))
            }
        })
        dao.upsertNotes(listOf(note(html = "A".repeat(400_001), title = "same", version = 1L)))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals("D".repeat(650_000), loaded.htmlContent)
        assertEquals(1L, loaded.version)
        assertEquals(4, dao.metaReadCalls)
        assertEquals(7, dao.htmlChunkCalls)
    }

    @Test
    fun softDeleteDuringReadRetriesAndReturnsDeletedRow() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { h, index ->
            if (index == 1) {
                h.notes["N"] = h.notes.getValue("N").copy(isDeleted = true)
            }
        })
        dao.upsertNotes(listOf(note(html = "A".repeat(400_001), version = 1L)))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertTrue(loaded.isDeleted)
        assertEquals("A".repeat(400_001), loaded.htmlContent)
        assertEquals(1L, loaded.version)
        assertEquals(4, dao.metaReadCalls)
        assertEquals(6, dao.htmlChunkCalls)
    }

    @Test
    fun lengthShrinkToSmallNoteRetriesViaDirectRead() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { h, index ->
            if (index == 1) {
                h.notes["N"] = h.notes.getValue("N").copy(
                    htmlContent = "C".repeat(100_000),
                    version = 3L
                )
            }
        })
        dao.upsertNotes(listOf(note(html = "A".repeat(400_001), version = 1L)))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals("C".repeat(100_000), loaded.htmlContent)
        assertEquals(3L, loaded.version)
        assertEquals(3, dao.metaReadCalls)
        assertEquals(2, dao.htmlChunkCalls)
        assertEquals(1, dao.directReadCalls)
    }

    @Test
    fun deletionMidHtmlReadReturnsMissingOrDeleted() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { h, index ->
            if (index == 1) {
                h.notes.remove("N")
            }
        })
        dao.upsertNotes(listOf(note(html = "A".repeat(400_001))))

        val result = dao.loadNoteSafelyOutcome("N", strings)
        assertEquals(NoteLoadResult.MissingOrDeleted, result)
        assertEquals(2, dao.metaReadCalls)
        assertEquals(2, dao.htmlChunkCalls)
        assertEquals(0, dao.directReadCalls)
    }

    @Test
    fun deletionMidPlainReadReturnsMissingOrDeleted() = runBlocking {
        val dao = HookedNoteDao(afterPlainChunk = { h, index ->
            if (index == 1) {
                h.notes.remove("N")
            }
        })
        dao.upsertNotes(listOf(note(html = "A".repeat(400_000), plain = "P".repeat(400_000))))

        val result = dao.loadNoteSafelyOutcome("N", strings)
        assertEquals(NoteLoadResult.MissingOrDeleted, result)
        assertEquals(2, dao.metaReadCalls)
        assertEquals(2, dao.htmlChunkCalls)
        assertEquals(2, dao.plainChunkCalls)
    }

    @Test
    fun htmlAndPlainTextRetryTogetherWhenVersionChangesBetweenLoops() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { h, index ->
            if (index == 2) {
                h.notes["N"] = h.notes.getValue("N").copy(
                    htmlContent = "C".repeat(400_000),
                    plainText = "B".repeat(400_000),
                    version = 2L,
                    title = "v2"
                )
            }
        })
        dao.upsertNotes(
            listOf(
                note(
                    html = "A".repeat(400_000),
                    plain = "P".repeat(400_000),
                    title = "v1"
                )
            )
        )

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals("C".repeat(400_000), loaded.htmlContent)
        assertEquals("B".repeat(400_000), loaded.plainText)
        assertEquals(2L, loaded.version)
        assertEquals("v2", loaded.title)
        assertEquals(4, dao.metaReadCalls)
        assertEquals(4, dao.htmlChunkCalls)
        assertEquals(4, dao.plainChunkCalls)
    }

    @Test
    fun plainOnlyLongNoteRetriesWhenPlainTextChanges() = runBlocking {
        val dao = HookedNoteDao(afterPlainChunk = { h, index ->
            if (index == 1) {
                h.notes["N"] = h.notes.getValue("N").copy(
                    plainText = "Q".repeat(400_001),
                    version = 2L
                )
            }
        })
        dao.upsertNotes(listOf(note(html = "", plain = "P".repeat(400_001))))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals("", loaded.htmlContent)
        assertEquals("Q".repeat(400_001), loaded.plainText)
        assertEquals(2L, loaded.version)
        assertEquals(4, dao.metaReadCalls)
        assertEquals(0, dao.htmlChunkCalls)
        assertEquals(6, dao.plainChunkCalls)
    }

    @Test
    fun neverStabilizingVersionReturnsRetryExhaustedWithinBoundedReads() = runBlocking {
        var generation = 0
        val dao = HookedNoteDao(afterHtmlChunk = { h, _ ->
            generation++
            h.notes["N"] = h.notes.getValue("N").copy(
                htmlContent = ('A'.code + generation).toChar().toString().repeat(400_001),
                version = 1L + generation
            )
        })
        dao.upsertNotes(listOf(note(html = "A".repeat(400_001), title = "v1")))

        val result = dao.loadNoteSafelyOutcome("N", strings)
        assertEquals(NoteLoadResult.RetryExhausted, result)
        assertEquals(3, LibraryDao.NOTE_LOAD_MAX_ATTEMPTS)
        assertEquals(6, dao.metaReadCalls)
        assertEquals(9, dao.htmlChunkCalls)
    }

    @Test
    fun twoConsecutiveChangesConvergeOnThirdAttemptWithoutExhausting() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { h, index ->
            when (index) {
                1 -> h.notes["N"] = h.notes.getValue("N").copy(
                    htmlContent = "B".repeat(400_001),
                    version = 2L
                )
                4 -> h.notes["N"] = h.notes.getValue("N").copy(
                    htmlContent = "C".repeat(400_001),
                    version = 3L
                )
            }
        })
        dao.upsertNotes(listOf(note(html = "A".repeat(400_001), version = 1L)))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals("C".repeat(400_001), loaded.htmlContent)
        assertEquals(3L, loaded.version)
        assertEquals(6, dao.metaReadCalls)
        assertEquals(9, dao.htmlChunkCalls)
    }

    @Test
    fun oversizedHtmlRetryAppendsTruncationNoticeExactlyOnce() = runBlocking {
        val notice = strings[R.string.reader_note_truncated_notice_html]
        val dao = HookedNoteDao(afterHtmlChunk = { h, index ->
            if (index == 1) {
                h.notes["N"] = h.notes.getValue("N").copy(
                    htmlContent = "W".repeat(4_000_002),
                    version = 2L
                )
            }
        })
        dao.upsertNotes(listOf(note(html = "Z".repeat(4_000_001), version = 1L)))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals("W".repeat(4_000_000) + notice, loaded.htmlContent)
        assertEquals(4_000_000, loaded.htmlContent.indexOf(notice))
        assertEquals(4_000_000, loaded.htmlContent.lastIndexOf(notice))
        assertEquals(4_000_000 + notice.length, loaded.htmlContent.length)
        assertEquals(2L, loaded.version)
        assertEquals(4, dao.metaReadCalls)
        assertEquals(40, dao.htmlChunkCalls)
    }

    @Test
    fun exactlyFourMillionHtmlAddsNoTruncationNotice() = runBlocking {
        val notice = strings[R.string.reader_note_truncated_notice_html]
        val html = "X".repeat(4_000_000)
        val dao = HookedNoteDao()
        dao.upsertNotes(listOf(note(html = html, version = 5L)))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals(html, loaded.htmlContent)
        assertFalse(loaded.htmlContent.contains(notice))
        assertEquals(2, dao.metaReadCalls)
        assertEquals(20, dao.htmlChunkCalls)
    }

    @Test
    fun fourMillionPlusOneHtmlAppendsNoticeOnce() = runBlocking {
        val notice = strings[R.string.reader_note_truncated_notice_html]
        val dao = HookedNoteDao()
        dao.upsertNotes(listOf(note(html = "Y".repeat(4_000_001), version = 1L)))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals("Y".repeat(4_000_000) + notice, loaded.htmlContent)
        assertEquals(4_000_000, loaded.htmlContent.indexOf(notice))
        assertEquals(4_000_000 + notice.length, loaded.htmlContent.length)
    }

    @Test
    fun plainTextOverFiveHundredKCharsCapsWithoutRetryOrNotice() = runBlocking {
        val dao = HookedNoteDao()
        dao.upsertNotes(listOf(note(html = "", plain = "P".repeat(600_000))))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals("P".repeat(500_000), loaded.plainText)
        assertEquals("", loaded.htmlContent)
        assertEquals(2, dao.metaReadCalls)
        assertEquals(3, dao.plainChunkCalls)
        assertEquals(0, dao.htmlChunkCalls)
    }

    @Test
    fun directThresholdIs350kSummedAcrossHtmlAndPlain() = runBlocking {
        val notice = strings[R.string.reader_note_truncated_notice_html]

        // (1) htmlLength + plainTextLength == 350_000 exactly -> one direct row read, no chunks.
        var metaReadsDirect = 0
        var directReadsDirect = 0
        var htmlChunksDirect = 0
        var plainChunksDirect = 0
        val directMeta = NoteMetaWithLengths(
            key = "N1",
            parentItemKey = "ITEM1",
            title = "direct",
            dateAdded = "2024-01-01",
            dateModified = "2024-01-02",
            version = 1L,
            isDeleted = false,
            htmlLength = 350_000,
            plainTextLength = 0
        )
        val directNote = note(html = "H".repeat(350_000), key = "N1", title = "direct")
        val directResult = readNoteSnapshot(
            noteKey = "N1",
            readMeta = { metaReadsDirect++; directMeta },
            readDirect = { directReadsDirect++; directNote },
            readHtmlChunk = { _, _, _ ->
                htmlChunksDirect++
                error("no html chunk read expected for direct note")
            },
            readPlainTextChunk = { _, _, _ ->
                plainChunksDirect++
                error("no plain chunk read expected for direct note")
            },
            truncatedHtmlNotice = notice
        )
        assertTrue(directResult is NoteLoadResult.Loaded)
        assertEquals(1, metaReadsDirect)
        assertEquals(1, directReadsDirect)
        assertEquals(0, htmlChunksDirect)
        assertEquals(0, plainChunksDirect)

        // (2) htmlLength=350_000 + plainTextLength=1 -> sum 350_001 crosses the direct threshold.
        var metaReadsChunked = 0
        var directReadsChunked = 0
        var htmlChunksChunked = 0
        var plainChunksChunked = 0
        val chunkedMeta = NoteMetaWithLengths(
            key = "N2",
            parentItemKey = "ITEM1",
            title = "chunked",
            dateAdded = "2024-01-01",
            dateModified = "2024-01-02",
            version = 1L,
            isDeleted = false,
            htmlLength = 350_000,
            plainTextLength = 1
        )
        val chunkedResult = readNoteSnapshot(
            noteKey = "N2",
            readMeta = { metaReadsChunked++; chunkedMeta },
            readDirect = {
                directReadsChunked++
                note(html = "H".repeat(350_000), key = "N2", plain = "P", title = "chunked")
            },
            readHtmlChunk = { _, offset, length ->
                htmlChunksChunked++
                when (offset) {
                    1 -> {
                        assertEquals(200_000, length)
                        "A".repeat(200_000)
                    }
                    200_001 -> {
                        assertEquals(150_000, length)
                        "A".repeat(150_000)
                    }
                    else -> error("unexpected html offset $offset")
                }
            },
            readPlainTextChunk = { _, offset, length ->
                plainChunksChunked++
                assertEquals(1, offset)
                assertEquals(1, length)
                "P"
            },
            truncatedHtmlNotice = notice
        )
        assertTrue(chunkedResult is NoteLoadResult.Loaded)
        assertEquals(0, directReadsChunked)
        assertEquals(2, metaReadsChunked)
        assertEquals(2, htmlChunksChunked)
        assertEquals(1, plainChunksChunked)

        // (3) htmlLength=0 + plainTextLength=350_001 -> chunked plain only, no html chunk.
        var metaReadsPlain = 0
        var directReadsPlain = 0
        var htmlChunksPlain = 0
        var plainChunksPlain = 0
        val plainMeta = NoteMetaWithLengths(
            key = "N3",
            parentItemKey = "ITEM1",
            title = "plain",
            dateAdded = "2024-01-01",
            dateModified = "2024-01-02",
            version = 1L,
            isDeleted = false,
            htmlLength = 0,
            plainTextLength = 350_001
        )
        val plainResult = readNoteSnapshot(
            noteKey = "N3",
            readMeta = { metaReadsPlain++; plainMeta },
            readDirect = {
                directReadsPlain++
                note(html = "", key = "N3", plain = "P".repeat(350_001), title = "plain")
            },
            readHtmlChunk = { _, _, _ ->
                htmlChunksPlain++
                error("no html chunk read expected for plain-only note")
            },
            readPlainTextChunk = { _, offset, length ->
                plainChunksPlain++
                when (offset) {
                    1 -> {
                        assertEquals(200_000, length)
                        "P".repeat(200_000)
                    }
                    200_001 -> {
                        assertEquals(150_001, length)
                        "P".repeat(150_001)
                    }
                    else -> error("unexpected plain offset $offset")
                }
            },
            truncatedHtmlNotice = notice
        )
        assertTrue(plainResult is NoteLoadResult.Loaded)
        assertEquals(0, directReadsPlain)
        assertEquals(2, metaReadsPlain)
        assertEquals(0, htmlChunksPlain)
        assertEquals(2, plainChunksPlain)
    }

    @Test
    fun absentKeyReturnsMissingOrDeletedWithSingleMetaRead() = runBlocking {
        val dao = HookedNoteDao()

        val result = dao.loadNoteSafelyOutcome("MISSING", strings)
        assertEquals(NoteLoadResult.MissingOrDeleted, result)
        assertEquals(1, dao.metaReadCalls)
        assertEquals(0, dao.directReadCalls)
        assertEquals(0, dao.htmlChunkCalls)
        assertEquals(0, dao.plainChunkCalls)
    }

    @Test
    fun shortChunkWithoutMetaChangeExhaustsRetries() = runBlocking {
        val notice = strings[R.string.reader_note_truncated_notice_html]
        val meta = NoteMetaWithLengths(
            key = "N",
            parentItemKey = "ITEM1",
            title = "short",
            dateAdded = "2024-01-01",
            dateModified = "2024-01-02",
            version = 1L,
            isDeleted = false,
            htmlLength = 400_001,
            plainTextLength = 0
        )
        var metaReads = 0
        var htmlChunks = 0
        var directReads = 0
        var plainChunks = 0
        val result = readNoteSnapshot(
            noteKey = "N",
            readMeta = { metaReads++; meta },
            readDirect = {
                directReads++
                error("no direct read expected for short chunk")
            },
            readHtmlChunk = { _, offset, _ ->
                htmlChunks++
                if (offset == 1) "A".repeat(200_000) else "A".repeat(100_000)
            },
            readPlainTextChunk = { _, _, _ ->
                plainChunks++
                error("no plain chunk read expected for html-only note")
            },
            truncatedHtmlNotice = notice
        )
        assertEquals(NoteLoadResult.RetryExhausted, result)
        assertEquals(6, htmlChunks)
        assertEquals(6, metaReads)
        assertEquals(0, directReads)
        assertEquals(0, plainChunks)
    }

    @Test
    fun storedNoticeMarkersSurviveChunkedReconstructionVerbatim() = runBlocking {
        val raw = "<p>" + "X".repeat(400_000) + "</p>" + NoteStoredNotice.TRUNCATED_END_MARKER
        val dao = HookedNoteDao()
        dao.upsertNotes(listOf(note(html = raw, version = 1L)))

        val loaded = assertLoaded(dao.loadNoteSafelyOutcome("N", strings))
        assertEquals(raw, loaded.htmlContent)
        assertEquals("", loaded.plainText)
        assertEquals(1L, loaded.version)
    }
}
