package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ordering and registry rules of [ClearAllWriters.stopAll] used by clear-all: every tracked
 * writer is told to stop its attachment download, then cancelled, then joined (also when it was
 * already cancelling), while the join is bounded by `joinTimeoutMillis`. Writers that finished,
 * were untracked, or are explicitly excluded are not part of the result.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClearAllWritersStopOrderTest {

    @Test
    fun stopAllNotifiesAttachmentCancelAndCancelsBeforeJoining() = runTest {
        val writers = ClearAllWriters()
        val events = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val allJobs = mutableListOf<Job>()

        fun launchWriter(name: String, attachmentKey: String?): Job {
            val job = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    gate.await()
                    events += "finished:$name"
                } catch (cancelled: CancellationException) {
                    events += "cancelled:$name"
                    throw cancelled
                }
            }
            allJobs += job
            writers.track(name, job, attachmentKey)
            return job
        }

        launchWriter("download-a", "key-1")
        launchWriter("download-b", "key-1")
        launchWriter("sign-in", null)
        assertEquals(3, writers.size())

        val cancelledKeys = mutableListOf<String>()
        val notifiedWhileEveryWriterWasActive = mutableListOf<Boolean>()
        val names = writers.stopAll(joinTimeoutMillis = 50L) { key ->
            cancelledKeys += key
            notifiedWhileEveryWriterWasActive += allJobs.all { it.isActive }
            events += "notify:$key"
        }

        assertEquals("each distinct attachment key is signalled once", listOf("key-1"), cancelledKeys)
        assertEquals(
            "downloads are told to stop before any writer is cancelled",
            listOf(true),
            notifiedWhileEveryWriterWasActive
        )
        assertEquals("the download cancel is the first event", "notify:key-1", events.first())
        assertEquals(
            "every tracked writer observes cancellation",
            setOf("cancelled:download-a", "cancelled:download-b", "cancelled:sign-in"),
            events.drop(1).toSet()
        )
        assertEquals("only notify plus the three cancellations happened", 4, events.size)
        assertFalse("no writer runs to normal completion", events.any { it.startsWith("finished:") })
        assertEquals(setOf("download-a", "download-b", "sign-in"), names.toSet())
        assertEquals("stopped writers are no longer tracked", 0, writers.size())
        gate.complete(Unit)
    }

    @Test
    fun stopAllReturnsOnlyTrackedActiveWriterNames() = runTest {
        val writers = ClearAllWriters()
        val gate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        fun launchWaitingWriter(name: String): Job =
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    gate.await()
                } catch (cancelled: CancellationException) {
                    events += "cancelled:$name"
                    throw cancelled
                }
            }

        val activeJob = launchWaitingWriter("active")
        val untrackedJob = launchWaitingWriter("untracked")
        val excludedJob = launchWaitingWriter("excluded")
        val completedJob = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            events += "ran:completed"
        }
        assertTrue(completedJob.isCompleted)
        assertFalse(completedJob.isActive)

        writers.track("active", activeJob, "key-active")
        writers.track("untracked", untrackedJob, "key-untracked")
        writers.track("completed", completedJob, "key-completed")
        writers.track("excluded", excludedJob, "key-excluded")
        assertEquals(4, writers.size())

        writers.untrack(untrackedJob)
        assertEquals("untrack removes the writer from the registry", 3, writers.size())

        val cancelledKeys = mutableListOf<String>()
        val names = writers.stopAll(joinTimeoutMillis = 50L, except = excludedJob) { key ->
            cancelledKeys += key
        }

        assertEquals(listOf("active"), names)
        assertEquals(
            "untracked, completed and excluded keys are not signalled",
            listOf("key-active"),
            cancelledKeys
        )
        assertEquals("only the active writer is removed from the registry", 2, writers.size())
        assertTrue("an excluded writer stays active", excludedJob.isActive)
        assertFalse("an excluded writer is not completed", excludedJob.isCompleted)
        assertTrue("an untracked writer is never cancelled", untrackedJob.isActive)
        assertFalse("an untracked writer is never cancelled", untrackedJob.isCancelled)
        assertTrue("the joined active writer has finished", activeJob.isCompleted)
        assertEquals(setOf("ran:completed", "cancelled:active"), events.toSet())
        assertEquals(2, events.size)

        // A completed writer that was never untracked stays tracked and is not part of a result.
        writers.untrack(excludedJob)
        assertEquals(1, writers.size())
        val secondNames = writers.stopAll(joinTimeoutMillis = 50L) { key ->
            cancelledKeys += key
        }
        assertTrue("a completed writer is not returned by stopAll", secondNames.isEmpty())
        assertEquals("a completed writer stays tracked until it is untracked", 1, writers.size())
        assertEquals(
            "a completed writer's attachment key is never signalled",
            listOf("key-active"),
            cancelledKeys
        )

        writers.untrack(completedJob)
        assertEquals("only untrack removes a completed writer", 0, writers.size())
        gate.complete(Unit)
    }

    @Test
    fun stopAllJoinsAlreadyCancellingJobs() = runTest {
        val writers = ClearAllWriters()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val parkedJob = backgroundScope.launch {
            withContext(NonCancellable) {
                started.complete(Unit)
                release.await()
            }
        }
        runCurrent()
        assertTrue(started.isCompleted)
        parkedJob.cancel()
        runCurrent()
        assertFalse("the job is already cancelling", parkedJob.isActive)
        assertFalse("the job has not left its non-cancellable section", parkedJob.isCompleted)

        writers.track("blocking-writer", parkedJob, "key-join")
        val keys = mutableListOf<String>()
        val stopping = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            writers.stopAll(joinTimeoutMillis = 5_000L) { key -> keys += key }
        }
        runCurrent()

        assertEquals(listOf("key-join"), keys)
        assertFalse(
            "stopAll must wait for an already-cancelling writer to finish",
            stopping.isCompleted
        )
        assertEquals("the writer is still tracked while stopAll waits", 1, writers.size())

        release.complete(Unit)
        runCurrent()

        assertTrue("the writer left its non-cancellable section", parkedJob.isCompleted)
        assertTrue("stopAll returned once the writer finished", stopping.isCompleted)
        assertEquals(listOf("blocking-writer"), stopping.await())
        assertEquals("the joined writer is removed from the registry", 0, writers.size())
        assertEquals("the join returned without waiting for the timeout", 0L, testScheduler.currentTime)
    }

    @Test
    fun stopAllBoundsTheJoinAndStillReturnsLateWriterNames() = runTest {
        val writers = ClearAllWriters()
        val stubbornStarted = CompletableDeferred<Unit>()
        val stubbornRelease = CompletableDeferred<Unit>()
        val cooperativeGate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val stubbornJob = backgroundScope.launch {
            withContext(NonCancellable) {
                stubbornStarted.complete(Unit)
                stubbornRelease.await()
            }
        }
        runCurrent()
        assertTrue(stubbornStarted.isCompleted)

        val cooperativeJob = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                cooperativeGate.await()
            } catch (cancelled: CancellationException) {
                events += "cancelled:cooperative"
                throw cancelled
            }
        }

        writers.track("stubborn-writer", stubbornJob, "key-stubborn")
        writers.track("cooperative-writer", cooperativeJob, "key-cooperative")
        assertEquals(2, writers.size())

        val keys = mutableListOf<String>()
        val stopping = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            writers.stopAll(joinTimeoutMillis = 50L, cancelAttachmentDownload = { key -> keys += key })
        }
        runCurrent()

        assertEquals(setOf("key-stubborn", "key-cooperative"), keys.toSet())
        assertEquals(listOf("cancelled:cooperative"), events)
        assertFalse("stopAll waits for the blocked writer up to the join timeout", stopping.isCompleted)
        assertEquals("writers stay tracked while the join is still waiting", 2, writers.size())

        advanceTimeBy(49L)
        runCurrent()
        assertFalse("the join must still wait just before joinTimeoutMillis", stopping.isCompleted)

        advanceTimeBy(1L)
        runCurrent()
        assertTrue("the join must give up once joinTimeoutMillis has passed", stopping.isCompleted)

        val names = stopping.await()
        assertEquals(setOf("stubborn-writer", "cooperative-writer"), names.toSet())
        assertEquals("pending writers are removed from the registry after the bounded join", 0, writers.size())
        assertFalse("the late writer is still blocked in its non-cancellable section", stubbornJob.isCompleted)
        assertTrue("the cooperative writer finished", cooperativeJob.isCompleted)

        stubbornRelease.complete(Unit)
        runCurrent()
        assertTrue("the released late writer finishes afterwards", stubbornJob.isCompleted)
    }
}
