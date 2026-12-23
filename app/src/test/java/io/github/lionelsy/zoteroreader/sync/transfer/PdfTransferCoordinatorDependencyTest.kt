package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression coverage for P1-3: the scheduler refuses a second transfer for an attachment key
 * that is already held and names the holder instead ([TransferScheduler.SubmitOutcome.Existing]),
 * and the coordinator must keep the refused item as a follower of that holder rather than drop
 * the answer. Covers both orphan paths (a retry behind an existing transfer of the same
 * attachment, and several conflicting followers of one running target), the releases needed when
 * a queued leader is cancelled or skipped, and the cancellation atomicity the fix must preserve.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfTransferCoordinatorDependencyTest {

    private fun attachment(key: String, title: String = "Paper $key") = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        title = title,
        filename = "$key.pdf",
        contentType = "application/pdf"
    )

    /**
     * Tracks how many resolvers are inside at the same time, without asserting inside a resolver:
     * an assertion thrown from a resolver would be caught by the coordinator and reported as a
     * business failure instead of a test failure.
     */
    private class SerialProbe {
        private var running = 0
        var maxRunning = 0
            private set

        fun enter() {
            running++
            if (running > maxRunning) maxRunning = running
        }

        fun exit() {
            running--
        }
    }

    /**
     * Scripted resolver for one transfer. [failFirstCall] models a transient, retryable failure;
     * [failAfterGateWith] models a source failure that only happens once its gate opens; gates
     * keep a transfer parked at a known point. A non-cancellable gate holds the coroutine inside
     * the target's cancellation settling window even after [Job.cancel] was requested.
     */
    private class TransferProbe(
        private val key: String,
        private val gate: CompletableDeferred<Unit>? = null,
        private val gateIsNonCancellable: Boolean = false,
        private val failFirstCall: Boolean = false,
        private val failAfterGateWith: Throwable? = null,
        private val serial: SerialProbe? = null
    ) {
        var calls: Int = 0
            private set

        fun resolver(): suspend () -> Result<File> = {
            calls++
            serial?.enter()
            try {
                if (failFirstCall && calls == 1) {
                    Result.failure<File>(IllegalStateException("temporary"))
                } else {
                    val heldGate = gate
                    if (heldGate != null) {
                        if (gateIsNonCancellable) {
                            withContext(NonCancellable) { heldGate.await() }
                        } else {
                            heldGate.await()
                        }
                    }
                    val failure = failAfterGateWith
                    if (failure != null) {
                        Result.failure<File>(failure)
                    } else {
                        Result.success(File("/tmp/$key.pdf"))
                    }
                }
            } finally {
                serial?.exit()
            }
        }
    }

    /** Shared harness: real coordinator and scheduler, plus a tracker whose leases are observable. */
    private class Fixture(scope: CoroutineScope) {
        var starts = 0
            private set
        var stops = 0
            private set
        val tracker = ForegroundWorkTracker({ starts++ }, { stops++ })
        val coordinator = PdfTransferCoordinator(scope = scope, workTracker = tracker)
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        val handles = mutableListOf<TransferHandle>()

        fun gate(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { gates += it }

        fun track(handle: TransferHandle): TransferHandle {
            handles += handle
            return handle
        }

        /** Rows are always selected by transfer id: one attachment key can have several rows. */
        fun row(handle: TransferHandle): TransferItemSnapshot =
            coordinator.queue.value.items.first { it.id == handle.transferId }

        fun releaseAllGates() {
            gates.forEach { it.complete(Unit) }
        }

        /** Common tail: every handle completed, no work left, foreground lease gone. */
        fun assertSettled() {
            handles.forEach { handle ->
                assertTrue(
                    "transfer ${handle.transferId} must have completed its result; queue=" +
                        coordinator.queue.value.items.map { it.id to it.state },
                    handle.result.isCompleted
                )
            }
            val snapshot = coordinator.queue.value
            assertFalse(
                "queue must have no active work once every transfer settled; items=" +
                    snapshot.items.map { it.id to it.state },
                snapshot.hasActiveWork
            )
            assertEquals("queuedCount must be zero after settling", 0, snapshot.queuedCount)
            assertEquals("activeCount must be zero after settling", 0, snapshot.activeCount)
            assertEquals("foreground work lease must be released", AppWorkSnapshot(), tracker.snapshot.value)
            assertTrue("the foreground service must have been started for this work", starts >= 1)
            assertEquals("the foreground service must be stopped as often as it was started", starts, stops)
        }
    }

    private class QueuedLeader(
        val e1: TransferHandle,
        val p1: TransferHandle,
        val p2: TransferHandle,
        val e2: TransferHandle,
        val retried: TransferHandle,
        val e1Probe: TransferProbe,
        val e2Probe: TransferProbe,
        val gateP1: CompletableDeferred<Unit>,
        val gateP2: CompletableDeferred<Unit>,
        val gateE2: CompletableDeferred<Unit>
    )

    private fun requireHandle(message: String, handle: TransferHandle?): TransferHandle {
        assertNotNull(message, handle)
        return handle!!
    }

    /**
     * Fixed construction order for "E1 follows a queued E2": E1 must fail before the batch
     * placeholders fill both batch slots, and E1/E2 must share the batch priority, otherwise a
     * promotion lets E2 take the reserved interactive slot and the follower scenario disappears.
     */
    private fun queuedLeaderSetup(
        fixture: Fixture,
        advance: () -> Unit,
        e2BatchId: String? = null
    ): QueuedLeader {
        val gateP1 = fixture.gate()
        val gateP2 = fixture.gate()
        val gateE2 = fixture.gate()
        val e1Probe = TransferProbe("K", failFirstCall = true)
        val e1 = fixture.track(
            fixture.coordinator.enqueue(
                attachment("K"),
                TransferKind.TRANSLATION_BATCH,
                resolver = e1Probe.resolver()
            )
        )
        advance()
        assertEquals(
            "E1 must have failed before the batch placeholders take the slots",
            TransferItemState.FAILED,
            fixture.row(e1).state
        )
        val p1 = fixture.track(
            fixture.coordinator.enqueue(
                attachment("P1"),
                TransferKind.TRANSLATION_BATCH,
                resolver = TransferProbe("P1", gate = gateP1).resolver()
            )
        )
        val p2 = fixture.track(
            fixture.coordinator.enqueue(
                attachment("P2"),
                TransferKind.TRANSLATION_BATCH,
                resolver = TransferProbe("P2", gate = gateP2).resolver()
            )
        )
        advance()
        assertEquals("P1 must occupy a batch slot", TransferItemState.RUNNING, fixture.row(p1).state)
        assertEquals("P2 must occupy a batch slot", TransferItemState.RUNNING, fixture.row(p2).state)
        assertEquals("both batch slots must be full", 2, fixture.coordinator.queue.value.activeCount)
        val e2Probe = TransferProbe("K", gate = gateE2)
        val e2 = fixture.track(
            fixture.coordinator.enqueue(
                attachment("K"),
                TransferKind.TRANSLATION_BATCH,
                batchId = e2BatchId,
                resolver = e2Probe.resolver()
            )
        )
        advance()
        assertEquals(
            "E2 must stay queued while both batch slots are occupied",
            TransferItemState.QUEUED,
            fixture.row(e2).state
        )
        val retried = fixture.track(
            requireHandle(
                "retrying E1 while E2 owns the same attachment must return a handle",
                fixture.coordinator.retryItem(e1.transferId)
            )
        )
        return QueuedLeader(e1, p1, p2, e2, retried, e1Probe, e2Probe, gateP1, gateP2, gateE2)
    }

    @Test
    fun retryBehindARunningTransferOfTheSameAttachmentRunsAfterIt() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val e1Probe = TransferProbe("K", failFirstCall = true)
            val e1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = e1Probe.resolver()
                )
            )
            runCurrent()
            assertEquals("E1 must fail first", TransferItemState.FAILED, fixture.row(e1).state)
            val gateE2 = fixture.gate()
            val e2Probe = TransferProbe("K", gate = gateE2)
            val e2 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = e2Probe.resolver()
                )
            )
            runCurrent()
            assertEquals(
                "E2 must be running so the retry of E1 meets a live transfer of the same attachment",
                TransferItemState.RUNNING,
                fixture.row(e2).state
            )
            assertEquals("E2's resolver must have entered once", 1, e2Probe.calls)
            val retried = fixture.track(
                requireHandle(
                    "retrying E1 behind a running transfer of the same attachment must return a handle",
                    fixture.coordinator.retryItem(e1.transferId)
                )
            )
            assertEquals("the retried row must be queued", TransferItemState.QUEUED, fixture.row(retried).state)
            gateE2.complete(Unit)
            runCurrent()
            assertEquals(
                "E1's resolver must run its second attempt after E2 settles; an orphaned retry leaves it at one call",
                2,
                e1Probe.calls
            )
            assertTrue("the retry handle must complete after E1 runs", retried.result.isCompleted)
            assertTrue("the retried transfer must succeed", retried.result.getCompleted().isSuccess)
            assertEquals("E2 must succeed", TransferItemState.SUCCEEDED, fixture.row(e2).state)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun retryBehindAQueuedTransferOfTheSameAttachmentRunsAfterIt() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val setup = queuedLeaderSetup(fixture, advance = { runCurrent() })
            setup.gateP1.complete(Unit)
            setup.gateP2.complete(Unit)
            runCurrent()
            assertEquals("E2 must start once a batch slot frees", TransferItemState.RUNNING, fixture.row(setup.e2).state)
            assertEquals("E2's resolver must be invoked once it starts", 1, setup.e2Probe.calls)
            assertEquals("E1 must still wait behind E2 while E2 runs", 1, setup.e1Probe.calls)
            setup.gateE2.complete(Unit)
            runCurrent()
            assertEquals(
                "E1's resolver must run its second attempt after the queued E2 settles; an orphaned retry leaves it at one call",
                2,
                setup.e1Probe.calls
            )
            assertTrue("the retry handle must complete after E1 runs", setup.retried.result.isCompleted)
            assertTrue("the retried transfer must succeed", setup.retried.result.getCompleted().isSuccess)
            assertEquals("E2 must succeed", TransferItemState.SUCCEEDED, fixture.row(setup.e2).state)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun conflictingFollowersOfOneTransferRunOneAfterAnother() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val serial = SerialProbe()
            val gateT = fixture.gate()
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.REDOWNLOAD,
                    redownload = true,
                    resolver = TransferProbe("K", gate = gateT, serial = serial).resolver()
                )
            )
            runCurrent()
            assertEquals(
                "the target must be running before conflicting requests arrive",
                TransferItemState.RUNNING,
                fixture.row(t).state
            )
            val gateA = fixture.gate()
            val aProbe = TransferProbe("K", gate = gateA, serial = serial)
            val a = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.EXTERNAL_OPEN,
                    resolver = aProbe.resolver()
                )
            )
            val gateB = fixture.gate()
            val bProbe = TransferProbe("K", gate = gateB, serial = serial)
            val b = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.READER_OPEN,
                    resolver = bProbe.resolver()
                )
            )
            val gateC = fixture.gate()
            val cProbe = TransferProbe("K", gate = gateC, serial = serial)
            val c = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.EXTERNAL_OPEN,
                    resolver = cProbe.resolver()
                )
            )
            assertEquals("A must wait behind the running target", TransferItemState.QUEUED, fixture.row(a).state)
            assertEquals("B must wait behind the running target", TransferItemState.QUEUED, fixture.row(b).state)
            assertEquals("C must wait behind the running target", TransferItemState.QUEUED, fixture.row(c).state)
            gateT.complete(Unit)
            runCurrent()
            gateA.complete(Unit)
            runCurrent()
            gateB.complete(Unit)
            runCurrent()
            gateC.complete(Unit)
            runCurrent()
            assertEquals("A's resolver must run once", 1, aProbe.calls)
            assertEquals(
                "B's resolver must run once after A settles; dropping the scheduler's Existing outcome orphans it",
                1,
                bProbe.calls
            )
            assertEquals(
                "C's resolver must run once after B settles; dropping the scheduler's Existing outcome orphans it",
                1,
                cProbe.calls
            )
            assertEquals("transfers of one attachment must never overlap", 1, serial.maxRunning)
            listOf(t, a, b, c).forEach { handle ->
                assertTrue("transfer ${handle.transferId} must be completed", handle.result.isCompleted)
                assertTrue("transfer ${handle.transferId} must succeed", handle.result.getCompleted().isSuccess)
            }
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun cancellingAQueuedLeaderReleasesItsFollower() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val setup = queuedLeaderSetup(fixture, advance = { runCurrent() })
            assertTrue(
                "cancelling the queued leader must report a change",
                fixture.coordinator.cancelItem(setup.e2.transferId)
            )
            assertEquals(
                "the queued leader must be CANCELLED at once",
                TransferItemState.CANCELLED,
                fixture.row(setup.e2).state
            )
            setup.gateP1.complete(Unit)
            setup.gateP2.complete(Unit)
            runCurrent()
            assertEquals(
                "the follower must run after its cancelled leader releases it; an orphaned retry leaves E1 at one call",
                2,
                setup.e1Probe.calls
            )
            assertTrue("the retry handle must complete after E1 runs", setup.retried.result.isCompleted)
            assertTrue("the retried transfer must succeed", setup.retried.result.getCompleted().isSuccess)
            assertEquals(
                "the cancelled leader stays CANCELLED",
                TransferItemState.CANCELLED,
                fixture.row(setup.e2).state
            )
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun cancellingTheBatchOfAQueuedLeaderReleasesItsFollowerFromOutsideTheBatch() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val setup = queuedLeaderSetup(fixture, advance = { runCurrent() }, e2BatchId = "B")
            assertTrue("cancelling batch B must report a change", fixture.coordinator.cancelBatch("B"))
            assertEquals(
                "the queued leader must be CANCELLED at once",
                TransferItemState.CANCELLED,
                fixture.row(setup.e2).state
            )
            val batch = fixture.coordinator.queue.value.batches.first { it.id == "B" }
            assertEquals(
                "the batch whose only member was cancelled must be CANCELLED",
                TransferBatchState.CANCELLED,
                batch.state
            )
            setup.gateP1.complete(Unit)
            setup.gateP2.complete(Unit)
            runCurrent()
            assertEquals(
                "the follower outside batch B must run after its cancelled leader releases it; an orphaned retry leaves E1 at one call",
                2,
                setup.e1Probe.calls
            )
            assertTrue("the retry handle must complete after E1 runs", setup.retried.result.isCompleted)
            assertTrue("the retried transfer must succeed", setup.retried.result.getCompleted().isSuccess)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun sourceStopSkipOfAQueuedLeaderReleasesItsFollower() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val e1Probe = TransferProbe("K", failFirstCall = true)
            val e1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = e1Probe.resolver()
                )
            )
            runCurrent()
            assertEquals("E1 must fail first so it can be retried later", TransferItemState.FAILED, fixture.row(e1).state)
            val gateF1 = fixture.gate()
            val gateP = fixture.gate()
            val gateE2 = fixture.gate()
            val f1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("F"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = TransferProbe(
                        "F",
                        gate = gateF1,
                        failAfterGateWith = OneDriveAuthException("expired")
                    ).resolver()
                )
            )
            val p = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("P"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = TransferProbe("P", gate = gateP).resolver()
                )
            )
            runCurrent()
            assertEquals("F1 must be running before its gated failure", TransferItemState.RUNNING, fixture.row(f1).state)
            assertEquals("P must be running", TransferItemState.RUNNING, fixture.row(p).state)
            val e2Probe = TransferProbe("K", gate = gateE2)
            val e2 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = e2Probe.resolver()
                )
            )
            runCurrent()
            assertEquals(
                "E2 must stay queued behind the two running batch items",
                TransferItemState.QUEUED,
                fixture.row(e2).state
            )
            val retried = fixture.track(
                requireHandle(
                    "retrying E1 before F1 fails must return a handle",
                    fixture.coordinator.retryItem(e1.transferId)
                )
            )
            assertEquals("the retried E1 must be queued behind E2", TransferItemState.QUEUED, fixture.row(retried).state)
            gateF1.complete(Unit)
            runCurrent()
            assertEquals("E2 must be skipped when its batch source stops", TransferItemState.SKIPPED, fixture.row(e2).state)
            assertTrue("the skipped E2 must complete its result", e2.result.isCompleted)
            assertTrue(
                "the skipped E2 must fail with TransferSourceStoppedException",
                e2.result.getCompleted().exceptionOrNull() is TransferSourceStoppedException
            )
            assertEquals(
                "the follower of a skipped queued leader must run its second attempt",
                2,
                e1Probe.calls
            )
            assertTrue("the retry handle must complete after E1 runs", retried.result.isCompleted)
            assertTrue("the retried transfer must succeed", retried.result.getCompleted().isSuccess)
            gateP.complete(Unit)
            runCurrent()
            assertEquals("P must still complete successfully", TransferItemState.SUCCEEDED, fixture.row(p).state)
            assertTrue("P's handle must be completed", p.result.isCompleted)
            assertTrue("P must succeed", p.result.getCompleted().isSuccess)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun aFollowerWhoseLeaderWasReplacedRunsAfterTheReplacement() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val gateE0 = fixture.gate()
            val e0Probe = TransferProbe("K", gate = gateE0, failFirstCall = true)
            val e0 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = e0Probe.resolver()
                )
            )
            runCurrent()
            assertEquals("E0 must fail first", TransferItemState.FAILED, fixture.row(e0).state)
            val gateT = fixture.gate()
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.REDOWNLOAD,
                    redownload = true,
                    resolver = TransferProbe("K", gate = gateT, gateIsNonCancellable = true).resolver()
                )
            )
            runCurrent()
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            val gateF = fixture.gate()
            val fProbe = TransferProbe("K", gate = gateF)
            val f = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.EXTERNAL_OPEN,
                    resolver = fProbe.resolver()
                )
            )
            assertEquals("F must wait behind the running T", TransferItemState.QUEUED, fixture.row(f).state)
            assertTrue("cancelling T must report a change", fixture.coordinator.cancelItem(t.transferId))
            val retried = fixture.track(
                requireHandle(
                    "retrying E0 in T's cancellation window must return a handle",
                    fixture.coordinator.retryItem(e0.transferId)
                )
            )
            runCurrent()
            assertEquals(
                "E0 must run on its retry while T is still settling",
                TransferItemState.RUNNING,
                fixture.row(retried).state
            )
            assertEquals("E0's resolver must be invoked a second time", 2, e0Probe.calls)
            gateT.complete(Unit)
            runCurrent()
            assertEquals(
                "F must wait for the replacement E0, so its resolver must not run when T settles",
                0,
                fProbe.calls
            )
            assertEquals("F must still be queued behind E0", TransferItemState.QUEUED, fixture.row(f).state)
            gateE0.complete(Unit)
            runCurrent()
            assertEquals(
                "F must run once the replacement leader E0 settles; dropping Existing(E0) orphans it",
                1,
                fProbe.calls
            )
            gateF.complete(Unit)
            runCurrent()
            assertTrue("F's handle must be completed", f.result.isCompleted)
            assertTrue("F must succeed", f.result.getCompleted().isSuccess)
            assertTrue("the retry handle must complete after E0 succeeds", retried.result.isCompleted)
            assertTrue("the retried E0 must succeed", retried.result.getCompleted().isSuccess)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun theLeaderShowsThePriorityTheQueueGaveIt() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val e1Probe = TransferProbe("K", failFirstCall = true)
            val e1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.READER_OPEN,
                    resolver = e1Probe.resolver()
                )
            )
            runCurrent()
            assertEquals("E1 must fail first", TransferItemState.FAILED, fixture.row(e1).state)
            val gateP1 = fixture.gate()
            val gateP2 = fixture.gate()
            val p1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("P1"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = TransferProbe("P1", gate = gateP1).resolver()
                )
            )
            val p2 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("P2"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = TransferProbe("P2", gate = gateP2).resolver()
                )
            )
            runCurrent()
            assertEquals("P1 must occupy a batch slot", TransferItemState.RUNNING, fixture.row(p1).state)
            assertEquals("P2 must occupy a batch slot", TransferItemState.RUNNING, fixture.row(p2).state)
            val gateE2 = fixture.gate()
            val e2Probe = TransferProbe("K", gate = gateE2)
            val e2 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.COLLECTION_PREFETCH,
                    resolver = e2Probe.resolver()
                )
            )
            runCurrent()
            assertEquals(
                "E2 must wait while both batch slots are occupied",
                TransferItemState.QUEUED,
                fixture.row(e2).state
            )
            val retried = fixture.track(
                requireHandle(
                    "retrying E1 behind the queued E2 must return a handle",
                    fixture.coordinator.retryItem(e1.transferId)
                )
            )
            val e2Row = fixture.row(e2)
            assertEquals(
                "the promoted leader must publish the interactive priority the scheduler gave it",
                TransferPriority.INTERACTIVE,
                e2Row.priority
            )
            assertEquals(
                "the promoted leader must take the reserved interactive slot",
                TransferItemState.RUNNING,
                e2Row.state
            )
            val e1Row = fixture.row(retried)
            assertEquals("the retried row must remain queued behind the leader", TransferItemState.QUEUED, e1Row.state)
            assertEquals(
                "the retried interactive row keeps its interactive priority",
                TransferPriority.INTERACTIVE,
                e1Row.priority
            )
            assertEquals(
                "retry and the promoted leader must both be visible under the same attachment key",
                2,
                fixture.coordinator.queue.value.items.count { it.attachmentKey == "K" }
            )
            gateE2.complete(Unit)
            gateP1.complete(Unit)
            gateP2.complete(Unit)
            runCurrent()
            assertEquals("E2 must succeed", TransferItemState.SUCCEEDED, fixture.row(e2).state)
            assertEquals(
                "E1 must run and succeed after E2 settles",
                TransferItemState.SUCCEEDED,
                fixture.row(retried).state
            )
            assertTrue("the retry handle must be completed", retried.result.isCompleted)
            assertTrue("the retried transfer must succeed", retried.result.getCompleted().isSuccess)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun aWaitingFollowerThatIsAdmittedByALaterRequestStartsAtOnce() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val gateT = fixture.gate()
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.REDOWNLOAD,
                    redownload = true,
                    resolver = TransferProbe("K", gate = gateT, gateIsNonCancellable = true).resolver()
                )
            )
            runCurrent()
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            val gateF = fixture.gate()
            val fProbe = TransferProbe("K", gate = gateF)
            val f = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.READER_OPEN,
                    resolver = fProbe.resolver()
                )
            )
            assertEquals("F must wait behind the running T", TransferItemState.QUEUED, fixture.row(f).state)
            assertTrue("cancelling T must report a change", fixture.coordinator.cancelItem(t.transferId))
            val g = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.READER_OPEN,
                    batchId = "G",
                    resolver = { Result.success(File("/tmp/g.pdf")) }
                )
            )
            assertEquals(
                "the later request must rewrite the waiting follower rather than add a row",
                f.transferId,
                g.transferId
            )
            runCurrent()
            assertFalse("T must still be inside its cancellation settling window", t.result.isCompleted)
            assertEquals(
                "the follower admitted by the later request must start at once, without waiting for T to settle",
                1,
                fProbe.calls
            )
            gateT.complete(Unit)
            gateF.complete(Unit)
            runCurrent()
            assertTrue("F's handle must be completed", f.result.isCompleted)
            assertTrue("F must succeed", f.result.getCompleted().isSuccess)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun aFollowerRewrittenByALaterRequestStillWaitsForItsLeader() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val setup = queuedLeaderSetup(fixture, advance = { runCurrent() })
            val g = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "G",
                    resolver = { Result.success(File("/tmp/g.pdf")) }
                )
            )
            assertEquals(
                "the later batch request must rewrite the waiting item in place",
                setup.retried.transferId,
                g.transferId
            )
            setup.gateP1.complete(Unit)
            setup.gateP2.complete(Unit)
            runCurrent()
            assertEquals("E2 must run once a batch slot frees", TransferItemState.RUNNING, fixture.row(setup.e2).state)
            assertEquals("E2's resolver must run once when it starts", 1, setup.e2Probe.calls)
            assertEquals(
                "rewriting the waiting follower must not start it while E2 is still running",
                1,
                setup.e1Probe.calls
            )
            setup.gateE2.complete(Unit)
            runCurrent()
            assertEquals("E2's resolver must run exactly once", 1, setup.e2Probe.calls)
            assertEquals(
                "the rewritten follower must run once E2 settles; dropping Existing(E2) at the rewrite orphans it",
                2,
                setup.e1Probe.calls
            )
            assertTrue("the retry handle must be completed", setup.retried.result.isCompleted)
            assertTrue("the retried transfer must succeed", setup.retried.result.getCompleted().isSuccess)
            assertEquals("E2 must succeed", TransferItemState.SUCCEEDED, fixture.row(setup.e2).state)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun aConflictingRequestThatRewritesAWaitingFollowerStartsAtOnce() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val gateT = fixture.gate()
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.REDOWNLOAD,
                    redownload = true,
                    resolver = TransferProbe("K", gate = gateT, gateIsNonCancellable = true).resolver()
                )
            )
            runCurrent()
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            val gateF = fixture.gate()
            val fProbe = TransferProbe("K", gate = gateF)
            val f = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.EXTERNAL_OPEN,
                    resolver = fProbe.resolver()
                )
            )
            assertEquals("F must wait behind the running T", TransferItemState.QUEUED, fixture.row(f).state)
            assertTrue("cancelling T must report a change", fixture.coordinator.cancelItem(t.transferId))
            val gateG = fixture.gate()
            val gProbe = TransferProbe("K", gate = gateG)
            val g = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.READER_OPEN,
                    batchId = "G",
                    resolver = gProbe.resolver()
                )
            )
            assertEquals(
                "the conflicting request must rewrite the waiting follower in place",
                f.transferId,
                g.transferId
            )
            runCurrent()
            assertFalse("T must still be inside its cancellation settling window", t.result.isCompleted)
            assertEquals(
                "the conflicting rewrite must replace the waiting follower's resolver, so its original resolver never runs",
                0,
                fProbe.calls
            )
            assertEquals(
                "the conflicting rewrite must pump the admitted follower at once, without waiting for T to settle",
                1,
                gProbe.calls
            )
            gateT.complete(Unit)
            gateG.complete(Unit)
            runCurrent()
            assertTrue("F's handle must be completed", f.result.isCompleted)
            assertTrue("F must succeed", f.result.getCompleted().isSuccess)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun aSingleConflictFollowerRunsAfterItsTargetSettles() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val gateT = fixture.gate()
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.REDOWNLOAD,
                    redownload = true,
                    resolver = TransferProbe("K", gate = gateT).resolver()
                )
            )
            runCurrent()
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            val gateF = fixture.gate()
            val fProbe = TransferProbe("K", gate = gateF)
            val f = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.EXTERNAL_OPEN,
                    resolver = fProbe.resolver()
                )
            )
            assertEquals("F must wait behind the running T", TransferItemState.QUEUED, fixture.row(f).state)
            gateT.complete(Unit)
            runCurrent()
            assertEquals("the follower must start once its target settles", 1, fProbe.calls)
            assertEquals("F must be running on its own gate", TransferItemState.RUNNING, fixture.row(f).state)
            gateF.complete(Unit)
            runCurrent()
            assertTrue("F's handle must be completed", f.result.isCompleted)
            assertTrue("F must succeed", f.result.getCompleted().isSuccess)
            assertTrue("T's handle must be completed", t.result.isCompleted)
            assertTrue("T must succeed", t.result.getCompleted().isSuccess)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun cancellingAFollowerCompletesItsWaiterAndLeavesTheLeaderRunning() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val gateT = fixture.gate()
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.REDOWNLOAD,
                    redownload = true,
                    resolver = TransferProbe("K", gate = gateT).resolver()
                )
            )
            runCurrent()
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            val gateF = fixture.gate()
            val fProbe = TransferProbe("K", gate = gateF)
            val f = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.EXTERNAL_OPEN,
                    resolver = fProbe.resolver()
                )
            )
            assertEquals("F must wait behind the running T", TransferItemState.QUEUED, fixture.row(f).state)
            assertTrue(
                "cancelling the waiting follower must report a change",
                fixture.coordinator.cancelItem(f.transferId)
            )
            val fRow = fixture.row(f)
            assertEquals("the follower must be CANCELLED", TransferItemState.CANCELLED, fRow.state)
            assertFalse("a cancelled row must not be retryable", fRow.retryable)
            assertNull("a cancelled row must carry no failure message", fRow.failureMessage)
            assertTrue("the cancelled follower must complete its result", f.result.isCompleted)
            assertTrue(
                "the cancelled follower must fail with DownloadCancelledException",
                f.result.getCompleted().exceptionOrNull() is DownloadCancelledException
            )
            assertEquals(
                "the leader must stay RUNNING while its follower is cancelled",
                TransferItemState.RUNNING,
                fixture.row(t).state
            )
            assertEquals(
                "only the leader must remain active",
                1,
                fixture.coordinator.queue.value.activeCount
            )
            assertEquals("cancelling a follower must not invoke its resolver", 0, fProbe.calls)
            gateT.complete(Unit)
            runCurrent()
            assertTrue("T's handle must be completed", t.result.isCompleted)
            assertTrue("T must succeed", t.result.getCompleted().isSuccess)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun cancellingABatchDoesNotStartTheFollowersItCancels() = runTest {
        val scopeJob = Job()
        val fixture = Fixture(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + scopeJob))
        try {
            val gateP1 = fixture.gate()
            val gateP2 = fixture.gate()
            val gateT = fixture.gate()
            val gateA = fixture.gate()
            val gateB = fixture.gate()
            val p1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("P1"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = TransferProbe("P1", gate = gateP1).resolver()
                )
            )
            val p2 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("P2"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = TransferProbe("P2", gate = gateP2).resolver()
                )
            )
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.REDOWNLOAD,
                    redownload = true,
                    resolver = TransferProbe("K", gate = gateT).resolver()
                )
            )
            runCurrent()
            assertEquals("P1 must occupy a batch slot", TransferItemState.RUNNING, fixture.row(p1).state)
            assertEquals("P2 must occupy a batch slot", TransferItemState.RUNNING, fixture.row(p2).state)
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            val aProbe = TransferProbe("K", gate = gateA)
            val a = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = aProbe.resolver()
                )
            )
            // B asks for a lower priority than A, so handing it over does not promote A into the
            // interactive slot: A stays queued behind the two running batch items.
            val bProbe = TransferProbe("K", gate = gateB)
            val b = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.COLLECTION_PREFETCH,
                    batchId = "B",
                    resolver = bProbe.resolver()
                )
            )
            assertEquals("A must wait behind T", TransferItemState.QUEUED, fixture.row(a).state)
            assertEquals("B must wait behind T", TransferItemState.QUEUED, fixture.row(b).state)
            gateT.complete(Unit)
            runCurrent()
            assertEquals(
                "once T settles, A must be queued behind the two running batch items",
                TransferItemState.QUEUED,
                fixture.row(a).state
            )
            assertEquals("neither follower may run before its batch is cancelled", 0, aProbe.calls)
            assertTrue("cancelling batch B must report a change", fixture.coordinator.cancelBatch("B"))
            runCurrent()
            assertEquals(
                "the queued batch member A must never start in the middle of its own batch's " +
                    "cancellation; a per-item cancel loop frees a batch slot and starts it",
                0,
                aProbe.calls
            )
            assertEquals(
                "the follower B inside the cancelled batch must never start; a per-item cancel " +
                    "loop releases it when A is cancelled",
                0,
                bProbe.calls
            )
            val aRow = fixture.row(a)
            val bRow = fixture.row(b)
            assertEquals(
                "A belongs to the cancelled batch and must be CANCELLED",
                TransferItemState.CANCELLED,
                aRow.state
            )
            assertEquals(
                "B belongs to the cancelled batch and must be CANCELLED",
                TransferItemState.CANCELLED,
                bRow.state
            )
            assertTrue("A's handle must be completed", a.result.isCompleted)
            assertTrue(
                "A must fail with DownloadCancelledException",
                a.result.getCompleted().exceptionOrNull() is DownloadCancelledException
            )
            assertTrue("B's handle must be completed", b.result.isCompleted)
            assertTrue(
                "B must fail with DownloadCancelledException",
                b.result.getCompleted().exceptionOrNull() is DownloadCancelledException
            )
            val batch = fixture.coordinator.queue.value.batches.first { it.id == "B" }
            assertEquals(
                "a batch with every member cancelled must be CANCELLED",
                TransferBatchState.CANCELLED,
                batch.state
            )
            gateP1.complete(Unit)
            gateP2.complete(Unit)
            runCurrent()
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
            scopeJob.cancel()
        }
    }

    @Test
    fun cancellingAKeyDoesNotStartTheFollowersItCancels() = runTest {
        val scopeJob = Job()
        val fixture = Fixture(CoroutineScope(UnconfinedTestDispatcher(testScheduler) + scopeJob))
        try {
            val gateT = fixture.gate()
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.REDOWNLOAD,
                    redownload = true,
                    resolver = TransferProbe("K", gate = gateT).resolver()
                )
            )
            runCurrent()
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            val gateA = fixture.gate()
            val aProbe = TransferProbe("K", gate = gateA)
            val a = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.EXTERNAL_OPEN,
                    resolver = aProbe.resolver()
                )
            )
            val gateB = fixture.gate()
            val bProbe = TransferProbe("K", gate = gateB)
            val b = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.READER_OPEN,
                    resolver = bProbe.resolver()
                )
            )
            assertEquals("A must wait behind T", TransferItemState.QUEUED, fixture.row(a).state)
            assertEquals("B must wait behind T", TransferItemState.QUEUED, fixture.row(b).state)
            assertTrue("cancelling the key must report a change", fixture.coordinator.cancelActiveForKey("K"))
            runCurrent()
            assertEquals("a follower that is itself cancelled must never start", 0, aProbe.calls)
            assertEquals("a follower that is itself cancelled must never start", 0, bProbe.calls)
            val aRow = fixture.row(a)
            val bRow = fixture.row(b)
            assertEquals("A must be CANCELLED", TransferItemState.CANCELLED, aRow.state)
            assertEquals("B must be CANCELLED", TransferItemState.CANCELLED, bRow.state)
            assertTrue("A's handle must be completed", a.result.isCompleted)
            assertTrue(
                "A must fail with DownloadCancelledException",
                a.result.getCompleted().exceptionOrNull() is DownloadCancelledException
            )
            assertTrue("B's handle must be completed", b.result.isCompleted)
            assertTrue(
                "B must fail with DownloadCancelledException",
                b.result.getCompleted().exceptionOrNull() is DownloadCancelledException
            )
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
            scopeJob.cancel()
        }
    }

    @Test
    fun aRetryBehindAnInteractiveLeaderDoesNotDowngradeIt() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val e1Probe = TransferProbe("K", failFirstCall = true)
            val e1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = e1Probe.resolver()
                )
            )
            runCurrent()
            assertEquals("E1 must fail first", TransferItemState.FAILED, fixture.row(e1).state)
            val gateT = fixture.gate()
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.READER_OPEN,
                    resolver = TransferProbe("K", gate = gateT).resolver()
                )
            )
            runCurrent()
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            val retried = fixture.track(
                requireHandle(
                    "retrying E1 behind the running interactive T must return a handle",
                    fixture.coordinator.retryItem(e1.transferId)
                )
            )
            val tRow = fixture.row(t)
            assertEquals(
                "retrying a batch item behind an interactive leader must not downgrade the leader's priority",
                TransferPriority.INTERACTIVE,
                tRow.priority
            )
            assertEquals("the leader must still be running", TransferItemState.RUNNING, tRow.state)
            assertEquals(
                "the retried batch row must wait as QUEUED",
                TransferItemState.QUEUED,
                fixture.row(retried).state
            )
            gateT.complete(Unit)
            runCurrent()
            // On the unfixed code the retry is dropped (path one), so E1 is left orphaned. Cancel any
            // leftover item so the shared settle assertions stay meaningful on both sides; after the
            // fix E1 has already run and completed here and this call is a no-op.
            fixture.coordinator.cancelItem(e1.transferId)
            runCurrent()
            assertTrue("the retried item must be settled either way", retried.result.isCompleted)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun aStaleEpochSettlementReleasesItsFollower() = runTest {
        val fixture = Fixture(backgroundScope)
        val gateT = fixture.gate()
        val t = fixture.track(
            fixture.coordinator.enqueue(
                attachment("K"),
                TransferKind.REDOWNLOAD,
                redownload = true,
                resolver = TransferProbe("K", gate = gateT).resolver()
            )
        )
        runCurrent()
        val gateF = fixture.gate()
        val fProbe = TransferProbe("K", gate = gateF)
        val f = fixture.track(
            fixture.coordinator.enqueue(
                attachment("K"),
                TransferKind.EXTERNAL_OPEN,
                resolver = fProbe.resolver()
            )
        )
        val token = fixture.coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_PDF_CACHE)
        try {
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            assertEquals("F must wait behind the running T", TransferItemState.QUEUED, fixture.row(f).state)
            gateT.complete(Unit)
            runCurrent()
            assertEquals("the follower must not start while maintenance holds the pump", 0, fProbe.calls)
            assertEquals(
                "a target that settles under a newer maintenance epoch must be CANCELLED",
                TransferItemState.CANCELLED,
                fixture.row(t).state
            )
            token.close()
            runCurrent()
            assertEquals(
                "the follower must be released when the target settles through the stale-epoch branch",
                1,
                fProbe.calls
            )
            gateF.complete(Unit)
            runCurrent()
            assertTrue("F's handle must be completed", f.result.isCompleted)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
            token.close()
            runCurrent()
        }
    }

    @Test
    fun doubleCancelOfARunningItemIsANoOp() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val gateT = fixture.gate()
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.READER_OPEN,
                    resolver = TransferProbe("K", gate = gateT, gateIsNonCancellable = true).resolver()
                )
            )
            runCurrent()
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            assertTrue(
                "the first cancel of a running transfer must report a change",
                fixture.coordinator.cancelItem(t.transferId)
            )
            assertFalse(
                "a second cancel of the same running transfer must be a no-op",
                fixture.coordinator.cancelItem(t.transferId)
            )
            assertEquals(
                "T must stay RUNNING inside its cancellation settling window",
                TransferItemState.RUNNING,
                fixture.row(t).state
            )
            gateT.complete(Unit)
            runCurrent()
            assertTrue("the cancelled transfer must settle once its job returns", t.result.isCompleted)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun cancellingABatchReleasesFollowersOfEveryCancelledLeaderItRemoves() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            // P1 and P2 occupy both batch slots and do not belong to batch B.
            val gateP1 = fixture.gate()
            val gateP2 = fixture.gate()
            val p1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("P1"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = TransferProbe("P1", gate = gateP1).resolver()
                )
            )
            val p2 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("P2"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = TransferProbe("P2", gate = gateP2).resolver()
                )
            )
            // Q is a queued member of batch B inserted before F1, so it comes first in the
            // cancellation list and owns no follower of its own.
            val qProbe = TransferProbe("Q")
            val q = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("Q"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = qProbe.resolver()
                )
            )
            runCurrent()
            assertEquals("P1 must occupy a batch slot", TransferItemState.RUNNING, fixture.row(p1).state)
            assertEquals("P2 must occupy a batch slot", TransferItemState.RUNNING, fixture.row(p2).state)
            assertEquals("Q must wait for a batch slot", TransferItemState.QUEUED, fixture.row(q).state)
            // T takes the interactive slot; F1 and F2 conflict with it and wait as followers.
            val gateT = fixture.gate()
            val t = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.REDOWNLOAD,
                    redownload = true,
                    resolver = TransferProbe("K", gate = gateT).resolver()
                )
            )
            runCurrent()
            assertEquals("T must be running", TransferItemState.RUNNING, fixture.row(t).state)
            val f1Probe = TransferProbe("K")
            val f1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = f1Probe.resolver()
                )
            )
            val f2Probe = TransferProbe("K")
            val f2 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.COLLECTION_PREFETCH,
                    resolver = f2Probe.resolver()
                )
            )
            assertEquals("F1 must wait behind T", TransferItemState.QUEUED, fixture.row(f1).state)
            assertEquals("F2 must wait behind T", TransferItemState.QUEUED, fixture.row(f2).state)
            // When T settles, F1 becomes a queued leader behind the full batch slots and F2 waits
            // behind F1 outside the scheduler.
            gateT.complete(Unit)
            runCurrent()
            assertEquals(
                "F1 must be queued in the scheduler behind the full batch slots",
                TransferItemState.QUEUED,
                fixture.row(f1).state
            )
            assertNotNull("F1 must be in the scheduler queue", fixture.row(f1).queuePosition)
            assertEquals("F2 must still be queued behind F1", TransferItemState.QUEUED, fixture.row(f2).state)
            assertNull("F2 must still be a follower outside the scheduler", fixture.row(f2).queuePosition)
            assertEquals("F1 must not run before a batch slot frees", 0, f1Probe.calls)
            assertEquals("F2 must not run before a batch slot frees", 0, f2Probe.calls)
            // Cancelling batch B names [Q, F1]: both are CANCELLED. F2 is outside the batch, so it
            // is not on the list and must be released when F1 is processed in the second pass.
            assertTrue("cancelling batch B must report a change", fixture.coordinator.cancelBatch("B"))
            assertEquals("Q must be CANCELLED", TransferItemState.CANCELLED, fixture.row(q).state)
            assertEquals("F1 must be CANCELLED", TransferItemState.CANCELLED, fixture.row(f1).state)
            assertTrue("Q's handle must be completed", q.result.isCompleted)
            assertTrue(
                "Q must fail with DownloadCancelledException",
                q.result.getCompleted().exceptionOrNull() is DownloadCancelledException
            )
            assertTrue("F1's handle must be completed", f1.result.isCompleted)
            assertTrue(
                "F1 must fail with DownloadCancelledException",
                f1.result.getCompleted().exceptionOrNull() is DownloadCancelledException
            )
            assertNotNull(
                "a follower of the second cancelled leader must be handed to the scheduler at once; " +
                    "releasing only the first cancelled target leaves F2 an orphan with no queue position",
                fixture.row(f2).queuePosition
            )
            // Freeing a batch slot must let F2 run and settle.
            gateP1.complete(Unit)
            gateP2.complete(Unit)
            runCurrent()
            assertEquals(
                "the follower of the second cancelled leader must run once a batch slot frees; " +
                    "releasing only the first cancelled target leaves F2 an orphan at zero calls",
                1,
                f2Probe.calls
            )
            assertTrue("F2's handle must complete after it runs", f2.result.isCompleted)
            assertTrue("F2 must succeed", f2.result.getCompleted().isSuccess)
            assertEquals("Q's resolver must never run", 0, qProbe.calls)
            assertEquals("F1's resolver must never run", 0, f1Probe.calls)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun sourceStopSkipReleasesAFollowerWhoseQueuedLeaderIsNotTheFirstSkippedItem() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val e1Probe = TransferProbe("K", failFirstCall = true)
            val e1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = e1Probe.resolver()
                )
            )
            runCurrent()
            assertEquals("E1 must fail first so it can be retried later", TransferItemState.FAILED, fixture.row(e1).state)
            val gateF = fixture.gate()
            val gateP = fixture.gate()
            val f = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("F"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = TransferProbe(
                        "F",
                        gate = gateF,
                        failAfterGateWith = OneDriveAuthException("expired")
                    ).resolver()
                )
            )
            val p = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("P"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = TransferProbe("P", gate = gateP).resolver()
                )
            )
            runCurrent()
            assertEquals("F must be running before its gated failure", TransferItemState.RUNNING, fixture.row(f).state)
            assertEquals("P must be running", TransferItemState.RUNNING, fixture.row(p).state)
            // Q is enqueued before E2 so the skip pass sees it first; only E2 owns a queued
            // follower (the retried E1) that is not part of batch B.
            val gateQ = fixture.gate()
            val q = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("Q"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = TransferProbe("Q", gate = gateQ).resolver()
                )
            )
            val gateE2 = fixture.gate()
            val e2Probe = TransferProbe("K", gate = gateE2)
            val e2 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = e2Probe.resolver()
                )
            )
            runCurrent()
            assertEquals(
                "Q must stay queued behind the two running batch items",
                TransferItemState.QUEUED,
                fixture.row(q).state
            )
            assertEquals(
                "E2 must stay queued behind the two running batch items",
                TransferItemState.QUEUED,
                fixture.row(e2).state
            )
            val ids = fixture.coordinator.queue.value.items.map { it.id }
            assertTrue(
                "Q must precede E2 in entries order so E2 is not the first skipped item",
                ids.indexOf(q.transferId) < ids.indexOf(e2.transferId)
            )
            val retried = fixture.track(
                requireHandle(
                    "retrying E1 behind the queued E2 must return a handle",
                    fixture.coordinator.retryItem(e1.transferId)
                )
            )
            assertEquals("the retried E1 must be queued behind E2", TransferItemState.QUEUED, fixture.row(retried).state)
            // F fails with a source-stopping error: Q and E2 are skipped in that order, and E1
            // waits behind E2.
            gateF.complete(Unit)
            runCurrent()
            assertEquals("Q must be skipped first", TransferItemState.SKIPPED, fixture.row(q).state)
            assertEquals("E2 must be skipped second", TransferItemState.SKIPPED, fixture.row(e2).state)
            assertTrue("the skipped E2 must complete its result", e2.result.isCompleted)
            assertTrue(
                "the skipped E2 must fail with TransferSourceStoppedException",
                e2.result.getCompleted().exceptionOrNull() is TransferSourceStoppedException
            )
            assertEquals(
                "the follower of the second skipped queued leader must still run its second attempt; " +
                    "releasing only the first skipped item leaves E1 orphaned",
                2,
                e1Probe.calls
            )
            assertTrue("the retry handle must complete after E1 runs", retried.result.isCompleted)
            assertTrue("the retried transfer must succeed", retried.result.getCompleted().isSuccess)
            assertEquals("the retried E1 must succeed", TransferItemState.SUCCEEDED, fixture.row(retried).state)
            gateP.complete(Unit)
            runCurrent()
            assertEquals("P must still complete successfully", TransferItemState.SUCCEEDED, fixture.row(p).state)
            assertTrue("P's handle must be completed", p.result.isCompleted)
            assertTrue("P must succeed", p.result.getCompleted().isSuccess)
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }

    @Test
    fun cancellingABatchStartsTheFollowerItsQueuedLeaderReleases() = runTest {
        val fixture = Fixture(backgroundScope)
        try {
            val e1Probe = TransferProbe("K", failFirstCall = true)
            val e1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = e1Probe.resolver()
                )
            )
            runCurrent()
            assertEquals("E1 must fail first so it can be retried later", TransferItemState.FAILED, fixture.row(e1).state)
            // P1 and P2 belong to batch B and hold their batch slots inside a non-cancellable gate,
            // so the cancellation cannot settle them and none of them can pump the queue later.
            val gateP1 = fixture.gate()
            val gateP2 = fixture.gate()
            val p1 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("P1"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = TransferProbe("P1", gate = gateP1, gateIsNonCancellable = true).resolver()
                )
            )
            val p2 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("P2"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = TransferProbe("P2", gate = gateP2, gateIsNonCancellable = true).resolver()
                )
            )
            runCurrent()
            assertEquals("P1 must occupy a batch slot", TransferItemState.RUNNING, fixture.row(p1).state)
            assertEquals("P2 must occupy a batch slot", TransferItemState.RUNNING, fixture.row(p2).state)
            assertEquals("both batch slots must be full", 2, fixture.coordinator.queue.value.activeCount)
            val gateE2 = fixture.gate()
            val e2 = fixture.track(
                fixture.coordinator.enqueue(
                    attachment("K"),
                    TransferKind.TRANSLATION_BATCH,
                    batchId = "B",
                    resolver = TransferProbe("K", gate = gateE2).resolver()
                )
            )
            runCurrent()
            assertEquals(
                "E2 must stay queued while both batch slots are occupied",
                TransferItemState.QUEUED,
                fixture.row(e2).state
            )
            val retried = fixture.track(
                requireHandle(
                    "retrying E1 behind the queued E2 must return a handle",
                    fixture.coordinator.retryItem(e1.transferId)
                )
            )
            assertEquals("the retried E1 must be queued behind E2", TransferItemState.QUEUED, fixture.row(retried).state)
            assertEquals("the retry must not run its resolver again while E2 owns the key", 1, e1Probe.calls)
            // Cancelling batch B removes P1 and P2 from the scheduler and cancels E2, releasing E1
            // behind it; the same call must hand E1 to the scheduler and pump it at once.
            assertTrue("cancelling batch B must report a change", fixture.coordinator.cancelBatch("B"))
            assertEquals("E2 must be CANCELLED at once", TransferItemState.CANCELLED, fixture.row(e2).state)
            assertEquals(
                "the follower released by the cancelled queued leader must be started by the " +
                    "cancellation's own pump, not left waiting for another event",
                TransferItemState.RUNNING,
                fixture.row(retried).state
            )
            runCurrent()
            assertEquals(
                "the released follower must run once the same cancellation frees a batch slot; " +
                    "without the pump it waits for another event",
                2,
                e1Probe.calls
            )
            assertTrue("the retry handle must complete after the released follower runs", retried.result.isCompleted)
            assertTrue("the retried transfer must succeed", retried.result.getCompleted().isSuccess)
            assertEquals("the released follower must have succeeded", TransferItemState.SUCCEEDED, fixture.row(retried).state)
            gateP1.complete(Unit)
            gateP2.complete(Unit)
            runCurrent()
            fixture.assertSettled()
        } finally {
            fixture.releaseAllGates()
            runCurrent()
        }
    }
}
