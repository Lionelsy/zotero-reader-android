package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Action-level regression tests for the detail-selection gate.
 *
 * `DetailSelectionKeyTest` proves the pure predicate; this class proves that every detail action
 * actually consults it **before** its side effect. The concrete failure being prevented: the pane
 * renders item A, the user selects item B, and a click callback captured during the transition
 * still carries A's entity. Toggling A's read flag, opening A's PDF, or jumping to A's annotation
 * would then be attributed to B.
 *
 * These are source contracts because the actions need Application/Room/coroutines. Each assertion
 * pins the order `selection check -> snackbar -> return -> side effect`, which fails as soon as a
 * guard is removed or moved below the action.
 */
class DetailActionSelectionGateContractTest {

    private val viewModel: String by lazy {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt")
        assertTrue(
            "MainViewModel.kt must be readable from the unit-test working dir: ${file.absolutePath}",
            file.exists()
        )
        file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(startMarker: String, endMarker: String): String {
        val start = viewModel.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = viewModel.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return viewModel.substring(start, end)
    }

    private fun assertGateBeforeSideEffect(
        block: String,
        gate: String,
        sideEffect: String,
        actionName: String
    ) {
        val gateIndex = block.indexOf(gate)
        val sideEffectIndex = block.indexOf(sideEffect)
        assertTrue("$actionName must contain the selection gate: $gate", gateIndex >= 0)
        assertTrue("$actionName must contain its side effect: $sideEffect", sideEffectIndex >= 0)
        assertTrue(
            "$actionName must reject the stale selection before $sideEffect",
            gateIndex < sideEffectIndex
        )
        val between = block.substring(gateIndex, sideEffectIndex)
        assertTrue(
            "$actionName must return instead of falling through after rejecting the selection",
            between.contains("return")
        )
        assertTrue(
            "$actionName must explain why the tap was ignored",
            between.contains("emitSnackbar(deps.strings[R.string.viewmodel_detail_selection_loading])")
        )
    }

    @Test
    fun toggleReadStatusRejectsThePreviousSelectionBeforeWritingTheDatabase() {
        val block = blockBetween(
            "    fun toggleItemReadStatus(item: ItemEntity) {",
            "\n    // -------------------------------------------------------------------------\n" +
                "    // Built-in PDF Reader & Attachment Management"
        )

        assertGateBeforeSideEffect(
            block = block,
            gate = "if (!isDetailKeyCurrent(item.key, _selectedItemKey.value))",
            sideEffect = "libraryDao.markItemRead",
            actionName = "toggleItemReadStatus"
        )
    }

    @Test
    fun builtInReaderRejectsThePreviousItemsPdfBeforeStartingTheOpenJob() {
        val block = blockBetween(
            "    fun openAttachmentInReader(\n        item: ItemEntity,",
            "    /**\n     * Opens the PDF that owns [annotation]"
        )

        assertGateBeforeSideEffect(
            block = block,
            gate = "if (!isDetailKeyCurrent(item.key, _selectedItemKey.value))",
            sideEffect = "openAttachmentInReader(item, attachment, allPdfAttachments, initialPageOverride = null)",
            actionName = "openAttachmentInReader"
        )
    }

    @Test
    fun annotationJumpChecksTheLoadedCoreKeyBeforeResolvingAnyPdf() {
        val block = blockBetween(
            "    fun openAnnotationInPdf(annotation: AnnotationEntity, pageIndex: Int) {",
            "    private fun openAttachmentInReader("
        )

        assertGateBeforeSideEffect(
            block = block,
            gate = "if (core == null || !isDetailKeyCurrent(core.item.key, selectedKey))",
            sideEffect = "resolveAnnotationAttachment(annotation.parentAttachmentKey, pdfAttachments)",
            actionName = "openAnnotationInPdf"
        )
        assertTrue(
            "the annotation action must gate the aggregate's core key, not the annotation's attachment key",
            block.contains("core.item.key")
        )
        // Only a ready aggregate counts (see `DetailLookupContractTest`): loading, gone and failed
        // all leave `core` null, so none of them can reach the resolver.
        assertTrue(
            "the aggregate must come from the ready state of the detail lookup",
            block.contains("(selectedDetailLookup.value as? DetailLookup.Ready)?.core")
        )
    }

    @Test
    fun externalPdfOpenRejectsThePreviousItemsAttachmentBeforeStartingWork() {
        val block = blockBetween(
            "    fun openAttachmentExternally(\n        context: Context,",
            "    fun openFileExternally("
        )

        assertGateBeforeSideEffect(
            block = block,
            gate = "if (!isDetailKeyCurrent(attachment.parentItemKey, _selectedItemKey.value))",
            sideEffect = "launchClearableWriter(",
            actionName = "openAttachmentExternally"
        )
    }

    @Test
    fun everyActionUsesTheSameSelectionMessage() {
        assertTrue(
            "the shared message must stay stable so users/tests see one sentence",
            viewModel.contains(
                "emitSnackbar(deps.strings[R.string.viewmodel_detail_selection_loading])"
            )
        )
        val actionBlocks = listOf(
            blockBetween(
                "    fun toggleItemReadStatus(item: ItemEntity) {",
                "\n    // -------------------------------------------------------------------------\n" +
                    "    // Built-in PDF Reader & Attachment Management"
            ),
            blockBetween(
                "    fun openAttachmentInReader(\n        item: ItemEntity,",
                "    /**\n     * Opens the PDF that owns [annotation]"
            ),
            blockBetween(
                "    fun openAnnotationInPdf(annotation: AnnotationEntity, pageIndex: Int) {",
                "    private fun openAttachmentInReader("
            ),
            blockBetween(
                "    fun openAttachmentExternally(\n        context: Context,",
                "    fun openFileExternally("
            )
        )
        actionBlocks.forEachIndexed { index, block ->
            assertTrue(
                "detail action #$index must emit the targeted loading message instead of acting silently",
                block.contains("emitSnackbar(deps.strings[R.string.viewmodel_detail_selection_loading])")
            )
        }
    }

    @Test
    fun theGateIsExactAndFailsClosedForUnknownOrBlankKeys() {
        assertFalse(isDetailKeyCurrent("ITEM_A", "ITEM_B"))
        assertFalse("a blank selected key is never current", isDetailKeyCurrent("ITEM_A", "   "))
        assertFalse("no selected key is never current", isDetailKeyCurrent("ITEM_A", null))
        assertFalse("a missing aggregate key is never current", isDetailKeyCurrent(null, "ITEM_A"))
        assertFalse(
            "keys are exact, never trimmed or case-folded",
            isDetailKeyCurrent("ITEM_A", " item_a ")
        )
        assertNull(
            "no stale aggregate may be returned for the new selection",
            valueForSelectedItem("ITEM_B", "ITEM_A", Any())
        )
    }
}
