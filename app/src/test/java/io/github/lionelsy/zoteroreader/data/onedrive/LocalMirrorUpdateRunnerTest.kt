package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.ClearAllWriters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Behaviour tests for [LocalMirrorUpdateRunner], the pure-Kotlin orchestration behind a local
 * folder pick: epoch/clearing guards around the write-back, grant ownership on dropped picks,
 * synchronous blank-path clearing and staged replay without taking the grant a second time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalMirrorUpdateRunnerTest {

    private val strings: AppStrings = ResourceFileAppStrings()
    private val old = "content://old/tree"
    private val picked = "content://picked/tree"
    private val label = "Internal storage/Zotero"

    /** Recording collaborators for one runner; the writer scope runs on the test scheduler. */
    private class Harness(
        dispatcher: CoroutineDispatcher,
        private val strings: AppStrings,
        initialConfigured: String = "content://old/tree"
    ) {
        val gate = LocalMirrorProbeGate()
        val epoch = AtomicLong(0)
        val clearing = MutableStateFlow(false)
        var configured: String = initialConfigured
        val persisted = mutableListOf<String>()
        val takeCalls = mutableListOf<String>()
        val grantsReleased = mutableListOf<String>()
        val grantsReleasedNow = mutableListOf<String>()
        val previousReleased = mutableListOf<String>()
        val snackbars = mutableListOf<LocalMirrorUpdateSnackbar>()
        val probes = mutableListOf<String>()
        val events = mutableListOf<String>()
        val failures = mutableListOf<Throwable>()
        var refreshes = 0
        var probe: suspend (String) -> LocalMirrorStatus = {
            LocalMirrorStatus.SafAccessible("Internal storage/Zotero")
        }
        var onReleasePreviousPath: suspend (String) -> Unit = {}
        var lastJob: Job? = null
        val writers = ClearAllWriters()

        private val writerScope = CoroutineScope(
            SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, failure ->
                failures += failure
            }
        )

        val runner = LocalMirrorUpdateRunner(
            gate = gate,
            currentEpoch = { epoch.get() },
            isStaleEpoch = { started -> started != epoch.get() },
            isClearing = { clearing.value },
            launchWriter = { name, block ->
                val job = writerScope.launch { block() }
                writers.track(name, job)
                job.invokeOnCompletion { writers.untrack(job) }
                lastJob = job
                job
            },
            configuredPath = { configured },
            takeSafGrant = { path ->
                takeCalls += path
                events += "take"
            },
            persistPath = { path ->
                persisted += path
                events += "persist"
                configured = path
            },
            releasePreviousPath = { path ->
                previousReleased += path
                onReleasePreviousPath(path)
            },
            releaseSafGrant = { path -> grantsReleased += path },
            releaseSafGrantNow = { path -> grantsReleasedNow += path },
            probeStatus = { path ->
                probes += path
                events += "probe"
                probe(path)
            },
            emitSnackbar = { snackbar -> snackbars += snackbar },
            refreshStatus = {
                refreshes++
                gate.begin()
            },
            strings = strings
        )

        fun cancel() {
            writerScope.cancel()
        }
    }

    @Test
    fun inFlightProbeThatOutlivesAClearNeverPersistsAndStaysSilent() = runTest {
        val release = CompletableDeferred<Unit>()
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.probe = {
            release.await()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()
        assertEquals(listOf("take", "probe"), h.events)

        h.epoch.incrementAndGet()
        h.clearing.value = true
        h.configured = ""
        h.clearing.value = false
        release.complete(Unit)
        runCurrent()

        assertTrue("a dropped pick must not persist", h.persisted.isEmpty())
        assertTrue("a dropped pick must stay silent", h.snackbars.isEmpty())
        assertEquals("a dropped pick must not refresh status", 0, h.refreshes)
        assertEquals("", h.configured)
        assertEquals(listOf(picked), h.grantsReleased)
        assertEquals(listOf("take", "probe"), h.events)
        h.cancel()
    }

    @Test
    fun inFlightRevokedProbeThatOutlivesAClearStaysSilentAndReleasesOnce() = runTest {
        val release = CompletableDeferred<Unit>()
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.probe = {
            release.await()
            LocalMirrorStatus.SafPermissionRevoked(label)
        }

        h.runner.update(picked)
        runCurrent()

        h.epoch.incrementAndGet()
        h.clearing.value = true
        h.configured = ""
        h.clearing.value = false
        release.complete(Unit)
        runCurrent()

        assertEquals(
            "the rejected probe releases once and the runner must not release again",
            listOf(picked),
            h.grantsReleased
        )
        assertTrue("a dropped rejected probe must stay silent", h.snackbars.isEmpty())
        assertTrue("a dropped rejected probe must not persist", h.persisted.isEmpty())
        assertEquals(0, h.refreshes)
        h.cancel()
    }

    @Test
    fun probeDecidedWhileClearIsStillRunningPersistsNothing() = runTest {
        val release = CompletableDeferred<Unit>()
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.probe = {
            release.await()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()

        h.epoch.incrementAndGet()
        h.clearing.value = true
        release.complete(Unit)
        runCurrent()

        assertEquals(listOf(picked), h.grantsReleased)
        assertTrue(h.persisted.isEmpty())
        assertTrue(h.snackbars.isEmpty())
        assertEquals(0, h.refreshes)
        h.cancel()
    }

    @Test
    fun epochIsCapturedAtEntryBeforeTheWriterStarts() = runTest {
        val h = Harness(StandardTestDispatcher(testScheduler), strings)

        h.runner.update(picked)
        assertEquals(listOf(picked), h.takeCalls)
        assertEquals(1, h.writers.size())
        assertTrue("the probe must not start before the writer dispatcher runs", h.probes.isEmpty())

        h.epoch.incrementAndGet()
        runCurrent()

        assertTrue(h.persisted.isEmpty())
        assertTrue(h.snackbars.isEmpty())
        assertEquals(0, h.refreshes)
        h.cancel()
    }

    @Test
    fun secondGuardAfterPreviousGrantReleaseSuppressesConnectedAndRefresh() = runTest {
        val previousGate = CompletableDeferred<Unit>()
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.onReleasePreviousPath = { previousGate.await() }

        h.runner.update(picked)
        runCurrent()
        assertEquals(listOf(picked), h.persisted)

        h.epoch.incrementAndGet()
        h.clearing.value = true
        h.configured = ""
        h.clearing.value = false
        previousGate.complete(Unit)
        runCurrent()

        assertEquals(listOf(old), h.previousReleased)
        assertTrue("the second guard must suppress the connected snackbar", h.snackbars.isEmpty())
        assertEquals("the second guard must suppress the status refresh", 0, h.refreshes)
        assertEquals(listOf(picked), h.persisted)
        h.cancel()
    }

    @Test
    fun clearThenNewPickOfSameUriInFlightKeepsTheNewGrant() = runTest {
        val firstProbe = CompletableDeferred<Unit>()
        val secondProbe = CompletableDeferred<Unit>()
        var probeCalls = 0
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.probe = {
            probeCalls++
            if (probeCalls == 1) firstProbe.await() else secondProbe.await()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()
        h.epoch.incrementAndGet()

        h.runner.update(picked)
        runCurrent()

        firstProbe.complete(Unit)
        runCurrent()
        assertTrue(
            "the superseded probe must not release the live new pick's grant",
            h.grantsReleased.isEmpty()
        )
        assertTrue(h.persisted.isEmpty())

        secondProbe.complete(Unit)
        runCurrent()
        assertEquals(listOf(picked), h.persisted)
        assertEquals(
            listOf(LocalMirrorUpdateSnackbar.Connected(R.string.viewmodel_local_folder_connected)),
            h.snackbars
        )
        assertEquals(1, h.refreshes)
        assertEquals(listOf(old), h.previousReleased)
        h.cancel()
    }

    @Test
    fun clearThenCommittedSameUriIsProtectedByLiveConfiguredPath() = runTest {
        val release = CompletableDeferred<Unit>()
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.probe = {
            release.await()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()

        h.epoch.incrementAndGet()
        h.clearing.value = true
        h.clearing.value = false
        h.configured = picked
        release.complete(Unit)
        runCurrent()

        assertTrue("the live configured path protects the shared grant", h.grantsReleased.isEmpty())
        assertTrue(h.persisted.isEmpty())
        assertTrue(h.snackbars.isEmpty())
        assertEquals(0, h.refreshes)
        h.cancel()
    }

    @Test
    fun rePickedConfiguredFolderDroppedAfterClearDoesNotReleaseItsLiveGrant() = runTest {
        val release = CompletableDeferred<Unit>()
        val h = Harness(StandardTestDispatcher(testScheduler), strings, initialConfigured = picked)
        h.probe = {
            release.await()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()

        h.epoch.incrementAndGet()
        h.clearing.value = true
        h.clearing.value = false
        h.configured = ""
        release.complete(Unit)
        runCurrent()

        assertTrue("re-picking the previous configured folder keeps its grant", h.grantsReleased.isEmpty())
        assertTrue(h.persisted.isEmpty())
        assertTrue(h.snackbars.isEmpty())
        assertEquals(0, h.refreshes)
        h.cancel()
    }

    @Test
    fun clearAbortedBeforeFolderGrantReleaseCleansTheOrphanGrantOnce() = runTest {
        val release = CompletableDeferred<Unit>()
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.probe = {
            release.await()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()

        h.epoch.incrementAndGet()
        h.clearing.value = true
        h.clearing.value = false
        release.complete(Unit)
        runCurrent()

        assertEquals(listOf(picked), h.grantsReleased)
        assertTrue(h.persisted.isEmpty())
        assertTrue(h.snackbars.isEmpty())
        assertEquals(0, h.refreshes)
        assertEquals(old, h.configured)
        h.cancel()
    }

    @Test
    fun accountSwitchEpochChangeDropsTheInFlightPickAndReturnsItsGrant() = runTest {
        val release = CompletableDeferred<Unit>()
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.probe = {
            release.await()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()
        h.epoch.incrementAndGet()
        release.complete(Unit)
        runCurrent()

        assertTrue(h.persisted.isEmpty())
        assertTrue(h.snackbars.isEmpty())
        assertEquals(0, h.refreshes)
        assertEquals(listOf(picked), h.grantsReleased)
        h.cancel()
    }

    @Test
    fun cancelledProbeReleasesChangedPickOnce() = runTest {
        val probeGate = CompletableDeferred<Unit>()
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.probe = {
            probeGate.await()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked)
        runCurrent()
        val job = h.lastJob!!
        job.cancel()
        runCurrent()

        assertTrue("cancelling the writer cancels the probe", job.isCancelled)
        assertEquals(listOf(picked), h.grantsReleased)
        assertTrue(h.persisted.isEmpty())
        assertTrue(h.snackbars.isEmpty())
        assertEquals(0, h.refreshes)
        h.cancel()
    }

    @Test
    fun cancelledSlowProbeAfterClearKeepsANewPickOfTheSameUri() = runTest {
        val slowRelease = CompletableDeferred<Unit>()
        val newRelease = CompletableDeferred<Unit>()
        var probeCalls = 0
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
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
        val oldJob = h.lastJob!!
        oldJob.cancel()
        h.epoch.incrementAndGet()
        h.configured = ""

        h.runner.update(picked)
        runCurrent()

        slowRelease.complete(Unit)
        runCurrent()
        assertTrue(
            "the cancelled slow probe must not release the new pick's grant",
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
        h.cancel()
    }

    @Test
    fun probeFailureStillReleasesTheChangedPickAndReachesTheWriterScope() = runTest {
        val failure = IOException("probe failed")
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.probe = { throw failure }

        h.runner.update(picked)
        runCurrent()

        assertTrue("the probe failure must reach the writer scope", h.failures.contains(failure))
        assertEquals(listOf(picked), h.grantsReleased)
        assertTrue(h.persisted.isEmpty())
        assertTrue(h.snackbars.isEmpty())
        assertEquals(0, h.refreshes)
        h.cancel()
    }

    @Test
    fun blankPathClearsSynchronouslyWithoutLaunchingAWriter() = runTest {
        val h = Harness(StandardTestDispatcher(testScheduler), strings)

        h.runner.update("  ")

        assertEquals(listOf(old), h.grantsReleasedNow)
        assertEquals(listOf(""), h.persisted)
        assertEquals(
            listOf(LocalMirrorUpdateSnackbar.Disabled(R.string.viewmodel_local_folder_disabled)),
            h.snackbars
        )
        assertEquals(1, h.refreshes)
        assertEquals(0, h.writers.size())
        assertTrue(h.probes.isEmpty())
        assertTrue(h.takeCalls.isEmpty())
        assertEquals(2L, h.gate.current())

        h.configured = "/storage/x"
        h.runner.update("   ")
        assertEquals(listOf(old), h.grantsReleasedNow)
        assertTrue(h.grantsReleased.isEmpty())
        h.cancel()
    }

    @Test
    fun stagedReplaySkipsTakeAndCapturesAFreshEpoch() = runTest {
        val firstRelease = CompletableDeferred<Unit>()
        var probeCalls = 0
        val h = Harness(StandardTestDispatcher(testScheduler), strings)
        h.epoch.set(7)
        h.probe = {
            probeCalls++
            if (probeCalls == 1) firstRelease.await()
            LocalMirrorStatus.SafAccessible(label)
        }

        h.runner.update(picked, grantAlreadyTaken = true)
        assertTrue(h.takeCalls.isEmpty())
        assertEquals(1, h.writers.size())

        runCurrent()
        h.epoch.incrementAndGet()
        firstRelease.complete(Unit)
        runCurrent()
        assertTrue(h.persisted.isEmpty())
        assertTrue(h.snackbars.isEmpty())
        assertEquals(0, h.refreshes)

        h.runner.update(picked, grantAlreadyTaken = true)
        runCurrent()
        assertEquals(listOf(picked), h.persisted)
        assertEquals(
            listOf(LocalMirrorUpdateSnackbar.Connected(R.string.viewmodel_local_folder_connected)),
            h.snackbars
        )
        assertEquals(1, h.refreshes)
        assertTrue(h.takeCalls.isEmpty())
        h.cancel()
    }
}
