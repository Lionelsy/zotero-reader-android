package io.github.lionelsy.zoteroreader.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * JVM behaviour tests for the debug-only FrameMetrics session: registration gating, slow-frame
 * log content with threshold and cumulative aggregates, lifecycle detach/idempotency, exception
 * containment and concurrent frame aggregation.
 */
class PerfFrameMetricsSessionTest {

    private class FakeWindow : FrameMetricsWindow {
        val listeners = mutableListOf<FrameMetricsListener>()
        var addCalls = 0
        var removeCalls = 0
        var addFailure: Throwable? = null
        var removeFailure: Throwable? = null

        override fun addFrameMetricsListener(listener: FrameMetricsListener) {
            addCalls += 1
            addFailure?.let { throw it }
            listeners += listener
        }

        override fun removeFrameMetricsListener(listener: FrameMetricsListener) {
            removeCalls += 1
            removeFailure?.let { throw it }
            listeners -= listener
        }

        fun deliver(totalNs: Long, timingProvider: () -> FrameTiming) {
            listeners.single().onFrame(totalNs, timingProvider)
        }
    }

    @Test
    fun slowFrameLogLineCarriesThresholdAndCumulativeStats() {
        val timing = FrameTiming(
            totalNs = 23_456_789L,
            inputNs = 1_200_000L,
            animationNs = 100_000L,
            layoutNs = 200_000L,
            drawNs = 3_400_000L,
            syncNs = 4_500_000L,
            commandNs = 5_600_000L,
            swapNs = 6_700_000L
        )
        val line = PerfFrameMetricsPolicy.formatSlowFrame(timing)
        assertTrue(line.contains("threshold 16.7ms"))
        assertTrue(line.contains("slow 1 frames 1 worst 23.4ms"))
        assertTrue(line.matches(Regex("[a-z0-9. ]+")))
    }

    @Test
    fun releaseBuildDoesNotAttachOrLog() {
        val window = FakeWindow()
        val logs = mutableListOf<String>()
        val session = PerfFrameMetricsSession(
            isDebugBuild = false,
            thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
            emitLog = { logs += it }
        )
        assertFalse(session.attach(window))
        assertEquals(0, window.addCalls)
        assertTrue(window.listeners.isEmpty())

        var providerCalls = 0
        session.handleFrame(100_000_000L) {
            providerCalls += 1
            FrameTiming(totalNs = 100_000_000L)
        }
        assertTrue(logs.isEmpty())
        assertEquals(0, providerCalls)
        assertEquals(
            FrameMetricsStats(PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS, 0L, 0L, 0L),
            session.snapshot()
        )

        session.detach()
        assertEquals(0, window.removeCalls)
    }

    @Test
    fun debugSessionLogsSlowFramesWithThresholdAndCumulativeStats() {
        val window = FakeWindow()
        val logs = mutableListOf<String>()
        val session = PerfFrameMetricsSession(
            isDebugBuild = true,
            thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
            emitLog = { logs += it }
        )
        assertTrue(session.attach(window))
        assertEquals(1, window.addCalls)
        assertEquals(1, window.listeners.size)

        var providerCalls = 0
        window.deliver(23_456_789L) {
            providerCalls += 1
            FrameTiming(
                totalNs = 23_456_789L,
                inputNs = 1_200_000L,
                animationNs = 100_000L,
                layoutNs = 200_000L,
                drawNs = 3_400_000L,
                syncNs = 4_500_000L,
                commandNs = 5_600_000L,
                swapNs = 6_700_000L
            )
        }
        assertEquals(1, providerCalls)
        assertEquals(1, logs.size)
        assertEquals(
            "frame.slow total 23.4ms threshold 16.7ms input 1.2ms anim 0.1ms layout 0.2ms " +
                "draw 3.4ms sync 4.5ms cmd 5.6ms swap 6.7ms slow 1 frames 1 worst 23.4ms",
            logs.single()
        )
        assertEquals(
            FrameMetricsStats(
                PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
                1L,
                1L,
                23_456_789L
            ),
            session.snapshot()
        )

        window.deliver(10_000_000L) {
            providerCalls += 1
            error("fast frame must not build timing")
        }
        assertEquals(1, providerCalls)
        assertEquals(1, logs.size)

        window.deliver(40_000_000L) {
            providerCalls += 1
            FrameTiming(totalNs = 40_000_000L)
        }
        assertEquals(2, providerCalls)
        assertEquals(2, logs.size)
        assertTrue(logs[1].contains("total 40.0ms"))
        assertTrue(logs[1].contains("threshold 16.7ms"))
        assertTrue(logs[1].contains("slow 2 frames 3 worst 40.0ms"))
        assertTrue(logs.all { it.matches(Regex("[a-z0-9. ]+")) })
        assertEquals(
            FrameMetricsStats(
                PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
                3L,
                2L,
                40_000_000L
            ),
            session.snapshot()
        )
    }

    @Test
    fun thresholdBoundaryAndNonPositiveDurationsDoNotLogOrReadStages() {
        val window = FakeWindow()
        val logs = mutableListOf<String>()
        val threshold = 16_700_000L
        val session = PerfFrameMetricsSession(
            isDebugBuild = true,
            thresholdNs = threshold,
            emitLog = { logs += it }
        )
        assertTrue(session.attach(window))
        var providerCalls = 0
        window.deliver(threshold) {
            providerCalls += 1
            FrameTiming(totalNs = threshold)
        }
        window.deliver(0L) {
            providerCalls += 1
            FrameTiming(totalNs = 0L)
        }
        window.deliver(-1L) {
            providerCalls += 1
            FrameTiming(totalNs = -1L)
        }
        assertEquals(0, providerCalls)
        assertTrue(logs.isEmpty())
        assertEquals(FrameMetricsStats(threshold, 3L, 0L, 0L), session.snapshot())

        window.deliver(threshold + 1L) {
            providerCalls += 1
            FrameTiming(totalNs = threshold + 1L)
        }
        assertEquals(1, providerCalls)
        assertEquals(1, logs.size)
        assertTrue(logs.single().contains("threshold 16.7ms"))
        assertTrue(logs.single().contains("slow 1 frames 4 worst 16.7ms"))
        assertEquals(FrameMetricsStats(threshold, 4L, 1L, threshold + 1L), session.snapshot())
    }

    @Test
    fun customThresholdControlsSlowFrameDecisionAndLog() {
        val window = FakeWindow()
        val logs = mutableListOf<String>()
        val threshold = 8_000_000L
        val session = PerfFrameMetricsSession(
            isDebugBuild = true,
            thresholdNs = threshold,
            emitLog = { logs += it }
        )
        assertTrue(session.attach(window))
        var providerCalls = 0
        window.deliver(threshold) {
            providerCalls += 1
            FrameTiming(totalNs = threshold)
        }
        assertEquals(0, providerCalls)
        window.deliver(threshold + 1L) {
            providerCalls += 1
            FrameTiming(totalNs = threshold + 1L)
        }
        assertEquals(1, providerCalls)
        assertEquals(1, logs.size)
        assertTrue(logs.single().contains("threshold 8.0ms"))
        assertTrue(logs.single().contains("slow 1 frames 2 worst 8.0ms"))
        assertEquals(FrameMetricsStats(threshold, 2L, 1L, threshold + 1L), session.snapshot())
    }

    @Test
    fun longestFrameDurationLogsWithoutOverflow() {
        val window = FakeWindow()
        val logs = mutableListOf<String>()
        val session = PerfFrameMetricsSession(
            isDebugBuild = true,
            thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
            emitLog = { logs += it }
        )
        assertTrue(session.attach(window))
        window.deliver(Long.MAX_VALUE) {
            FrameTiming(totalNs = Long.MAX_VALUE)
        }
        assertEquals(1, logs.size)
        assertTrue(logs.single().contains("total 9223372036854.7ms"))
        assertTrue(logs.single().contains("worst 9223372036854.7ms"))
        assertEquals(Long.MAX_VALUE, session.snapshot().worstTotalNs)
        session.detach()
    }

    @Test
    fun detachStopsRecordingAndIsIdempotent() {
        val window = FakeWindow()
        val logs = mutableListOf<String>()
        val session = PerfFrameMetricsSession(
            isDebugBuild = true,
            thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
            emitLog = { logs += it }
        )
        assertTrue(session.attach(window))
        val listener = window.listeners.single()
        listener.onFrame(30_000_000L) { FrameTiming(totalNs = 30_000_000L) }
        assertEquals(1, logs.size)
        val beforeDetach = session.snapshot()

        session.detach()
        assertTrue(window.listeners.isEmpty())
        assertEquals(1, window.removeCalls)
        assertEquals(beforeDetach, session.snapshot())

        var providerCalls = 0
        listener.onFrame(50_000_000L) {
            providerCalls += 1
            FrameTiming(totalNs = 50_000_000L)
        }
        session.handleFrame(60_000_000L) {
            providerCalls += 1
            FrameTiming(totalNs = 60_000_000L)
        }
        assertEquals(0, providerCalls)
        assertEquals(1, logs.size)
        assertEquals(beforeDetach, session.snapshot())

        session.detach()
        assertEquals(1, window.removeCalls)
        assertFalse(session.attach(window))
        assertEquals(1, window.addCalls)
    }

    @Test
    fun secondAttachOnSameSessionIsRejected() {
        val firstWindow = FakeWindow()
        val secondWindow = FakeWindow()
        val session = PerfFrameMetricsSession(
            isDebugBuild = true,
            thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
            emitLog = {}
        )
        assertTrue(session.attach(firstWindow))
        assertFalse(session.attach(secondWindow))
        assertEquals(1, firstWindow.addCalls)
        assertEquals(0, secondWindow.addCalls)
        assertEquals(1, firstWindow.listeners.size)

        session.detach()
        assertTrue(firstWindow.listeners.isEmpty())
        assertEquals(1, firstWindow.removeCalls)
        assertEquals(0, secondWindow.removeCalls)
    }

    @Test
    fun repeatedCreateDestroyCyclesAndMultipleSessionsLeakNoListeners() {
        val window = FakeWindow()
        val logs = mutableListOf<String>()
        repeat(5) { index ->
            val session = PerfFrameMetricsSession(
                isDebugBuild = true,
                thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
                emitLog = { logs += it }
            )
            assertTrue(session.attach(window))
            assertEquals(1, window.listeners.size)
            val total = 20_000_000L + index
            window.deliver(total) { FrameTiming(totalNs = total) }
            session.detach()
            assertTrue(window.listeners.isEmpty())
        }
        assertEquals(5, window.addCalls)
        assertEquals(5, window.removeCalls)
        assertEquals(5, logs.size)

        val windows = List(3) { FakeWindow() }
        val sessions = windows.map { fake ->
            PerfFrameMetricsSession(
                isDebugBuild = true,
                thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
                emitLog = { logs += it }
            ).also { assertTrue(it.attach(fake)) }
        }
        assertTrue(windows.all { it.listeners.size == 1 })
        sessions.forEach { it.detach() }
        assertTrue(windows.all { it.listeners.isEmpty() })
        assertTrue(windows.all { it.addCalls == 1 && it.removeCalls == 1 })
    }

    @Test
    fun listenerAndCallbackFailuresDoNotEscapeOrBreakLaterFrames() {
        val window = FakeWindow()
        val logs = mutableListOf<String>()
        window.addFailure = IllegalStateException("add failed")
        val session = PerfFrameMetricsSession(
            isDebugBuild = true,
            thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
            emitLog = { logs += it }
        )
        assertFalse(session.attach(window))
        assertEquals(1, window.addCalls)
        assertTrue(window.listeners.isEmpty())
        assertEquals(
            FrameMetricsStats(PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS, 0L, 0L, 0L),
            session.snapshot()
        )

        window.addFailure = null
        assertTrue(session.attach(window))
        val listener = window.listeners.single()

        listener.onFrame(25_000_000L) { throw IllegalStateException("timing failed") }
        assertTrue(logs.isEmpty())
        assertEquals(1L, session.snapshot().framesObserved)
        assertEquals(1L, session.snapshot().slowFrames)
        assertEquals(25_000_000L, session.snapshot().worstTotalNs)

        val throwingLogWindow = FakeWindow()
        val throwingSession = PerfFrameMetricsSession(
            isDebugBuild = true,
            thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
            emitLog = { throw IllegalStateException("log failed") }
        )
        assertTrue(throwingSession.attach(throwingLogWindow))
        throwingLogWindow.deliver(26_000_000L) { FrameTiming(totalNs = 26_000_000L) }
        assertEquals(1L, throwingSession.snapshot().slowFrames)
        assertEquals(26_000_000L, throwingSession.snapshot().worstTotalNs)
        throwingLogWindow.deliver(27_000_000L) { FrameTiming(totalNs = 27_000_000L) }
        assertEquals(2L, throwingSession.snapshot().slowFrames)
        assertEquals(27_000_000L, throwingSession.snapshot().worstTotalNs)
        throwingSession.detach()

        window.removeFailure = IllegalStateException("remove failed")
        session.detach()
        assertEquals(1, window.removeCalls)
        var providerCalls = 0
        listener.onFrame(30_000_000L) {
            providerCalls += 1
            FrameTiming(totalNs = 30_000_000L)
        }
        assertEquals(0, providerCalls)
        session.detach()
        assertEquals(1, window.removeCalls)
    }

    @Test
    fun concurrentFramesAggregateExactlyAcrossThreads() {
        val window = FakeWindow()
        val logs = CopyOnWriteArrayList<String>()
        val session = PerfFrameMetricsSession(
            isDebugBuild = true,
            thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
            emitLog = { logs += it }
        )
        assertTrue(session.attach(window))
        val listener = window.listeners.single()
        val threads = 4
        val framesPerThread = 250
        val start = CountDownLatch(1)
        val completed = CountDownLatch(threads)
        val executor = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { thread ->
                executor.execute {
                    try {
                        start.await()
                        repeat(framesPerThread) { index ->
                            val frame = thread * framesPerThread + index
                            if (frame % 2 == 0) {
                                val total = 30_000_000L + frame
                                listener.onFrame(total) { FrameTiming(totalNs = total) }
                            } else {
                                val total = 1_000_000L + frame
                                listener.onFrame(total) {
                                    error("fast frame provider must not run")
                                }
                            }
                        }
                    } finally {
                        completed.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(completed.await(10, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
        val stats = session.snapshot()
        assertEquals((threads * framesPerThread).toLong(), stats.framesObserved)
        assertEquals(500L, stats.slowFrames)
        assertEquals(30_000_998L, stats.worstTotalNs)
        assertEquals(500, logs.size)
        session.detach()
    }
}
