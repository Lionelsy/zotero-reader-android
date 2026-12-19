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

/**
 * Pure decisions and ASCII formatting for debug-only slow-frame logging. No Android runtime is
 * needed, so JVM tests can cover threshold boundaries, locale independence and output shape.
 */
internal object PerfFrameMetricsPolicy {
    /** About 16.67 ms, one 60 Hz refresh interval. */
    const val SLOW_FRAME_THRESHOLD_NANOS: Long = 16_666_667L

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

    fun formatSlowFrame(timing: FrameTiming): String =
        "frame.slow" +
            " total ${formatTenthsMillis(timing.totalNs)}ms" +
            " input ${formatTenthsMillis(timing.inputNs)}ms" +
            " anim ${formatTenthsMillis(timing.animationNs)}ms" +
            " layout ${formatTenthsMillis(timing.layoutNs)}ms" +
            " draw ${formatTenthsMillis(timing.drawNs)}ms" +
            " sync ${formatTenthsMillis(timing.syncNs)}ms" +
            " cmd ${formatTenthsMillis(timing.commandNs)}ms" +
            " swap ${formatTenthsMillis(timing.swapNs)}ms"
}

/**
 * Debug-only Window FrameMetrics listener. In release builds [attach] returns null and registers
 * nothing. Fast frames read only TOTAL_DURATION and return without formatting or allocating.
 */
internal object PerfFrameMetricsMonitor {
    fun attach(
        window: Window,
        isDebugBuild: Boolean = BuildConfig.DEBUG,
        thresholdNs: Long = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS
    ): Window.OnFrameMetricsAvailableListener? {
        if (!PerfFrameMetricsPolicy.shouldAttach(isDebugBuild)) return null
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            runCatching { handleFrameMetrics(metrics, thresholdNs) }
        }
        return runCatching {
            val handler = Handler(Looper.getMainLooper())
            window.addOnFrameMetricsAvailableListener(listener, handler)
            listener
        }.getOrNull()
    }

    private fun handleFrameMetrics(metrics: FrameMetrics, thresholdNs: Long) {
        val totalNs = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
        if (!PerfFrameMetricsPolicy.shouldLogFrame(totalNs, isDebugBuild = true, thresholdNs = thresholdNs)) {
            return
        }
        val timing = FrameTiming(
            totalNs = totalNs,
            inputNs = metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION),
            animationNs = metrics.getMetric(FrameMetrics.ANIMATION_DURATION),
            layoutNs = metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
            drawNs = metrics.getMetric(FrameMetrics.DRAW_DURATION),
            syncNs = metrics.getMetric(FrameMetrics.SYNC_DURATION),
            commandNs = metrics.getMetric(FrameMetrics.COMMAND_EXECUTION_DURATION),
            swapNs = metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
        )
        val message = PerfFrameMetricsPolicy.formatSlowFrame(timing)
        runCatching { Log.d(PerfTrace.LOG_TAG, message) }
    }

    fun detach(
        window: Window,
        listener: Window.OnFrameMetricsAvailableListener?
    ) {
        if (listener == null) return
        runCatching { window.removeOnFrameMetricsAvailableListener(listener) }
    }
}
