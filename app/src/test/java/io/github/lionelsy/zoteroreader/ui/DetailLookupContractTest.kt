package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Behaviour tests for the detail pane of a selection whose lookup has ended
 * (quality backlog `detail-settings-3`).
 *
 * The bug: `selectedItemDetails` held `null` for three different situations — the aggregate of the
 * newly selected key is still being queried, the query answered "no such active item" (deleted,
 * moved to the trash), and the query threw — and the pane rendered the endless
 * "正在加载所选文献…" for all three.
 *
 * The production seams exercised here are:
 * - [SelectedDetailLookupController], which drives loading, missing, failed and retry for the
 *   selected key;
 * - [detailPaneHostState], which gates the aggregate by key and forwards the lookup and retry
 *   action to the pane.
 *
 * The terminal pane states themselves are checked on a real Compose render in
 * `DetailTouchTargetUiTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DetailLookupContractTest {

    private data class Row(val key: String)

    private fun core(key: String): ItemCoreDetails = ItemCoreDetails(
        item = ItemEntity(key = key, itemType = "journalArticle", title = "Paper $key"),
        attachments = emptyList(),
        tags = emptyList(),
        collections = emptyList()
    )

    @Test
    fun theViewModelExposesHowTheLookupEnded_andCanRunItAgain() = runTest {
        val keys = MutableStateFlow<String?>("ITEM-A")
        val coreA = MutableSharedFlow<Row?>()
        var bAttempts = 0
        val controller = SelectedDetailLookupController<Row, List<String>>(
            selectedItemKey = keys,
            core = { key ->
                if (key == "ITEM-A") {
                    coreA
                } else {
                    bAttempts += 1
                    if (bAttempts == 1) {
                        flow<Row?> { throw IllegalStateException("first attempt failed") }
                    } else {
                        flowOf<Row?>(Row(key))
                    }
                }
            },
            notes = { flowOf(emptyList<String>()) },
            emptyNotes = { emptyList() },
            onCoreFailure = {},
            onNotesFailure = {},
            onLookupFailure = {}
        )
        val seen = mutableListOf<DetailLookup<Row, List<String>>>()
        backgroundScope.launch {
            controller.lookupFlow().collect { seen += it }
        }
        runCurrent()

        assertEquals("a selected key is loading before the query answers", listOf(DetailLookup.Loading("ITEM-A")), seen)

        coreA.emit(null)
        runCurrent()
        assertEquals(
            "an answered-null core is missing, not an endless loading state",
            DetailLookup.Missing("ITEM-A"),
            seen.last()
        )

        keys.value = "ITEM-B"
        runCurrent()
        assertEquals(
            "a throwing query ends as failed for this key",
            listOf(DetailLookup.Loading("ITEM-B"), DetailLookup.Failed("ITEM-B")),
            seen.takeLast(2)
        )

        controller.retry()
        runCurrent()
        assertEquals(
            "retry runs the same key again and can reach Ready",
            listOf(
                DetailLookup.Loading("ITEM-B"),
                DetailLookup.Ready("ITEM-B", Row("ITEM-B"), emptyList<String>())
            ),
            seen.takeLast(2)
        )
    }

    @Test
    fun theHostHandsTheLookupAndARetryToThePane() {
        val coreA = core("ITEM_A")
        val coreB = core("ITEM_B")
        val notesB = listOf(NoteSummaryRow(key = "NOTE_B", parentItemKey = "ITEM_B", title = "Note B"))
        val readyA = DetailLookup.Ready("ITEM_A", coreA, emptyList<NoteSummaryRow>())
        val readyB = DetailLookup.Ready("ITEM_B", coreB, notesB)

        var retries = 0
        val staleHost = detailPaneHostState(
            selectedItemKey = "ITEM_B",
            lookup = readyA,
            onRetryDetails = { retries++ }
        )
        assertNull("the previous aggregate must not be handed to the pane for the new key", staleHost.details)
        assertEquals(readyA, staleHost.lookup)
        assertEquals(
            "a lookup for the previous key still reads as Loading for the new selection",
            DetailPaneState.Loading,
            detailPaneState(
                selectedItemKey = "ITEM_B",
                detailsKey = staleHost.details?.core?.item?.key,
                details = staleHost.details,
                lookup = staleHost.lookup
            )
        )

        val currentHost = detailPaneHostState(
            selectedItemKey = "ITEM_B",
            lookup = readyB,
            onRetryDetails = { retries++ }
        )
        val detailsB = currentHost.details
        assertNotNull(detailsB)
        assertEquals(coreB, detailsB?.core)
        assertEquals(notesB, detailsB?.noteSummaries)
        assertEquals(readyB, currentHost.lookup)
        assertEquals(
            DetailPaneState.Loaded(detailsB),
            detailPaneState(
                selectedItemKey = "ITEM_B",
                detailsKey = detailsB?.core?.item?.key,
                details = detailsB,
                lookup = currentHost.lookup
            )
        )

        val loading = DetailLookup.Loading("ITEM_B")
        val loadingHost = detailPaneHostState("ITEM_B", loading) { retries++ }
        assertNull(loadingHost.details)
        assertEquals(loading, loadingHost.lookup)
        assertEquals(
            DetailPaneState.Loading,
            detailPaneState("ITEM_B", null, null, loadingHost.lookup)
        )

        val missing = DetailLookup.Missing("ITEM_B")
        val missingHost = detailPaneHostState("ITEM_B", missing) { retries++ }
        assertNull(missingHost.details)
        assertEquals(missing, missingHost.lookup)
        assertEquals(
            DetailPaneState.Missing,
            detailPaneState("ITEM_B", null, null, missingHost.lookup)
        )

        val failed = DetailLookup.Failed("ITEM_B")
        val failedHost = detailPaneHostState("ITEM_B", failed) { retries++ }
        assertNull(failedHost.details)
        assertEquals(failed, failedHost.lookup)
        assertEquals(
            DetailPaneState.Failed,
            detailPaneState("ITEM_B", null, null, failedHost.lookup)
        )

        assertEquals("no retry action was triggered yet", 0, retries)
        currentHost.onRetryDetails()
        assertEquals("the pane's retry action reaches the injected retry", 1, retries)
    }
}
