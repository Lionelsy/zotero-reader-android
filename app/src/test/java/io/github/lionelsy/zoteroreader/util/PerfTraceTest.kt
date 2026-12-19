package io.github.lionelsy.zoteroreader.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * JVM behaviour tests for the zero-dependency performance tracing seam: synchronous sections,
 * suspend sections, first-emission Flow spans, return/exception passthrough, exception-safe trace
 * backends and the debug-only ASCII logging/timing policy.
 */
class PerfTraceTest {

    private class FakeBackend : PerfTraceBackend {
        val events = mutableListOf<String>()
        val logs = mutableListOf<Pair<String, String>>()
        val asyncBegins = mutableListOf<Pair<String, Int>>()
        val asyncEnds = mutableListOf<Pair<String, Int>>()
        private val sectionStack = ArrayDeque<String>()

        var nowNanos = 1_000_000_000L
        var clockReads = 0
        var endCalls = 0
        var beginFailure: Throwable? = null
        var endFailure: Throwable? = null
        var beginAsyncFailure: Throwable? = null
        var endAsyncFailure: Throwable? = null
        var logFailure: Throwable? = null
        var clockFailure: Throwable? = null
        var clockFailureFromRead = Int.MAX_VALUE

        fun advanceNanos(delta: Long) {
            nowNanos += delta
        }

        override fun beginSection(name: String) {
            beginFailure?.let { throw it }
            sectionStack.addLast(name)
            events += "begin:$name"
        }

        override fun endSection() {
            endCalls++
            endFailure?.let { throw it }
            val name = sectionStack.removeLastOrNull() ?: "<empty>"
            events += "end:$name"
        }

        override fun beginAsyncSection(name: String, cookie: Int) {
            beginAsyncFailure?.let { throw it }
            asyncBegins += name to cookie
            events += "beginAsync:$name#$cookie"
        }

        override fun endAsyncSection(name: String, cookie: Int) {
            asyncEnds += name to cookie
            events += "endAsync:$name#$cookie"
            endAsyncFailure?.let { throw it }
        }

        override fun log(tag: String, message: String) {
            logFailure?.let { throw it }
            logs += tag to message
            events += "log:$tag:$message"
        }

        override fun nanoTime(): Long {
            clockReads++
            if (clockReads >= clockFailureFromRead) {
                clockFailure?.let { throw it }
            }
            return nowNanos
        }
    }

    @Test
    fun traceWithPassesValueThroughAndNestsSectionsInLifoOrder() {
        val backend = FakeBackend()
        val result = traceWith("outer.section", true, backend) {
            backend.advanceNanos(2_000_000L)
            traceWith("inner.section", true, backend) {
                backend.advanceNanos(3_000_000L)
                "value"
            }
        }
        assertEquals("value", result)
        assertEquals(
            listOf(
                "begin:outer.section",
                "begin:inner.section",
                "end:inner.section",
                "end:outer.section"
            ),
            backend.events.filter { !it.startsWith("log:") }
        )
        assertEquals(
            listOf(
                "ZoteroPerf" to "inner.section 3ms",
                "ZoteroPerf" to "outer.section 5ms"
            ),
            backend.logs
        )

        val sentinel = Any()
        assertSame(sentinel, traceWith("object.section", true, backend) { sentinel })
    }

    @Test
    fun traceWithPassesTheSameExceptionAndNeverLogsPayloads() {
        val backend = FakeBackend()
        val failure = IllegalStateException("SECRET query token=abc /file/note.pdf")
        val caught = runCatching {
            traceWith("safe.section", true, backend) {
                backend.advanceNanos(7_900_000L)
                throw failure
            }
        }.exceptionOrNull()
        assertSame(failure, caught)
        assertEquals(1, backend.endCalls)
        assertEquals(listOf("ZoteroPerf" to "safe.section 7ms"), backend.logs)
        val message = backend.logs.single().second
        assertFalse(message.contains("SECRET"))
        assertFalse(message.contains("/"))
        assertFalse(message.contains("token"))
    }

    @Test
    fun debugLogUsesSafeNameWholeMillisecondsAndSkipsResultContent() {
        val backend = FakeBackend()
        val result = traceWith("unit.trace[page 2]", true, backend) {
            backend.advanceNanos(1_999_999L)
            "SECRET_RESULT"
        }
        assertEquals("SECRET_RESULT", result)
        assertEquals(2, backend.clockReads)
        assertEquals(listOf("ZoteroPerf" to "unit.trace[page 2] 1ms"), backend.logs)
        assertFalse(backend.logs.single().second.contains("SECRET"))
    }

    @Test
    fun releaseBuildKeepsTraceSectionsButNeverReadsClockOrLogs() {
        val backend = FakeBackend().apply {
            clockFailure = AssertionError("release must not read the clock")
            logFailure = AssertionError("release must not log")
        }
        val value = traceWith("release.section", false, backend) { 42 }
        assertEquals(42, value)
        assertEquals(0, backend.clockReads)
        assertTrue(backend.logs.isEmpty())
        assertEquals(
            listOf("begin:release.section", "end:release.section"),
            backend.events
        )

        val failure = IllegalStateException("boom")
        val caught = runCatching {
            traceWith("release.section", false, backend) { throw failure }
        }.exceptionOrNull()
        assertSame(failure, caught)
        assertEquals(0, backend.clockReads)
        assertTrue(backend.logs.isEmpty())
        assertEquals(2, backend.endCalls)
    }

    @Test
    fun traceBackendFailuresNeverOverrideTheResultOrTheException() {
        val beginFail = FakeBackend().apply {
            beginFailure = IllegalStateException("begin failed")
        }
        assertEquals("ok", traceWith("failing.begin", true, beginFail) { "ok" })
        assertEquals(0, beginFail.endCalls)
        assertTrue(beginFail.logs.isNotEmpty())

        val clockStartFail = FakeBackend().apply {
            clockFailure = IllegalStateException("clock failed")
            clockFailureFromRead = 1
        }
        assertEquals("ok", traceWith("clock.start", true, clockStartFail) { "ok" })
        assertEquals(1, clockStartFail.clockReads)
        assertTrue(clockStartFail.logs.isEmpty())
        assertEquals(1, clockStartFail.endCalls)

        val finishFail = FakeBackend().apply {
            endFailure = IllegalStateException("end failed")
            logFailure = IllegalStateException("log failed")
            clockFailure = IllegalStateException("clock failed")
            clockFailureFromRead = 2
        }
        assertEquals("still ok", traceWith("failing.finish", true, finishFail) { "still ok" })
        assertEquals(1, finishFail.endCalls)
        assertEquals(2, finishFail.clockReads)
        assertTrue(finishFail.logs.isEmpty())

        val exceptionFail = FakeBackend().apply {
            endFailure = IllegalStateException("end failed")
            logFailure = IllegalStateException("log failed")
        }
        val original = IllegalArgumentException("SECRET business failure")
        val caught = runCatching {
            traceWith("failing.exception", true, exceptionFail) { throw original }
        }.exceptionOrNull()
        assertSame(original, caught)
        assertEquals(1, exceptionFail.endCalls)
    }

    @Test
    fun sanitizeSectionNameKeepsSafeAsciiAndNeutralizesUnsafeInput() {
        val safe = "pdf.render_page[page 2,tier STANDARD]"
        assertEquals(safe, sanitizeSectionName(safe))
        assertEquals(
            "https___example.com_a_token_SECRET",
            sanitizeSectionName("https://example.com/a?token=SECRET")
        )
        assertEquals("note __.pdf", sanitizeSectionName("note \u7b14\u8bb0.pdf"))
        assertEquals("a_b_c", sanitizeSectionName("a\nb\tc"))
        assertEquals("name", sanitizeSectionName("  name  "))
        assertEquals("perf", sanitizeSectionName(""))
        assertEquals("perf", sanitizeSectionName("   "))

        val longName = "a".repeat(300)
        val sanitizedLong = sanitizeSectionName(longName)
        assertEquals(127, sanitizedLong.length)
        assertTrue(sanitizedLong.all { it == 'a' })
        assertEquals("b".repeat(126) + "_", sanitizeSectionName("b".repeat(126) + "/"))
        assertEquals(127, sanitizeSectionName("c".repeat(130) + "/").length)
    }

    @Test
    fun formatLogMessageClampsNegativeElapsedAndIsLocaleIndependent() {
        assertEquals("section 0ms", formatLogMessage("section", -1L))
        assertEquals("section 0ms", formatLogMessage("section", 999_999L))
        assertEquals("section 1ms", formatLogMessage("section", 1_000_000L))
        assertEquals("section 2ms", formatLogMessage("section", 2_999_999L))
        assertEquals("https___example.com_a 0ms", formatLogMessage("https://example.com/a", -5L))
        assertEquals("https___example.com_a 0ms", formatLogMessage("https://example.com/a", 0L))

        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            assertEquals("section 3ms", formatLogMessage("section", 3_500_000L))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun publicPerfTracePassesValueAndExceptionThroughTheAndroidBackend() {
        assertEquals("value", perfTrace("public.api") { "value" })
        val failure = IllegalStateException("public failure")
        val caught = runCatching {
            perfTrace("public.api.fail") { throw failure }
        }.exceptionOrNull()
        assertSame(failure, caught)
    }

    @Test
    fun suspendTracePassesValuesExceptionsAndUsesUniqueMatchingCookies() = runTest {
        val backend = FakeBackend()
        val value = traceSuspendWith("suspend.work", true, backend) {
            backend.advanceNanos(4_000_000L)
            "suspend-result"
        }
        assertEquals("suspend-result", value)
        assertEquals(1, backend.asyncBegins.size)
        assertEquals(1, backend.asyncEnds.size)
        assertEquals("suspend.work", backend.asyncBegins.single().first)
        assertEquals(backend.asyncBegins.single(), backend.asyncEnds.single())
        assertEquals(listOf("ZoteroPerf" to "suspend.work 4ms"), backend.logs)

        val failure = CancellationException("SECRET_CANCEL_REASON")
        val caught = runCatching {
            traceSuspendWith("suspend.cancel", true, backend) { throw failure }
        }.exceptionOrNull()
        assertSame(failure, caught)
        assertEquals("suspend.cancel", backend.asyncBegins.last().first)
        assertEquals(backend.asyncBegins.last(), backend.asyncEnds.last())
        assertNotEquals(backend.asyncBegins[0].second, backend.asyncBegins[1].second)
        assertEquals(2, backend.asyncEnds.size)
        assertEquals("suspend.cancel 0ms", backend.logs.last().second)
        assertFalse(backend.logs.last().second.contains("SECRET_CANCEL_REASON"))
    }

    @Test
    fun suspendTraceReleaseNeverReadsClockOrLogs() = runTest {
        val backend = FakeBackend().apply {
            clockFailure = AssertionError("no clock in release")
            logFailure = AssertionError("no log in release")
        }
        assertEquals("ok", traceSuspendWith("suspend.release", false, backend) { "ok" })
        assertEquals(0, backend.clockReads)
        assertTrue(backend.logs.isEmpty())
        assertEquals(1, backend.asyncBegins.size)
        assertEquals(backend.asyncBegins.single(), backend.asyncEnds.single())

        val failure = IllegalStateException("boom")
        val caught = runCatching {
            traceSuspendWith("suspend.release.fail", false, backend) { throw failure }
        }.exceptionOrNull()
        assertSame(failure, caught)
        assertEquals(2, backend.asyncEnds.size)
        assertEquals(0, backend.clockReads)
        assertTrue(backend.logs.isEmpty())
    }

    @Test
    fun suspendTraceBackendFailuresAreSwallowedAndSectionClosesOnce() = runTest {
        val beginFail = FakeBackend().apply {
            beginAsyncFailure = IllegalStateException("beginAsync failed")
        }
        assertEquals("ok", traceSuspendWith("suspend.beginfail", true, beginFail) { "ok" })
        assertTrue(beginFail.asyncBegins.isEmpty())
        assertTrue(beginFail.asyncEnds.isEmpty())

        val endFail = FakeBackend().apply {
            endAsyncFailure = IllegalStateException("endAsync failed")
            logFailure = IllegalStateException("log failed")
        }
        assertEquals("ok", traceSuspendWith("suspend.endfail", true, endFail) { "ok" })
        assertEquals(1, endFail.asyncBegins.size)
        assertEquals(1, endFail.asyncEnds.size)
        assertEquals(endFail.asyncBegins.single(), endFail.asyncEnds.single())
    }

    @Test
    fun flowFirstEmissionPassesValuesLogsOnceAndClosesTheSection() = runTest {
        val backend = FakeBackend()
        val values = flow {
            backend.advanceNanos(5_000_000L)
            emit(1)
            backend.advanceNanos(9_000_000L)
            emit(2)
            emit(3)
        }.perfTraceFirstEmissionWith("vm.search.fts", true, backend).toList()

        assertEquals(listOf(1, 2, 3), values)
        assertEquals(1, backend.asyncBegins.size)
        assertEquals(1, backend.asyncEnds.size)
        assertEquals("vm.search.fts", backend.asyncBegins.single().first)
        assertEquals(backend.asyncBegins.single(), backend.asyncEnds.single())
        assertEquals(listOf("ZoteroPerf" to "vm.search.fts 5ms"), backend.logs)
        assertEquals(2, backend.clockReads)
    }

    @Test
    fun flowWithoutEmissionsClosesTheSectionWithoutLogging() = runTest {
        val backend = FakeBackend()
        val values = emptyFlow<Int>()
            .perfTraceFirstEmissionWith("vm.search.like", true, backend)
            .toList()
        assertTrue(values.isEmpty())
        assertTrue(backend.logs.isEmpty())
        assertEquals(1, backend.asyncBegins.size)
        assertEquals(1, backend.asyncEnds.size)
        assertEquals(backend.asyncBegins.single(), backend.asyncEnds.single())
    }

    @Test
    fun flowFailureIsPassedThroughAndSectionClosesOnce() = runTest {
        val beforeBackend = FakeBackend()
        val failureBefore = IllegalStateException("SECRET_UPSTREAM")
        val caughtBefore = runCatching {
            flow<Int> { throw failureBefore }
                .perfTraceFirstEmissionWith("flow.before", true, beforeBackend)
                .toList()
        }.exceptionOrNull()
        assertSame(failureBefore, caughtBefore)
        assertTrue(beforeBackend.logs.isEmpty())
        assertEquals(1, beforeBackend.asyncBegins.size)
        assertEquals(1, beforeBackend.asyncEnds.size)

        val afterBackend = FakeBackend()
        val failureAfter = IllegalStateException("SECRET_AFTER")
        val collected = mutableListOf<Int>()
        val caughtAfter = runCatching {
            flow {
                afterBackend.advanceNanos(2_000_000L)
                emit(7)
                throw failureAfter
            }.perfTraceFirstEmissionWith("flow.after", true, afterBackend)
                .collect { collected += it }
        }.exceptionOrNull()
        assertSame(failureAfter, caughtAfter)
        assertEquals(listOf(7), collected)
        assertEquals(listOf("ZoteroPerf" to "flow.after 2ms"), afterBackend.logs)
        assertEquals(1, afterBackend.asyncBegins.size)
        assertEquals(1, afterBackend.asyncEnds.size)
        assertEquals(afterBackend.asyncBegins.single(), afterBackend.asyncEnds.single())
        assertFalse(afterBackend.logs.single().second.contains("SECRET_AFTER"))
    }

    @Test
    fun flowCancellationBeforeFirstEmissionClosesTheSectionWithoutLogging() = runTest {
        val backend = FakeBackend()
        val started = CompletableDeferred<Unit>()
        val job = launch {
            flow<Int> {
                started.complete(Unit)
                awaitCancellation()
            }.perfTraceFirstEmissionWith("flow.cancelled", true, backend)
                .collect { }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(backend.logs.isEmpty())
        assertEquals(1, backend.asyncBegins.size)
        assertEquals(1, backend.asyncEnds.size)
        assertEquals(backend.asyncBegins.single(), backend.asyncEnds.single())
    }

    @Test
    fun flowCancellationAfterFirstEmissionLogsAndEndsOnlyOnce() = runTest {
        val backend = FakeBackend()
        val values = flow {
            backend.advanceNanos(1_500_000L)
            emit(10)
            awaitCancellation()
        }.perfTraceFirstEmissionWith("flow.take", true, backend).take(1).toList()
        assertEquals(listOf(10), values)
        assertEquals(1, backend.asyncBegins.size)
        assertEquals(1, backend.asyncEnds.size)
        assertEquals(listOf("ZoteroPerf" to "flow.take 1ms"), backend.logs)
    }

    @Test
    fun flowReleaseSkipsClockAndLogAndPropagatesValues() = runTest {
        val backend = FakeBackend().apply {
            clockFailure = AssertionError("release must not read the clock")
            logFailure = AssertionError("release must not log")
        }
        val values = flowOf("a", "b")
            .perfTraceFirstEmissionWith("flow.release", false, backend)
            .toList()
        assertEquals(listOf("a", "b"), values)
        assertEquals(0, backend.clockReads)
        assertTrue(backend.logs.isEmpty())
        assertEquals(1, backend.asyncBegins.size)
        assertEquals(backend.asyncBegins.single(), backend.asyncEnds.single())
    }

    @Test
    fun flowLogAndEndFailuresNeverChangeTheValues() = runTest {
        val backend = FakeBackend().apply {
            logFailure = IllegalStateException("log failed")
            endAsyncFailure = IllegalStateException("end failed")
        }
        val values = flowOf(1, 2, 3)
            .perfTraceFirstEmissionWith("flow.failures", true, backend)
            .toList()
        assertEquals(listOf(1, 2, 3), values)
        assertEquals(1, backend.asyncBegins.size)
        assertEquals(1, backend.asyncEnds.size)
    }
}
