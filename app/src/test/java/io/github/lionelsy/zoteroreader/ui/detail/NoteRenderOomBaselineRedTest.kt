package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Baseline red tests for P1-5 note render OOM degradation (P15 §6.1.2).
 *
 * The four out-of-memory tests fail on baseline `bccf882` because [OutOfMemoryError] escapes
 * [renderNoteDocumentForDisplay]: the first OOM is raised either inside the sanitizer or by the
 * first [AppStrings] read. After the fix the same calls must succeed through the fallback chain
 * (image-free retry, plain-text fallback, empty terminal fallback) and record fixed diagnostics.
 * The three propagation guards must stay green on both baseline and fixed code: only
 * [OutOfMemoryError] is degraded, so cancellation and other errors propagate unchanged with one
 * strings read and no diagnostic.
 *
 * Only symbols already present on baseline `bccf882` are referenced. Results are inspected through
 * `runCatching`, `.html`, `.contentHash` and exception type/message, so this file keeps compiling
 * once `renderNoteDocumentForDisplay` returns the new result type.
 */
class NoteRenderOomBaselineRedTest {

    @Before
    fun clearDiagnosticsBeforeEachTest() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @Test
    fun outOfMemoryWhileReadingInlineImagesMapDegradesToImageFreeDocument() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val fixture = createFixture(failOnCalls = emptySet()) {
                AssertionError("unexpected strings failure in the map OOM test")
            }
            val outcome = runCatching {
                runBlocking {
                    renderNoteDocumentForDisplay(key = fixture.realKey, inlineImages = ThrowingMap())
                }
            }

            assertTrue(
                "OOM from reading the inline images map escaped the render boundary: " +
                    outcome.exceptionOrNull(),
                outcome.isSuccess
            )
            val result = outcome.getOrThrow()
            assertEquals(fixture.expectedNoImage, result.html)
            assertTrue(result.html.contains("中文正文"))
            assertTrue(result.html.contains("data-attachment-key"))
            assertFalse(result.html.contains("data:image/"))
            assertFalse(result.html.contains("SENTINEL_MAP_OOM"))
            assertEquals(fixture.expectedNoImage.hashCode(), result.contentHash)

            val diagnostics = SafeCrashRecorder.getRecentNonFatals()
            assertFixedOomDiagnostic(diagnostics, TAG_IMAGES_DROPPED, FIXED_IMAGES_DROPPED)
            assertNoSentinelDiagnostic(diagnostics)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun outOfMemoryDuringEditorialRenderDegradesToImageFreeDocument() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val fixture = createFixture(failOnCalls = setOf(1)) {
                OutOfMemoryError("SENTINEL_RENDER_OOM")
            }
            val outcome = runCatching {
                runBlocking { renderNoteDocumentForDisplay(fixture.key, fixture.images) }
            }

            assertTrue(
                "render OOM escaped instead of degrading to an image-free document: " +
                    outcome.exceptionOrNull(),
                outcome.isSuccess
            )
            val result = outcome.getOrThrow()
            assertEquals(fixture.expectedNoImage, result.html)
            assertFalse(result.html.contains("data:image/"))
            assertTrue(result.html.contains("data-attachment-key"))
            assertTrue(result.html.contains("中文正文"))
            assertEquals(fixture.expectedNoImage.hashCode(), result.contentHash)

            val diagnostics = SafeCrashRecorder.getRecentNonFatals()
            assertFixedOomDiagnostic(diagnostics, TAG_IMAGES_DROPPED, FIXED_IMAGES_DROPPED)
            assertNoSentinelDiagnostic(diagnostics)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun outOfMemoryInBothRenderAttemptsFallsBackToPlainText() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val fixture = createFixture(failOnCalls = setOf(1, 2)) {
                OutOfMemoryError("SENTINEL_RENDER_OOM")
            }
            val outcome = runCatching {
                runBlocking { renderNoteDocumentForDisplay(fixture.key, fixture.images) }
            }

            assertTrue(
                "render OOM escaped instead of falling back to plain text: " +
                    outcome.exceptionOrNull(),
                outcome.isSuccess
            )
            val result = outcome.getOrThrow()
            assertEquals(fixture.expectedPlain.hashCode(), result.contentHash)

            val htmlFailure = runCatching { result.html }.exceptionOrNull()
            assertTrue(
                "plain-text fallback must fail fast when HTML is requested, got: $htmlFailure",
                htmlFailure is IllegalStateException
            )

            val diagnostics = SafeCrashRecorder.getRecentNonFatals()
            assertFixedOomDiagnostic(diagnostics, TAG_IMAGES_DROPPED, FIXED_IMAGES_DROPPED)
            assertFixedOomDiagnostic(diagnostics, TAG_PLAIN_TEXT, FIXED_PLAIN_TEXT)
            assertDiagnosticOrder(diagnostics, TAG_IMAGES_DROPPED, TAG_PLAIN_TEXT)
            assertNoSentinelDiagnostic(diagnostics)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun outOfMemoryWhileBuildingPlainTextEndsInEmptyTerminalFallback() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val fixture = createFixture(failOnCalls = setOf(1, 2, 3)) {
                OutOfMemoryError("SENTINEL_RENDER_OOM")
            }
            val outcome = runCatching {
                runBlocking { renderNoteDocumentForDisplay(fixture.key, fixture.images) }
            }

            assertTrue(
                "render OOM escaped instead of ending in the empty terminal fallback: " +
                    outcome.exceptionOrNull(),
                outcome.isSuccess
            )
            val result = outcome.getOrThrow()
            assertEquals(0, result.contentHash)

            val htmlFailure = runCatching { result.html }.exceptionOrNull()
            assertTrue(
                "terminal fallback must fail fast when HTML is requested, got: $htmlFailure",
                htmlFailure is IllegalStateException
            )

            val diagnostics = SafeCrashRecorder.getRecentNonFatals()
            assertFixedOomDiagnostic(diagnostics, TAG_IMAGES_DROPPED, FIXED_IMAGES_DROPPED)
            assertFixedOomDiagnostic(diagnostics, TAG_PLAIN_TEXT, FIXED_PLAIN_TEXT)
            assertFixedOomDiagnostic(diagnostics, TAG_PLAIN_TEXT_FAILED, FIXED_PLAIN_TEXT_FAILED)
            assertDiagnosticOrder(diagnostics, TAG_IMAGES_DROPPED, TAG_PLAIN_TEXT)
            assertDiagnosticOrder(diagnostics, TAG_PLAIN_TEXT, TAG_PLAIN_TEXT_FAILED)
            assertNoSentinelDiagnostic(diagnostics)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun cancellationExceptionFromRenderPropagatesUnchanged() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val cancellation = CancellationException("cancel-sentinel")
            val fixture = createFixture(failOnCalls = setOf(1)) { cancellation }
            val caught = runCatching {
                runBlocking { renderNoteDocumentForDisplay(fixture.key, fixture.images) }
            }.exceptionOrNull()

            assertTrue("expected CancellationException, got: $caught", caught is CancellationException)
            assertEquals("cancel-sentinel", caught?.message)
            val diagnostics = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(
                "cancellation must not record note render diagnostics: $diagnostics",
                diagnostics.none { it.contains("note_render_") }
            )
            assertEquals("strings must be read exactly once before cancellation", 1, fixture.flaky.calls)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun assertionErrorFromRenderPropagatesUnchanged() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val fixture = createFixture(failOnCalls = setOf(1)) { AssertionError("boom") }
            val caught = runCatching {
                runBlocking { renderNoteDocumentForDisplay(fixture.key, fixture.images) }
            }.exceptionOrNull()

            assertTrue("expected AssertionError, got: $caught", caught is AssertionError)
            assertEquals("boom", caught?.message)
            val diagnostics = SafeCrashRecorder.getRecentNonFatals()
            assertTrue("unexpected diagnostics: $diagnostics", diagnostics.isEmpty())
            assertEquals("strings must be read exactly once before propagation", 1, fixture.flaky.calls)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun illegalStateExceptionFromRenderPropagates() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            val fixture = createFixture(failOnCalls = setOf(1)) { IllegalStateException("x") }
            val caught = runCatching {
                runBlocking { renderNoteDocumentForDisplay(fixture.key, fixture.images) }
            }.exceptionOrNull()

            assertTrue("expected IllegalStateException, got: $caught", caught is IllegalStateException)
            assertEquals("x", caught?.message)
            val diagnostics = SafeCrashRecorder.getRecentNonFatals()
            assertTrue("unexpected diagnostics: $diagnostics", diagnostics.isEmpty())
            assertEquals("strings must be read exactly once before propagation", 1, fixture.flaky.calls)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    private fun createFixture(failOnCalls: Set<Int>, thrower: (Int) -> Throwable): Fixture =
        Fixture(failOnCalls, thrower)

    private fun assertFixedOomDiagnostic(
        diagnostics: List<String>,
        tag: String,
        fixedMessage: String
    ) {
        assertTrue(
            "expected [$tag] carrying 'java.lang.OutOfMemoryError: $fixedMessage', got: $diagnostics",
            diagnostics.any { entry ->
                entry.contains("[$tag]") &&
                    entry.contains("java.lang.OutOfMemoryError: $fixedMessage")
            }
        )
    }

    private fun assertDiagnosticOrder(
        diagnostics: List<String>,
        firstTag: String,
        secondTag: String
    ) {
        val firstIndex = diagnostics.indexOfFirst { it.contains("[$firstTag]") }
        val secondIndex = diagnostics.indexOfFirst { it.contains("[$secondTag]") }
        assertTrue(
            "expected [$firstTag] before [$secondTag], got: $diagnostics",
            firstIndex >= 0 && secondIndex >= 0 && firstIndex < secondIndex
        )
    }

    private fun assertNoSentinelDiagnostic(diagnostics: List<String>) {
        assertTrue(
            "diagnostics must never contain an injected sentinel: $diagnostics",
            diagnostics.none { it.contains("SENTINEL") }
        )
    }

    /**
     * Fixed-size inline images map whose first read throws. On baseline the first `get` happens in
     * the sanitizer at `collector.inlineImages[rawKey]` (`NoteHtmlSanitizer.kt:747`) and the OOM
     * escapes `renderNoteDocumentForDisplay`.
     *
     * On the fixed path the counting pass runs for every non-empty raw input and enters the
     * sanitizer directly (`measureEditorialBodyChars`); the old `editorialBodyMeasureRequired`
     * pre-check with `values.any { ... }` was removed by F-1. If such a `values.any { ... }`
     * iteration still existed, `entries = emptySet()` would make it return false; the first OOM is
     * still the same sanitizer `get` on `collector.inlineImages[rawKey]`, now caught by the render
     * boundary's OOM catch (`attemptHtml` / state machine), which retries with an empty map.
     */
    private class ThrowingMap : AbstractMap<String, NoteImageLocalResult>() {
        override val size: Int get() = 1

        override fun isEmpty(): Boolean = false

        override fun get(key: String): NoteImageLocalResult =
            throw OutOfMemoryError("SENTINEL_MAP_OOM")

        override val entries: Set<Map.Entry<String, NoteImageLocalResult>> get() = emptySet()
    }

    /**
     * [AppStrings] delegate that injects a failure on selected calls, counted across `get`,
     * `format` and `plural`. Used only for coarse baseline-red assertions and propagation guards;
     * exact stage attribution is covered by the fixed-phase injection tests.
     */
    private class FlakyAppStrings(
        private val delegate: AppStrings,
        private val failOnCalls: Set<Int>,
        private val thrower: (Int) -> Throwable
    ) : AppStrings {
        private val callCount = AtomicInteger(0)

        val calls: Int get() = callCount.get()

        private fun <T> counted(block: () -> T): T {
            val call = callCount.incrementAndGet()
            if (call in failOnCalls) throw thrower(call)
            return block()
        }

        override fun get(id: Int): String = counted { delegate[id] }

        override fun format(id: Int, vararg args: Any?): String = counted { delegate.format(id, *args) }

        override fun plural(id: Int, count: Int, vararg args: Any?): String =
            counted { delegate.plural(id, count, *args) }
    }

    private class Fixture(
        failOnCalls: Set<Int>,
        thrower: (Int) -> Throwable
    ) {
        val rawText: String = RAW_TEXT
        val realStrings = ResourceFileAppStrings()
        val flaky = FlakyAppStrings(realStrings, failOnCalls, thrower)
        val key: NoteRenderKey = noteRenderKeyFor(
            rawHtml = rawText,
            isDarkTheme = false,
            isCompactPreview = true,
            usePaperBackground = false,
            systemLocale = Locale.US,
            strings = flaky,
            imageFingerprint = "FP1"
        )
        val realKey: NoteRenderKey = key.copy(strings = realStrings)
        val images: Map<String, NoteImageLocalResult> = mapOf(
            "KEYA0001" to NoteImageLocalResult.Available(
                attachmentKey = "KEYA0001",
                source = NoteImageLocalSource.DIRECT_MIRROR,
                mimeType = NoteImageMime.PNG,
                bytes = pngBytes(2, 2),
                width = 2,
                height = 2
            )
        )
        val expectedNoImage: String = renderNoteDocument(realKey, emptyMap(), NoteImageInlineLimits())
        val expectedPlain: String = htmlToSafePlainTextFallback(rawText, realStrings)

        private companion object {
            const val RAW_TEXT =
                """<p>中文正文</p><img alt="pic" data-attachment-key="KEYA0001">"""

            fun pngBytes(width: Int, height: Int): ByteArray {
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
        }
    }

    private companion object {
        const val TAG_IMAGES_DROPPED = "note_render_oom_images"
        const val FIXED_IMAGES_DROPPED = "note render degraded: inline images dropped"
        const val TAG_PLAIN_TEXT = "note_render_oom_plain_text"
        const val FIXED_PLAIN_TEXT = "note render degraded: plain text fallback"
        const val TAG_PLAIN_TEXT_FAILED = "note_render_oom_plain_text_failed"
        const val FIXED_PLAIN_TEXT_FAILED = "note render degraded: plain text unavailable"
    }
}
