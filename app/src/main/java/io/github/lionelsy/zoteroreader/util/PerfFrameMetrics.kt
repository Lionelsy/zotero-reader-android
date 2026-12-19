package io.github.lionelsy.zoteroreader.util

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import io.github.lionelsy.zoteroreader.BuildConfig

/** One frame's timings in nanoseconds, as reported by [FrameMetrics]. */
internal data class FrameTiming(
    val totalNs: Long,
    val inputNs: Long = 0L,
    val animationNs: Long = 0L,
    val layoutNs: Long = 0L,
    val drawNs: Long = 0L,
    val syncNs: Long = 0L,
    val commandNs: Long = 0L,
    val swapNs: Long = 0L
)

/** Cumulative debug-only frame counters carried in slow-frame log lines. */
internal data class FrameMetricsStats(
    val thresholdNs: Long = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
    val framesObserved: Long = 0L,
    val slowFrames: Long = 0L,
    val worstTotalNs: Long = 0L
)

/**
 * Pure decisions and ASCII formatting for debug-only slow-frame logging. No Android runtime is
 * needed, so JVM tests can cover threshold boundaries, locale independence and output shape.
 */
internal object PerfFrameMetricsPolicy {
    /** About 16.7 ms, one 60 Hz refresh interval rounded for tenths-of-a-millisecond logs. */
    const val SLOW_FRAME_THRESHOLD_NANOS: Long = 16_700_000L

    fun shouldAttach(isDebugBuild: Boolean): Boolean = isDebugBuild

    fun shouldLogFrame(
        totalNs: Long,
        isDebugBuild: Boolean,
        thresholdNs: Long = SLOW_FRAME_THRESHOLD_NANOS
    ): Boolean = isDebugBuild && thresholdNs >= 0L && totalNs > thresholdNs

    /** Formats nanoseconds as tenths of a millisecond using integer math (locale independent). */
    fun formatTenthsMillis(nanos: Long): String {
        val clamped = nanos.coerceAtLeast(0L)
        val tenths = clamped / 100_000L
        return "${tenths / 10L}.${tenths % 10L}"
    }

    fun formatSlowFrame(timing: FrameTiming): String = formatSlowFrame(
        timing = timing,
        stats = FrameMetricsStats(
            thresholdNs = SLOW_FRAME_THRESHOLD_NANOS,
            framesObserved = 1L,
            slowFrames = 1L,
            worstTotalNs = timing.totalNs
        )
    )

    fun formatSlowFrame(timing: FrameTiming, stats: FrameMetricsStats): String =
        "frame.slow" +
            " total ${formatTenthsMillis(timing.totalNs)}ms" +
            " threshold ${formatTenthsMillis(stats.thresholdNs)}ms" +
            " input ${formatTenthsMillis(timing.inputNs)}ms" +
            " anim ${formatTenthsMillis(timing.animationNs)}ms" +
            " layout ${formatTenthsMillis(timing.layoutNs)}ms" +
            " draw ${formatTenthsMillis(timing.drawNs)}ms" +
            " sync ${formatTenthsMillis(timing.syncNs)}ms" +
            " cmd ${formatTenthsMillis(timing.commandNs)}ms" +
            " swap ${formatTenthsMillis(timing.swapNs)}ms" +
            " slow ${stats.slowFrames.coerceAtLeast(0L)}" +
            " frames ${stats.framesObserved.coerceAtLeast(0L)}" +
            " worst ${formatTenthsMillis(stats.worstTotalNs)}ms"
}

/**
 * Thread-safe cumulative frame counters for one debug session. Fast frames return null without
 * formatting or allocating stats, and non-debug callers leave state untouched.
 */
internal class PerfFrameMetricsAggregator(
    private val thresholdNs: Long = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS
) {
    private val lock = Any()
    private var framesObserved = 0L
    private var slowFrames = 0L
    private var worstTotalNs = 0L

    fun record(totalNs: Long, isDebugBuild: Boolean = true): FrameMetricsStats? {
        if (!isDebugBuild) return null
        return synchronized(lock) {
            framesObserved += 1L
            val shouldLog = PerfFrameMetricsPolicy.shouldLogFrame(
                totalNs = totalNs,
                isDebugBuild = true,
                thresholdNs = thresholdNs
            )
            if (!shouldLog) {
                null
            } else {
                slowFrames += 1L
                val clampedTotalNs = totalNs.coerceAtLeast(0L)
                if (clampedTotalNs > worstTotalNs) {
                    worstTotalNs = clampedTotalNs
                }
                FrameMetricsStats(
                    thresholdNs = thresholdNs,
                    framesObserved = framesObserved,
                    slowFrames = slowFrames,
                    worstTotalNs = worstTotalNs
                )
            }
        }
    }

    fun snapshot(): FrameMetricsStats = synchronized(lock) {
        FrameMetricsStats(
            thresholdNs = thresholdNs,
            framesObserved = framesObserved,
            slowFrames = slowFrames,
            worstTotalNs = worstTotalNs
        )
    }
}

/** Testable callback contract matching Window's per-frame FrameMetrics notification. */
internal fun interface FrameMetricsListener {
    fun onFrame(totalNs: Long, timingProvider: () -> FrameTiming)
}

/** Testable seam over registering and removing a window frame listener. */
internal interface FrameMetricsWindow {
    fun addFrameMetricsListener(listener: FrameMetricsListener)
    fun removeFrameMetricsListener(listener: FrameMetricsListener)
}

/**
 * One window's debug-only slow-frame logging session. Registers at most one listener, logs only
 * frames strictly above the configured threshold, and stops recording after [detach]. Release
 * sessions never touch the window and never emit logs.
 */
internal class PerfFrameMetricsSession(
    private val isDebugBuild: Boolean,
    thresholdNs: Long = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
    private val emitLog: (String) -> Unit
) {
    private val lock = Any()
    private val aggregator = PerfFrameMetricsAggregator(thresholdNs)
    private var closed = false
    private var attachedWindow: FrameMetricsWindow? = null
    private var attachedListener: FrameMetricsListener? = null

    fun attach(window: FrameMetricsWindow): Boolean {
        if (!PerfFrameMetricsPolicy.shouldAttach(isDebugBuild)) return false
        return synchronized(lock) {
            if (closed || attachedListener != null) {
                false
            } else {
                val listener = FrameMetricsListener { totalNs, timingProvider ->
                    handleFrame(totalNs, timingProvider)
                }
                runCatching {
                    window.addFrameMetricsListener(listener)
                    attachedWindow = window
                    attachedListener = listener
                    true
                }.getOrElse {
                    attachedWindow = null
                    attachedListener = null
                    false
                }
            }
        }
    }

    fun handleFrame(totalNs: Long, timingProvider: () -> FrameTiming) {
        synchronized(lock) {
            if (!isDebugBuild || closed) return
            val stats = aggregator.record(totalNs, isDebugBuild) ?: return
            val timing = runCatching { timingProvider() }.getOrNull() ?: return
            val message = runCatching {
                PerfFrameMetricsPolicy.formatSlowFrame(timing, stats)
            }.getOrNull() ?: return
            runCatching { emitLog(message) }
        }
    }

    fun detach() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val window = attachedWindow
            val listener = attachedListener
            attachedWindow = null
            attachedListener = null
            if (window != null && listener != null) {
                runCatching { window.removeFrameMetricsListener(listener) }
            }
        }
    }

    fun snapshot(): FrameMetricsStats = aggregator.snapshot()
}

/**
 * Debug-only Window FrameMetrics listener. In release builds [attach] returns null without
 * creating a handler or registering anything. Fast frames read only TOTAL_DURATION and return
 * before building a [FrameTiming] or formatting a log line.
 */
internal object PerfFrameMetricsMonitor {
    fun attach(
        window: Window,
        isDebugBuild: Boolean = BuildConfig.DEBUG,
        thresholdNs: Long = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS
    ): PerfFrameMetricsSession? {
        if (!PerfFrameMetricsPolicy.shouldAttach(isDebugBuild)) return null
        return runCatching {
            val handler = Handler(Looper.getMainLooper())
            val session = PerfFrameMetricsSession(
                isDebugBuild = isDebugBuild,
                thresholdNs = thresholdNs,
                emitLog = { message -> Log.d(PerfTrace.LOG_TAG, message) }
            )
            val adapter = AndroidFrameMetricsWindow(window, handler)
            if (session.attach(adapter)) session else null
        }.getOrNull()
    }

    fun detach(session: PerfFrameMetricsSession?) {
        if (session == null) return
        runCatching { session.detach() }
    }
}

private class AndroidFrameMetricsWindow(
    private val window: Window,
    private val handler: Handler
) : FrameMetricsWindow {
    private val lock = Any()
    private val platformListeners =
        HashMap<FrameMetricsListener, Window.OnFrameMetricsAvailableListener>()

    override fun addFrameMetricsListener(listener: FrameMetricsListener) {
        val platformListener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            runCatching {
                val totalNs = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                listener.onFrame(totalNs) { readFrameTiming(metrics, totalNs) }
            }
        }
        val added = synchronized(lock) {
            if (platformListeners.containsKey(listener)) {
                false
            } else {
                platformListeners[listener] = platformListener
                true
            }
        }
        if (!added) return
        try {
            window.addOnFrameMetricsAvailableListener(platformListener, handler)
        } catch (throwable: Throwable) {
            synchronized(lock) { platformListeners.remove(listener) }
            throw throwable
        }
    }

    override fun removeFrameMetricsListener(listener: FrameMetricsListener) {
        val platformListener = synchronized(lock) {
            platformListeners.remove(listener)
        } ?: return
        window.removeOnFrameMetricsAvailableListener(platformListener)
    }
}

private fun readFrameTiming(metrics: FrameMetrics, totalNs: Long): FrameTiming =
    FrameTiming(
        totalNs = totalNs,
        inputNs = metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION),
        animationNs = metrics.getMetric(FrameMetrics.ANIMATION_DURATION),
        layoutNs = metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
        drawNs = metrics.getMetric(FrameMetrics.DRAW_DURATION),
        syncNs = metrics.getMetric(FrameMetrics.SYNC_DURATION),
        commandNs = metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION),
        swapNs = metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
    )
