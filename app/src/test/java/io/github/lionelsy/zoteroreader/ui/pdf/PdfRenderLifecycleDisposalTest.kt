package io.github.lionelsy.zoteroreader.ui.pdf

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * JVM behaviour tests for the P2-19 renderer disposal contract of [PdfDocumentRenderLifecycle]:
 * disposing the lifecycle closes whichever renderer it currently holds even when the caller
 * captured `null` or a stale renderer (the old `DisposableEffect(activeRenderer, context)`
 * timing), is idempotent, and turns every later or in-flight open into a closed, unpublished
 * attempt. `closeActive()` closes the current renderer without disposing the lifecycle, and the
 * existing normal switch/retry/`closeIfCurrent` semantics stay untouched.
 *
 * The Compose `DisposableEffect(renderLifecycle)` wiring itself is a thin call site that no JVM
 * test can drive (no Compose runtime here); these tests pin the lifecycle seam it calls.
 */
class PdfRenderLifecycleDisposalTest {

    private class FakeRenderer(val name: String) {
        var closeCount = 0
        fun close() {
            closeCount++
        }
    }

    private class Fixture {
        val events = mutableListOf<String>()
        val closed = mutableListOf<FakeRenderer>()
        val lifecycle = PdfDocumentRenderLifecycle<FakeRenderer> { renderer ->
            renderer.close()
            closed += renderer
            events += "close:${renderer.name}"
        }

        /** Opens [renderer] through the real lifecycle and records its callbacks in [events]. */
        fun openReady(renderer: FakeRenderer) {
            runBlocking {
                lifecycle.openDocument(
                    onLoading = { events += "loading" },
                    open = {
                        events += "open"
                        Result.success(renderer)
                    },
                    probe = { events += "probe:${it.name}" },
                    isActive = { true },
                    onError = { fail("unexpected open failure: $it") },
                    onReady = { events += "ready:${it.name}" }
                )
            }
        }
    }

    @Test
    fun disposeClosesTheActiveRendererEvenWhenTheEffectCapturedNull() {
        val fixture = Fixture()
        val r1 = FakeRenderer("r1")
        fixture.openReady(r1)

        assertSame(r1, fixture.lifecycle.activeRenderer)
        assertEquals(1, fixture.events.count { it == "ready:r1" })
        assertEquals(0, r1.closeCount)

        // The old DisposableEffect(activeRenderer, context) captured null while the document was
        // still Loading; its onDispose calls closeIfCurrent(null), which closes nothing even
        // though the lifecycle published a renderer between that capture and the next frame.
        fixture.lifecycle.closeIfCurrent(null)
        assertEquals(0, r1.closeCount)
        assertSame(r1, fixture.lifecycle.activeRenderer)

        fixture.lifecycle.dispose()

        assertEquals("dispose closes the renderer the lifecycle holds, not the captured null", 1, r1.closeCount)
        assertEquals(listOf(r1), fixture.closed)
        assertNull(fixture.lifecycle.activeRenderer)
        assertEquals("dispose must not publish Ready again", 1, fixture.events.count { it == "ready:r1" })
    }

    @Test
    fun disposeIsIdempotentAndNeverClosesTwice() {
        val fixture = Fixture()
        val r1 = FakeRenderer("r1")
        fixture.openReady(r1)

        fixture.lifecycle.dispose()
        fixture.lifecycle.dispose()
        fixture.lifecycle.closeActive()
        fixture.lifecycle.closeIfCurrent(r1)
        fixture.lifecycle.dispose()

        assertEquals(1, r1.closeCount)
        assertEquals(listOf(r1), fixture.closed)
        assertNull(fixture.lifecycle.activeRenderer)
    }

    @Test
    fun closeActiveClosesTheCurrentRendererAndLeavesTheLifecycleUsable() {
        val fixture = Fixture()
        val r1 = FakeRenderer("r1")
        fixture.openReady(r1)

        fixture.lifecycle.closeActive()
        assertEquals(1, r1.closeCount)
        assertEquals(listOf(r1), fixture.closed)
        assertNull(fixture.lifecycle.activeRenderer)

        // closeActive does not dispose the lifecycle: an open already suspended in open() is not
        // intercepted, publishes Ready afterwards, and is not closed by the earlier call.
        val pending = FakeRenderer("pending")
        val gate = CompletableDeferred<Unit>()
        var pendingReady = false
        runBlocking {
            val job = launch(Dispatchers.Unconfined) {
                fixture.lifecycle.openDocument(
                    onLoading = {},
                    open = {
                        gate.await()
                        Result.success(pending)
                    },
                    probe = {},
                    isActive = { true },
                    onError = { fail("unexpected open failure: $it") },
                    onReady = { pendingReady = true }
                )
            }
            fixture.lifecycle.closeActive()
            assertEquals(0, pending.closeCount)
            gate.complete(Unit)
            job.join()
        }
        assertTrue("closeActive must not intercept an in-flight open", pendingReady)
        assertSame(pending, fixture.lifecycle.activeRenderer)
        assertEquals(0, pending.closeCount)

        val r2 = FakeRenderer("r2")
        fixture.openReady(r2)
        assertSame(r2, fixture.lifecycle.activeRenderer)
        assertEquals(0, r2.closeCount)
        assertEquals(1, fixture.events.count { it == "ready:r2" })

        fixture.lifecycle.dispose()
        assertEquals(1, r2.closeCount)
    }

    @Test
    fun disposeDuringOpenClosesTheLateRendererAndNeverPublishesReady() {
        val fixture = Fixture()
        val r1 = FakeRenderer("late")
        val gate = CompletableDeferred<Result<FakeRenderer>>()
        var ready = false
        var probedRenderer: FakeRenderer? = null
        runBlocking {
            val job = launch(Dispatchers.Unconfined) {
                fixture.lifecycle.openDocument(
                    onLoading = {},
                    open = { gate.await() },
                    probe = { probedRenderer = it },
                    isActive = { true },
                    onError = { fail("a disposed lifecycle must not report an error") },
                    onReady = { ready = true }
                )
            }
            fixture.lifecycle.dispose()
            gate.complete(Result.success(r1))
            job.join()
        }

        assertNull("a disposed lifecycle must not probe the late renderer", probedRenderer)
        assertEquals("a renderer arriving after dispose is closed exactly once", 1, r1.closeCount)
        assertEquals(listOf(r1), fixture.closed)
        assertFalse("a late open must never publish Ready", ready)
        assertNull(fixture.lifecycle.activeRenderer)
    }

    @Test
    fun disposeDuringProbeClosesTheOpenedRendererAndNeverPublishesReady() {
        val fixture = Fixture()
        val r1 = FakeRenderer("probed")
        val gate = CompletableDeferred<Unit>()
        var ready = false
        var onErrorCalled = false
        runBlocking {
            val job = launch(Dispatchers.Unconfined) {
                fixture.lifecycle.openDocument(
                    onLoading = {},
                    open = { Result.success(r1) },
                    probe = { gate.await() },
                    isActive = { true },
                    onError = { onErrorCalled = true },
                    onReady = { ready = true }
                )
            }
            fixture.lifecycle.dispose()
            gate.complete(Unit)
            job.join()
        }

        assertEquals("the opened renderer is closed after the probe returns", 1, r1.closeCount)
        assertEquals(listOf(r1), fixture.closed)
        assertFalse("a disposed lifecycle must not publish Ready after probing", ready)
        assertFalse(onErrorCalled)
        assertNull(fixture.lifecycle.activeRenderer)
    }

    @Test
    fun disposeDuringFailedOpenSuppressesTheErrorCallback() {
        val fixture = Fixture()
        val gate = CompletableDeferred<Result<FakeRenderer>>()
        var onErrorCalled = false
        runBlocking {
            val job = launch(Dispatchers.Unconfined) {
                fixture.lifecycle.openDocument(
                    onLoading = {},
                    open = { gate.await() },
                    probe = { fail("a failed open must not probe") },
                    isActive = { true },
                    onError = { onErrorCalled = true },
                    onReady = { fail("a failed open must not publish Ready") }
                )
            }
            fixture.lifecycle.dispose()
            gate.complete(Result.failure<FakeRenderer>(IllegalStateException("x")))
            job.join()
        }

        assertFalse("a disposed lifecycle must suppress the error callback", onErrorCalled)
        assertTrue("a failed open creates no renderer to close", fixture.closed.isEmpty())
        assertNull(fixture.lifecycle.activeRenderer)
    }

    @Test
    fun disposeBeforeOpenSkipsEveryCallback() {
        val fixture = Fixture()
        val r1 = FakeRenderer("never-opened")
        fixture.lifecycle.dispose()
        val events = fixture.events
        runBlocking {
            fixture.lifecycle.openDocument(
                onLoading = { events += "loading" },
                open = {
                    events += "open"
                    Result.success(r1)
                },
                probe = { events += "probe" },
                isActive = { true },
                onError = { events += "error" },
                onReady = { events += "ready" }
            )
        }

        assertTrue("a disposed lifecycle must skip every callback", events.isEmpty())
        assertEquals(0, r1.closeCount)
        assertNull(fixture.lifecycle.activeRenderer)
    }

    @Test
    fun normalSwitchAndRetryStillCloseTheOldRendererAndOldDisposeIsANoOp() {
        val fixture = Fixture()
        val r1 = FakeRenderer("r1")
        fixture.openReady(r1)
        fixture.events.clear()

        val r2 = FakeRenderer("r2")
        fixture.openReady(r2)
        assertEquals(
            "switching closes the old renderer before publishing Loading for the new one",
            listOf("close:r1", "loading", "open", "probe:r2", "ready:r2"),
            fixture.events
        )
        assertEquals(1, r1.closeCount)
        assertEquals(0, r2.closeCount)
        assertSame(r2, fixture.lifecycle.activeRenderer)

        // The old effect's captured renderer is no longer current: closeIfCurrent must not close r2.
        fixture.lifecycle.closeIfCurrent(r1)
        assertEquals(0, r2.closeCount)
        assertSame(r2, fixture.lifecycle.activeRenderer)
        assertEquals(
            listOf("close:r1", "loading", "open", "probe:r2", "ready:r2"),
            fixture.events
        )

        fixture.lifecycle.dispose()
        assertEquals(1, r2.closeCount)
        fixture.lifecycle.closeIfCurrent(r2)
        assertEquals("an already closed renderer is not closed twice", 1, r2.closeCount)
    }

    @Test
    fun disposeDuringCancelledProbeClosesOnceAndRethrows() {
        val fixture = Fixture()
        val r1 = FakeRenderer("cancelled-probe")
        val gate = CompletableDeferred<Unit>()
        val cancellation = CancellationException("cancelled while probing")
        var ready = false
        var onErrorCalled = false
        var returnedNormally = false
        var rethrown: CancellationException? = null
        runBlocking {
            val job = launch(Dispatchers.Unconfined) {
                try {
                    fixture.lifecycle.openDocument(
                        onLoading = {},
                        open = { Result.success(r1) },
                        probe = {
                            gate.await()
                            throw cancellation
                        },
                        isActive = { true },
                        onError = { onErrorCalled = true },
                        onReady = { ready = true }
                    )
                    returnedNormally = true
                } catch (ce: CancellationException) {
                    rethrown = ce
                }
            }
            fixture.lifecycle.dispose()
            gate.complete(Unit)
            job.join()
        }

        assertEquals("the cancelled probe's renderer is closed exactly once", 1, r1.closeCount)
        assertEquals(listOf(r1), fixture.closed)
        assertFalse("a disposed lifecycle must not publish Ready", ready)
        assertFalse(onErrorCalled)
        assertFalse("openDocument must rethrow the probe cancellation", returnedNormally)
        assertNotNull("openDocument must rethrow the probe cancellation", rethrown)
        assertEquals("cancelled while probing", rethrown?.message)
        assertSame("the cancellation is rethrown as-is", cancellation, rethrown)
        assertNull(fixture.lifecycle.activeRenderer)

        fixture.lifecycle.closeIfCurrent(r1)
        assertEquals("an already closed renderer is not closed twice", 1, r1.closeCount)
    }
}
