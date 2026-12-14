package io.github.lionelsy.zoteroreader.ui.list

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM checks for device checklist UI-43 #1/#2.
 *
 * #1 (the search placeholder must not squeeze the input): the placeholder is an ellipsized sibling
 * inside the weighted search box, and the text field fills the same box. The assertions below keep
 * that shape (the width contract) from regressing; the placeholder's line count is deliberately not
 * pinned here, because it has to grow with the font scale for the hint to stay whole. The rendered
 * behaviour is checked on a device by the instrumented
 * `ListAccessibilityUiTest.theSearchHintIsNotTruncatedAtTwoHundredPercentText`, which lays the pane
 * out at 200% text and reads the text layout's overflow flag.
 *
 * #2 (the empty state must scroll) is the defect: the centred Column was clipped at the top and
 * bottom with 200% text in landscape, because it had no scroll container.
 */
class ListEnglishLayoutContractTest {

    @Test
    fun theSearchPlaceholderStaysInsideTheWeightedSearchBox() {
        val bar = blockBetween("private fun ListTopBar(", "private fun FilterContextBar(")
        assertTrue("an overflowing placeholder must ellipsize", bar.contains("overflow = TextOverflow.Ellipsis"))
        assertTrue(
            "the search box must keep the remaining width instead of an intrinsic width",
            bar.contains("modifier = Modifier.weight(1f)")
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
