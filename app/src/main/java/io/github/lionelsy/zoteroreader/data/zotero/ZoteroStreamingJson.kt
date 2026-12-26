package io.github.lionelsy.zoteroreader.data.zotero

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.Reader

// -----------------------------------------------------------------------------
// Bounded streaming JSON for Zotero items_batch / item_versions / deleted.
//
// Every scanner in this file validates strict RFC 8259 JSON incrementally from a
// CharSource; it never materialises the whole response as a JsonElement tree.
// All error messages are fixed short sentences and never echo keys or payloads.
// -----------------------------------------------------------------------------

internal const val JSON_MALFORMED_MESSAGE = "malformed JSON"
internal const val JSON_TRAILING_COMMA_MESSAGE = "trailing comma"
internal const val JSON_TRAILING_GARBAGE_MESSAGE = "trailing characters after root value"
internal const val JSON_NESTING_TOO_DEEP_MESSAGE = "nesting too deep"
internal const val JSON_SCALAR_ROOT_TOO_LARGE_MESSAGE = "scalar root exceeds limit"
internal const val JSON_TOKEN_TOO_LARGE_MESSAGE = "token exceeds limit"

/**
 * Maximum decoded length (or raw length for a literal/number token) of a token the flat cursor
 * materializes for keys or values. Skipped object values, nested array elements and unknown
 * fields are validated without materializing and are not subject to this materialization bound;
 * scalar roots are bounded separately by [MAX_SCALAR_ROOT_CHARS].
 */
internal const val FLAT_MAX_MATERIALIZED_TOKEN_CHARS = 262_144

internal fun interface CharSource {
    /** Returns the next UTF-16 code unit, or -1 at EOF. */
    fun read(): Int
}

internal class ReplayCharSource(
    prefix: CharSequence,
    private val reader: Reader
) : CharSource {
    private var pendingPrefix: CharSequence? = prefix
    private var prefixIndex = 0
    private val buffer = CharArray(8192)
    private var bufferIndex = 0
    private var bufferLength = 0
    private var eofReached = false

    override fun read(): Int {
        val currentPrefix = pendingPrefix
        if (currentPrefix != null) {
            if (prefixIndex < currentPrefix.length) return currentPrefix[prefixIndex++].code
            pendingPrefix = null
        }
        if (bufferIndex < bufferLength) return buffer[bufferIndex++].code
        if (eofReached) return -1
        while (true) {
            val read = reader.read(buffer, 0, buffer.size)
            if (read < 0) {
                eofReached = true
                return -1
            }
            if (read > 0) {
                bufferLength = read
                bufferIndex = 1
                return buffer[0].code
            }
        }
    }
}

private fun isJsonWhitespace(c: Int): Boolean =
    c == ' '.code || c == '\t'.code || c == '\n'.code || c == '\r'.code

private fun hexValue(c: Int): Int = when (c) {
    in '0'.code..'9'.code -> c - '0'.code
    in 'a'.code..'f'.code -> c - 'a'.code + 10
    in 'A'.code..'F'.code -> c - 'A'.code + 10
    else -> -1
}

private fun isStrictJsonNumber(token: String): Boolean {
    val n = token.length
    if (n == 0) return false
    var i = 0
    if (token[i] == '-') {
        i++
        if (i >= n) return false
    }
    if (token[i] == '0') {
        i++
        if (i < n && token[i] in '0'..'9') return false
    } else if (token[i] in '1'..'9') {
        i++
        while (i < n && token[i] in '0'..'9') i++
    } else {
        return false
    }
    if (i < n && token[i] == '.') {
        i++
        if (i >= n || token[i] !in '0'..'9') return false
        while (i < n && token[i] in '0'..'9') i++
    }
    if (i < n && (token[i] == 'e' || token[i] == 'E')) {
        i++
        if (i < n && (token[i] == '+' || token[i] == '-')) i++
        if (i >= n || token[i] !in '0'..'9') return false
        while (i < n && token[i] in '0'..'9') i++
    }
    return i == n
}

private fun isValidLiteralOrNumber(token: String): Boolean =
    token == "true" || token == "false" || token == "null" || isStrictJsonNumber(token)

/**
 * Single-pass cursor over a strict JSON stream with one character of pushback.
 * Used by the flat item_versions / deleted scanners where no tree is built.
 */
internal class FlatJsonCursor(private val source: CharSource) {
    private var pushback = -1
    private var eofReached = false

    fun read(): Int {
        val pushed = pushback
        if (pushed >= 0) {
            pushback = -1
            return pushed
        }
        if (eofReached) return -1
        val c = source.read()
        if (c < 0) {
            eofReached = true
            return -1
        }
        return c
    }

    private fun unread(c: Int) {
        if (c >= 0) pushback = c
    }

    fun peek(): Int {
        val c = read()
        unread(c)
        return c
    }

    fun peekIs(ch: Char): Boolean = peek() == ch.code

    fun eof(): Boolean = peek() < 0

    fun consume(ch: Char) {
        if (read() != ch.code) fail()
    }

    fun next(): Int = read()

    fun skipWs() {
        while (isJsonWhitespace(peek())) read()
    }

    fun skipAllWhitespaceRoot() {
        while (true) {
            val c = peek()
            if (c < 0 || !c.toChar().isWhitespace()) return
            read()
        }
    }

    fun fail(message: String = JSON_MALFORMED_MESSAGE): Nothing = throw SerializationException(message)

    fun failTrailingComma(): Nothing = throw SerializationException(JSON_TRAILING_COMMA_MESSAGE)

    fun failTrailingGarbage(): Nothing = throw SerializationException(JSON_TRAILING_GARBAGE_MESSAGE)

    fun failNestingTooDeep(): Nothing = throw SerializationException(JSON_NESTING_TOO_DEEP_MESSAGE)

    fun readHex4(): Int {
        var value = 0
        var i = 0
        while (i < 4) {
            val c = read()
            if (c < 0) fail()
            val digit = hexValue(c)
            if (digit < 0) fail()
            value = (value shl 4) or digit
            i++
        }
        return value
    }

    fun readStringToken(): String {
        if (read() != '"'.code) fail()
        val sb = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0) fail()
            if (c == '"'.code) return sb.toString()
            if (c == '\\'.code) {
                val esc = read()
                if (esc < 0) fail()
                when (esc) {
                    '"'.code -> sb.append('"')
                    '\\'.code -> sb.append('\\')
                    '/'.code -> sb.append('/')
                    'b'.code -> sb.append('\b')
                    'f'.code -> sb.append('\u000C')
                    'n'.code -> sb.append('\n')
                    'r'.code -> sb.append('\r')
                    't'.code -> sb.append('\t')
                    'u'.code -> sb.append(readHex4().toChar())
                    else -> fail()
                }
            } else {
                if (c < 0x20) fail()
                sb.append(c.toChar())
            }
            if (sb.length > FLAT_MAX_MATERIALIZED_TOKEN_CHARS) {
                throw SerializationException(JSON_TOKEN_TOO_LARGE_MESSAGE)
            }
        }
    }

    /** Reads true/false/null or a strict JSON number; does not consume the delimiter. */
    fun readLiteralOrNumberToken(): String {
        val sb = StringBuilder()
        while (true) {
            val c = peek()
            if (isTokenDelimiter(c)) break
            read()
            sb.append(c.toChar())
            if (sb.length > FLAT_MAX_MATERIALIZED_TOKEN_CHARS) {
                throw SerializationException(JSON_TOKEN_TOO_LARGE_MESSAGE)
            }
        }
        val token = sb.toString()
        if (token.isEmpty() || !isValidLiteralOrNumber(token)) fail()
        return token
    }

    private fun isTokenDelimiter(c: Int): Boolean =
        c < 0 || isJsonWhitespace(c) || c == ','.code || c == ']'.code || c == '}'.code || c == ':'.code

    /**
     * Validates and consumes a JSON string without materializing it. Returns the decoded char
     * count. When [maxRawChars] is exceeded (raw characters including quotes and escapes), throws
     * the fixed scalar-root limit error; only scalar roots pass a finite bound.
     */
    fun skipStringToken(maxRawChars: Int = Int.MAX_VALUE): Int {
        if (read() != '"'.code) fail()
        var raw = 1
        var decoded = 0
        while (true) {
            val c = read()
            if (c < 0) fail()
            raw++
            if (raw > maxRawChars) throw SerializationException(JSON_SCALAR_ROOT_TOO_LARGE_MESSAGE)
            if (c == '"'.code) return decoded
            if (c == '\\'.code) {
                val esc = read()
                if (esc < 0) fail()
                raw++
                if (raw > maxRawChars) throw SerializationException(JSON_SCALAR_ROOT_TOO_LARGE_MESSAGE)
                when (esc) {
                    '"'.code, '\\'.code, '/'.code, 'b'.code, 'f'.code, 'n'.code, 'r'.code, 't'.code -> Unit
                    'u'.code -> {
                        var i = 0
                        while (i < 4) {
                            val h = read()
                            if (h < 0) fail()
                            raw++
                            if (raw > maxRawChars) throw SerializationException(JSON_SCALAR_ROOT_TOO_LARGE_MESSAGE)
                            if (hexValue(h) < 0) fail()
                            i++
                        }
                    }
                    else -> fail()
                }
            } else if (c < 0x20) {
                fail()
            }
            decoded++
        }
    }

    /**
     * Validates and consumes true/false/null or a strict JSON number without materializing it.
     * [maxRawChars] bounds the raw token length for scalar roots; skipped nested values use the
     * default unlimited bound because the response byte cap already bounds the stream.
     */
    fun skipLiteralOrNumberToken(maxRawChars: Int = Int.MAX_VALUE) {
        val first = peek()
        if (isTokenDelimiter(first)) fail()
        if (first == 't'.code || first == 'f'.code || first == 'n'.code) {
            val literal = when (first) {
                't'.code -> "true"
                'f'.code -> "false"
                else -> "null"
            }
            var raw = 0
            for (expected in literal) {
                val c = read()
                if (c < 0) fail()
                raw++
                if (raw > maxRawChars) throw SerializationException(JSON_SCALAR_ROOT_TOO_LARGE_MESSAGE)
                if (c != expected.code) fail()
            }
            if (!isTokenDelimiter(peek())) fail()
            return
        }
        var raw = 0
        fun take(): Int {
            val c = read()
            if (c < 0) fail()
            raw++
            if (raw > maxRawChars) throw SerializationException(JSON_SCALAR_ROOT_TOO_LARGE_MESSAGE)
            return c
        }
        var c = take()
        if (c == '-'.code) {
            c = take()
        }
        if (c == '0'.code) {
            if (peek() in '0'.code..'9'.code) fail()
        } else if (c in '1'.code..'9'.code) {
            while (peek() in '0'.code..'9'.code) take()
        } else {
            fail()
        }
        if (peek() == '.'.code) {
            take()
            if (peek() !in '0'.code..'9'.code) fail()
            while (peek() in '0'.code..'9'.code) take()
        }
        if (peek() == 'e'.code || peek() == 'E'.code) {
            take()
            if (peek() == '+'.code || peek() == '-'.code) take()
            if (peek() !in '0'.code..'9'.code) fail()
            while (peek() in '0'.code..'9'.code) take()
        }
        if (!isTokenDelimiter(peek())) fail()
    }

    /** Validates and consumes one JSON value starting at the cursor without materializing it. */
    fun skipValue(depth: Int) {
        when (peek()) {
            '{'.code -> skipObjectValue(depth)
            '['.code -> skipArrayValue(depth)
            '"'.code -> skipStringToken()
            -1 -> fail()
            else -> skipLiteralOrNumberToken()
        }
    }

    /**
     * Validates and consumes a non-object, non-array root value. Scalar roots are bounded like the
     * items scanner: at most [MAX_SCALAR_ROOT_CHARS] raw characters, then the fixed scalar-root
     * error; they are never materialized.
     */
    fun skipRootValue() {
        when (peek()) {
            '{'.code -> skipObjectValue(0)
            '['.code -> skipArrayValue(0)
            '"'.code -> skipStringToken(maxRawChars = MAX_SCALAR_ROOT_CHARS)
            -1 -> fail()
            else -> skipLiteralOrNumberToken(maxRawChars = MAX_SCALAR_ROOT_CHARS)
        }
    }

    private fun skipObjectValue(depth: Int) {
        val nextDepth = depth + 1
        if (nextDepth > MAX_JSON_NESTING_DEPTH) failNestingTooDeep()
        consume('{')
        skipWs()
        if (peekIs('}')) {
            consume('}')
            return
        }
        while (true) {
            if (peek() != '"'.code) fail()
            skipStringToken()
            skipWs()
            consume(':')
            skipWs()
            skipValue(nextDepth)
            skipWs()
            when (read()) {
                ','.code -> {
                    skipWs()
                    if (peekIs('}')) failTrailingComma()
                }
                '}'.code -> return
                else -> fail()
            }
        }
    }

    private fun skipArrayValue(depth: Int) {
        val nextDepth = depth + 1
        if (nextDepth > MAX_JSON_NESTING_DEPTH) failNestingTooDeep()
        consume('[')
        skipWs()
        if (peekIs(']')) {
            consume(']')
            return
        }
        while (true) {
            skipValue(nextDepth)
            skipWs()
            when (read()) {
                ','.code -> {
                    skipWs()
                    if (peekIs(']')) failTrailingComma()
                }
                ']'.code -> return
                else -> fail()
            }
        }
    }
}

// -----------------------------------------------------------------------------
// Streaming inline base64 stripper (char-by-char equivalent of
// ZoteroJsonParser.stripInlineBase64DataUris).
// -----------------------------------------------------------------------------

internal interface StrippedCharSink {
    fun onEmit(ch: Char)
    fun onDataUriStripped()
}

internal class StreamingBase64Stripper(
    private val sink: StrippedCharSink
) {
    private enum class State { SEARCH, HEADER, PAYLOAD, PAYLOAD_CONFIRMED }

    private var state = State.SEARCH
    private val pending = StringBuilder()     // SEARCH: partial "data:" prefix (<= 4)
    private val headerBuf = StringBuilder()   // HEADER/PAYLOAD: "data:" + header (<= 103)
    private val payloadBuf = StringBuilder()  // PAYLOAD (unconfirmed): <= 63 + 1
    private var markerMatch = 0
    private var payloadLen = 0
    private var headerLen = 0

    var maxPendingChars: Int = 0
        private set

    fun feedAll(chars: CharSequence) {
        for (i in chars.indices) feed(chars[i])
    }

    fun feed(ch: Char) = dispatch(ch)

    private fun dispatch(ch: Char) {
        when (state) {
            State.SEARCH -> feedSearchChar(ch)
            State.HEADER -> feedHeaderChar(ch)
            State.PAYLOAD -> feedPayloadChar(ch)
            State.PAYLOAD_CONFIRMED -> feedConfirmedChar(ch)
        }
    }

    fun finish() {
        while (true) {
            when (state) {
                State.SEARCH -> {
                    flushPending()
                    return
                }
                State.HEADER -> {
                    // EOF before any complete ";base64,": invalid header -> replay from data:+5.
                    invalidateHeader()
                }
                State.PAYLOAD -> {
                    // Unconfirmed payload (< 64): candidate stays in the output verbatim.
                    emitCandidate()
                    state = State.SEARCH
                    flushPending()
                    return
                }
                State.PAYLOAD_CONFIRMED -> {
                    headerBuf.setLength(0)
                    payloadBuf.setLength(0)
                    pending.setLength(0)
                    state = State.SEARCH
                    return
                }
            }
        }
    }

    private fun notePending() {
        val total = pending.length + headerBuf.length + payloadBuf.length
        if (total > maxPendingChars) maxPendingChars = total
    }

    private fun flushPending() {
        for (i in pending.indices) sink.onEmit(pending[i])
        pending.setLength(0)
    }

    private fun feedSearchChar(ch: Char) {
        if (pending.isEmpty()) {
            if (ch.equals(DATA_PREFIX[0], ignoreCase = true)) {
                pending.append(ch)
                notePending()
            } else {
                sink.onEmit(ch)
            }
            return
        }
        val expected = DATA_PREFIX[pending.length]
        if (ch.equals(expected, ignoreCase = true)) {
            pending.append(ch)
            notePending()
            if (pending.length == DATA_PREFIX.length) enterHeader()
            return
        }
        // "data:" has no self-overlap: after dropping the leading 'd', no remaining pending
        // character can start a match, so emit the whole pending run and re-handle ch.
        val first = pending[0]
        sink.onEmit(first)
        for (i in 1 until pending.length) sink.onEmit(pending[i])
        pending.setLength(0)
        feedSearchChar(ch)
    }

    private fun enterHeader() {
        headerBuf.setLength(0)
        headerBuf.append(pending)
        pending.setLength(0)
        headerLen = 0
        markerMatch = 0
        state = State.HEADER
        notePending()
    }

    private fun feedHeaderChar(ch: Char) {
        val k = headerLen
        if (markerMatch == 0 && k >= HEADER_MARKER_START_LIMIT) {
            // No candidate can start strictly before dataStart+96 anymore: old check rejects.
            invalidateHeader()
            dispatch(ch)
            return
        }
        if (ZoteroJsonParser.isDataUriHeaderBreakChar(ch)) {
            // A break anywhere before a complete marker invalidates (old hasDataUriHeaderBreak).
            invalidateHeader()
            dispatch(ch)
            return
        }
        headerBuf.append(ch)
        headerLen = k + 1
        if (markerMatch > 0) {
            if (ch.equals(MARKER[markerMatch], ignoreCase = true)) {
                markerMatch++
                if (markerMatch == MARKER.length) {
                    state = State.PAYLOAD
                    payloadLen = 0
                    payloadBuf.setLength(0)
                    notePending()
                    return
                }
                notePending()
                return
            }
            markerMatch = 0
            if (ch == ';' && k < HEADER_MARKER_START_LIMIT) {
                markerMatch = 1
                notePending()
                return
            }
            if (headerLen >= HEADER_MARKER_START_LIMIT) {
                invalidateHeader()
                return
            }
            notePending()
            return
        }
        if (ch == ';') {
            markerMatch = 1
            notePending()
            return
        }
        if (headerLen >= HEADER_MARKER_START_LIMIT) {
            invalidateHeader()
            return
        }
        notePending()
    }

    private fun feedPayloadChar(ch: Char) {
        if (ZoteroJsonParser.isBase64PayloadChar(ch)) {
            payloadBuf.append(ch)
            payloadLen++
            notePending()
            if (payloadLen >= BASE64_PAYLOAD_CONFIRM_CHARS) {
                sink.onDataUriStripped()
                payloadBuf.setLength(0)
                headerBuf.setLength(0)
                state = State.PAYLOAD_CONFIRMED
            }
            return
        }
        // Terminator before 64 payload chars: whole candidate is literal output, then terminator
        // is replayed into SEARCH (old search resumes at payloadEnd, including the terminator).
        emitCandidate()
        state = State.SEARCH
        feedSearchChar(ch)
    }

    private fun feedConfirmedChar(ch: Char) {
        if (ZoteroJsonParser.isBase64PayloadChar(ch)) return
        state = State.SEARCH
        feedSearchChar(ch)
    }

    private fun emitCandidate() {
        for (i in headerBuf.indices) sink.onEmit(headerBuf[i])
        for (i in payloadBuf.indices) sink.onEmit(payloadBuf[i])
        headerBuf.setLength(0)
        payloadBuf.setLength(0)
        payloadLen = 0
        headerLen = 0
        markerMatch = 0
    }

    private fun invalidateHeader() {
        val buffered = headerBuf.toString()
        headerBuf.setLength(0)
        headerLen = 0
        markerMatch = 0
        state = State.SEARCH
        for (i in 0 until DATA_PREFIX.length) sink.onEmit(buffered[i])
        for (i in DATA_PREFIX.length until buffered.length) dispatch(buffered[i])
    }

    private companion object {
        const val DATA_PREFIX = "data:"
        const val MARKER = ";base64,"
        // Old check: base64Marker < searchFrom + 96, with markerStart = searchFrom + 5 + k.
        const val HEADER_MARKER_START_LIMIT = 96 - 5
        const val BASE64_PAYLOAD_CONFIRM_CHARS = 64
    }
}

// -----------------------------------------------------------------------------
// Oversized note capture: consumes the already-stripped decoded char stream and
// mirrors ZoteroJsonParser.sanitizeStoredNoteHtml / plainTextOfNoteHtml.
// -----------------------------------------------------------------------------

internal class NoteStreamCapture : StrippedCharSink {
    private val captured = StringBuilder(1024)
    private var totalChars = 0L
    private var totalStrippedBytes = 0L
    private var keptBytes = 0L
    private var pendingHigh = false
    private var stripOccurred = false

    var maxCaptureChars = 0
        private set

    private fun bytesFor(ch: Char): Long = when {
        ch.isHighSurrogate() -> 3L
        ch.isLowSurrogate() -> if (pendingHigh) 1L else 3L
        ch.code <= 0x7F -> 1L
        ch.code <= 0x7FF -> 2L
        else -> 3L
    }

    override fun onEmit(ch: Char) {
        val b = bytesFor(ch)
        pendingHigh = ch.isHighSurrogate()
        totalChars++
        totalStrippedBytes = minOf(2_000_000L, totalStrippedBytes + b)
        if (captured.length < ZoteroJsonParser.MAX_HTML_SCAN_FOR_PLAIN_TEXT_CHARS ||
            keptBytes < NOTE_CAPTURE_BYTE_GOAL.toLong()
        ) {
            captured.append(ch)
            keptBytes += b
            if (captured.length > maxCaptureChars) maxCaptureChars = captured.length
        }
    }

    override fun onDataUriStripped() {
        stripOccurred = true
    }

    /**
     * Finalizes the captured oversized note. [checkCancelled] is forwarded to
     * [ZoteroJsonParser.plainTextOfNoteHtml], which reads only the `captured` prefix up to
     * [ZoteroJsonParser.MAX_HTML_SCAN_FOR_PLAIN_TEXT_CHARS] (no `substring`/`toString` copy).
     *
     * @param checkCancelled Cooperative cancellation hook invoked at the documented checkpoints. It
     * must only throw [kotlinx.coroutines.CancellationException] or an [Error]; a
     * [CancellationException] propagates unchanged and is never recorded in failedParseKeys or
     * turned into a partial batch, and an [Error] propagates like the existing OutOfMemoryError
     * path. Throwing any other exception is outside this contract: top-level entry and scanner
     * checkpoints propagate it, while a checkpoint inside `parseNote` invoked from
     * `BatchAccumulator` is caught by `runCatchingRecord` and handled as a record parse failure.
     * The default empty hook keeps non-coroutine callers source compatible.
     */
    fun finish(checkCancelled: () -> Unit = {}): StreamedNoteContent {
        val plainText = ZoteroJsonParser.plainTextOfNoteHtml(captured, checkCancelled)
        val title = ZoteroJsonParser.extractNoteTitle(plainText)
        val prefix = if (stripOccurred) ZoteroJsonParser.OVERSIZED_BASE64_NOTICE_HTML else ""
        val noticeBytes = ZoteroJsonParser.utf8ByteLength(ZoteroJsonParser.OVERSIZED_NOTE_TRUNCATED_NOTICE_HTML)
        val budget = (ZoteroJsonParser.MAX_STORED_NOTE_HTML_UTF8_BYTES - noticeBytes).coerceAtLeast(1)
        val htmlContent = if (
            ZoteroJsonParser.utf8ByteLength(prefix) + totalStrippedBytes <=
            ZoteroJsonParser.MAX_STORED_NOTE_HTML_UTF8_BYTES.toLong()
        ) {
            prefix + captured.toString()
        } else {
            ZoteroJsonParser.truncateToUtf8Bytes(
                prefix + captured.toString(),
                budget
            ) + ZoteroJsonParser.OVERSIZED_NOTE_TRUNCATED_NOTICE_HTML
        }
        return StreamedNoteContent(htmlContent = htmlContent, plainText = plainText, title = title)
    }
}

// -----------------------------------------------------------------------------
// Items batch streaming scanner.
// -----------------------------------------------------------------------------

internal data class StreamParseStats(
    val maxElementBufferPeakChars: Int = 0,
    val maxReducedElementChars: Int = 0,
    val maxNoteCaptureChars: Int = 0,
    val maxStripperPendingChars: Int = 0,
    val oversizedNoteCount: Int = 0,
    val maxScalarRootChars: Int = 0
)

internal data class StreamingParseOutcome(
    val batch: ParsedItemsBatch,
    val stats: StreamParseStats
)

/** Reduced form of an oversized note produced by [NoteStreamCapture.finish]. */
internal data class StreamedNoteContent(
    val htmlContent: String,
    val plainText: String,
    val title: String
)

/**
 * Streaming scanner for items_batch / top_items arrays.
 *
 * For each top-level element the scanner validates strict JSON, keeps the element's raw text
 * (bounded by [StreamParseLimits.maxElementTextChars]) and enforces a per-element node budget
 * ([StreamParseLimits.maxElementNodes]). Oversized note strings are reduced in place to `""` and
 * handed to the caller as [StreamedNoteContent].
 *
 * @param checkCancelled Cooperative cancellation hook invoked at the documented checkpoints. It
 * must only throw [kotlinx.coroutines.CancellationException] or an [Error]; a
 * [CancellationException] propagates unchanged and is never recorded in failedParseKeys or
 * turned into a partial batch, and an [Error] propagates like the existing OutOfMemoryError
 * path. Throwing any other exception is outside this contract: top-level entry and scanner
 * checkpoints propagate it, while a checkpoint inside `parseNote` invoked from
 * `BatchAccumulator` is caught by `runCatchingRecord` and handled as a record parse failure.
 * The default empty hook keeps non-coroutine callers source compatible.
 */
internal class ZoteroItemsBatchScanner(
    private val source: CharSource,
    private val limits: StreamParseLimits,
    private val onElement: (JsonElement, StreamedNoteContent?) -> Unit = { _, _ -> },
    private val checkCancelled: () -> Unit = {}
) {
    /**
     * Source-compatible constructor for the legacy
     * `ZoteroItemsBatchScanner(source, limits) { element, streamedNote -> ... }` call shape:
     * a trailing lambda binds to the last constructor parameter, so the legacy shape needs the
     * element callback last and the default empty cancellation hook.
     */
    constructor(
        source: CharSource,
        limits: StreamParseLimits,
        onElement: (JsonElement, StreamedNoteContent?) -> Unit
    ) : this(source, limits, onElement, {})

    private enum class Role { Root, Data, Generic }

    private var pushback = -1
    private var eofReached = false
    private var nodeCount = 0
    private var precomputedNote: StreamedNoteContent? = null

    internal var elementRaw: StringBuilder = StringBuilder()
        private set

    private var maxElementBufferPeakChars = 0
    private var maxReducedElementChars = 0
    private var maxNoteCaptureChars = 0
    private var maxStripperPendingChars = 0
    private var oversizedNoteCount = 0
    private var maxScalarRootChars = 0

    private val keyBuffer = StringBuilder(64)

    private fun readNext(): Int {
        val pushed = pushback
        if (pushed >= 0) {
            pushback = -1
            return pushed
        }
        if (eofReached) return -1
        val c = source.read()
        if (c < 0) {
            eofReached = true
            return -1
        }
        return c
    }

    private fun peek(): Int {
        val c = readNext()
        if (c >= 0) pushback = c
        return c
    }

    private fun peekIs(ch: Char): Boolean = peek() == ch.code

    private fun consumeNext(ch: Char) {
        if (readNext() != ch.code) fail()
    }

    private fun fail(message: String = JSON_MALFORMED_MESSAGE): Nothing = throw SerializationException(message)

    private fun failTrailingComma(): Nothing = throw SerializationException(JSON_TRAILING_COMMA_MESSAGE)

    private fun failTrailingGarbage(): Nothing = throw SerializationException(JSON_TRAILING_GARBAGE_MESSAGE)

    private fun skipJsonWs() {
        while (isJsonWhitespace(peek())) readNext()
    }

    /** JSON whitespace inside the current element is part of its original text. */
    private fun skipJsonWsAndAppend() {
        while (true) {
            val c = peek()
            if (!isJsonWhitespace(c)) return
            readNext()
            appendRaw(c.toChar())
        }
    }

    private fun skipAllWhitespaceRoot() {
        while (true) {
            val c = peek()
            if (c < 0 || !c.toChar().isWhitespace()) return
            readNext()
        }
    }

    fun appendRaw(ch: Char) {
        if (elementRaw.length.toLong() + 1L > limits.maxElementTextChars.toLong()) {
            throw RecordTooLargeException(limits.maxElementTextChars, limits.maxElementTextChars + 1)
        }
        elementRaw.append(ch)
        if (elementRaw.length > maxElementBufferPeakChars) {
            maxElementBufferPeakChars = elementRaw.length
        }
    }

    fun appendRawRange(chars: CharArray, start: Int, end: Int) {
        val count = end - start
        if (count <= 0) return
        if (elementRaw.length.toLong() + count.toLong() > limits.maxElementTextChars.toLong()) {
            throw RecordTooLargeException(limits.maxElementTextChars, limits.maxElementTextChars + 1)
        }
        elementRaw.append(chars, start, count)
        if (elementRaw.length > maxElementBufferPeakChars) {
            maxElementBufferPeakChars = elementRaw.length
        }
    }

    private fun countNode() {
        nodeCount++
        if (nodeCount > limits.maxElementNodes) {
            throw ElementNodeLimitException(limits.maxElementNodes, limits.maxElementNodes + 1)
        }
    }

    private fun beginElement() {
        elementRaw = StringBuilder()
        nodeCount = 0
        precomputedNote = null
    }

    private fun finishElement() {
        checkCancelled()
        val raw = elementRaw.toString()
        if (raw.length > maxReducedElementChars) maxReducedElementChars = raw.length
        val element = ZoteroJsonParser.json.parseToJsonElement(raw)
        val streamed = precomputedNote
        precomputedNote = null
        onElement(element, streamed)
    }

    fun scan(): StreamParseStats {
        checkCancelled()
        skipAllWhitespaceRoot()
        if (peek() < 0) return snapshotStats()
        when (peek()) {
            '['.code -> scanTopLevelArray()
            '{'.code -> scanSingleObjectRoot()
            else -> scanScalarRoot()
        }
        return snapshotStats()
    }

    private fun snapshotStats(): StreamParseStats = StreamParseStats(
        maxElementBufferPeakChars = maxElementBufferPeakChars,
        maxReducedElementChars = maxReducedElementChars,
        maxNoteCaptureChars = maxNoteCaptureChars,
        maxStripperPendingChars = maxStripperPendingChars,
        oversizedNoteCount = oversizedNoteCount,
        maxScalarRootChars = maxScalarRootChars
    )

    private fun scanScalarRoot() {
        val text = StringBuilder()
        while (true) {
            val c = readNext()
            if (c < 0) break
            if (text.length >= MAX_SCALAR_ROOT_CHARS) {
                throw SerializationException(JSON_SCALAR_ROOT_TOO_LARGE_MESSAGE)
            }
            text.append(c.toChar())
        }
        maxScalarRootChars = text.length
        // Delegate scalar-root validation to the legacy parser so malformed signals (and any
        // lenient quirks it accepts) stay identical; a scalar root never yields elements.
        ZoteroJsonParser.json.parseToJsonElement(text.toString())
    }

    private fun scanTopLevelArray() {
        // Top-level array is depth 1.
        consumeNext('[')
        skipJsonWs()
        if (peekIs(']')) {
            consumeNext(']')
        } else {
            while (true) {
                beginElement()
                scanValue(Role.Root, 1)
                finishElement()
                skipJsonWs()
                when (readNext()) {
                    ','.code -> {
                        skipJsonWs()
                        if (peekIs(']')) failTrailingComma()
                    }
                    ']'.code -> break
                    else -> fail()
                }
            }
        }
        skipAllWhitespaceRoot()
        if (peek() >= 0) failTrailingGarbage()
    }

    private fun scanSingleObjectRoot() {
        beginElement()
        scanValue(Role.Root, 0)
        finishElement()
        skipAllWhitespaceRoot()
        if (peek() >= 0) failTrailingGarbage()
    }

    private fun scanValue(role: Role, depth: Int) {
        countNode()
        when (peek()) {
            '{'.code -> {
                val nextDepth = depth + 1
                if (nextDepth > MAX_JSON_NESTING_DEPTH) {
                    throw SerializationException(JSON_NESTING_TOO_DEEP_MESSAGE)
                }
                scanObject(role, nextDepth)
            }
            '['.code -> {
                val nextDepth = depth + 1
                if (nextDepth > MAX_JSON_NESTING_DEPTH) {
                    throw SerializationException(JSON_NESTING_TOO_DEEP_MESSAGE)
                }
                scanArray(nextDepth)
            }
            '"'.code -> scanQuotedStringRaw()
            -1 -> fail()
            else -> scanLiteralOrNumber()
        }
    }

    private fun scanArray(depth: Int) {
        consumeNext('[')
        appendRaw('[')
        skipJsonWsAndAppend()
        if (peekIs(']')) {
            consumeNext(']')
            appendRaw(']')
            return
        }
        while (true) {
            scanValue(Role.Generic, depth)
            skipJsonWsAndAppend()
            when (readNext()) {
                ','.code -> {
                    appendRaw(',')
                    skipJsonWsAndAppend()
                    if (peekIs(']')) failTrailingComma()
                }
                ']'.code -> {
                    appendRaw(']')
                    return
                }
                else -> fail()
            }
        }
    }

    private fun scanObject(role: Role, depth: Int) {
        consumeNext('{')
        appendRaw('{')
        skipJsonWsAndAppend()
        if (peekIs('}')) {
            consumeNext('}')
            appendRaw('}')
            return
        }
        while (true) {
            val key = scanObjectKey()
            countNode()
            skipJsonWsAndAppend()
            consumeNext(':')
            appendRaw(':')
            skipJsonWsAndAppend()
            val valueStart = peek()
            if (role == Role.Root && key == "data") {
                precomputedNote = null
                if (valueStart == '{'.code) {
                    val nextDepth = depth + 1
                    if (nextDepth > MAX_JSON_NESTING_DEPTH) {
                        throw SerializationException(JSON_NESTING_TOO_DEEP_MESSAGE)
                    }
                    countNode()
                    scanObject(Role.Data, nextDepth)
                } else {
                    scanValue(Role.Generic, depth)
                }
            } else if (role == Role.Data && key == "note") {
                precomputedNote = null
                if (valueStart == '"'.code) {
                    countNode()
                    val streamed = parseNoteString()
                    precomputedNote = streamed
                } else {
                    scanValue(Role.Generic, depth)
                }
            } else {
                scanValue(Role.Generic, depth)
            }
            skipJsonWsAndAppend()
            when (readNext()) {
                ','.code -> {
                    appendRaw(',')
                    skipJsonWsAndAppend()
                    if (peekIs('}')) failTrailingComma()
                }
                '}'.code -> {
                    appendRaw('}')
                    return
                }
                else -> fail()
            }
        }
    }

    /**
     * Scans an object key: appends its raw text to [elementRaw], validates escapes, and returns
     * the decoded key when it is at most 256 chars (longer keys cannot equal "data"/"note").
     */
    private fun scanObjectKey(): String? {
        if (readNext() != '"'.code) fail()
        appendRaw('"')
        keyBuffer.setLength(0)
        var overflow = false
        while (true) {
            val c = readNext()
            if (c < 0) fail()
            if (c == '"'.code) {
                appendRaw('"')
                break
            }
            if (c < 0x20) fail()
            val decoded: Char
            if (c == '\\'.code) {
                appendRaw('\\')
                val esc = readNext()
                if (esc < 0) fail()
                decoded = when (esc) {
                    '"'.code -> { appendRaw('"'); '"' }
                    '\\'.code -> { appendRaw('\\'); '\\' }
                    '/'.code -> { appendRaw('/'); '/' }
                    'b'.code -> { appendRaw('b'); '\b' }
                    'f'.code -> { appendRaw('f'); '\u000C' }
                    'n'.code -> { appendRaw('n'); '\n' }
                    'r'.code -> { appendRaw('r'); '\r' }
                    't'.code -> { appendRaw('t'); '\t' }
                    'u'.code -> {
                        appendRaw('u')
                        readHex4AndAppendRaw()
                    }
                    else -> fail()
                }
            } else {
                appendRaw(c.toChar())
                decoded = c.toChar()
            }
            if (!overflow) {
                if (keyBuffer.length >= MAX_DECODED_KEY_CHARS) {
                    overflow = true
                } else {
                    keyBuffer.append(decoded)
                }
            }
        }
        return if (overflow) null else keyBuffer.toString()
    }

    private fun readHex4AndAppendRaw(): Char {
        var value = 0
        var i = 0
        while (i < 4) {
            val h = readNext()
            if (h < 0) fail()
            val d = hexValue(h)
            if (d < 0) fail()
            appendRaw(h.toChar())
            value = (value shl 4) or d
            i++
        }
        return value.toChar()
    }

    private fun scanQuotedStringRaw() {
        consumeNext('"')
        appendRaw('"')
        while (true) {
            val c = readNext()
            if (c < 0) fail()
            if (c == '"'.code) {
                appendRaw('"')
                return
            }
            if (c < 0x20) fail()
            if (c == '\\'.code) {
                appendRaw('\\')
                val esc = readNext()
                if (esc < 0) fail()
                when (esc) {
                    '"'.code, '\\'.code, '/'.code, 'b'.code, 'f'.code, 'n'.code, 'r'.code, 't'.code ->
                        appendRaw(esc.toChar())
                    'u'.code -> {
                        appendRaw('u')
                        readHex4AndAppendRaw()
                    }
                    else -> fail()
                }
            } else {
                appendRaw(c.toChar())
            }
        }
    }

    private fun scanLiteralOrNumber() {
        val token = StringBuilder()
        while (true) {
            val c = peek()
            if (c < 0 || isJsonWhitespace(c) || c == ','.code || c == ']'.code ||
                c == '}'.code || c == ':'.code
            ) {
                break
            }
            readNext()
            token.append(c.toChar())
            appendRaw(c.toChar())
        }
        val text = token.toString()
        if (text.isEmpty() || !isValidLiteralOrNumber(text)) fail()
    }

    /**
     * Parses a JSON string value that is a direct `data.note` value.
     *
     * Non-oversized notes stay in [elementRaw] verbatim and return null. Once decoded UTF-8 bytes
     * exceed 1,000,000, the raw value is reduced in place to `""`, the decoded prefix is replayed
     * through [StreamingBase64Stripper] into [NoteStreamCapture], and the streamed fields are
     * returned for `parseNote(..., streamedNote)`.
     *
     * Cooperative cancellation: [checkCancelled] runs at entry and after every
     * [ZoteroJsonParser.SCAN_CHECKPOINT_INTERVAL_CHARS] reads inside this note string (all reads
     * go through the local per-note reader, including `\uXXXX` escape digits).
     */
    private fun parseNoteString(): StreamedNoteContent? {
        checkCancelled()
        var pendingSteps = 0
        fun readNextForNote(): Int {
            val c = readNext()
            pendingSteps++
            if (pendingSteps == ZoteroJsonParser.SCAN_CHECKPOINT_INTERVAL_CHARS) {
                pendingSteps = 0
                checkCancelled()
            }
            return c
        }
        val noteRawStart = elementRaw.length
        appendRaw('"')
        if (readNextForNote() != '"'.code) fail()

        var rawBuilder: StringBuilder? = StringBuilder(1024)
        var decodedBytes = 0
        var pendingHigh = false
        var capture: NoteStreamCapture? = null
        var stripper: StreamingBase64Stripper? = null
        var oversized = false

        while (true) {
            val c = readNextForNote()
            if (c < 0) fail()
            if (c == '"'.code) {
                if (!oversized) appendRaw('"')
                break
            }
            if (c < 0x20) fail()
            val decoded: Char
            if (c == '\\'.code) {
                if (!oversized) appendRaw('\\')
                val esc = readNextForNote()
                if (esc < 0) fail()
                decoded = when (esc) {
                    '"'.code -> { if (!oversized) appendRaw('"'); '"' }
                    '\\'.code -> { if (!oversized) appendRaw('\\'); '\\' }
                    '/'.code -> { if (!oversized) appendRaw('/'); '/' }
                    'b'.code -> { if (!oversized) appendRaw('b'); '\b' }
                    'f'.code -> { if (!oversized) appendRaw('f'); '\u000C' }
                    'n'.code -> { if (!oversized) appendRaw('n'); '\n' }
                    'r'.code -> { if (!oversized) appendRaw('r'); '\r' }
                    't'.code -> { if (!oversized) appendRaw('t'); '\t' }
                    'u'.code -> {
                        if (!oversized) appendRaw('u')
                        readHex4AndAppendRawIf(!oversized) { readNextForNote() }
                    }
                    else -> fail()
                }
            } else {
                if (!oversized) appendRaw(c.toChar())
                decoded = c.toChar()
            }
            val bytes = when {
                decoded.isHighSurrogate() -> 3
                decoded.isLowSurrogate() -> if (pendingHigh) 1 else 3
                decoded.code <= 0x7F -> 1
                decoded.code <= 0x7FF -> 2
                else -> 3
            }
            pendingHigh = decoded.isHighSurrogate()
            if (!oversized) {
                rawBuilder!!.append(decoded)
                decodedBytes += bytes
                if (decodedBytes > ZoteroJsonParser.MAX_STORED_NOTE_HTML_UTF8_BYTES) {
                    oversized = true
                    // Rebind elementRaw to a small builder so the oversized note's multi-MB char
                    // buffer becomes unreachable instead of staying retained for the rest of the scan.
                    elementRaw = StringBuilder(noteRawStart + 2).append(elementRaw, 0, noteRawStart).append("\"\"")
                    val newCapture = NoteStreamCapture()
                    val newStripper = StreamingBase64Stripper(newCapture)
                    newStripper.feedAll(rawBuilder!!)
                    // Release the decoded prefix builder as soon as the stripper consumed it.
                    rawBuilder = null
                    capture = newCapture
                    stripper = newStripper
                    oversizedNoteCount++
                }
            } else {
                stripper!!.feed(decoded)
            }
        }

        if (!oversized) return null

        val finishedCapture = capture!!
        val finishedStripper = stripper!!
        finishedStripper.finish()
        val streamed = finishedCapture.finish(checkCancelled)
        if (finishedCapture.maxCaptureChars > maxNoteCaptureChars) {
            maxNoteCaptureChars = finishedCapture.maxCaptureChars
        }
        if (finishedStripper.maxPendingChars > maxStripperPendingChars) {
            maxStripperPendingChars = finishedStripper.maxPendingChars
        }
        return streamed
    }

    private fun readHex4AndAppendRawIf(appendRawChars: Boolean, read: () -> Int): Char {
        var value = 0
        var i = 0
        while (i < 4) {
            val h = read()
            if (h < 0) fail()
            val d = hexValue(h)
            if (d < 0) fail()
            if (appendRawChars) appendRaw(h.toChar())
            value = (value shl 4) or d
            i++
        }
        return value.toChar()
    }

    private companion object {
        const val MAX_DECODED_KEY_CHARS = 256
    }
}

// -----------------------------------------------------------------------------
// item_versions / deleted streaming parsers (flat cursor, no tree, no full copy)
// -----------------------------------------------------------------------------

private val KNOWN_DELETED_FIELDS: Set<String> = setOf("collections", "items", "searches", "tags")

/**
 * Mirrors the legacy `JsonPrimitive.longOrNull ?: contentOrNull.trim().toLongOrNull() ?: 0L`
 * conversion used by [ZoteroJsonParser.parseItemVersions], including kotlinx's exponent-form
 * numeric literals (for example `1e3`) while keeping fraction forms like `12.0` at 0.
 */
private fun legacyVersionLongOrNull(token: String): Long =
    JsonPrimitive(token).longOrNull ?: token.trim().toLongOrNull() ?: 0L

private fun readVersionValue(cursor: FlatJsonCursor, rootDepth: Int): Long = when (cursor.peek()) {
    '"'.code -> legacyVersionLongOrNull(cursor.readStringToken())
    '{'.code, '['.code -> {
        cursor.skipValue(depth = rootDepth)
        0L
    }
    else -> legacyVersionLongOrNull(cursor.readLiteralOrNumberToken())
}

/**
 * Collision state for one trimmed versions key that has at least one raw key differing from its
 * trimmed form. The legacy parser iterates unique raw keys in first-occurrence order (last value
 * per raw key) and writes `result[rawKey.trim()]`, so the final value is the last value of the raw
 * key whose first occurrence is latest (ties impossible: first occurrences are unique). Normal
 * Zotero responses use only canonical raw keys and never allocate this holder.
 */
private class VersionKeyCollision(
    var winnerRawKey: String,
    var canonicalSeen: Boolean,
    val nonCanonicalRawKeys: MutableSet<String>
)

private fun recordVersionEntry(
    result: LinkedHashMap<String, Long>,
    collisions: HashMap<String, VersionKeyCollision>,
    rawKey: String,
    trimmedKey: String,
    version: Long
) {
    val collision = collisions[trimmedKey]
    if (collision == null) {
        if (rawKey == trimmedKey) {
            // Fast path: a canonical raw key with no collision state yet is the only writer.
            result[trimmedKey] = version
        } else {
            // result already contains this trimmed key iff the canonical raw key appeared earlier.
            collisions[trimmedKey] = VersionKeyCollision(
                winnerRawKey = rawKey,
                canonicalSeen = result.containsKey(trimmedKey),
                nonCanonicalRawKeys = hashSetOf(rawKey)
            )
            result[trimmedKey] = version
        }
        return
    }
    if (rawKey == trimmedKey) {
        if (!collision.canonicalSeen) {
            // The canonical raw key appears for the first time, so its first occurrence is newest.
            collision.canonicalSeen = true
            collision.winnerRawKey = rawKey
            result[trimmedKey] = version
        } else if (collision.winnerRawKey == rawKey) {
            result[trimmedKey] = version
        }
    } else if (collision.nonCanonicalRawKeys.add(rawKey)) {
        collision.winnerRawKey = rawKey
        result[trimmedKey] = version
    } else if (collision.winnerRawKey == rawKey) {
        result[trimmedKey] = version
    }
}

/**
 * Streaming counterpart of [ZoteroJsonParser.parseItemVersions] returning a `LinkedHashMap` in
 * first-seen trimmed-key order. It reproduces the legacy whole-tree semantics exactly, including
 * non-standard repeated raw keys and raw keys that collide after trimming: the legacy `JsonObject`
 * iterates raw keys in first-occurrence order with last-value-wins per raw key, then writes
 * `result[key.trim()]`, so each trimmed key takes the last value of the raw key whose first
 * occurrence is latest. Canonical duplicate keys take the zero-allocation fast path; collision
 * state is allocated only when a raw key differs from its trimmed form.
 *
 * Bodies of at most [threshold] characters are delegated to the legacy whole-tree parser
 * unchanged; longer bodies are validated and decoded with [FlatJsonCursor] without building a
 * `JsonElement` tree or a full copy of the input.
 */
internal fun parseItemVersionsStreaming(
    reader: Reader,
    threshold: Int = SMALL_BATCH_FULL_BUFFER_CHARS
): Map<String, Long> {
    require(threshold >= 0) { "threshold must be >= 0" }
    val source: CharSource
    if (threshold == 0) {
        source = ReplayCharSource("", reader)
    } else {
        val prefix = StringBuilder(minOf(threshold.toLong() + 1L, 16_384L).toInt())
        val chunk = CharArray(8192)
        var hitLimit = false
        var eof = false
        while (prefix.length <= threshold) {
            val want = minOf(
                chunk.size.toLong(),
                threshold.toLong() + 1L - prefix.length.toLong()
            ).toInt()
            val read = reader.read(chunk, 0, want)
            if (read < 0) {
                eof = true
                break
            }
            if (read > 0) {
                prefix.append(chunk, 0, read)
                if (prefix.length > threshold) hitLimit = true
            }
        }
        if (eof && !hitLimit) return ZoteroJsonParser.parseItemVersions(prefix.toString())
        source = ReplayCharSource(prefix.toString(), reader)
    }

    val cursor = FlatJsonCursor(source)
    cursor.skipAllWhitespaceRoot()
    if (cursor.eof()) return emptyMap()
    val result = LinkedHashMap<String, Long>()
    when (cursor.peek()) {
        '{'.code -> {
            cursor.consume('{')
            cursor.skipWs()
            if (cursor.peekIs('}')) {
                cursor.consume('}')
            } else {
                val collisions = HashMap<String, VersionKeyCollision>()
                while (true) {
                    val key = cursor.readStringToken()
                    val trimmedKey = key.trim()
                    cursor.skipWs()
                    cursor.consume(':')
                    cursor.skipWs()
                    val version = readVersionValue(cursor, rootDepth = 1)
                    if (trimmedKey.isNotEmpty()) {
                        recordVersionEntry(result, collisions, key, trimmedKey, version)
                    }
                    cursor.skipWs()
                    when (cursor.next()) {
                        ','.code -> {
                            cursor.skipWs()
                            if (cursor.peekIs('}')) cursor.failTrailingComma()
                        }
                        '}'.code -> break
                        else -> cursor.fail()
                    }
                }
            }
            cursor.skipAllWhitespaceRoot()
            if (!cursor.eof()) cursor.failTrailingGarbage()
        }
        else -> {
            cursor.skipRootValue()
            cursor.skipAllWhitespaceRoot()
            if (!cursor.eof()) cursor.failTrailingGarbage()
            return emptyMap()
        }
    }
    return result
}

/**
 * Streaming counterpart of [ZoteroJsonParser.parseDeleted]. Known fields are exact-match decoded
 * keys; the last duplicate wins; arrays keep first-seen order with trimmed non-empty elements.
 * Bodies of at most [threshold] characters use the legacy parser unchanged.
 */
internal fun parseDeletedStreaming(
    reader: Reader,
    threshold: Int = SMALL_BATCH_FULL_BUFFER_CHARS
): ZoteroDeletedResponseDto {
    require(threshold >= 0) { "threshold must be >= 0" }
    val source: CharSource
    if (threshold == 0) {
        source = ReplayCharSource("", reader)
    } else {
        val prefix = StringBuilder(minOf(threshold.toLong() + 1L, 16_384L).toInt())
        val chunk = CharArray(8192)
        var hitLimit = false
        var eof = false
        while (prefix.length <= threshold) {
            val want = minOf(
                chunk.size.toLong(),
                threshold.toLong() + 1L - prefix.length.toLong()
            ).toInt()
            val read = reader.read(chunk, 0, want)
            if (read < 0) {
                eof = true
                break
            }
            if (read > 0) {
                prefix.append(chunk, 0, read)
                if (prefix.length > threshold) hitLimit = true
            }
        }
        if (eof && !hitLimit) return ZoteroJsonParser.parseDeleted(prefix.toString())
        source = ReplayCharSource(prefix.toString(), reader)
    }

    val cursor = FlatJsonCursor(source)
    cursor.skipAllWhitespaceRoot()
    if (cursor.eof()) return ZoteroDeletedResponseDto()
    val fields = HashMap<String, LinkedHashSet<String>>(4)
    when (cursor.peek()) {
        '{'.code -> {
            cursor.consume('{')
            cursor.skipWs()
            if (cursor.peekIs('}')) {
                cursor.consume('}')
            } else {
                while (true) {
                    val key = cursor.readStringToken()
                    cursor.skipWs()
                    cursor.consume(':')
                    cursor.skipWs()
                    if (key in KNOWN_DELETED_FIELDS) {
                        val set = LinkedHashSet<String>()
                        if (cursor.peek() == '['.code) {
                            cursor.consume('[')
                            cursor.skipWs()
                            if (!cursor.peekIs(']')) {
                                while (true) {
                                    when (cursor.peek()) {
                                        '"'.code -> {
                                            val v = cursor.readStringToken().trim()
                                            if (v.isNotEmpty()) set.add(v)
                                        }
                                        '{'.code, '['.code -> cursor.skipValue(depth = 2)
                                        else -> {
                                            val token = cursor.readLiteralOrNumberToken()
                                            if (token != "null") {
                                                val v = token.trim()
                                                if (v.isNotEmpty()) set.add(v)
                                            }
                                        }
                                    }
                                    cursor.skipWs()
                                    when (cursor.next()) {
                                        ','.code -> {
                                            cursor.skipWs()
                                            if (cursor.peekIs(']')) cursor.failTrailingComma()
                                        }
                                        ']'.code -> break
                                        else -> cursor.fail()
                                    }
                                }
                            } else {
                                cursor.consume(']')
                            }
                        } else {
                            cursor.skipValue(depth = 1)
                        }
                        fields[key] = set
                    } else {
                        cursor.skipValue(depth = 1)
                    }
                    cursor.skipWs()
                    when (cursor.next()) {
                        ','.code -> {
                            cursor.skipWs()
                            if (cursor.peekIs('}')) cursor.failTrailingComma()
                        }
                        '}'.code -> break
                        else -> cursor.fail()
                    }
                }
            }
            cursor.skipAllWhitespaceRoot()
            if (!cursor.eof()) cursor.failTrailingGarbage()
        }
        else -> {
            cursor.skipRootValue()
            cursor.skipAllWhitespaceRoot()
            if (!cursor.eof()) cursor.failTrailingGarbage()
            return ZoteroDeletedResponseDto()
        }
    }
    return ZoteroDeletedResponseDto(
        collections = fields["collections"]?.toList() ?: emptyList(),
        items = fields["items"]?.toList() ?: emptyList(),
        searches = fields["searches"]?.toList() ?: emptyList(),
        tags = fields["tags"]?.toList() ?: emptyList()
    )
}
