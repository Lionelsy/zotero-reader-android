package io.github.lionelsy.zoteroreader.data.zotero

import kotlinx.coroutines.CancellationException
import okhttp3.ResponseBody
import okio.Buffer
import retrofit2.Response
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackInputStream
import java.io.Reader
import java.nio.charset.Charset

/**
 * Hard response-size ceilings for the Zotero sync endpoints and the parser budgets shared with
 * the streaming JSON reader.
 *
 * These are implementation limits rather than user configuration: the sync repository snapshots
 * [SyncResponseLimits] at the start of each fetch so a single response can never pull an
 * unbounded body into memory.
 */
internal const val KEY_INFO_MAX_RESPONSE_BYTES = 1L * 1024L * 1024L
internal const val COLLECTIONS_PAGE_MAX_RESPONSE_BYTES = 8L * 1024L * 1024L
internal const val ITEM_VERSIONS_MAX_RESPONSE_BYTES = 32L * 1024L * 1024L
internal const val DELETED_MAX_RESPONSE_BYTES = 16L * 1024L * 1024L
internal const val ITEMS_BATCH_MAX_RESPONSE_BYTES = 32L * 1024L * 1024L
internal const val TOP_ITEMS_PAGE_MAX_RESPONSE_BYTES = 32L * 1024L * 1024L
internal const val ERROR_BODY_MAX_RESPONSE_BYTES = 1L * 1024L * 1024L
internal const val MAX_STREAM_ELEMENT_TEXT_CHARS = 6_500_000
internal const val MAX_STREAM_ELEMENT_NODES = 100_000
internal const val SMALL_BATCH_FULL_BUFFER_CHARS = 262_144
internal const val MAX_JSON_NESTING_DEPTH = 128
internal const val MAX_SCALAR_ROOT_CHARS = 6_500_000
internal const val NOTE_CAPTURE_BYTE_GOAL = 1_000_064
internal const val BOUNDED_READ_CHUNK_BYTES = 64L * 1024L
internal const val STREAM_OBSERVED_OVERHEAD_BYTES = 8_192L

/**
 * Size ceilings and parser budgets for one sync run. Defaults reference the top-level constants;
 * tests may copy a single field to force a boundary path without touching production defaults.
 */
internal data class SyncResponseLimits(
    val keyInfoBytes: Long = KEY_INFO_MAX_RESPONSE_BYTES,
    val collectionsPageBytes: Long = COLLECTIONS_PAGE_MAX_RESPONSE_BYTES,
    val itemVersionsBytes: Long = ITEM_VERSIONS_MAX_RESPONSE_BYTES,
    val deletedBytes: Long = DELETED_MAX_RESPONSE_BYTES,
    val itemsBatchBytes: Long = ITEMS_BATCH_MAX_RESPONSE_BYTES,
    val topItemsPageBytes: Long = TOP_ITEMS_PAGE_MAX_RESPONSE_BYTES,
    val errorBodyBytes: Long = ERROR_BODY_MAX_RESPONSE_BYTES,
    val streamElementChars: Int = MAX_STREAM_ELEMENT_TEXT_CHARS,
    val smallBatchFullBufferChars: Int = SMALL_BATCH_FULL_BUFFER_CHARS,
    val streamElementNodes: Int = MAX_STREAM_ELEMENT_NODES
) {
    fun streamParseLimits(): StreamParseLimits =
        StreamParseLimits(streamElementChars, smallBatchFullBufferChars, streamElementNodes)
}

/**
 * Parser budgets handed to the streaming items/top JSON scanner: the maximum text kept for one
 * element, the threshold below which a body may use the legacy whole-tree parser, and the
 * maximum number of nodes one element may contain.
 */
internal data class StreamParseLimits(
    val maxElementTextChars: Int = MAX_STREAM_ELEMENT_TEXT_CHARS,
    val fullBufferThresholdChars: Int = SMALL_BATCH_FULL_BUFFER_CHARS,
    val maxElementNodes: Int = MAX_STREAM_ELEMENT_NODES
)

/**
 * A response body or error body exceeded its endpoint ceiling.
 *
 * [endpoint] is always one of the fixed literals `key_info`, `collections`, `item_versions`,
 * `deleted`, `items_batch` or `top_items`, so the fixed message never carries URLs, keys or
 * payload bytes. It is a [RuntimeException], not an `IOException`, so a size failure is not
 * mistaken for a retryable network error by callers that distinguish the two.
 */
internal class ResponseTooLargeException(
    val limitBytes: Long,
    val observedBytes: Long? = null,
    val endpoint: String? = null
) : RuntimeException(
    "Zotero response too large (endpoint=${endpoint ?: "unknown"}, limitBytes=$limitBytes, observedBytes=${observedBytes ?: -1L})"
)

/**
 * A single parsed element exceeded its text or node budget.
 *
 * [observedChars] is always reported as `limitChars + 1` (and subclasses keep the same fixed
 * reporting convention) so the fixed message never exposes the real block or element size.
 */
internal open class RecordTooLargeException(
    val limitChars: Int,
    val observedChars: Int,
    message: String = "Zotero record too large (limitChars=$limitChars, observedChars=$observedChars)"
) : RuntimeException(message)

/**
 * A single parsed element contained more JSON nodes than the per-element node budget allows.
 *
 * Extends [RecordTooLargeException] so the sync layer treats it as the same size-limit outcome
 * as an oversized element text buffer. [observedNodes] is always `limitNodes + 1`.
 */
internal class ElementNodeLimitException(
    val limitNodes: Int,
    val observedNodes: Int
) : RecordTooLargeException(
    limitNodes,
    observedNodes,
    "Zotero element too complex (limitNodes=$limitNodes, observedNodes=$observedNodes)"
)

/**
 * An [InputStream] that delivers at most [maxBytes] bytes from [upstream] and throws
 * [ResponseTooLargeException] as soon as the first byte beyond the ceiling is observed.
 *
 * A read that ends exactly at [maxBytes] succeeds; the next read observes `maxBytes + 1` and
 * fails. Both the single-byte [read] and the bulk [read] share one counter, and both invoke
 * [checkActive] before touching [upstream] and again after the upstream read returns data but
 * before accumulating or comparing against the limit, so a cancelled coroutine wins over a
 * simultaneous limit violation.
 */
internal class BoundedResponseInputStream(
    private val upstream: InputStream,
    private val maxBytes: Long,
    private val endpoint: String,
    private val checkActive: () -> Unit = {}
) : InputStream() {

    init {
        require(maxBytes in 0L..(Long.MAX_VALUE - 1L)) { "invalid maxBytes: $maxBytes" }
    }

    private var total = 0L

    override fun read(): Int {
        checkActive()
        val b = upstream.read()
        if (b < 0) return -1
        checkActive()
        total += 1L
        if (total > maxBytes) throw ResponseTooLargeException(maxBytes, total, endpoint)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
        checkActive()
        val remaining = maxBytes - total
        val want = minOf(len.toLong(), remaining + 1L, BOUNDED_READ_CHUNK_BYTES).toInt()
        if (want <= 0) {
            // Unreachable by construction: maxBytes is validated in init, total never exceeds
            // maxBytes without throwing, len > 0 and BOUNDED_READ_CHUNK_BYTES >= 1. This is an
            // assertion, not an "EOF" signal.
            throw IllegalStateException("unreachable bounded read want=$want")
        }
        val n = upstream.read(b, off, want)
        if (n < 0) return -1
        checkActive()
        total += n.toLong()
        if (total > maxBytes) throw ResponseTooLargeException(maxBytes, total, endpoint)
        return n
    }

    override fun close() = upstream.close()
}

/**
 * Reads a small endpoint body as text with a hard byte ceiling.
 *
 * Checks cancellation first, then rejects a declared `Content-Length` above [maxBytes] without
 * reading a single byte. Otherwise reads in bounded chunks (`want = min(remaining + 1, 64 KiB)`)
 * so the buffer never exceeds `maxBytes + 1` bytes and cancellation is observed after every
 * underlying read and once more at EOF. Decoding uses the response charset (UTF-8 default)
 * exactly like `ResponseBody.string()`. Callers own closing [body] (for example via `use`).
 */
internal fun readBoundedText(
    body: ResponseBody,
    maxBytes: Long,
    endpoint: String,
    checkActive: () -> Unit = {}
): String {
    require(maxBytes in 0L..(Long.MAX_VALUE - 1L)) { "invalid maxBytes: $maxBytes" }
    checkActive()
    val declared = body.contentLength()
    if (declared > maxBytes) throw ResponseTooLargeException(maxBytes, declared, endpoint)
    val source = body.source()
    val buffer = Buffer()
    while (true) {
        val remaining = maxBytes - buffer.size
        val want = minOf(remaining + 1L, BOUNDED_READ_CHUNK_BYTES)
        val read = source.read(buffer, want)
        if (read == -1L) break
        checkActive()
        if (buffer.size > maxBytes) {
            throw ResponseTooLargeException(maxBytes, minOf(buffer.size, maxBytes + 1L), endpoint)
        }
    }
    checkActive()
    val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    val bomPrefix = ByteArray(4)
    val bomLength = minOf(4L, buffer.size).toInt()
    for (index in 0 until bomLength) bomPrefix[index] = buffer[index.toLong()]
    val bom = matchBom(bomPrefix, bomLength, charset)
    if (bom.length > 0) buffer.skip(bom.length.toLong())
    return buffer.readString(bom.charset)
}

/**
 * Consumes a response body through a bounded [InputStream] and decodes characters with a
 * [Reader] (default response charset, UTF-8 fallback) in one pass.
 *
 * Cancellation is checked before the declared-length precheck and once more before reading, so
 * an already cancelled coroutine sees its `CancellationException` even when the server declared
 * an oversized body. Inside the consume loop, [BoundedResponseInputStream] enforces [maxBytes]
 * and checks cancellation before and after every upstream read. The reader is always closed
 * (`use`), which closes the bounded stream and its upstream source.
 */
internal fun <T> readBoundedChars(
    body: ResponseBody,
    maxBytes: Long,
    endpoint: String,
    checkActive: () -> Unit = {},
    consume: (Reader) -> T
): T {
    require(maxBytes in 0L..(Long.MAX_VALUE - 1L)) { "invalid maxBytes: $maxBytes" }
    checkActive()
    val declared = body.contentLength()
    if (declared > maxBytes) throw ResponseTooLargeException(maxBytes, declared, endpoint)
    checkActive()
    val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    val bounded = BoundedResponseInputStream(body.byteStream(), maxBytes, endpoint, checkActive)
    val pushback = PushbackInputStream(bounded, 4)
    try {
        val prefix = ByteArray(4)
        var filled = 0
        while (filled < prefix.size) {
            val read = pushback.read(prefix, filled, prefix.size - filled)
            if (read < 0) break
            filled += read
        }
        val bom = matchBom(prefix, filled, charset)
        if (filled > bom.length) {
            pushback.unread(prefix, bom.length, filled - bom.length)
        }
        return InputStreamReader(pushback, bom.charset).use { reader -> consume(reader) }
    } catch (t: Throwable) {
        try {
            pushback.close()
        } catch (_: Exception) {
            // Never mask the primary failure.
        }
        throw t
    }
}

// Mirrors OkHttp 4.12's Util.UNICODE_BOMS exactly, including its literal UTF-32 constants
// (0000ffff / ffff0000 rather than the standard 0000feff / fffe0000) and its option order:
// UTF-8, UTF-16BE, UTF-16LE, UTF-32BE, UTF-32LE. ResponseBody.string() consumes whichever entry
// this list matches, so mirroring it byte-for-byte preserves decoding parity (a standard
// UTF-32BE BOM matches nothing and a standard UTF-32LE BOM is consumed as UTF-16LE).
private val BOM_UTF8 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
private val BOM_UTF16_BE = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
private val BOM_UTF16_LE = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
private val BOM_UTF32_BE = byteArrayOf(0x00, 0x00, 0xFF.toByte(), 0xFF.toByte())
private val BOM_UTF32_LE = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00)

private class BomMatch(val charset: Charset, val length: Int)

/**
 * Mirrors OkHttp 4.12's `Util.readBomAsCharset` + `source.select(UNICODE_BOMS)`: a leading BOM
 * from OkHttp's option table is consumed and selects the matching charset, exactly like
 * `ResponseBody.string()`.
 */
private fun matchBom(prefix: ByteArray, prefixLength: Int, defaultCharset: Charset): BomMatch {
    fun matches(candidate: ByteArray): Boolean {
        if (prefixLength < candidate.size) return false
        for (index in candidate.indices) {
            if (prefix[index] != candidate[index]) return false
        }
        return true
    }
    return when {
        matches(BOM_UTF8) -> BomMatch(Charsets.UTF_8, BOM_UTF8.size)
        matches(BOM_UTF16_BE) -> BomMatch(Charsets.UTF_16BE, BOM_UTF16_BE.size)
        matches(BOM_UTF16_LE) -> BomMatch(Charsets.UTF_16LE, BOM_UTF16_LE.size)
        matches(BOM_UTF32_BE) -> BomMatch(Charsets.UTF_32BE, BOM_UTF32_BE.size)
        matches(BOM_UTF32_LE) -> BomMatch(Charsets.UTF_32LE, BOM_UTF32_LE.size)
        else -> BomMatch(defaultCharset, 0)
    }
}

/**
 * Best-effort close of an OkHttp response: closes the error body, the success body and the raw
 * response (in that order). [CancellationException] is rethrown unchanged so cancellation is
 * never swallowed; other `Exception`s from a failing close are ignored so cleanup never masks an
 * in-flight failure. `OutOfMemoryError` and other `Error`s propagate naturally.
 */
internal fun closeResponseQuietly(response: Response<ResponseBody>?) {
    if (response == null) return
    try {
        response.errorBody()?.close()
        response.body()?.close()
        response.raw()?.close()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        // Best-effort cleanup only: never mask an in-flight exception.
    }
}
