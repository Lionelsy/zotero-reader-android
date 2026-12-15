package io.github.lionelsy.zoteroreader.ui.pdf

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * JVM behaviour tests for the attachment-switch discard contract: the renderer lifecycle closes
 * the previous handle before opening another and closes a new handle that lost ownership, the
 * per-page render state and its render/prefetch jobs are keyed by renderer instance, page transfer
 * only applies to its target attachment, and the split-pane note-body controller is fresh per
 * attachment/note revision and reset on dispose.
 */
class PdfAttachmentSwitchDiscardContractTest {

    private class FakeRenderer(val name: String) {
        var closeCount = 0
        fun close() {
            closeCount++
        }
    }

    @Test
    fun attachmentSwitchOpensFreshRendererAndClosesThePreviousOne() {
        val events = mutableListOf<String>()
        val lifecycle = PdfDocumentRenderLifecycle<FakeRenderer> { renderer ->
            renderer.close()
            events += "close:${renderer.name}"
        }
        val first = FakeRenderer("first")
        runBlocking {
            lifecycle.openDocument(
                onLoading = { events += "loading" },
                open = {
                    events += "open"
                    Result.success(first)
                },
                probe = { events += "probe:${it.name}" },
                isActive = { true },
                onError = { fail("unexpected open failure: $it") },
                onReady = { events += "ready:${it.name}" }
            )
        }
        assertEquals(
            "Loading is published before the open and Ready only after probing",
            listOf("loading", "open", "probe:first", "ready:first"),
            events
        )
        assertSame(first, lifecycle.activeRenderer)

        events.clear()
        val second = FakeRenderer("second")
        runBlocking {
            lifecycle.openDocument(
                onLoading = { events += "loading" },
                open = {
                    events += "open"
                    Result.success(second)
                },
                probe = { events += "probe:${it.name}" },
                isActive = { true },
                onError = { fail("unexpected open failure: $it") },
                onReady = { events += "ready:${it.name}" }
            )
        }
        assertEquals("the previous renderer is closed on attachment switch", 1, first.closeCount)
        assertEquals(0, second.closeCount)
        assertEquals(
            "the old renderer is closed before the new open starts",
            listOf("close:first", "loading", "open", "probe:second", "ready:second"),
            events
        )
        assertSame(second, lifecycle.activeRenderer)

        lifecycle.closeIfCurrent(second)
        assertEquals("disposing the composition closes the active renderer", 1, second.closeCount)
        assertNull(lifecycle.activeRenderer)
        lifecycle.closeIfCurrent(second)
        assertEquals("an already closed renderer is not closed twice", 1, second.closeCount)
    }

    @Test
    fun aStaleOrCancelledOpenClosesItsFreshRenderer() {
        val events = mutableListOf<String>()
        val lifecycle = PdfDocumentRenderLifecycle<FakeRenderer> { renderer ->
            renderer.close()
            events += "close:${renderer.name}"
        }
        val stale = FakeRenderer("stale")
        runBlocking {
            lifecycle.openDocument(
                onLoading = { events += "loading" },
                open = { Result.success(stale) },
                probe = { fail("a stale open must not probe") },
                isActive = { false },
                onError = { fail("a stale open is not an error") },
                onReady = { fail("a stale open must not publish Ready") }
            )
        }
        assertEquals("an open that lost coroutine ownership closes the new renderer", 1, stale.closeCount)
        assertNull(lifecycle.activeRenderer)
        assertFalse(events.contains("ready"))

        val cancelled = FakeRenderer("cancelled")
        runBlocking {
            try {
                lifecycle.openDocument(
                    onLoading = {},
                    open = { Result.success(cancelled) },
                    probe = { throw CancellationException("cancelled while probing") },
                    isActive = { true },
                    onError = { fail("cancellation is not an error callback") },
                    onReady = { fail("a cancelled open must not publish Ready") }
                )
                fail("the cancellation must be rethrown")
            } catch (_: CancellationException) {
                // expected
            }
        }
        assertEquals("a cancelled probe closes the new renderer", 1, cancelled.closeCount)
        assertNull(lifecycle.activeRenderer)

        var reported: Throwable? = null
        val failure = IllegalStateException("cannot parse")
        runBlocking {
            lifecycle.openDocument(
                onLoading = {},
                open = { Result.failure<FakeRenderer>(failure) },
                probe = { fail("a failed open must not probe") },
                isActive = { true },
                onError = { reported = it },
                onReady = { fail("a failed open must not publish Ready") }
            )
        }
        assertSame(failure, reported)
        assertNull(lifecycle.activeRenderer)
    }

    @Test
    fun pageBitmapStateAndRenderEffectAreKeyedByRenderer() {
        val session = PdfPageRenderSession<FakeRenderer, String>()
        val rendererA = FakeRenderer("A")
        val rendererB = FakeRenderer("B")

        session.bind(rendererA, pageIndex = 0, aspectRatio = 1.5f, bitmap = "bitmap-A")
        session.update(rendererA, pageIndex = 0) {
            it.copy(
                aspectRatio = 1.4f,
                bitmap = "bitmap-A-updated",
                renderFailed = true,
                retryNonce = 3
            )
        }
        assertEquals(1.4f, session.state.value.aspectRatio)
        assertEquals("bitmap-A-updated", session.state.value.bitmap)
        assertTrue(session.state.value.renderFailed)
        assertEquals(3, session.state.value.retryNonce)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val renderJobA = scope.launch { awaitCancellation() }
        val prefetchJobA = scope.launch { awaitCancellation() }
        session.attachRenderJob(rendererA, pageIndex = 0, job = renderJobA)
        session.attachPrefetchJob(rendererA, pageIndex = 0, job = prefetchJobA)

        val switched = session.bind(rendererB, pageIndex = 0, aspectRatio = 2.0f, bitmap = "bitmap-B")
        assertEquals("a new renderer starts from its own aspect ratio", 2.0f, switched.aspectRatio)
        assertEquals("a new renderer starts from its own bitmap", "bitmap-B", switched.bitmap)
        assertFalse("the old failure marker does not survive", switched.renderFailed)
        assertEquals("the old retry counter does not survive", 0, switched.retryNonce)
        assertTrue("the old attachment's render job is cancelled", renderJobA.isCancelled)
        assertTrue("the old attachment's prefetch job is cancelled", prefetchJobA.isCancelled)

        session.update(rendererA, pageIndex = 0) { it.copy(bitmap = "stale-A") }
        assertEquals("a late old-renderer update is ignored", "bitmap-B", session.state.value.bitmap)

        val sameKey = session.bind(rendererB, pageIndex = 0, aspectRatio = 0f, bitmap = null)
        assertEquals("re-binding the same renderer/page keeps the state", "bitmap-B", sameKey.bitmap)
        assertSame(session.state.value, sameKey)

        session.retry(rendererB, pageIndex = 0)
        assertEquals(1, session.state.value.retryNonce)
        session.release()
        scope.cancel()
    }

    @Test
    fun pageTransferIsAppliedOnlyToTheTargetAttachment() {
        val transfer = PageTransferState(
            targetAttachmentKey = "TARGET",
            sourcePageIndex = 12,
            sourceTotalPages = 40
        )
        assertNull(
            "a transfer recorded for another attachment must not be applied",
            consumePageTransferForAttachment(transfer, currentAttachmentKey = "OTHER")
        )
        assertSame(
            transfer,
            consumePageTransferForAttachment(transfer, currentAttachmentKey = "TARGET")
        )
        assertNull(consumePageTransferForAttachment(null, currentAttachmentKey = "TARGET"))

        val switchUi = PdfAttachmentSwitchUiState()
        switchUi.requestSwitch("TARGET")
        switchUi.onSwitchProgress("SOURCE")
        assertEquals("TARGET", switchUi.pendingSwitchKey)
        assertEquals("SOURCE", switchUi.progressShownForKey)

        switchUi.onActiveAttachmentChanged()
        assertNull("changing the active attachment clears the pending switch", switchUi.pendingSwitchKey)
        assertNull("changing the active attachment clears the shown progress", switchUi.progressShownForKey)

        switchUi.requestSwitch("FAILED")
        switchUi.onFailedSwitch(setOf("FAILED"))
        assertNull("a failed switch clears its pending target", switchUi.pendingSwitchKey)

        switchUi.requestSwitch("LATER")
        switchUi.onSwitchProgress("LATER")
        switchUi.onSwitchProgress(shownKey = null, clearMatchingPending = true)
        assertNull("a disappearing progress overlay clears its matching pending target", switchUi.pendingSwitchKey)
        assertNull(switchUi.progressShownForKey)

        switchUi.requestSwitch("SLOW")
        switchUi.expirePending("OTHER")
        assertEquals("an unrelated timeout does not clear the pending target", "SLOW", switchUi.pendingSwitchKey)
        switchUi.expirePending("SLOW")
        assertNull(switchUi.pendingSwitchKey)
    }

    @Test
    fun noteBodyControllerIsFreshPerAttachmentAndResetOnDispose() {
        val factoryCalls = mutableListOf<Triple<String, String?, String?>>()
        val session = PdfSplitNoteBodySession<String> { attachmentKey, noteKey, dateModified ->
            factoryCalls += Triple(attachmentKey, noteKey, dateModified)
            PdfSplitNoteBodyController<String> { key -> "body:$attachmentKey:$noteKey:$key@$dateModified" }
        }

        val first = session.controllerFor("ATT_A", "NOTE_1", "v1")
        runBlocking {
            first.select("NOTE_1")
            first.expand("NOTE_1")
        }
        assertEquals("body:ATT_A:NOTE_1:NOTE_1@v1", first.state.value.body)
        assertSame(
            "the same attachment/note/revision reuses its controller",
            first,
            session.controllerFor("ATT_A", "NOTE_1", "v1")
        )
        assertEquals(1, factoryCalls.size)

        val second = session.controllerFor("ATT_B", "NOTE_1", "v1")
        assertNotSame("another attachment gets a fresh controller", first, second)
        assertNull("the old attachment's body is released", first.state.value.body)
        assertNull(first.state.value.noteKey)
        assertNull("the new attachment starts with no body", second.state.value.body)
        assertEquals("ATT_B", factoryCalls.last().first)

        runBlocking {
            second.select("NOTE_1")
            second.expand("NOTE_1")
        }
        val third = session.controllerFor("ATT_B", "NOTE_2", "v1")
        assertNotSame("another note gets a fresh controller", second, third)
        assertNull("the previous note's body is released", second.state.value.body)
        assertEquals("NOTE_2", factoryCalls.last().second)

        runBlocking {
            third.select("NOTE_2")
            third.expand("NOTE_2")
        }
        val fourth = session.controllerFor("ATT_B", "NOTE_2", "v2")
        assertNotSame("a note revision gets a fresh controller", third, fourth)
        assertNull("the previous revision's body is released", third.state.value.body)
        assertEquals("v2", factoryCalls.last().third)

        runBlocking {
            fourth.select("NOTE_2")
            fourth.expand("NOTE_2")
        }
        assertEquals("body:ATT_B:NOTE_2:NOTE_2@v2", fourth.state.value.body)
        session.dispose()
        assertNull("disposing the split pane releases the only loaded body", fourth.state.value.body)
        assertNull(fourth.state.value.noteKey)
        val afterDispose = session.controllerFor("ATT_B", "NOTE_2", "v2")
        assertNotSame("a disposed session creates a fresh controller", fourth, afterDispose)
        assertNull(afterDispose.state.value.body)
    }
}
