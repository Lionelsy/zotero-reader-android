package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.pdfAttachment
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferHandle
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceException
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceToken
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Protocol guard for the exclusive maintenance window driven by the real [MaintenanceGate] and
 * [PdfTransferCoordinator]: acquire the exclusive lease, begin coordinator maintenance, cancel
 * and await every shared transfer, run the block, then always release token and lease.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MaintenanceProtocolTest {

    private suspend fun <T> runExclusiveMaintenanceWindow(
        gate: MaintenanceGate,
        coordinator: PdfTransferCoordinator?,
        reason: TransferMaintenanceReason,
        block: suspend () -> T
    ): T? {
        val lease = gate.tryAcquireExclusive() ?: return null
        var token: TransferMaintenanceToken? = null
        try {
            if (coordinator != null) {
                token = coordinator.beginMaintenance(reason)
                coordinator.cancelAllAndAwait()
            }
            return block()
        } finally {
            token?.close()
            lease.close()
        }
    }

    private fun suspendingHandle(
        coordinator: PdfTransferCoordinator,
        key: String,
        events: MutableList<String>
    ): TransferHandle {
        val release = CompletableDeferred<Result<File>>()
        return coordinator.enqueue(
            attachment = pdfAttachment(key),
            kind = TransferKind.READER_OPEN,
            resolver = {
                try {
                    release.await()
                } catch (ce: CancellationException) {
                    events += "cancelled"
                    throw ce
                }
            }
        )
    }

    @Test
    fun exclusiveMaintenanceCancelsSharedTaskBeforeBlockAndRejectsNewEnqueue() = runTest {
        val gate = MaintenanceGate()
        val coordinator = PdfTransferCoordinator(scope = backgroundScope, maintenanceGate = gate)
        val events = mutableListOf<String>()
        val handle = suspendingHandle(coordinator, "MNT_SHARED", events)
        runCurrent()
        assertEquals(1, coordinator.queue.value.activeCount)
        assertEquals(1, gate.activeSharedCount)
        val epochBefore = coordinator.queue.value.maintenanceEpoch

        var blockCalls = 0
        var insideLeaseHeld = false
        var insideSharedRefused = false
        var insideEpoch = -1L
        var insideActiveCount = -1
        var insideActiveSharedCount = -1
        var insideEvents: List<String> = emptyList()
        var insideLateEnqueue: TransferHandle? = null

        runExclusiveMaintenanceWindow<Unit>(
            gate,
            coordinator,
            TransferMaintenanceReason.CONFIG_BACKUP
        ) {
            blockCalls++
            events += "block"
            insideEvents = events.toList()
            insideLeaseHeld = gate.isExclusiveHeld
            insideSharedRefused = gate.tryAcquireShared() == null
            insideEpoch = coordinator.queue.value.maintenanceEpoch
            insideActiveCount = coordinator.queue.value.activeCount
            insideActiveSharedCount = gate.activeSharedCount
            insideLateEnqueue = coordinator.enqueue(
                attachment = pdfAttachment("MNT_LATE"),
                kind = TransferKind.READER_OPEN,
                resolver = { Result.success(File("mnt-late.pdf")) }
            )
        }

        assertEquals(1, blockCalls)
        assertTrue("the block must run while the exclusive lease is held", insideLeaseHeld)
        assertTrue("new shared leases must be refused inside the window", insideSharedRefused)
        assertEquals(epochBefore + 1, insideEpoch)
        assertEquals(0, insideActiveCount)
        assertEquals(0, insideActiveSharedCount)
        assertEquals(
            "cancellation must settle before the block runs",
            listOf("cancelled", "block"),
            insideEvents
        )

        val cancelled = handle.result.await().exceptionOrNull()
        assertTrue(
            "the shared task must end with DownloadCancelledException",
            cancelled is DownloadCancelledException
        )
        assertEquals("Download cancelled for attachment MNT_SHARED", cancelled?.message)

        val late = insideLateEnqueue
        assertNotNull("the block must have attempted the late enqueue", late)
        val rejected = late!!
        assertTrue("the refused enqueue must already be settled", rejected.result.isCompleted)
        assertTrue(
            "a transfer enqueued inside the window must be refused by maintenance",
            rejected.result.await().exceptionOrNull() is TransferMaintenanceException
        )

        assertFalse("the exclusive lease must be released after the window", gate.isExclusiveHeld)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(0, coordinator.queue.value.activeCount)
        val reacquired = gate.tryAcquireExclusive()
        assertNotNull("the gate must be free after the window closes", reacquired)
        reacquired!!.close()
    }

    @Test
    fun refusedExclusiveLeaseSkipsBlockAndLeavesCoordinatorUntouched() = runTest {
        val gate = MaintenanceGate()
        val coordinator = PdfTransferCoordinator(scope = backgroundScope, maintenanceGate = gate)
        val events = mutableListOf<String>()
        val handle = suspendingHandle(coordinator, "MNT_HELD", events)
        runCurrent()
        assertEquals(TransferItemState.RUNNING, coordinator.queue.value.items.single().state)
        assertEquals(1, gate.activeSharedCount)
        val epochBefore = coordinator.queue.value.maintenanceEpoch

        val external = gate.tryAcquireExclusive()
        assertNotNull(external)
        try {
            var refusedBlockCalls = 0
            val refused = runExclusiveMaintenanceWindow<String>(
                gate,
                coordinator,
                TransferMaintenanceReason.CONFIG_BACKUP
            ) {
                refusedBlockCalls++
                "refused"
            }
            assertNull("an already held exclusive lease must refuse the window", refused)
            assertEquals(0, refusedBlockCalls)
            assertEquals(epochBefore, coordinator.queue.value.maintenanceEpoch)
            assertEquals(TransferItemState.RUNNING, coordinator.queue.value.items.single().state)
            assertEquals(1, coordinator.queue.value.activeCount)
            assertEquals(1, gate.activeSharedCount)
            assertTrue("the external lease must stay held", gate.isExclusiveHeld)
            assertFalse("the running shared task must not be touched", handle.result.isCompleted)
            assertTrue(
                "no cancellation may be observed while the window is refused",
                events.isEmpty()
            )

            external!!.close()
            assertFalse(gate.isExclusiveHeld)

            var acceptedBlockCalls = 0
            val accepted = runExclusiveMaintenanceWindow<String>(
                gate,
                coordinator,
                TransferMaintenanceReason.CONFIG_BACKUP
            ) {
                acceptedBlockCalls++
                assertEquals(listOf("cancelled"), events)
                "accepted"
            }
            assertEquals("accepted", accepted)
            assertEquals(1, acceptedBlockCalls)
            assertTrue(handle.result.await().exceptionOrNull() is DownloadCancelledException)
            assertEquals(epochBefore + 1, coordinator.queue.value.maintenanceEpoch)
            assertFalse(gate.isExclusiveHeld)
            assertEquals(0, gate.activeSharedCount)
            assertEquals(0, coordinator.queue.value.activeCount)
        } finally {
            external?.close()
        }
    }

    @Test
    fun blockFailureStillReleasesMaintenanceTokenAndLease() = runTest {
        val gate = MaintenanceGate()
        val coordinator = PdfTransferCoordinator(scope = backgroundScope, maintenanceGate = gate)
        val events = mutableListOf<String>()
        val handle = suspendingHandle(coordinator, "MNT_THROW", events)
        runCurrent()
        assertEquals(1, gate.activeSharedCount)

        val failure = runCatching {
            runExclusiveMaintenanceWindow<Unit>(
                gate,
                coordinator,
                TransferMaintenanceReason.CONFIG_BACKUP
            ) {
                events += "block"
                throw IllegalStateException("maintenance block failed")
            }
        }.exceptionOrNull()

        assertTrue("the block exception must propagate unchanged", failure is IllegalStateException)
        assertEquals("maintenance block failed", failure?.message)
        assertEquals(listOf("cancelled", "block"), events)
        assertTrue(handle.result.await().exceptionOrNull() is DownloadCancelledException)
        assertFalse("the lease must be released even when the block fails", gate.isExclusiveHeld)
        assertEquals(0, gate.activeSharedCount)

        var admittedCalls = 0
        val admitted = coordinator.enqueue(
            attachment = pdfAttachment("MNT_AFTER"),
            kind = TransferKind.READER_OPEN,
            resolver = {
                admittedCalls++
                Result.success(File("mnt-after.pdf"))
            }
        )
        runCurrent()
        assertTrue(
            "the maintenance token must be closed so a later enqueue is admitted",
            admitted.result.isCompleted
        )
        assertTrue(admitted.result.await().isSuccess)
        assertEquals(1, admittedCalls)
        assertEquals(listOf("MNT_AFTER"), coordinator.queue.value.items.map { it.attachmentKey })
        assertEquals(TransferItemState.SUCCEEDED, coordinator.queue.value.items.single().state)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(0, coordinator.queue.value.activeCount)
    }

    @Test
    fun nullCoordinatorStillHoldsExclusiveLeaseForTheBlock() = runTest {
        val gate = MaintenanceGate()
        var blockCalls = 0
        var leaseHeldInBlock = false
        var sharedRefusedInBlock = false
        val result = runExclusiveMaintenanceWindow<String>(
            gate,
            null,
            TransferMaintenanceReason.CONFIG_BACKUP
        ) {
            blockCalls++
            leaseHeldInBlock = gate.isExclusiveHeld
            sharedRefusedInBlock = gate.tryAcquireShared() == null
            "block-ran"
        }
        assertEquals("block-ran", result)
        assertEquals(1, blockCalls)
        assertTrue("the exclusive lease must be held even without a coordinator", leaseHeldInBlock)
        assertTrue("new shared leases must be refused during the block", sharedRefusedInBlock)
        assertFalse(gate.isExclusiveHeld)
        assertEquals(0, gate.activeSharedCount)
        val after = gate.tryAcquireExclusive()
        assertNotNull(after)
        after!!.close()
        assertFalse(gate.isExclusiveHeld)
    }
}
