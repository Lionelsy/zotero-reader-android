package io.github.lionelsy.zoteroreader.ui.sidebar

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM arithmetic behind [SidebarEnglishLayoutContractTest]. Advance widths are Arial, a slightly
 * wider stand-in for Roboto, at titleSmall (14sp, letterSpacing 0.1sp); 200% text doubles them.
 *
 * The inline sidebar is 252dp (`MainScreen.kt`, THREE_PANE_SIDEBAR_WIDTH_DP). Its LazyColumn pads
 * 12dp each side (`LibrarySidebar.kt:149`), a quick-view row pads 10dp each side
 * (`LibrarySidebar.kt:499`), and the row spends 18dp on the icon plus a 10dp spacer
 * (`LibrarySidebar.kt:506,508`) and the count's own width. A four-digit count ("1,234") is ~60dp
 * at 200% text, leaving ~120dp for the label.
 */
class SidebarWidthModelTest {

    private val sidebarWidthDp = 252f
    private val listContentPaddingDp = 12f
    private val rowPaddingDp = 10f
    private val iconDp = 18f
    private val iconGapDp = 10f
    private val countAt2x = 60.1f // "1,234" at labelMedium 200%

    private val labelColumnAt2x =
        sidebarWidthDp - 2f * listContentPaddingDp - 2f * rowPaddingDp -
            iconDp - iconGapDp - countAt2x

    // Arial advances of the five English quick-view labels at 200% text.
    private val recently = 110.3f
    private val read = 56.6f
    private val cached = 97.5f
    private val offline = 75.9f
    private val allItems = 107.4f // "All items"
    private val allNotes = 109.0f // "All notes"
    private val unread = 92.8f

    @Test
    fun everyWordFitsTheLabelColumnEvenAtTwoHundredPercentText() {
        for (word in listOf(recently, read, cached, offline, allItems, allNotes, unread)) {
            assertTrue(
                "word width ${word}dp must fit the ${labelColumnAt2x}dp label column",
                word <= labelColumnAt2x
            )
        }
    }

    @Test
    fun theTwoLongestLabelsNeedASecondLine() {
        assertTrue("'Recently read' no longer fits one line", recently + read > labelColumnAt2x)
        assertTrue("'Cached offline' no longer fits one line", cached + offline > labelColumnAt2x)
        assertTrue(
            "'Recently read' fits in two lines once maxLines allows it",
            recently + read <= 2f * labelColumnAt2x
        )
    }

    @Test
    fun theChineseLabelsStayOnOneLine() {
        val countAt1x = 13.3f // "12" at labelMedium
        val labelColumnAt1x =
            sidebarWidthDp - 2f * listContentPaddingDp - 2f * rowPaddingDp -
                iconDp - iconGapDp - countAt1x
        // "最近阅读": four Han characters, one em square each at titleSmall (Arial has no Chinese
        // glyphs to measure), letter spacing included.
        val recentlyZh = 56.4f
        assertTrue(recentlyZh <= labelColumnAt1x)
    }
}
