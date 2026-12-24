package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.ItemFtsEntity
import io.github.lionelsy.zoteroreader.data.db.ItemTagEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.SyncStage
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Baseline-red behaviour tests for P1-6 (FTS repair after an interrupted full sync): R1-R8.
 *
 * Red at baseline `bccf882` with the test-only prep applied to
 * [ZoteroSyncRepositoryTest.FakeLibraryDao] (`internal` + `rebuildFailures`,
 * `pendingMarkerCheckCalls`, `failPendingMarkerCheckOnCall`, `failNextPendingMarkerCheckWith`).
 * These tests only use baseline symbols plus those prep fields; the green-phase C2 author appends
 * the rollback, recovery, helper and cancellation tests to this file.
 *
 * Every fixture's credentials are set explicitly in [setUp] (`prefs.zoteroApiKey = "RO_KEY"`,
 * `prefs.zoteroUserId = "123456"`), so no test can fall out early at the key/cooldown/VALIDATING
 * paths instead of at its target assertion. The process-wide [SafeCrashRecorder] ring is cleared in
 * [setUp] and in every test's `finally`.
 */
class FtsRepairAfterInterruptTest {

    private lateinit var strings: ResourceFileAppStrings
    private lateinit var server: MockWebServer
    private lateinit var dao: ZoteroSyncRepositoryTest.FakeLibraryDao
    private lateinit var prefs: AppPreferences
    private var fakeNow: Long = 1_741_000_000_000L

    @Before
    fun setUp() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        server = MockWebServer()
        server.start()
        dao = ZoteroSyncRepositoryTest.FakeLibraryDao()
        prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings())
        strings = ResourceFileAppStrings()
        fakeNow = 1_741_000_000_000L
        prefs.zoteroApiKey = "RO_KEY"
        prefs.zoteroUserId = "123456"
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // -------------------------------------------------------------------------
    // R1: the leading pending-marker rebuild (472) fails; the repair must not retry in the run.
    // -------------------------------------------------------------------------

    @Test
    fun fullSyncTopPendingRebuildFails_repairDoesNotRetrySameRun() = runBlocking {
        try {
            // 472 fails before any request; the 500 dispatcher only keeps the test from blocking
            // on an empty MockWebServer queue if a regression ever issues a request.
            server.dispatcher = unexpectedRequestDispatcher()
            dao.ftsRebuildPending = true
            dao.rebuildFailures += IllegalStateException("simulated fts failure")
            val repo = failFastRepository()

            val result = withTimeout(10_000L) { repo.syncLibraryWithResult(forceFullSync = false) }

            assertEquals(1, dao.rebuildFtsCalls)
            assertTrue(dao.ftsRebuildPending)
            assertTrue(result.isFailure)
            assertNotNull(result.exceptionOrNull())
            assertNotNull(dao.getSyncState()?.lastError)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // R2: the end-of-full-sync rebuild (894) fails; batches already committed the marker.
    // -------------------------------------------------------------------------

    @Test
    fun fullSyncEndRebuildFails_repairDoesNotRetrySameRun() = runBlocking {
        try {
            val keys = (1..50).map { "KEY%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(50, "[]"))
            server.enqueue(emptyDeletedResponse(50))
            server.enqueue(jsonResponse(50, versionsJson(keys)))
            server.enqueue(jsonResponse(50, batchBody(keys, versionOf)))
            dao.rebuildFailures += IllegalStateException("simulated end rebuild failure")
            val repo = createRepository()

            val result = withTimeout(10_000L) { repo.syncLibraryWithResult(forceFullSync = true) }

            assertTrue(result.isFailure)
            assertEquals(1, dao.rebuildFtsCalls)
            assertTrue(dao.ftsRebuildPending)
            assertEquals(50, dao.items.size)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // R3: live (997) repair rebuild is cancelled -> CE propagates with cancel cleanup state.
    // -------------------------------------------------------------------------

    @Test
    fun failedFullSyncRepairCancellation_propagatesOnLivePath() = runBlocking {
        try {
            val keys = (1..60).map { "FLR%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(60, "[]"))
            server.enqueue(emptyDeletedResponse(60))
            server.enqueue(jsonResponse(60, versionsJson(keys)))
            server.enqueue(jsonResponse(60, batchBody(keys.take(50), versionOf)))
            server.enqueue(
                MockResponse()
                    .setResponseCode(500)
                    .addHeader("Last-Modified-Version", "60")
                    .setBody("network down")
            )
            val repo = failFastRepository()
            dao.failNextClearWith = CancellationException("SENTINEL_REPAIR_CE")

            val thrown = runCatching {
                withTimeout(10_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
            }.exceptionOrNull()

            assertTrue(thrown is CancellationException)
            assertTrue(thrown?.message.orEmpty().contains("SENTINEL_REPAIR_CE"))
            assertFalse(repo.syncProgress.value.isRunning)
            assertNotEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertEquals(1, dao.rebuildFtsCalls)
            assertTrue(dao.ftsRebuildPending)
            assertTrue(
                SafeCrashRecorder.getRecentNonFatals().none {
                    it.contains("[zotero_fts_repair_after_interrupt]")
                }
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // R4: live repair rebuild fails with OOM -> fixed diagnostic, original error stays observable.
    // -------------------------------------------------------------------------

    @Test
    fun failedFullSyncRepairFailure_recordsFixedDiagnosticWithoutMaskingOriginalError() = runBlocking {
        try {
            val keys = (1..60).map { "FLR%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(60, "[]"))
            server.enqueue(emptyDeletedResponse(60))
            server.enqueue(jsonResponse(60, versionsJson(keys)))
            server.enqueue(jsonResponse(60, batchBody(keys.take(50), versionOf)))
            server.enqueue(
                MockResponse()
                    .setResponseCode(500)
                    .addHeader("Last-Modified-Version", "60")
                    .setBody("network down")
            )
            val repo = failFastRepository()
            dao.failNextClearWith = OutOfMemoryError("SENTINEL_REPAIR_OOM")

            val result = withTimeout(10_000L) { repo.syncLibraryWithResult(forceFullSync = false) }

            assertTrue(result.isFailure)
            val resultMessage = result.exceptionOrNull()?.message.orEmpty()
            val state = dao.getSyncState()!!
            assertFalse(resultMessage.contains("deferred FTS repair failed"))
            assertFalse(resultMessage.contains("SENTINEL_REPAIR_OOM"))
            assertFalse(state.lastError.orEmpty().contains("deferred FTS repair failed"))
            assertFalse(state.lastError.orEmpty().contains("SENTINEL_REPAIR_OOM"))
            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(
                recentNonFatals.any {
                    it.contains("[zotero_fts_repair_after_interrupt]") &&
                        it.contains("java.lang.IllegalStateException: deferred FTS repair failed")
                }
            )
            assertTrue(recentNonFatals.none { it.contains("SENTINEL_REPAIR_OOM") })
            assertEquals(1, dao.rebuildFtsCalls)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // R5: cancel (982) path repair fails with OOM -> original CE kept + fixed diagnostic recorded.
    // -------------------------------------------------------------------------

    @Test
    fun cancelledFullSyncRepairFailure_keepsOriginalCancelRecordsFixedDiagnostic() = runBlocking {
        try {
            val keys = (1..60).map { "CMC%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(60, "[]"))
            server.enqueue(emptyDeletedResponse(60))
            server.enqueue(jsonResponse(60, versionsJson(keys)))
            server.enqueue(jsonResponse(60, batchBody(keys.take(50), versionOf)))
            dao.cancelAfterPersistCommit = true
            dao.failNextClearWith = OutOfMemoryError("SENTINEL_REPAIR_OOM")
            val repo = failFastRepository()

            val thrown = runCatching {
                withTimeout(10_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
            }.exceptionOrNull()

            assertTrue(thrown is CancellationException)
            assertTrue(thrown?.message.orEmpty().contains("simulated cancellation after batch commit"))
            assertFalse(repo.syncProgress.value.isRunning)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertEquals(1, dao.rebuildFtsCalls)
            assertTrue(dao.ftsRebuildPending)
            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(
                recentNonFatals.any {
                    it.contains("[zotero_fts_repair_after_interrupt]") &&
                        it.contains("java.lang.IllegalStateException: deferred FTS repair failed")
                }
            )
            assertTrue(recentNonFatals.none { it.contains("SENTINEL_REPAIR_OOM") })
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // R6: the failed rebuild is not retried in the same run; the next run repairs and clears.
    // -------------------------------------------------------------------------

    @Test
    fun rebuildFailureNotRetriedSameRun_butNextRunRetriesAndClearsMarker() = runBlocking {
        try {
            val keys = (1..50).map { "KEY%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(50, "[]"))
            server.enqueue(emptyDeletedResponse(50))
            server.enqueue(jsonResponse(50, versionsJson(keys)))
            server.enqueue(jsonResponse(50, batchBody(keys, versionOf)))
            dao.rebuildFailures += IllegalStateException("simulated end rebuild failure")
            val repo1 = createRepository()

            val first = withTimeout(10_000L) { repo1.syncLibraryWithResult(forceFullSync = true) }

            assertTrue(first.isFailure)
            assertEquals(1, dao.rebuildFtsCalls)
            assertTrue(dao.ftsRebuildPending)

            server.enqueue(jsonResponse(50, "[]"))
            server.enqueue(emptyDeletedResponse(50))
            server.enqueue(jsonResponse(50, "{}"))
            val repo2 = failFastRepository()

            val second = withTimeout(10_000L) { repo2.syncLibraryWithResult(forceFullSync = false) }

            assertTrue("run2: ${second.exceptionOrNull()}", second.isSuccess)
            assertEquals(2, dao.rebuildFtsCalls)
            assertFalse(dao.ftsRebuildPending)
            assertEquals(keys.toSet(), dao.ftsEntries.map { it.itemKey }.toSet())
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // R7: the leading rebuild (472) throws CE -> propagates; cancel cleanup must not retry.
    // -------------------------------------------------------------------------

    @Test
    fun topRebuildCancellation_propagatesAndDoesNotRetryInCancelCleanup() = runBlocking {
        try {
            server.dispatcher = unexpectedRequestDispatcher()
            dao.ftsRebuildPending = true
            dao.rebuildFailures += CancellationException("SENTINEL_TOP_REBUILD_CE")
            val repo = failFastRepository()

            val thrown = runCatching {
                withTimeout(10_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
            }.exceptionOrNull()

            assertTrue(thrown is CancellationException)
            assertTrue(thrown?.message.orEmpty().contains("SENTINEL_TOP_REBUILD_CE"))
            assertEquals(1, dao.rebuildFtsCalls)
            assertTrue(dao.ftsRebuildPending)
            assertFalse(repo.syncProgress.value.isRunning)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertTrue(
                SafeCrashRecorder.getRecentNonFatals().none {
                    it.contains("[zotero_fts_repair_after_interrupt]")
                }
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // R8: on the cancel (982) path the repair's marker check throws CE -> original CE + cleanup.
    // -------------------------------------------------------------------------

    @Test
    fun cancelPathMarkerCheckCancellation_keepsOriginalCeAndCleanup() = runBlocking {
        try {
            val keys = (1..60).map { "R8K%05d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(60, "[]"))
            server.enqueue(emptyDeletedResponse(60))
            server.enqueue(jsonResponse(60, versionsJson(keys)))
            server.enqueue(jsonResponse(60, batchBody(keys.take(50), versionOf)))
            dao.cancelAfterPersistCommit = true
            // 472 checks the marker first (call 1); the cancel cleanup's repair is call 2.
            dao.failPendingMarkerCheckOnCall = 2
            dao.failNextPendingMarkerCheckWith = CancellationException("SENTINEL_MARKER_CE")
            val repo = failFastRepository()

            val thrown = runCatching {
                withTimeout(10_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
            }.exceptionOrNull()

            assertTrue(thrown is CancellationException)
            val msg = thrown?.message.orEmpty()
            assertTrue(
                "expected original cancel message, got: $msg",
                msg.contains("simulated cancellation after batch commit")
            )
            assertFalse(msg.contains("SENTINEL_MARKER_CE"))
            assertFalse("cancel cleanup must clear running", repo.syncProgress.value.isRunning)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertEquals(0, dao.rebuildFtsCalls)
            assertEquals(2, dao.pendingMarkerCheckCalls)
            assertTrue(
                SafeCrashRecorder.getRecentNonFatals().none {
                    it.contains("[zotero_fts_repair_after_interrupt]")
                }
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // Green-phase additions (P16 v4 §6.3.4): rollback/recovery, helper, truth table and the
    // normalized `/deleted` apply path.
    // -------------------------------------------------------------------------

    @Test
    fun midInsertRebuildFailure_restoresOldIndexAndMarkerViaFakeSnapshot() = runBlocking {
        try {
            val keys = (1..50).map { "OLD%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(50, "[]"))
            server.enqueue(emptyDeletedResponse(50))
            server.enqueue(jsonResponse(50, versionsJson(keys)))
            server.enqueue(jsonResponse(50, batchBody(keys, versionOf)))
            val oldRow = ItemFtsEntity(
                itemKey = "OLD1",
                title = "Old title",
                creatorsSummary = "Old creators",
                creatorsText = "Old creators text",
                publicationTitle = "Old publication",
                abstractNote = "Old abstract",
                tagsText = "old-tag",
                notesText = "old notes"
            )
            dao.ftsEntries += oldRow
            val oldSnapshot = dao.ftsEntries.toList()
            // The full-sync batch commits the pending marker (maintainFts=false), so the
            // end-of-full-sync rebuild starts with the old row and the marker both present; its
            // fake snapshot has to restore both when the first insert throws.
            dao.failNextRebuildInsertWith = OutOfMemoryError("SENTINEL_INSERT_OOM")
            val repo = failFastRepository()

            val result = withTimeout(10_000L) { repo.syncLibraryWithResult(forceFullSync = true) }

            assertTrue(result.isFailure)
            assertEquals("the failing rebuild must be the single end-of-full-sync rebuild", 1, dao.rebuildFtsCalls)
            assertEquals("472 only checked the marker; repair early-returned on the failed flag", 1, dao.pendingMarkerCheckCalls)
            assertTrue("the first batch insert must have happened before the injected failure", dao.ftsInsertCalls >= 1)
            assertEquals("the transaction snapshot restores the old index rows", oldSnapshot, dao.ftsEntries)
            assertTrue("the transaction snapshot restores the pending marker", dao.ftsRebuildPending)
            assertEquals(50, dao.items.size)
            assertNoRepairDiagnostic()
            val state = dao.getSyncState()!!
            assertFalse(state.lastError.orEmpty().contains("deferred FTS repair failed"))
            assertFalse(state.lastError.orEmpty().contains("SENTINEL_INSERT_OOM"))
            val failureMessage = result.exceptionOrNull()?.message.orEmpty()
            assertFalse(failureMessage.contains("deferred FTS repair failed"))
            assertFalse(failureMessage.contains("SENTINEL_INSERT_OOM"))
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun cancelPath_repairCancellation_keepsOriginalCeAndCleanup() = runBlocking {
        try {
            val keys = (1..60).map { "CPR%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(60, "[]"))
            server.enqueue(emptyDeletedResponse(60))
            server.enqueue(jsonResponse(60, versionsJson(keys)))
            server.enqueue(jsonResponse(60, batchBody(keys.take(50), versionOf)))
            dao.cancelAfterPersistCommit = true
            dao.failNextClearWith = CancellationException("SENTINEL_REPAIR_CE")
            val repo = failFastRepository()

            val thrown = runCatching {
                withTimeout(10_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
            }.exceptionOrNull()

            assertTrue(thrown is CancellationException)
            val message = thrown?.message.orEmpty()
            assertTrue(
                "expected the original cancel message, got: $message",
                message.contains("simulated cancellation after batch commit")
            )
            assertFalse(message.contains("SENTINEL_REPAIR_CE"))
            assertFalse("the 982 cleanup must clear running", repo.syncProgress.value.isRunning)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertEquals(0, repo.syncProgress.value.cooldownSeconds)
            assertNull(repo.syncProgress.value.errorMessage)
            assertEquals(1, dao.rebuildFtsCalls)
            assertEquals(2, dao.pendingMarkerCheckCalls)
            assertTrue("the failed repair leaves the pending marker for the next run", dao.ftsRebuildPending)
            assertNoRepairDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun livePath_markerCheckCancellation_propagatesWithoutDiagnostic() = runBlocking {
        try {
            val keys = (1..60).map { "LMC%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(60, "[]"))
            server.enqueue(emptyDeletedResponse(60))
            server.enqueue(jsonResponse(60, versionsJson(keys)))
            server.enqueue(jsonResponse(60, batchBody(keys.take(50), versionOf)))
            server.enqueue(
                MockResponse()
                    .setResponseCode(500)
                    .addHeader("Last-Modified-Version", "60")
                    .setBody("network down")
            )
            // 472 checks the marker first (call 1); the failure-path repair is call 2.
            dao.failPendingMarkerCheckOnCall = 2
            dao.failNextPendingMarkerCheckWith = CancellationException("SENTINEL_MARKER_CE")
            val repo = failFastRepository()

            val thrown = runCatching {
                withTimeout(10_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
            }.exceptionOrNull()

            assertTrue(thrown is CancellationException)
            assertTrue(thrown?.message.orEmpty().contains("SENTINEL_MARKER_CE"))
            assertEquals(2, dao.pendingMarkerCheckCalls)
            assertEquals(0, dao.rebuildFtsCalls)
            assertFalse("the live-path CE cleanup must clear running", repo.syncProgress.value.isRunning)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertNotEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
            assertEquals("", repo.syncProgress.value.message)
            assertNull("no lastError may be written for a cancelled live-path repair", dao.getSyncState()?.lastError)
            assertNoRepairDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun repairDiagnosticHelper_fixedTagMessageAndOnlyOomSwallowed() {
        try {
            val recorded = mutableListOf<Pair<String, Throwable>>()
            FtsRepairDiagnostics.recordFtsRepairFailure { tag, throwable ->
                recorded.add(tag to throwable)
            }
            assertEquals(1, recorded.size)
            val (tag, fixed) = recorded.single()
            assertEquals("zotero_fts_repair_after_interrupt", tag)
            assertEquals(33, tag.length)
            assertTrue(fixed is IllegalStateException)
            assertEquals("deferred FTS repair failed", fixed.message)
            assertNull("the fixed diagnostic must not chain the raw failure", fixed.cause)

            // Recorder OOM is swallowed: recording must never mask the original failure.
            FtsRepairDiagnostics.recordFtsRepairFailure { _, _ ->
                throw OutOfMemoryError("SENTINEL_RECORDER_OOM")
            }

            val recorderCe = CancellationException("SENTINEL_RECORDER_CE")
            val thrownCe = runCatching {
                FtsRepairDiagnostics.recordFtsRepairFailure { _, _ -> throw recorderCe }
            }.exceptionOrNull()
            assertSame(recorderCe, thrownCe)

            val recorderError = AssertionError("SENTINEL_RECORDER_ASSERTION")
            val thrownError = runCatching {
                FtsRepairDiagnostics.recordFtsRepairFailure { _, _ -> throw recorderError }
            }.exceptionOrNull()
            assertSame(recorderError, thrownError)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun sameRunFailureNotRetried_butSecondRunRepairsAndSucceeds() = runBlocking {
        try {
            val keys = (1..50).map { "GRN%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(50, "[]"))
            server.enqueue(emptyDeletedResponse(50))
            server.enqueue(jsonResponse(50, versionsJson(keys)))
            server.enqueue(jsonResponse(50, batchBody(keys, versionOf)))
            dao.rebuildFailures += IllegalStateException("simulated end rebuild failure")
            val repo1 = failFastRepository()

            val first = withTimeout(10_000L) { repo1.syncLibraryWithResult(forceFullSync = true) }

            assertTrue(first.isFailure)
            assertEquals(1, dao.rebuildFtsCalls)
            assertEquals("only 472 checked the marker; the repair was skipped", 1, dao.pendingMarkerCheckCalls)
            assertTrue(dao.ftsRebuildPending)
            assertEquals(50L, dao.getSyncState()!!.libraryVersion)
            assertTrue(dao.ftsEntries.isEmpty())
            assertNoRepairDiagnostic()

            // A new repository instance stands for a new process: the DAO keeps the persisted
            // marker and batches, while the failed-rebuild flag must not survive the run.
            server.enqueue(jsonResponse(50, "[]"))
            server.enqueue(emptyDeletedResponse(50))
            server.enqueue(jsonResponse(50, "{}"))
            val repo2 = failFastRepository()

            val second = withTimeout(10_000L) { repo2.syncLibraryWithResult(forceFullSync = false) }

            assertTrue("run2: ${second.exceptionOrNull()}", second.isSuccess)
            assertEquals(2, dao.rebuildFtsCalls)
            assertEquals("run2 repaired at 472 and never invoked the repair again", 2, dao.pendingMarkerCheckCalls)
            assertFalse(dao.ftsRebuildPending)
            assertEquals(keys.toSet(), dao.ftsEntries.map { it.itemKey }.toSet())
            assertNoRepairDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun twoConsecutiveFailedRuns_eachRepairFailureRecordedOnce() = runBlocking {
        try {
            val keys = (1..60).map { "TWO%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()

            fun enqueueFailedTwoBatchRun() {
                server.enqueue(jsonResponse(60, "[]"))
                server.enqueue(emptyDeletedResponse(60))
                server.enqueue(jsonResponse(60, versionsJson(keys)))
                server.enqueue(jsonResponse(60, batchBody(keys.take(50), versionOf)))
                server.enqueue(
                    MockResponse()
                        .setResponseCode(500)
                        .addHeader("Last-Modified-Version", "60")
                        .setBody("network down")
                )
            }

            enqueueFailedTwoBatchRun()
            dao.failNextClearWith = OutOfMemoryError("SENTINEL_REPAIR_OOM")
            val first = withTimeout(10_000L) { failFastRepository().syncLibraryWithResult(forceFullSync = false) }

            assertTrue(first.isFailure)
            assertEquals(1, dao.rebuildFtsCalls)
            assertEquals(2, dao.pendingMarkerCheckCalls)
            assertTrue(dao.ftsRebuildPending)
            assertEquals(1, fixedRepairDiagnostics().size)

            // Second independent run: a fresh in-memory library stands for a restarted process,
            // while the process-wide crash ring keeps both runs' diagnostics.
            dao = ZoteroSyncRepositoryTest.FakeLibraryDao()
            enqueueFailedTwoBatchRun()
            dao.failNextClearWith = OutOfMemoryError("SENTINEL_REPAIR_OOM")
            val second = withTimeout(10_000L) { failFastRepository().syncLibraryWithResult(forceFullSync = false) }

            assertTrue(second.isFailure)
            assertEquals(1, dao.rebuildFtsCalls)
            assertEquals(2, dao.pendingMarkerCheckCalls)
            assertTrue(dao.ftsRebuildPending)
            assertEquals(
                "both runs' fixed diagnostics must fit in the 5-entry ring",
                2,
                fixedRepairDiagnostics().size
            )
            assertTrue(SafeCrashRecorder.getRecentNonFatals().none { it.contains("SENTINEL_REPAIR_OOM") })
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun existingDeferredTruthTable() = runBlocking {
        try {
            // (a) Successful full sync: 894 rebuilds once and the repair never runs.
            val keys = (1..50).map { "TBL%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(50, "[]"))
            server.enqueue(emptyDeletedResponse(50))
            server.enqueue(jsonResponse(50, versionsJson(keys)))
            server.enqueue(jsonResponse(50, batchBody(keys, versionOf)))
            val successRepo = failFastRepository()

            val success = withTimeout(10_000L) { successRepo.syncLibraryWithResult(forceFullSync = true) }

            assertTrue("successful full sync: ${success.exceptionOrNull()}", success.isSuccess)
            assertEquals("only 894 rebuilt the whole index", 1, dao.rebuildFtsCalls)
            assertEquals("the success path never invokes the repair marker check", 1, dao.pendingMarkerCheckCalls)
            assertFalse(dao.ftsRebuildPending)
            assertEquals(keys.toSet(), dao.ftsEntries.map { it.itemKey }.toSet())
            assertNoRepairDiagnostic()

            // (b) Live failure with deferred=false and markerPending=false: the repair is invoked
            // but skips the rebuild.
            dao = ZoteroSyncRepositoryTest.FakeLibraryDao()
            server.dispatcher = unexpectedRequestDispatcher()
            val noMarkerRepo = failFastRepository()

            val noMarker = withTimeout(10_000L) { noMarkerRepo.syncLibraryWithResult(forceFullSync = false) }

            assertTrue(noMarker.isFailure)
            assertEquals(0, dao.rebuildFtsCalls)
            assertEquals("472 and the repair each checked the marker once", 2, dao.pendingMarkerCheckCalls)
            assertFalse(dao.ftsRebuildPending)
            assertFalse(noMarkerRepo.syncProgress.value.isRunning)
            assertNoRepairDiagnostic()

            // (c) Live failure with deferred=false but a pending marker: the repair still runs
            // because the committed marker is the fallback. The marker read at 472 throws a
            // non-cancellation error, which pendingFtsRebuildIsNeeded suppresses, so the marker
            // survives until the repair's own check.
            dao = ZoteroSyncRepositoryTest.FakeLibraryDao()
            dao.ftsRebuildPending = true
            dao.failPendingMarkerCheckOnCall = 1
            dao.failNextPendingMarkerCheckWith = IllegalStateException("simulated marker read failure")
            val markerRepo = failFastRepository()

            val markerOnly = withTimeout(10_000L) { markerRepo.syncLibraryWithResult(forceFullSync = false) }

            assertTrue(markerOnly.isFailure)
            assertEquals("the repair rebuilt once from the pending marker", 1, dao.rebuildFtsCalls)
            assertEquals(2, dao.pendingMarkerCheckCalls)
            assertFalse("the repair clears the marker", dao.ftsRebuildPending)
            assertFalse(markerRepo.syncProgress.value.isRunning)
            assertNoRepairDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun endRebuildSuccessThenFinalCommitFailure_doesNotRebuildAgain() = runBlocking {
        try {
            val keys = (1..500).map { "TOP%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.dispatcher = topFirstFullSyncDispatcher(keys, versionOf)
            // Match only the final commit (it carries the active item count); earlier watermark
            // advances during /deleted use the default zero count.
            dao.failUpsertSyncStateWhen = { it.totalItemsSynced == 500 }
            dao.failNextUpsertSyncStateWith = IllegalStateException("SENTINEL_FINAL_COMMIT_FAILURE")
            val repo = createRepository(topFirstEnabled = true).also {
                it.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)
            }

            val result = withTimeout(15_000L) { repo.syncLibraryWithResult(forceFullSync = false) }

            assertTrue(result.isFailure)
            assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
            assertTrue(repo.syncProgress.value.errorMessage.orEmpty().isNotBlank())
            assertEquals("the end rebuild ran once and the commit-window failure must not rebuild again", 1, dao.rebuildFtsCalls)
            assertEquals("leading check + repair marker check only", 2, dao.pendingMarkerCheckCalls)
            assertFalse("the successful end rebuild cleared the marker", dao.ftsRebuildPending)
            assertEquals(500, dao.items.size)
            assertFalse(repo.syncProgress.value.isRunning)
            assertNoRepairDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun endRebuildSuccessThenFinalCommitCancellation_doesNotRebuildAgain() = runBlocking {
        try {
            val keys = (1..500).map { "TPC%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.dispatcher = topFirstFullSyncDispatcher(keys, versionOf)
            dao.failUpsertSyncStateWhen = { it.totalItemsSynced == 500 }
            dao.failNextUpsertSyncStateWith = CancellationException("SENTINEL_FINAL_COMMIT_CE")
            val repo = createRepository(topFirstEnabled = true).also {
                it.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)
            }

            val thrown = runCatching {
                withTimeout(15_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
            }.exceptionOrNull()

            assertTrue("original cancellation must propagate, got: $thrown", thrown is CancellationException)
            assertTrue(thrown?.message.orEmpty().contains("SENTINEL_FINAL_COMMIT_CE"))
            assertEquals("the end rebuild ran once and the cancelled commit must not rebuild again", 1, dao.rebuildFtsCalls)
            assertEquals("leading check + repair marker check only", 2, dao.pendingMarkerCheckCalls)
            assertFalse("the successful end rebuild cleared the marker", dao.ftsRebuildPending)
            assertEquals(500, dao.items.size)
            assertFalse(repo.syncProgress.value.isRunning)
            assertNotEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
            assertNoRepairDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun realJobCancel_repairRebuildCancellation_keepsOriginalCancelAndCleanup() = runBlocking {
        try {
            val keys = (1..60).map { "RJC%04d".format(it) }
            val versionOf = keys.mapIndexed { index, key -> key to index + 1 }.toMap()
            server.enqueue(jsonResponse(60, "[]"))
            server.enqueue(emptyDeletedResponse(60))
            server.enqueue(jsonResponse(60, versionsJson(keys)))
            // The successful first batch asks for a 30 s cooldown, so the second batch parks in a
            // cancellable delay; cancelling there leaves exactly one persisted batch behind.
            server.enqueue(jsonResponse(60, batchBody(keys.take(50), versionOf)).addHeader("Backoff", "30"))
            dao.failNextClearWith = CancellationException("SENTINEL_REPAIR_CE")
            val repo = createRepository(OkHttpClient.Builder().retryOnConnectionFailure(false).build())
            repo.retryPolicy = SyncRetryPolicy(minRequestIntervalMs = 0L)

            var syncReturnedNormally = false
            var thrown: Throwable? = null
            val job = launch(Dispatchers.IO) {
                try {
                    repo.syncLibraryWithResult(forceFullSync = false)
                    syncReturnedNormally = true
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            withTimeout(10_000L) { while (repo.syncProgress.value.currentCount < 50) delay(10L) }
            withTimeout(10_000L) { job.cancelAndJoin() }

            assertTrue("the cancelled sync must be a cancelled Job", job.isCancelled)
            assertTrue("cancellation must propagate through the repository, got: $thrown", thrown is CancellationException)
            assertFalse("a cancelled run must never hand back a sync Result", syncReturnedNormally)
            val message = thrown?.message.orEmpty()
            assertFalse(
                "the repair cancellation must not replace the original cancellation, got: $message",
                message.contains("SENTINEL_REPAIR_CE")
            )
            assertEquals("the cancelled run issued only the first four requests", 4, server.requestCount)
            assertEquals(50, dao.items.size)
            assertEquals(1, dao.rebuildFtsCalls)
            assertEquals(2, dao.pendingMarkerCheckCalls)
            assertTrue("the failed repair leaves the pending marker for the next run", dao.ftsRebuildPending)
            assertFalse("the cancel cleanup must clear running", repo.syncProgress.value.isRunning)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertEquals(0, repo.syncProgress.value.cooldownSeconds)
            assertEquals("", repo.syncProgress.value.message)
            assertNull(repo.syncProgress.value.errorMessage)
            assertNoRepairDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun deletedPathApplyUsesNormalizedRebuildAndMaintainsMask() = runBlocking {
        try {
            // (a) Normalized input ["P2","P1"]: order preserved into markKeysDeleted and the delete
            // chunk. Every listed item key is marked deleted in the same transaction before the
            // rebuild, so the oracle derives its active set from the post-mark state (both gone).
            val p1p2Dao = ZoteroSyncRepositoryTest.FakeLibraryDao()
            p1p2Dao.upsertItems(listOf(fakeItem("P1"), fakeItem("P2")))
            p1p2Dao.upsertNotes(
                listOf(
                    fakeNote("N1", "P1", "Note N1", "first note body"),
                    fakeNote("N2", "P1", "Note N2", "second note body")
                )
            )
            p1p2Dao.upsertItemTags(listOf(ItemTagEntity("P1", "tagP1")))

            p1p2Dao.applyDeletedKeysAndMaintainDerivedState(
                collectionKeys = emptyList(),
                itemKeys = listOf("P2", "P1"),
                maintainFts = true
            )

            assertTrue(p1p2Dao.items.getValue("P2").deleted)
            assertTrue(p1p2Dao.items.getValue("P1").deleted)
            assertEquals(
                "the same uniqueItems list keeps the caller's order into markKeysDeleted and the delete chunk",
                listOf("P2", "P1"),
                p1p2Dao.deleteChunkKeys.single()
            )
            assertEquals(listOf(2), p1p2Dao.deleteChunkSizes)
            assertEquals(1, p1p2Dao.ftsDeleteScanCalls)
            assertEquals(1, p1p2Dao.getActiveItemsForFtsByKeysChunkCalls)
            assertEquals(2, p1p2Dao.maxFtsActiveItemsKeysPerQuery)
            val expectedActiveAfterMark = p1p2Dao.items.values
                .filter { !it.deleted && !it.isTrashed }
                .map { it.key }
            assertTrue("the mark step removes every listed item from the active set", expectedActiveAfterMark.isEmpty())
            assertTrue("only post-mark active items are indexed", p1p2Dao.ftsEntries.isEmpty())
            assertEquals("no active batch means no tags/notes/insert calls", 0, p1p2Dao.ftsInsertCalls)
            assertEquals(0, p1p2Dao.notesPageCalls)
            assertEquals(0, p1p2Dao.maxFtsItemTagsKeysPerQuery)

            // (b) maintainFts=false writes only the pending marker: no delete/active/insert work.
            val maskDao = ZoteroSyncRepositoryTest.FakeLibraryDao()
            maskDao.applyDeletedKeysAndMaintainDerivedState(
                collectionKeys = emptyList(),
                itemKeys = listOf("P9"),
                maintainFts = false
            )
            assertTrue(maskDao.ftsRebuildPending)
            assertEquals(1, maskDao.callLog.count { it == "markFtsRebuildPending" })
            assertTrue(maskDao.deleteChunkKeys.isEmpty())
            assertTrue(maskDao.deleteChunkSizes.isEmpty())
            assertEquals(0, maskDao.ftsDeleteScanCalls)
            assertEquals(0, maskDao.getActiveItemsForFtsByKeysChunkCalls)
            assertEquals(0, maskDao.ftsInsertCalls)
            assertEquals(0, maskDao.notesPageCalls)

            // (c) Empty keys with maintainFts=false do not write the marker.
            val emptyDao = ZoteroSyncRepositoryTest.FakeLibraryDao()
            emptyDao.applyDeletedKeysAndMaintainDerivedState(
                collectionKeys = emptyList(),
                itemKeys = emptyList(),
                maintainFts = false
            )
            assertFalse("an empty payload must not write the pending marker", emptyDao.ftsRebuildPending)
            assertTrue(emptyDao.callLog.none { it == "markFtsRebuildPending" })
            assertTrue(emptyDao.deleteChunkKeys.isEmpty())
            assertEquals(0, emptyDao.getActiveItemsForFtsByKeysChunkCalls)
            assertEquals(0, emptyDao.ftsInsertCalls)

            // (d) F-8: deleting a parent item P together with its note N gives
            // uniqueItems + noteParentKeys = ["P","N","P"]: the repeated P stays in the delete
            // chunk (idempotent delete, concatenation not deduplicated), the active lookup yields
            // no duplicate, and no P FTS row is written.
            val parentNoteDao = ZoteroSyncRepositoryTest.FakeLibraryDao()
            parentNoteDao.upsertItems(listOf(fakeItem("P"), fakeItem("Q")))
            parentNoteDao.upsertNotes(listOf(fakeNote("N", "P", "Note N", "note body")))

            parentNoteDao.applyDeletedKeysAndMaintainDerivedState(
                collectionKeys = emptyList(),
                itemKeys = listOf("P", "N"),
                maintainFts = true
            )

            assertTrue(parentNoteDao.items.getValue("P").deleted)
            assertTrue(parentNoteDao.notes.getValue("N").isDeleted)
            assertFalse("the unrelated active item stays untouched", parentNoteDao.items.getValue("Q").deleted)
            assertEquals(listOf(listOf("P", "N", "P")), parentNoteDao.deleteChunkKeys)
            assertEquals(listOf(3), parentNoteDao.deleteChunkSizes)
            assertEquals(1, parentNoteDao.getActiveItemsForFtsByKeysChunkCalls)
            assertEquals(3, parentNoteDao.maxFtsActiveItemsKeysPerQuery)
            assertEquals(0, parentNoteDao.ftsEntries.count { it.itemKey == "P" })
            assertTrue(parentNoteDao.ftsEntries.isEmpty())
            assertEquals(0, parentNoteDao.ftsInsertCalls)
            assertEquals(0, parentNoteDao.notesPageCalls)

            // (e) Deleting only the note key N while its parent item P stays active:
            // delete chunk ["N","P"], and P is rebuilt exactly once with its remaining notes.
            val noteOnlyDao = ZoteroSyncRepositoryTest.FakeLibraryDao()
            noteOnlyDao.upsertItems(listOf(fakeItem("P", "Paper P")))
            noteOnlyDao.upsertNotes(
                listOf(
                    fakeNote("N", "P", "Deleted note", "deleted note body"),
                    fakeNote("N2", "P", "Kept note", "kept note body")
                )
            )
            noteOnlyDao.upsertItemTags(listOf(ItemTagEntity("P", "tagP")))

            noteOnlyDao.applyDeletedKeysAndMaintainDerivedState(
                collectionKeys = emptyList(),
                itemKeys = listOf("N"),
                maintainFts = true
            )

            assertFalse("the active parent must not be marked deleted", noteOnlyDao.items.getValue("P").deleted)
            assertTrue(noteOnlyDao.notes.getValue("N").isDeleted)
            assertFalse(noteOnlyDao.notes.getValue("N2").isDeleted)
            assertEquals(listOf(listOf("N", "P")), noteOnlyDao.deleteChunkKeys)
            assertEquals(listOf(2), noteOnlyDao.deleteChunkSizes)
            assertEquals(1, noteOnlyDao.getActiveItemsForFtsByKeysChunkCalls)
            assertEquals(1, noteOnlyDao.ftsEntries.count { it.itemKey == "P" })
            assertEquals(1, noteOnlyDao.ftsInsertCalls)
            assertEquals(1, noteOnlyDao.notesPageCalls)
            assertEquals(0, noteOnlyDao.getActiveNotesForFtsByParentsChunkCalls)
            val rebuilt = noteOnlyDao.ftsEntries.single()
            assertEquals("Paper P", rebuilt.title)
            assertEquals("Summary P", rebuilt.creatorsSummary)
            assertEquals("Publication P", rebuilt.publicationTitle)
            assertEquals("Abstract P", rebuilt.abstractNote)
            assertEquals("tagP", rebuilt.tagsText)
            assertEquals("Kept note kept note body", rebuilt.notesText)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // Shared Test Fixtures
    // -------------------------------------------------------------------------

    private fun createRepository(
        client: OkHttpClient = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
        topFirstEnabled: Boolean = false
    ): ZoteroSyncRepository = ZoteroSyncRepository(
        libraryDao = dao,
        prefs = prefs,
        okHttpClient = client,
        baseUrl = server.url("/").toString(),
        clock = { fakeNow },
        topFirstEnabled = topFirstEnabled,
        strings = strings
    )

    private fun failFastRepository(): ZoteroSyncRepository =
        createRepository().also { repo ->
            repo.retryPolicy = SyncRetryPolicy(
                maxRetries = 0,
                minDelayMs = 1L,
                baseDelayMs = 1L,
                maxDelayMs = 5L,
                minRequestIntervalMs = 0L
            )
        }

    private fun jsonResponse(version: Int, body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .addHeader("Last-Modified-Version", version.toString())
            .setBody(body)

    private fun emptyDeletedResponse(version: Int): MockResponse =
        jsonResponse(version, """{"collections":[],"items":[]}""")

    private fun minimalItemJson(key: String, version: Int): String =
        """{"key":"$key","version":$version,"data":{"key":"$key","version":$version,"itemType":"journalArticle","title":"Paper $key"}}"""

    private fun versionsJson(keys: List<String>): String =
        keys.mapIndexed { index, key -> "\"$key\": ${index + 1}" }
            .joinToString(prefix = "{", postfix = "}")

    private fun batchBody(keys: List<String>, versionOf: Map<String, Int>): String =
        keys.joinToString(prefix = "[", postfix = "]") { key ->
            minimalItemJson(key, versionOf.getValue(key))
        }

    /**
     * Dispatcher for a large first sync with top-first prefetch: `/items/top` returns one item
     * (then an empty page), versions lists every key, and batch requests echo the requested keys.
     * This makes `persistedTopVersions` non-empty for the full run without changing the endpoint
     * limits.
     */
    private fun topFirstFullSyncDispatcher(
        keys: List<String>,
        versionOf: Map<String, Int>
    ): Dispatcher {
        val version = versionOf.values.maxOrNull() ?: 0
        return object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                val path = url?.encodedPath.orEmpty()
                return when {
                    path.endsWith("/collections") -> jsonResponse(version, "[]")
                    path.endsWith("/deleted") -> emptyDeletedResponse(version)
                    path.endsWith("/items/top") -> {
                        if (url?.queryParameter("start") == "0") {
                            val first = keys.first()
                            jsonResponse(version, "[${minimalItemJson(first, versionOf.getValue(first))}]")
                        } else {
                            jsonResponse(version, "[]")
                        }
                    }
                    path.endsWith("/items") -> {
                        if (url?.queryParameter("format") == "versions") {
                            jsonResponse(version, versionsJson(keys))
                        } else {
                            val itemKeys = url?.queryParameter("itemKey").orEmpty()
                            if (itemKeys.isEmpty()) {
                                MockResponse().setResponseCode(400).setBody("unexpected item request")
                            } else {
                                val batch = itemKeys.split(",")
                                jsonResponse(version, batchBody(batch, versionOf))
                            }
                        }
                    }
                    else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
        }
    }

    /**
     * Answers any unexpected request with a non-retryable failure, so a regression can never
     * leave the test blocked on an empty MockWebServer queue.
     */
    private fun unexpectedRequestDispatcher(): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
            MockResponse().setResponseCode(500).setBody("unexpected request: ${request.path}")
    }

    private fun fakeItem(key: String, title: String = "Paper $key"): ItemEntity = ItemEntity(
        key = key,
        itemType = "journalArticle",
        title = title,
        creatorsSummary = "Summary $key",
        publicationTitle = "Publication $key",
        abstractNote = "Abstract $key"
    )

    private fun fakeNote(key: String, parent: String, title: String, plainText: String): NoteEntity =
        NoteEntity(
            key = key,
            parentItemKey = parent,
            title = title,
            plainText = plainText
        )

    private fun assertNoRepairDiagnostic() {
        assertTrue(
            "no fixed repair diagnostic may be recorded, got: ${SafeCrashRecorder.getRecentNonFatals()}",
            SafeCrashRecorder.getRecentNonFatals().none {
                it.contains("[zotero_fts_repair_after_interrupt]")
            }
        )
    }

    private fun fixedRepairDiagnostics(): List<String> =
        SafeCrashRecorder.getRecentNonFatals().filter {
            it.contains("[zotero_fts_repair_after_interrupt]") &&
                it.contains("java.lang.IllegalStateException: deferred FTS repair failed")
        }
}
