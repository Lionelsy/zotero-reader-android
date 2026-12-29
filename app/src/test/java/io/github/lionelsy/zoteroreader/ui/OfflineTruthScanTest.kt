package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.onedrive.dropCachedStatesFrom
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Behaviour tests for the single-pass offline-truth scan, its compatibility overload and the
 * state-object drop helper: every row and cached state is probed once, known row parents are
 * reused, missing parents are batched in SQLite-bind-sized chunks and only probed unreadable
 * states are removed from the state map.
 */
class OfflineTruthScanTest {

    private fun attachment(key: String, parentItemKey: String?): AttachmentEntity =
        AttachmentEntity(
            key = key,
            parentItemKey = parentItemKey,
            filename = "$key.pdf",
            contentType = "application/pdf"
        )

    private fun cached(key: String): DownloadState.Cached =
        DownloadState.Cached(key, File("/cache/$key/paper.pdf"), 10L)

    @Test
    fun scanProbesEachRowAndStateOnceAndPartitionsThem() = runTest {
        val row1 = attachment("R1", "I1")
        val row2 = attachment("R2", null)
        val row3 = attachment("R3", "I3")
        val row4 = attachment("R4", "I4")
        val stateRow = cached("R1")
        val stateMiss = cached("MISS")
        val stateBad = cached("BAD")
        var rowProbeCalls = 0
        var stateProbeCalls = 0
        val parentBatchArgs = mutableListOf<List<String>>()

        val scan = scanOfflineTruth(
            rows = listOf(row1, row2, row3, row4),
            cachedStates = listOf(stateRow, stateMiss, stateBad),
            rowReadable = { row ->
                rowProbeCalls++
                row == row1 || row == row2
            },
            cachedFileReadable = { state ->
                stateProbeCalls++
                state != stateBad
            },
            loadParentItemKeys = { chunk ->
                parentBatchArgs += chunk
                val parents = HashMap<String, String?>(chunk.size * 2)
                for (key in chunk) parents[key] = if (key == "MISS") "IM" else null
                parents
            }
        )

        assertEquals(4, rowProbeCalls)
        assertEquals(3, stateProbeCalls)
        assertEquals(listOf(row1, row2), scan.readableRows)
        assertEquals(listOf(row3, row4), scan.staleRows)
        assertEquals(listOf(stateRow, stateMiss), scan.readableStates)
        assertEquals(listOf(stateBad), scan.unreadableStates)
        assertEquals(1, parentBatchArgs.size)
        assertEquals(listOf(listOf("MISS")), parentBatchArgs)
        assertEquals(setOf("R1", "R2", "MISS"), scan.keys.attachmentKeys)
        assertEquals(setOf("I1", "IM"), scan.keys.itemKeys)
    }

    @Test
    fun scanSkipsParentBatchWhenEveryReadableStateHasARow() = runTest {
        val row1 = attachment("R1", "I1")
        val row2 = attachment("R2", null)
        val state1 = cached("R1")
        val state2 = cached("R2")
        var rowProbeCalls = 0
        var stateProbeCalls = 0
        var parentBatchCalls = 0

        val scan = scanOfflineTruth(
            rows = listOf(row1, row2),
            cachedStates = listOf(state1, state2),
            rowReadable = { row ->
                rowProbeCalls++
                row == row1
            },
            cachedFileReadable = { state ->
                stateProbeCalls++
                true
            },
            loadParentItemKeys = { keys ->
                parentBatchCalls++
                emptyMap<String, String?>()
            }
        )

        assertEquals(0, parentBatchCalls)
        assertEquals(2, rowProbeCalls)
        assertEquals(2, stateProbeCalls)
        assertEquals(listOf(row1), scan.readableRows)
        assertEquals(listOf(row2), scan.staleRows)
        assertEquals(setOf("R1", "R2"), scan.keys.attachmentKeys)
        assertEquals(setOf("I1"), scan.keys.itemKeys)
    }

    @Test
    fun scanRowWithoutParentAddsKeyButNoItemKey() = runTest {
        val row = attachment("R_SOLO", null)
        val state = cached("R_SOLO")
        var rowProbeCalls = 0
        var stateProbeCalls = 0
        var parentBatchCalls = 0

        val scan = scanOfflineTruth(
            rows = listOf(row),
            cachedStates = listOf(state),
            rowReadable = { rowProbeCalls++; true },
            cachedFileReadable = { stateProbeCalls++; true },
            loadParentItemKeys = { keys ->
                parentBatchCalls++
                emptyMap<String, String?>()
            }
        )

        assertEquals(0, parentBatchCalls)
        assertEquals(1, rowProbeCalls)
        assertEquals(1, stateProbeCalls)
        assertEquals(setOf("R_SOLO"), scan.keys.attachmentKeys)
        assertEquals(emptySet<String>(), scan.keys.itemKeys)
        assertEquals(emptyList<DownloadState.Cached>(), scan.unreadableStates)
    }

    @Test
    fun scanChunksParentBatchAtSqliteBindLimit() = runTest {
        val keys501 = List(501) { index -> "MISS$index" }
        val batchArgs501 = mutableListOf<List<String>>()
        val scan501 = scanOfflineTruth(
            rows = emptyList(),
            cachedStates = keys501.map { key ->
                DownloadState.Cached(key, File("/cache/$key/paper.pdf"), 10L)
            },
            rowReadable = { true },
            cachedFileReadable = { true },
            loadParentItemKeys = { chunk ->
                batchArgs501 += chunk
                val parents = HashMap<String, String?>(chunk.size * 2)
                for (key in chunk) parents[key] = "PARENT_$key"
                parents
            }
        )

        assertEquals(2, batchArgs501.size)
        assertEquals(listOf(500, 1), batchArgs501.map { it.size })
        assertTrue(batchArgs501.all { it.size <= LibraryDao.SQLITE_BIND_CHUNK })
        assertEquals(keys501, batchArgs501.flatten())
        assertEquals(501, scan501.keys.attachmentKeys.size)
        assertEquals(keys501.toSet(), scan501.keys.attachmentKeys)
        assertEquals(keys501.map { key -> "PARENT_$key" }.toSet(), scan501.keys.itemKeys)

        val keys500 = keys501.take(500)
        val batchArgs500 = mutableListOf<List<String>>()
        val scan500 = scanOfflineTruth(
            rows = emptyList(),
            cachedStates = keys500.map { key ->
                DownloadState.Cached(key, File("/cache/$key/paper.pdf"), 10L)
            },
            rowReadable = { true },
            cachedFileReadable = { true },
            loadParentItemKeys = { chunk ->
                batchArgs500 += chunk
                val parents = HashMap<String, String?>(chunk.size * 2)
                for (key in chunk) parents[key] = "PARENT_$key"
                parents
            }
        )

        assertEquals(1, batchArgs500.size)
        assertEquals(listOf(500), batchArgs500.map { it.size })
        assertTrue(batchArgs500.all { it.size <= LibraryDao.SQLITE_BIND_CHUNK })
        assertEquals(keys500.toSet(), scan500.keys.attachmentKeys)
        assertEquals(keys500.map { key -> "PARENT_$key" }.toSet(), scan500.keys.itemKeys)
    }

    @Test
    fun compatibilityOverloadOnlyLooksUpStatesMissingFromRows() = runTest {
        val row = attachment("R1", "I1")
        val states = listOf(cached("R1"), cached("M1"), cached("M2"))
        val parentLookup = mutableListOf<String>()

        val keys = offlineTruthKeySets(
            rows = listOf(row),
            cachedStates = states,
            rowReadable = { true },
            cachedFileReadable = { true },
            parentItemKeyFor = { key ->
                parentLookup += key
                when (key) {
                    "M1" -> "I_M1"
                    else -> null
                }
            }
        )

        assertEquals(listOf("M1", "M2"), parentLookup)
        assertEquals(setOf("R1", "M1", "M2"), keys.attachmentKeys)
        assertEquals(setOf("I1", "I_M1"), keys.itemKeys)
    }

    @Test
    fun dropCachedStatesFromRemovesOnlyProbedUnreadableStates() {
        val fileA = File("/cache/K1/fileA.pdf")
        val fileNew = File("/cache/K2/fileNew.pdf")
        val fileOld = File("/cache/K2/fileOld.pdf")
        val current: Map<String, DownloadState> = linkedMapOf(
            "K1" to DownloadState.Cached("K1", fileA, 10L),
            "K2" to DownloadState.Cached("K2", fileNew, 30L),
            "K3" to DownloadState.Downloading("K3", bytesRead = 1L, totalBytes = 2L),
            "K4" to DownloadState.Failed("K4", "download failed")
        )
        val unreadable = listOf(
            DownloadState.Cached("K1", fileA, 10L),
            DownloadState.Cached("K2", fileOld, 20L),
            DownloadState.Cached("K9", File("/cache/K9/gone.pdf"), 5L)
        )

        val result = dropCachedStatesFrom(current, unreadable)

        assertEquals(setOf("K2", "K3", "K4"), result.keys)
        assertSame(current["K2"], result["K2"])
        assertSame(current["K3"], result["K3"])
        assertSame(current["K4"], result["K4"])
    }

    @Test
    fun dropCachedStatesFromEmptyOrDisjointUnreadableListReturnsCurrentMap() {
        val current: Map<String, DownloadState> = linkedMapOf(
            "K1" to DownloadState.Cached("K1", File("/cache/K1/fileA.pdf"), 10L),
            "K2" to DownloadState.Failed("K2", "download failed")
        )

        val emptyResult = dropCachedStatesFrom(current, emptyList())
        assertSame(current, emptyResult)

        val disjointResult = dropCachedStatesFrom(
            current,
            listOf(DownloadState.Cached("K9", File("/cache/K9/gone.pdf"), 5L))
        )
        assertSame(current, disjointResult)
    }
}
