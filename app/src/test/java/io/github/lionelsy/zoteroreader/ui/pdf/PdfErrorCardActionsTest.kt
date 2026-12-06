package io.github.lionelsy.zoteroreader.ui.pdf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source contract for the recovery actions of the PDF error card (device checklist UI-49 #3).
 *
 * Production defect: the secondary actions were laid out in a plain `Row`. A Row measures its
 * children one by one and hands each the width the previous ones left, so the second button was
 * measured with a sliver and its label wrapped or was clipped: at 200% text on a 360dp phone the
 * card content is 239dp wide, "Retry" takes 86dp, and "Open externally" (210dp) was measured
 * with the remaining 149dp; in Chinese "外部打开" was measured with 103dp and broke mid-phrase.
 *
 * `FlowRow` (foundation-layout 1.7.6, `breakDownItems`) measures every item with the full
 * container width and moves the ones that do not fit to the next line, so each action keeps its
 * single-line width; at Chinese 1x widths (78 + 4 + 78 = 160dp) both still share one line. This
 * is the same wrapping strategy the settings card and the note card already use.
 *
 * The layout itself needs Compose and cannot run on a plain JVM; this test pins the strategy so a
 * later refactor cannot quietly put the two actions back into one Row.
 */
class PdfErrorCardActionsTest {

    private val viewer: String by lazy {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/ui/pdf/PdfViewerScreen.kt")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        file.readText().replace("\r\n", "\n")
    }

    private fun blockAfter(marker: String, endMarker: String): String {
        val start = viewer.indexOf(marker)
        assertTrue("missing source marker: $marker", start >= 0)
        val end = viewer.indexOf(endMarker, start + marker.length)
        assertTrue("missing end marker after $marker: $endMarker", end > start)
        return viewer.substring(start, end)
    }

    private fun secondaryActions(): String =
        blockAfter("if (hasSecondaryActions) {", "private fun DefaultSplitStudyNotesPane(")

    @Test
    fun secondaryActionsFlowInsteadOfSharingOneRow() {
        val block = secondaryActions()
        val opening = block.removePrefix("if (hasSecondaryActions) {").trimStart()
        assertTrue(
            "the secondary actions must be laid out by FlowRow, found: ${opening.take(40)}",
            opening.startsWith("FlowRow(")
        )
        assertFalse(
            "a Row hands the second button only the width the first one left",
            opening.startsWith("Row(")
        )
        assertTrue(
            "every line of actions must be centred like the rest of the card",
            block.contains("Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)")
        )
    }

    @Test
    fun everySecondaryActionStaysWired() {
        val block = secondaryActions()
        assertTrue(block.contains("TextButton(onClick = onRetryOpen)"))
        assertTrue(block.contains("R.string.reader_pdf_viewer_error_retry_open_secondary"))
        assertTrue(block.contains("TextButton(onClick = onRedownload)"))
        assertTrue(block.contains("R.string.reader_pdf_viewer_error_redownload_secondary"))
        assertTrue(block.contains("TextButton(onClick = onOpenExternal)"))
        assertTrue(block.contains("R.string.reader_pdf_viewer_error_open_external_secondary"))
    }

    @Test
    fun errorOverlayOptsIntoTheFlowLayoutApi() {
        val declaration = viewer.indexOf("private fun PdfErrorOverlay(")
        assertTrue(declaration >= 0)
        val annotations = viewer.substring(0, declaration).trimEnd()
        assertTrue(
            "FlowRow is experimental in foundation-layout 1.7; the composable must opt in",
            annotations.endsWith("@OptIn(ExperimentalLayoutApi::class)\n@Composable")
        )
    }
}
