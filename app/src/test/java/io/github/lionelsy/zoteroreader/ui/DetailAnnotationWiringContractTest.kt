package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level contract tests for the two data-correctness fixes that cannot be exercised on a
 * plain JVM (they depend on Room flows / Compose callbacks):
 *
 * 1. An annotation card may only open the PDF named by `parentAttachmentKey`. The detail action
 *    must not fall back to `pdfAttachments.firstOrNull()` / `primaryPdf`, and the split pane must
 *    route cross-attachment taps through the switch callback with the annotation's exact page.
 * 2. Detail rendering and every detail action must be gated by the currently selected key, so the
 *    previously cached core cannot be shown or acted on while the new key's query is in flight.
 *
 * The pure halves of both policies are covered by [io.github.lionelsy.zoteroreader.ui.pdf.AnnotationJumpPolicyTest]
 * and [DetailSelectionKeyTest]; these assertions fail if the wiring that consumes them is removed.
 */
class DetailAnnotationWiringContractTest {

    private val strings = ResourceFileAppStrings()

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue(
            "source must be readable from the unit-test working dir: ${file.absolutePath}",
            file.exists()
        )
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockAfter(source: String, marker: String, maxChars: Int = 2_500): String {
        val start = source.indexOf(marker)
        assertTrue("missing source marker: $marker", start >= 0)
        return source.substring(start, minOf(source.length, start + maxChars))
    }

    @Test
    fun detailAnnotationActionNeverFallsBackToAnotherPdf() {
        val viewModel = source("ui/MainViewModel.kt")
        val openBlock = blockAfter(viewModel, "fun openAnnotationInPdf(", maxChars = 3_000)

        assertTrue(
            "the annotation's own attachment must be resolved by key",
            openBlock.contains("resolveAnnotationAttachment(annotation.parentAttachmentKey, pdfAttachments)")
        )
        assertFalse(
            "no 'first PDF' fallback may remain in the annotation action",
            openBlock.contains("?: pdfAttachments.firstOrNull")
        )
        assertFalse(
            "no bare firstOrNull() fallback may remain in the annotation action",
            openBlock.contains("pdfAttachments.firstOrNull()")
        )
        assertTrue(
            "a missing parent must be reported as unavailable",
            openBlock.contains("deps.strings[R.string.viewmodel_annotation_attachment_unavailable]")
        )
        assertTrue(
            "the unavailable copy is fixed so UI tests and users see the same sentence",
            openBlock.contains("emitSnackbar(deps.strings[R.string.viewmodel_annotation_attachment_unavailable])")
        )
    }

    @Test
    fun detailAnnotationCardDisablesLocateWhenTheParentAttachmentIsGone() {
        val pane = source("ui/detail/ItemDetailPane.kt")
        val cardBlock = blockAfter(pane, "key = { \"ann_\${it.key}\" }", maxChars = 3_500)

        assertTrue(
            "the card must resolve the exact owning attachment",
            cardBlock.contains("pdfAttachments.firstOrNull { it.key == annotation.parentAttachmentKey }")
        )
        assertFalse(
            "the old primaryPdf fallback must stay deleted",
            cardBlock.contains("?: primaryPdf")
        )
        assertTrue(
            "the card must show the unavailable reason",
            cardBlock.contains("R.string.reader_item_detail_annotation_pdf_unavailable") &&
                strings[R.string.reader_item_detail_annotation_pdf_unavailable] == "批注所属 PDF 不可用"
        )
        assertTrue(
            "the unavailable reason is only attached when the parent is missing",
            cardBlock.contains("unavailableReason = if (annotationPdf == null)")
        )
    }

    @Test
    fun splitPaneRoutesCrossAttachmentAnnotationTapsThroughSwitch() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")

        assertTrue(
            "split-pane cards must use the ownership-aware jump policy",
            viewer.contains("resolveAnnotationJumpTarget(")
        )
        assertTrue(
            "cross-attachment taps must open the owning PDF with the annotation page",
            viewer.contains("is AnnotationJumpTarget.OtherAttachment ->")
        )
        assertTrue(
            "the owning attachment is forwarded to the switch callback",
            viewer.contains("onOpenAnnotationAttachment(it, jump.pageIndex)")
        )
        assertTrue(
            "the split pane must receive the ownership-aware card callback",
            viewer.contains("onOpenAnnotationAttachment = ::openAnnotationAttachment")
        )
        assertTrue(
            "the split pane receives the sibling PDF list for ownership resolution",
            viewer.contains("siblingPdfAttachments = pdfCandidates")
        )
        assertFalse(
            "the old behaviour handed every annotation page to the current renderer",
            viewer.contains("targetPageIndex?.let(onJumpToPageIndex)")
        )
    }

    @Test
    fun switchWritesSourcePageFromTheLiveSessionNotTheAnnotationPage() {
        val viewModel = source("ui/MainViewModel.kt")
        val switchBlock = blockAfter(viewModel, "fun switchPdfAttachmentInReader(", maxChars = 6_000)

        assertTrue(
            "the previous attachment's saved page must come from the live session",
            switchBlock.contains("val sourcePageIndex = prevAttachment.lastReadPage.coerceAtLeast(0)")
        )
        assertTrue(
            "the callback argument is the target page and opens the target attachment there",
            switchBlock.contains(
                "commitSwitchedPdfSession(request, currentSession, latestTarget, validCachedFile, targetPageIndex)"
            )
        )
    }

    @Test
    fun detailPaneAndActionsAreGatedByTheSelectedItemKey() {
        val viewModel = source("ui/MainViewModel.kt")
        val mainScreen = source("ui/MainScreen.kt")
        val pane = source("ui/detail/ItemDetailPane.kt")

        assertTrue(
            "toggling read status must reject the previous selection",
            viewModel.contains("isDetailKeyCurrent(item.key, _selectedItemKey.value)")
        )
        assertTrue(
            "external PDF opening must reject an attachment of the previous selection",
            viewModel.contains("isDetailKeyCurrent(attachment.parentItemKey, _selectedItemKey.value)")
        )
        assertTrue(
            "annotation jumps must verify the loaded core still belongs to the selected key",
            viewModel.contains("isDetailKeyCurrent(core.item.key, selectedKey)")
        )
        assertTrue(
            "MainScreen must gate the aggregate before handing it to the pane",
            mainScreen.contains("valueForSelectedItem(")
        )
        assertTrue(
            "MainScreen must pass the selected key so the pane can show a targeted loading state",
            mainScreen.contains("selectedItemKey = selectedItemKey,")
        )
        assertTrue(
            "the pane must re-check the key instead of trusting the host alone",
            pane.contains("val currentDetails = valueForSelectedItem(")
        )
        assertTrue(
            "the pane needs a distinct targeted loading state",
            pane.contains("DetailLoadingPane(")
        )
        assertTrue(
            "the loading copy must not reuse the no-selection empty state",
            pane.contains("R.string.reader_item_detail_loading_title") &&
                strings[R.string.reader_item_detail_loading_title] == "正在加载所选文献…"
        )
    }
}
