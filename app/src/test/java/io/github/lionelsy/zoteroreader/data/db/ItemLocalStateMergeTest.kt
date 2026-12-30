package io.github.lionelsy.zoteroreader.data.db

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies that [LibraryDao.upsertItemsPreservingLocalState] reads the narrow local-state
 * projection in 500-key bind chunks instead of loading whole item rows: 1,201 incoming keys
 * must be requested as chunks of 500, 500 and 201, the whole-row read must never be called,
 * the five pre-existing rows must keep their local columns, and the remaining 1,196 rows
 * must be inserted unchanged.
 */
class ItemLocalStateMergeTest {

    @Test
    fun upsertItemsPreservingLocalState_readsNarrowProjectionIn500KeyChunks() = runBlocking {
        val dao = LocalStateCountingDao()
        val existingKeys = (0 until 5).map { "ITEM" + it.toString().padStart(4, '0') }
        val existingRows = listOf(
            existingItem(
                existingKeys[0],
                isRead = true,
                lastReadAt = 1000L,
                hasPdfAttachment = true,
                hasBilingualDualPdf = false,
                hasCachedPdf = true
            ),
            existingItem(
                existingKeys[1],
                isRead = false,
                lastReadAt = 0L,
                hasPdfAttachment = false,
                hasBilingualDualPdf = false,
                hasCachedPdf = false
            ),
            existingItem(
                existingKeys[2],
                isRead = false,
                lastReadAt = 0L,
                hasPdfAttachment = false,
                hasBilingualDualPdf = true,
                hasCachedPdf = false
            ),
            existingItem(
                existingKeys[3],
                isRead = true,
                lastReadAt = 1003L,
                hasPdfAttachment = true,
                hasBilingualDualPdf = true,
                hasCachedPdf = true
            ),
            existingItem(
                existingKeys[4],
                isRead = true,
                lastReadAt = 1004L,
                hasPdfAttachment = false,
                hasBilingualDualPdf = false,
                hasCachedPdf = true
            )
        )
        dao.upsertItems(existingRows)

        val incoming = (0 until 1201).map { index ->
            ItemEntity(
                key = "ITEM" + index.toString().padStart(4, '0'),
                itemType = "journalArticle",
                title = "Incoming $index",
                abstractNote = "body-$index",
                version = 2L,
                isRead = false,
                lastReadAt = 0L,
                hasPdfAttachment = false,
                hasBilingualDualPdf = false,
                hasCachedPdf = false
            )
        }
        dao.upsertItemsPreservingLocalState(incoming)

        assertEquals(listOf(500, 500, 201), dao.requestedChunks.map { it.size })
        assertEquals(1201, dao.requestedChunks.sumOf { it.size })
        assertEquals(incoming.map { it.key }, dao.requestedChunks.flatten())
        assertEquals(0, dao.getItemsByKeysCalls)
        assertEquals(1201, dao.items.size)

        val existingKeySet = existingKeys.toSet()
        assertEquals(5, dao.items.keys.count { it in existingKeySet })
        assertEquals(1196, dao.items.keys.count { it !in existingKeySet })
        existingRows.forEachIndexed { index, previous ->
            val merged = dao.items.getValue(previous.key)
            assertEquals("Incoming $index", merged.title)
            assertEquals("body-$index", merged.abstractNote)
            assertEquals(2L, merged.version)
            assertEquals(previous.isRead, merged.isRead)
            assertEquals(previous.lastReadAt, merged.lastReadAt)
            assertEquals(previous.hasPdfAttachment, merged.hasPdfAttachment)
            assertEquals(previous.hasBilingualDualPdf, merged.hasBilingualDualPdf)
            assertEquals(previous.hasCachedPdf, merged.hasCachedPdf)
        }
        incoming.drop(existingRows.size).forEach { expected ->
            assertEquals(expected, dao.items.getValue(expected.key))
        }
        assertTrue(dao.items.values.filter { it.key in existingKeySet }.any { it.isRead })
    }

    private fun existingItem(
        key: String,
        isRead: Boolean,
        lastReadAt: Long,
        hasPdfAttachment: Boolean,
        hasBilingualDualPdf: Boolean,
        hasCachedPdf: Boolean
    ): ItemEntity = ItemEntity(
        key = key,
        itemType = "journalArticle",
        title = "Existing $key",
        abstractNote = "old-$key",
        version = 1L,
        isRead = isRead,
        lastReadAt = lastReadAt,
        hasPdfAttachment = hasPdfAttachment,
        hasBilingualDualPdf = hasBilingualDualPdf,
        hasCachedPdf = hasCachedPdf
    )

    private class LocalStateCountingDao :
        LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao() {
        val requestedChunks = mutableListOf<List<String>>()
        var getItemsByKeysCalls = 0

        override suspend fun getItemLocalStatesByKeys(keys: List<String>): List<ItemLocalStateRow> {
            requestedChunks.add(keys.toList())
            return super.getItemLocalStatesByKeys(keys)
        }

        override suspend fun getItemsByKeys(keys: List<String>): List<ItemEntity> {
            getItemsByKeysCalls++
            return super.getItemsByKeys(keys)
        }
    }
}
