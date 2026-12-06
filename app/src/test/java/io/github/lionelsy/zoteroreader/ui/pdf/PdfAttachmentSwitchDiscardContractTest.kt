package io.github.lionelsy.zoteroreader.ui.pdf

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM contract tests for the part of the attachment-switch path that cannot run on a plain JVM:
 * `PdfViewerScreen` owns `android.graphics.pdf.PdfRenderer` and Compose effects, so the renderer
 * itself is only testable on a device. These tests pin the exact wiring that makes a switch
 * discard the previous attachment's render and note results:
 *
 * - a change of `currentAttachment.key` re-runs `LaunchedEffect` and opens a fresh renderer,
 * - every previously opened renderer is closed in `DisposableEffect` before its replacement is
 *   used,
 * - all page bitmap holders and the page render coroutine are keyed by the renderer instance, so
 *   a bitmap from the old attachment cannot survive the switch,
 * - the note-body controller is recreated per attachment and reset on dispose.
 *
 * The runtime half of the note-body discard behaviour (late reads) is covered by
 * [PdfSplitNoteBodyControllerTest]; these assertions fail if the production keys are removed.
 */
class PdfAttachmentSwitchDiscardContractTest {

    private val viewerSource: String by lazy {
        val source = File("src/main/java/io/github/lionelsy/zoteroreader/ui/pdf/PdfViewerScreen.kt")
        assertTrue(
            "PdfViewerScreen.kt must be readable from the unit-test working dir: ${source.absolutePath}",
            source.exists()
        )
        source.readText().replace("\r\n", "\n")
    }

    /** Returns the source starting at [marker], bounded so assertions stay near the match. */
    private fun blockAfter(marker: String, maxChars: Int = 2_000): String {
        val start = viewerSource.indexOf(marker)
        assertTrue("missing source marker: $marker", start >= 0)
        return viewerSource.substring(start, minOf(viewerSource.length, start + maxChars))
    }

    @Test
    fun attachmentSwitchOpensFreshRendererAndClosesThePreviousOne() {
        val openBlock = blockAfter(
            "LaunchedEffect(pdfFile.absolutePath, currentAttachment.key, retryNonce, reloadToken) {",
            maxChars = 1_500
        )
        val loadingIndex = openBlock.indexOf("loadState = PdfDocumentLoadState.Loading")
        val openIndex = openBlock.indexOf("PdfPageRenderer.open(pdfFile, strings)")
        assertTrue(
            "switching attachment must first replace Ready state with Loading so no old page stays visible",
            loadingIndex >= 0
        )
        assertTrue(
            "switching attachment must open the new file's renderer",
            openIndex > loadingIndex
        )

        val disposeBlock = blockAfter("DisposableEffect(activeRenderer, context) {", maxChars = 3_000)
        val onDisposeStart = disposeBlock.indexOf("onDispose {")
        assertTrue("the renderer holder must release its document in onDispose", onDisposeStart >= 0)
        assertTrue(
            "the previous renderer must be closed when the attachment/renderer changes",
            disposeBlock.indexOf("activeRenderer?.close()", onDisposeStart) > onDisposeStart
        )
    }

    @Test
    fun pageBitmapStateAndRenderEffectAreKeyedByRenderer() {
        val rememberKeys = Regex("""remember\(renderer, pageIndex\)""").findAll(viewerSource).count()
        assertTrue(
            "aspect/bitmap/error/retry state must all be remember(renderer, pageIndex); " +
                "dropping the renderer key would leak the old attachment's bitmap, found $rememberKeys",
            rememberKeys >= 4
        )
        assertTrue(
            "the displayed page bitmap itself must be reset for a new renderer",
            viewerSource.contains("var bitmap by remember(renderer, pageIndex)")
        )
        assertTrue(
            "the page render coroutine must be keyed by renderer so the old attachment's render is cancelled",
            viewerSource.contains(
                "LaunchedEffect(renderer, pageIndex, baseRenderWidthPx, targetRenderTier, pageRetryNonce)"
            )
        )
        assertTrue(
            "prefetch work must also be keyed by renderer",
            viewerSource.contains(
                "LaunchedEffect(renderer, currentPageIndex, singlePageWidthPx, isTwoPageSpread, targetRenderTier)"
            )
        )
    }

    @Test
    fun pageTransferIsAppliedOnlyToTheTargetAttachment() {
        assertTrue(
            "a transferred reading page must not be applied to the wrong attachment",
            viewerSource.contains("it.targetAttachmentKey == currentAttachment.key")
        )
        val switchKeyBlock = blockAfter("LaunchedEffect(currentAttachment.key) {", maxChars = 200)
        assertTrue(
            "the optimistic switch spinner must be cleared when the active attachment changes",
            switchKeyBlock.contains("pendingSwitchKey = null")
        )
    }

    @Test
    fun noteBodyControllerIsFreshPerAttachmentAndResetOnDispose() {
        assertTrue(
            "the note-body controller must be recreated when the attachment changes",
            viewerSource.contains("remember(attachmentKey, selectedNote?.key, selectedNote?.dateModified)")
        )
        val disposeBlock = blockAfter("DisposableEffect(bodyController) {", maxChars = 200)
        val onDisposeStart = disposeBlock.indexOf("onDispose {")
        assertTrue("the split pane must release its note body on dispose", onDisposeStart >= 0)
        assertTrue(
            "leaving the split pane must release the only loaded note body",
            disposeBlock.indexOf("bodyController.reset()", onDisposeStart) > onDisposeStart
        )
        assertTrue(
            "the split pane must receive the active attachment key",
            viewerSource.contains("attachmentKey = currentAttachment.key")
        )
    }
}
