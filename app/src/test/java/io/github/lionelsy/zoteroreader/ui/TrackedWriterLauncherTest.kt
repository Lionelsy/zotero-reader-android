package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Registration timing of [launchTrackedClearableWriter]: a writer is tracked on the caller's
 * thread right after `launch` returns, before its body can run, so a clear-all starting on the
 * same dispatcher can stop and join it; completion and failure both untrack it, and the
 * attachment key travels with the entry for the download cancel callback.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrackedWriterLauncherTest {

    @Test
    fun launchRegistersTheWriterSynchronouslyBeforeTheBodyStarts() = runTest {
        val writers = ClearAllWriters()
        val handler = CoroutineExceptionHandler { _, _ -> }
        var bodyStarted = false
        val job = launchTrackedClearableWriter(
            scope = backgroundScope,
            exceptionHandler = handler,
            clearableWriters = writers,
            name = "download"
        ) {
            bodyStarted = true
        }

        assertEquals(1, writers.size())
        assertFalse(bodyStarted)
        assertFalse(job.isCompleted)

        val names = writers.stopAll(joinTimeoutMillis = 50L) { }
        assertEquals(listOf("download"), names)
        runCurrent()
        assertFalse(bodyStarted)
        assertTrue(job.isCancelled)
        assertEquals(0, writers.size())
    }

    @Test
    fun completedWriterIsUntracked() = runTest {
        val writers = ClearAllWriters()
        val handler = CoroutineExceptionHandler { _, _ -> }
        var completed = false
        val job = launchTrackedClearableWriter(
            scope = backgroundScope,
            exceptionHandler = handler,
            clearableWriters = writers,
            name = "quick"
        ) {
            completed = true
        }
        assertEquals(1, writers.size())

        runCurrent()
        assertTrue(completed)
        assertTrue(job.isCompleted)
        assertEquals(0, writers.size())
    }

    @Test
    fun attachmentKeyIsForwardedToTheTrackedWriter() = runTest {
        val writers = ClearAllWriters()
        val gate = CompletableDeferred<Unit>()
        val cancelledKeys = mutableListOf<String>()
        val handler = CoroutineExceptionHandler { _, _ -> }
        val withAttachment = launchTrackedClearableWriter(
            scope = backgroundScope,
            exceptionHandler = handler,
            clearableWriters = writers,
            name = "download",
            attachmentKey = "ATT-7"
        ) {
            gate.await()
        }
        val withoutAttachment = launchTrackedClearableWriter(
            scope = backgroundScope,
            exceptionHandler = handler,
            clearableWriters = writers,
            name = "sign-in"
        ) {
            gate.await()
        }
        runCurrent()
        assertEquals(2, writers.size())

        val names = writers.stopAll(joinTimeoutMillis = 50L) { key -> cancelledKeys += key }
        assertEquals(listOf("download", "sign-in"), names)
        assertEquals(listOf("ATT-7"), cancelledKeys)
        assertTrue(withAttachment.isCancelled)
        assertTrue(withoutAttachment.isCancelled)
        assertEquals(0, writers.size())
    }

    @Test
    fun exceptionIsReportedToTheHandlerAndTheWriterIsStillUntracked() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val writers = ClearAllWriters()
        val reported = mutableListOf<Throwable>()
        val handler = CoroutineExceptionHandler { _, throwable -> reported += throwable }
        try {
            val job = launchTrackedClearableWriter(
                scope = scope,
                exceptionHandler = handler,
                clearableWriters = writers,
                name = "failing"
            ) {
                throw IllegalStateException("writer failed")
            }
            assertEquals(1, writers.size())

            runCurrent()
            assertEquals(1, reported.size)
            assertEquals("writer failed", reported.single().message)
            assertTrue(job.isCompleted)
            assertFalse(job.isActive)
            assertEquals(0, writers.size())
        } finally {
            scope.cancel()
        }
    }
}
