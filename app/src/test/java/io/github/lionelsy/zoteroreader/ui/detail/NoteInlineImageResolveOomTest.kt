package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JVM behaviour tests for note inline image resolution when the local image service fails:
 * an [OutOfMemoryError] must degrade to an empty resolution with one sanitized fixed diagnostic,
 * while other errors, cancellation and ordinary exceptions keep their existing
 * propagation/degradation contract. The service is injected, so the whole call chain runs on the
 * test thread in [runBlocking] and needs no real large heap.
 */
class NoteInlineImageResolveOomTest {

    private val strings = ResourceFileAppStrings()
    private val keyedRaw = """<p>x</p><img alt="a" data-attachment-key="KEYA0001">"""

    @Before
    fun clearRecentNonFatalsBeforeTest() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @Test
    fun outOfMemoryDuringResolutionDegradesToEmptyAndRecordsSanitizedDiagnostic() {
        try {
            val service = FakeImageService(OutOfMemoryError("SENTINEL_RESOLVE_OOM"))

            val result = runBlocking {
                resolveNoteInlineImages(keyedRaw, service, strings)
            }

            assertTrue(
                "an OOM during image resolution must degrade to no inline images",
                result.results.isEmpty()
            )
            assertEquals(
                "a degraded resolution must carry an empty fingerprint",
                "",
                result.fingerprint
            )

            val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()
            val oomDiagnostic = recentNonFatals.firstOrNull { entry ->
                entry.contains("[note_image_resolve_oom]") &&
                    entry.contains(FIXED_OOM_DIAGNOSTIC_MESSAGE)
            }
            assertNotNull(
                "expected a fixed note_image_resolve_oom diagnostic, got $recentNonFatals",
                oomDiagnostic
            )
            assertTrue(
                "diagnostics must never leak the original sentinel error, got $recentNonFatals",
                recentNonFatals.none { it.contains("SENTINEL_") }
            )
            assertTrue(
                "each diagnostic entry must stay bounded, got ${recentNonFatals.map { it.length }}",
                recentNonFatals.all { it.length <= MAX_DIAGNOSTIC_ENTRY_CHARS }
            )
            assertTrue(
                "the diagnostic record must stay bounded, got ${recentNonFatals.sumOf { it.length }} chars",
                recentNonFatals.sumOf { it.length } < MAX_TOTAL_DIAGNOSTIC_CHARS
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun nonOutOfMemoryErrorFromServiceStillPropagates() {
        try {
            val thrown = AssertionError("boom")
            val service = FakeImageService(thrown)

            val caught = runBlocking {
                try {
                    resolveNoteInlineImages(keyedRaw, service, strings)
                    null
                } catch (error: AssertionError) {
                    error
                }
            }

            assertNotNull("AssertionError from the image service must propagate", caught)
            assertSame(thrown, caught)
            assertNoDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun cancellationFromServiceStillPropagatesUnchanged() {
        try {
            val thrown = CancellationException("SENTINEL_CANCEL")
            val service = FakeImageService(thrown)

            val caught = runBlocking {
                try {
                    resolveNoteInlineImages(keyedRaw, service, strings)
                    null
                } catch (error: CancellationException) {
                    error
                }
            }

            assertNotNull("CancellationException from the image service must propagate", caught)
            assertSame(thrown, caught)
            assertNoDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun serviceExceptionStillDegradesWithoutOomDiagnostic() {
        try {
            val service = FakeImageService(IllegalStateException("boom"))

            val result = runBlocking {
                resolveNoteInlineImages(keyedRaw, service, strings)
            }

            assertTrue(
                "an ordinary service failure must degrade to no inline images",
                result.results.isEmpty()
            )
            assertEquals(
                "a degraded resolution must carry an empty fingerprint",
                "",
                result.fingerprint
            )
            assertNoDiagnostic()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    private fun assertNoDiagnostic() {
        val recentNonFatals = SafeCrashRecorder.getRecentNonFatals()
        assertTrue(
            "no note_image_resolve_oom diagnostic is expected, got $recentNonFatals",
            recentNonFatals.none { it.contains("note_image_resolve_oom") }
        )
        assertTrue(
            "no diagnostic is expected for this path, got $recentNonFatals",
            recentNonFatals.isEmpty()
        )
    }

    private class FakeImageService(private val failure: Throwable) : NoteImageLocalService {
        override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> {
            throw failure
        }

        override suspend fun resolveOne(key: String): NoteImageLocalResult =
            error("resolveOne must not be used")
    }

    private companion object {
        const val FIXED_OOM_DIAGNOSTIC_MESSAGE =
            "java.lang.OutOfMemoryError: note image resolution degraded: no inline images"

        // P15 §4.8: one SafeCrashRecorder non-fatal entry is a timestamp plus tag, exception class
        // and fixed message (about 260 chars for the note image resolve OOM entry) and the
        // in-memory ring keeps at most 5 entries. Fixed bounds of 512 chars per entry and 4096
        // chars in total leave generous headroom while still catching leaked error text or note HTML.
        const val MAX_DIAGNOSTIC_ENTRY_CHARS = 512
        const val MAX_TOTAL_DIAGNOSTIC_CHARS = 4096
    }
}
