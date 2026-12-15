package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM arithmetic behind the hint's line allowance in [ListEnglishLayoutContractTest].
 *
 * The hint is bodySmall (12sp, letterSpacing 0.15sp) in Roboto. Its advances below are measured from
 * the 348dp/200% capture: "Search" 37.5dp, "titles," 30.5dp, "authors…" 49.5dp, a space 3dp, the
 * whole sentence 123.5dp at 100% text; 200% text doubles them.
 *
 * The text column of the pill is what is left of the pane width after the top bar's controls: row
 * padding 8+6dp, a drawer or expand button (48dp plus a 2dp gap), the 2dp gap before the actions,
 * and either the folded pair (sync + sort/settings overflow, 48+48dp) or the full sort/sync/settings
 * row (144dp). Inside the pill, the 12dp start padding, the 17dp search icon, its 8dp gap, the 4dp
 * end padding and the 8dp gap before the right edge leave 101dp at 360dp + 100% text (unfolded) and
 * 137dp at 348dp + 200% text (folded; the capture measured 135dp, the tighter number used here).
 * The same arithmetic leaves the 308dp two-pane list a 97dp column, where the third line,
 * "authors…", still does not fit at 200% text.
 */
class ListSearchHintWidthModelTest {

    private val search = 37.5f
    private val titles = 30.5f
    private val authors = 49.5f
    private val space = 3f
    private val hint = search + space + titles + space + authors
    private val chineseHint = 8 * 12f // eight full-width characters at bodySmall

    private val threePaneListAt2x = 135f
    private val twoPaneListAt2x = hintColumnWidth(308f, foldedActions = true)
    private val phoneAt1x = 101f

    /** Width left for the hint after the top bar's padding, buttons and pill chrome. */
    private fun hintColumnWidth(paneWidth: Float, foldedActions: Boolean): Float {
        val rowPadding = 8f + 6f
        val menuButton = 48f + 2f
        val gapBeforeActions = 2f
        val actions = if (foldedActions) 48f + 48f else 48f * 3
        val pillChrome = 12f + 17f + 8f + 4f + 8f
        return paneWidth - rowPadding - menuButton - gapBeforeActions - actions - pillChrome
    }

    @Test
    fun oneLineCannotHoldTheHintAtTwoHundredPercentText() {
        assertTrue(
            "the whole hint is ${2 * hint}dp at 200% text, wider than the ${threePaneListAt2x}dp column",
            2 * hint > threePaneListAt2x
        )
    }

    @Test
    fun threeLinesAreNeededAndEnoughOnAThreePaneListAtTwoHundredPercentText() {
        assertTrue(
            "'Search titles,' is ${2 * (search + space + titles)}dp, so the first line holds 'Search' only",
            2 * (search + space + titles) > threePaneListAt2x
        )
        assertTrue(
            "'titles, authors…' is ${2 * (titles + space + authors)}dp, so the second line holds 'titles,' only",
            2 * (titles + space + authors) > threePaneListAt2x
        )
        assertTrue(
            "'authors…' is ${2 * authors}dp and fits the third line",
            2 * authors <= threePaneListAt2x
        )
    }

    @Test
    fun theThirdLineStillOverflowsOnATwoPaneListAtTwoHundredPercentText() {
        assertTrue(
            "'authors…' is ${2 * authors}dp at 200% text, wider than the ${twoPaneListAt2x}dp column",
            2 * authors > twoPaneListAt2x
        )
    }

    @Test
    fun theThirdLineFitsFromThreeTwentyDpUpAtTwoHundredPercentText() {
        // The narrowest folded column (320dp) and the narrowest unfolded one (360dp).
        val narrowestColumns = listOf(
            hintColumnWidth(320f, foldedActions = true),
            hintColumnWidth(360f, foldedActions = false)
        )
        for (column in narrowestColumns) {
            assertTrue(
                "'authors…' is ${2 * authors}dp at 200% text and fits the ${column}dp column",
                2 * authors <= column
            )
        }
    }

    @Test
    fun theModelDescribesTheEnglishHintItMeasures() {
        assertEquals(
            "the modeled advances belong to this exact sentence",
            "Search titles, authors…",
            EnglishTestStrings()[R.string.sidebar_list_search_hint_items]
        )
    }

    @Test
    fun twoLinesAreNeededAndEnoughOnAThreeSixtyPhoneAtOneHundredPercentText() {
        assertTrue(
            "the whole hint is ${hint}dp, wider than the ${phoneAt1x}dp column",
            hint > phoneAt1x
        )
        assertTrue(
            "'Search titles,' is ${search + space + titles}dp and fits the first line",
            search + space + titles <= phoneAt1x
        )
        assertTrue(
            "'authors…' is ${authors}dp and fits the second line",
            authors <= phoneAt1x
        )
    }

    @Test
    fun theChineseHintNeedsTwoLinesAtTwoHundredPercentText() {
        assertTrue(
            "the Chinese hint is ${2 * chineseHint}dp, wider than the ${threePaneListAt2x}dp column",
            2 * chineseHint > threePaneListAt2x
        )
        assertTrue(
            "CJK breaks between characters, so two lines hold ${2 * chineseHint}dp",
            2 * chineseHint <= 2 * threePaneListAt2x
        )
    }
}
