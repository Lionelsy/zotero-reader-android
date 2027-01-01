package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.onedrive.pdfAttachment
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundWorkTracker
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceException
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferPriority
import java.io.File
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for interactive transfer admission: the direct resolver bypass without a
 * coordinator, enqueue through a real coordinator with the interactive priority mapping,
 * maintenance rejection surfaced as a failed Result, and waiter cancellation that leaves the
 * physical queue item running.
 *
 * Every coordinator runs on an explicit scope backed by the test scheduler, so the tests advance
 * deterministically with virtual time and never wait on real threads or wall-clock delays.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferAdmissionTest {

    private class CoordinatorHarness(scheduler: TestCoroutineScheduler) : AutoCloseable {
        val gate = MaintenanceGate()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scopeJob = SupervisorJob()
        private val scope = CoroutineScope(scopeJob + dispatcher)
        val coordinator = PdfTransferCoordinator(
            scope = scope,
            maintenanceGate = gate,
            workTracker = ForegroundWorkTracker()
        )

        override fun close() {
            scope.cancel()
        }
    }

    private fun Job.isDescendantOf(ancestor: Job): Boolean {
        var current: Job? = this
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent
        }
        return false
    }

    @Test
    fun noCoordinatorRunsTheResolverSynchronously() = runTest {
        val attachment = pdfAttachment("DIRECT_OK")
        val expected = File("direct-${attachment.key}.pdf")
        val callerJob = currentCoroutineContext()[Job]
        var successCalls = 0
        var resolverJob: Job? = null

        val success: Result<File> = resolveInteractiveTransfer(
            coordinator = null,
            attachment = attachment,
            kind = TransferKind.READER_OPEN,
            resolver = {
                successCalls++
                resolverJob = currentCoroutineContext()[Job]
                Result.success(expected)
            }
        )

        assertTrue("the direct path must return the resolver success", success.isSuccess)
        assertSame(expected, success.getOrNull())
        assertEquals(1, successCalls)
        assertSame("the direct path invokes the resolver in the caller coroutine", callerJob, resolverJob)

        val failure = IllegalStateException("resolver failed")
        var failureCalls = 0
        val failed: Result<File> = resolveInteractiveTransfer(
            coordinator = null,
            attachment = pdfAttachment("DIRECT_FAIL"),
            kind = TransferKind.REDOWNLOAD,
            redownload = true,
            resolver = {
                failureCalls++
                Result.failure<File>(failure)
            }
        )

        assertTrue("the direct path must return the resolver failure unchanged", failed.isFailure)
        assertSame(failure, failed.exceptionOrNull())
        assertEquals(1, failureCalls)
    }

    @Test
    fun coordinatorEnqueuesWithInteractivePriorityAndRunsTheResolverOnItsScope() = runTest {
        val harness = CoordinatorHarness(testScheduler)
        try {
            val attachment = pdfAttachment("COORDINATED")
            val expected = File("coordinated-${attachment.key}.pdf")
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var resolverDispatcher: ContinuationInterceptor? = null
            var resolverJob: Job? = null

            val admission = async<Result<File>> {
                resolveInteractiveTransfer(
                    coordinator = harness.coordinator,
                    attachment = attachment,
                    kind = TransferKind.READER_OPEN,
                    resolver = {
                        resolverDispatcher = currentCoroutineContext()[ContinuationInterceptor]
                        resolverJob = currentCoroutineContext()[Job]
                        started.complete(Unit)
                        release.await()
                        Result.success(expected)
                    }
                )
            }

            runCurrent()
            assertTrue("the resolver must have started on the coordinator scope", started.isCompleted)
            val running = harness.coordinator.queue.value.items.single { it.attachmentKey == attachment.key }
            assertEquals(TransferKind.READER_OPEN, running.kind)
            assertEquals(TransferPriority.INTERACTIVE, running.priority)
            assertEquals(TransferItemState.RUNNING, running.state)
            assertEquals(1, harness.coordinator.queue.value.activeCount)
            assertEquals(1, harness.gate.activeSharedCount)
            assertSame("the resolver must run on the coordinator scope dispatcher", harness.dispatcher, resolverDispatcher)
            val job = resolverJob
            assertNotNull("the resolver must run in a coordinator scope coroutine", job)
            assertTrue("the resolver must run inside the coordinator scope job", job!!.isDescendantOf(harness.scopeJob))

            release.complete(Unit)
            advanceUntilIdle()
            val result = withTimeout(5_000) { admission.await() }
            assertTrue("the coordinated admission must return the resolver success", result.isSuccess)
            assertSame(expected, result.getOrNull())
            val settled = harness.coordinator.queue.value.items.single { it.attachmentKey == attachment.key }
            assertEquals(TransferItemState.SUCCEEDED, settled.state)
            assertEquals(0, harness.coordinator.queue.value.activeCount)
            assertEquals(0, harness.gate.activeSharedCount)
        } finally {
            harness.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun readerOpenRedownloadAndExternalOpenMapToInteractivePriority() = runTest {
        val harness = CoordinatorHarness(testScheduler)
        try {
            val expectedPriorities = listOf(
                TransferKind.READER_OPEN to TransferPriority.INTERACTIVE,
                TransferKind.REDOWNLOAD to TransferPriority.INTERACTIVE,
                TransferKind.EXTERNAL_OPEN to TransferPriority.INTERACTIVE,
                TransferKind.TRANSLATION_BATCH to TransferPriority.USER_BATCH,
                TransferKind.COLLECTION_PREFETCH to TransferPriority.PREFETCH
            )
            for ((kind, priority) in expectedPriorities) {
                val attachment = pdfAttachment("PRIORITY_${kind.name}")
                val file = File("priority-${kind.name}.pdf")
                val result: Result<File> = withTimeout(5_000) {
                    resolveInteractiveTransfer(
                        coordinator = harness.coordinator,
                        attachment = attachment,
                        kind = kind,
                        resolver = { Result.success(file) }
                    )
                }
                assertTrue("kind ${kind.name} must be admitted", result.isSuccess)
                assertSame(file, result.getOrNull())
                val item = harness.coordinator.queue.value.items.single { it.attachmentKey == attachment.key }
                assertEquals("kind must be forwarded unchanged", kind, item.kind)
                assertEquals("kind ${kind.name} must map to $priority", priority, item.priority)
                assertEquals(TransferItemState.SUCCEEDED, item.state)
            }
            assertEquals(0, harness.gate.activeSharedCount)
        } finally {
            harness.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun redownloadFlagIsForwardedToTheQueuedItem() = runTest {
        val harness = CoordinatorHarness(testScheduler)
        try {
            val attachment = pdfAttachment("REDOWNLOAD_FLAG")
            val firstFile = File("redownload-first.pdf")
            val secondFile = File("redownload-second.pdf")
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            var secondResolverCalls = 0

            val first = async<Result<File>> {
                resolveInteractiveTransfer(
                    coordinator = harness.coordinator,
                    attachment = attachment,
                    kind = TransferKind.READER_OPEN,
                    redownload = false,
                    resolver = {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                        Result.success(firstFile)
                    }
                )
            }
            runCurrent()
            assertTrue(firstStarted.isCompleted)
            val leader = harness.coordinator.queue.value.items.single { it.attachmentKey == attachment.key }
            assertEquals(TransferItemState.RUNNING, leader.state)

            val second = async<Result<File>> {
                resolveInteractiveTransfer(
                    coordinator = harness.coordinator,
                    attachment = attachment,
                    kind = TransferKind.READER_OPEN,
                    redownload = true,
                    resolver = {
                        secondResolverCalls++
                        Result.success(secondFile)
                    }
                )
            }
            runCurrent()

            val during = harness.coordinator.queue.value.items.filter { it.attachmentKey == attachment.key }
            assertEquals(
                "a redownload request must not join the running non-redownload item; it must queue as a followed transfer",
                2,
                during.size
            )
            assertEquals(1, during.count { it.state == TransferItemState.RUNNING })
            assertEquals(1, during.count { it.state == TransferItemState.QUEUED })
            assertTrue(during.all { it.kind == TransferKind.READER_OPEN && it.priority == TransferPriority.INTERACTIVE })
            assertEquals("the queued follower must not run before the leader settles", 0, secondResolverCalls)

            releaseFirst.complete(Unit)
            advanceUntilIdle()
            val firstResult = withTimeout(5_000) { first.await() }
            val secondResult = withTimeout(5_000) { second.await() }
            assertTrue(firstResult.isSuccess)
            assertSame(firstFile, firstResult.getOrNull())
            assertTrue(secondResult.isSuccess)
            assertSame(secondFile, secondResult.getOrNull())
            assertEquals("the queued follower must run its own resolver once", 1, secondResolverCalls)
            val settled = harness.coordinator.queue.value.items.filter { it.attachmentKey == attachment.key }
            assertEquals(2, settled.size)
            assertTrue(settled.all { it.state == TransferItemState.SUCCEEDED })
            assertEquals(0, harness.gate.activeSharedCount)
        } finally {
            harness.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun exclusiveLeaseRejectsSharedAdmissionAndCoordinatorEnqueueWithoutCallingTheResolver() = runTest {
        val harness = CoordinatorHarness(testScheduler)
        try {
            val exclusive = harness.gate.tryAcquireExclusive()
            assertNotNull("the gate must grant an exclusive lease when free", exclusive)
            val lease = exclusive!!
            try {
                assertNull("an exclusive lease must refuse new shared admission", harness.gate.tryAcquireShared())

                val attachment = pdfAttachment("EXCLUSIVE")
                val expected = File("exclusive-${attachment.key}.pdf")
                var resolverCalls = 0

                val directHandle = harness.coordinator.enqueue(
                    attachment = attachment,
                    kind = TransferKind.READER_OPEN,
                    resolver = { resolverCalls++; Result.success(expected) }
                )
                assertTrue("a maintenance rejection must settle the handle immediately", directHandle.result.isCompleted)
                val directError = directHandle.result.getCompleted().exceptionOrNull()
                assertTrue(
                    "a direct enqueue must fail with TransferMaintenanceException, was $directError",
                    directError is TransferMaintenanceException
                )
                assertEquals(0, resolverCalls)
                assertTrue("a rejected enqueue must not enter the queue", harness.coordinator.queue.value.items.isEmpty())

                val rejected: Result<File> = resolveInteractiveTransfer(
                    coordinator = harness.coordinator,
                    attachment = attachment,
                    kind = TransferKind.READER_OPEN,
                    resolver = { resolverCalls++; Result.success(expected) }
                )
                assertTrue("exclusive maintenance must return Result.failure", rejected.isFailure)
                val rejectedError = rejected.exceptionOrNull()
                assertTrue(
                    "exclusive maintenance must report TransferMaintenanceException, was $rejectedError",
                    rejectedError is TransferMaintenanceException
                )
                assertEquals("the resolver must not run while exclusive maintenance is held", 0, resolverCalls)
                assertTrue(harness.coordinator.queue.value.items.isEmpty())

                lease.close()

                val admitted: Result<File> = withTimeout(5_000) {
                    resolveInteractiveTransfer(
                        coordinator = harness.coordinator,
                        attachment = attachment,
                        kind = TransferKind.READER_OPEN,
                        resolver = { resolverCalls++; Result.success(expected) }
                    )
                }
                assertTrue("releasing the exclusive lease must admit the transfer", admitted.isSuccess)
                assertSame(expected, admitted.getOrNull())
                assertEquals(1, resolverCalls)
                val settled = harness.coordinator.queue.value.items.single { it.attachmentKey == attachment.key }
                assertEquals(TransferItemState.SUCCEEDED, settled.state)
                assertEquals(0, harness.gate.activeSharedCount)
            } finally {
                lease.close()
            }
        } finally {
            harness.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun enqueueFailureIsReturnedAsFailureNotThrown() = runTest {
        val harness = CoordinatorHarness(testScheduler)
        val token = harness.coordinator.beginMaintenance(TransferMaintenanceReason.CONFIG_BACKUP)
        try {
            val attachment = pdfAttachment("MAINTENANCE_REJECTED")
            var resolverCalls = 0
            val rejected: Result<File> = resolveInteractiveTransfer(
                coordinator = harness.coordinator,
                attachment = attachment,
                kind = TransferKind.READER_OPEN,
                resolver = { resolverCalls++; Result.success(File("must-not-run.pdf")) }
            )
            assertTrue("an enqueue refused by maintenance must be returned as Result.failure", rejected.isFailure)
            val error = rejected.exceptionOrNull()
            assertTrue(
                "the refusal must surface as TransferMaintenanceException, was $error",
                error is TransferMaintenanceException
            )
            assertEquals("the resolver must not run for a refused enqueue", 0, resolverCalls)
            assertTrue("a refused enqueue must not enter the queue", harness.coordinator.queue.value.items.isEmpty())
            assertEquals(0, harness.coordinator.queue.value.activeCount)

            token.close()

            val expected = File("admitted-${attachment.key}.pdf")
            val admitted: Result<File> = withTimeout(5_000) {
                resolveInteractiveTransfer(
                    coordinator = harness.coordinator,
                    attachment = attachment,
                    kind = TransferKind.READER_OPEN,
                    resolver = { resolverCalls++; Result.success(expected) }
                )
            }
            assertTrue("admission must succeed again once maintenance ends", admitted.isSuccess)
            assertSame(expected, admitted.getOrNull())
            assertEquals(1, resolverCalls)
            val settled = harness.coordinator.queue.value.items.single { it.attachmentKey == attachment.key }
            assertEquals(TransferItemState.SUCCEEDED, settled.state)
            assertEquals(0, harness.gate.activeSharedCount)
        } finally {
            token.close()
            harness.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun waiterCancellationLeavesTheQueuedItemRunning() = runTest {
        val harness = CoordinatorHarness(testScheduler)
        try {
            val attachment = pdfAttachment("WAITER_CANCELLED")
            val expected = File("waiter-${attachment.key}.pdf")
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var resolverFinishedNormally = false

            val waiter = launch {
                resolveInteractiveTransfer(
                    coordinator = harness.coordinator,
                    attachment = attachment,
                    kind = TransferKind.READER_OPEN,
                    resolver = {
                        started.complete(Unit)
                        release.await()
                        resolverFinishedNormally = true
                        Result.success(expected)
                    }
                )
            }

            runCurrent()
            assertTrue(started.isCompleted)
            val running = harness.coordinator.queue.value.items.single { it.attachmentKey == attachment.key }
            assertEquals(TransferItemState.RUNNING, running.state)
            assertEquals(1, harness.coordinator.queue.value.activeCount)
            assertEquals(1, harness.gate.activeSharedCount)

            waiter.cancel()
            runCurrent()
            assertTrue("dropping the waiter must cancel only the waiter coroutine", waiter.isCancelled)
            assertEquals(
                "cancelling the waiter must not stop the physical queue item",
                1,
                harness.coordinator.queue.value.activeCount
            )
            val stillRunning = harness.coordinator.queue.value.items.single { it.attachmentKey == attachment.key }
            assertEquals(TransferItemState.RUNNING, stillRunning.state)
            assertFalse("the resolver must not be cancelled with the waiter", resolverFinishedNormally)

            release.complete(Unit)
            advanceUntilIdle()
            assertTrue("the resolver must finish normally after the waiter left", resolverFinishedNormally)
            val settled = harness.coordinator.queue.value.items.single { it.attachmentKey == attachment.key }
            assertEquals(TransferItemState.SUCCEEDED, settled.state)
            assertEquals(0, harness.coordinator.queue.value.activeCount)
            assertEquals(0, harness.gate.activeSharedCount)
        } finally {
            harness.close()
            advanceUntilIdle()
        }
    }

    @Test
    fun successReturnsTheResolverFile() = runTest {
        val harness = CoordinatorHarness(testScheduler)
        try {
            val attachment = pdfAttachment("SUCCESS")
            val expected = File("admitted-${attachment.key}.pdf")
            var resolverCalls = 0

            val result: Result<File> = withTimeout(5_000) {
                resolveInteractiveTransfer(
                    coordinator = harness.coordinator,
                    attachment = attachment,
                    kind = TransferKind.READER_OPEN,
                    resolver = {
                        resolverCalls++
                        Result.success(expected)
                    }
                )
            }

            assertTrue("the coordinated admission must return the resolver success", result.isSuccess)
            assertSame("the resolver file must be returned unchanged", expected, result.getOrNull())
            assertEquals(1, resolverCalls)
            val settled = harness.coordinator.queue.value.items.single { it.attachmentKey == attachment.key }
            assertEquals(TransferItemState.SUCCEEDED, settled.state)
            assertEquals(0, harness.coordinator.queue.value.activeCount)
            assertEquals(0, harness.gate.activeSharedCount)
        } finally {
            harness.close()
            advanceUntilIdle()
        }
    }
}
