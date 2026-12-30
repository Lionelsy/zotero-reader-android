package io.github.lionelsy.zoteroreader.sync

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.LOCAL_MIRROR_PROBE_WRITER_NAME
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorProbeGate
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUpdateRunner
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUpdateSnackbar
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.ClearAllHandoff
import io.github.lionelsy.zoteroreader.ui.ClearAllWriters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * End-to-end JVM behaviour tests for a local folder probe that runs across "clear all data".
 *
 * The wipe pipeline is the real one ([ClearAllDataController], [ClearAllHandoff],
 * [runClearAllWipe], [ClearAllWriters]) over isolated in-memory preferences; the probe coroutine
 * is the real [LocalMirrorUpdateRunner] launched into the writer registry. Only the OS effects
 * (SAF grant take/release, provider readability, preference writes) are recording lambdas.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalMirrorClearAllWipeTest {

    private val strings: AppStrings = ResourceFileAppStrings()
    private val old = "content://old/tree"
    private val picked = "content://picked/tree"
    private val label = "Internal storage/Zotero"

    /** A note that can always be written and cleared, like the on-disk clear-all marker. */
    private class FakeMarker : ClearAllPendingMarker {
        private var flag = false
        override val isSet: Boolean get() = flag
        override fun mark(): Boolean {
            flag = true
            return true
        }

        override fun clear(): Boolean {
            flag = false
            return true
        }
    }

    /** Wires the real wipe pipeline to one recording runner on the shared test scheduler. */
    private class Harness(
        scheduler: TestCoroutineScheduler,
        private val strings: AppStrings,
        initialConfigured: String = "content://old/tree"
    ) {
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = initialConfigured
        }
        val writers = ClearAllWriters()
        val epoch = AtomicLong(0)
        val gate = LocalMirrorProbeGate()
        val events = mutableListOf<String>()
        val nonFatals = mutableListOf<String>()
        val stopped = mutableListOf<List<String>>()
        val handoffMessages = mutableListOf<String>()
        val persisted = mutableListOf<String>()
        val takeCalls = mutableListOf<String>()
        val grantsReleased = mutableListOf<String>()
        val grantsReleasedNow = mutableListOf<String>()
        val previousReleased = mutableListOf<String>()
        val snackbars = mutableListOf<LocalMirrorUpdateSnackbar>()
        val probes = mutableListOf<String>()
        var refreshes = 0
        var stopTransfersThrows = false
        var probe: suspend (String) -> LocalMirrorStatus = {
            LocalMirrorStatus.SafAccessible("Internal storage/Zotero")
        }
        var lastJob: Job? = null

        val probeScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val wipeScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))

        private val controller = ClearAllDataController(
            scope = wipeScope,
            pending = FakeMarker(),
            wipe = { stopWriters ->
                runClearAllWipe(
                    targets = ClearAllWipeTargets(
                        joinSync = {},
                        awaitOAuthCallbacks = {},
                        releaseFolderGrants = {
                            events += "release-grants:${prefs.localStorageMirrorPath}"
                        },
                        clearPdfCache = { 0 },
                        clearLibrary = {},
                        signOutOneDrive = {},
                        clearCredentials = {
                            events += "clear-secrets"
                            prefs.clearAllSecrets()
                        },
                        stopTransfers = {
                            if (stopTransfersThrows) {
                                throw IllegalStateException("transfer join failed")
                            }
                        }
                    ),
                    stopWriters = stopWriters,
                    strings = strings,
                    recordNonFatal = { tag, _ -> nonFatals += tag }
                )
            }
        )

        val handoff = ClearAllHandoff(
            owner = controller.asClearAllDataOwner(),
            clearableWriters = writers,
            cancelDownload = {},
            onWritersStopped = { names ->
                events += "writers-stopped"
                stopped += names
            },
            forgetStoppedWriters = {},
            refusedMessage = { strings[R.string.viewmodel_clear_start_refused] },
            inProgressMessage = { strings[R.string.viewmodel_clearing_in_progress] },
            maintenanceBusyMessage = { strings[R.string.viewmodel_clear_aborted_maintenance] },
            bumpClearEpoch = { epoch.incrementAndGet() },
            endOneDriveSignIn = {},
            cancelOAuthCallbacks = {},
            resetLibraryPointers = {},
            emitSnackbar = { message -> handoffMessages += message }
        )

        val runner = LocalMirrorUpdateRunner(
            gate = gate,
            currentEpoch = { epoch.get() },
            isStaleEpoch = { started -> started != epoch.get() },
            isClearing = { handoff.isClearingAllData.value },
            launchWriter = { name, block ->
                val job = probeScope.launch { block() }
                writers.track(name, job)
                job.invokeOnCompletion { writers.untrack(job) }
                lastJob = job
                job
            },
            configuredPath = { prefs.localStorageMirrorPath },
            takeSafGrant = { path -> takeCalls += path },
            persistPath = { path ->
                persisted += path
                prefs.localStorageMirrorPath = path
            },
            releasePreviousPath = { path -> previousReleased += path },
            releaseSafGrant = { path -> grantsReleased += path },
            releaseSafGrantNow = { path -> grantsReleasedNow += path },
            probeStatus = { path ->
                probes += path
                probe(path)
            },
            emitSnackbar = { snackbar -> snackbars += snackbar },
            refreshStatus = {
                refreshes++
                gate.begin()
            },
            strings = strings
        )

        fun takeOutcome(): ClearAllWipeOutcome? = handoff.takeUnreportedOutcome()

        fun cancelScopes() {
            probeScope.cancel()
            wipeScope.cancel()
        }
    }

    @Test
    fun clearAllCancelsAndJoinsTheRegisteredMirrorProbeAndNeverWritesTheRevokedPathBack() = runTest {
        val h = Harness(testScheduler, strings)
        val release = CompletableDeferred<Unit>()
        h.probe = {
            release.await()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()
        assertEquals("the probe coroutine is registered for clear-all", 1, h.writers.size())

        h.handoff.clearAllCredentials()
        assertTrue("the wipe is running after the request", h.handoff.isClearingAllData.value)
        assertEquals(1L, h.epoch.get())
        assertEquals(
            listOf(strings[R.string.viewmodel_clearing_in_progress]),
            h.handoffMessages
        )

        runCurrent()
        assertFalse("the wipe has run to its end", h.handoff.isClearingAllData.value)
        assertEquals("", h.prefs.localStorageMirrorPath)
        assertEquals(listOf(listOf(LOCAL_MIRROR_PROBE_WRITER_NAME)), h.stopped)
        assertEquals(0, h.writers.size())
        assertEquals(
            listOf(
                "writers-stopped",
                "release-grants:content://old/tree",
                "clear-secrets"
            ),
            h.events
        )
        assertTrue("no wipe step may fail here", h.nonFatals.isEmpty())
        val outcome = h.takeOutcome()
        assertTrue("the wipe must report a complete outcome", outcome?.isComplete == true)

        advanceUntilIdle()
        assertTrue("the late probe must not persist", h.persisted.isEmpty())
        assertTrue("the late probe must stay silent", h.snackbars.isEmpty())
        assertEquals("the late probe must not refresh status", 0, h.refreshes)
        assertEquals("", h.prefs.localStorageMirrorPath)
        assertEquals(listOf(picked), h.grantsReleased)
        h.cancelScopes()
    }

    @Test
    fun slowProviderThatIgnoresCancellationIsCappedAtFiveVirtualSecondsAndLateReturnWritesNothing() = runTest {
        val h = Harness(testScheduler, strings)
        val slowRelease = CompletableDeferred<Unit>()
        h.probe = {
            withContext(NonCancellable) { slowRelease.await() }
            currentCoroutineContext().ensureActive()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()

        h.handoff.clearAllCredentials()
        runCurrent()
        assertTrue("the wipe waits for the blocked probe", h.handoff.isClearingAllData.value)
        assertTrue("no wipe step may run while the join waits", h.events.isEmpty())
        assertEquals("content://old/tree", h.prefs.localStorageMirrorPath)

        advanceTimeBy(4_999)
        runCurrent()
        assertTrue(
            "the join must still be waiting one millisecond before the cap",
            h.handoff.isClearingAllData.value
        )
        assertTrue(h.events.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertFalse("the join is capped at five virtual seconds", h.handoff.isClearingAllData.value)
        assertEquals("", h.prefs.localStorageMirrorPath)
        assertEquals(
            listOf(
                "writers-stopped",
                "release-grants:content://old/tree",
                "clear-secrets"
            ),
            h.events
        )
        assertEquals(listOf(listOf(LOCAL_MIRROR_PROBE_WRITER_NAME)), h.stopped)
        assertEquals(0, h.writers.size())
        assertTrue("the blocked probe has not returned yet", h.persisted.isEmpty())

        slowRelease.complete(Unit)
        runCurrent()
        assertEquals(listOf(picked), h.grantsReleased)
        assertTrue("the late probe must not persist", h.persisted.isEmpty())
        assertTrue("the late probe must stay silent", h.snackbars.isEmpty())
        assertEquals("the late probe must not refresh status", 0, h.refreshes)
        assertEquals("", h.prefs.localStorageMirrorPath)
        h.cancelScopes()
    }

    @Test
    fun clearAllAbortedBeforeReleaseFolderGrantsStillCleansTheOrphanAndWritesNothing() = runTest {
        val h = Harness(testScheduler, strings)
        val release = CompletableDeferred<Unit>()
        h.probe = {
            release.await()
            LocalMirrorStatus.SafAccessible(label)
        }
        h.stopTransfersThrows = true

        h.runner.update(picked)
        runCurrent()
        assertEquals(1, h.writers.size())

        h.handoff.clearAllCredentials()
        runCurrent()
        advanceUntilIdle()

        val outcome = h.takeOutcome()
        assertEquals(ClearAllAbort.TRANSFERS, outcome?.aborted)
        assertFalse("an aborted wipe is not complete", outcome?.isComplete == true)
        assertEquals(listOf("writers-stopped"), h.events)
        assertEquals(listOf("clear_all_stop_transfers"), h.nonFatals)
        assertEquals("content://old/tree", h.prefs.localStorageMirrorPath)
        assertTrue(h.persisted.isEmpty())
        assertTrue(h.snackbars.isEmpty())
        assertEquals(0, h.refreshes)
        assertEquals(listOf(picked), h.grantsReleased)
        h.cancelScopes()
    }

    @Test
    fun clearAllThenNewPickOfSameUriWhileSlowProbeReturnsCommitsOnlyTheNewPick() = runTest {
        val h = Harness(testScheduler, strings)
        val slowRelease = CompletableDeferred<Unit>()
        val newRelease = CompletableDeferred<Unit>()
        var probeCalls = 0
        h.probe = {
            probeCalls++
            if (probeCalls == 1) {
                withContext(NonCancellable) { slowRelease.await() }
                currentCoroutineContext().ensureActive()
            } else {
                newRelease.await()
            }
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()
        assertEquals(1, h.writers.size())

        h.handoff.clearAllCredentials()
        runCurrent()
        advanceTimeBy(4_999)
        runCurrent()
        advanceTimeBy(1)
        runCurrent()
        assertFalse("the wipe finished past the join cap", h.handoff.isClearingAllData.value)
        assertEquals("", h.prefs.localStorageMirrorPath)
        assertEquals(0, h.writers.size())

        h.runner.update(picked)
        runCurrent()
        assertEquals("the new pick is registered again", 1, h.writers.size())
        assertEquals(listOf(picked, picked), h.takeCalls)

        slowRelease.complete(Unit)
        runCurrent()
        assertTrue(
            "the old cancelled probe must not release the new pick's grant",
            h.grantsReleased.isEmpty()
        )

        newRelease.complete(Unit)
        runCurrent()
        assertEquals(listOf(picked), h.persisted)
        assertEquals(
            listOf(LocalMirrorUpdateSnackbar.Connected(R.string.viewmodel_local_folder_connected)),
            h.snackbars
        )
        assertEquals(1, h.refreshes)
        assertEquals(picked, h.prefs.localStorageMirrorPath)
        h.cancelScopes()
    }

    @Test
    fun clearAllWritersJoinIsBoundedByFiveVirtualSeconds() = runTest {
        val writers = ClearAllWriters()
        val release = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val blocked = scope.launch {
            withContext(NonCancellable) { release.await() }
        }
        runCurrent()
        writers.track("blocked", blocked)
        assertEquals(1, writers.size())

        var stopped: List<String>? = null
        scope.launch {
            stopped = writers.stopAll { }
        }
        runCurrent()
        assertNull("the join must not finish before the five-second cap", stopped)

        advanceTimeBy(4_999)
        runCurrent()
        assertNull("the join must still wait one millisecond before the cap", stopped)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("blocked"), stopped)
        assertEquals(0, writers.size())
        assertTrue("the join cancels the blocked writer first", blocked.isCancelled)

        release.complete(Unit)
        runCurrent()
        scope.cancel()
    }
}
