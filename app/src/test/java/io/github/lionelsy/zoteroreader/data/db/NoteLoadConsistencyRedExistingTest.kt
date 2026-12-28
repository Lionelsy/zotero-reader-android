package io.github.lionelsy.zoteroreader.data.db

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H3-04 red-existing tests: [LibraryDao.loadNoteSafely] must never return a mixed-version or
 * silently shortened body when a stored note row changes, shrinks or disappears mid-read.
 *
 * Only baseline symbols are referenced (`loadNoteSafely(noteKey, strings): NoteEntity?` and the
 * existing `LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao`); the six methods
 * fail at run time on the baseline and pass once the version-consistent snapshot read lands.
 */
class NoteLoadConsistencyRedExistingTest {

    private val strings = ResourceFileAppStrings()

    /**
     * Private fixture over the existing in-memory DAO: counts metadata/direct/chunk reads and
     * invokes the hooks by 1-based read sequence after each chunk read returns, so a test can
     * deterministically rewrite or delete `notes[key]` mid-load.
     */
    private class HookedNoteDao(
        private val afterHtmlChunk: (HookedNoteDao, Int) -> Unit = { _, _ -> },
        private val afterPlainChunk: (HookedNoteDao, Int) -> Unit = { _, _ -> }
    ) : LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao() {
        var metaReadCalls: Int = 0
        var directReadCalls: Int = 0
        var htmlChunkCalls: Int = 0
        var plainChunkCalls: Int = 0

        override suspend fun getNoteMetaWithLengths(noteKey: String): NoteMetaWithLengths? {
            metaReadCalls++
            return super.getNoteMetaWithLengths(noteKey)
        }

        override suspend fun getNoteByKeyDirect(noteKey: String): NoteEntity? {
            directReadCalls++
            return super.getNoteByKeyDirect(noteKey)
        }

        override suspend fun getNoteHtmlChunk(noteKey: String, offset: Int, length: Int): String? {
            val piece = super.getNoteHtmlChunk(noteKey, offset, length)
            htmlChunkCalls++
            afterHtmlChunk(this, htmlChunkCalls)
            return piece
        }

        override suspend fun getNotePlainTextChunk(noteKey: String, offset: Int, length: Int): String? {
            val piece = super.getNotePlainTextChunk(noteKey, offset, length)
            plainChunkCalls++
            afterPlainChunk(this, plainChunkCalls)
            return piece
        }
    }

    private fun note(
        htmlContent: String,
        title: String = "v1",
        plainText: String = "",
        version: Long = 1L
    ): NoteEntity = NoteEntity(
        key = "N",
        parentItemKey = "ITEM1",
        title = title,
        htmlContent = htmlContent,
        plainText = plainText,
        version = version
    )

    @Test
    fun versionChangeDuringHtmlChunksNeverReturnsAMixedVersionBody() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { hooked, index ->
            if (index == 1) {
                hooked.notes["N"] = hooked.notes.getValue("N").copy(
                    title = "v2",
                    htmlContent = "B".repeat(400_001),
                    version = 2L
                )
            }
        })
        dao.upsertNotes(listOf(note("A".repeat(400_001))))

        val loaded = dao.loadNoteSafely("N", strings)

        assertNotNull(loaded)
        val note = loaded!!
        assertEquals("B".repeat(400_001), note.htmlContent)
        assertEquals(2L, note.version)
        assertEquals("v2", note.title)
        assertTrue(dao.metaReadCalls >= 2)
        assertTrue(dao.htmlChunkCalls >= 6)
    }

    @Test
    fun lengthGrowthDuringHtmlChunksNeverReturnsAShortMixedBody() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { hooked, index ->
            if (index == 1) {
                hooked.notes["N"] = hooked.notes.getValue("N").copy(
                    title = "v3",
                    htmlContent = "D".repeat(650_000),
                    version = 3L
                )
            }
        })
        dao.upsertNotes(listOf(note("A".repeat(400_001))))

        val loaded = dao.loadNoteSafely("N", strings)

        assertNotNull(loaded)
        val note = loaded!!
        assertEquals("D".repeat(650_000), note.htmlContent)
        assertEquals(3L, note.version)
        assertTrue(dao.metaReadCalls >= 2)
        assertTrue(dao.htmlChunkCalls >= 7)
    }

    @Test
    fun plainTextVersionChangeBetweenLoopsNeverMixesVersions() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { hooked, index ->
            if (index == 2) {
                hooked.notes["N"] = hooked.notes.getValue("N").copy(
                    title = "v2",
                    htmlContent = "C".repeat(400_000),
                    plainText = "B".repeat(400_000),
                    version = 2L
                )
            }
        })
        dao.upsertNotes(
            listOf(note(htmlContent = "A".repeat(400_000), plainText = "P".repeat(400_000)))
        )

        val loaded = dao.loadNoteSafely("N", strings)

        assertNotNull(loaded)
        val note = loaded!!
        assertEquals("C".repeat(400_000), note.htmlContent)
        assertEquals("B".repeat(400_000), note.plainText)
        assertEquals(2L, note.version)
        assertTrue(dao.metaReadCalls >= 2)
        assertTrue(dao.htmlChunkCalls >= 4)
        assertTrue(dao.plainChunkCalls >= 4)
    }

    @Test
    fun neverStabilizingVersionReturnsNullWithinBoundedReads() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { hooked, _ ->
            val current = hooked.notes.getValue("N")
            hooked.notes["N"] = current.copy(
                version = current.version + 1L,
                htmlContent = ('A' + current.version.toInt()).toString().repeat(400_001)
            )
        })
        dao.upsertNotes(listOf(note("A".repeat(400_001))))

        val loaded = dao.loadNoteSafely("N", strings)

        assertNull(loaded)
        assertEquals(6, dao.metaReadCalls)
        assertEquals(9, dao.htmlChunkCalls)
    }

    @Test
    fun rowDeletionMidHtmlReadNeverReturnsASilentlyTruncatedBody() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { hooked, index ->
            if (index == 1) {
                hooked.notes.remove("N")
            }
        })
        dao.upsertNotes(listOf(note("A".repeat(400_001))))

        val loaded = dao.loadNoteSafely("N", strings)

        assertNull(loaded)
        assertTrue(dao.metaReadCalls >= 2)
        assertEquals(2, dao.htmlChunkCalls)
    }

    @Test
    fun lengthShrinkMidReadNeverReturnsAStalePrefixBody() = runBlocking {
        val dao = HookedNoteDao(afterHtmlChunk = { hooked, index ->
            if (index == 1) {
                hooked.notes["N"] = hooked.notes.getValue("N").copy(
                    title = "v3",
                    htmlContent = "C".repeat(100_000),
                    version = 3L
                )
            }
        })
        dao.upsertNotes(listOf(note("A".repeat(400_001))))

        val loaded = dao.loadNoteSafely("N", strings)

        assertNotNull(loaded)
        val note = loaded!!
        assertEquals("C".repeat(100_000), note.htmlContent)
        assertEquals(3L, note.version)
        assertTrue(dao.metaReadCalls >= 2)
        assertEquals(1, dao.directReadCalls)
    }
}
