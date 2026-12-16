package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the detail-selection gate.
 *
 * `DetailSelectionKeyTest` proves the pure predicate; this class drives the shared gate every
 * detail action goes through. The concrete failure being prevented: the pane renders item A, the
 * user selects item B, and a click callback captured during the transition still carries A's
 * entity. Toggling A's read flag, opening A's PDF, or jumping to A's annotation must be rejected
 * with the shared loading message and must never reach the side effect.
 *
 * The annotation jump additionally gates the ready aggregate's core key rather than the
 * annotation's parent attachment key: loading, missing, failed and stale cores cannot resolve any
 * PDF.
 *
 * The gate decides only whose read flag may change (the key must still be the selected item);
 * the new value is decided by the DAO's single statement flipping the row's current value.
 */
class DetailActionSelectionGateContractTest {

    private val strings = ResourceFileAppStrings()

    private data class FakeCore(val itemKey: String?)

    private fun recordedGate(
        targetKey: String?,
        selectedKey: String?,
        sideEffect: () -> Unit
    ): Pair<Boolean, List<Int>> {
        val rejected = mutableListOf<Int>()
        val proceeded = runGatedDetailAction(
            targetKey = targetKey,
            selectedKey = selectedKey,
            onRejected = { rejected += it },
            action = sideEffect
        )
        return proceeded to rejected
    }

    @Test
    fun toggleReadStatusRejectsThePreviousSelectionBeforeWritingTheDatabase() {
        var writes = 0
        val (staleProceeded, staleMessages) = recordedGate("ITEM_A", "ITEM_B") { writes++ }

        assertFalse("a stale tap must not pass the selection gate", staleProceeded)
        assertEquals("the stale tap must not write the old item's read state", 0, writes)
        assertEquals(listOf(R.string.viewmodel_detail_selection_loading), staleMessages)

        val (currentProceeded, currentMessages) = recordedGate("ITEM_A", "ITEM_A") { writes++ }
        assertTrue("the selected item's action must pass", currentProceeded)
        assertEquals(1, writes)
        assertTrue(currentMessages.isEmpty())
    }

    @Test
    fun builtInReaderRejectsThePreviousItemsPdfBeforeStartingTheOpenJob() {
        var opens = 0
        val (staleProceeded, staleMessages) = recordedGate("ITEM_A", "ITEM_B") { opens++ }

        assertFalse("the previous item's PDF must not start opening", staleProceeded)
        assertEquals(0, opens)
        assertEquals(listOf(R.string.viewmodel_detail_selection_loading), staleMessages)

        val (currentProceeded, currentMessages) = recordedGate("ITEM_A", "ITEM_A") { opens++ }
        assertTrue(currentProceeded)
        assertEquals(1, opens)
        assertTrue(currentMessages.isEmpty())
    }

    @Test
    fun annotationJumpChecksTheLoadedCoreKeyBeforeResolvingAnyPdf() {
        val rejected = mutableListOf<Int>()
        var resolved = 0

        fun runAnnotationAction(selectedKey: String?, lookup: DetailLookup<*, *>): Boolean {
            val ready = readySelectedDetailForItem<FakeCore>(selectedKey, lookup) { it.itemKey }
            return runGatedDetailAction(
                targetKey = ready?.key,
                selectedKey = selectedKey,
                onRejected = { rejected += it },
                action = { resolved++ }
            )
        }

        val rejectedCases = listOf<Pair<String?, DetailLookup<*, *>>>(
            "ITEM_A" to DetailLookup.Loading("ITEM_A"),
            "ITEM_A" to DetailLookup.Missing("ITEM_A"),
            "ITEM_A" to DetailLookup.Failed("ITEM_A"),
            "ITEM_B" to DetailLookup.Ready("ITEM_A", FakeCore("ITEM_A"), emptyList<String>()),
            "ITEM_B" to DetailLookup.Ready("ITEM_B", FakeCore("ITEM_A"), emptyList<String>()),
            "ITEM_A" to DetailLookup.Ready("ITEM_A", FakeCore("ITEM_B"), emptyList<String>())
        )
        for ((selectedKey, lookup) in rejectedCases) {
            assertFalse(
                "selected=$selectedKey lookup=$lookup must not resolve a PDF",
                runAnnotationAction(selectedKey, lookup)
            )
        }
        assertEquals("no rejected annotation tap may reach the PDF resolver", 0, resolved)
        assertEquals(
            "every rejected annotation jump reports the shared loading message",
            List(rejectedCases.size) { R.string.viewmodel_detail_selection_loading },
            rejected
        )

        val current = DetailLookup.Ready("ITEM_A", FakeCore("ITEM_A"), emptyList<String>())
        assertTrue(runAnnotationAction("ITEM_A", current))
        assertEquals("only the ready core of the selected key resolves its PDF", 1, resolved)
        assertEquals(rejectedCases.size, rejected.size)
    }

    @Test
    fun externalPdfOpenRejectsThePreviousItemsAttachmentBeforeStartingWork() {
        var writerStarts = 0
        val rejected = mutableListOf<Int>()

        val allowed = detailActionGateAllows(
            targetKey = "ITEM_A",
            selectedKey = "ITEM_B",
            onRejected = { rejected += it }
        )
        if (allowed) writerStarts++

        assertFalse("the previous item's attachment must not start external work", allowed)
        assertEquals(0, writerStarts)
        assertEquals(listOf(R.string.viewmodel_detail_selection_loading), rejected)

        val currentAllowed = detailActionGateAllows(
            targetKey = "ITEM_A",
            selectedKey = "ITEM_A",
            onRejected = { rejected += it }
        )
        if (currentAllowed) writerStarts++
        assertTrue(currentAllowed)
        assertEquals(1, writerStarts)
        assertEquals(1, rejected.size)
    }

    @Test
    fun everyActionUsesTheSameSelectionMessage() {
        assertEquals(
            "the shared message must stay stable so users/tests see one sentence",
            "正在加载所选文献，请稍后再试",
            strings[R.string.viewmodel_detail_selection_loading]
        )
        val actionTargets = listOf(
            "toggleReadStatus" to "ITEM_A",
            "builtInReader" to "ITEM_A",
            "annotationJumpStale" to "ITEM_A",
            "annotationJumpLoading" to null,
            "externalPdfOpen" to "ITEM_A"
        )
        val messages = mutableListOf<Int>()
        for ((action, targetKey) in actionTargets) {
            var sideEffects = 0
            val proceeded = runGatedDetailAction(
                targetKey = targetKey,
                selectedKey = "ITEM_B",
                onRejected = { messages += it },
                action = { sideEffects++ }
            )
            assertFalse("$action must reject the stale selection", proceeded)
            assertEquals("$action must not act silently on the stale selection", 0, sideEffects)
            assertEquals(
                "$action must reject with the shared loading message",
                DetailActionGate.Rejected(R.string.viewmodel_detail_selection_loading),
                detailActionGate(targetKey, "ITEM_B")
            )
        }
        assertEquals(
            "every detail action must emit the same resource",
            List(actionTargets.size) { R.string.viewmodel_detail_selection_loading },
            messages
        )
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
        assertEquals(
            DetailActionGate.Rejected(R.string.viewmodel_detail_selection_loading),
            detailActionGate("ITEM_A", "ITEM_B")
        )
        assertEquals(DetailActionGate.Proceed, detailActionGate("ITEM_A", "ITEM_A"))
    }
}
