package io.github.lionelsy.zoteroreader.util

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for the debug-only FrameMetrics session log contract.
 *
 * The lifecycle session and aggregator tests require the new production types
 * (`FrameMetricsStats`, `PerfFrameMetricsAggregator`, `FrameMetricsListener`,
 * `FrameMetricsWindow`, `PerfFrameMetricsSession`) which do not exist yet; they will be added
 * alongside those types. This test only exercises the existing policy entry point and therefore
 * compiles before the implementation while failing on the new log fields.
 */
class PerfFrameMetricsSessionTest {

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
}
