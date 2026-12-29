package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Behaviour tests for the H3-06 plain-text fallback background state:
 *
 * - the default build runs on the Default dispatcher and appends the localized partial-preview
 *   notice once for notes longer than 200,000 characters;
 * - only OutOfMemoryError is captured (fixed diagnostic, empty failed result), while cancellation
 *   and other errors propagate as the same instance; the fallback stops between passes when the
 *   active check throws;
 * - the legacy controller debounces submissions (80 ms), cancels superseded or in-flight builds
 *   without publishing stale results, and reset clears state and pending work;
 * - the classifier keeps Empty / PlainText / PartialPreview / LoadFailed distinct, including the
 *   mid-body marker and exact-tail stored-notice boundaries;
 * - degraded flags block image resolution and rich rendering for every fallback source, while
 *   non-degraded resolution runs and recovers after a retry exit;
 * - partial-preview copy localizes in both languages and effective note keys separate notes with
 *   identical content.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NotePlainTextFallbackBackgroundStateTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Before
    fun clearDiagnosticsBeforeTest() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @After
    fun clearDiagnosticsAfterTest() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @Test
    fun buildNotePlainTextFallbackForDisplayRunsOffCallerThreadWithSinglePartialNotice() {
        val callerThread = Thread.currentThread()
        val threads = CopyOnWriteArrayList<Thread>()
        val recording = RecordingAppStrings(chinese, threads)
        val raw = "<p>" + "a".repeat(250_000) + "</p>"
        val partialNotice = chinese[R.string.reader_note_plain_text_partial_preview_notice]

        val result = runBlocking {
            buildNotePlainTextFallbackForDisplay(rawHtml = raw, strings = recording)
        }

        assertFalse(result.failed)
        assertEquals(result.text.hashCode(), result.contentHash)
        assertTrue(
            "plain-text fallback must end with the partial preview notice",
            result.text.endsWith(partialNotice)
        )
        assertEquals(1, result.text.split(partialNotice).size - 1)
        assertTrue(result.text.length <= 200_000 + 2048)
        assertTrue("the build must read strings", threads.isNotEmpty())
        assertTrue(
            "plain-text build must stay off the caller thread: ${threads.map { it.name }}",
            threads.all { it !== callerThread }
        )
        assertTrue(
            "plain-text build must run on the Default dispatcher: ${threads.map { it.name }}",
            threads.all { it.name.startsWith("DefaultDispatcher-worker") }
        )
    }

    @Test
    fun buildNotePlainTextFallbackForDisplayCapturesOutOfMemoryAndPropagatesCancellation() {
        val oomResult = runBlocking {
            buildNotePlainTextFallbackForDisplay(
                rawHtml = "<p>x</p>",
                strings = chinese,
                buildPlainText = { _, _, _ -> throw OutOfMemoryError("SENTINEL_OOM") }
            )
        }
        assertEquals(
            NoteDisplayRenderResult.PlainText(text = "", contentHash = 0, failed = true),
            oomResult
        )
        val oomDiagnostics = SafeCrashRecorder.getRecentNonFatals()
        assertTrue(
            "expected the fixed plain-text-failed tag, got: $oomDiagnostics",
            oomDiagnostics.any { it.contains("[note_render_oom_plain_text_failed]") }
        )
        assertTrue(
            "expected the fixed plain-text-failed message, got: $oomDiagnostics",
            oomDiagnostics.any { it.contains("note render degraded: plain text unavailable") }
        )
        assertTrue(
            "diagnostics must never leak the OOM sentinel: $oomDiagnostics",
            oomDiagnostics.none { it.contains("SENTINEL") }
        )

        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val cancellation = CancellationException("ce")
        val caughtCancellation = runBlocking {
            try {
                buildNotePlainTextFallbackForDisplay(
                    rawHtml = "<p>x</p>",
                    strings = chinese,
                    buildPlainText = { _, _, _ -> throw cancellation }
                )
                null
            } catch (error: CancellationException) {
                error
            }
        }
        assertSame(cancellation, caughtCancellation)
        assertTrue(
            "cancellation must not record a note_render_ diagnostic, got ${SafeCrashRecorder.getRecentNonFatals()}",
            SafeCrashRecorder.getRecentNonFatals().none { it.contains("note_render_") }
        )

        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val assertion = AssertionError("boom")
        val caughtAssertion = runBlocking {
            try {
                buildNotePlainTextFallbackForDisplay(
                    rawHtml = "<p>x</p>",
                    strings = chinese,
                    buildPlainText = { _, _, _ -> throw assertion }
                )
                null
            } catch (error: AssertionError) {
                error
            }
        }
        assertSame(assertion, caughtAssertion)
        assertTrue(
            "AssertionError must not record a note_render_ diagnostic, got ${SafeCrashRecorder.getRecentNonFatals()}",
            SafeCrashRecorder.getRecentNonFatals().none { it.contains("note_render_") }
        )
    }

    @Test
    fun htmlToSafePlainTextFallbackStopsBetweenPassesWhenCancelled() {
        var checks = 0
        val cancellation = CancellationException("cancel-between-passes")
        val checkActive: () -> Unit = {
            checks++
            if (checks == 2) throw cancellation
        }

        val caught = runCatching {
            htmlToSafePlainTextFallback("a".repeat(250_000), chinese, checkActive)
        }.exceptionOrNull()

        assertSame(cancellation, caught)
        assertEquals(2, checks)
    }

    @Test
    fun legacyControllerDebouncesAndBuildsOnlyLatestRequest() = runTest {
        val calls = mutableListOf<String>()
        val controller = NoteLegacyPlainTextBuildController(
            debounceMillis = NOTE_PLAIN_TEXT_FALLBACK_DEBOUNCE_MILLIS,
            buildPlainText = { raw, _ ->
                calls.add(raw)
                NoteDisplayRenderResult.PlainText(text = "built:$raw", contentHash = 1)
            }
        )

        controller.submit(this, "A", "rawA", chinese)
        runCurrent()
        assertEquals(NoteLegacyPlainTextBuildState.Pending, controller.state.value)

        advanceTimeBy(79)
        runCurrent()
        assertEquals(NoteLegacyPlainTextBuildState.Pending, controller.state.value)
        assertTrue(calls.isEmpty())

        controller.submit(this, "B", "rawB", chinese)
        advanceTimeBy(80)
        runCurrent()

        assertEquals(listOf("rawB"), calls)
        assertEquals(NoteLegacyPlainTextBuildState.Ready("built:rawB"), controller.state.value)
    }

    @Test
    fun legacyControllerSwitchCancelsInFlightBuildWithoutPublishingStaleResult() = runTest {
        val calls = mutableListOf<String>()
        val startedA = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val controller = NoteLegacyPlainTextBuildController(
            debounceMillis = NOTE_PLAIN_TEXT_FALLBACK_DEBOUNCE_MILLIS,
            buildPlainText = { raw, _ ->
                calls.add(raw)
                if (raw == "A") {
                    startedA.complete(Unit)
                    releaseA.await()
                }
                NoteDisplayRenderResult.PlainText(text = "built:$raw", contentHash = 1)
            }
        )

        controller.submit(this, "A", "A", chinese)
        advanceTimeBy(80)
        runCurrent()
        assertTrue(startedA.isCompleted)
        assertEquals(NoteLegacyPlainTextBuildState.Pending, controller.state.value)

        controller.submit(this, "B", "B", chinese)
        advanceTimeBy(80)
        runCurrent()
        assertEquals(listOf("A", "B"), calls)
        assertEquals(NoteLegacyPlainTextBuildState.Ready("built:B"), controller.state.value)

        releaseA.complete(Unit)
        runCurrent()
        assertEquals(listOf("A", "B"), calls)
        assertEquals(NoteLegacyPlainTextBuildState.Ready("built:B"), controller.state.value)
    }

    @Test
    fun legacyControllerResetClearsStateAndCancelsPendingBuild() = runTest {
        val calls = mutableListOf<String>()
        val controller = NoteLegacyPlainTextBuildController(
            debounceMillis = NOTE_PLAIN_TEXT_FALLBACK_DEBOUNCE_MILLIS,
            buildPlainText = { raw, _ ->
                calls.add(raw)
                NoteDisplayRenderResult.PlainText(text = "built:$raw", contentHash = 1)
            }
        )

        controller.submit(this, "A", "A", chinese)
        advanceTimeBy(40)
        runCurrent()
        controller.reset()
        advanceTimeBy(160)
        runCurrent()
        assertTrue(calls.isEmpty())
        assertEquals(NoteLegacyPlainTextBuildState.Idle, controller.state.value)

        controller.submit(this, "A", "A", chinese)
        advanceTimeBy(80)
        runCurrent()
        assertEquals(NoteLegacyPlainTextBuildState.Ready("built:A"), controller.state.value)
        assertEquals(listOf("A"), calls)

        controller.reset()
        assertEquals(NoteLegacyPlainTextBuildState.Idle, controller.state.value)
        assertEquals(listOf("A"), calls)
    }

    @Test
    fun classifierDistinguishesEmptyPartialPreviewAndPlainText() {
        val retryPlan = NoteWebViewRetryState().plan
        val partialZh = chinese[R.string.reader_note_plain_text_partial_preview_notice]
        val partialEn = english[R.string.reader_note_plain_text_partial_preview_notice]
        val truncatedZh = chinese[R.string.reader_note_oversized_truncated_notice]
        val truncatedEn = english[R.string.reader_note_oversized_truncated_notice]

        // Empty notes stay Empty across raw variants and an OOM blank degraded text.
        assertEquals(
            NotePlainTextFallbackViewState.Empty,
            classifyNotePlainTextFallback(
                rawHtml = "",
                webViewInitFailed = true,
                renderState = NoteRenderUiState(),
                legacyState = NoteLegacyPlainTextBuildState.Ready(""),
                retryPlan = retryPlan,
                strings = chinese
            )
        )
        assertEquals(
            NotePlainTextFallbackViewState.Empty,
            classifyNotePlainTextFallback(
                rawHtml = "   ",
                webViewInitFailed = true,
                renderState = NoteRenderUiState(),
                legacyState = NoteLegacyPlainTextBuildState.Ready(""),
                retryPlan = retryPlan,
                strings = chinese
            )
        )
        assertEquals(
            NotePlainTextFallbackViewState.Empty,
            classifyNotePlainTextFallback(
                rawHtml = "<p></p>",
                webViewInitFailed = true,
                renderState = NoteRenderUiState(),
                legacyState = NoteLegacyPlainTextBuildState.Ready(""),
                retryPlan = retryPlan,
                strings = chinese
            )
        )
        assertEquals(
            NotePlainTextFallbackViewState.Empty,
            classifyNotePlainTextFallback(
                rawHtml = "",
                webViewInitFailed = false,
                renderState = NoteRenderUiState(degradedPlainText = "  "),
                legacyState = NoteLegacyPlainTextBuildState.Idle,
                retryPlan = retryPlan,
                strings = chinese
            )
        )

        // Exactly 200,000 characters: PlainText with no partial-preview notice.
        val raw200k = "a".repeat(200_000)
        val exact200k = classifyNotePlainTextFallbackBody(raw200k, raw200k, chinese)
        assertEquals(NotePlainTextFallbackViewState.PlainText(raw200k), exact200k)
        assertFalse((exact200k as NotePlainTextFallbackViewState.PlainText).text.contains(partialZh))
        assertEquals(
            NotePlainTextFallbackViewState.PlainText(raw200k),
            classifyNotePlainTextFallback(
                rawHtml = raw200k,
                webViewInitFailed = true,
                renderState = NoteRenderUiState(),
                legacyState = NoteLegacyPlainTextBuildState.Ready(raw200k),
                retryPlan = retryPlan,
                strings = chinese
            )
        )

        // 200,001 characters and an OOM 250k fallback: PartialPreview with exactly one notice.
        val raw200001 = "a".repeat(200_001)
        val fallback200001 = htmlToSafePlainTextFallback(raw200001, chinese)
        val classified200001 = classifyNotePlainTextFallback(
            rawHtml = raw200001,
            webViewInitFailed = true,
            renderState = NoteRenderUiState(),
            legacyState = NoteLegacyPlainTextBuildState.Ready(fallback200001),
            retryPlan = retryPlan,
            strings = chinese
        )
        assertTrue(classified200001 is NotePlainTextFallbackViewState.PartialPreview)
        val preview200001 = (classified200001 as NotePlainTextFallbackViewState.PartialPreview).text
        assertTrue(preview200001.endsWith(partialZh))
        assertEquals(1, preview200001.split(partialZh).size - 1)
        assertTrue(preview200001.length <= 200_000 + 2048)

        val raw250k = "a".repeat(250_000)
        val oom250kText = htmlToSafePlainTextFallback(raw250k, chinese)
        val oom250k = classifyNotePlainTextFallback(
            rawHtml = raw250k,
            webViewInitFailed = false,
            renderState = NoteRenderUiState(degradedPlainText = oom250kText),
            legacyState = NoteLegacyPlainTextBuildState.Idle,
            retryPlan = retryPlan,
            strings = chinese
        )
        assertTrue(oom250k is NotePlainTextFallbackViewState.PartialPreview)
        val oom250kOut = (oom250k as NotePlainTextFallbackViewState.PartialPreview).text
        assertTrue(oom250kOut.endsWith(partialZh))
        assertEquals(1, oom250kOut.split(partialZh).size - 1)
        assertTrue(oom250kOut.length <= 200_000 + 2048)

        // OOM with an injected "body" degraded text appends the notice once after the body.
        val oomBody = classifyNotePlainTextFallback(
            rawHtml = raw200001,
            webViewInitFailed = false,
            renderState = NoteRenderUiState(degradedPlainText = "body"),
            legacyState = NoteLegacyPlainTextBuildState.Idle,
            retryPlan = retryPlan,
            strings = chinese
        )
        assertEquals(NotePlainTextFallbackViewState.PartialPreview("body\n\n$partialZh"), oomBody)

        // Stored truncation markers (current marker and legacy Chinese sentence) suppress the
        // partial-preview notice and keep the localized truncation notice.
        val legacyTruncatedSentence =
            "<p><em>（笔记内容过大，已安全截断尾部以保障移动端稳定显示）</em></p>"
        val raw250kMarker = "x".repeat(250_000) + NoteStoredNotice.TRUNCATED_END_MARKER
        val markerText = htmlToSafePlainTextFallback(raw250kMarker, chinese)
        val markerClassified = classifyNotePlainTextFallback(
            rawHtml = raw250kMarker,
            webViewInitFailed = true,
            renderState = NoteRenderUiState(),
            legacyState = NoteLegacyPlainTextBuildState.Ready(markerText),
            retryPlan = retryPlan,
            strings = chinese
        )
        assertTrue(markerClassified is NotePlainTextFallbackViewState.PlainText)
        val markerOut = (markerClassified as NotePlainTextFallbackViewState.PlainText).text
        assertTrue(markerOut.contains(truncatedZh))
        assertEquals(0, markerOut.split(partialZh).size - 1)

        val raw250kLegacy = "x".repeat(250_000) + legacyTruncatedSentence
        val legacyText = htmlToSafePlainTextFallback(raw250kLegacy, chinese)
        val legacyClassified = classifyNotePlainTextFallback(
            rawHtml = raw250kLegacy,
            webViewInitFailed = true,
            renderState = NoteRenderUiState(),
            legacyState = NoteLegacyPlainTextBuildState.Ready(legacyText),
            retryPlan = retryPlan,
            strings = chinese
        )
        assertTrue(legacyClassified is NotePlainTextFallbackViewState.PlainText)
        val legacyOut = (legacyClassified as NotePlainTextFallbackViewState.PlainText).text
        assertTrue(legacyOut.contains(truncatedZh))
        assertEquals(0, legacyOut.split(partialZh).size - 1)

        // L4 folded boundary: a mid-body marker is not a stored notice and still yields a partial
        // preview with exactly one notice (old `contains` semantics dropped the notice).
        val midBody =
            "x".repeat(200_100) + "<p>before</p>" + NoteStoredNotice.TRUNCATED_END_MARKER + "<p>after</p>"
        assertFalse(noteRawHtmlHasStoredTruncationNotice(midBody))
        assertTrue(noteRawHtmlIsPartiallyPreviewed(midBody))
        val midClassified = classifyNotePlainTextFallbackBody(midBody, "plain", english)
        assertEquals(NotePlainTextFallbackViewState.PartialPreview("plain\n\n$partialEn"), midClassified)
        assertEquals(
            1,
            (midClassified as NotePlainTextFallbackViewState.PartialPreview).text.split(partialEn).size - 1
        )

        // L4 folded boundary: an exact "\n"+marker suffix is a stored notice; a >200K row is not
        // partially previewed and classifies as PlainText carrying the localized truncation notice.
        val exactTail = "x".repeat(200_100) + "\n" + NoteStoredNotice.TRUNCATED_END_MARKER
        assertTrue(noteRawHtmlHasStoredTruncationNotice(exactTail))
        assertFalse(noteRawHtmlIsPartiallyPreviewed(exactTail))
        val exactTailText = htmlToSafePlainTextFallback(exactTail, english)
        val exactTailClassified = classifyNotePlainTextFallbackBody(exactTail, exactTailText, english)
        assertTrue(exactTailClassified is NotePlainTextFallbackViewState.PlainText)
        val exactTailOut = (exactTailClassified as NotePlainTextFallbackViewState.PlainText).text
        assertTrue(exactTailOut.contains(truncatedEn))
        assertEquals(0, exactTailOut.split(partialEn).size - 1)
    }

    @Test
    fun classifierReportsLoadFailedForBuildFailuresAndHonorsRetryBudget() {
        val retryPlanAvailable = NoteWebViewRetryState().plan
        val retryPlanExhausted = NoteWebViewRetryState(retryAttemptsUsed = 2).plan
        assertTrue(retryPlanAvailable.canRetry)
        assertFalse(retryPlanExhausted.canRetry)

        val failedAvailable = classifyNotePlainTextFallback(
            rawHtml = "",
            webViewInitFailed = false,
            renderState = NoteRenderUiState(degradedPlainText = "", plainTextFailed = true),
            legacyState = NoteLegacyPlainTextBuildState.Idle,
            retryPlan = retryPlanAvailable,
            strings = chinese
        )
        assertEquals(NotePlainTextFallbackViewState.LoadFailed(canRetry = true), failedAvailable)
        assertNotEquals(NotePlainTextFallbackViewState.Empty, failedAvailable)

        val failedExhausted = classifyNotePlainTextFallback(
            rawHtml = "",
            webViewInitFailed = false,
            renderState = NoteRenderUiState(degradedPlainText = "", plainTextFailed = true),
            legacyState = NoteLegacyPlainTextBuildState.Idle,
            retryPlan = retryPlanExhausted,
            strings = chinese
        )
        assertEquals(NotePlainTextFallbackViewState.LoadFailed(canRetry = false), failedExhausted)
        assertNotEquals(NotePlainTextFallbackViewState.Empty, failedExhausted)

        val pending = classifyNotePlainTextFallback(
            rawHtml = "",
            webViewInitFailed = false,
            renderState = NoteRenderUiState(plainTextPending = true),
            legacyState = NoteLegacyPlainTextBuildState.Idle,
            retryPlan = retryPlanAvailable,
            strings = chinese
        )
        assertEquals(NotePlainTextFallbackViewState.Pending, pending)

        val legacyFailed = classifyNotePlainTextFallback(
            rawHtml = "<p>plain</p>",
            webViewInitFailed = true,
            renderState = NoteRenderUiState(),
            legacyState = NoteLegacyPlainTextBuildState.Failed,
            retryPlan = retryPlanAvailable,
            strings = chinese
        )
        assertEquals(NotePlainTextFallbackViewState.LoadFailed(canRetry = true), legacyFailed)
        assertNotEquals(NotePlainTextFallbackViewState.Empty, legacyFailed)

        val legacyIdle = classifyNotePlainTextFallback(
            rawHtml = "<p>plain</p>",
            webViewInitFailed = true,
            renderState = NoteRenderUiState(),
            legacyState = NoteLegacyPlainTextBuildState.Idle,
            retryPlan = retryPlanAvailable,
            strings = chinese
        )
        assertEquals(NotePlainTextFallbackViewState.Pending, legacyIdle)

        val legacyPending = classifyNotePlainTextFallback(
            rawHtml = "<p>plain</p>",
            webViewInitFailed = true,
            renderState = NoteRenderUiState(),
            legacyState = NoteLegacyPlainTextBuildState.Pending,
            retryPlan = retryPlanAvailable,
            strings = chinese
        )
        assertEquals(NotePlainTextFallbackViewState.Pending, legacyPending)

        val smallDegraded = classifyNotePlainTextFallback(
            rawHtml = "<p>plain</p>",
            webViewInitFailed = false,
            renderState = NoteRenderUiState(degradedPlainText = "plain"),
            legacyState = NoteLegacyPlainTextBuildState.Idle,
            retryPlan = retryPlanAvailable,
            strings = chinese
        )
        assertEquals(NotePlainTextFallbackViewState.PlainText("plain"), smallDegraded)

        val failedZh = chinese[R.string.reader_note_plain_text_load_failed]
        val failedEn = english[R.string.reader_note_plain_text_load_failed]
        assertTrue(failedZh.isNotEmpty())
        assertTrue(failedEn.isNotEmpty())
        assertNotEquals(chinese[R.string.reader_note_web_view_empty_note], failedZh)
        assertNotEquals(english[R.string.reader_note_web_view_empty_note], failedEn)
    }

    @Test
    fun degradedFlagsBlockImageResolutionAndRichRenderForEveryFallbackSource() {
        val degradedGroups = listOf(
            noteRenderDegradationFlags(
                webViewInitFailed = true,
                plainTextPending = false,
                degradedPlainText = null,
                plainTextFailed = false
            ),
            noteRenderDegradationFlags(
                webViewInitFailed = false,
                plainTextPending = true,
                degradedPlainText = null,
                plainTextFailed = false
            ),
            noteRenderDegradationFlags(
                webViewInitFailed = false,
                plainTextPending = false,
                degradedPlainText = "txt",
                plainTextFailed = false
            ),
            noteRenderDegradationFlags(
                webViewInitFailed = false,
                plainTextPending = false,
                degradedPlainText = "",
                plainTextFailed = true
            ),
            noteRenderDegradationFlags(
                webViewInitFailed = false,
                plainTextPending = false,
                degradedPlainText = null,
                plainTextFailed = true
            )
        )
        val noneFlags = noteRenderDegradationFlags(
            webViewInitFailed = false,
            plainTextPending = false,
            degradedPlainText = null,
            plainTextFailed = false
        )
        val rawKeyed = "<p>x</p><img data-attachment-key=\"KEYA0001\">"

        runBlocking {
            for (flags in degradedGroups) {
                assertTrue(flags.isDegraded)
                assertFalse(noteRichRenderAllowed(flags))
                assertFalse(noteImageResolutionAllowed(true, true, flags))

                val service = FakeImageService()
                val session = NoteRenderSession()
                val identity0 = NoteImageStateIdentity(
                    imageService = service,
                    imageRevision = 0L,
                    refreshTick = 0L
                )
                val identities = listOf(
                    identity0,
                    identity0.copy(refreshTick = 1L),
                    identity0.copy(imageRevision = 1L, refreshTick = 2L)
                )
                var resolverCalls = 0
                val resolver: suspend (String, NoteImageLocalService?, AppStrings) -> NoteResolvedInlineImages =
                    { _, _, _ ->
                        resolverCalls++
                        NoteResolvedInlineImages.EMPTY
                    }

                for (identity in identities) {
                    val resolved = resolveNoteInlineImagesForView(
                        rawHtml = rawKeyed,
                        rawMayReferenceImages = true,
                        imageService = service,
                        strings = chinese,
                        flags = flags,
                        session = session,
                        identity = identity,
                        resolver = resolver
                    )
                    assertNull(resolved)
                }

                assertTrue(
                    "degraded flags must not scan or resolve image keys: ${service.calls}",
                    service.calls.isEmpty()
                )
                assertEquals(0, resolverCalls)
            }
        }

        assertTrue(noteImageResolutionAllowed(true, true, noneFlags))
        assertFalse(noteImageResolutionAllowed(false, true, noneFlags))
        assertFalse(noteImageResolutionAllowed(true, false, noneFlags))
    }

    @Test
    fun nonDegradedResolutionRunsAndRetryExitRecovers() {
        val rawKeyed = "<p>x</p><img data-attachment-key=\"KEYA0001\">"
        val noneFlags = noteRenderDegradationFlags(
            webViewInitFailed = false,
            plainTextPending = false,
            degradedPlainText = null,
            plainTextFailed = false
        )
        val degradedFlags = noteRenderDegradationFlags(
            webViewInitFailed = true,
            plainTextPending = false,
            degradedPlainText = null,
            plainTextFailed = false
        )
        val service = FakeImageService()
        val session = NoteRenderSession()
        val identity0 = NoteImageStateIdentity(imageService = service, imageRevision = 0L, refreshTick = 0L)
        val identity1 = identity0.copy(refreshTick = 1L)
        val identity2 = identity0.copy(imageRevision = 1L, refreshTick = 2L)

        runBlocking {
            val first = resolveNoteInlineImagesForView(
                rawHtml = rawKeyed,
                rawMayReferenceImages = true,
                imageService = service,
                strings = chinese,
                flags = noneFlags,
                session = session,
                identity = identity0
            )
            assertNotNull(first)
            assertEquals(listOf(listOf("KEYA0001")), service.calls)

            val callsBeforeDegraded = service.calls.size
            for (identity in listOf(identity0, identity1, identity2)) {
                val degraded = resolveNoteInlineImagesForView(
                    rawHtml = rawKeyed,
                    rawMayReferenceImages = true,
                    imageService = service,
                    strings = chinese,
                    flags = degradedFlags,
                    session = session,
                    identity = identity
                )
                assertNull(degraded)
            }
            assertEquals(0, service.calls.size - callsBeforeDegraded)
            assertEquals(1, service.calls.size)

            val callsBeforeRecovery = service.calls.size
            val recovered = resolveNoteInlineImagesForView(
                rawHtml = rawKeyed,
                rawMayReferenceImages = true,
                imageService = service,
                strings = chinese,
                flags = noneFlags,
                session = session,
                identity = identity2
            )
            assertNotNull(recovered)
            assertEquals(1, service.calls.size - callsBeforeRecovery)
            assertEquals(2, service.calls.size)
            assertEquals(listOf(listOf("KEYA0001"), listOf("KEYA0001")), service.calls)

            val notKeyed = resolveNoteInlineImagesForView(
                rawHtml = rawKeyed,
                rawMayReferenceImages = false,
                imageService = service,
                strings = chinese,
                flags = noneFlags,
                session = session,
                identity = identity2
            )
            assertNull(notKeyed)
            assertEquals(listOf(listOf("KEYA0001"), listOf("KEYA0001")), service.calls)
        }
    }

    @Test
    fun partialPreviewNoticeLocalizesInBothLanguages() {
        val partialZh = chinese[R.string.reader_note_plain_text_partial_preview_notice]
        val partialEn = english[R.string.reader_note_plain_text_partial_preview_notice]
        val raw = "a".repeat(250_000)

        val zhText = htmlToSafePlainTextFallback(raw, chinese)
        val enText = htmlToSafePlainTextFallback(raw, english)
        assertTrue(zhText.endsWith(partialZh))
        assertEquals(1, zhText.split(partialZh).size - 1)
        assertTrue(enText.endsWith(partialEn))
        assertEquals(1, enText.split(partialEn).size - 1)
        assertNotEquals(zhText, enText)

        val retryPlan = NoteWebViewRetryState().plan
        val zhClassified = classifyNotePlainTextFallback(
            rawHtml = raw,
            webViewInitFailed = true,
            renderState = NoteRenderUiState(),
            legacyState = NoteLegacyPlainTextBuildState.Ready(zhText),
            retryPlan = retryPlan,
            strings = chinese
        )
        val enClassified = classifyNotePlainTextFallback(
            rawHtml = raw,
            webViewInitFailed = true,
            renderState = NoteRenderUiState(),
            legacyState = NoteLegacyPlainTextBuildState.Ready(enText),
            retryPlan = retryPlan,
            strings = english
        )
        assertEquals(NotePlainTextFallbackViewState.PartialPreview(zhText), zhClassified)
        assertEquals(NotePlainTextFallbackViewState.PartialPreview(enText), enClassified)
    }

    @Test
    fun effectiveNoteKeySeparatesNotesWithIdenticalContent() {
        val raw = "<p>same</p>"
        val keyA = effectiveNoteKeyFor("NOTE-A", raw)
        val keyB = effectiveNoteKeyFor("NOTE-B", raw)
        val keyNull = effectiveNoteKeyFor(null, raw)
        val keyBlank = effectiveNoteKeyFor("   ", raw)

        assertEquals("NOTE-A", keyA)
        assertEquals("NOTE-B", keyB)
        assertNotEquals(keyA, keyB)
        assertEquals(raw, keyNull)
        assertEquals(raw, keyBlank)
        assertNotEquals(keyA, keyNull)
    }

    private class RecordingAppStrings(
        private val delegate: AppStrings,
        private val threads: MutableList<Thread>
    ) : AppStrings {
        override fun get(id: Int): String {
            threads += Thread.currentThread()
            return delegate[id]
        }

        override fun format(id: Int, vararg args: Any?): String {
            threads += Thread.currentThread()
            return delegate.format(id, *args)
        }

        override fun plural(id: Int, count: Int, vararg args: Any?): String {
            threads += Thread.currentThread()
            return delegate.plural(id, count, *args)
        }
    }

    private class FakeImageService : NoteImageLocalService {
        val calls = mutableListOf<List<String>>()

        override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> {
            calls.add(keys.toList())
            return emptyMap()
        }

        override suspend fun resolveOne(key: String): NoteImageLocalResult =
            error("resolveOne must not be used")
    }
}
