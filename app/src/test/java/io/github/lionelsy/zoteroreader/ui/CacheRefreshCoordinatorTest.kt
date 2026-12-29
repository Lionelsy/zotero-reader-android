package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Behaviour tests for [CacheRefreshCoordinator] and [publishOpenedPdfOutcome]: one effective
 * request runs at most one cache-stats scan plus one single-pass offline scan (each row and each
 * cached state is probed once and missing parent keys are batch-loaded once), only the newest
 * generation may clean stale pointers, publish stats/keys or drop unreadable states, and a
 * combined request superseded before it starts still carries its pending stats scan into the
 * winning generation. All scheduling is virtual (`runTest` with `StandardTestDispatcher` on the
 * same scheduler); no real delays, files or background threads are involved.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CacheRefreshCoordinatorTest {

    private fun readableRow(key: String, parentKey: String? = null): AttachmentEntity =
        AttachmentEntity(key = key, parentItemKey = parentKey)

    private fun staleRow(key: String, path: String, parentKey: String? = null): AttachmentEntity =
        AttachmentEntity(key = key, parentItemKey = parentKey, localCachePath = path)

    private fun cachedState(key: String, sizeBytes: Long = 10L): DownloadState.Cached =
        DownloadState.Cached(
            attachmentKey = key,
            localFile = File("/cache/$key.pdf"),
            sizeBytes = sizeBytes
        )

    /**
     * Coordinator fixture with count-recording callbacks and scripted loader results. The test
     * scope is the coordinator scope and the IO dispatcher is a [StandardTestDispatcher] sharing
     * its scheduler, so `advanceUntilIdle()` drives every step deterministically.
     */
    private class Harness(scope: TestScope, cancelSuperseded: Boolean = true) {
        var statsCalls = 0
        var loadRowsCalls = 0
        var rowProbeCalls = 0
        var stateProbeCalls = 0
        var parentBatchCalls = 0
        val parentBatchArgs = mutableListOf<List<String>>()
        val publishStats = mutableListOf<CacheStats>()
        val publishKeys = mutableListOf<OfflineTruthKeys>()
        var dropCalls = 0
        val dropArgs = mutableListOf<List<DownloadState.Cached>>()
        val reReadCalls = mutableListOf<String>()
        val clearCalls = mutableListOf<String>()
        val flagCalls = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()

        var rows: List<AttachmentEntity> = emptyList()
        var states: List<DownloadState.Cached> = emptyList()
        var statsLoader: suspend () -> CacheStats = { CacheStats() }
        var rowsLoader: suspend () -> List<AttachmentEntity> = { rows }
        var rowProbe: (AttachmentEntity) -> Boolean = { true }
        var stateProbe: (DownloadState.Cached) -> Boolean = { true }
        var parentBatchLoader: suspend (List<String>) -> Map<String, String?> = { emptyMap() }
        var reReader: suspend (String) -> AttachmentEntity? = { null }
        var clearPointer: suspend (String, String) -> Int = { _, _ -> 1 }
        var flagRefresher: suspend (String) -> Unit = {}

        val coordinator: CacheRefreshCoordinator = CacheRefreshCoordinator(
            scope = scope,
            ioDispatcher = StandardTestDispatcher(scope.testScheduler),
            loadCacheStats = {
                statsCalls++
                statsLoader()
            },
            loadCachedRows = {
                loadRowsCalls++
                rowsLoader()
            },
            loadCachedStates = { states },
            rowReadable = { row ->
                rowProbeCalls++
                rowProbe(row)
            },
            cachedFileReadable = { state ->
                stateProbeCalls++
                stateProbe(state)
            },
            loadParentItemKeys = { keys ->
                parentBatchCalls++
                parentBatchArgs += keys.toList()
                parentBatchLoader(keys)
            },
            reReadRow = { key ->
                reReadCalls += key
                reReader(key)
            },
            clearStalePointerIfPathMatches = { key, path ->
                clearCalls += "$key:$path"
                clearPointer(key, path)
            },
            refreshParentAttachmentFlags = { parentKey ->
                flagCalls += parentKey
                flagRefresher(parentKey)
            },
            publishCacheStats = { stats -> publishStats += stats },
            publishOfflineKeys = { keys -> publishKeys += keys },
            dropUnreadableStates = { unreadable ->
                dropCalls++
                dropArgs += unreadable.toList()
            },
            onError = { error -> errors += error },
            cancelSuperseded = cancelSuperseded
        )
    }

    @Test
    fun singleCombinedRequestScansOnceAndPublishesOnce() = runTest {
        val h = Harness(this)
        val stats = CacheStats(
            totalBytes = 4096L,
            fileCount = 4,
            cacheDirectoryPath = "/cache"
        )
        val r1 = readableRow("R1", parentKey = "I1")
        val r2 = readableRow("R2")
        val s1 = cachedState("R1")
        val sBad = cachedState("S_BAD")
        h.rows = listOf(r1, r2)
        h.states = listOf(s1, sBad)
        h.statsLoader = { stats }
        h.rowProbe = { true }
        h.stateProbe = { state -> state.attachmentKey == "R1" }

        h.coordinator.request(includeStats = true)
        advanceUntilIdle()

        assertEquals(1, h.statsCalls)
        assertEquals(1, h.loadRowsCalls)
        assertEquals(2, h.rowProbeCalls)
        assertEquals(2, h.stateProbeCalls)
        assertEquals(0, h.parentBatchCalls)
        assertEquals(listOf(stats), h.publishStats)
        assertEquals(
            listOf(OfflineTruthKeys(setOf("R1", "R2"), setOf("I1"))),
            h.publishKeys
        )
        assertEquals(1, h.dropCalls)
        assertEquals(listOf(listOf(sBad)), h.dropArgs)
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun combinedRequestWithMissingStatesBatchesParentLookupOnce() = runTest {
        val h = Harness(this)
        val m1 = cachedState("M1")
        val m2 = cachedState("M2")
        val m3 = cachedState("M3")
        h.rows = emptyList()
        h.states = listOf(m1, m2, m3)
        h.stateProbe = { true }
        h.parentBatchLoader = { keys ->
            val resolved = HashMap<String, String?>()
            for (key in keys) {
                resolved[key] = when (key) {
                    "M1" -> "I1"
                    "M2" -> null
                    "M3" -> "I3"
                    else -> null
                }
            }
            resolved
        }

        h.coordinator.request(includeStats = true)
        advanceUntilIdle()

        assertEquals(1, h.parentBatchCalls)
        assertEquals(listOf(listOf("M1", "M2", "M3")), h.parentBatchArgs)
        assertEquals(0, h.rowProbeCalls)
        assertEquals(3, h.stateProbeCalls)
        assertEquals(
            listOf(OfflineTruthKeys(setOf("M1", "M2", "M3"), setOf("I1", "I3"))),
            h.publishKeys
        )
        assertEquals(1, h.dropCalls)
        assertEquals(listOf(emptyList<DownloadState.Cached>()), h.dropArgs)
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun combinedRequestWithoutMissingStatesSkipsParentBatch() = runTest {
        val h = Harness(this)
        val row = readableRow("R1", parentKey = "I1")
        val state = cachedState("R1")
        h.rows = listOf(row)
        h.states = listOf(state)
        h.rowProbe = { true }
        h.stateProbe = { true }

        h.coordinator.request(includeStats = true)
        advanceUntilIdle()

        assertEquals(0, h.parentBatchCalls)
        assertEquals(
            listOf(OfflineTruthKeys(setOf("R1"), setOf("I1"))),
            h.publishKeys
        )
        assertEquals(1, h.dropCalls)
        assertEquals(listOf(emptyList<DownloadState.Cached>()), h.dropArgs)
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun offlineOnlyRequestSkipsStatsTraversal() = runTest {
        val h = Harness(this)
        val row = readableRow("R1", parentKey = "I1")
        h.rows = listOf(row)
        h.rowProbe = { true }

        h.coordinator.request(includeStats = false)
        advanceUntilIdle()

        assertEquals(0, h.statsCalls)
        assertTrue(h.publishStats.isEmpty())
        assertEquals(1, h.loadRowsCalls)
        assertEquals(
            listOf(OfflineTruthKeys(setOf("R1"), setOf("I1"))),
            h.publishKeys
        )
        assertEquals(1, h.dropCalls)
        assertEquals(1, h.rowProbeCalls)
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun statsFailureIsReportedButOfflineKeysStillPublish() = runTest {
        val h = Harness(this)
        val boom = IllegalStateException("boom")
        val row = readableRow("R1", parentKey = "I1")
        h.rows = listOf(row)
        h.rowProbe = { true }
        h.statsLoader = { throw boom }

        h.coordinator.request(includeStats = true)
        advanceUntilIdle()

        assertEquals(1, h.statsCalls)
        assertEquals(1, h.errors.size)
        assertSame(boom, h.errors.single())
        assertTrue(h.publishStats.isEmpty())
        assertEquals(
            listOf(OfflineTruthKeys(setOf("R1"), setOf("I1"))),
            h.publishKeys
        )
        assertEquals(1, h.dropCalls)
        assertTrue(h.dropArgs.single().isEmpty())
    }

    @Test
    fun newerRequestCancelsSupersededJobBeforeItScans() = runTest {
        val h = Harness(this)
        val statsA = CacheStats(totalBytes = 100L, fileCount = 1, cacheDirectoryPath = "/cache-a")
        val statsB = CacheStats(totalBytes = 200L, fileCount = 2, cacheDirectoryPath = "/cache-b")
        val gate = CompletableDeferred<Unit>()
        val rowsA = listOf(readableRow("A1", parentKey = "IA"))
        val rowsB = emptyList<AttachmentEntity>()
        val mB = cachedState("M_B")
        val sBad = cachedState("S_BAD")
        var statsCall = 0
        var rowsCall = 0
        var aAwaitCancelled = false
        h.statsLoader = {
            statsCall++
            if (statsCall == 1) statsA else statsB
        }
        h.rowsLoader = {
            rowsCall++
            if (rowsCall == 1) {
                try {
                    gate.await()
                } catch (error: CancellationException) {
                    aAwaitCancelled = true
                    throw error
                }
                rowsA
            } else {
                rowsB
            }
        }
        h.states = listOf(mB, sBad)
        h.rowProbe = { true }
        h.stateProbe = { state -> state.attachmentKey == "M_B" }
        h.parentBatchLoader = { keys ->
            val resolved = HashMap<String, String?>()
            for (key in keys) resolved[key] = if (key == "M_B") "IB" else null
            resolved
        }

        val idA = h.coordinator.request(includeStats = true)
        advanceUntilIdle()
        assertEquals(1, h.statsCalls)
        assertEquals(1, h.loadRowsCalls)
        assertEquals(0, h.rowProbeCalls)
        assertEquals(0, h.stateProbeCalls)
        assertEquals(0, h.parentBatchCalls)
        assertTrue(h.coordinator.isCurrent(idA))
        assertTrue(h.publishStats.isEmpty())
        assertTrue(h.publishKeys.isEmpty())
        assertEquals(0, h.dropCalls)

        val idB = h.coordinator.request(includeStats = true)
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(aAwaitCancelled)
        assertFalse(h.coordinator.isCurrent(idA))
        assertTrue(h.coordinator.isCurrent(idB))
        assertEquals(2, h.statsCalls)
        assertEquals(2, h.loadRowsCalls)
        assertEquals(0, h.rowProbeCalls)
        assertEquals(2, h.stateProbeCalls)
        assertEquals(1, h.parentBatchCalls)
        assertEquals(listOf(listOf("M_B")), h.parentBatchArgs)
        assertEquals(listOf(statsB), h.publishStats)
        assertEquals(
            listOf(OfflineTruthKeys(setOf("M_B"), setOf("IB"))),
            h.publishKeys
        )
        assertEquals(1, h.dropCalls)
        assertEquals(listOf(listOf(sBad)), h.dropArgs)
        assertTrue(h.clearCalls.isEmpty())
        assertTrue(h.flagCalls.isEmpty())
        assertTrue(h.reReadCalls.isEmpty())
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun supersededGenerationNeverPublishesStatsKeysOrDropsAndSkipsCleanup() = runTest {
        val h = Harness(this, cancelSuperseded = false)
        val staleS1 = staleRow("S1", path = "P", parentKey = "P_1")
        val readableB = readableRow("RB", parentKey = "IB")
        val badB = cachedState("S_BAD")
        val statsA = CacheStats(totalBytes = 100L, fileCount = 1, cacheDirectoryPath = "/cache-a")
        val statsB = CacheStats(totalBytes = 200L, fileCount = 2, cacheDirectoryPath = "/cache-b")
        val reReadGate = CompletableDeferred<Unit>()
        var statsCall = 0
        var rowsCall = 0
        h.statsLoader = {
            statsCall++
            if (statsCall == 1) statsA else statsB
        }
        h.rowsLoader = {
            rowsCall++
            if (rowsCall == 1) listOf(staleS1) else listOf(readableB)
        }
        h.states = emptyList()
        h.rowProbe = { row -> row.key == "RB" }
        h.stateProbe = { false }
        h.reReader = { key ->
            if (key == "S1") {
                reReadGate.await()
                staleS1
            } else {
                null
            }
        }
        h.clearPointer = { _, _ -> 1 }

        val idA = h.coordinator.request(includeStats = true)
        advanceUntilIdle()
        assertEquals(1, h.statsCalls)
        assertEquals(1, h.loadRowsCalls)
        assertEquals(1, h.rowProbeCalls)
        assertEquals(listOf("S1"), h.reReadCalls)
        assertTrue(h.publishStats.isEmpty())
        assertTrue(h.publishKeys.isEmpty())
        assertEquals(0, h.dropCalls)

        // B's scan carries the single unreadable state while A is still suspended in cleanup.
        h.states = listOf(badB)
        val idB = h.coordinator.request(includeStats = true)
        advanceUntilIdle()
        assertFalse(h.coordinator.isCurrent(idA))
        assertTrue(h.coordinator.isCurrent(idB))
        assertEquals(listOf(statsB), h.publishStats)
        assertEquals(listOf(OfflineTruthKeys(setOf("RB"), setOf("IB"))), h.publishKeys)
        assertEquals(1, h.dropCalls)

        reReadGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(statsB), h.publishStats)
        assertEquals(listOf(OfflineTruthKeys(setOf("RB"), setOf("IB"))), h.publishKeys)
        assertEquals(1, h.dropCalls)
        assertEquals(listOf(listOf(badB)), h.dropArgs)
        assertTrue(h.clearCalls.isEmpty())
        assertTrue(h.flagCalls.isEmpty())
        assertEquals(2, h.statsCalls)
        assertEquals(2, h.loadRowsCalls)
        assertEquals(2, h.rowProbeCalls)
        assertEquals(1, h.stateProbeCalls)
        assertEquals(0, h.parentBatchCalls)
        assertEquals(listOf("S1"), h.reReadCalls)
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun supersededProbeStopsMidCleanupWithoutPublishingOrDropping() = runTest {
        val h = Harness(this)
        val staleS1 = staleRow("S1", path = "/cache/S1.pdf", parentKey = "P_1")
        val staleS2 = staleRow("S2", path = "/cache/S2.pdf", parentKey = "P_2")
        val statsA = CacheStats(totalBytes = 100L, fileCount = 1, cacheDirectoryPath = "/cache-a")
        val statsB = CacheStats(totalBytes = 200L, fileCount = 2, cacheDirectoryPath = "/cache-b")
        val reReadGate = CompletableDeferred<Unit>()
        var statsCall = 0
        var rowsCall = 0
        h.statsLoader = {
            statsCall++
            if (statsCall == 1) statsA else statsB
        }
        h.rowsLoader = {
            rowsCall++
            if (rowsCall == 1) listOf(staleS1, staleS2) else emptyList()
        }
        h.states = emptyList()
        h.rowProbe = { false }
        h.stateProbe = { false }
        h.reReader = { key ->
            if (key == "S2") {
                reReadGate.await()
                staleS2
            } else {
                staleS1
            }
        }
        h.clearPointer = { key, _ -> if (key == "S1") 1 else 0 }

        val idA = h.coordinator.request(includeStats = true)
        advanceUntilIdle()
        assertEquals(listOf("S1:/cache/S1.pdf"), h.clearCalls)
        assertEquals(listOf("P_1"), h.flagCalls)
        assertEquals(listOf("S1", "S2"), h.reReadCalls)
        assertTrue(h.publishStats.isEmpty())
        assertTrue(h.publishKeys.isEmpty())
        assertEquals(0, h.dropCalls)

        val idB = h.coordinator.request(includeStats = true)
        assertFalse(h.coordinator.isCurrent(idA))
        assertTrue(h.coordinator.isCurrent(idB))
        reReadGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("S1:/cache/S1.pdf"), h.clearCalls)
        assertEquals(listOf("P_1"), h.flagCalls)
        assertEquals(listOf(statsB), h.publishStats)
        assertEquals(
            listOf(OfflineTruthKeys(emptySet<String>(), emptySet<String>())),
            h.publishKeys
        )
        assertEquals(1, h.dropCalls)
        assertEquals(listOf(emptyList<DownloadState.Cached>()), h.dropArgs)
        assertEquals(listOf("S1", "S2"), h.reReadCalls)
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun generationRecheckAfterReReadBlocksSamePathNewCommitClear() = runTest {
        val h = Harness(this, cancelSuperseded = false)
        val stale = staleRow("K", path = "P", parentKey = "I_K")
        val newRow = AttachmentEntity(key = "K", parentItemKey = "I_K", localCachePath = "P")
        val statsA = CacheStats(totalBytes = 100L, fileCount = 1, cacheDirectoryPath = "/cache-a")
        val statsB = CacheStats(totalBytes = 200L, fileCount = 2, cacheDirectoryPath = "/cache-b")
        val reReadGate = CompletableDeferred<Unit>()
        var statsCall = 0
        var rowsCall = 0
        h.statsLoader = {
            statsCall++
            if (statsCall == 1) statsA else statsB
        }
        h.rowsLoader = {
            rowsCall++
            if (rowsCall == 1) listOf(stale) else listOf(newRow)
        }
        h.states = emptyList()
        h.rowProbe = { row -> row === newRow }
        h.stateProbe = { false }
        h.reReader = { key ->
            if (key == "K") {
                reReadGate.await()
                stale
            } else {
                null
            }
        }
        h.clearPointer = { _, _ -> 1 }

        val idA = h.coordinator.request(includeStats = true)
        advanceUntilIdle()
        assertEquals(listOf("K"), h.reReadCalls)
        assertTrue(h.publishStats.isEmpty())
        assertTrue(h.publishKeys.isEmpty())

        // A same-path new commit lands while A is suspended in the re-read of the stale row.
        val idB = h.coordinator.request(includeStats = true)
        advanceUntilIdle()
        assertFalse(h.coordinator.isCurrent(idA))
        assertTrue(h.coordinator.isCurrent(idB))
        assertEquals(listOf(statsB), h.publishStats)
        assertEquals(listOf(OfflineTruthKeys(setOf("K"), setOf("I_K"))), h.publishKeys)
        assertEquals(1, h.dropCalls)

        reReadGate.complete(Unit)
        advanceUntilIdle()

        assertTrue(h.clearCalls.isEmpty())
        assertTrue(h.flagCalls.isEmpty())
        assertEquals(listOf(OfflineTruthKeys(setOf("K"), setOf("I_K"))), h.publishKeys)
        assertEquals(listOf(statsB), h.publishStats)
        assertEquals(1, h.dropCalls)
        assertEquals(listOf(emptyList<DownloadState.Cached>()), h.dropArgs)
        assertEquals(2, h.statsCalls)
        assertEquals(2, h.loadRowsCalls)
        assertEquals(2, h.rowProbeCalls)
        assertEquals(listOf("K"), h.reReadCalls)
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun cleanupSkipsClearingWhenReReadShowsNewPathOrReadableFile() = runTest {
        val h = Harness(this)
        val k1 = staleRow("K1", path = "P1", parentKey = "P_1")
        val k2 = staleRow("K2", path = "P2", parentKey = "P_2")
        val k3 = staleRow("K3", path = "P3", parentKey = "P_3")
        val k1NewPath = AttachmentEntity(key = "K1", parentItemKey = "P_1", localCachePath = "P1_NEW")
        val k2Readable = AttachmentEntity(key = "K2", parentItemKey = "P_2", localCachePath = "P2")
        h.rows = listOf(k1, k2, k3)
        h.rowProbe = { row -> row === k2Readable }
        h.stateProbe = { false }
        h.reReader = { key ->
            when (key) {
                "K1" -> k1NewPath
                "K2" -> k2Readable
                "K3" -> k3
                else -> null
            }
        }
        h.clearPointer = { _, _ -> 1 }

        h.coordinator.request(includeStats = true)
        advanceUntilIdle()

        assertEquals(listOf("K1", "K2", "K3"), h.reReadCalls)
        assertEquals(listOf("K3:P3"), h.clearCalls)
        assertEquals(listOf("P_3"), h.flagCalls)
        assertEquals(6, h.rowProbeCalls)
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun conditionalClearReturningZeroDoesNotRefreshFlags() = runTest {
        val h = Harness(this)
        val k1 = staleRow("K1", path = "P1", parentKey = "P_1")
        val k2 = staleRow("K2", path = "P2", parentKey = "P_2")
        val k3 = staleRow("K3", path = "P3", parentKey = null)
        h.rows = listOf(k1, k2, k3)
        h.rowProbe = { false }
        h.stateProbe = { false }
        h.reReader = { key ->
            when (key) {
                "K1" -> k1
                "K2" -> k2
                "K3" -> k3
                else -> null
            }
        }
        h.clearPointer = { key, _ ->
            when (key) {
                "K1" -> 0
                "K2" -> 2
                "K3" -> 1
                else -> 0
            }
        }

        h.coordinator.request(includeStats = true)
        advanceUntilIdle()

        assertEquals(listOf("K1", "K2", "K3"), h.reReadCalls)
        assertEquals(listOf("K1:P1", "K2:P2", "K3:P3"), h.clearCalls)
        assertEquals(listOf("P_2"), h.flagCalls)
        assertTrue(h.errors.isEmpty())
    }

    @Test
    fun backToBackRequestsYieldOnePublishedScan() = runTest {
        // Two combined requests issued before the dispatcher runs: the second supersedes the first.
        val stats1 = CacheStats(totalBytes = 512L, fileCount = 2, cacheDirectoryPath = "/cache")
        val first = Harness(this)
        val firstRow = readableRow("R1", parentKey = "I1")
        val firstOkState = cachedState("R1")
        val firstBadState = cachedState("S_BAD")
        first.rows = listOf(firstRow)
        first.states = listOf(firstOkState, firstBadState)
        first.statsLoader = { stats1 }
        first.rowProbe = { true }
        first.stateProbe = { state -> state.attachmentKey == "R1" }

        first.coordinator.request(includeStats = true)
        first.coordinator.request(includeStats = true)
        advanceUntilIdle()

        assertEquals(1, first.statsCalls)
        assertEquals(1, first.loadRowsCalls)
        assertEquals(listOf(stats1), first.publishStats)
        assertEquals(
            listOf(OfflineTruthKeys(setOf("R1"), setOf("I1"))),
            first.publishKeys
        )
        assertEquals(1, first.dropCalls)
        assertEquals(listOf(listOf(firstBadState)), first.dropArgs)
        assertTrue(first.errors.isEmpty())

        // A combined request superseded before it starts carries its pending stats scan into the
        // winning offline request; the latch is cleared once that generation publishes.
        val stats2 = CacheStats(totalBytes = 900L, fileCount = 3, cacheDirectoryPath = "/cache")
        val second = Harness(this)
        val statsGate = CompletableDeferred<Unit>()
        val secondRow = readableRow("RB", parentKey = "IB")
        val keys2 = OfflineTruthKeys(setOf("RB"), setOf("IB"))
        second.rows = listOf(secondRow)
        second.statsLoader = {
            statsGate.await()
            stats2
        }
        second.rowProbe = { true }

        second.coordinator.request(includeStats = true)
        second.coordinator.request(includeStats = false)
        advanceUntilIdle()
        assertEquals(1, second.statsCalls)
        assertEquals(0, second.loadRowsCalls)
        assertTrue(second.publishStats.isEmpty())
        assertTrue(second.publishKeys.isEmpty())
        assertEquals(0, second.dropCalls)

        statsGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, second.statsCalls)
        assertEquals(listOf(stats2), second.publishStats)
        assertEquals(1, second.loadRowsCalls)
        assertEquals(listOf(keys2), second.publishKeys)
        assertEquals(1, second.dropCalls)
        assertEquals(listOf(emptyList<DownloadState.Cached>()), second.dropArgs)

        second.coordinator.request(includeStats = false)
        advanceUntilIdle()
        assertEquals(1, second.statsCalls)
        assertEquals(2, second.loadRowsCalls)
        assertEquals(listOf(keys2, keys2), second.publishKeys)
        assertEquals(2, second.dropCalls)
        assertTrue(second.errors.isEmpty())
    }

    @Test
    fun verifiedAndUnverifiedOpenEventsRunOneCombinedScanEachAndAbandonedNone() = runTest {
        val scope = this
        fun harness(): Harness = Harness(scope).apply {
            rows = listOf(readableRow("R1", parentKey = "I1"))
            rowProbe = { true }
        }
        val expectedKeys = OfflineTruthKeys(setOf("R1"), setOf("I1"))

        val verified = harness()
        var verifiedCallbacks = 0
        val verifiedResult = publishOpenedPdfOutcome(
            publish = { PdfOpenPublishOutcome.Verified },
            onVerified = { verifiedCallbacks++ },
            refreshCache = { verified.coordinator.request(includeStats = true) }
        )
        advanceUntilIdle()
        assertTrue(verifiedResult)
        assertEquals(1, verifiedCallbacks)
        assertEquals(1, verified.statsCalls)
        assertEquals(1, verified.loadRowsCalls)
        assertEquals(listOf(expectedKeys), verified.publishKeys)
        assertEquals(1, verified.dropCalls)

        val unverified = harness()
        var unverifiedCallbacks = 0
        val unverifiedResult = publishOpenedPdfOutcome(
            publish = { PdfOpenPublishOutcome.Unverified },
            onVerified = { unverifiedCallbacks++ },
            refreshCache = { unverified.coordinator.request(includeStats = true) }
        )
        advanceUntilIdle()
        assertTrue(unverifiedResult)
        assertEquals(0, unverifiedCallbacks)
        assertEquals(1, unverified.statsCalls)
        assertEquals(1, unverified.loadRowsCalls)
        assertEquals(listOf(expectedKeys), unverified.publishKeys)
        assertEquals(1, unverified.dropCalls)

        val abandoned = harness()
        var abandonedCallbacks = 0
        val abandonedResult = publishOpenedPdfOutcome(
            publish = { PdfOpenPublishOutcome.Abandoned },
            onVerified = { abandonedCallbacks++ },
            refreshCache = { abandoned.coordinator.request(includeStats = true) }
        )
        advanceUntilIdle()
        assertFalse(abandonedResult)
        assertEquals(0, abandonedCallbacks)
        assertEquals(0, abandoned.statsCalls)
        assertEquals(0, abandoned.loadRowsCalls)
        assertTrue(abandoned.publishKeys.isEmpty())
        assertEquals(0, abandoned.dropCalls)
    }
}
