package io.github.lionelsy.zoteroreader.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * JVM behaviour tests for the debug-only slow-frame logging policy: threshold boundaries,
 * debug gating, locale-independent tenths-of-a-millisecond formatting and the fixed ASCII shape
 * of the log line with threshold and cumulative aggregate fields.
 */
class PerfFrameMetricsPolicyTest {

    @Test
    fun slowFrameThresholdIsStrictAndDebugOnly() {
        val threshold = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS
        assertFalse(
            PerfFrameMetricsPolicy.shouldLogFrame(
                totalNs = threshold,
                isDebugBuild = true,
                thresholdNs = threshold
            )
        )
        assertTrue(
            PerfFrameMetricsPolicy.shouldLogFrame(
                totalNs = threshold + 1L,
                isDebugBuild = true,
                thresholdNs = threshold
            )
        )
        assertFalse(
            PerfFrameMetricsPolicy.shouldLogFrame(
                totalNs = Long.MAX_VALUE,
                isDebugBuild = false,
                thresholdNs = threshold
            )
        )
        assertFalse(
            PerfFrameMetricsPolicy.shouldLogFrame(
                totalNs = threshold + 1L,
                isDebugBuild = false,
                thresholdNs = 0L
            )
        )
        assertFalse(
            PerfFrameMetricsPolicy.shouldLogFrame(
                totalNs = -1L,
                isDebugBuild = true,
                thresholdNs = threshold
            )
        )
        assertFalse(
            PerfFrameMetricsPolicy.shouldLogFrame(
                totalNs = -1L,
                isDebugBuild = true,
                thresholdNs = 0L
            )
        )
        assertTrue(
            PerfFrameMetricsPolicy.shouldLogFrame(
                totalNs = 5L,
                isDebugBuild = true,
                thresholdNs = 4L
            )
        )
        assertFalse(
            PerfFrameMetricsPolicy.shouldLogFrame(
                totalNs = 5L,
                isDebugBuild = true,
                thresholdNs = 5L
            )
        )
        assertFalse(
            PerfFrameMetricsPolicy.shouldLogFrame(
                totalNs = 100L,
                isDebugBuild = true,
                thresholdNs = -1L
            )
        )
    }

    @Test
    fun shouldAttachFollowsTheDebugBuildFlag() {
        assertTrue(PerfFrameMetricsPolicy.shouldAttach(isDebugBuild = true))
        assertFalse(PerfFrameMetricsPolicy.shouldAttach(isDebugBuild = false))
    }

    @Test
    fun formatTenthsMillisUsesIntegerMathAndClampsNegatives() {
        assertEquals("0.0", PerfFrameMetricsPolicy.formatTenthsMillis(-1L))
        assertEquals("0.0", PerfFrameMetricsPolicy.formatTenthsMillis(Long.MIN_VALUE))
        assertEquals("0.0", PerfFrameMetricsPolicy.formatTenthsMillis(0L))
        assertEquals("0.0", PerfFrameMetricsPolicy.formatTenthsMillis(99_999L))
        assertEquals("0.1", PerfFrameMetricsPolicy.formatTenthsMillis(100_000L))
        assertEquals("1.2", PerfFrameMetricsPolicy.formatTenthsMillis(1_200_000L))
        assertEquals("16.6", PerfFrameMetricsPolicy.formatTenthsMillis(16_666_667L))
        assertEquals("23.4", PerfFrameMetricsPolicy.formatTenthsMillis(23_456_789L))
        assertEquals("100.0", PerfFrameMetricsPolicy.formatTenthsMillis(100_000_000L))

        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            assertEquals("23.4", PerfFrameMetricsPolicy.formatTenthsMillis(23_456_789L))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun formatSlowFrameIsFixedAsciiShapeWithoutUserData() {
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
        val message = PerfFrameMetricsPolicy.formatSlowFrame(timing)
        assertEquals(
            "frame.slow total 23.4ms threshold 16.7ms input 1.2ms anim 0.1ms layout 0.2ms " +
                "draw 3.4ms sync 4.5ms cmd 5.6ms swap 6.7ms slow 1 frames 1 worst 23.4ms",
            message
        )
        assertTrue(message.contains("threshold 16.7ms"))
        assertTrue(message.contains("slow 1 frames 1 worst 23.4ms"))
        assertTrue(message.matches(Regex("[a-z0-9. ]+")))
        assertTrue(message.all { it.code in 32..126 })
        assertTrue(message.startsWith("frame.slow total "))

        val negative = PerfFrameMetricsPolicy.formatSlowFrame(
            FrameTiming(totalNs = -5L, inputNs = -1L)
        )
        assertTrue(negative.startsWith("frame.slow total 0.0ms threshold 16.7ms input 0.0ms "))
        assertTrue(negative.contains("threshold 16.7ms"))
        assertTrue(negative.contains("slow 1 frames 1 worst 0.0ms"))
    }

    @Test
    fun defaultSlowFrameThresholdRendersAsSixteenPointSevenMillis() {
        assertEquals(
            "16.7",
            PerfFrameMetricsPolicy.formatTenthsMillis(
                PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS
            )
        )
    }

    @Test
    fun formatSlowFrameWithStatsUsesConfiguredThresholdAndCumulativeTotals() {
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
        val message = PerfFrameMetricsPolicy.formatSlowFrame(
            timing,
            FrameMetricsStats(
                thresholdNs = 8_300_000L,
                framesObserved = 42L,
                slowFrames = 3L,
                worstTotalNs = 100_000_000L
            )
        )
        assertEquals(
            "frame.slow total 23.4ms threshold 8.3ms input 1.2ms anim 0.1ms layout 0.2ms " +
                "draw 3.4ms sync 4.5ms cmd 5.6ms swap 6.7ms slow 3 frames 42 worst 100.0ms",
            message
        )
        assertTrue(message.matches(Regex("[a-z0-9. ]+")))
    }

    @Test
    fun formatSlowFrameClampsNegativeThresholdAndCounters() {
        val message = PerfFrameMetricsPolicy.formatSlowFrame(
            FrameTiming(totalNs = -1L),
            FrameMetricsStats(
                thresholdNs = -1L,
                framesObserved = -7L,
                slowFrames = -3L,
                worstTotalNs = -9L
            )
        )
        assertTrue(message.contains("threshold 0.0ms"))
        assertTrue(message.endsWith("slow 0 frames 0 worst 0.0ms"))
        assertTrue(message.matches(Regex("[a-z0-9. ]+")))
    }

    @Test
    fun formatSlowFrameHandlesExtremeDurationsWithoutOverflow() {
        val longest = PerfFrameMetricsPolicy.formatSlowFrame(
            FrameTiming(totalNs = Long.MAX_VALUE),
            FrameMetricsStats(
                thresholdNs = PerfFrameMetricsPolicy.SLOW_FRAME_THRESHOLD_NANOS,
                framesObserved = Long.MAX_VALUE,
                slowFrames = Long.MAX_VALUE,
                worstTotalNs = Long.MAX_VALUE
            )
        )
        assertTrue(longest.contains("total 9223372036854.7ms"))
        assertTrue(
            longest.endsWith(
                "slow 9223372036854775807 frames 9223372036854775807 worst 9223372036854.7ms"
            )
        )
        assertTrue(longest.matches(Regex("[a-z0-9. ]+")))

        val shortest = PerfFrameMetricsPolicy.formatSlowFrame(
            FrameTiming(totalNs = 0L),
            FrameMetricsStats(
                thresholdNs = 0L,
                framesObserved = 1L,
                slowFrames = 1L,
                worstTotalNs = 0L
            )
        )
        assertTrue(shortest.startsWith("frame.slow total 0.0ms threshold 0.0ms input 0.0ms "))
        assertTrue(shortest.endsWith("slow 1 frames 1 worst 0.0ms"))
    }

    @Test
    fun aggregatorReturnsStatsOnlyForSlowDebugFrames() {
        val threshold = 16_700_000L
        val aggregator = PerfFrameMetricsAggregator(threshold)
        assertEquals(FrameMetricsStats(threshold, 0L, 0L, 0L), aggregator.snapshot())

        assertNull(aggregator.record(threshold))
        assertNull(aggregator.record(0L))
        assertNull(aggregator.record(-1L))
        assertEquals(FrameMetricsStats(threshold, 3L, 0L, 0L), aggregator.snapshot())

        assertEquals(
            FrameMetricsStats(threshold, 4L, 1L, threshold + 1L),
            aggregator.record(threshold + 1L)
        )
        assertEquals(
            FrameMetricsStats(threshold, 5L, 2L, 100_000_000L),
            aggregator.record(100_000_000L)
        )
        val smallerSlow = aggregator.record(20_000_000L)
        assertEquals(FrameMetricsStats(threshold, 6L, 3L, 100_000_000L), smallerSlow)
        assertEquals(smallerSlow, aggregator.snapshot())
    }

    @Test
    fun aggregatorIgnoresNonDebugFramesWithoutChangingState() {
        val threshold = 16_700_000L
        val aggregator = PerfFrameMetricsAggregator(threshold)
        assertNull(aggregator.record(Long.MAX_VALUE, isDebugBuild = false))
        assertEquals(FrameMetricsStats(threshold, 0L, 0L, 0L), aggregator.snapshot())

        aggregator.record(threshold + 1L)
        assertNull(aggregator.record(threshold + 2L, isDebugBuild = false))
        assertNull(aggregator.record(Long.MAX_VALUE, isDebugBuild = false))
        assertEquals(
            FrameMetricsStats(threshold, 1L, 1L, threshold + 1L),
            aggregator.snapshot()
        )
    }

    @Test
    fun aggregatorHandlesZeroThresholdAndMaxValueWithoutOverflow() {
        val zeroThreshold = PerfFrameMetricsAggregator(0L)
        assertNull(zeroThreshold.record(0L))
        assertNull(zeroThreshold.record(-1L))
        assertEquals(FrameMetricsStats(0L, 2L, 0L, 0L), zeroThreshold.snapshot())
        assertEquals(
            FrameMetricsStats(0L, 3L, 1L, 1L),
            zeroThreshold.record(1L)
        )

        val aggregator = PerfFrameMetricsAggregator(16_700_000L)
        val maxStats = aggregator.record(Long.MAX_VALUE)
        assertNotNull(maxStats)
        val stats = maxStats ?: error("Long.MAX_VALUE frame must be slow")
        assertEquals(Long.MAX_VALUE, stats.worstTotalNs)
        assertEquals(1L, stats.framesObserved)
        assertEquals(1L, stats.slowFrames)
        assertNull(aggregator.record(16_700_000L))
        assertEquals(Long.MAX_VALUE, aggregator.snapshot().worstTotalNs)
    }
}
