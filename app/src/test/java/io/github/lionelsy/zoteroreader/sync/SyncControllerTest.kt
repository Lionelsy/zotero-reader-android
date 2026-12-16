package io.github.lionelsy.zoteroreader.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncControllerTest {

    private class SyncGate {
        val calls = mutableListOf<Boolean>()
        private val pending = ArrayDeque<CompletableDeferred<Result<Unit>>>()

        suspend fun awaitSync(forceFullSync: Boolean): Result<Unit> {
            calls += forceFullSync
            val gate = CompletableDeferred<Result<Unit>>()
            pending.addLast(gate)
            return gate.await()
        }

        fun completeNext(result: Result<Unit> = Result.success(Unit)) {
            pending.removeFirst().complete(result)
        }
    }

    @Test
    fun cancelPublishesOneUserNoticeAndCancelsTheRunningJob() = runTest {
        val gate = CompletableDeferred<Result<Unit>>()
        var starts = 0
        var stops = 0
        val controller = SyncController(
            syncLibrary = { gate.await() },
            scope = backgroundScope,
            startForegroundService = { starts++ },
            stopForegroundService = { stops++ }
        )
        val job = controller.start(forceFullSync = false)
        assertNotNull(job)
        runCurrent()
        assertEquals(1, starts)
        assertTrue(controller.isRunning)
        assertTrue(controller.cancellationNotices.value.isEmpty())

        controller.cancel()

        assertTrue("Cancel must cancel the deferred sync job", job!!.isCancelled)
        val notice = controller.cancellationNotices.value.single()
        assertEquals(SyncCancelReason.USER, notice.reason)
        controller.cancel()
        assertEquals(
            "A repeated cancel must not publish another notice",
            listOf(notice),
            controller.cancellationNotices.value
        )
        runCurrent()
        assertFalse(controller.isRunning)
        assertTrue("The foreground service must be stopped", stops > 0)
    }

    @Test
    fun aCancellingRunCannotBeReplacedUntilItCompletes() = runTest {
        val gate = CompletableDeferred<Result<Unit>>()
        var starts = 0
        val controller = SyncController(
            syncLibrary = { withContext(NonCancellable) { gate.await() } },
            scope = backgroundScope,
            startForegroundService = { starts++ }
        )
        val first = controller.start(forceFullSync = false)
        assertNotNull(first)
        runCurrent()
        assertEquals(1, starts)

        controller.cancel()
        val cancelling = requireNotNull(first)
        assertFalse("The cancelled job is still cancelling", cancelling.isCompleted)
        assertNull(
            "A cancelling job still owns the barrier; a new start must be refused",
            controller.start(forceFullSync = false)
        )
        assertEquals(1, starts)

        gate.complete(Result.success(Unit))
        runCurrent()
        assertTrue(cancelling.isCompleted)
        val second = controller.start(forceFullSync = true)
        assertNotNull(second)
        assertEquals(2, starts)
        second!!.cancel()
        runCurrent()
    }

    @Test
    fun cancelWithoutAnUnfinishedRunPublishesNoNotice() = runTest {
        val gate = CompletableDeferred<Result<Unit>>()
        val controller = SyncController(
            syncLibrary = { gate.await() },
            scope = backgroundScope
        )

        controller.cancel()
        assertTrue(
            "Cancelling with nothing running must not report a cancellation",
            controller.cancellationNotices.value.isEmpty()
        )

        val job = controller.start(forceFullSync = false)
        assertNotNull(job)
        runCurrent()
        gate.complete(Result.failure(IllegalStateException("failed")))
        runCurrent()
        val finished = requireNotNull(job)
        assertTrue(finished.isCompleted)
        assertFalse(finished.isActive)

        controller.cancel()
        assertTrue(
            "Cancelling after the run finished must not report a cancellation",
            controller.cancellationNotices.value.isEmpty()
        )
    }

    @Test
    fun systemTimeoutPublishesTheSystemTimeoutReason() = runTest {
        val gate = CompletableDeferred<Result<Unit>>()
        val controller = SyncController(
            syncLibrary = { gate.await() },
            scope = backgroundScope
        )
        val job = controller.start(forceFullSync = false)
        assertNotNull(job)
        runCurrent()

        controller.requestCancel(SyncCancelReason.SYSTEM_TIMEOUT)

        val notice = controller.cancellationNotices.value.single()
        assertEquals(SyncCancelReason.SYSTEM_TIMEOUT, notice.reason)
        assertTrue(job!!.isCancelled)
        runCurrent()
    }

    @Test
    fun cancelAndJoinClearsPendingNoticesWithoutPublishingItsOwn() = runTest {
        val sync = SyncGate()
        val controller = SyncController(
            syncLibrary = sync::awaitSync,
            scope = backgroundScope
        )
        val first = controller.start(forceFullSync = false)
        assertNotNull(first)
        runCurrent()
        controller.cancel()
        assertEquals(1, controller.cancellationNotices.value.size)
        sync.completeNext()
        runCurrent()
        assertTrue(first!!.isCompleted)

        val second = controller.start(forceFullSync = false)
        assertNotNull(second)
        runCurrent()
        assertEquals(1, controller.cancellationNotices.value.size)

        withTimeout(5_000L) { controller.cancelAndJoin() }

        assertTrue(second!!.isCancelled)
        assertFalse(controller.isRunning)
        assertTrue(
            "The clear-all barrier must not leave a user cancellation notice",
            controller.cancellationNotices.value.isEmpty()
        )
    }

    @Test
    fun consumeNoticeRemovesOnlyThePendingNotice() = runTest {
        val gate = CompletableDeferred<Result<Unit>>()
        val controller = SyncController(
            syncLibrary = { gate.await() },
            scope = backgroundScope
        )
        val job = controller.start(forceFullSync = false)
        assertNotNull(job)
        runCurrent()
        controller.cancel()
        val notice = controller.cancellationNotices.value.single()

        assertTrue(controller.consumeNotice(notice.id))
        assertTrue(controller.cancellationNotices.value.isEmpty())
        assertFalse(
            "Consuming the same notice twice must report nothing was pending",
            controller.consumeNotice(notice.id)
        )
        assertFalse(controller.consumeNotice(notice.id + 100))
        runCurrent()
    }
}
