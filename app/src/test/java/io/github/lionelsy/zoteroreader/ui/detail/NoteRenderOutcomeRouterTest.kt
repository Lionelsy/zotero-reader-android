package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Pure-JVM behaviour tests for the note render outcome router and plain-text retry helpers
 * (P15 v4 §5.7/§6.2.3, 21 parameter groups): cache side effects, stale-result gating, K2
 * materialization without a third render, loadDataWithBaseURL OOM routing, plain-text completion,
 * shared retry budget and resolveNotePlainTextBody selection.
 */
class NoteRenderOutcomeRouterTest {

    private val strings = ResourceFileAppStrings()
    private val raw1 = """<p>First note</p><img alt="pic" data-attachment-key="KEYA0001">"""
    private val raw2 = "<p>Second note</p>"
    private val raw3 = "<p>Third note</p>"

    private val identity = NoteImageStateIdentity(
        imageService = FakeImageService,
        imageRevision = 0L,
        refreshTick = 0L
    )
    private val key1 = noteRenderKeyFor(
        rawHtml = raw1,
        isDarkTheme = false,
        isCompactPreview = true,
        usePaperBackground = false,
        systemLocale = Locale.US,
        strings = strings,
        imageFingerprint = "FP1"
    )
    private val k2 = key1.copy(imageFingerprint = "")
    private val keyOther = noteRenderKeyFor(
        rawHtml = raw2,
        isDarkTheme = false,
        isCompactPreview = true,
        usePaperBackground = false,
        systemLocale = Locale.US,
        strings = strings,
        imageFingerprint = "FP2"
    )
    private val keyK = noteRenderKeyFor(
        rawHtml = raw3,
        isDarkTheme = false,
        isCompactPreview = true,
        usePaperBackground = false,
        systemLocale = Locale.US,
        strings = strings,
        imageFingerprint = "FP3"
    )
    private val snapshot = NoteDocumentSnapshot("<html>doc</html>", 123)
    private val plain = NoteDisplayRenderResult.PlainText("<plain>", 99, failed = false)
    private val terminal = NoteDisplayRenderResult.PlainText("", 0, failed = true)

    @Test
    fun noneResultCommitsCachesAndPublishesApply() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val start = session.beginRender(identity, key1) as Loading
        val current = NoteRenderUiState(renderEpoch = 4)

        val publication = routeNoteRenderResult(
            NoteDisplayRenderResult.Document(snapshot),
            session,
            identity,
            start.token,
            key1,
            current
        )

        assertTrue(publication is NoteRenderPublication.Apply)
        val apply = publication as NoteRenderPublication.Apply
        assertEquals(Ready(key1, snapshot.html, snapshot.contentHash), apply.next.lastReadyDocument)
        assertEquals(snapshot, apply.next.lastDisplayedDocument)
        assertFalse(apply.clearResolvedInlineImages)
        assertEquals(4, apply.next.renderEpoch)
        assertNull(apply.next.degradedPlainText)
        assertFalse(apply.next.plainTextFailed)
        assertFalse(apply.next.plainTextPending)
        assertEquals(1, session.cacheSize)
        assertEquals(snapshot, cache.getSnapshot(key1))
        val again = session.beginRender(identity, key1)
        assertTrue(again is Ready)
    }

    @Test
    fun imagesDroppedResultMaterializesK2AndPublishesApply() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val start = session.beginRender(identity, key1) as Loading
        val current = NoteRenderUiState(renderEpoch = 2)
        val result = NoteDisplayRenderResult.Document(
            snapshot,
            NoteRenderDegradation.IMAGES_DROPPED
        )

        val publication = routeNoteRenderResult(result, session, identity, start.token, key1, current)

        assertTrue(publication is NoteRenderPublication.Apply)
        val apply = publication as NoteRenderPublication.Apply
        val ready = apply.next.lastReadyDocument
        assertNotNull("expected Ready(K2), got null", ready)
        val readyK2 = ready!!
        assertEquals(k2, readyK2.key)
        assertEquals("", readyK2.key.imageFingerprint)
        assertEquals(snapshot.html, readyK2.html)
        assertEquals(snapshot.contentHash, readyK2.contentHash)
        assertEquals(snapshot, apply.next.lastDisplayedDocument)
        assertTrue(apply.clearResolvedInlineImages)
        assertEquals(3, apply.next.renderEpoch)
        assertNull(apply.next.degradedPlainText)
        assertFalse(apply.next.plainTextFailed)
        assertFalse(apply.next.plainTextPending)
        assertEquals(1, session.cacheSize)
        assertEquals(snapshot, cache.getSnapshot(k2))
        assertNull(cache.get(key1))

        val k2Start = session.beginRender(identity, k2)
        assertTrue("K2 must be served from the cache without a third render", k2Start is Ready)
        val k1Start = session.beginRender(identity, key1)
        assertTrue("K1 must remain uncached", k1Start is Loading)
    }

    @Test
    fun imagesDroppedOnAlreadyImageFreeKeyStillAppliesAndCaches() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val keyNoFp = key1.copy(imageFingerprint = "")
        val start = session.beginRender(identity, keyNoFp) as Loading
        val result = NoteDisplayRenderResult.Document(
            snapshot,
            NoteRenderDegradation.IMAGES_DROPPED
        )

        val publication = routeNoteRenderResult(
            result,
            session,
            identity,
            start.token,
            keyNoFp,
            NoteRenderUiState(renderEpoch = 1)
        )

        assertTrue(publication is NoteRenderPublication.Apply)
        val apply = publication as NoteRenderPublication.Apply
        assertEquals(keyNoFp, apply.next.lastReadyDocument?.key)
        assertEquals("", apply.next.lastReadyDocument?.key?.imageFingerprint)
        assertTrue(apply.clearResolvedInlineImages)
        assertEquals(2, apply.next.renderEpoch)
        assertEquals(1, session.cacheSize)
        assertEquals(snapshot, cache.getSnapshot(keyNoFp))
        val hit = session.beginRender(identity, keyNoFp)
        assertTrue(hit is Ready)
    }

    @Test
    fun plainTextResultAppliesOnlyForCurrentRenderAndClearsImages() {
        val results = listOf(
            plain,
            NoteDisplayRenderResult.PlainText("", 0, failed = true)
        )
        for (result in results) {
            val cache = NoteDocumentCache()
            val session = NoteRenderSession(cache)
            val start = session.beginRender(identity, key1) as Loading
            val current = NoteRenderUiState(
                lastReadyDocument = Ready(key1, "<html>old</html>", 1),
                lastDisplayedDocument = NoteDocumentSnapshot("<html>old</html>", 1),
                renderEpoch = 1
            )

            val publication = routeNoteRenderResult(
                result,
                session,
                identity,
                start.token,
                key1,
                current
            )

            assertTrue(publication is NoteRenderPublication.Apply)
            val apply = publication as NoteRenderPublication.Apply
            assertNull(apply.next.lastReadyDocument)
            assertNull(apply.next.lastDisplayedDocument)
            assertEquals(result.text, apply.next.degradedPlainText)
            assertEquals(result.failed, apply.next.plainTextFailed)
            assertTrue(apply.next.showingPlainText)
            assertFalse(apply.next.plainTextPending)
            assertTrue(apply.clearResolvedInlineImages)
            assertEquals(current.renderEpoch, apply.next.renderEpoch)
            assertEquals(0, session.cacheSize)
            assertNull(cache.get(key1))
        }
    }

    @Test
    fun plainTextFailedResultPublishesEmptyTextAndViewFallsBackToEmptyNoteCopy() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val start = session.beginRender(identity, key1) as Loading
        val current = NoteRenderUiState(renderEpoch = 5)

        val publication = routeNoteRenderResult(terminal, session, identity, start.token, key1, current)

        assertTrue(publication is NoteRenderPublication.Apply)
        val apply = publication as NoteRenderPublication.Apply
        assertEquals("", apply.next.degradedPlainText)
        assertTrue(apply.next.plainTextFailed)
        assertNull(apply.next.lastReadyDocument)
        assertNull(apply.next.lastDisplayedDocument)
        assertTrue(apply.clearResolvedInlineImages)
        assertEquals(5, apply.next.renderEpoch)
        assertEquals(0, session.cacheSize)
        assertNull(cache.get(key1))
        assertEquals(
            "(Empty note)",
            resolveNotePlainTextBody("", false, "(Empty note)") {
                error("must not recompute plain text on the OOM path")
            }
        )
    }

    @Test
    fun staleTokenResultIsIgnoredForAllResultKinds() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val first = session.beginRender(identity, key1) as Loading
        val second = session.beginRender(identity, key1) as Loading
        val current = NoteRenderUiState(renderEpoch = 3)

        assertTrue(
            routeNoteRenderResult(
                NoteDisplayRenderResult.Document(snapshot),
                session,
                identity,
                first.token,
                key1,
                current
            ) is NoteRenderPublication.Ignored
        )
        assertTrue(
            routeNoteRenderResult(
                NoteDisplayRenderResult.Document(snapshot, NoteRenderDegradation.IMAGES_DROPPED),
                session,
                identity,
                first.token,
                key1,
                current
            ) is NoteRenderPublication.Ignored
        )
        assertTrue(
            routeNoteRenderResult(plain, session, identity, first.token, key1, current) is NoteRenderPublication.Ignored
        )
        assertTrue(
            routeNoteRenderResult(terminal, session, identity, first.token, key1, current) is NoteRenderPublication.Ignored
        )
        assertEquals(0, session.cacheSize)
        assertNull(cache.get(key1))
        assertNull(cache.get(k2))
        assertEquals(3, current.renderEpoch)
        assertNull(current.degradedPlainText)
        assertTrue(session.isCurrentRender(identity, second.token, key1))
    }

    @Test
    fun staleIdentityResultIsIgnoredForAllResultKinds() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val start = session.beginRender(identity, key1) as Loading
        session.beginImageResolution(identity.copy(refreshTick = 1L))
        val current = NoteRenderUiState(renderEpoch = 2)

        assertTrue(
            routeNoteRenderResult(
                NoteDisplayRenderResult.Document(snapshot),
                session,
                identity,
                start.token,
                key1,
                current
            ) is NoteRenderPublication.Ignored
        )
        assertTrue(
            routeNoteRenderResult(
                NoteDisplayRenderResult.Document(snapshot, NoteRenderDegradation.IMAGES_DROPPED),
                session,
                identity,
                start.token,
                key1,
                current
            ) is NoteRenderPublication.Ignored
        )
        assertTrue(
            routeNoteRenderResult(plain, session, identity, start.token, key1, current) is NoteRenderPublication.Ignored
        )
        assertEquals(0, session.cacheSize)
        assertNull(cache.get(key1))
        assertNull(cache.get(k2))
        assertFalse(session.isCurrentRender(identity, start.token, key1))
    }

    @Test
    fun staleKeyResultIsIgnoredForAllResultKinds() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val first = session.beginRender(identity, key1) as Loading
        val second = session.beginRender(identity, keyOther) as Loading
        val current = NoteRenderUiState()

        for ((token, key) in listOf(second.token to key1, first.token to key1)) {
            assertTrue(
                routeNoteRenderResult(
                    NoteDisplayRenderResult.Document(snapshot),
                    session,
                    identity,
                    token,
                    key,
                    current
                ) is NoteRenderPublication.Ignored
            )
            assertTrue(
                routeNoteRenderResult(
                    NoteDisplayRenderResult.Document(snapshot, NoteRenderDegradation.IMAGES_DROPPED),
                    session,
                    identity,
                    token,
                    key,
                    current
                ) is NoteRenderPublication.Ignored
            )
            assertTrue(
                routeNoteRenderResult(plain, session, identity, token, key, current) is NoteRenderPublication.Ignored
            )
        }
        assertEquals(0, session.cacheSize)
        assertNull(cache.get(key1))
        assertNull(cache.get(keyOther))
    }

    @Test
    fun clearedCacheGenerationResultIsIgnored() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val start = session.beginRender(identity, key1) as Loading
        cache.clear()
        val current = NoteRenderUiState()

        assertTrue(
            routeNoteRenderResult(
                NoteDisplayRenderResult.Document(snapshot),
                session,
                identity,
                start.token,
                key1,
                current
            ) is NoteRenderPublication.Ignored
        )
        assertTrue(
            routeNoteRenderResult(
                NoteDisplayRenderResult.Document(snapshot, NoteRenderDegradation.IMAGES_DROPPED),
                session,
                identity,
                start.token,
                key1,
                current
            ) is NoteRenderPublication.Ignored
        )
        assertTrue(
            routeNoteRenderResult(plain, session, identity, start.token, key1, current) is NoteRenderPublication.Ignored
        )
        assertEquals(0, session.cacheSize)

        val coordinatorCache = NoteDocumentCache()
        val coordinator = NoteRenderCoordinator(coordinatorCache)
        val loading = coordinator.begin(key1) as Loading
        coordinatorCache.clear()
        assertFalse(
            coordinator.commit(
                loading.token,
                key1,
                "<html>doc</html>",
                123,
                NoteRenderDegradation.IMAGES_DROPPED
            )
        )
        assertFalse(coordinator.commit(loading.token, key1, "<html>doc</html>", 123))
        assertEquals(0, coordinatorCache.size)
    }

    @Test
    fun invalidatedSessionResultIsIgnored() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val start = session.beginRender(identity, key1) as Loading
        session.invalidate()
        val current = NoteRenderUiState(renderEpoch = 6)

        assertTrue(
            routeNoteRenderResult(
                NoteDisplayRenderResult.Document(snapshot),
                session,
                identity,
                start.token,
                key1,
                current
            ) is NoteRenderPublication.Ignored
        )
        assertTrue(
            routeNoteRenderResult(
                NoteDisplayRenderResult.Document(snapshot, NoteRenderDegradation.IMAGES_DROPPED),
                session,
                identity,
                start.token,
                key1,
                current
            ) is NoteRenderPublication.Ignored
        )
        assertTrue(
            routeNoteRenderResult(plain, session, identity, start.token, key1, current) is NoteRenderPublication.Ignored
        )
        assertEquals(0, session.cacheSize)
        assertNull(cache.get(key1))
        assertNull(cache.get(k2))
        assertFalse(session.isCurrentRender(identity, start.token, key1))
    }

    @Test
    fun imagesDroppedRouteNeverRendersAThirdTime() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val images = mapOf("KEYA0001" to available("KEYA0001", pngBytes(2, 2)))
        val degradedSnapshot = NoteDocumentSnapshot("<html>img-free</html>", 7)
        val calls = mutableListOf<Map<String, NoteImageLocalResult>>()
        val stages = NoteRenderStages(
            renderHtml = { keyArg, renderedImages, _ ->
                assertEquals(key1, keyArg)
                calls += renderedImages
                if (renderedImages.isNotEmpty()) throw OutOfMemoryError("SENTINEL_K2_OOM")
                degradedSnapshot.html
            },
            onOutOfMemory = {}
        )
        val start = session.beginRender(identity, key1) as Loading

        val result = runBlocking {
            renderNoteDocumentWithFallback(key = key1, inlineImages = images, stages = stages)
        }
        assertEquals(2, calls.size)
        assertTrue(calls[0].isNotEmpty())
        assertTrue(calls[1].isEmpty())

        val publication = routeNoteRenderResult(
            result,
            session,
            identity,
            start.token,
            key1,
            NoteRenderUiState()
        )
        assertTrue(publication is NoteRenderPublication.Apply)
        val apply = publication as NoteRenderPublication.Apply
        assertEquals(k2, apply.next.lastReadyDocument?.key)
        assertTrue(apply.clearResolvedInlineImages)
        assertEquals(1, apply.next.renderEpoch)
        assertEquals(1, session.cacheSize)

        val nextStart = session.beginRender(identity, k2)
        assertTrue("recomposition must hit Ready(K2)", nextStart is Ready)
        assertEquals("route + recomposition must never render a third time", 2, calls.size)
        assertNull(cache.get(key1))
    }

    @Test
    fun imagesDroppedOverBudgetK2NeverRendersAThirdTime() {
        val cache = NoteDocumentCache(maxBytes = 1024)
        val session = NoteRenderSession(cache)
        val images = mapOf("KEYA0001" to available("KEYA0001", pngBytes(2, 2)))
        val degradedSnapshot = NoteDocumentSnapshot("<html>" + "x".repeat(600) + "</html>", 7)
        assertTrue("fixture snapshot must exceed the 1 KiB cache budget", degradedSnapshot.estimatedBytes > 1024L)
        val calls = mutableListOf<Map<String, NoteImageLocalResult>>()
        val stages = NoteRenderStages(
            renderHtml = { keyArg, renderedImages, _ ->
                assertEquals(key1, keyArg)
                calls += renderedImages
                if (renderedImages.isNotEmpty()) throw OutOfMemoryError("SENTINEL_OVER_BUDGET_OOM")
                degradedSnapshot.html
            },
            onOutOfMemory = {}
        )
        val start = session.beginRender(identity, key1) as Loading

        val result = runBlocking {
            renderNoteDocumentWithFallback(key = key1, inlineImages = images, stages = stages)
        }
        assertEquals(2, calls.size)

        val publication = routeNoteRenderResult(
            result,
            session,
            identity,
            start.token,
            key1,
            NoteRenderUiState()
        )
        assertTrue(publication is NoteRenderPublication.Apply)
        val apply = publication as NoteRenderPublication.Apply
        assertEquals(k2, apply.next.lastReadyDocument?.key)
        assertEquals(0, session.cacheSize)

        val nextStart = session.beginRender(identity, k2)
        assertTrue("an over-budget K2 must come back Ready from the non-cached handoff", nextStart is Ready)
        nextStart as Ready
        assertEquals(degradedSnapshot.html, nextStart.html)
        assertEquals("recomposition of an over-budget K2 must not render a third time", 2, calls.size)
        assertNull(cache.get(key1))
        assertNull(cache.get(k2))
    }

    @Test
    fun loadDataOutOfMemoryRequestsPendingPlainTextAndClearsReferences() {
        val events = mutableListOf<String>()
        val current = NoteRenderUiState(
            lastReadyDocument = Ready(key1, snapshot.html, snapshot.contentHash),
            lastDisplayedDocument = snapshot,
            degradedPlainText = null,
            plainTextFailed = false,
            plainTextPending = false,
            renderEpoch = 4
        )

        val publication = routeNoteLoadDataOutOfMemory(
            current,
            onOutOfMemory = { events += "diag" }
        )

        assertEquals(listOf("diag"), events)
        assertNull(publication.next.lastReadyDocument)
        assertNull(publication.next.lastDisplayedDocument)
        assertNull(publication.next.degradedPlainText)
        assertTrue(publication.next.plainTextPending)
        assertFalse(publication.next.plainTextFailed)
        assertTrue(publication.next.showingPlainText)
        assertTrue(publication.clearResolvedInlineImages)
        assertEquals(4, publication.next.renderEpoch)
    }

    @Test
    fun loadDataOutOfMemoryDiagnosticOutOfMemoryIsBestEffort() {
        val current = NoteRenderUiState(
            lastReadyDocument = Ready(key1, snapshot.html, snapshot.contentHash),
            lastDisplayedDocument = snapshot,
            degradedPlainText = null,
            plainTextFailed = false,
            plainTextPending = false,
            renderEpoch = 4
        )

        val publication = routeNoteLoadDataOutOfMemory(
            current,
            onOutOfMemory = { throw OutOfMemoryError("SENTINEL") }
        )

        assertNull(publication.next.lastReadyDocument)
        assertNull(publication.next.lastDisplayedDocument)
        assertNull(publication.next.degradedPlainText)
        assertTrue(publication.next.plainTextPending)
        assertFalse(publication.next.plainTextFailed)
        assertTrue(publication.clearResolvedInlineImages)
        assertEquals(4, publication.next.renderEpoch)
    }

    @Test
    fun loadDataOutOfMemoryDiagnosticOtherErrorPropagates() {
        val current = NoteRenderUiState(
            lastReadyDocument = Ready(key1, snapshot.html, snapshot.contentHash),
            lastDisplayedDocument = snapshot,
            renderEpoch = 4
        )

        val assertion = AssertionError("boom")
        val caughtAssertion = runCatching {
            routeNoteLoadDataOutOfMemory(current, onOutOfMemory = { throw assertion })
        }.exceptionOrNull()
        assertSame(assertion, caughtAssertion)

        val cancellation = CancellationException("ce-sentinel")
        val caughtCancellation = runCatching {
            routeNoteLoadDataOutOfMemory(current, onOutOfMemory = { throw cancellation })
        }.exceptionOrNull()
        assertSame(cancellation, caughtCancellation)
    }

    @Test
    fun plainTextBuiltResultAppliesOnlyWhilePending() {
        val pending = NoteRenderUiState(
            lastReadyDocument = null,
            lastDisplayedDocument = null,
            degradedPlainText = null,
            plainTextFailed = false,
            plainTextPending = true,
            renderEpoch = 2
        )

        val appliedPlain = routeLoadOutOfMemoryPlainTextBuilt(pending, plain)
        assertTrue(appliedPlain is NoteRenderPublication.Apply)
        val applyPlain = appliedPlain as NoteRenderPublication.Apply
        assertFalse(applyPlain.next.plainTextPending)
        assertEquals("<plain>", applyPlain.next.degradedPlainText)
        assertFalse(applyPlain.next.plainTextFailed)
        assertFalse(applyPlain.clearResolvedInlineImages)
        assertNull(applyPlain.next.lastReadyDocument)
        assertNull(applyPlain.next.lastDisplayedDocument)
        assertEquals(2, applyPlain.next.renderEpoch)

        val appliedTerminal = routeLoadOutOfMemoryPlainTextBuilt(pending, terminal)
        assertTrue(appliedTerminal is NoteRenderPublication.Apply)
        val applyTerminal = appliedTerminal as NoteRenderPublication.Apply
        assertFalse(applyTerminal.next.plainTextPending)
        assertEquals("", applyTerminal.next.degradedPlainText)
        assertTrue(applyTerminal.next.plainTextFailed)
        assertFalse(applyTerminal.clearResolvedInlineImages)

        val notPending = pending.copy(plainTextPending = false, degradedPlainText = "already")
        assertTrue(routeLoadOutOfMemoryPlainTextBuilt(notPending, plain) is NoteRenderPublication.Ignored)
        assertTrue(
            routeLoadOutOfMemoryPlainTextBuilt(NoteRenderUiState(), terminal) is NoteRenderPublication.Ignored
        )
    }

    @Test
    fun plainTextRetryAdvancesEpochAndConsumesSharedBudget() {
        val current = NoteRenderUiState(
            lastReadyDocument = null,
            lastDisplayedDocument = null,
            degradedPlainText = "txt",
            plainTextFailed = false,
            plainTextPending = false,
            renderEpoch = 5
        )
        val retryState = NoteWebViewRetryState()

        val outcome = requestPlainTextRetry(current, retryState)

        assertTrue(outcome.retryAccepted)
        assertNull(outcome.uiState.degradedPlainText)
        assertFalse(outcome.uiState.plainTextFailed)
        assertFalse(outcome.uiState.plainTextPending)
        assertNull(outcome.uiState.lastReadyDocument)
        assertNull(outcome.uiState.lastDisplayedDocument)
        assertEquals(6, outcome.uiState.renderEpoch)
        assertEquals(1, outcome.retryState.retryAttemptsUsed)
        assertFalse(outcome.retryState.awaitingRenderRecovery)
        assertEquals("the pure helper must not mutate its input", 5, current.renderEpoch)
        assertEquals("txt", current.degradedPlainText)
    }

    @Test
    fun plainTextRetrySharesTwoAttemptCapAcrossConsecutiveRetries() {
        var current = NoteRenderUiState(degradedPlainText = "txt", renderEpoch = 0)
        var retryState = NoteWebViewRetryState()

        val first = requestPlainTextRetry(current, retryState)
        assertTrue(first.retryAccepted)
        assertEquals(1, first.retryState.retryAttemptsUsed)
        assertEquals(1, first.uiState.renderEpoch)

        // Feeding the raw post-retry state is outside plain-text state and must be rejected.
        val nonPlain = requestPlainTextRetry(first.uiState, first.retryState)
        assertFalse(nonPlain.retryAccepted)
        assertEquals(first.uiState, nonPlain.uiState)
        assertEquals(first.retryState, nonPlain.retryState)

        // A second OOM fallback on the retry carries the epoch from the first outcome.
        current = first.uiState.copy(degradedPlainText = "txt")
        retryState = first.retryState
        val second = requestPlainTextRetry(current, retryState)
        assertTrue(second.retryAccepted)
        assertEquals(2, second.retryState.retryAttemptsUsed)
        assertEquals(2, second.uiState.renderEpoch)
        assertFalse(second.retryState.plan.canRetry)

        current = second.uiState.copy(degradedPlainText = "txt")
        retryState = second.retryState
        val third = requestPlainTextRetry(current, retryState)
        assertFalse(third.retryAccepted)
        assertEquals(retryState, third.retryState)
        assertEquals(current, third.uiState)
        assertEquals(2, third.uiState.renderEpoch)
        assertEquals(2, third.retryState.retryAttemptsUsed)
        assertFalse(third.retryState.plan.canRetry)
    }

    @Test
    fun plainTextRetrySharesBudgetWithInitOrLoadFailures() {
        val spentOnce = NoteWebViewRetryState(retryAttemptsUsed = 1)
        val current = NoteRenderUiState(degradedPlainText = "txt", renderEpoch = 0)

        val accepted = requestPlainTextRetry(current, spentOnce)
        assertTrue(accepted.retryAccepted)
        assertEquals(2, accepted.retryState.retryAttemptsUsed)
        assertEquals(1, accepted.uiState.renderEpoch)
        assertFalse(accepted.retryState.plan.canRetry)

        val rejected = requestPlainTextRetry(
            accepted.uiState.copy(degradedPlainText = "txt"),
            accepted.retryState
        )
        assertFalse(rejected.retryAccepted)
        assertEquals(2, rejected.retryState.retryAttemptsUsed)
        assertEquals(1, rejected.uiState.renderEpoch)
    }

    @Test
    fun plainTextRetryCancelsPendingBuildAndReturnsToRichText() {
        val current = NoteRenderUiState(
            lastReadyDocument = Ready(key1, "<html>old</html>", 1),
            lastDisplayedDocument = NoteDocumentSnapshot("<html>old</html>", 1),
            degradedPlainText = null,
            plainTextFailed = false,
            plainTextPending = true,
            renderEpoch = 3
        )

        val outcome = requestPlainTextRetry(current, NoteWebViewRetryState())

        assertTrue(outcome.retryAccepted)
        assertFalse(outcome.uiState.plainTextPending)
        assertNull(outcome.uiState.degradedPlainText)
        assertFalse(outcome.uiState.plainTextFailed)
        assertNull(outcome.uiState.lastReadyDocument)
        assertNull(outcome.uiState.lastDisplayedDocument)
        assertEquals(4, outcome.uiState.renderEpoch)
        assertEquals(1, outcome.retryState.retryAttemptsUsed)
        assertFalse(outcome.uiState.showingPlainText)
    }

    @Test
    fun plainTextRetryIsRejectedOutsidePlainTextState() {
        val current = NoteRenderUiState(
            lastReadyDocument = Ready(key1, "<html>doc</html>", 1),
            lastDisplayedDocument = snapshot,
            degradedPlainText = null,
            plainTextFailed = false,
            plainTextPending = false,
            renderEpoch = 7
        )
        val retryState = NoteWebViewRetryState()

        val outcome = requestPlainTextRetry(current, retryState)

        assertFalse(outcome.retryAccepted)
        assertEquals(current, outcome.uiState)
        assertEquals(retryState, outcome.retryState)
        assertEquals(7, outcome.uiState.renderEpoch)
        assertEquals(0, outcome.retryState.retryAttemptsUsed)
    }

    @Test
    fun resolveNotePlainTextBodyPrefersPendingAndOverrideWithoutRecomputingLegacy() {
        val emptyNote = "(Empty note)"
        val noCompute: () -> String = {
            error("must not recompute plain text on the OOM path")
        }

        assertEquals("abc", resolveNotePlainTextBody("abc", false, emptyNote, noCompute))
        assertEquals(emptyNote, resolveNotePlainTextBody("", false, emptyNote, noCompute))
        assertEquals(emptyNote, resolveNotePlainTextBody("   ", false, emptyNote, noCompute))
        assertEquals(emptyNote, resolveNotePlainTextBody("\u00A0\u3000", false, emptyNote, noCompute))
        assertNull(resolveNotePlainTextBody("abc", true, emptyNote, noCompute))
        assertNull(resolveNotePlainTextBody(null, true, emptyNote, noCompute))
        assertNull(resolveNotePlainTextBody("", true, emptyNote, noCompute))

        var legacyCalls = 0
        val legacy = resolveNotePlainTextBody(null, false, emptyNote) {
            legacyCalls++
            "legacy text"
        }
        assertEquals("legacy text", legacy)
        assertEquals(1, legacyCalls)

        var blankLegacyCalls = 0
        val blankLegacy = resolveNotePlainTextBody(null, false, emptyNote) {
            blankLegacyCalls++
            "  \u00A0 "
        }
        assertEquals(emptyNote, blankLegacy)
        assertEquals(1, blankLegacyCalls)
    }

    private fun available(key: String, bytes: ByteArray): NoteImageLocalResult.Available =
        NoteImageLocalResult.Available(
            attachmentKey = key,
            source = NoteImageLocalSource.DIRECT_MIRROR,
            mimeType = NoteImageMime.PNG,
            bytes = bytes,
            width = 2,
            height = 2
        )

    private fun pngBytes(width: Int, height: Int): ByteArray {
        val header = ByteArray(33)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(header, 0)
        header[11] = 13
        header[12] = 'I'.code.toByte()
        header[13] = 'H'.code.toByte()
        header[14] = 'D'.code.toByte()
        header[15] = 'R'.code.toByte()
        header[16] = (width ushr 24).toByte()
        header[17] = (width ushr 16).toByte()
        header[18] = (width ushr 8).toByte()
        header[19] = width.toByte()
        header[20] = (height ushr 24).toByte()
        header[21] = (height ushr 16).toByte()
        header[22] = (height ushr 8).toByte()
        header[23] = height.toByte()
        return header
    }

    private object FakeImageService : NoteImageLocalService {
        override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> =
            emptyMap()

        override suspend fun resolveOne(key: String): NoteImageLocalResult =
            error("resolveOne must not be used")
    }
}
