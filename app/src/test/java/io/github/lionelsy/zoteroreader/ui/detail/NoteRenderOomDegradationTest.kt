package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext

/**
 * Green-phase behaviour tests for the P1-5 Part B OOM degradation state machine, resolve-path OOM
 * boundaries and fixed diagnostics (P15 v4 §6.2.1, 20 rows). Pure JVM: every failure is injected
 * through [NoteRenderStages], a fake [NoteImageLocalService] or a throwing [CoroutineDispatcher],
 * so no real large heap or Android/Compose dependency is needed.
 */
class NoteRenderOomDegradationTest {

    private val strings = ResourceFileAppStrings()
    private val rawHtml = """<p>中文正文</p><img alt="pic" data-attachment-key="KEYA0001">"""
    private val keyedRaw = """<p>x</p><img alt="a" data-attachment-key="KEYA0001">"""
    private val key = noteRenderKeyFor(
        rawHtml = rawHtml,
        isDarkTheme = false,
        isCompactPreview = true,
        usePaperBackground = false,
        systemLocale = Locale.US,
        strings = strings,
        imageFingerprint = "FP1"
    )
    private val keyedImages: Map<String, NoteImageLocalResult> = mapOf(
        "KEYA0001" to available("KEYA0001", pngBytes(2, 2))
    )

    @Before
    fun clearDiagnosticsBeforeTest() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @Test
    fun firstOutOfMemoryDropsInlineImagesAndRerendersWithEmptyMap() {
        val limits = NoteImageInlineLimits()
        val calls = mutableListOf<RenderCall>()
        val events = mutableListOf<NoteRenderDegradation>()
        val stages = NoteRenderStages(
            renderHtml = { keyArg, images, limitsArg ->
                calls += RenderCall(keyArg, images, limitsArg)
                if (images.isNotEmpty()) {
                    throw OutOfMemoryError("SENTINEL_STAGE_OOM")
                }
                renderNoteDocument(keyArg, images, limitsArg)
            },
            buildPlainText = { error("plain text must not be used when the image-free retry succeeds") },
            onOutOfMemory = { events += it }
        )

        val result = runBlocking {
            renderNoteDocumentWithFallback(
                key = key,
                inlineImages = keyedImages,
                imageLimits = limits,
                stages = stages
            )
        }

        assertEquals(2, calls.size)
        assertSame(keyedImages, calls[0].inlineImages)
        assertTrue(calls[1].inlineImages.isEmpty())
        assertSame(limits, calls[0].imageLimits)
        assertSame(limits, calls[1].imageLimits)
        assertEquals(listOf(NoteRenderDegradation.IMAGES_DROPPED), events)

        val expected = renderNoteDocument(key, emptyMap(), limits)
        assertTrue("expected a degraded Document, got $result", result is NoteDisplayRenderResult.Document)
        val document = result as NoteDisplayRenderResult.Document
        assertEquals(NoteRenderDegradation.IMAGES_DROPPED, document.degradation)
        assertEquals(NoteDocumentSnapshot(expected, expected.hashCode()), document.snapshot)
        assertEquals(expected, document.html)
        assertEquals(expected.hashCode(), document.contentHash)
        assertTrue(document.html.contains("中文正文"))
        assertTrue(document.html.contains("data-attachment-key"))
        assertTrue(document.html.contains("default-src 'none'"))
        assertFalse(document.html.contains("data:image/"))
    }

    @Test
    fun secondOutOfMemoryBuildsLocalizedPlainTextWithSameContractAsExistingFallback() {
        val calls = mutableListOf<RenderCall>()
        val buildPlainTextCalls = mutableListOf<NoteRenderKey>()
        val events = mutableListOf<NoteRenderDegradation>()
        val stages = NoteRenderStages(
            renderHtml = { keyArg, images, limitsArg ->
                calls += RenderCall(keyArg, images, limitsArg)
                throw OutOfMemoryError("SENTINEL_STAGE_OOM")
            },
            buildPlainText = { keyArg ->
                buildPlainTextCalls += keyArg
                htmlToSafePlainTextFallback(keyArg.rawHtml, keyArg.strings)
            },
            onOutOfMemory = { events += it }
        )

        val result = runBlocking {
            renderNoteDocumentWithFallback(
                key = key,
                inlineImages = keyedImages,
                stages = stages
            )
        }

        assertEquals(2, calls.size)
        assertTrue(calls[0].inlineImages.isNotEmpty())
        assertTrue(calls[1].inlineImages.isEmpty())
        assertEquals(1, buildPlainTextCalls.size)
        assertSame(key, buildPlainTextCalls.single())
        assertEquals(
            listOf(NoteRenderDegradation.IMAGES_DROPPED, NoteRenderDegradation.PLAIN_TEXT),
            events
        )

        val expectedPlain = htmlToSafePlainTextFallback(rawHtml, strings)
        assertTrue("expected PlainText, got $result", result is NoteDisplayRenderResult.PlainText)
        val plain = result as NoteDisplayRenderResult.PlainText
        assertFalse(plain.failed)
        assertEquals(expectedPlain, plain.text)
        assertEquals(expectedPlain.hashCode(), plain.contentHash)
        assertTrue(plain.text.contains("中文正文"))
        assertFalse(plain.text.contains("<p"))
        assertFalse(plain.text.contains("<script"))
        assertFalse(plain.text.contains("data-attachment-key"))
        assertFalse(plain.text.contains("base64"))
    }

    @Test
    fun outOfMemoryWithoutInlineImagesSkipsLevelOneAndGoesToPlainText() {
        val calls = mutableListOf<RenderCall>()
        val buildPlainTextCalls = mutableListOf<NoteRenderKey>()
        val events = mutableListOf<NoteRenderDegradation>()
        val stages = NoteRenderStages(
            renderHtml = { keyArg, images, limitsArg ->
                calls += RenderCall(keyArg, images, limitsArg)
                throw OutOfMemoryError("SENTINEL_STAGE_OOM")
            },
            buildPlainText = { keyArg ->
                buildPlainTextCalls += keyArg
                htmlToSafePlainTextFallback(keyArg.rawHtml, keyArg.strings)
            },
            onOutOfMemory = { events += it }
        )

        val result = runBlocking {
            renderNoteDocumentWithFallback(
                key = key,
                inlineImages = emptyMap(),
                stages = stages
            )
        }

        assertEquals(1, calls.size)
        assertTrue(calls.single().inlineImages.isEmpty())
        assertEquals(1, buildPlainTextCalls.size)
        assertEquals(listOf(NoteRenderDegradation.PLAIN_TEXT), events)
        val expectedPlain = htmlToSafePlainTextFallback(rawHtml, strings)
        assertTrue(result is NoteDisplayRenderResult.PlainText)
        val plain = result as NoteDisplayRenderResult.PlainText
        assertFalse(plain.failed)
        assertEquals(expectedPlain, plain.text)
        assertEquals(expectedPlain.hashCode(), plain.contentHash)
    }

    @Test
    fun outOfMemoryWhileBuildingPlainTextReturnsEmptyTerminalFallback() {
        val calls = mutableListOf<RenderCall>()
        val buildPlainTextCalls = mutableListOf<NoteRenderKey>()
        val events = mutableListOf<NoteRenderDegradation>()
        val stages = NoteRenderStages(
            renderHtml = { keyArg, images, limitsArg ->
                calls += RenderCall(keyArg, images, limitsArg)
                throw OutOfMemoryError("SENTINEL_STAGE_OOM")
            },
            buildPlainText = { keyArg ->
                buildPlainTextCalls += keyArg
                throw OutOfMemoryError("SENTINEL_PLAINTEXT_OOM")
            },
            onOutOfMemory = { events += it }
        )

        val result = runBlocking {
            renderNoteDocumentWithFallback(
                key = key,
                inlineImages = keyedImages,
                stages = stages
            )
        }

        assertEquals(2, calls.size)
        assertEquals(1, buildPlainTextCalls.size)
        assertEquals(
            listOf(
                NoteRenderDegradation.IMAGES_DROPPED,
                NoteRenderDegradation.PLAIN_TEXT,
                NoteRenderDegradation.PLAIN_TEXT_FAILED
            ),
            events
        )
        assertEquals(
            NoteDisplayRenderResult.PlainText(text = "", contentHash = 0, failed = true),
            result
        )
        val terminal = result as NoteDisplayRenderResult.PlainText
        assertEquals("", terminal.text)
        assertEquals(0, terminal.contentHash)
        assertTrue(terminal.failed)
    }

    @Test
    fun plainTextFallbackKeepsXssSafeOutputAndLengthBoundedForHostileRawHtml() {
        try {
            val hostile =
                "<script>alert(1)</script><img onerror=\"x\" src=\"y\">" +
                    "<img src=\"data:image/png;base64,AAAA\">"
            val stages = NoteRenderStages(
                renderHtml = { _, _, _ -> throw OutOfMemoryError("SENTINEL_HOSTILE_OOM") },
                onOutOfMemory = {}
            )
            val hostileKey = key.copy(rawHtml = hostile)
            val result = runBlocking {
                renderNoteDocumentWithFallback(
                    key = hostileKey,
                    inlineImages = emptyMap(),
                    stages = stages
                )
            }
            assertTrue(result is NoteDisplayRenderResult.PlainText)
            val plain = result as NoteDisplayRenderResult.PlainText
            assertFalse(plain.failed)
            assertFalse(plain.text.contains("alert(1)"))
            assertFalse(plain.text.contains("onerror"))
            assertFalse(plain.text.contains("data:image/"))
            assertFalse(plain.text.contains("<script"))
            assertTrue(plain.text.length <= MAX_FALLBACK_PLAIN_CHARS + 2048)
            assertEquals(plain.text.hashCode(), plain.contentHash)

            val longHostile = "<p>hello</p>".repeat(20_000) + hostile
            val longResult = runBlocking {
                renderNoteDocumentWithFallback(
                    key = key.copy(rawHtml = longHostile),
                    inlineImages = emptyMap(),
                    stages = stages
                )
            }
            val longPlain = longResult as NoteDisplayRenderResult.PlainText
            assertFalse(longPlain.failed)
            assertTrue(longPlain.text.length <= MAX_FALLBACK_PLAIN_CHARS + 2048)
            assertFalse(longPlain.text.contains("alert(1)"))
            assertFalse(longPlain.text.contains("onerror"))
            assertFalse(longPlain.text.contains("data:image/"))
            assertFalse(longPlain.text.contains("<script"))

            // The fallback entity-decoding chain is preserved: literal text that looks like a tag
            // is safe only because Compose Text renders it as plain text, never as markup.
            val decoded = htmlToSafePlainTextFallback(
                "<p>&lt;script&gt;alert(1)&lt;/script&gt;</p>",
                strings
            )
            assertTrue(decoded.contains("<script>alert(1)</script>"))
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun plainTextOutcomeHtmlAccessFailsFastInsteadOfReturningEmptyHtml() {
        val plain = NoteDisplayRenderResult.PlainText(text = "plain", contentHash = 7, failed = false)
        val plainFailure = runCatching { plain.html }.exceptionOrNull()
        assertTrue(
            "PlainText.html must fail fast, got $plainFailure",
            plainFailure is IllegalStateException
        )
        assertEquals("plain-text render results have no HTML", plainFailure?.message)

        val failed = NoteDisplayRenderResult.PlainText(text = "", contentHash = 0, failed = true)
        val failedFailure = runCatching { failed.html }.exceptionOrNull()
        assertTrue(
            "failed PlainText.html must fail fast, got $failedFailure",
            failedFailure is IllegalStateException
        )
        assertEquals("plain-text render results have no HTML", failedFailure?.message)
    }

    @Test
    fun cancellationExceptionFromInjectedStagePropagatesSameInstance() {
        val cancellation = CancellationException("cancel-sentinel")

        // Variant 1: injected at renderHtml.
        val renderCalls = mutableListOf<RenderCall>()
        val renderEvents = mutableListOf<NoteRenderDegradation>()
        var renderPlainCalls = 0
        val renderStages = NoteRenderStages(
            renderHtml = { keyArg, images, limitsArg ->
                renderCalls += RenderCall(keyArg, images, limitsArg)
                throw cancellation
            },
            buildPlainText = {
                renderPlainCalls++
                error("buildPlainText must not run when renderHtml throws cancellation")
            },
            onOutOfMemory = { renderEvents += it }
        )
        val caughtFromRender = runBlocking {
            try {
                renderNoteDocumentWithFallback(key = key, inlineImages = keyedImages, stages = renderStages)
                null
            } catch (error: CancellationException) {
                error
            }
        }
        assertSame(cancellation, caughtFromRender)
        assertEquals(1, renderCalls.size)
        assertTrue(renderEvents.isEmpty())
        assertEquals(0, renderPlainCalls)

        // Variant 2a: injected at buildPlainText with images (two HTML attempts first).
        try {
            val imageCalls = mutableListOf<RenderCall>()
            var imagePlainCalls = 0
            val imageEvents = mutableListOf<NoteRenderDegradation>()
            val imageStages = NoteRenderStages(
                renderHtml = { keyArg, images, limitsArg ->
                    imageCalls += RenderCall(keyArg, images, limitsArg)
                    throw OutOfMemoryError("SENTINEL_IMAGE_OOM")
                },
                buildPlainText = {
                    imagePlainCalls++
                    throw cancellation
                },
                onOutOfMemory = {
                    imageEvents += it
                    recordNoteRenderOutOfMemory(it)
                }
            )
            val caughtFromImagePlainText = runBlocking {
                try {
                    renderNoteDocumentWithFallback(key = key, inlineImages = keyedImages, stages = imageStages)
                    null
                } catch (error: CancellationException) {
                    error
                }
            }
            assertSame(cancellation, caughtFromImagePlainText)
            assertEquals(2, imageCalls.size)
            assertEquals(
                listOf(NoteRenderDegradation.IMAGES_DROPPED, NoteRenderDegradation.PLAIN_TEXT),
                imageEvents
            )
            assertEquals(1, imagePlainCalls)
            assertNoPlainTextFailedDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // Variant 2b: injected at buildPlainText with no images (one HTML attempt).
        try {
            val plainCalls = mutableListOf<RenderCall>()
            var plainBuildCalls = 0
            val plainEvents = mutableListOf<NoteRenderDegradation>()
            val plainStages = NoteRenderStages(
                renderHtml = { keyArg, images, limitsArg ->
                    plainCalls += RenderCall(keyArg, images, limitsArg)
                    throw OutOfMemoryError("SENTINEL_IMAGE_OOM")
                },
                buildPlainText = {
                    plainBuildCalls++
                    throw cancellation
                },
                onOutOfMemory = {
                    plainEvents += it
                    recordNoteRenderOutOfMemory(it)
                }
            )
            val caughtFromPlain = runBlocking {
                try {
                    renderNoteDocumentWithFallback(
                        key = key,
                        inlineImages = emptyMap(),
                        stages = plainStages
                    )
                    null
                } catch (error: CancellationException) {
                    error
                }
            }
            assertSame(cancellation, caughtFromPlain)
            assertEquals(1, plainCalls.size)
            assertEquals(listOf(NoteRenderDegradation.PLAIN_TEXT), plainEvents)
            assertEquals(1, plainBuildCalls)
            assertNoPlainTextFailedDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun otherErrorsFromInjectedStagesPropagateSameInstance() {
        val errors: List<Throwable> = listOf(
            AssertionError("boom"),
            StackOverflowError("stack"),
            IllegalStateException("x")
        )
        for (injected in errors) {
            // Variant 1: injected at renderHtml.
            val renderCalls = mutableListOf<RenderCall>()
            var renderPlainCalls = 0
            val renderEvents = mutableListOf<NoteRenderDegradation>()
            val renderStages = NoteRenderStages(
                renderHtml = { keyArg, images, limitsArg ->
                    renderCalls += RenderCall(keyArg, images, limitsArg)
                    throw injected
                },
                buildPlainText = {
                    renderPlainCalls++
                    error("buildPlainText must not run after a non-OOM render error")
                },
                onOutOfMemory = { renderEvents += it }
            )
            val caughtFromRender = runBlocking {
                try {
                    renderNoteDocumentWithFallback(key = key, inlineImages = keyedImages, stages = renderStages)
                    null
                } catch (error: Throwable) {
                    error
                }
            }
            assertSame(injected, caughtFromRender)
            assertEquals(1, renderCalls.size)
            assertTrue(renderEvents.isEmpty())
            assertEquals(0, renderPlainCalls)

            // Variant 2a: injected at buildPlainText with images.
            try {
                val imageCalls = mutableListOf<RenderCall>()
                var imagePlainCalls = 0
                val imageEvents = mutableListOf<NoteRenderDegradation>()
                val imageStages = NoteRenderStages(
                    renderHtml = { keyArg, images, limitsArg ->
                        imageCalls += RenderCall(keyArg, images, limitsArg)
                        throw OutOfMemoryError("SENTINEL_IMAGE_OOM")
                    },
                    buildPlainText = {
                        imagePlainCalls++
                        throw injected
                    },
                    onOutOfMemory = {
                        imageEvents += it
                        recordNoteRenderOutOfMemory(it)
                    }
                )
                val caughtImage = runBlocking {
                    try {
                        renderNoteDocumentWithFallback(key = key, inlineImages = keyedImages, stages = imageStages)
                        null
                    } catch (error: Throwable) {
                        error
                    }
                }
                assertSame(injected, caughtImage)
                assertEquals(2, imageCalls.size)
                assertEquals(
                    listOf(NoteRenderDegradation.IMAGES_DROPPED, NoteRenderDegradation.PLAIN_TEXT),
                    imageEvents
                )
                assertEquals(1, imagePlainCalls)
                assertNoPlainTextFailedDiagnostic()
            } finally {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
            }

            // Variant 2b: injected at buildPlainText without images.
            try {
                val plainCalls = mutableListOf<RenderCall>()
                var plainBuildCalls = 0
                val plainEvents = mutableListOf<NoteRenderDegradation>()
                val plainStages = NoteRenderStages(
                    renderHtml = { keyArg, images, limitsArg ->
                        plainCalls += RenderCall(keyArg, images, limitsArg)
                        throw OutOfMemoryError("SENTINEL_IMAGE_OOM")
                    },
                    buildPlainText = {
                        plainBuildCalls++
                        throw injected
                    },
                    onOutOfMemory = {
                        plainEvents += it
                        recordNoteRenderOutOfMemory(it)
                    }
                )
                val caughtPlain = runBlocking {
                    try {
                        renderNoteDocumentWithFallback(
                            key = key,
                            inlineImages = emptyMap(),
                            stages = plainStages
                        )
                        null
                    } catch (error: Throwable) {
                        error
                    }
                }
                assertSame(injected, caughtPlain)
                assertEquals(1, plainCalls.size)
                assertEquals(listOf(NoteRenderDegradation.PLAIN_TEXT), plainEvents)
                assertEquals(1, plainBuildCalls)
                assertNoPlainTextFailedDiagnostic()
            } finally {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
            }
        }
    }

    @Test
    fun cancelledJobAfterOutOfMemoryDoesNotRetryOrRecordDiagnostics() {
        try {
            val calls = mutableListOf<RenderCall>()
            val events = mutableListOf<NoteRenderDegradation>()
            var plainCalls = 0
            lateinit var job: Job
            val stages = NoteRenderStages(
                renderHtml = { keyArg, images, limitsArg ->
                    calls += RenderCall(keyArg, images, limitsArg)
                    job.cancel()
                    throw OutOfMemoryError("SENTINEL_CANCEL_OOM")
                },
                buildPlainText = {
                    plainCalls++
                    error("buildPlainText must not run after cancellation")
                },
                onOutOfMemory = {
                    events += it
                    recordNoteRenderOutOfMemory(it)
                }
            )

            runBlocking {
                job = launch(Job()) {
                    renderNoteDocumentWithFallback(
                        key = key,
                        inlineImages = keyedImages,
                        stages = stages
                    )
                }
                job.join()
            }

            assertTrue("the launched render job must end cancelled", job.isCancelled)
            assertEquals(1, calls.size)
            assertTrue(events.isEmpty())
            assertEquals(0, plainCalls)
            assertTrue(
                "no note render diagnostic may be recorded after cancellation, got: " +
                    SafeCrashRecorder.getRecentNonFatals(),
                SafeCrashRecorder.getRecentNonFatals().none { it.contains("note_render_") }
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun diagnosticOutOfMemoryDoesNotPreventFallback() {
        val calls = mutableListOf<RenderCall>()
        val events = mutableListOf<NoteRenderDegradation>()
        val stages = NoteRenderStages(
            renderHtml = { keyArg, images, limitsArg ->
                calls += RenderCall(keyArg, images, limitsArg)
                if (images.isNotEmpty()) {
                    throw OutOfMemoryError("SENTINEL_STAGE_OOM")
                }
                renderNoteDocument(keyArg, images, limitsArg)
            },
            onOutOfMemory = {
                events += it
                throw OutOfMemoryError("SENTINEL_DIAG_OOM")
            }
        )

        val result = runBlocking {
            renderNoteDocumentWithFallback(
                key = key,
                inlineImages = keyedImages,
                stages = stages
            )
        }

        assertTrue(result is NoteDisplayRenderResult.Document)
        val document = result as NoteDisplayRenderResult.Document
        assertEquals(NoteRenderDegradation.IMAGES_DROPPED, document.degradation)
        assertEquals(2, calls.size)
        assertEquals(listOf(NoteRenderDegradation.IMAGES_DROPPED), events)
    }

    @Test
    fun degradationDiagnosticsUseFixedTagsAndNeverLeakSentinels() {
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            val sentinelOom =
                "SENTINEL_OOM_BODY Bearer SECRET /data/user/0/SENTINEL_PATH KEYA0001"
            val sentinelRaw =
                "<p>SENTINEL_RAW_BODY 中文</p><img alt=\"SENTINEL_ALT\" data-attachment-key=\"KEYA0001\">"
            val sentinelKey = noteRenderKeyFor(
                rawHtml = sentinelRaw,
                isDarkTheme = false,
                isCompactPreview = true,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = strings,
                imageFingerprint = "SENTINEL_FP"
            )
            val sentinelImages = mapOf(
                "KEYA0001" to available("KEYA0001", pngBytes(2, 2))
            )

            // Scenario 1: level one succeeds (T1).
            val levelOneStages = NoteRenderStages(
                renderHtml = { keyArg, images, limitsArg ->
                    if (images.isNotEmpty()) throw OutOfMemoryError(sentinelOom)
                    renderNoteDocument(keyArg, images, limitsArg)
                }
            )
            val levelOne = runBlocking {
                renderNoteDocumentWithFallback(
                    key = sentinelKey,
                    inlineImages = sentinelImages,
                    stages = levelOneStages
                )
            }
            assertTrue(levelOne is NoteDisplayRenderResult.Document)

            // Scenario 2: level two builds real plain text (T1 + T2).
            val levelTwoStages = NoteRenderStages(
                renderHtml = { _, _, _ -> throw OutOfMemoryError(sentinelOom) }
            )
            val levelTwo = runBlocking {
                renderNoteDocumentWithFallback(
                    key = sentinelKey,
                    inlineImages = sentinelImages,
                    stages = levelTwoStages
                )
            }
            assertTrue(levelTwo is NoteDisplayRenderResult.PlainText)

            // Scenario 3: plain-text building also OOMs (T1 + T2 + T3).
            val failedStages = NoteRenderStages(
                renderHtml = { _, _, _ -> throw OutOfMemoryError(sentinelOom) },
                buildPlainText = { throw OutOfMemoryError(sentinelOom) }
            )
            val terminal = runBlocking {
                renderNoteDocumentWithFallback(
                    key = sentinelKey,
                    inlineImages = sentinelImages,
                    stages = failedStages
                )
            }
            assertTrue(terminal is NoteDisplayRenderResult.PlainText)
            assertTrue((terminal as NoteDisplayRenderResult.PlainText).failed)

            val diagnostics = SafeCrashRecorder.getRecentNonFatals()
            assertFixedOomDiagnostic(
                diagnostics,
                TAG_IMAGES_DROPPED,
                FIXED_IMAGES_DROPPED
            )
            assertFixedOomDiagnostic(
                diagnostics,
                TAG_PLAIN_TEXT,
                FIXED_PLAIN_TEXT
            )
            assertFixedOomDiagnostic(
                diagnostics,
                TAG_PLAIN_TEXT_FAILED,
                FIXED_PLAIN_TEXT_FAILED
            )
            assertTrue(
                "diagnostics must never leak sentinel context: $diagnostics",
                diagnostics.none { entry ->
                    entry.contains("SENTINEL_") ||
                        entry.contains("KEYA0001") ||
                        entry.contains("/data/") ||
                        entry.contains("Bearer") ||
                        entry.contains("中文")
                }
            )
            assertTrue(
                "each diagnostic entry must stay bounded: ${diagnostics.map { it.length }}",
                diagnostics.all { it.length <= MAX_DIAGNOSTIC_ENTRY_CHARS }
            )
            assertTrue(
                "six recorded entries must stay within the bounded ring: ${diagnostics.size}",
                diagnostics.size <= MAX_NON_FATAL_HISTORY
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun diagnosticOutOfMemoryDuringResolutionStillDegradesToEmpty() {
        try {
            val service = FakeImageService(OutOfMemoryError("SENTINEL_RESOLVE_OOM"))
            val result = runBlocking {
                resolveNoteInlineImages(
                    rawHtml = keyedRaw,
                    imageService = service,
                    strings = strings,
                    onOutOfMemory = { throw OutOfMemoryError("SENTINEL_DIAG") }
                )
            }
            assertTrue(result.results.isEmpty())
            assertEquals("", result.fingerprint)
            assertTrue(SafeCrashRecorder.getRecentNonFatals().isEmpty())

            val assertion = AssertionError("boom")
            val caught = runBlocking {
                try {
                    resolveNoteInlineImages(
                        rawHtml = keyedRaw,
                        imageService = service,
                        strings = strings,
                        onOutOfMemory = { throw assertion }
                    )
                    null
                } catch (error: AssertionError) {
                    error
                }
            }
            assertSame(assertion, caught)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun dispatchOutOfMemoryDuringResolveForRenderDegradesToEmptyWithFixedDiagnostic() {
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            val dispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    throw OutOfMemoryError("SENTINEL_DISPATCH_OOM")
                }
            }
            val result = runBlocking {
                resolveNoteInlineImagesForRender(
                    rawHtml = keyedRaw,
                    imageService = AvailableImageService(keyedImages),
                    strings = strings,
                    dispatcher = dispatcher
                )
            }
            assertTrue(
                "dispatch OOM must degrade to an empty resolution, got $result",
                result.results.isEmpty()
            )
            assertEquals("", result.fingerprint)

            val diagnostics = SafeCrashRecorder.getRecentNonFatals()
            val matching = diagnostics.filter { entry ->
                entry.contains("[note_image_resolve_oom]") &&
                    entry.contains(
                        "java.lang.OutOfMemoryError: note image resolution degraded: no inline images"
                    )
            }
            assertEquals(
                "dispatch OOM must record the fixed T4 diagnostic exactly once, got $diagnostics",
                1,
                matching.size
            )
            assertTrue(
                "diagnostics must never leak the dispatch sentinel: $diagnostics",
                diagnostics.none { it.contains("SENTINEL_") }
            )
            assertTrue(
                "each diagnostic entry must stay bounded, got ${diagnostics.map { it.length }}",
                diagnostics.all { it.length <= MAX_DIAGNOSTIC_ENTRY_CHARS }
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun dispatchOutOfMemoryDiagnosticFailureStillReturnsEmpty() {
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            val dispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    throw OutOfMemoryError("SENTINEL_DISPATCH_OOM")
                }
            }
            val result = runBlocking {
                resolveNoteInlineImagesForRender(
                    rawHtml = keyedRaw,
                    imageService = AvailableImageService(keyedImages),
                    strings = strings,
                    dispatcher = dispatcher,
                    onOutOfMemory = { throw OutOfMemoryError("SENTINEL_DIAG_OOM") }
                )
            }
            assertTrue(result.results.isEmpty())
            assertEquals("", result.fingerprint)
            assertTrue(SafeCrashRecorder.getRecentNonFatals().isEmpty())

            // Inner resolution boundary shares the same best-effort helper.
            val innerResult = runBlocking {
                resolveNoteInlineImages(
                    rawHtml = keyedRaw,
                    imageService = FakeImageService(OutOfMemoryError("SENTINEL_RESOLVE_OOM")),
                    strings = strings,
                    onOutOfMemory = { throw OutOfMemoryError("SENTINEL_DIAG_OOM") }
                )
            }
            assertTrue(innerResult.results.isEmpty())
            assertEquals("", innerResult.fingerprint)
            assertTrue(SafeCrashRecorder.getRecentNonFatals().isEmpty())
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun cancellationPropagatesThroughResolveForRender() {
        try {
            // Cancellation injected by the dispatcher must not be swallowed by the outer OOM catch.
            val dispatchCancellation = CancellationException("SENTINEL_CANCEL_DISPATCH")
            val cancellingDispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    throw dispatchCancellation
                }
            }
            val caughtFromDispatch = runBlocking {
                try {
                    resolveNoteInlineImagesForRender(
                        rawHtml = keyedRaw,
                        imageService = AvailableImageService(keyedImages),
                        strings = strings,
                        dispatcher = cancellingDispatcher
                    )
                    null
                } catch (error: CancellationException) {
                    error
                }
            }
            assertNotNull(caughtFromDispatch)
            assertTrue(caughtFromDispatch is CancellationException)
            assertEquals("SENTINEL_CANCEL_DISPATCH", caughtFromDispatch?.message)
            assertTrue(
                "cancellation must not record T4, got ${SafeCrashRecorder.getRecentNonFatals()}",
                SafeCrashRecorder.getRecentNonFatals().none { it.contains("note_image_resolve_oom") }
            )

            // A job cancelled while dispatching: the OOM catch's ensureActive() must surface the
            // cancellation before any diagnostic or EMPTY result.
            var caughtAfterCancel: Throwable? = null
            lateinit var job: Job
            val cancelThenOomDispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    job.cancel()
                    throw OutOfMemoryError("SENTINEL_DISPATCH_OOM_AFTER_CANCEL")
                }
            }
            runBlocking {
                job = launch(Job()) {
                    try {
                        resolveNoteInlineImagesForRender(
                            rawHtml = keyedRaw,
                            imageService = AvailableImageService(keyedImages),
                            strings = strings,
                            dispatcher = cancelThenOomDispatcher
                        )
                        caughtAfterCancel = null
                    } catch (error: CancellationException) {
                        caughtAfterCancel = error
                    }
                }
                job.join()
            }
            assertTrue(
                "expected CancellationException after cancel+OOM, got $caughtAfterCancel",
                caughtAfterCancel is CancellationException
            )
            assertTrue(
                "cancelled OOM must not record T4, got ${SafeCrashRecorder.getRecentNonFatals()}",
                SafeCrashRecorder.getRecentNonFatals().none { it.contains("note_image_resolve_oom") }
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun existingNonOomDirectCallsUnchanged() {
        try {
            val assertion = AssertionError("boom")
            val caughtAssertion = runBlocking {
                try {
                    resolveNoteInlineImages(
                        rawHtml = keyedRaw,
                        imageService = FakeImageService(assertion),
                        strings = strings
                    )
                    null
                } catch (error: AssertionError) {
                    error
                }
            }
            assertSame(assertion, caughtAssertion)

            val cancellation = CancellationException("SENTINEL_DIRECT_CANCEL")
            val caughtCancellation = runBlocking {
                try {
                    resolveNoteInlineImages(
                        rawHtml = keyedRaw,
                        imageService = FakeImageService(cancellation),
                        strings = strings
                    )
                    null
                } catch (error: CancellationException) {
                    error
                }
            }
            assertSame(cancellation, caughtCancellation)
            assertTrue(
                "non-OOM direct calls must not record T4, got ${SafeCrashRecorder.getRecentNonFatals()}",
                SafeCrashRecorder.getRecentNonFatals().none { it.contains("note_image_resolve_oom") }
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun degradedRenderStagesRunOffCallerThreadOnDefaultDispatcher() {
        val callerThread = Thread.currentThread()
        val observedThreads = CopyOnWriteArrayList<Thread>()
        val recordingStrings = RecordingAppStrings(strings, observedThreads)
        val recordingKey = key.copy(strings = recordingStrings)

        // Level one: first attempt OOMs, image-free re-render runs real renderNoteDocument.
        val levelOneStages = NoteRenderStages(
            renderHtml = { keyArg, images, limitsArg ->
                if (images.isNotEmpty()) throw OutOfMemoryError("SENTINEL_WORKER_OOM")
                renderNoteDocument(keyArg, images, limitsArg)
            },
            onOutOfMemory = {}
        )
        val levelOne = runBlocking {
            renderNoteDocumentForDisplay(
                key = recordingKey,
                inlineImages = keyedImages,
                stages = levelOneStages
            )
        }
        assertTrue(levelOne is NoteDisplayRenderResult.Document)
        assertEquals(NoteRenderDegradation.IMAGES_DROPPED, (levelOne as NoteDisplayRenderResult.Document).degradation)
        val levelOneThreads = observedThreads.toList()
        assertTrue("level one must access strings", levelOneThreads.isNotEmpty())
        assertTrue(
            "level one strings access must stay off the caller thread: ${levelOneThreads.map { it.name }}",
            levelOneThreads.all { it !== callerThread }
        )
        assertTrue(
            "level one must run on the Default dispatcher: ${levelOneThreads.map { it.name }}",
            levelOneThreads.all {
                it.name.substringBefore(" @coroutine").startsWith("DefaultDispatcher-worker")
            }
        )

        // Level two: both HTML attempts OOM, real buildPlainText runs on the Default dispatcher.
        observedThreads.clear()
        val levelTwoStages = NoteRenderStages(
            renderHtml = { _, _, _ -> throw OutOfMemoryError("SENTINEL_WORKER_OOM") },
            onOutOfMemory = {}
        )
        val levelTwo = runBlocking {
            renderNoteDocumentForDisplay(
                key = recordingKey,
                inlineImages = keyedImages,
                stages = levelTwoStages
            )
        }
        assertTrue(levelTwo is NoteDisplayRenderResult.PlainText)
        assertFalse((levelTwo as NoteDisplayRenderResult.PlainText).failed)
        val levelTwoThreads = observedThreads.toList()
        assertTrue("level two must access strings", levelTwoThreads.isNotEmpty())
        assertTrue(
            "level two strings access must stay off the caller thread: ${levelTwoThreads.map { it.name }}",
            levelTwoThreads.all { it !== callerThread }
        )
        assertTrue(
            "level two must run on the Default dispatcher: ${levelTwoThreads.map { it.name }}",
            levelTwoThreads.all {
                it.name.substringBefore(" @coroutine").startsWith("DefaultDispatcher-worker")
            }
        )
    }

    @Test
    fun renderDisplayResultExposesLegacyHtmlAndPrecomputedHashForDocuments() {
        val result = runBlocking {
            renderNoteDocumentForDisplay(key = key, inlineImages = keyedImages)
        }
        val expected = renderNoteDocument(key, keyedImages, NoteImageInlineLimits())
        assertTrue("expected Document, got $result", result is NoteDisplayRenderResult.Document)
        val document = result as NoteDisplayRenderResult.Document
        assertEquals(NoteRenderDegradation.NONE, document.degradation)
        assertEquals(expected, document.html)
        assertEquals(expected.hashCode(), document.contentHash)
        assertEquals(NoteDocumentSnapshot(expected, expected.hashCode()), document.snapshot)
        assertTrue(document.html.contains("data:image/png;base64,"))
    }

    @Test
    fun injectedStagesReceiveExactArgumentsAndLimits() {
        val limits = NoteImageInlineLimits(maxImages = 3)
        val renderCalls = mutableListOf<RenderCall>()
        val buildPlainTextCalls = mutableListOf<NoteRenderKey>()
        val events = mutableListOf<NoteRenderDegradation>()
        var failFirstImageAttempt = true
        val stages = NoteRenderStages(
            renderHtml = { keyArg, images, limitsArg ->
                renderCalls += RenderCall(keyArg, images, limitsArg)
                if (failFirstImageAttempt && images.isNotEmpty()) {
                    failFirstImageAttempt = false
                    throw OutOfMemoryError("SENTINEL_ARG_OOM")
                }
                renderNoteDocument(keyArg, images, limitsArg)
            },
            buildPlainText = { keyArg ->
                buildPlainTextCalls += keyArg
                "unused"
            },
            onOutOfMemory = { events += it }
        )
        val result = runBlocking {
            renderNoteDocumentWithFallback(
                key = key,
                inlineImages = keyedImages,
                imageLimits = limits,
                stages = stages
            )
        }
        assertTrue(result is NoteDisplayRenderResult.Document)
        assertEquals(2, renderCalls.size)
        assertSame(key, renderCalls[0].key)
        assertEquals("FP1", renderCalls[0].key.imageFingerprint)
        assertSame(keyedImages, renderCalls[0].inlineImages)
        assertSame(limits, renderCalls[0].imageLimits)
        assertSame(key, renderCalls[1].key)
        assertTrue(renderCalls[1].inlineImages.isEmpty())
        assertSame(limits, renderCalls[1].imageLimits)
        assertTrue(buildPlainTextCalls.isEmpty())
        assertEquals(listOf(NoteRenderDegradation.IMAGES_DROPPED), events)

        // No-image run: buildPlainText receives the original key with its fingerprint intact.
        val renderCallsNoImage = mutableListOf<RenderCall>()
        val plainKeys = mutableListOf<NoteRenderKey>()
        val noImageStages = NoteRenderStages(
            renderHtml = { keyArg, images, limitsArg ->
                renderCallsNoImage += RenderCall(keyArg, images, limitsArg)
                throw OutOfMemoryError("SENTINEL_ARG_OOM_2")
            },
            buildPlainText = { keyArg ->
                plainKeys += keyArg
                htmlToSafePlainTextFallback(keyArg.rawHtml, keyArg.strings)
            },
            onOutOfMemory = {}
        )
        val noImageResult = runBlocking {
            renderNoteDocumentWithFallback(
                key = key,
                inlineImages = emptyMap(),
                imageLimits = limits,
                stages = noImageStages
            )
        }
        assertTrue(noImageResult is NoteDisplayRenderResult.PlainText)
        assertEquals(1, renderCallsNoImage.size)
        assertSame(key, renderCallsNoImage[0].key)
        assertTrue(renderCallsNoImage[0].inlineImages.isEmpty())
        assertSame(limits, renderCallsNoImage[0].imageLimits)
        assertEquals(1, plainKeys.size)
        assertSame(key, plainKeys[0])
        assertEquals("FP1", plainKeys[0].imageFingerprint)
    }

    @Test
    fun loadOutOfMemoryPlainTextBuilderRunsOffMainAndTerminatesOnOutOfMemory() {
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            val callerThread = Thread.currentThread()
            val observedThreads = CopyOnWriteArrayList<Thread>()
            val normalStages = NoteRenderStages(
                buildPlainText = { keyArg ->
                    observedThreads += Thread.currentThread()
                    "plain body for ${keyArg.rawHtml}"
                }
            )
            val normal = runBlocking {
                buildNotePlainTextForLoadOutOfMemory(key = key, stages = normalStages)
            }
            val expectedText = "plain body for ${key.rawHtml}"
            assertFalse(normal.failed)
            assertEquals(expectedText, normal.text)
            assertEquals(expectedText.hashCode(), normal.contentHash)
            assertTrue(observedThreads.isNotEmpty())
            assertTrue(
                "plain-text build must stay off the caller thread: ${observedThreads.map { it.name }}",
                observedThreads.all { it !== callerThread }
            )
            assertTrue(
                "plain-text build must run on the Default dispatcher: ${observedThreads.map { it.name }}",
                observedThreads.all {
                    it.name.substringBefore(" @coroutine").startsWith("DefaultDispatcher-worker")
                }
            )

            val terminal = runBlocking {
                buildNotePlainTextForLoadOutOfMemory(
                    key = key,
                    stages = NoteRenderStages(
                        buildPlainText = { throw OutOfMemoryError("SENTINEL_LOAD_PLAINTEXT_OOM") }
                    )
                )
            }
            assertTrue(terminal.failed)
            assertEquals("", terminal.text)
            assertEquals(0, terminal.contentHash)
            val diagnostics = SafeCrashRecorder.getRecentNonFatals()
            assertFixedOomDiagnostic(
                diagnostics,
                TAG_PLAIN_TEXT_FAILED,
                FIXED_PLAIN_TEXT_FAILED
            )
            assertTrue(
                "diagnostics must never leak the OOM sentinel: $diagnostics",
                diagnostics.none { it.contains("SENTINEL_") }
            )

            SafeCrashRecorder.clearRecentNonFatalsForTest()
            val cancellation = CancellationException("SENTINEL_LOAD_CE")
            val caughtCancellation = runBlocking {
                try {
                    buildNotePlainTextForLoadOutOfMemory(
                        key = key,
                        stages = NoteRenderStages(buildPlainText = { throw cancellation })
                    )
                    null
                } catch (error: CancellationException) {
                    error
                }
            }
            assertTrue(caughtCancellation is CancellationException)
            assertEquals("SENTINEL_LOAD_CE", caughtCancellation?.message)

            val assertion = AssertionError("boom")
            val caughtAssertion = runBlocking {
                try {
                    buildNotePlainTextForLoadOutOfMemory(
                        key = key,
                        stages = NoteRenderStages(buildPlainText = { throw assertion })
                    )
                    null
                } catch (error: AssertionError) {
                    error
                }
            }
            assertTrue(
                "AssertionError must propagate across withContext, got $caughtAssertion",
                caughtAssertion is AssertionError && caughtAssertion.message == "boom"
            )
            assertTrue(
                "CE/AssertionError must not record T3, got ${SafeCrashRecorder.getRecentNonFatals()}",
                SafeCrashRecorder.getRecentNonFatals().none {
                    it.contains("note_render_oom_plain_text_failed")
                }
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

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

    private fun assertNoPlainTextFailedDiagnostic() {
        assertTrue(
            "injected cancellation/error must not record T3, got ${SafeCrashRecorder.getRecentNonFatals()}",
            SafeCrashRecorder.getRecentNonFatals().none {
                it.contains("[note_render_oom_plain_text_failed]")
            }
        )
    }

    private fun available(
        key: String,
        bytes: ByteArray,
        mime: NoteImageMime = NoteImageMime.PNG,
        width: Int = 2,
        height: Int = 2
    ): NoteImageLocalResult.Available = NoteImageLocalResult.Available(
        attachmentKey = key,
        source = NoteImageLocalSource.DIRECT_MIRROR,
        mimeType = mime,
        bytes = bytes,
        width = width,
        height = height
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

    private data class RenderCall(
        val key: NoteRenderKey,
        val inlineImages: Map<String, NoteImageLocalResult>,
        val imageLimits: NoteImageInlineLimits
    )

    private class FakeImageService(private val failure: Throwable) : NoteImageLocalService {
        override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> =
            throw failure

        override suspend fun resolveOne(key: String): NoteImageLocalResult =
            error("resolveOne must not be used")
    }

    private class AvailableImageService(
        private val result: Map<String, NoteImageLocalResult>
    ) : NoteImageLocalService {
        override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> =
            result

        override suspend fun resolveOne(key: String): NoteImageLocalResult =
            error("resolveOne must not be used")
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

    private companion object {
        const val TAG_IMAGES_DROPPED = "note_render_oom_images"
        const val FIXED_IMAGES_DROPPED = "note render degraded: inline images dropped"
        const val TAG_PLAIN_TEXT = "note_render_oom_plain_text"
        const val FIXED_PLAIN_TEXT = "note render degraded: plain text fallback"
        const val TAG_PLAIN_TEXT_FAILED = "note_render_oom_plain_text_failed"
        const val FIXED_PLAIN_TEXT_FAILED = "note render degraded: plain text unavailable"
        const val MAX_DIAGNOSTIC_ENTRY_CHARS = 300
        const val MAX_NON_FATAL_HISTORY = 5
    }
}
