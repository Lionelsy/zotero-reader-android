package io.github.lionelsy.zoteroreader.ui.list

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM checks for device checklist UI-43 #1/#2.
 *
 * #1 (the search placeholder must not squeeze the input): the placeholder is an ellipsized sibling
 * inside the weighted search box, and the text field fills the same box. The assertions below also
 * pin the hint's line allowance from regressing: one line ellipsized the hint at 348dp + 200% text,
 * so the bar must let it wrap. This is a deliberate static wiring rule, because Compose can only
 * measure a layout on a device; the geometry that makes three lines necessary and sufficient is in
 * [ListSearchHintWidthModelTest], and the rendered overflow is checked by the instrumented
 * `ListAccessibilityUiTest.theSearchHintIsNotTruncatedAtTwoHundredPercentText`.
 *
 * #2 (the empty state must scroll) is the defect: the centred Column was clipped at the top and
 * bottom with 200% text in landscape, because it had no scroll container.
 */
class ListEnglishLayoutContractTest {

    @Test
    fun theSearchPlaceholderStaysInsideTheWeightedSearchBox() {
        val bar = blockBetween("private fun ListTopBar(", "private fun FilterContextBar(")
        assertFalse(
            "one line is the defect at 348dp + 200% text: the hint must be allowed to wrap",
            bar.contains("maxLines = 1")
        )
        assertTrue(
            "every list pane needs up to three lines for the whole hint (see the width model)",
            bar.contains("maxLines = 3")
        )
        assertTrue("an overflowing placeholder must ellipsize", bar.contains("overflow = TextOverflow.Ellipsis"))
        assertTrue(
            "the search box must keep the remaining width instead of an intrinsic width",
            Regex("Box\\(\\s*modifier = Modifier\\.weight\\(1f\\)").containsMatchIn(bar)
        )
        assertTrue(
            "the text field and the placeholder share that box",
            bar.contains("BasicTextField(")
        )
    }

    @Test
    fun theEmptyListStateScrollsInsteadOfClippingAtTheTopAndBottom() {
        val empty = blockBetween("private fun EmptyListState(", "private fun ListSkeleton(")
        assertTrue(
            "a 2x + landscape empty state is taller than the pane and was clipped",
            empty.contains("verticalScroll(rememberScrollState())")
        )
        assertTrue(
            "the content must keep filling the pane so it stays centred at 1x",
            empty.contains("heightIn(min = maxHeight)")
        )
        assertTrue(empty.contains("BoxWithConstraints("))
        assertTrue(empty.contains("verticalArrangement = Arrangement.Center"))
    }

    private val list: String by lazy {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/ui/list/ItemListPane.kt")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(startMarker: String, endMarker: String): String {
        val start = list.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = list.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return list.substring(start, end)
    }
}
