package io.github.lionelsy.zoteroreader.data.db

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of [writeBilingualPairIfAttachmentsLive], the rule behind
 * [LibraryDao.upsertBilingualPairIfAttachmentsLive]: a pair may only be written while every side
 * it names is a live PDF of its item. The DAO wraps it in the Room transaction; the decision
 * itself is pure enough to exercise on the JVM with a fake read and write.
 */
class BilingualPairLivenessTest {

    @Test
    fun bothSidesLivePdfs_areWrittenOnceForThePairsItem() = runBlocking {
        val pair = BilingualPairEntity("ITEM", "ORIG", "BI")

        val result = runGuard(
            pair,
            listOf(pdf("ORIG"), pdf("BI"), pdf("ANOTHER_ITEMS_PDF"))
        )

        assertTrue(result.written)
        assertEquals(listOf(pair), result.writes)
        assertEquals("the live attachments are read for the pair's own item", "ITEM", result.requestedItemKey)
    }

    @Test
    fun aPairWithNoSidesIsNeverWritten() = runBlocking {
        val blankSides = BilingualPairEntity("ITEM", originalAttachmentKey = " ", bilingualAttachmentKey = null)

        val result = runGuard(blankSides, listOf(pdf("ORIG")))

        assertFalse(result.written)
        assertEquals(emptyList<BilingualPairEntity>(), result.writes)
    }

    @Test
    fun aSingleLiveSideIsEnough() = runBlocking {
        val pair = BilingualPairEntity("ITEM", "ORIG", null)

        val result = runGuard(pair, listOf(pdf("ORIG")))

        assertTrue(result.written)
        assertEquals(listOf(pair), result.writes)
    }

    @Test
    fun aSideThatIsMissingFromTheItemsAttachmentsStopsTheWrite() = runBlocking {
        val pair = BilingualPairEntity("ITEM", "ORIG", "DELETED_SINCE")

        val result = runGuard(pair, listOf(pdf("ORIG")))

        assertFalse(result.written)
        assertEquals(emptyList<BilingualPairEntity>(), result.writes)
    }

    @Test
    fun aSideThatIsNotAPdfStopsTheWrite() = runBlocking {
        val pair = BilingualPairEntity("ITEM", "ORIG", "HTML")
        val html = AttachmentEntity(key = "HTML", filename = "note.html", contentType = "text/html")

        val result = runGuard(pair, listOf(pdf("ORIG"), html))

        assertFalse(result.written)
        assertEquals(emptyList<BilingualPairEntity>(), result.writes)
    }

    @Test
    fun aDeletedPdfSideStopsTheWrite() = runBlocking {
        val pair = BilingualPairEntity("ITEM", "ORIG", "BI")
        val deleted = AttachmentEntity(
            key = "BI",
            filename = "translated.pdf",
            contentType = "application/pdf",
            isDeleted = true
        )

        val result = runGuard(pair, listOf(pdf("ORIG"), deleted))

        assertFalse(result.written)
        assertEquals(emptyList<BilingualPairEntity>(), result.writes)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun pdf(key: String): AttachmentEntity =
        AttachmentEntity(key = key, filename = "$key.pdf", contentType = "application/pdf")

    private suspend fun runGuard(
        pair: BilingualPairEntity,
        attachments: List<AttachmentEntity>
    ): GuardResult {
        var requestedItemKey: String? = null
        val writes = mutableListOf<BilingualPairEntity>()
        val written = writeBilingualPairIfAttachmentsLive(
            pair = pair,
            attachmentsForItem = { itemKey ->
                requestedItemKey = itemKey
                attachments
            },
            write = { writes += it }
        )
        return GuardResult(written, writes, requestedItemKey)
    }

    private data class GuardResult(
        val written: Boolean,
        val writes: List<BilingualPairEntity>,
        val requestedItemKey: String?
    )
}
