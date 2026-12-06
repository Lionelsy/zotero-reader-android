package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level wiring test for the detail pane of a selection whose lookup has ended
 * (quality backlog `detail-settings-3`).
 *
 * The bug: `selectedItemDetails` held `null` for three different situations — the aggregate of the
 * newly selected key is still being queried, the query answered "no such active item" (deleted,
 * moved to the trash), and the query threw — and the pane rendered the endless
 * "正在加载所选文献…" for all three.
 *
 * The lookup states are [DetailLookup] and the flow that produces them is [detailLookups], both
 * tested in `DetailLookupTest`; which pane to show is [detailPlaceholder], tested there too. What
 * is left to pin is the wiring: the ViewModel must expose the lookup (not only a nullable
 * aggregate), the host must hand it to the pane with a retry, and the pane must have a terminal
 * state for each way a lookup can end.
 *
 * The reset before an account switch (`resetSelectionAndReaderSession`) is not part of this change
 * and stays asserted in `AccountSwitchWiringContractTest`.
 */
class DetailLookupContractTest {

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = source.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return source.substring(start, end)
    }

    @Test
    fun theViewModelExposesHowTheLookupEnded_andCanRunItAgain() {
        val viewModel = source("ui/MainViewModel.kt")
        assertTrue(
            "the detail pane must see the lookup, not only a nullable aggregate",
            viewModel.contains(
                "val selectedDetailLookup: StateFlow<DetailLookup<ItemCoreDetails, List<NoteSummaryRow>>>"
            )
        )
        assertTrue(
            "the lookup must come from the tested flow builder",
            viewModel.contains(".detailLookups(")
        )
        assertTrue(
            "a failed lookup needs a way to be run again",
            viewModel.contains("fun retrySelectedItemDetails()") &&
                viewModel.contains("combine(_selectedItemKey, _detailRetry)")
        )
        assertFalse(
            "a nullable aggregate alone cannot tell loading from gone",
            viewModel.contains("val selectedItemDetails: StateFlow<ItemDetailsState?>")
        )
    }

    @Test
    fun theHostHandsTheLookupAndARetryToThePane() {
        val mainScreen = source("ui/MainScreen.kt")
        val detailPane = mainScreen.substring(mainScreen.indexOf("val detailPaneContent:"))
        assertTrue(
            "the detail pane must collect the lookup itself, so key, state and rows are one snapshot",
            detailPane.contains("viewModel.selectedDetailLookup.collectAsStateWithLifecycle()")
        )
        assertTrue(detailPane.contains("detailLookup = lookup"))
        assertTrue(detailPane.contains("onRetryDetails = { viewModel.retrySelectedItemDetails() }"))
        assertTrue(
            "the aggregate must still be gated by the selected key before the pane sees it",
            detailPane.contains("valueForSelectedItem(")
        )
    }

    @Test
    fun thePaneHasATerminalStateForEveryWayALookupEnds() {
        val pane = source("ui/detail/ItemDetailPane.kt")
        val gate = blockBetween(pane, "    val currentDetails = valueForSelectedItem(", "    val core = currentDetails.core")

        assertTrue(
            "a selection with no aggregate on screen must be told apart by how its lookup ended",
            gate.contains("when (detailPlaceholder(selectedItemKey, detailLookup))")
        )
        assertTrue(gate.contains("DetailPlaceholder.MISSING ->"))
        assertTrue(gate.contains("DetailPlaceholder.FAILED ->"))
        assertTrue(gate.contains("DetailPlaceholder.LOADING ->"))
        // The loading pane stays what it was; only the two terminal states are new.
        assertTrue(
            "the targeted loading state must stay for a selection that is still being queried",
            gate.contains("DetailPlaceholder.LOADING -> DetailLoadingPane(modifier = modifier)") &&
                pane.contains("R.string.reader_item_detail_loading_title")
        )
        assertTrue(
            "a selection that is gone must be said so, in both its title and its explanation",
            pane.contains("R.string.reader_item_detail_missing_title") &&
                pane.contains("R.string.reader_item_detail_missing_subtitle")
        )
        assertTrue(
            "a failed lookup must be said so, and offer to run again",
            pane.contains("R.string.reader_item_detail_failed_title") &&
                pane.contains("R.string.reader_item_detail_retry")
        )
        // One declaration, and one use for each terminal state.
        assertEquals(
            "only the two terminal states use the unavailable pane",
            3,
            Regex("DetailUnavailablePane\\(").findAll(pane).count()
        )
    }
}
