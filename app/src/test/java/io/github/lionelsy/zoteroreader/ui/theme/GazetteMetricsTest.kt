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
}
