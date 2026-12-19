package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.util.PerfTraceBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * JVM behaviour tests for the startup warm-up trace owner: preference initialization is traced
 * from inside the lazy holder so whichever cold-start path forces it first records the real
 * AppPreferences/Keystore initialization time instead of a later near-zero cache hit.
 */
class StartupWarmupTest {

    private class RecordingBackend(
        private val events: MutableList<String>
    ) : PerfTraceBackend {
        private val sections = ArrayDeque<String>()
        private var nowNanos = 0L

        fun advanceMillis(millis: Long) {
            nowNanos += millis * 1_000_000L
        }

        override fun beginSection(name: String) {
            sections.addLast(name)
            events += "begin:$name"
        }

        override fun endSection() {
            val name = sections.removeLastOrNull() ?: "<empty>"
            events += "end:$name"
        }

        override fun beginAsyncSection(name: String, cookie: Int) {
            events += "beginAsync:$name#$cookie"
        }

        override fun endAsyncSection(name: String, cookie: Int) {
            events += "endAsync:$name#$cookie"
        }

        override fun log(tag: String, message: String) {
            events += "log:$tag:$message"
        }

        override fun nanoTime(): Long = nowNanos
    }

    @Test
    fun prefsInitializationIsTracedEvenWhenAnotherColdStartPathForcesItFirst() {
        val events = mutableListOf<String>()
        val backend = RecordingBackend(events)
        var initCalls = 0
        val initialized = Any()
        val prefs = tracedPrefsLazy(isDebugBuild = true, backend = backend) {
            initCalls++
            events += "prefs.init"
            backend.advanceMillis(5L)
            initialized
        }

        // The database/FTS path can reach preferences before the warm-up coroutine runs; the
        // trace must still wrap that real initialization, not a later near-zero cached read.
        val first = prefs.value
        val second = prefs.value

        assertSame(initialized, first)
        assertSame(initialized, second)
        assertEquals("initialization must run once", 1, initCalls)
        assertEquals(
            listOf(
                "begin:app.warmup.prefs",
                "prefs.init",
                "end:app.warmup.prefs",
                "log:ZoteroPerf:app.warmup.prefs 5ms"
            ),
            events
        )
    }

    @Test
    fun concurrentColdStartPathsShareOneTracedInitialization() {
        val events = mutableListOf<String>()
        val backend = RecordingBackend(events)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val initCalls = AtomicInteger()
        val initialized = Any()
        val prefs = tracedPrefsLazy(isDebugBuild = false, backend = backend) {
            initCalls.incrementAndGet()
            events += "prefs.init"
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            initialized
        }

        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<Any> { prefs.value }
            assertTrue("initialization must start", entered.await(5, TimeUnit.SECONDS))
            val second = pool.submit<Any> { prefs.value }
            release.countDown()
            assertSame(initialized, first.get(5, TimeUnit.SECONDS))
            assertSame(initialized, second.get(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }

        assertEquals("concurrent access must initialize once", 1, initCalls.get())
        assertEquals(
            listOf("begin:app.warmup.prefs", "prefs.init", "end:app.warmup.prefs"),
            events
        )
    }

    @Test
    fun failedPrefsInitializationIsTracedAndAFailedLazyAttemptCanRetry() {
        val events = mutableListOf<String>()
        val backend = RecordingBackend(events)
        var attempts = 0
        val failure = IllegalStateException("keystore initialization failed")
        val prefs = tracedPrefsLazy(isDebugBuild = false, backend = backend) {
            attempts++
            events += "attempt.$attempts"
            if (attempts == 1) throw failure
            "ready"
        }

        val thrown = runCatching { prefs.value }.exceptionOrNull()
        assertSame(failure, thrown)
        assertEquals("ready", prefs.value)
        assertEquals(2, attempts)
        assertEquals(
            listOf(
                "begin:app.warmup.prefs",
                "attempt.1",
                "end:app.warmup.prefs",
                "begin:app.warmup.prefs",
                "attempt.2",
                "end:app.warmup.prefs"
            ),
            events
        )
    }
}
