package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.LastReadAtWriteCoalescer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the H3-03 split between attachment cache-access stamps and the item read
 * mark: [ReaderReadTimestampOwner.stampCacheAccess] only updates `attachments.lastOpenedAt`,
 * [ReaderReadTimestampOwner.markItemReadOnOpen] only writes `items.isRead`/`lastReadAt`, and a
 * failed session close never produces a ghost read mark while a verified open flushes once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderReadTimestampSplitTest {

    private fun TestScope.timestampOwner(
        pauseWrites: MutableList<Pair<String, Long>>,
        itemWrites: MutableList<Triple<String, Boolean, Long>>,
        attachmentOpens: MutableList<Pair<String, Long>>
    ): ReaderReadTimestampOwner = ReaderReadTimestampOwner(
        coalescer = LastReadAtWriteCoalescer(
            scope = backgroundScope,
            pauseMillis = 30_000L,
            clock = { testScheduler.currentTime },
            write = { key, timestamp -> pauseWrites += key to timestamp }
        ),
        clock = { testScheduler.currentTime },
        markItemRead = { key, isRead, timestamp ->
            itemWrites += Triple(key, isRead, timestamp)
        },
        updateAttachmentLastOpened = { key, timestamp ->
            attachmentOpens += key to timestamp
        }
    )

    @Test
    fun stampCacheAccessUpdatesOnlyAttachmentLastOpened() = runTest {
        val pauseWrites = mutableListOf<Pair<String, Long>>()
        val itemWrites = mutableListOf<Triple<String, Boolean, Long>>()
        val attachmentOpens = mutableListOf<Pair<String, Long>>()
        val owner = timestampOwner(pauseWrites, itemWrites, attachmentOpens)

        advanceTimeBy(1_000)
        owner.stampCacheAccess("ATT1")

        assertEquals(listOf("ATT1" to 1_000L), attachmentOpens)
        assertTrue(itemWrites.isEmpty())
        assertTrue(pauseWrites.isEmpty())
    }

    @Test
    fun markItemReadOnOpenWritesOnlyTheItemReadMark() = runTest {
        val pauseWrites = mutableListOf<Pair<String, Long>>()
        val itemWrites = mutableListOf<Triple<String, Boolean, Long>>()
        val attachmentOpens = mutableListOf<Pair<String, Long>>()
        val owner = timestampOwner(pauseWrites, itemWrites, attachmentOpens)

        advanceTimeBy(2_000)
        owner.markItemReadOnOpen("ITEM1")

        assertEquals(listOf(Triple("ITEM1", true, 2_000L)), itemWrites)
        assertTrue(attachmentOpens.isEmpty())
    }

    @Test
    fun cacheAccessStampAndReadMarkCanBeIssuedAtDifferentTimes() = runTest {
        val pauseWrites = mutableListOf<Pair<String, Long>>()
        val itemWrites = mutableListOf<Triple<String, Boolean, Long>>()
        val attachmentOpens = mutableListOf<Pair<String, Long>>()
        val owner = timestampOwner(pauseWrites, itemWrites, attachmentOpens)

        advanceTimeBy(1_000)
        owner.stampCacheAccess("ATT")
        advanceTimeBy(500)
        owner.markItemReadOnOpen("ITEM")

        assertEquals(listOf("ATT" to 1_000L), attachmentOpens)
        assertEquals(listOf(Triple("ITEM", true, 1_500L)), itemWrites)
    }

    @Test
    fun failedSessionCloseAfterCacheAccessNeverWritesReadMark() = runTest {
        val pauseWrites = mutableListOf<Pair<String, Long>>()
        val itemWrites = mutableListOf<Triple<String, Boolean, Long>>()
        val attachmentOpens = mutableListOf<Pair<String, Long>>()
        val owner = timestampOwner(pauseWrites, itemWrites, attachmentOpens)

        advanceTimeBy(1_000)
        owner.stampCacheAccess("ATT_FAIL")
        owner.onLeft("ITEM_FAIL")
        runCurrent()

        assertEquals(listOf("ATT_FAIL" to 1_000L), attachmentOpens)
        assertTrue(itemWrites.isEmpty())
        assertTrue(pauseWrites.isEmpty())
    }

    @Test
    fun verifiedOpenThenCloseFlushesReadMarkOnceAndStrayLeaveIsIgnored() = runTest {
        val pauseWrites = mutableListOf<Pair<String, Long>>()
        val itemWrites = mutableListOf<Triple<String, Boolean, Long>>()
        val attachmentOpens = mutableListOf<Pair<String, Long>>()
        val owner = timestampOwner(pauseWrites, itemWrites, attachmentOpens)

        advanceTimeBy(1_000)
        owner.markItemReadOnOpen("ITEM_OK")
        owner.onOpened("ITEM_OK")
        advanceTimeBy(5_000)
        owner.onLeft("ITEM_OK")
        runCurrent()
        owner.onLeft("ITEM_OK")
        runCurrent()

        assertEquals(listOf("ITEM_OK" to 6_000L), pauseWrites)
        assertEquals(1, itemWrites.size)
        assertEquals(Triple("ITEM_OK", true, 1_000L), itemWrites.single())
    }
}
