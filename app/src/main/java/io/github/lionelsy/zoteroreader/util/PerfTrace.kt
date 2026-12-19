package io.github.lionelsy.zoteroreader.util

import android.annotation.SuppressLint
import android.os.Build
import android.os.Trace
import android.util.Log
import io.github.lionelsy.zoteroreader.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import java.util.concurrent.atomic.AtomicInteger

/**
 * Zero-dependency performance tracing helper (PF-2).
 *
 * Sections are emitted through `android.os.Trace` so Perfetto / systrace can see them, and
 * debug builds additionally log an ASCII elapsed-time line under [LOG_TAG]. Nothing here keeps
 * user data: callers pass fixed ASCII section names plus small numeric or enum values, never
 * queries, filenames, URLs, tokens, note content or other user input.
 */
object PerfTrace {
    const val LOG_TAG = "ZoteroPerf"
}

/**
 * Test seam for [perfTrace], [perfTraceSuspend] and [perfTraceFirstEmission]. Production code
 * uses [AndroidPerfTraceBackend]; JVM tests inject a fake to control the trace/clock/log sink.
 */
interface PerfTraceBackend {
    fun beginSection(name: String)
    fun endSection()
    fun beginAsyncSection(name: String, cookie: Int)
    fun endAsyncSection(name: String, cookie: Int)
    fun log(tag: String, message: String)
    fun nanoTime(): Long
}

object AndroidPerfTraceBackend : PerfTraceBackend {
    // beginSection/endSection are paired by traceWith's try/finally across these two methods.
    @SuppressLint("UnclosedTrace")
    override fun beginSection(name: String) {
        Trace.beginSection(name)
    }

    override fun endSection() {
        Trace.endSection()
    }

    override fun beginAsyncSection(name: String, cookie: Int) {
        // Async sections are only available on API 29+; older devices still get debug timing logs.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Trace.beginAsyncSection(name, cookie)
        }
    }

    override fun endAsyncSection(name: String, cookie: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Trace.endAsyncSection(name, cookie)
        }
    }

    override fun log(tag: String, message: String) {
        Log.d(tag, message)
    }

    override fun nanoTime(): Long = System.nanoTime()
}

private const val MAX_SECTION_NAME_LENGTH = 127
private const val FALLBACK_SECTION_NAME = "perf"
private const val NANOS_PER_MILLI = 1_000_000L

private val perfTraceCookieCounter = AtomicInteger(0)

private fun nextPerfTraceCookie(): Int = perfTraceCookieCounter.incrementAndGet()

/**
 * Traces a synchronous, same-thread block as a nested `android.os.Trace` section and, in debug
 * builds only, logs its elapsed time. The block's return value or exception is passed through
 * unchanged; trace/clock/log failures are swallowed so instrumentation never changes behaviour.
 */
inline fun <T> perfTrace(name: String, block: () -> T): T =
    traceWith(name, BuildConfig.DEBUG, AndroidPerfTraceBackend, block)

inline fun <T> traceWith(
    name: String,
    isDebugBuild: Boolean,
    backend: PerfTraceBackend,
    block: () -> T
): T {
    val section = sanitizeSectionName(name)
    val sectionStarted = runCatching { backend.beginSection(section) }.isSuccess
    val startedAtNanos = if (isDebugBuild) {
        runCatching { backend.nanoTime() }.getOrNull()
    } else {
        null
    }
    try {
        return block()
    } finally {
        if (sectionStarted) {
            runCatching { backend.endSection() }
        }
        logElapsedIfDebug(isDebugBuild, backend, section, startedAtNanos)
    }
}

/**
 * Traces a suspendable block across dispatcher/resumption boundaries using an async Trace
 * section with a unique cookie. Return values, exceptions and cancellation pass through
 * unchanged; trace/clock/log failures never escape.
 */
suspend fun <T> perfTraceSuspend(name: String, block: suspend () -> T): T =
    traceSuspendWith(name, BuildConfig.DEBUG, AndroidPerfTraceBackend, block)

internal suspend fun <T> traceSuspendWith(
    name: String,
    isDebugBuild: Boolean,
    backend: PerfTraceBackend,
    block: suspend () -> T
): T {
    val section = sanitizeSectionName(name)
    val cookie = nextPerfTraceCookie()
    val sectionStarted = runCatching { backend.beginAsyncSection(section, cookie) }.isSuccess
    val startedAtNanos = if (isDebugBuild) {
        runCatching { backend.nanoTime() }.getOrNull()
    } else {
        null
    }
    try {
        return block()
    } finally {
        if (sectionStarted) {
            runCatching { backend.endAsyncSection(section, cookie) }
        }
        logElapsedIfDebug(isDebugBuild, backend, section, startedAtNanos)
    }
}

/**
 * Measures the time from collection to the first emission of a cold Flow (for example a Room
 * query Flow). The span ends and logs once at the first value; an empty, cancelled or failing
 * flow only closes the async section. Values, exceptions and cancellation are passed through.
 */
fun <T> Flow<T>.perfTraceFirstEmission(name: String): Flow<T> =
    perfTraceFirstEmissionWith(name, BuildConfig.DEBUG, AndroidPerfTraceBackend)

internal fun <T> Flow<T>.perfTraceFirstEmissionWith(
    name: String,
    isDebugBuild: Boolean,
    backend: PerfTraceBackend
): Flow<T> = flow {
    val section = sanitizeSectionName(name)
    val cookie = nextPerfTraceCookie()
    val sectionStarted = runCatching { backend.beginAsyncSection(section, cookie) }.isSuccess
    val startedAtNanos = if (isDebugBuild) {
        runCatching { backend.nanoTime() }.getOrNull()
    } else {
        null
    }
    var finished = false
    try {
        this@perfTraceFirstEmissionWith.collect { value ->
            if (!finished) {
                finished = true
                logElapsedIfDebug(isDebugBuild, backend, section, startedAtNanos)
                if (sectionStarted) {
                    runCatching { backend.endAsyncSection(section, cookie) }
                }
            }
            emit(value)
        }
    } finally {
        if (sectionStarted && !finished) {
            runCatching { backend.endAsyncSection(section, cookie) }
        }
    }
}

fun logElapsedIfDebug(
    isDebugBuild: Boolean,
    backend: PerfTraceBackend,
    sectionName: String,
    startedAtNanos: Long?
) {
    if (!isDebugBuild || startedAtNanos == null) return
    val finishedAtNanos = runCatching { backend.nanoTime() }.getOrNull() ?: return
    runCatching {
        backend.log(
            PerfTrace.LOG_TAG,
            formatLogMessage(sectionName, finishedAtNanos - startedAtNanos)
        )
    }
}

/** Keeps Trace section names ASCII-safe and within the platform's 127-character limit. */
fun sanitizeSectionName(raw: String): String {
    if (isSafeSectionName(raw)) return raw
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return FALLBACK_SECTION_NAME
    val builder = StringBuilder(minOf(trimmed.length, MAX_SECTION_NAME_LENGTH))
    for (c in trimmed) {
        if (builder.length >= MAX_SECTION_NAME_LENGTH) break
        builder.append(if (isAllowedSectionNameChar(c)) c else '_')
    }
    val result = builder.toString()
    return if (result.isBlank()) FALLBACK_SECTION_NAME else result
}

private fun isSafeSectionName(name: String): Boolean {
    if (name.isEmpty() || name.length > MAX_SECTION_NAME_LENGTH) return false
    if (name[0] == ' ' || name[name.length - 1] == ' ') return false
    var hasContent = false
    for (c in name) {
        if (!isAllowedSectionNameChar(c)) return false
        if (c != ' ') hasContent = true
    }
    return hasContent
}

private fun isAllowedSectionNameChar(c: Char): Boolean =
    (c in 'a'..'z') ||
        (c in 'A'..'Z') ||
        (c in '0'..'9') ||
        c == '_' ||
        c == '-' ||
        c == '.' ||
        c == ' ' ||
        c == '[' ||
        c == ']' ||
        c == ','

/** Formats the debug-only log line: a safe ASCII section name and whole milliseconds. */
fun formatLogMessage(name: String, elapsedNanos: Long): String {
    val safeName = sanitizeSectionName(name)
    val safeNanos = if (elapsedNanos < 0L) 0L else elapsedNanos
    return "$safeName ${safeNanos / NANOS_PER_MILLI}ms"
}
