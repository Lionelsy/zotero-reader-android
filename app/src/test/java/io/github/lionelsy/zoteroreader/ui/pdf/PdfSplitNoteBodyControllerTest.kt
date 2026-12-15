package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Read-count regression tests for the PDF split pane's on-demand note body loading.
 *
 * A 75-note paper is the contract's worst case: browsing its summaries must issue zero
 * `loadNoteSafely` calls, expanding one note must read exactly that note's body, and collapse /
 * attachment switch (`reset`) must drop the body again.
 */
class PdfSplitNoteBodyControllerTest {

    private class CountingNoteLoader {
        var calls = 0
        val readKeys = mutableListOf<String>()

        suspend fun load(noteKey: String): NoteEntity? {
            calls++
            readKeys += noteKey
            return NoteEntity(
                key = noteKey,
                parentItemKey = "ITEM_75_NOTES",
                title = "Note $noteKey",
                htmlContent = "<p>body of $noteKey</p>",
                plainText = "body of $noteKey",
                dateModified = "2026-01-01T00:00:00Z"
            )
        }
    }

    private fun seventyFiveNotes(): List<String> = (1..75).map { "NOTE_$it" }

    private fun sessionFor(
        itemKey: String,
        filePath: String = "/tmp/$itemKey.pdf"
    ) = PdfDocumentSession(
        itemKey = itemKey,
        itemTitle = "Paper $itemKey",
        activeAttachment = AttachmentEntity(
            key = "ATT_$itemKey",
            parentItemKey = itemKey,
            contentType = "application/pdf"
        ),
        filePath = filePath
    )

    @Test
    fun browsingSeventyFiveSummariesReadsZeroBodies() {
        val loader = CountingNoteLoader()
        val controller = PdfSplitNoteBodyController<NoteEntity> { key -> loader.load(key) }

        seventyFiveNotes().forEach { controller.select(it) }

        assertEquals("summary browsing must not read any body", 0, loader.calls)
        assertEquals(emptyList<String>(), loader.readKeys)
        assertNull(controller.state.value.body)
        assertEquals("NOTE_75", controller.state.value.noteKey)
        assertFalse(controller.state.value.isLoading)
    }

    @Test
    fun expandingOneOfSeventyFiveReadsOnlyThatTargetBody() {
        val loader = CountingNoteLoader()
        val controller = PdfSplitNoteBodyController<NoteEntity> { key -> loader.load(key) }
        seventyFiveNotes().forEach { controller.select(it) }
        // The user picks the target chip in the split pane before pressing 展开正文.
        controller.select("NOTE_42")

        runBlocking { controller.expand("NOTE_42") }

        assertEquals(1, loader.calls)
        assertEquals(listOf("NOTE_42"), loader.readKeys)
        assertEquals("NOTE_42", controller.state.value.body?.key)
        assertEquals("<p>body of NOTE_42</p>", controller.state.value.body?.htmlContent)
    }

    @Test
    fun repeatedExpandOfLoadedNoteDoesNotReadAgain() {
        val loader = CountingNoteLoader()
        val controller = PdfSplitNoteBodyController<NoteEntity> { key -> loader.load(key) }

        runBlocking {
            controller.expand("NOTE_5")
            controller.expand("NOTE_5")
        }

        assertEquals(1, loader.calls)
        assertEquals(listOf("NOTE_5"), loader.readKeys)
    }

    @Test
    fun collapseDropsBodyAndReexpandReadsOnlyTheSameNoteAgain() {
        val loader = CountingNoteLoader()
        val controller = PdfSplitNoteBodyController<NoteEntity> { key -> loader.load(key) }

        runBlocking {
            controller.expand("NOTE_7")
            controller.collapse()
            assertNull("collapse must release the full body", controller.state.value.body)
            controller.expand("NOTE_7")
        }

        assertEquals(2, loader.calls)
        assertEquals(listOf("NOTE_7", "NOTE_7"), loader.readKeys)
    }

    @Test
    fun selectingAnotherNoteDropsPreviousBodyWithoutReadingTheNewOne() {
        val loader = CountingNoteLoader()
        val controller = PdfSplitNoteBodyController<NoteEntity> { key -> loader.load(key) }

        runBlocking { controller.expand("NOTE_1") }
        controller.select("NOTE_2")

        assertEquals("selecting a summary is not an expand", 1, loader.calls)
        assertNull(controller.state.value.body)
        assertEquals("NOTE_2", controller.state.value.noteKey)

        runBlocking { controller.expand("NOTE_2") }
        assertEquals(2, loader.calls)
        assertEquals(listOf("NOTE_1", "NOTE_2"), loader.readKeys)
    }

    @Test
    fun resetOnAttachmentSwitchDropsBodyAndKeepsNoKey() {
        val loader = CountingNoteLoader()
        val controller = PdfSplitNoteBodyController<NoteEntity> { key -> loader.load(key) }

        runBlocking { controller.expand("NOTE_3") }
        controller.reset()

        assertEquals(1, loader.calls)
        assertNull(controller.state.value.noteKey)
        assertNull(controller.state.value.body)
        assertFalse(controller.state.value.isLoading)
    }

    /**
     * Closing the split pane while the user was only browsing the 75 summaries must not start a
     * body read as a side effect of the close (reset). If a regression made select/reset eager,
     * `calls` would no longer be 0.
     */
    @Test
    fun closingSplitPaneAfterBrowsingSeventyFiveSummariesReadsZeroBodies() {
        val loader = CountingNoteLoader()
        val controller = PdfSplitNoteBodyController<NoteEntity> { key -> loader.load(key) }

        seventyFiveNotes().forEach { controller.select(it) }
        // 关闭分屏（或离开阅读器）：只释放状态，绝不读取正文。
        controller.reset()

        assertEquals("summary browsing + close must not read any body", 0, loader.calls)
        assertEquals(emptyList<String>(), loader.readKeys)
        assertNull(controller.state.value.noteKey)
        assertNull(controller.state.value.body)
        assertFalse(controller.state.value.isLoading)
    }

    /**
     * Closing the pane after expanding the target drops the one loaded body and must not queue
     * reads for any of the other 74 notes.
     */
    @Test
    fun closingSplitPaneAfterExpandingDropsBodyWithoutReadingOtherNotes() {
        val loader = CountingNoteLoader()
        val controller = PdfSplitNoteBodyController<NoteEntity> { key -> loader.load(key) }
        seventyFiveNotes().forEach { controller.select(it) }
        controller.select("NOTE_42")

        runBlocking { controller.expand("NOTE_42") }
        controller.reset()

        assertEquals("only the explicitly expanded target may be read", 1, loader.calls)
        assertEquals(listOf("NOTE_42"), loader.readKeys)
        assertNull("closing the split pane must release the body", controller.state.value.body)
        assertNull(controller.state.value.noteKey)
        assertFalse(controller.state.value.isLoading)
    }

    /**
     * Attachment switch = reset while the previous note's body read is still in flight. The late
     * result must be discarded; if `reset` stopped bumping the generation the old body would
     * surface under the previous note key.
     */
    @Test
    fun resetWhileReadInFlightDiscardsLateBodyAfterAttachmentSwitch() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val controller = PdfSplitNoteBodyController<String> { key ->
            calls++
            started.complete(Unit)
            gate.await()
            "body-$key"
        }

        controller.select("NOTE_OLD")
        val slowRead = launch { controller.expand("NOTE_OLD") }
        started.await()
        assertTrue(controller.state.value.isLoading)
        assertEquals("NOTE_OLD", controller.state.value.noteKey)

        controller.reset() // switch attachment / close split pane
        gate.complete(Unit)
        slowRead.join()

        assertEquals(1, calls)
        assertNull("late body from the previous attachment must be discarded", controller.state.value.body)
        assertNull(controller.state.value.noteKey)
        assertFalse(controller.state.value.isLoading)
    }

    /**
     * Original <-> bilingual attachment switches keep the same parent item, so the note keys do
     * not change. Even then the previous attachment's in-flight body read must lose to the body
     * the user expanded after the switch; a noteKey-only guard would let the old body win.
     */
    @Test
    fun attachmentSwitchWithSameNoteKeyDiscardsTheOldInFlightBody() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var calls = 0
        val controller = PdfSplitNoteBodyController<String> { _ ->
            calls++
            if (calls == 1) {
                firstStarted.complete(Unit)
                releaseFirst.await()
                "old-body"
            } else {
                "new-body"
            }
        }

        controller.select("NOTE_SHARED")
        val oldRead = launch { controller.expand("NOTE_SHARED") }
        firstStarted.await()

        controller.reset() // attachment switched; the item's notes keep the same key
        controller.select("NOTE_SHARED")
        controller.expand("NOTE_SHARED")
        assertEquals("new-body", controller.state.value.body)

        releaseFirst.complete(Unit)
        oldRead.join()

        assertEquals(2, calls)
        assertEquals("NOTE_SHARED", controller.state.value.noteKey)
        assertEquals(
            "the old attachment's late body must not replace the new body even for the same note key",
            "new-body",
            controller.state.value.body
        )
    }

    /**
     * After switching attachments the new target note is expanded while the old read is still
     * blocked. The old read completing last must not overwrite the new note's body.
     */
    @Test
    fun switchingAttachmentThenExpandingNewTargetKeepsOnlyNewBody() = runBlocking {
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val readKeys = mutableListOf<String>()
        val controller = PdfSplitNoteBodyController<String> { key ->
            readKeys += key
            if (key == "NOTE_OLD") {
                oldStarted.complete(Unit)
                releaseOld.await()
                "body-NOTE_OLD"
            } else {
                "body-$key"
            }
        }

        controller.select("NOTE_OLD")
        val oldRead = launch { controller.expand("NOTE_OLD") }
        oldStarted.await()

        controller.reset() // attachment switched
        controller.select("NOTE_NEW")
        controller.expand("NOTE_NEW")
        assertEquals("body-NOTE_NEW", controller.state.value.body)

        // The previous attachment's read finishes only now.
        releaseOld.complete(Unit)
        oldRead.join()

        assertEquals(listOf("NOTE_OLD", "NOTE_NEW"), readKeys)
        assertEquals("NOTE_NEW", controller.state.value.noteKey)
        assertEquals(
            "the old attachment's late body must not replace the new note",
            "body-NOTE_NEW",
            controller.state.value.body
        )
        assertFalse(controller.state.value.isLoading)
    }

    /**
     * The PDF note projection drives only [observeSummaries], emits summary rows with no body
     * read at all, cancels the previous item's flow when the session switches item, and turns a
     * failed summary query into an empty list with the error reported. The callback seam has no
     * body-loading entry point, so browsing 75 summaries reads zero bodies by construction.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun activePdfNoteSummariesStaySummaryOnlyAndCancelThePreviousItemFlow() = runTest {
        val session = MutableStateFlow<PdfDocumentSession?>(sessionFor("ITEM_A"))
        val observedItems = mutableListOf<String>()
        val cancelledItems = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        val rowA = NoteSummaryRow(
            key = "NOTE_A",
            parentItemKey = "ITEM_A",
            title = "A",
            previewText = "preview A"
        )
        val rowB = NoteSummaryRow(
            key = "NOTE_B",
            parentItemKey = "ITEM_B",
            title = "B",
            previewText = "preview B"
        )
        val summaries = pdfNoteSummariesFlow(
            pdfSession = session,
            observeSummaries = { itemKey ->
                observedItems += itemKey
                flow {
                    try {
                        emit(listOf(if (itemKey == "ITEM_A") rowA else rowB))
                        awaitCancellation()
                    } finally {
                        cancelledItems += itemKey
                    }
                }
            },
            onError = { errors += it }
        )
        val emissions = mutableListOf<List<NoteSummaryRow>>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            summaries.collect { emissions += it }
        }
        advanceUntilIdle()
        assertEquals(listOf("ITEM_A"), observedItems)
        assertEquals(listOf(listOf(rowA)), emissions)

        session.value = sessionFor("ITEM_B")
        advanceUntilIdle()
        assertEquals(listOf("ITEM_A", "ITEM_B"), observedItems)
        assertEquals("switching item cancels the previous item's flow", listOf("ITEM_A"), cancelledItems)
        assertEquals(listOf(rowB), emissions.last())

        session.value = sessionFor("ITEM_B", filePath = "/tmp/other-copy.pdf")
        advanceUntilIdle()
        assertEquals(
            "a session re-emission for the same item does not re-subscribe",
            listOf("ITEM_A", "ITEM_B"),
            observedItems
        )

        session.value = null
        advanceUntilIdle()
        assertEquals(emptyList<NoteSummaryRow>(), emissions.last())
        assertEquals("no summary observer runs without a session item", listOf("ITEM_A", "ITEM_B"), observedItems)
        assertTrue(errors.isEmpty())
        job.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun activePdfNoteSummariesFallBackToEmptyWhenTheSummaryQueryFails() = runTest {
        val failure = IllegalStateException("summary query failed")
        val errors = mutableListOf<Throwable>()
        val summaries = pdfNoteSummariesFlow(
            pdfSession = MutableStateFlow<PdfDocumentSession?>(sessionFor("ITEM_FAIL")),
            observeSummaries = { flow<List<NoteSummaryRow>> { throw failure } },
            onError = { errors += it }
        )
        val emissions = mutableListOf<List<NoteSummaryRow>>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            summaries.collect { emissions += it }
        }
        advanceUntilIdle()
        assertEquals(listOf(emptyList<NoteSummaryRow>()), emissions)
        assertEquals(listOf(failure), errors)
        job.cancel()
    }

    @Test
    fun lateReadForPreviousSelectionIsDiscarded() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val controller = PdfSplitNoteBodyController<String> { key ->
            calls++
            if (key == "NOTE_A") {
                started.complete(Unit)
                gate.await()
            }
            "body-$key"
        }

        controller.select("NOTE_A")
        val slowRead = launch { controller.expand("NOTE_A") }

        started.await()
        controller.select("NOTE_B")
        gate.complete(Unit)
        slowRead.join()

        assertEquals(1, calls)
        assertEquals("NOTE_B", controller.state.value.noteKey)
        assertNull("a late result for NOTE_A must not surface under NOTE_B", controller.state.value.body)
        assertFalse(controller.state.value.isLoading)
    }
}
