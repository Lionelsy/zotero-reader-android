package io.github.lionelsy.zoteroreader.ui.list

/** Numeric slot and tag budgets are independent of the active row's selection semantics. */
internal object GazetteListLayout {
    const val GUTTER_DP = 27
    const val GUTTER_GAP_DP = 8
    const val SELECTED_END_DP = 6
    const val MAX_TITLE_LINES = 3
    const val MAX_TAGS = 3

    fun endPaddingDp(highlighted: Boolean): Int = if (highlighted) SELECTED_END_DP else 0

    enum class Ordinal { DISPLAY, COMPACT, OMIT }

    // The numeral is decoration. Sacrifice it before shrinking a touch target or the title.
    fun ordinal(number: Int, fontScale: Float): Ordinal {
        val scale = fontScale.coerceAtLeast(1f)
        return when {
            number < 10 && scale <= 1.3f -> Ordinal.DISPLAY
            number.toString().length * 7.5f * scale <= GUTTER_DP -> Ordinal.COMPACT
            else -> Ordinal.OMIT
        }
    }

    fun extraTagCount(total: Int): Int = (total - MAX_TAGS).coerceAtLeast(0)

    /**
     * Each input width has already been measured within the title column. Keep as many
     * labels as fit on a line and move the complete status group below them if needed.
     * A group wider than a line may itself wrap. Output entries are inclusive line starts.
     */
    fun lineStarts(
        widths: IntArray,
        tagCount: Int,
        available: Int,
        chipGap: Int,
        groupGap: Int
    ): List<Int> {
        if (widths.isEmpty()) return emptyList()
        val starts = mutableListOf(0)
        var used = 0
        for (i in widths.indices) {
            val gap = if (i == tagCount) groupGap else chipGap
            val needed = if (i == tagCount) {
                var groupWidth = widths[i]
                for (j in i + 1 until widths.size) groupWidth += chipGap + widths[j]
                groupWidth
            } else {
                widths[i]
            }
            if (i > 0 && used + gap + needed > available) {
                starts.add(i)
                used = 0
            }
            used += widths[i] + if (i == starts.last()) 0 else gap
        }
        return starts
    }
}
