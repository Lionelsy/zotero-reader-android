package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.sync.ClearAllDataController
import io.github.lionelsy.zoteroreader.sync.ClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.ClearAllPendingMarker
import io.github.lionelsy.zoteroreader.sync.ClearAllStart
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeOutcome
import io.github.lionelsy.zoteroreader.sync.asClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.clearAllLocalLibraryData
import io.github.lionelsy.zoteroreader.sync.startClearAllOnProcessStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/**
 * JVM behaviour tests for the ownership of the "clear all data" wipe and the wiring around it.
 *
 * [MainViewModel] and the Application cannot be built on the plain JVM (see `ClearAllDataFlowTest`),
 * so the ViewModel's hand-off, the application's library step and the process-start hook are pure
 * Kotlin units that these tests drive with recording fakes against the real
 * [ClearAllDataController] / [ClearAllWriters].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClearAllOwnershipContractTest {

    private val strings = ResourceFileAppStrings()

    private class FakeOwner : ClearAllDataOwner {
        private val running = MutableStateFlow(false)
        override val isRunning: StateFlow<Boolean> = running
        private val unresolved = MutableStateFlow(false)
        override val pendingNoteUnresolved: StateFlow<Boolean> = unresolved
        private val resumeResult = MutableStateFlow<ClearAllStart?>(null)
        override val startupResumeResult: StateFlow<ClearAllStart?> = resumeResult

        var startResult: ClearAllStart = ClearAllStart.STARTED
        var startCalls = 0
        var stopWritersReceived: (suspend () -> Unit)? = null
        var unreported: ClearAllWipeOutcome? = null
        var takeCalls = 0

        override fun start(stopWriters: suspend () -> Unit): ClearAllStart {
            startCalls++
            stopWritersReceived = stopWriters
            if (startResult == ClearAllStart.STARTED) running.value = true
            return startResult
        }

        override fun takeUnreportedOutcome(): ClearAllWipeOutcome? {
            takeCalls++
            return unreported.also { unreported = null }
        }

        fun setRunning(value: Boolean) {
            running.value = value
        }

        fun setPendingNoteUnresolved(value: Boolean) {
            unresolved.value = value
        }

        fun setStartupResumeResult(value: ClearAllStart?) {
            resumeResult.value = value
        }
    }

    private class HandoffHarness(startResult: ClearAllStart = ClearAllStart.STARTED) {
        val owner = FakeOwner().apply { this.startResult = startResult }
        val writers = ClearAllWriters()
        val events = mutableListOf<String>()
        val messages = mutableListOf<String>()
        val cancelledDownloads = mutableListOf<String>()
        val stoppedCallbacks = mutableListOf<List<String>>()
        var forgetCount = 0

        val handoff = ClearAllHandoff(
            owner = owner,
            clearableWriters = writers,
            cancelDownload = { key -> cancelledDownloads += key },
            onWritersStopped = { stopped -> stoppedCallbacks += stopped },
            forgetStoppedWriters = {
                forgetCount++
                events += "forget-writers"
            },
            refusedMessage = { ResourceFileAppStrings()[R.string.viewmodel_clear_start_refused] },
            inProgressMessage = { ResourceFileAppStrings()[R.string.viewmodel_clearing_in_progress] },
            maintenanceBusyMessage = { ResourceFileAppStrings()[R.string.viewmodel_clear_aborted_maintenance] },
            bumpClearEpoch = { events += "bump-epoch" },
            endOneDriveSignIn = { events += "end-sign-in" },
            cancelOAuthCallbacks = { events += "cancel-oauth" },
            resetLibraryPointers = { events += "reset-pointers" },
            emitSnackbar = { message -> messages += message }
        )
    }

    @Test
    fun theWipeIsOwnedByTheApplication_notByTheViewModelThatAskedForIt() = runBlocking {
        val harness = HandoffHarness(ClearAllStart.STARTED)
        val owner = harness.owner
        val handoff = harness.handoff
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val writerJob = writerScope.launch { awaitCancellation() }
        harness.writers.track(name = "download", job = writerJob, attachmentKey = "ATT1")
        assertEquals(1, harness.writers.size())

        // The clearing state is the owner's own flow, observed directly rather than mirrored.
        assertSame(owner.isRunning, handoff.isClearingAllData)
        assertFalse(handoff.isClearingAllData.value)

        handoff.clearAllCredentials()

        assertEquals("the wipe is handed to the application owner", 1, owner.startCalls)
        assertNotNull("the ViewModel supplies its writer stopper to the owner", owner.stopWritersReceived)
        assertEquals(listOf(ResourceFileAppStrings()[R.string.viewmodel_clearing_in_progress]), harness.messages)
        assertEquals(
            listOf("bump-epoch", "end-sign-in", "cancel-oauth", "reset-pointers"),
            harness.events
        )
        assertTrue("the clearing flag comes from the owner", handoff.isClearingAllData.value)
        owner.setRunning(false)
        assertFalse(handoff.isClearingAllData.value)

        // A second tap while the owner reports running is ignored (no queued wipe).
        owner.setRunning(true)
        handoff.clearAllCredentials()
        owner.setRunning(false)
        assertEquals(1, owner.startCalls)
        assertEquals(1, harness.messages.size)

        // The stop callback the owner received is the ViewModel's writer stopper: it cancels and
        // joins the tracked coroutine, asks the file service to abort the download, records the
        // stopped writer and forgets the handle.
        owner.stopWritersReceived!!.invoke()
        assertTrue(writerJob.isCancelled)
        assertEquals(listOf("ATT1"), harness.cancelledDownloads)
        assertEquals(listOf(listOf("download")), harness.stoppedCallbacks)
        assertEquals(1, harness.forgetCount)
        assertEquals(0, harness.writers.size())

        // An unreported outcome (resumed wipe or one that outlived its ViewModel) is handed out
        // exactly once, through the owner.
        val outcome = ClearAllWipeOutcome(clearedFiles = 2, resumed = true)
        owner.unreported = outcome
        assertSame(outcome, handoff.takeUnreportedOutcome())
        assertNull(handoff.takeUnreportedOutcome())
        assertEquals(2, owner.takeCalls)
    }

    @Test
    fun aRefusedStartLeavesTheScreenAndTheSignInAsTheyWere() {
        // The owner refuses because the pending flag could not be written: only the refusal is
        // reported and nothing the user can see changes.
        val refused = HandoffHarness(ClearAllStart.PENDING_FLAG_NOT_SAVED)
        refused.handoff.clearAllCredentials()

        assertEquals(
            listOf(ResourceFileAppStrings()[R.string.viewmodel_clear_start_refused]),
            refused.messages
        )
        assertTrue("a refused start must not bump the epoch or reset anything: ${refused.events}", refused.events.isEmpty())
        assertEquals(1, refused.owner.startCalls)
        assertNotNull(refused.owner.stopWritersReceived)
        assertFalse("the refused wipe never runs the writer stop", refused.owner.isRunning.value)

        // A started wipe reports that it is running and then applies every effect in order.
        val started = HandoffHarness(ClearAllStart.STARTED)
        started.handoff.clearAllCredentials()
        assertEquals(
            listOf(ResourceFileAppStrings()[R.string.viewmodel_clearing_in_progress]),
            started.messages
        )
        assertEquals(
            listOf("bump-epoch", "end-sign-in", "cancel-oauth", "reset-pointers"),
            started.events
        )

        // BUSY_MAINTENANCE refuses before any destructive UI/OAuth hand-off effect runs.
        val maintenanceBusy = HandoffHarness(ClearAllStart.BUSY_MAINTENANCE)
        maintenanceBusy.handoff.clearAllCredentials()
        assertEquals(
            listOf(ResourceFileAppStrings()[R.string.viewmodel_clear_aborted_maintenance]),
            maintenanceBusy.messages
        )
        assertTrue("a maintenance-busy refusal must not reset UI/OAuth: ${maintenanceBusy.events}", maintenanceBusy.events.isEmpty())

        // ALREADY_RUNNING (the race past the entry check) sends no "in progress" line, but the
        // effects still run in the same order.
        val already = HandoffHarness(ClearAllStart.ALREADY_RUNNING)
        already.handoff.clearAllCredentials()
        assertTrue(already.messages.isEmpty())
        assertEquals(
            listOf("bump-epoch", "end-sign-in", "cancel-oauth", "reset-pointers"),
            already.events
        )
    }

    private class RecordingDispatcher(
        private val events: MutableList<String>,
        private val label: String
    ) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            events += label
            block.run()
        }
    }

    @Test
    fun theApplicationWipeDropsTheStagedImportProgressWithTheLibrary() = runBlocking {
        val events = mutableListOf<String>()
        clearAllLocalLibraryData(
            clearLibraryRows = { events += "clear-rows" },
            discardStagedProgress = { events += "discard-staged-progress" },
            checkpoint = { events += "checkpoint" },
            vacuum = { events += "vacuum" },
            ioDispatcher = RecordingDispatcher(events, "io-dispatch")
        )

        assertEquals(
            listOf(
                "io-dispatch",
                "clear-rows",
                "discard-staged-progress",
                "checkpoint",
                "vacuum"
            ),
            events
        )
        assertTrue(
            "the library step wipes the rows before dropping the staging of that library",
            events.indexOf("discard-staged-progress") > events.indexOf("clear-rows")
        )
        assertTrue(events.indexOf("checkpoint") > events.indexOf("discard-staged-progress"))
        assertTrue(events.indexOf("vacuum") > events.indexOf("checkpoint"))
    }

    private class FakeMarker(initial: Boolean = false) : ClearAllPendingMarker {
        private var flag = initial
        var writable = true
        val writes = mutableListOf<String>()

        override val isSet: Boolean get() = flag

        override fun mark(): Boolean {
            writes += "mark"
            if (!writable) return false
            flag = true
            return true
        }

        override fun clear(): Boolean {
            writes += "clear"
            if (!writable) return false
            flag = false
            return true
        }
    }

    @Test
    fun thePendingFlagIsOnDiskBeforeAnythingIsTouched_andTheNextLaunchResumesIt() = runTest {
        // A note left by an earlier process is resumed by merely creating the controller on
        // process start (the startup hook), before any screen can ask for a wipe.
        val marker = FakeMarker(initial = true)
        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val events = mutableListOf<String>()
        val controller = startClearAllOnProcessStart(
            scope = appScope,
            pending = marker,
            wipe = { stopWriters ->
                events += if (marker.isSet) "wipe:note-set" else "wipe:note-missing"
                stopWriters()
                ClearAllWipeOutcome()
            }
        )
        assertTrue("constructing the process owner starts the resume", controller.isRunning.value)
        assertTrue("nothing ran until the dispatcher advanced", events.isEmpty())

        runCurrent()

        assertEquals(listOf("wipe:note-set"), events)
        assertTrue("the note was on disk before anything ran", marker.writes == listOf("mark", "clear"))
        assertFalse(marker.isSet)
        assertFalse(controller.isRunning.value)
        val resumed = controller.takeUnreportedOutcome()
        assertTrue("the user is told this was the earlier wipe", resumed?.resumed == true)
        assertNull(controller.takeUnreportedOutcome())
    }

    @Test
    fun theWipeOutlivesTheScopeThatAskedForIt_evenThroughTheProcessStartEntry() = runTest {
        val marker = FakeMarker()
        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        var finished = false
        val controller = startClearAllOnProcessStart(
            scope = appScope,
            pending = marker,
            wipe = {
                gate.await()
                finished = true
                ClearAllWipeOutcome()
            }
        )
        // The Activity/ViewModel asks for the wipe from its own scope, which stays alive for as
        // long as the screen is there.
        val requesterScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var startResult: ClearAllStart? = null
        requesterScope.launch {
            startResult = controller.start()
            awaitCancellation()
        }
        runCurrent()
        assertEquals(ClearAllStart.STARTED, startResult)
        assertTrue(controller.isRunning.value)

        // The Activity/ViewModel that asked goes away mid-wipe, and with it the scope that asked;
        // the application scope keeps the wipe.
        requesterScope.cancel()
        runCurrent()
        assertTrue(
            "the wipe is not cancelled with the scope that asked for it",
            controller.isRunning.value
        )
        assertFalse(finished)

        gate.complete(Unit)
        runCurrent()
        assertTrue("the wipe ran to its end", finished)
        assertFalse(marker.isSet)
        assertFalse(controller.isRunning.value)
        assertEquals(ClearAllWipeOutcome(), controller.takeUnreportedOutcome())
    }

    /** A dispatcher that runs a coroutine inline, like `Dispatchers.Main.immediate` on the main thread. */
    private object ImmediateDispatcher : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = false
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }

    @Test
    fun aPendingWipeResumesOnProcessStartImmediately_withoutAnyScreenRequestingIt() {
        val marker = FakeMarker(initial = true)
        val events = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + ImmediateDispatcher)

        val controller = startClearAllOnProcessStart(
            scope = scope,
            pending = marker,
            wipe = { stopWriters ->
                events += if (marker.isSet) "wipe:note-set" else "wipe:note-missing"
                stopWriters()
                ClearAllWipeOutcome(clearedFiles = 1)
            }
        )

        // With the immediate dispatcher the LAZY launch runs to its end inline, but only after it
        // is registered; the caller never called start() and no UI exists yet.
        assertEquals(listOf("wipe:note-set"), events)
        assertFalse(marker.isSet)
        assertFalse(controller.isRunning.value)
        val outcome = controller.takeUnreportedOutcome()
        assertEquals(ClearAllWipeOutcome(clearedFiles = 1).copy(resumed = true), outcome)
        assertNull(controller.takeUnreportedOutcome())
    }

    @Test
    fun handoffExposesPendingNoteUnresolvedSeparatelyFromRunning_andClearRetryStarts() {
        val harness = HandoffHarness()
        val owner = harness.owner
        val handoff = harness.handoff

        assertSame(owner.pendingNoteUnresolved, handoff.pendingNoteUnresolved)
        assertSame(owner.startupResumeResult, handoff.startupResumeResult)
        assertFalse(handoff.startupResumeRefused)

        owner.setStartupResumeResult(ClearAllStart.PENDING_FLAG_NOT_SAVED)
        assertTrue(handoff.startupResumeRefused)
        owner.setStartupResumeResult(null)
        assertFalse(handoff.startupResumeRefused)

        owner.setPendingNoteUnresolved(true)
        assertTrue(handoff.pendingNoteUnresolved.value)
        assertFalse(handoff.isClearingAllData.value)

        handoff.clearAllCredentials()

        assertEquals("the wipe is handed to the application owner", 1, owner.startCalls)
        assertEquals(
            listOf(ResourceFileAppStrings()[R.string.viewmodel_clearing_in_progress]),
            harness.messages
        )
        assertEquals(
            listOf("bump-epoch", "end-sign-in", "cancel-oauth", "reset-pointers"),
            harness.events
        )
        owner.setRunning(false)
        assertFalse(handoff.isClearingAllData.value)
        assertTrue("an owed note stays unresolved after the run ends", handoff.pendingNoteUnresolved.value)
    }

    @Test
    fun bindOwnerMirrorsPendingNoteUnresolvedAndStartupResume_whenOwnerIsDeferred() = runTest {
        val owner = FakeOwner()
        val handoff = ClearAllHandoff(
            owner = null,
            clearableWriters = ClearAllWriters(),
            cancelDownload = {},
            onWritersStopped = {},
            forgetStoppedWriters = {},
            refusedMessage = { ResourceFileAppStrings()[R.string.viewmodel_clear_start_refused] },
            inProgressMessage = { ResourceFileAppStrings()[R.string.viewmodel_clearing_in_progress] },
            maintenanceBusyMessage = { ResourceFileAppStrings()[R.string.viewmodel_clear_aborted_maintenance] },
            bumpClearEpoch = {},
            endOneDriveSignIn = {},
            cancelOAuthCallbacks = {},
            resetLibraryPointers = {},
            emitSnackbar = {},
            ownerProvider = { owner }
        )

        assertFalse(handoff.pendingNoteUnresolved.value)
        assertNull(handoff.startupResumeResult.value)
        assertFalse(handoff.startupResumeRefused)

        owner.setPendingNoteUnresolved(true)
        owner.setStartupResumeResult(ClearAllStart.BUSY_MAINTENANCE)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))

        handoff.bindOwner(owner, scope)
        runCurrent()

        assertTrue(handoff.pendingNoteUnresolved.value)
        assertEquals(ClearAllStart.BUSY_MAINTENANCE, handoff.startupResumeResult.value)
        assertTrue(handoff.startupResumeRefused)

        owner.setPendingNoteUnresolved(false)
        owner.setStartupResumeResult(ClearAllStart.STARTED)
        runCurrent()

        assertFalse(handoff.pendingNoteUnresolved.value)
        assertEquals(ClearAllStart.STARTED, handoff.startupResumeResult.value)
        assertFalse(handoff.startupResumeRefused)

        handoff.bindOwner(owner, scope)
        runCurrent()

        assertFalse(handoff.pendingNoteUnresolved.value)
        assertEquals(ClearAllStart.STARTED, handoff.startupResumeResult.value)
        assertFalse(handoff.startupResumeRefused)

        scope.cancel()
        runCurrent()
    }

    @Test
    fun resumeRejectedOwner_isUnresolvedAndRefusedWhileNotRunningThroughHandoff() = runTest {
        val marker = FakeMarker(initial = true)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val rejected = ClearAllDataController(
            scope = scope,
            pending = marker,
            wipe = { ClearAllWipeOutcome() },
            acquireStartLease = { null }
        )
        val rejectedHandoff = ClearAllHandoff(
            owner = rejected.asClearAllDataOwner(),
            clearableWriters = ClearAllWriters(),
            cancelDownload = {},
            onWritersStopped = {},
            forgetStoppedWriters = {},
            refusedMessage = { ResourceFileAppStrings()[R.string.viewmodel_clear_start_refused] },
            inProgressMessage = { ResourceFileAppStrings()[R.string.viewmodel_clearing_in_progress] },
            maintenanceBusyMessage = { ResourceFileAppStrings()[R.string.viewmodel_clear_aborted_maintenance] },
            bumpClearEpoch = {},
            endOneDriveSignIn = {},
            cancelOAuthCallbacks = {},
            resetLibraryPointers = {},
            emitSnackbar = {}
        )

        assertFalse(rejectedHandoff.isClearingAllData.value)
        assertTrue(rejectedHandoff.pendingNoteUnresolved.value)
        assertEquals(ClearAllStart.BUSY_MAINTENANCE, rejectedHandoff.startupResumeResult.value)
        assertTrue(rejectedHandoff.startupResumeRefused)

        val resumed = ClearAllDataController(
            scope = scope,
            pending = marker,
            wipe = { ClearAllWipeOutcome() }
        )
        val resumedHandoff = ClearAllHandoff(
            owner = resumed.asClearAllDataOwner(),
            clearableWriters = ClearAllWriters(),
            cancelDownload = {},
            onWritersStopped = {},
            forgetStoppedWriters = {},
            refusedMessage = { ResourceFileAppStrings()[R.string.viewmodel_clear_start_refused] },
            inProgressMessage = { ResourceFileAppStrings()[R.string.viewmodel_clearing_in_progress] },
            maintenanceBusyMessage = { ResourceFileAppStrings()[R.string.viewmodel_clear_aborted_maintenance] },
            bumpClearEpoch = {},
            endOneDriveSignIn = {},
            cancelOAuthCallbacks = {},
            resetLibraryPointers = {},
            emitSnackbar = {}
        )
        runCurrent()

        assertFalse(resumedHandoff.pendingNoteUnresolved.value)
        assertEquals(ClearAllStart.STARTED, resumedHandoff.startupResumeResult.value)
        assertFalse(resumedHandoff.startupResumeRefused)
        assertFalse(marker.isSet)
    }
}
