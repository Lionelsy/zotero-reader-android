package io.github.lionelsy.zoteroreader.sync.transfer

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavior tests for [ForegroundWorkTracker] service-command ordering.
 *
 * The first eleven methods fail deterministically on the unfixed tracker: start/stop commands
 * run concurrently outside the state lock, so a late stop can kill a newer start, reentrant
 * calls nest commands, a service destroyed during an in-flight start is hidden, opaque
 * throwables wedge the in-flight flag, and a retry callback re-enters a nested start. The last
 * five methods are baseline-green guards for timeout and retry boundaries.
 */
class ForegroundWorkTrackerCommandSerializationTest {

    private class OpaqueThrowable : Throwable("opaque")

    @Test
    fun lateStopFromUpdateLeaseDoesNotStopTheNewlyStartedService() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val bReturned = CountDownLatch(1)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                events += "start"
            },
            stopService = {
                stops++
                stopEntered.countDown()
                assertTrue(releaseStop.await(5, SECONDS))
                events += "stop"
            }
        )

        tracker.beginSync()
        assertEquals(1, starts)
        assertEquals(listOf("start"), events.toList())

        val stopThread = Thread {
            try {
                tracker.endSync()
            } catch (t: Throwable) {
                failures += t
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
        var beginThread: Thread? = null
        try {
            assertTrue("stop callback must be entered", stopEntered.await(5, SECONDS))
            val thread = Thread {
                try {
                    tracker.beginSync()
                } catch (t: Throwable) {
                    failures += t
                } finally {
                    bReturned.countDown()
                }
            }.also {
                it.isDaemon = true
                it.start()
            }
            beginThread = thread
            assertTrue(
                "beginSync must return without waiting for the in-flight stop",
                bReturned.await(5, SECONDS)
            )
            assertEquals(
                "beginSync must not wait for an in-flight stop",
                listOf("start"),
                events.toList()
            )
            assertEquals(1, starts)
            assertEquals(1, stops)
        } finally {
            releaseStop.countDown()
            stopThread.join(5_000)
            beginThread?.join(5_000)
            assertFalse("stop thread must have terminated", stopThread.isAlive)
            beginThread?.let { assertFalse("begin thread must have terminated", it.isAlive) }
        }

        assertEquals(listOf("start", "stop", "start"), events.toList())
        assertEquals(2, starts)
        assertEquals(1, stops)
        assertTrue("threads must not have thrown: $failures", failures.isEmpty())
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.endSync()
        assertEquals(listOf("start", "stop", "start", "stop"), events.toList())
        assertEquals(2, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun lateStopFromEmptyIntentStartDoesNotStopTheNewlyStartedService() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val startEntered = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val bReturned = CountDownLatch(1)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                events += "start"
                startEntered.countDown()
                if (starts == 1) assertTrue(releaseStart.await(5, SECONDS))
            },
            stopService = {
                stops++
                stopEntered.countDown()
                assertTrue(releaseStop.await(5, SECONDS))
                events += "stop"
            }
        )

        val startThread = Thread {
            try {
                tracker.beginSync()
            } catch (t: Throwable) {
                failures += t
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
        var beginThread: Thread? = null
        try {
            assertTrue("start callback must be entered", startEntered.await(5, SECONDS))
            tracker.endSync()
            assertEquals("endSync must return without waiting for the in-flight start", 0, stops)
            releaseStart.countDown()
            assertTrue("empty-intent start must issue the stop", stopEntered.await(5, SECONDS))
            val thread = Thread {
                try {
                    tracker.beginSync()
                } catch (t: Throwable) {
                    failures += t
                } finally {
                    bReturned.countDown()
                }
            }.also {
                it.isDaemon = true
                it.start()
            }
            beginThread = thread
            assertTrue(
                "beginSync must return without waiting for the in-flight stop",
                bReturned.await(5, SECONDS)
            )
            assertEquals(
                "beginSync must not wait for an in-flight stop",
                listOf("start"),
                events.toList()
            )
            assertEquals(1, starts)
            assertEquals(1, stops)
        } finally {
            releaseStart.countDown()
            releaseStop.countDown()
            startThread.join(5_000)
            beginThread?.join(5_000)
            assertFalse("start thread must have terminated", startThread.isAlive)
            beginThread?.let { assertFalse("begin thread must have terminated", it.isAlive) }
        }

        assertEquals(listOf("start", "stop", "start"), events.toList())
        assertEquals(2, starts)
        assertEquals(1, stops)
        assertTrue("threads must not have thrown: $failures", failures.isEmpty())
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.endSync()
        assertEquals(listOf("start", "stop", "start", "stop"), events.toList())
        assertEquals(2, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun lateStopFromSystemTimeoutDoesNotStopTheNewlyStartedService() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val bReturned = CountDownLatch(1)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                events += "start"
            },
            stopService = {
                stops++
                stopEntered.countDown()
                assertTrue(releaseStop.await(5, SECONDS))
                events += "stop"
            }
        )

        tracker.beginSync()
        assertEquals(1, starts)
        assertEquals(listOf("start"), events.toList())

        val timeoutThread = Thread {
            try {
                tracker.onSystemTimeout()
            } catch (t: Throwable) {
                failures += t
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
        var beginThread: Thread? = null
        try {
            assertTrue("stop callback must be entered", stopEntered.await(5, SECONDS))
            assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)
            assertEquals(1, stops)
            val thread = Thread {
                try {
                    tracker.beginSync()
                } catch (t: Throwable) {
                    failures += t
                } finally {
                    bReturned.countDown()
                }
            }.also {
                it.isDaemon = true
                it.start()
            }
            beginThread = thread
            assertTrue(
                "beginSync must return without waiting for the in-flight stop",
                bReturned.await(5, SECONDS)
            )
            assertEquals(
                "beginSync must not wait for an in-flight stop",
                listOf("start"),
                events.toList()
            )
            assertEquals(1, starts)
            assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)
        } finally {
            releaseStop.countDown()
            timeoutThread.join(5_000)
            beginThread?.join(5_000)
            assertFalse("timeout thread must have terminated", timeoutThread.isAlive)
            beginThread?.let { assertFalse("begin thread must have terminated", it.isAlive) }
        }

        assertEquals(listOf("start", "stop", "start"), events.toList())
        assertEquals(2, starts)
        assertEquals(1, stops)
        assertTrue("threads must not have thrown: $failures", failures.isEmpty())
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.endSync()
        assertEquals(listOf("start", "stop", "start", "stop"), events.toList())
        assertEquals(2, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun reentrantBeginInsideStopCallbackStartsOnlyAfterStopReturns() {
        val events = mutableListOf<String>()
        var starts = 0
        var stops = 0
        lateinit var tracker: ForegroundWorkTracker
        tracker = ForegroundWorkTracker(
            startService = {
                starts++
                events += "start"
            },
            stopService = {
                stops++
                events += "stop-begin"
                tracker.beginSync()
                events += "stop-end"
            }
        )

        tracker.beginSync()
        tracker.endSync()

        assertEquals(listOf("start", "stop-begin", "stop-end", "start"), events.toList())
        assertEquals(2, starts)
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)
    }

    @Test
    fun serviceDestroyedDuringAnInFlightStartKeepsPendingAndAllowsRetry() {
        var starts = 0
        var stops = 0
        lateinit var tracker: ForegroundWorkTracker
        tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (starts == 1) tracker.onServiceDestroyed()
            },
            stopService = { stops++ }
        )

        tracker.beginSync()
        assertEquals(1, starts)
        assertEquals(0, stops)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(2, starts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun nonErrorNonRuntimeThrowableDoesNotWedgeStartInFlight() {
        val opaque = OpaqueThrowable()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (starts == 1) throw opaque
            },
            stopService = { stops++ }
        )

        val thrown = assertThrows(OpaqueThrowable::class.java) { tracker.beginSync() }
        assertSame(opaque, thrown)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        tracker.beginTransfers()
        assertEquals(2, starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        tracker.endTransfers()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun stopCancellationWithAConcurrentBeginKeepsPendingAndRetryStarts() {
        val stopCancellation = CancellationException("stop cancelled")
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val aFailure = Collections.synchronizedList(mutableListOf<Throwable>())
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = {
                stops++
                if (stops == 1) {
                    stopEntered.countDown()
                    assertTrue(releaseStop.await(5, SECONDS))
                }
                throw stopCancellation
            }
        )

        tracker.beginSync()
        assertEquals(1, starts)
        val endThread = Thread {
            try {
                tracker.endSync()
            } catch (t: Throwable) {
                aFailure += t
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
        try {
            assertTrue("stop callback must be entered", stopEntered.await(5, SECONDS))
            tracker.beginSync()
            assertEquals(
                "a begin while the stop is in flight must not start a second time",
                1,
                starts
            )
            assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)
        } finally {
            releaseStop.countDown()
            endThread.join(5_000)
            assertFalse("stop thread must have terminated", endThread.isAlive)
        }

        assertEquals(1, aFailure.size)
        assertSame(stopCancellation, aFailure[0])
        assertEquals(1, stops)
        assertEquals(1, starts)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(2, starts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        val endFailure = runCatching { tracker.endSync() }.exceptionOrNull()
        assertSame(stopCancellation, endFailure)
        assertEquals(2, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun retryFromAnotherThreadWhileTheOwnerIsBusyIsScheduledAndRunByTheOwner() {
        val failureEntered = CountDownLatch(1)
        val releaseFailure = CountDownLatch(1)
        val attemptThreads = Collections.synchronizedList(mutableListOf<Thread>())
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val aFailure = Collections.synchronizedList(mutableListOf<Throwable>())
        var attempts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                attempts++
                attemptThreads += Thread.currentThread()
                if (attempts == 1) throw IllegalStateException("denied")
            },
            stopService = { stops++ },
            onStartFailure = {
                failures += it
                failureEntered.countDown()
                assertTrue(releaseFailure.await(5, SECONDS))
            }
        )

        val a = Thread {
            try {
                tracker.beginSync()
            } catch (t: Throwable) {
                aFailure += t
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
        try {
            assertTrue("onStartFailure must be entered", failureEntered.await(5, SECONDS))
            assertFalse(
                "a non-owner retry must only schedule the start and return false",
                tracker.retryPendingServiceStart()
            )
            assertEquals("the retrying thread must not start the service itself", 1, attempts)
        } finally {
            releaseFailure.countDown()
            a.join(5_000)
            assertFalse("start thread must have terminated", a.isAlive)
        }

        assertTrue("the owner must not have thrown: $aFailure", aFailure.isEmpty())
        assertEquals(1, failures.size)
        assertEquals(2, attempts)
        assertSame(a, attemptThreads[1])
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun ownerUnwindingFromAFailingStartCallbackStillRunsAStartScheduledMeanwhile() {
        val failureEntered = CountDownLatch(1)
        val releaseFailure = CountDownLatch(1)
        val hookFailure = IllegalStateException("diagnostic hook failed")
        val attemptThreads = Collections.synchronizedList(mutableListOf<Thread>())
        val caught = Collections.synchronizedList(mutableListOf<Throwable>())
        var attempts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                attempts++
                attemptThreads += Thread.currentThread()
                if (attempts == 1) throw IllegalStateException("denied")
            },
            stopService = { stops++ },
            onStartFailure = {
                failureEntered.countDown()
                assertTrue(releaseFailure.await(5, SECONDS))
                throw hookFailure
            }
        )

        val a = Thread {
            try {
                tracker.beginSync()
            } catch (t: Throwable) {
                caught += t
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
        try {
            assertTrue("onStartFailure must be entered", failureEntered.await(5, SECONDS))
            assertFalse(
                "a non-owner retry must only schedule the start and return false",
                tracker.retryPendingServiceStart()
            )
            assertEquals("the retrying thread must not start the service itself", 1, attempts)
        } finally {
            releaseFailure.countDown()
            a.join(5_000)
            assertFalse("start thread must have terminated", a.isAlive)
        }

        assertEquals(1, caught.size)
        assertSame(hookFailure, caught[0])
        assertEquals(2, attempts)
        assertSame(a, attemptThreads[1])
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun crossThreadStartCancellationRollsBackTheSchedulingLeaseAndReachesTheOwnerCaller() {
        for (failure in listOf<Throwable>(
            CancellationException("late start cancelled"),
            AssertionError("late start error")
        )) {
            val events = Collections.synchronizedList(mutableListOf<String>())
            val stopEntered = CountDownLatch(1)
            val releaseStop = CountDownLatch(1)
            val bReturned = CountDownLatch(1)
            val aFailure = Collections.synchronizedList(mutableListOf<Throwable>())
            val bFailure = Collections.synchronizedList(mutableListOf<Throwable>())
            var attempts = 0
            var stops = 0
            val tracker = ForegroundWorkTracker(
                startService = {
                    attempts++
                    events += "start$attempts"
                    if (attempts == 2) throw failure
                },
                stopService = {
                    stops++
                    if (stops == 1) {
                        stopEntered.countDown()
                        assertTrue(releaseStop.await(5, SECONDS))
                    }
                    events += "stop"
                }
            )

            tracker.beginSync()
            assertEquals(1, attempts)
            assertEquals(listOf("start1"), events.toList())
            assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

            val stopThread = Thread {
                try {
                    tracker.endSync()
                } catch (t: Throwable) {
                    aFailure += t
                }
            }.also {
                it.isDaemon = true
                it.start()
            }
            var beginThread: Thread? = null
            try {
                assertTrue("stop callback must be entered", stopEntered.await(5, SECONDS))
                val thread = Thread {
                    try {
                        tracker.beginSync()
                    } catch (t: Throwable) {
                        bFailure += t
                    } finally {
                        bReturned.countDown()
                    }
                }.also {
                    it.isDaemon = true
                    it.start()
                }
                beginThread = thread
                assertTrue(
                    "beginSync must return without waiting for the in-flight stop",
                    bReturned.await(5, SECONDS)
                )
                assertTrue(
                    "the scheduling thread must not receive the owner's failure: $bFailure",
                    bFailure.isEmpty()
                )
                assertEquals(listOf("start1"), events.toList())
                assertEquals(1, attempts)
            } finally {
                releaseStop.countDown()
                stopThread.join(5_000)
                beginThread?.join(5_000)
                assertFalse("stop thread must have terminated", stopThread.isAlive)
                beginThread?.let { assertFalse("begin thread must have terminated", it.isAlive) }
            }

            assertEquals(1, aFailure.size)
            assertSame(failure, aFailure[0])
            assertTrue(
                "the scheduling thread must not receive the owner's failure: $bFailure",
                bFailure.isEmpty()
            )
            assertEquals(listOf("start1", "stop", "start2"), events.toList())
            assertEquals(2, attempts)
            assertEquals(1, stops)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

            tracker.beginTransfers()
            assertEquals(3, attempts)
            assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
            tracker.endTransfers()
            assertEquals(2, stops)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        }
    }

    @Test
    fun reentrantRetryFromOnStartFailureCallbackReturnsFalseAndSchedulesNothing() {
        var attempts = 0
        var stops = 0
        lateinit var tracker: ForegroundWorkTracker
        var reentrantRetry: Boolean? = null
        val failures = mutableListOf<Throwable>()
        tracker = ForegroundWorkTracker(
            startService = {
                attempts++
                if (attempts == 1) throw IllegalStateException("denied")
            },
            stopService = { stops++ },
            onStartFailure = {
                failures += it
                reentrantRetry = tracker.retryPendingServiceStart()
            }
        )

        tracker.beginSync()
        assertEquals(false, reentrantRetry)
        assertEquals("a reentrant retry must not nest a second start", 1, attempts)
        assertEquals(1, failures.size)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(2, attempts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun systemTimeoutDuringInFlightStartStopsOnlyAfterStartReturns() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val startEntered = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        val aFailure = Collections.synchronizedList(mutableListOf<Throwable>())
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                events += "start"
                startEntered.countDown()
                assertTrue(releaseStart.await(5, SECONDS))
            },
            stopService = {
                stops++
                events += "stop"
            }
        )

        val startThread = Thread {
            try {
                tracker.beginSync()
            } catch (t: Throwable) {
                aFailure += t
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
        try {
            assertTrue("start callback must be entered", startEntered.await(5, SECONDS))
            tracker.onSystemTimeout()
            assertEquals("timeout must not stop while the start is in flight", 0, stops)
            assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)
        } finally {
            releaseStart.countDown()
            startThread.join(5_000)
            assertFalse("start thread must have terminated", startThread.isAlive)
        }

        assertTrue("start thread must not have thrown: $aFailure", aFailure.isEmpty())
        assertEquals(1, stops)
        assertEquals(listOf("start", "stop"), events.toList())
        assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)
    }

    @Test
    fun timeoutDuringInFlightRetryThatIsRejectedDoesNotStopTheService() {
        val start2Entered = CountDownLatch(1)
        val releaseStart2 = CountDownLatch(1)
        val aFailure = Collections.synchronizedList(mutableListOf<Throwable>())
        var attempts = 0
        var stops = 0
        var retried = false
        val tracker = ForegroundWorkTracker(
            startService = {
                attempts++
                if (attempts == 1) throw IllegalStateException("denied")
                if (attempts == 2) {
                    start2Entered.countDown()
                    assertTrue(releaseStart2.await(5, SECONDS))
                    throw IllegalStateException("denied again")
                }
            },
            stopService = { stops++ }
        )
        tracker.beginSync()
        assertEquals(1, attempts)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        val retryThread = Thread {
            try {
                retried = tracker.retryPendingServiceStart()
            } catch (t: Throwable) {
                aFailure += t
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
        try {
            assertTrue("second start attempt must be entered", start2Entered.await(5, SECONDS))
            tracker.onSystemTimeout()
            assertEquals("timeout must not stop while the retry start is in flight", 0, stops)
            assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)
        } finally {
            releaseStart2.countDown()
            retryThread.join(5_000)
            assertFalse("retry thread must have terminated", retryThread.isAlive)
        }

        assertTrue("retry must have returned true", retried)
        assertTrue("retry thread must not have thrown: $aFailure", aFailure.isEmpty())
        assertEquals(0, stops)
        assertEquals(2, attempts)
        assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)

        assertFalse(tracker.retryPendingServiceStart())
        assertEquals(2, attempts)
        assertEquals(0, stops)
    }

    @Test
    fun destroyedFlagFromARolledBackStartDoesNotPoisonTheNextRetry() {
        var attempts = 0
        var stops = 0
        val cancellation = CancellationException("retry cancelled after destroy")
        lateinit var tracker: ForegroundWorkTracker
        tracker = ForegroundWorkTracker(
            startService = {
                attempts++
                if (attempts == 1) throw IllegalStateException("denied")
                if (attempts == 2) {
                    tracker.onServiceDestroyed()
                    throw cancellation
                }
            },
            stopService = { stops++ }
        )

        tracker.beginSync()
        assertEquals(1, attempts)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        val thrown = assertThrows(CancellationException::class.java) {
            tracker.retryPendingServiceStart()
            Unit
        }
        assertSame(cancellation, thrown)
        assertEquals(2, attempts)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(3, attempts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun destroyedFlagFromARejectedStartDoesNotPoisonTheNextRetry() {
        var attempts = 0
        var stops = 0
        val failures = mutableListOf<Throwable>()
        lateinit var tracker: ForegroundWorkTracker
        tracker = ForegroundWorkTracker(
            startService = {
                attempts++
                if (attempts == 1) {
                    tracker.onServiceDestroyed()
                    throw IllegalStateException("denied")
                }
            },
            stopService = { stops++ },
            onStartFailure = { failures += it }
        )

        tracker.beginSync()
        assertEquals(1, attempts)
        assertEquals(1, failures.size)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(2, attempts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun retryOnColdTrackerReturnsFalseAndStartsNothing() {
        var attempts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { attempts++ },
            stopService = { stops++ }
        )

        assertFalse("a cold retry must not claim a start", tracker.retryPendingServiceStart())
        assertEquals(0, attempts)
        assertEquals(0, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        tracker.onSystemTimeout()
        assertFalse(
            "a cold retry after a timeout must not claim a start",
            tracker.retryPendingServiceStart()
        )
        assertEquals(0, attempts)
        assertEquals(0, stops)
        assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)

        tracker.clearSystemTimeout()
        assertFalse(
            "a cold retry after clearing the timeout must not claim a start",
            tracker.retryPendingServiceStart()
        )
        assertEquals(0, attempts)
        assertEquals(0, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }
}
