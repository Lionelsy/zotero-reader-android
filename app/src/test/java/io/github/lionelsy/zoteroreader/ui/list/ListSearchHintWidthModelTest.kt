package io.github.lionelsy.zoteroreader.ui.list

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM arithmetic behind the hint's line allowance in [ListEnglishLayoutContractTest].
 *
 * The hint is bodySmall (12sp, letterSpacing 0.15sp) in Roboto. Its advances below are measured from
 * the 348dp/200% capture: "Search" 37.5dp, "titles," 30.5dp, "authors…" 48dp, a space 3dp, the whole
 * sentence 122dp at 100% text; 200% text doubles them.
 *
 * The text column of the pill is what is left of the pane width after the top bar's controls: row
 * padding 8+6dp, a drawer or expand button (48dp plus a 2dp gap), the 2dp gap before the actions,
 * and either the folded pair (sync + sort/settings overflow, 48+48dp) or the full sort/sync/settings
 * row (144dp). Inside the pill, the 12dp start padding, the 17dp search icon, its 8dp gap, the 4dp
 * end padding and the 8dp gap before the right edge leave 101dp at 360dp + 100% text (unfolded) and
 * 137dp at 348dp + 200% text (folded; the capture measured 135dp, the tighter number used here).
 */
class ListSearchHintWidthModelTest {

    private val search = 37.5f
    private val titles = 30.5f
    private val authors = 48f
    private val space = 3f
    private val hint = search + space + titles + space + authors
    private val chineseHint = 8 * 12f // eight full-width characters at bodySmall

    private val threePaneListAt2x = 135f
    private val phoneAt1x = 101f

    @Test
    fun oneLineCannotHoldTheHintAtTwoHundredPercentText() {
        assertTrue(
            "the whole hint is ${2 * hint}dp at 200% text, wider than the ${threePaneListAt2x}dp column",
            2 * hint > threePaneListAt2x
        )
    }

    @Test
    fun threeLinesAreNeededAndEnoughAtTheNarrowestPane() {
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
