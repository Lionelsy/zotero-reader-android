package io.github.lionelsy.zoteroreader.ui.sidebar

import kotlin.math.roundToInt

/** The two actions are measured outside the centre column, regardless of the tree depth. */
internal object CollectionRowBudget {
    const val RAIL_STEP_DP = 4
    const val START_DP = 6
    const val END_DP = 4
    const val FOLDER_DP = 16
    const val FOLDER_GAP_DP = 7
    const val TAIL_GAP_DP = 8
    const val TAIL_END_DP = 4

    fun levels(depth: Int): Int = depth.coerceIn(0, 5)
    fun railDp(depth: Int): Int = levels(depth) * RAIL_STEP_DP

    data class Allocation(
        val nameStartPx: Int,
        val nameWidthPx: Int,
        val stacked: Boolean
    )

    /**
     * The tail is the actual measured count or progress text in the current language and scale.
     * Never approximate it by the number of digits. A bare count has a right-aligned column,
     * while a long progress string always gets a separate line.
     */
    fun allocate(
        centrePx: Int,
        tailPx: Int,
        progress: Boolean,
        fontScale: Float,
        density: Float
    ): Allocation {
        fun px(dp: Int) = (dp * density).roundToInt()
        val em = 13.5f * fontScale.coerceAtLeast(1f) * density
        val folder = px(FOLDER_DP) + px(FOLDER_GAP_DP)
        val tailSlot = if (tailPx > 0) px(TAIL_GAP_DP) + tailPx + px(TAIL_END_DP) else 0
        val withIcon = centrePx - folder - if (progress) 0 else tailSlot
        val start = if (fontScale >= 1.5f || withIcon < px(96)) 0 else folder
        val available = (centrePx - start).coerceAtLeast(0)
        val inline = available - tailSlot
        val stacked = tailPx > 0 && (progress || inline < 8 * em)
        // Keep the 8dp gutter even for a lowered short count if six em remain for the
        // name. A deep row or large type reclaims the full line once the count moves down.
        val nameWidth = if (stacked && (progress || inline < 6 * em)) available else inline
        return Allocation(start, nameWidth, stacked)
    }
}
