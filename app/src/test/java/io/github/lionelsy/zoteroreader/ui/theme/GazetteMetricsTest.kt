package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GazetteMetricsTest {
    @Test
    fun fractionalStrokesShareOneOutwardRoundedCanvas() = with(GazetteMetrics) {
        assertEquals(2.5f, HEAVY_DP, 0f)
        assertEquals(5f, LIGHT_START_DP, 0f)
        assertEquals(0.8f, LIGHT_DP, 0f)
        for (density in listOf(1f, 1.5f, 2f, 2.625f, 3f, 4f)) {
            val exact = 5.8f * density
            val pixels = ruleHeightPx(density)
            assertTrue("density $density", pixels >= exact && pixels - exact < 1f)
        }
    }

    @Test
    fun visualMarkersDoNotSetTheInteractionSize() = with(GazetteMetrics) {
        assertEquals(48.dp, touch)
        assertEquals(13.dp, margin)
        assertEquals(320.dp, narrowWidth)
        assertEquals(6.dp, unread)
        assertEquals(2.dp, edge)
        assertEquals(1.dp, hairline)
        assertEquals(2.dp, sectionRule)
        assertEquals(19.dp, sectionGap)
        assertEquals(2.dp, chipRadius)
        assertEquals(4.dp, inputRadius)
    }

    @Test
    fun constrainedHeadersAlwaysLeaveScrollableContentBelowTheMasthead() {
        for (density in listOf(1f, 1.5f, 2.625f, 3f)) {
            val reserve = (192 * density).toInt()
            for (available in listOf(0, 1, 120, 230, 300, 360, 640, 900)) {
                val px = (available * density).toInt()
                val cap = gazetteHeaderCapPx(px, reserve)
                assertEquals(minOf(px / 2, reserve), px - cap)
                assertTrue(cap in 0..px)
            }
        }
    }
}
