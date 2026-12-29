package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.ui.unit.dp
import kotlin.math.ceil

internal object GazetteMetrics {
    val margin = 13.dp
    val narrowWidth = 320.dp
    val touch = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp
    val unread = 6.dp
    val edge = 2.dp
    val hairline = 1.dp
    val sectionRule = 2.dp
    val sectionGap = 19.dp
    val chipRadius = 2.dp
    val inputRadius = 4.dp

    // Draw both strokes from the same origin. Rounding each length separately
    // can put the final thin rule outside the allocated height at fractional densities.
    const val HEAVY_DP = 2.5f
    const val GAP_DP = 2.5f
    const val LIGHT_DP = 0.8f
    const val LIGHT_START_DP = HEAVY_DP + GAP_DP
    const val TOTAL_DP = LIGHT_START_DP + LIGHT_DP

    fun ruleHeightPx(density: Float): Int = ceil(TOTAL_DP * density).toInt()
}
