package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import org.junit.Assert.assertEquals
import org.junit.Test

class GazetteListLayoutTest {
    @Test
    fun titleBudgetKeepsOneGutterForBothTheNumeralAndTheCheckbox() {
        for ((pane, paper) in listOf(308 to 247, 348 to 287, 360 to 299)) {
            val width = pane - 2 * GazetteMetrics.margin.value.toInt() -
                GazetteListLayout.GUTTER_DP - GazetteListLayout.GUTTER_GAP_DP
            assertEquals(paper, width - GazetteListLayout.endPaddingDp(false))
            assertEquals(paper - 6, width - GazetteListLayout.endPaddingDp(true))
        }
        assertEquals(3, GazetteListLayout.MAX_TITLE_LINES)
    }

    @Test
    fun metadataHasItsOwnLineWithDateFallbackAndWithoutTheSearchMatch() {
        val source = "IEEE Transactions on Pattern Analysis and Machine Intelligence"
        val paper = ItemListRow(
            key = "A", itemType = "journalArticle", title = "Alignment",
            creatorsSummary = "  Lin et al. ", date = "Dec 2025", publicationTitle = source
        )
        assertEquals("Lin et al. · 2025 · $source", buildMetadataLine(paper))
        assertEquals("2024", buildMetadataLine(paper.copy(
            year = "2024", creatorsSummary = "", publicationTitle = ""
        )))
    }

    @Test
    fun ordinalFallsBackBeforeItOverflowsAtLargeFontOrHighIndex() {
        assertEquals(GazetteListLayout.Ordinal.DISPLAY, GazetteListLayout.ordinal(9, 1.3f))
        assertEquals(GazetteListLayout.Ordinal.COMPACT, GazetteListLayout.ordinal(9, 2f))
        assertEquals(GazetteListLayout.Ordinal.COMPACT, GazetteListLayout.ordinal(125, 1f))
        assertEquals(GazetteListLayout.Ordinal.OMIT, GazetteListLayout.ordinal(125, 2f))
        assertEquals(GazetteListLayout.Ordinal.OMIT, GazetteListLayout.ordinal(1_286, 1f))
    }

    @Test
    fun wrappingKeepsAllThreeTagsAndAnAccurateOverflowChip() {
        assertEquals(0, GazetteListLayout.extraTagCount(0))
        assertEquals(0, GazetteListLayout.extraTagCount(3))
        assertEquals(2, GazetteListLayout.extraTagCount(5))
        val widths = intArrayOf(42, 42, 32, 22, 52, 27, 48)
        assertEquals(listOf(0), GazetteListLayout.lineStarts(widths, 4, 303, 6, 8))
        assertEquals(listOf(0, 4), GazetteListLayout.lineStarts(widths, 4, 241, 6, 8))
        assertEquals(listOf(0, 2, 4, 6), GazetteListLayout.lineStarts(widths, 4, 93, 6, 8))
    }

    @Test
    fun statusOnlyAndTagsOnlyUseTheEntireAvailableMeasure() {
        val widths = intArrayOf(70, 75, 90)
        for (count in listOf(0, 3)) {
            assertEquals(listOf(0), GazetteListLayout.lineStarts(widths, count, 247, 6, 8))
            assertEquals(listOf(0, 2), GazetteListLayout.lineStarts(widths, count, 246, 6, 8))
        }
        assertEquals(emptyList<Int>(), GazetteListLayout.lineStarts(intArrayOf(), 0, 240, 6, 8))
    }
}
