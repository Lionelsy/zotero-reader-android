package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.data.updates.CountingBodyInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response as OkHttpResponse
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.SyncStage
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import okio.ForwardingSource
import retrofit2.Response
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Deterministic [Source] that delivers at most [step] bytes per `read` and reports each read.
 * Used by the bounded-read tests instead of depending on socket/chunk segmentation.
 */
private class SteppingSource(
    private val bytes: ByteArray,
    private val step: Int,
    private val onRead: (Int) -> Unit = {}
) : Source {
    private var position = 0

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (position >= bytes.size) return -1L
        val n = minOf(byteCount, (bytes.size - position).toLong(), step.toLong()).toInt()
        sink.write(bytes, position, n)
        position += n
        onRead(n)
        return n.toLong()
    }

    override fun timeout(): Timeout = Timeout.NONE

    override fun close() {}
}

/** Deterministic [InputStream] whose bulk reads return at most [step] bytes at a time. */
private class SteppingInputStream(
    private val bytes: ByteArray,
    private val step: Int
) : InputStream() {
    private var position = 0
    var readCalls = 0
        private set

    override fun read(): Int {
        readCalls++
        if (position >= bytes.size) return -1
        return bytes[position++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        readCalls++
        if (len == 0) return 0
        if (position >= bytes.size) return -1
        val n = minOf(len, step, bytes.size - position)
        System.arraycopy(bytes, position, b, off, n)
        position += n
        return n
    }
}

private fun deterministicBody(
    bytes: ByteArray,
    step: Int = 4096,
    declaredLength: Long = -1L,
    contentType: MediaType? = "application/json".toMediaType(),
    onRead: (Int) -> Unit = {}
): ResponseBody {
    val source = SteppingSource(bytes, step, onRead).buffer()
    return object : ResponseBody() {
        override fun contentType(): MediaType? = contentType
        override fun contentLength(): Long = declaredLength
        override fun source(): BufferedSource = source
    }
}

private fun bodyOf(
    bytes: ByteArray,
    contentType: MediaType? = "application/json".toMediaType()
): ResponseBody {
    val source = Buffer().write(bytes)
    return object : ResponseBody() {
        override fun contentType(): MediaType? = contentType
        override fun contentLength(): Long = bytes.size.toLong()
        override fun source(): BufferedSource = source
    }
}

private class TrackedBody(
    private val bytes: ByteArray,
    private val declaredLength: Long = bytes.size.toLong(),
    private val contentType: MediaType? = "application/json".toMediaType(),
    private val failAfterBytes: Int = Int.MAX_VALUE,
    private val onRead: (Int) -> Unit = {}
) : ResponseBody() {
    var sourceCalls = 0
        private set
    var bytesRead = 0
        private set
    var closed = false
        private set

    override fun contentType(): MediaType? = contentType

    override fun contentLength(): Long = declaredLength

    override fun source(): BufferedSource {
        sourceCalls++
        val upstream = object : Source {
            private var position = 0

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (position >= failAfterBytes) {
                    throw IOException("simulated read failure after $position bytes")
                }
                if (position >= bytes.size) return -1L
                val allowed = minOf(
                    byteCount,
                    (bytes.size - position).toLong(),
                    (failAfterBytes - position).toLong()
                )
                val n = allowed.toInt()
                if (n <= 0) return -1L
                sink.write(bytes, position, n)
                position += n
                bytesRead += n
                onRead(n)
                return n.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() {}
        }
        return upstream.buffer()
    }

    override fun close() {
        closed = true
    }
}

private class ThrowingCloseBody(
    private val failure: Throwable
) : ResponseBody() {
    private val delegate = Buffer().writeUtf8("error")

    override fun contentType(): MediaType? = "text/plain".toMediaType()

    override fun contentLength(): Long = 5L

    override fun source(): BufferedSource = delegate

    override fun close() {
        throw failure
    }
}

private class GeneratedBody(
    private val totalBytes: Int,
    private val declaredLength: Long,
    private val byteValue: Byte,
    private val chunkSize: Int = 4096
) : ResponseBody() {
    var bytesRead = 0
        private set
    var closed = false
        private set
    private val chunk = ByteArray(chunkSize) { byteValue }

    override fun contentType(): MediaType? = "application/json".toMediaType()

    override fun contentLength(): Long = declaredLength

    override fun source(): BufferedSource {
        val upstream = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (bytesRead >= totalBytes) return -1L
                if (byteCount == 0L) return 0L
                val n = minOf(byteCount, (totalBytes - bytesRead).toLong(), chunk.size.toLong()).toInt()
                sink.write(chunk, 0, n)
                bytesRead += n
                return n.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() {}
        }
        return upstream.buffer()
    }

    override fun close() {
        closed = true
    }
}

private fun sampleUtf8Bytes(): ByteArray =
    byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
        "中文 😀 ".toByteArray(Charsets.UTF_8) +
        byteArrayOf(
            0xE4.toByte(), 0xBD.toByte(), 0xFF.toByte(), 0x80.toByte(),
            0xC3.toByte(), 0x28, 0xE4.toByte(), 0xBD.toByte()
        )

private fun readAllBytes(body: ResponseBody): ByteArray = body.source().use { it.readByteArray() }

/**
 * P1-7 response bounding helpers: limit constants, exception contracts, bounded readers,
 * quiet response cleanup, and the OkHttp error-body limit interceptor.
 *
 * Every test here exercises production helpers directly, plus MockWebServer/OkHttp for the
 * interceptor and streaming behavior; repository-level retry/error-mapping behavior is
 * covered separately.
 */
class ZoteroResponseBoundsTest {

    private lateinit var server: MockWebServer

    @Before
    fun startServer() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stopServer() {
        server.shutdown()
    }

    @Test
    fun limitsDefaults_matchContract() {
        val limits = SyncResponseLimits()
        assertEquals(1L * 1024L * 1024L, limits.keyInfoBytes)
        assertEquals(8L * 1024L * 1024L, limits.collectionsPageBytes)
        assertEquals(32L * 1024L * 1024L, limits.itemVersionsBytes)
        assertEquals(16L * 1024L * 1024L, limits.deletedBytes)
        assertEquals(32L * 1024L * 1024L, limits.itemsBatchBytes)
        assertEquals(32L * 1024L * 1024L, limits.topItemsPageBytes)
        assertEquals(1L * 1024L * 1024L, limits.errorBodyBytes)
        assertEquals(6_500_000, limits.streamElementChars)
        assertEquals(262_144, limits.smallBatchFullBufferChars)
        assertEquals(100_000, limits.streamElementNodes)

        assertEquals(limits.keyInfoBytes, KEY_INFO_MAX_RESPONSE_BYTES)
        assertEquals(limits.collectionsPageBytes, COLLECTIONS_PAGE_MAX_RESPONSE_BYTES)
        assertEquals(limits.itemVersionsBytes, ITEM_VERSIONS_MAX_RESPONSE_BYTES)
        assertEquals(limits.deletedBytes, DELETED_MAX_RESPONSE_BYTES)
        assertEquals(limits.itemsBatchBytes, ITEMS_BATCH_MAX_RESPONSE_BYTES)
        assertEquals(limits.topItemsPageBytes, TOP_ITEMS_PAGE_MAX_RESPONSE_BYTES)
        assertEquals(limits.errorBodyBytes, ERROR_BODY_MAX_RESPONSE_BYTES)
        assertEquals(limits.streamElementChars, MAX_STREAM_ELEMENT_TEXT_CHARS)
        assertEquals(limits.smallBatchFullBufferChars, SMALL_BATCH_FULL_BUFFER_CHARS)
        assertEquals(limits.streamElementNodes, MAX_STREAM_ELEMENT_NODES)
        assertTrue(
            "itemsBatchBytes=${limits.itemsBatchBytes} must cover the existing large fixture",
            limits.itemsBatchBytes >= 14_015_474L
        )
        assertTrue(
            "itemsBatchBytes=${limits.itemsBatchBytes} must be at least 16 MiB",
            limits.itemsBatchBytes >= 16L * 1024L * 1024L
        )
        assertEquals(ERROR_BODY_MAX_RESPONSE_BYTES, limits.errorBodyBytes)
        assertEquals(100_000, MAX_STREAM_ELEMENT_NODES)
        assertEquals(100_000, SyncResponseLimits().streamElementNodes)
        assertEquals(100_000, StreamParseLimits().maxElementNodes)
        assertEquals(128, MAX_JSON_NESTING_DEPTH)
        assertEquals(MAX_STREAM_ELEMENT_TEXT_CHARS, MAX_SCALAR_ROOT_CHARS)
        assertEquals(1_000_064, NOTE_CAPTURE_BYTE_GOAL)
        assertEquals(64L * 1024L, BOUNDED_READ_CHUNK_BYTES)
        assertEquals(8_192L, STREAM_OBSERVED_OVERHEAD_BYTES)

        val parseLimits = limits.streamParseLimits()
        assertEquals(StreamParseLimits(6_500_000, 262_144, 100_000), parseLimits)
        assertEquals(limits.streamElementChars, parseLimits.maxElementTextChars)
        assertEquals(limits.smallBatchFullBufferChars, parseLimits.fullBufferThresholdChars)
        assertEquals(limits.streamElementNodes, parseLimits.maxElementNodes)
        assertEquals(parseLimits, StreamParseLimits())

        val custom = limits.copy(
            streamElementChars = 4096,
            smallBatchFullBufferChars = 1024,
            streamElementNodes = 32
        )
        assertEquals(StreamParseLimits(4096, 1024, 32), custom.streamParseLimits())
    }

    @Test
    fun responseTooLargeException_isRuntimeNotIoAndFixedMessage() {
        val failure = ResponseTooLargeException(1024L, 2048L, "item_versions")
        assertTrue(RuntimeException::class.java.isAssignableFrom(failure.javaClass))
        assertFalse("a size failure must not look like a retryable IOException", IOException::class.java.isAssignableFrom(failure.javaClass))
        assertFalse("a size failure must not be a ZoteroSyncException", ZoteroSyncException::class.java.isAssignableFrom(failure.javaClass))
        assertEquals(1024L, failure.limitBytes)
        assertEquals(2048L, failure.observedBytes)
        assertEquals("item_versions", failure.endpoint)
        assertEquals(
            "Zotero response too large (endpoint=item_versions, limitBytes=1024, observedBytes=2048)",
            failure.message
        )

        val minimal = ResponseTooLargeException(limitBytes = 99L)
        assertNull(minimal.observedBytes)
        assertNull(minimal.endpoint)
        assertEquals(
            "Zotero response too large (endpoint=unknown, limitBytes=99, observedBytes=-1)",
            minimal.message
        )
    }

    @Test
    fun recordTooLargeException_fieldsAndFixedMessage() {
        val failure = RecordTooLargeException(limitChars = 6_500_000, observedChars = 6_500_001)
        assertTrue(RuntimeException::class.java.isAssignableFrom(failure.javaClass))
        assertEquals(6_500_000, failure.limitChars)
        assertEquals(6_500_001, failure.observedChars)
        assertEquals(
            "Zotero record too large (limitChars=6500000, observedChars=6500001)",
            failure.message
        )

        val custom = RecordTooLargeException(100, 101, "custom fixed message")
        assertEquals("custom fixed message", custom.message)
        assertEquals(100, custom.limitChars)
        assertEquals(101, custom.observedChars)
    }

    @Test
    fun elementNodeLimitException_isRecordTooLargeAndFixedMessage() {
        val failure = ElementNodeLimitException(limitNodes = 100_000, observedNodes = 100_001)
        assertTrue(RecordTooLargeException::class.java.isAssignableFrom(failure.javaClass))
        assertTrue(RuntimeException::class.java.isAssignableFrom(failure.javaClass))
        assertEquals(100_000, failure.limitNodes)
        assertEquals(100_001, failure.observedNodes)
        assertEquals(100_000, failure.limitChars)
        assertEquals(100_001, failure.observedChars)
        assertEquals(
            "Zotero element too complex (limitNodes=100000, observedNodes=100001)",
            failure.message
        )
    }

    @Test
    fun readBoundedText_normalSmallBodyReturnsText() {
        val payload = "{\"version\":\"12345\",\"library\":{\"type\":\"user\"}}"
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val text = bodyOf(bytes).use { body ->
            readBoundedText(body, KEY_INFO_MAX_RESPONSE_BYTES, "key_info")
        }
        assertEquals(payload, text)

        val viaChunks = deterministicBody(bytes, step = 1, declaredLength = bytes.size.toLong()).use { body ->
            readBoundedText(body, bytes.size.toLong(), "key_info")
        }
        assertEquals(payload, viaChunks)
    }

    @Test
    fun exactLimitAccepted_limitPlusOneRejected() {
        runBlocking {
            withTimeout(5_000L) {
                for (limit in listOf(4_096L, 9_216L)) {
                    val exactText = "x".repeat(limit.toInt())
                    val accepted = deterministicBody(
                        exactText.toByteArray(),
                        step = 1024,
                        declaredLength = -1L
                    ).use { body ->
                        readBoundedText(body, limit, "deleted")
                    }
                    assertEquals(exactText, accepted)

                    val oneOver = "x".repeat(limit.toInt() + 1)
                    val failure = assertThrows(ResponseTooLargeException::class.java) {
                        deterministicBody(
                            oneOver.toByteArray(),
                            step = 1024,
                            declaredLength = -1L
                        ).use { body ->
                            readBoundedText(body, limit, "deleted")
                        }
                    }
                    assertEquals(limit, failure.limitBytes)
                    assertEquals(limit + 1L, failure.observedBytes)
                    assertEquals("deleted", failure.endpoint)
                }
            }
        }
    }

    @Test
    fun oversizedChunkedStopsWithinSegmentSlackAndClosesBody() {
        val counting = CountingBodyInterceptor()
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(counting)
            .build()
        val api = ZoteroApiClientFactory.create(client, server.url("/").toString())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody(Buffer().write(ByteArray(64 * 1024) { 'c'.code.toByte() }), 8 * 1024)
        )

        val response = runBlocking { api.getCollections(userId = "123456", apiKey = "RO_KEY", since = 0L) }
        val failure = try {
            assertTrue(response.isSuccessful)
            val body = response.body() ?: throw AssertionError("expected response body")
            body.use { b ->
                assertThrows(ResponseTooLargeException::class.java) {
                    readBoundedText(b, 1024L, "collections")
                }
            }
        } finally {
            closeResponseQuietly(response)
        }
        assertEquals(1024L, failure.limitBytes)
        assertEquals(1025L, failure.observedBytes)
        assertEquals("collections", failure.endpoint)
        assertTrue(
            "bytesRead=${counting.bytesRead} must stay within one segment beyond the limit",
            counting.bytesRead in 1025L..(1024L + STREAM_OBSERVED_OVERHEAD_BYTES)
        )
        assertTrue(
            "bytesRead=${counting.bytesRead} must not read the whole body",
            counting.bytesRead < 64L * 1024L
        )
        assertTrue("oversized success body must be closed", counting.bodyClosed)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun declaredContentLengthRejectedBeforeReading() {
        val counting = CountingBodyInterceptor()
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(counting)
            .build()
        val api = ZoteroApiClientFactory.create(client, server.url("/").toString())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(ByteArray(2 * 1024 * 1024) { 'l'.code.toByte() }))
        )

        val response = runBlocking { api.getCurrentKey(apiKey = "RO_KEY") }
        val failure = try {
            assertTrue(response.isSuccessful)
            val body = response.body() ?: throw AssertionError("expected response body")
            body.use { b ->
                assertThrows(ResponseTooLargeException::class.java) {
                    readBoundedText(b, 1024L, "key_info")
                }
            }
        } finally {
            closeResponseQuietly(response)
        }
        assertEquals(1024L, failure.limitBytes)
        assertEquals(2L * 1024L * 1024L, failure.observedBytes)
        assertEquals("key_info", failure.endpoint)
        assertEquals(
            "declared Content-Length must be rejected without a single read",
            0L,
            counting.bytesRead
        )
        assertTrue("body must be closed", counting.bodyClosed)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun longMaxValueAndNegativeRejectedByRequire() {
        val payload = "small body"
        val highFailure = assertThrows(IllegalArgumentException::class.java) {
            bodyOf(payload.toByteArray()).use { body ->
                readBoundedText(body, Long.MAX_VALUE, "key_info")
            }
        }
        assertEquals("invalid maxBytes: ${Long.MAX_VALUE}", highFailure.message)

        assertThrows(IllegalArgumentException::class.java) {
            bodyOf(payload.toByteArray()).use { body ->
                readBoundedText(body, -1L, "key_info")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            bodyOf(payload.toByteArray()).use { body ->
                readBoundedText(body, Long.MIN_VALUE, "deleted")
            }
        }

        val accepted = runBlocking {
            withTimeout(5_000L) {
                bodyOf(payload.toByteArray()).use { body ->
                    readBoundedText(body, Long.MAX_VALUE - 1L, "key_info")
                }
            }
        }
        assertEquals(payload, accepted)
    }

    @Test
    fun utf8BomAndInvalidBytesMatchResponseBodyString() {
        val bytes = sampleUtf8Bytes()
        val contentType = "application/json; charset=utf-8".toMediaType()
        val expected = bodyOf(bytes, contentType).use { it.string() }
        val actual = bodyOf(bytes, contentType).use { body ->
            readBoundedText(body, bytes.size.toLong() + 16L, "item_versions")
        }
        assertEquals(
            "readBoundedText must decode exactly like ResponseBody.string()",
            expected,
            actual
        )
        assertFalse("ResponseBody.string() strips the UTF-8 BOM", expected.startsWith("\uFEFF"))
        assertTrue("decoded text starts after the stripped BOM", expected.startsWith("中文"))
        assertTrue(
            "multibyte text must survive: $expected",
            expected.contains("中文") && expected.contains("😀")
        )
        assertTrue(
            "invalid UTF-8 must use replacement characters: $expected",
            expected.contains("\uFFFD")
        )
    }

    @Test
    fun readBoundedTextChecksActiveAfterEachChunk() {
        var calls = 0
        val empty = deterministicBody(ByteArray(0), step = 1).use { body ->
            readBoundedText(body, 16L, "key_info") { calls++ }
        }
        assertEquals("", empty)
        assertEquals("checkActive runs once before and once at EOF", 2, calls)

        calls = 0
        val reads = mutableListOf<Int>()
        val text = deterministicBody(
            "0123456789".toByteArray(),
            step = 2,
            declaredLength = -1L,
            onRead = { reads.add(it) }
        ).use { body ->
            readBoundedText(body, 100L, "collections") { calls++ }
        }
        assertEquals("0123456789", text)
        assertEquals(listOf(2, 2, 2, 2, 2), reads)
        assertEquals(
            "checkActive must run before the loop, once per successful read and once at EOF",
            1 + reads.size + 1,
            calls
        )

        val counting = CountingBodyInterceptor()
        var httpChecks = 0
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(counting)
            .build()
        val api = ZoteroApiClientFactory.create(client, server.url("/").toString())
        val payloadSize = 64 * 1024
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody(Buffer().write(ByteArray(payloadSize) { 't'.code.toByte() }), 8 * 1024)
        )
        val response = runBlocking { api.getCollections(userId = "123456", apiKey = "RO_KEY", since = 0L) }
        val httpText = try {
            assertTrue(response.isSuccessful)
            val body = response.body() ?: throw AssertionError("expected response body")
            body.use { b ->
                readBoundedText(b, 128L * 1024L, "collections") { httpChecks++ }
            }
        } finally {
            closeResponseQuietly(response)
        }
        assertEquals(payloadSize, httpText.length)
        assertTrue("all payload chars must be read", httpText.all { it == 't' })
        assertTrue("httpChecks=$httpChecks must cover before + per read + EOF", httpChecks >= 3)
        assertTrue("success body must be closed", counting.bodyClosed)
    }

    @Test
    fun closeResponseQuietlyNullIsNoOp() {
        closeResponseQuietly(null)
    }

    @Test
    fun closeResponseQuietlyClosesBodyAndErrorBody() {
        val counting = CountingBodyInterceptor()
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(counting)
            .build()

        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        val rawSuccess = client.newCall(Request.Builder().url(server.url("/success")).build()).execute()
        closeResponseQuietly(Response.success<ResponseBody>(rawSuccess.body, rawSuccess))
        assertTrue("success body must be closed", counting.bodyClosed)

        val countingError = CountingBodyInterceptor()
        val errorClient = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(countingError)
            .build()
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val rawError = errorClient.newCall(Request.Builder().url(server.url("/error")).build()).execute()
        closeResponseQuietly(Response.error<ResponseBody>(rawError.body!!, rawError))
        assertTrue("error body must be closed", countingError.bodyClosed)

        val countingRawOnly = CountingBodyInterceptor()
        val rawOnlyClient = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(countingRawOnly)
            .build()
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        val rawOnly = rawOnlyClient.newCall(Request.Builder().url(server.url("/raw-only")).build()).execute()
        closeResponseQuietly(Response.success<ResponseBody>(null, rawOnly))
        assertTrue("raw response body must be closed when body() is null", countingRawOnly.bodyClosed)
    }

    @Test
    fun closeResponseQuietlySwallowsCloseException() {
        val runtimeResponse = Response.success<ResponseBody>(
            ThrowingCloseBody(RuntimeException("close failed"))
        )
        closeResponseQuietly(runtimeResponse)

        val errorResponse = Response.error<ResponseBody>(
            500,
            ThrowingCloseBody(IllegalStateException("close failed too"))
        )
        closeResponseQuietly(errorResponse)
    }

    @Test
    fun closeResponseQuietlyRethrowsCancellationException() {
        val sentinel = CancellationException("SENTINEL_CE")
        val successResponse = Response.success<ResponseBody>(ThrowingCloseBody(sentinel))
        val thrownFromBody = assertThrows(CancellationException::class.java) {
            closeResponseQuietly(successResponse)
        }
        assertSame("the exact cancellation must be rethrown", sentinel, thrownFromBody)

        val sentinelError = CancellationException("SENTINEL_CE_ERROR")
        val errorResponse = Response.error<ResponseBody>(500, ThrowingCloseBody(sentinelError))
        val thrownFromError = assertThrows(CancellationException::class.java) {
            closeResponseQuietly(errorResponse)
        }
        assertSame(sentinelError, thrownFromError)
    }

    @Test
    fun boundedStreamExactLimitAccepted_limitPlusOneRejected() {
        for (limit in listOf(1, 1024)) {
            val exactText = "x".repeat(limit)
            val accepted = deterministicBody(
                exactText.toByteArray(),
                step = 7,
                declaredLength = -1L
            ).use { body ->
                readBoundedChars(body, limit.toLong(), "items_batch") { reader -> reader.readText() }
            }
            assertEquals(exactText, accepted)

            val oneOver = "x".repeat(limit + 1)
            val failure = assertThrows(ResponseTooLargeException::class.java) {
                deterministicBody(
                    oneOver.toByteArray(),
                    step = 7,
                    declaredLength = -1L
                ).use { body ->
                    readBoundedChars(body, limit.toLong(), "items_batch") { reader -> reader.readText() }
                }
            }
            assertEquals(limit.toLong(), failure.limitBytes)
            assertEquals(limit + 1L, failure.observedBytes)
            assertEquals("items_batch", failure.endpoint)

            // /items/top path through the real Retrofit/OkHttp stack with a chunked body.
            val counting = CountingBodyInterceptor()
            val client = OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addInterceptor(counting)
                .build()
            val api = ZoteroApiClientFactory.create(client, server.url("/").toString())
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setChunkedBody(Buffer().write(exactText.toByteArray()), 64)
            )
            val exactResponse = runBlocking { api.getTopItems(userId = "123456", apiKey = "RO_KEY", since = 0L) }
            val exactRead = try {
                assertTrue(exactResponse.isSuccessful)
                val body = exactResponse.body() ?: throw AssertionError("expected response body")
                body.use { b ->
                    readBoundedChars(b, limit.toLong(), "top_items") { reader -> reader.readText() }
                }
            } finally {
                closeResponseQuietly(exactResponse)
            }
            assertEquals(exactText, exactRead)
            assertTrue("top items exact body must be closed", counting.bodyClosed)

            val overCounting = CountingBodyInterceptor()
            val overClient = OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addInterceptor(overCounting)
                .build()
            val overApi = ZoteroApiClientFactory.create(overClient, server.url("/").toString())
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setChunkedBody(Buffer().write(oneOver.toByteArray()), 64)
            )
            val overResponse = runBlocking { overApi.getTopItems(userId = "123456", apiKey = "RO_KEY", since = 0L) }
            val topFailure = try {
                assertTrue(overResponse.isSuccessful)
                val body = overResponse.body() ?: throw AssertionError("expected response body")
                body.use { b ->
                    assertThrows(ResponseTooLargeException::class.java) {
                        readBoundedChars(b, limit.toLong(), "top_items") { reader -> reader.readText() }
                    }
                }
            } finally {
                closeResponseQuietly(overResponse)
            }
            assertEquals(limit.toLong(), topFailure.limitBytes)
            assertEquals(limit + 1L, topFailure.observedBytes)
            assertEquals("top_items", topFailure.endpoint)
            assertTrue("top items oversized body must be closed", overCounting.bodyClosed)
        }
    }

    @Test
    fun limitOneAcceptsSingleByteAndRejectsTwo() {
        val single = BoundedResponseInputStream(ByteArrayInputStream(byteArrayOf(0x41)), 1L, "items_batch")
        assertEquals(0x41, single.read())
        assertEquals(-1, single.read())

        val two = BoundedResponseInputStream(ByteArrayInputStream(byteArrayOf(0x41, 0x42)), 1L, "items_batch")
        assertEquals(0x41, two.read())
        val failure = assertThrows(ResponseTooLargeException::class.java) { two.read() }
        assertEquals(1L, failure.limitBytes)
        assertEquals(2L, failure.observedBytes)
        assertEquals("items_batch", failure.endpoint)
        assertEquals(
            "Zotero response too large (endpoint=items_batch, limitBytes=1, observedBytes=2)",
            failure.message
        )

        val twoBulk = BoundedResponseInputStream(ByteArrayInputStream(byteArrayOf(0x41, 0x42)), 1L, "top_items")
        val failureBulk = assertThrows(ResponseTooLargeException::class.java) {
            twoBulk.read(ByteArray(8), 0, 8)
        }
        assertEquals(1L, failureBulk.limitBytes)
        assertEquals(2L, failureBulk.observedBytes)
        assertEquals("top_items", failureBulk.endpoint)
        assertEquals(
            "Zotero response too large (endpoint=top_items, limitBytes=1, observedBytes=2)",
            failureBulk.message
        )
    }

    @Test
    fun singleByteAndBulkShareCounter() {
        val forward = BoundedResponseInputStream(
            SteppingInputStream(byteArrayOf(0x41, 0x42, 0x43), step = 2),
            2L,
            "items_batch"
        )
        assertEquals(0x41, forward.read())
        val forwardFailure = assertThrows(ResponseTooLargeException::class.java) {
            forward.read(ByteArray(8), 0, 8)
        }
        assertEquals(2L, forwardFailure.limitBytes)
        assertEquals(3L, forwardFailure.observedBytes)
        assertEquals("items_batch", forwardFailure.endpoint)

        val reverse = BoundedResponseInputStream(
            SteppingInputStream(byteArrayOf(0x41, 0x42, 0x43), step = 2),
            2L,
            "top_items"
        )
        val target = ByteArray(8)
        assertEquals(2, reverse.read(target, 0, 8))
        assertArrayEquals(byteArrayOf(0x41, 0x42), target.copyOf(2))
        val reverseFailure = assertThrows(ResponseTooLargeException::class.java) { reverse.read() }
        assertEquals(2L, reverseFailure.limitBytes)
        assertEquals(3L, reverseFailure.observedBytes)
        assertEquals("top_items", reverseFailure.endpoint)
    }

    @Test
    fun wantUnreachableIsAssertionNotZero() {
        val stream = BoundedResponseInputStream(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 4L, "items_batch")
        assertEquals(0, stream.read(ByteArray(0), 0, 0))
        assertEquals(0, stream.read(ByteArray(4), 0, 0))

        val totalField = BoundedResponseInputStream::class.java.getDeclaredField("total")
        totalField.isAccessible = true
        totalField.setLong(stream, 5L)

        val failure = assertThrows(IllegalStateException::class.java) {
            stream.read(ByteArray(1), 0, 1)
        }
        assertEquals("unreachable bounded read want=0", failure.message)
        assertEquals(
            "zero-length read must still report 0 rather than EOF or an assertion",
            0,
            stream.read(ByteArray(0), 0, 0)
        )
        assertThrows(IllegalArgumentException::class.java) {
            BoundedResponseInputStream(ByteArrayInputStream(byteArrayOf(1)), Long.MAX_VALUE, "items_batch")
        }
        assertThrows(IllegalArgumentException::class.java) {
            BoundedResponseInputStream(ByteArrayInputStream(byteArrayOf(1)), -1L, "items_batch")
        }
    }

    @Test
    fun boundedCharsLongMaxValueAndNegativeRejectedByRequire() {
        val payload = "chars payload"
        val highFailure = assertThrows(IllegalArgumentException::class.java) {
            bodyOf(payload.toByteArray()).use { body ->
                readBoundedChars(body, Long.MAX_VALUE, "item_versions") { reader -> reader.readText() }
            }
        }
        assertEquals("invalid maxBytes: ${Long.MAX_VALUE}", highFailure.message)

        assertThrows(IllegalArgumentException::class.java) {
            bodyOf(payload.toByteArray()).use { body ->
                readBoundedChars(body, -1L, "item_versions") { reader -> reader.readText() }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            bodyOf(payload.toByteArray()).use { body ->
                readBoundedChars(body, Long.MIN_VALUE, "deleted") { reader -> reader.readText() }
            }
        }

        val accepted = runBlocking {
            withTimeout(5_000L) {
                bodyOf(payload.toByteArray()).use { body ->
                    readBoundedChars(
                        body,
                        Long.MAX_VALUE - 1L,
                        "item_versions"
                    ) { reader -> reader.readText() }
                }
            }
        }
        assertEquals(payload, accepted)

        val badHigh = assertThrows(IllegalArgumentException::class.java) {
            BoundedResponseInputStream(ByteArrayInputStream(byteArrayOf(1)), Long.MAX_VALUE, "items_batch")
        }
        assertEquals("invalid maxBytes: ${Long.MAX_VALUE}", badHigh.message)
        assertThrows(IllegalArgumentException::class.java) {
            BoundedResponseInputStream(ByteArrayInputStream(byteArrayOf(1)), Long.MIN_VALUE, "items_batch")
        }
    }

    @Test
    fun boundedStreamOversizedChunkedStopsWithinSegmentSlackAndClosesBody() {
        val counting = CountingBodyInterceptor()
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(counting)
            .build()
        val api = ZoteroApiClientFactory.create(client, server.url("/").toString())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody(Buffer().write(ByteArray(64 * 1024) { 's'.code.toByte() }), 8 * 1024)
        )
        val response = runBlocking { api.getTopItems(userId = "123456", apiKey = "RO_KEY", since = 0L) }
        val failure = try {
            assertTrue(response.isSuccessful)
            val body = response.body() ?: throw AssertionError("expected response body")
            body.use { b ->
                assertThrows(ResponseTooLargeException::class.java) {
                    readBoundedChars(b, 1024L, "top_items") { reader -> reader.readText() }
                }
            }
        } finally {
            closeResponseQuietly(response)
        }
        assertEquals(1024L, failure.limitBytes)
        assertEquals(1025L, failure.observedBytes)
        assertEquals("top_items", failure.endpoint)
        assertTrue(
            "bytesRead=${counting.bytesRead} must stay within one segment beyond the limit",
            counting.bytesRead in 1025L..(1024L + STREAM_OBSERVED_OVERHEAD_BYTES)
        )
        assertTrue(
            "bytesRead=${counting.bytesRead} must stop well before the whole body",
            counting.bytesRead < 64L * 1024L
        )
        assertTrue("oversized chars body must be closed", counting.bodyClosed)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun singleByteReadChecksActiveAfterByteBeforeLimit() {
        val upstream = ByteArrayInputStream(byteArrayOf(10, 20, 30))
        var calls = 0
        var cancelAtCall: Int? = 2
        val stream = BoundedResponseInputStream(
            upstream = upstream,
            maxBytes = 1L,
            endpoint = "items_batch",
            checkActive = {
                calls++
                if (cancelAtCall != null && calls == cancelAtCall) {
                    throw CancellationException("SENTINEL_CE")
                }
            }
        )
        val ce = assertThrows(CancellationException::class.java) { stream.read() }
        assertEquals("SENTINEL_CE", ce.message)
        assertEquals("checkActive must run before and after the upstream byte read", 2, calls)

        cancelAtCall = null
        assertEquals(
            "the cancelled byte must not be counted: the next byte still fits maxBytes=1",
            20,
            stream.read()
        )
        val failure = assertThrows(ResponseTooLargeException::class.java) { stream.read() }
        assertEquals(1L, failure.limitBytes)
        assertEquals(2L, failure.observedBytes)
        assertEquals("items_batch", failure.endpoint)
    }

    @Test
    fun checkActiveCalledBeforeRead() {
        val oversizedCharsBody = TrackedBody(ByteArray(16), declaredLength = 10_000_000L)
        val charsCancellation = assertThrows(CancellationException::class.java) {
            oversizedCharsBody.use { body ->
                readBoundedChars(
                    body,
                    1024L,
                    "item_versions",
                    checkActive = { throw CancellationException("cancelled-chars") }
                ) { reader -> reader.readText() }
            }
        }
        assertEquals("cancelled-chars", charsCancellation.message)
        assertEquals(
            "cancellation must win before the declared-length precheck",
            0,
            oversizedCharsBody.sourceCalls
        )
        assertEquals(0, oversizedCharsBody.bytesRead)
        assertTrue("body must still be closed", oversizedCharsBody.closed)

        val oversizedTextBody = TrackedBody(ByteArray(16), declaredLength = 10_000_000L)
        val textCancellation = assertThrows(CancellationException::class.java) {
            oversizedTextBody.use { body ->
                readBoundedText(
                    body,
                    1024L,
                    "collections",
                    checkActive = { throw CancellationException("cancelled-text") }
                )
            }
        }
        assertEquals("cancelled-text", textCancellation.message)
        assertEquals(0, oversizedTextBody.sourceCalls)
        assertEquals(0, oversizedTextBody.bytesRead)
        assertTrue("body must still be closed", oversizedTextBody.closed)

        val upstream = SteppingInputStream(byteArrayOf(1, 2, 3), step = 1)
        val stream = BoundedResponseInputStream(
            upstream = upstream,
            maxBytes = 10L,
            endpoint = "items_batch",
            checkActive = { throw CancellationException("cancelled-stream") }
        )
        val singleCancellation = assertThrows(CancellationException::class.java) { stream.read() }
        assertEquals("cancelled-stream", singleCancellation.message)
        assertEquals(0, upstream.readCalls)
        val bulkCancellation = assertThrows(CancellationException::class.java) {
            stream.read(ByteArray(1), 0, 1)
        }
        assertEquals("cancelled-stream", bulkCancellation.message)
        assertEquals(0, upstream.readCalls)
    }

    @Test
    fun utf8MultibyteBomAndInvalidBytesMatchResponseBodyString() {
        val bytes = sampleUtf8Bytes()
        val contentType = "application/json; charset=utf-8".toMediaType()
        val expected = bodyOf(bytes, contentType).use { it.string() }
        val actual = bodyOf(bytes, contentType).use { body ->
            readBoundedChars(body, bytes.size.toLong() + 16L, "item_versions") { reader -> reader.readText() }
        }
        assertEquals(
            "readBoundedChars must decode exactly like ResponseBody.string()",
            expected,
            actual
        )
        assertFalse("bounded chars read strips the UTF-8 BOM like ResponseBody.string()", actual.startsWith("\uFEFF"))
        assertTrue(actual.startsWith("中文"))
        assertTrue(actual.contains("中文") && actual.contains("😀"))
        assertTrue(actual.contains("\uFFFD"))

        val cjk = "汉字测试😀".repeat(10_000)
        val cjkBytes = cjk.toByteArray(Charsets.UTF_8)
        assertTrue(
            "fixture must cross bounded read chunks: ${cjkBytes.size}",
            cjkBytes.size > BOUNDED_READ_CHUNK_BYTES
        )
        val decoded = bodyOf(cjkBytes, contentType).use { body ->
            readBoundedChars(
                body,
                cjkBytes.size.toLong(),
                "item_versions"
            ) { reader -> reader.readText() }
        }
        assertEquals(cjk, decoded)
    }

    @Test
    fun utf16AndUtf32BomVariantsMatchResponseBodyString() {
        val text = "{\"中文\":\"😀\"}"
        // Standard BOMs plus the literal UTF-32 constants OkHttp 4.12 actually matches.
        val bomPrefixes = listOf(
            "utf-16be" to (byteArrayOf(0xFE.toByte(), 0xFF.toByte()) to Charsets.UTF_16BE),
            "utf-16le" to (byteArrayOf(0xFF.toByte(), 0xFE.toByte()) to Charsets.UTF_16LE),
            "standard-utf32be" to (
                byteArrayOf(0x00, 0x00, 0xFE.toByte(), 0xFF.toByte()) to Charsets.UTF_32BE
            ),
            "standard-utf32le" to (
                byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00) to Charsets.UTF_32LE
            ),
            "okhttp-utf32be" to (
                byteArrayOf(0x00, 0x00, 0xFF.toByte(), 0xFF.toByte()) to Charsets.UTF_32BE
            ),
            "okhttp-utf32le" to (
                byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00) to Charsets.UTF_32LE
            )
        )
        val payloads = bomPrefixes.map { (name, bomAndCharset) ->
            val (bom, charset) = bomAndCharset
            name to (bom + text.toByteArray(charset))
        }
        val truncatedBoms = listOf(
            "utf-16be-bom-only" to byteArrayOf(0xFE.toByte(), 0xFF.toByte()),
            "utf-16le-bom-only" to byteArrayOf(0xFF.toByte(), 0xFE.toByte()),
            "utf-32be-bom-only" to byteArrayOf(0x00, 0x00, 0xFE.toByte(), 0xFF.toByte()),
            "utf-32le-bom-only" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00),
            "okhttp-utf32be-bom-only" to byteArrayOf(0x00, 0x00, 0xFF.toByte(), 0xFF.toByte()),
            "okhttp-utf32le-bom-only" to byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00),
            "partial-utf16le" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00),
            "partial-okhttp-utf32be" to byteArrayOf(0x00, 0x00, 0xFF.toByte()),
            "partial-okhttp-utf32le" to byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x00),
            "partial-utf16be" to byteArrayOf(0xFE.toByte())
        )
        val utf8ContentType = "application/json; charset=utf-8".toMediaType()
        val utf16leContentType = "application/json; charset=utf-16le".toMediaType()
        for ((name, bytes) in payloads + truncatedBoms) {
            for (contentType in listOf(utf8ContentType, utf16leContentType)) {
                val expected = bodyOf(bytes, contentType).use { it.string() }
                assertEquals(
                    "readBoundedText $name with Content-Type $contentType",
                    expected,
                    bodyOf(bytes, contentType).use { body ->
                        readBoundedText(body, bytes.size.toLong() + 16L, "item_versions")
                    }
                )
                assertEquals(
                    "readBoundedChars $name with Content-Type $contentType",
                    expected,
                    bodyOf(bytes, contentType).use { body ->
                        readBoundedChars(
                            body,
                            bytes.size.toLong() + 16L,
                            "item_versions"
                        ) { reader -> reader.readText() }
                    }
                )
            }
        }
        val utf32le = payloads.first { it.first == "okhttp-utf32le" }.second
        val expectedUtf32le = bodyOf(utf32le, utf8ContentType).use { it.string() }
        assertFalse("matching UTF-32LE BOM is stripped like ResponseBody.string()", expectedUtf32le.startsWith("\uFEFF"))
        assertTrue(expectedUtf32le.startsWith("{\"中文\""))
        val standardUtf32be = payloads.first { it.first == "standard-utf32be" }.second
        val expectedStandardUtf32be = bodyOf(standardUtf32be, utf8ContentType).use { it.string() }
        assertEquals(
            "standard UTF-32BE BOM fallback to the Content-Type charset matches ResponseBody.string()",
            expectedStandardUtf32be,
            bodyOf(standardUtf32be, utf8ContentType).use { body ->
                readBoundedText(body, standardUtf32be.size.toLong() + 16L, "item_versions")
            }
        )
        assertFalse(expectedStandardUtf32be.startsWith("{\"中文\""))
    }

    @Test
    fun responseBodyAlwaysClosed_onAllPaths() {
        val success = TrackedBody("small".toByteArray())
        assertEquals("small", success.use { readBoundedText(it, 1024L, "key_info") })
        assertTrue("text success", success.closed)

        val exact = TrackedBody(ByteArray(8) { 'e'.code.toByte() })
        assertEquals(8, exact.use { readBoundedText(it, 8L, "key_info").length })
        assertTrue("text exact", exact.closed)

        val oversized = TrackedBody(ByteArray(9) { 'o'.code.toByte() }, declaredLength = -1L)
        assertThrows(ResponseTooLargeException::class.java) {
            oversized.use { readBoundedText(it, 8L, "collections") }
        }
        assertTrue("text streamed oversized", oversized.closed)

        val declared = TrackedBody(ByteArray(16), declaredLength = 1_000_000L)
        assertThrows(ResponseTooLargeException::class.java) {
            declared.use { readBoundedText(it, 8L, "collections") }
        }
        assertTrue("text declared oversized", declared.closed)
        assertEquals(0, declared.sourceCalls)

        val failingText = TrackedBody(ByteArray(8), failAfterBytes = 4)
        assertThrows(IOException::class.java) {
            failingText.use { readBoundedText(it, 1024L, "collections") }
        }
        assertTrue("text io failure", failingText.closed)

        val rejected = TrackedBody(ByteArray(4))
        assertThrows(IllegalArgumentException::class.java) {
            rejected.use { readBoundedText(it, Long.MAX_VALUE, "collections") }
        }
        assertTrue("text invalid maxBytes", rejected.closed)
        assertEquals(0, rejected.sourceCalls)

        val nullType = TrackedBody("no type".toByteArray(), contentType = null)
        assertEquals("no type", nullType.use { readBoundedText(it, 64L, "key_info") })
        assertTrue("text null content type", nullType.closed)

        val charsSuccess = TrackedBody("chars".toByteArray())
        assertEquals(
            "chars",
            charsSuccess.use { readBoundedChars(it, 64L, "item_versions") { reader -> reader.readText() } }
        )
        assertTrue("chars success", charsSuccess.closed)

        val charsOversized = TrackedBody(ByteArray(9) { 'c'.code.toByte() }, declaredLength = -1L)
        assertThrows(ResponseTooLargeException::class.java) {
            charsOversized.use { readBoundedChars(it, 8L, "deleted") { reader -> reader.readText() } }
        }
        assertTrue("chars streamed oversized", charsOversized.closed)

        val charsDeclared = TrackedBody(ByteArray(16), declaredLength = 1_000_000L)
        assertThrows(ResponseTooLargeException::class.java) {
            charsDeclared.use { readBoundedChars(it, 8L, "deleted") { reader -> reader.readText() } }
        }
        assertTrue("chars declared oversized", charsDeclared.closed)
        assertEquals(0, charsDeclared.sourceCalls)

        val failingChars = TrackedBody(ByteArray(8), failAfterBytes = 4)
        assertThrows(IOException::class.java) {
            failingChars.use { readBoundedChars(it, 1024L, "deleted") { reader -> reader.readText() } }
        }
        assertTrue("chars io failure", failingChars.closed)

        val charsRejected = TrackedBody(ByteArray(4))
        assertThrows(IllegalArgumentException::class.java) {
            charsRejected.use { readBoundedChars(it, -1L, "deleted") { reader -> reader.readText() } }
        }
        assertTrue("chars invalid maxBytes", charsRejected.closed)
        assertEquals(0, charsRejected.sourceCalls)
    }

    @Test
    fun declaredOversizedReplacesWithEmptyBodyPreservingStatusAndHeaders() {
        val counting = CountingBodyInterceptor()
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(counting)
            .build()
        val api = ZoteroApiClientFactory.create(client, server.url("/").toString())
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody(Buffer().write(ByteArray(2 * 1024 * 1024) { 'e'.code.toByte() }))
                .addHeader("Retry-After", "17")
                .addHeader("Backoff", "9")
                .addHeader("Last-Modified-Version", "77")
        )

        val response = runBlocking { api.getCollections(userId = "123456", apiKey = "RO_KEY", since = 0L) }
        try {
            assertEquals(500, response.code())
            assertNull(response.body())
            val errorBody = response.errorBody() ?: throw AssertionError("expected an error body")
            assertEquals("", errorBody.string())
            assertEquals(0L, errorBody.contentLength())
            assertEquals("17", response.headers()?.get("Retry-After"))
            assertEquals("9", response.headers()?.get("Backoff"))
            assertEquals("77", response.headers()?.get("Last-Modified-Version"))
            assertEquals(1, server.requestCount)
        } finally {
            closeResponseQuietly(response)
        }
        assertEquals(0L, counting.bytesRead)
        assertTrue("replaced empty error body must be closed", counting.bodyClosed)

        // Small-limit direct check: the original body is closed without ever opening its source.
        val declaredProbe = TrackedBody(ByteArray(16) { 1.toByte() }, declaredLength = 2048L)
        val inner = Interceptor { chain ->
            OkHttpResponse.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Service Unavailable")
                .header("Retry-After", "5")
                .header("Backoff", "2")
                .header("Last-Modified-Version", "31")
                .body(declaredProbe)
                .build()
        }
        val smallClient = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(ZoteroErrorBodyLimitInterceptor(1024L))
            .addInterceptor(inner)
            .build()
        val raw = smallClient.newCall(Request.Builder().url("https://example.invalid/items").build()).execute()
        try {
            assertEquals(503, raw.code)
            assertEquals("5", raw.headers["Retry-After"])
            assertEquals("2", raw.headers["Backoff"])
            assertEquals("31", raw.headers["Last-Modified-Version"])
            val replaced = raw.body ?: throw AssertionError("expected a replacement body")
            assertEquals(0L, replaced.contentLength())
            assertEquals("", replaced.string())
            assertEquals("the declared-oversized source must never be opened", 0, declaredProbe.sourceCalls)
            assertTrue("the declared-oversized original body must be closed", declaredProbe.closed)
        } finally {
            raw.body?.close()
        }
    }

    @Test
    fun chunkedCapsAtLimitPlusSlack() {
        val counting = CountingBodyInterceptor()
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(counting)
            .build()
        val api = ZoteroApiClientFactory.create(client, server.url("/").toString())
        val bodySize = 2 * 1024 * 1024
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setChunkedBody(Buffer().write(ByteArray(bodySize) { 0x78.toByte() }), 64 * 1024)
                .addHeader("Retry-After", "11")
                .addHeader("Backoff", "4")
                .addHeader("Last-Modified-Version", "88")
        )

        val response = runBlocking { api.getCollections(userId = "123456", apiKey = "RO_KEY", since = 0L) }
        try {
            assertEquals(500, response.code())
            assertEquals("11", response.headers()?.get("Retry-After"))
            assertEquals("4", response.headers()?.get("Backoff"))
            assertEquals("88", response.headers()?.get("Last-Modified-Version"))
            assertNull(response.body())
            val errorBody = response.errorBody() ?: throw AssertionError("expected an error body")
            val bytes = errorBody.source().use { it.readByteArray() }
            assertEquals(ERROR_BODY_MAX_RESPONSE_BYTES.toInt(), bytes.size)
            assertTrue(bytes.all { it == 0x78.toByte() })
            assertEquals(1, server.requestCount)
        } finally {
            closeResponseQuietly(response)
        }
        val minErrorRead = ERROR_BODY_MAX_RESPONSE_BYTES
        val maxErrorRead = ERROR_BODY_MAX_RESPONSE_BYTES + STREAM_OBSERVED_OVERHEAD_BYTES
        assertTrue(
            "bytesRead=${counting.bytesRead} must be capped around the error-body limit",
            counting.bytesRead in minErrorRead..maxErrorRead
        )
        assertTrue(
            "bytesRead=${counting.bytesRead} must stay below the full error body",
            counting.bytesRead < bodySize.toLong()
        )
        assertTrue("capped error body must be closed", counting.bodyClosed)
    }

    @Test
    fun exactLimitAcceptedAndOneByteMoreCapped() {
        assertExactLimitAndOneOver(maxBytes = 1024L, bodySize = 1024)
        assertExactLimitAndOneOver(
            maxBytes = ERROR_BODY_MAX_RESPONSE_BYTES,
            bodySize = ERROR_BODY_MAX_RESPONSE_BYTES.toInt()
        )
    }

    private fun assertExactLimitAndOneOver(maxBytes: Long, bodySize: Int) {
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(ZoteroErrorBodyLimitInterceptor(maxBytes))
            .build()

        val exactPayload = ByteArray(bodySize) { 'a'.code.toByte() }
        server.enqueue(MockResponse().setResponseCode(400).setBody(Buffer().write(exactPayload)))
        val exactResponse = client.newCall(Request.Builder().url(server.url("/exact")).build()).execute()
        val exactBytes = try {
            assertEquals(400, exactResponse.code)
            assertEquals(bodySize.toLong(), exactResponse.body?.contentLength())
            readAllBytes(exactResponse.body ?: throw AssertionError("expected body"))
        } finally {
            exactResponse.body?.close()
        }
        assertArrayEquals("a body exactly at maxBytes must pass unchanged", exactPayload, exactBytes)

        val overPayload = ByteArray(bodySize + 1) { 'b'.code.toByte() }
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setChunkedBody(Buffer().write(overPayload), 64 * 1024)
        )
        val overResponse = client.newCall(Request.Builder().url(server.url("/over")).build()).execute()
        val overBytes = try {
            assertEquals(400, overResponse.code)
            readAllBytes(overResponse.body ?: throw AssertionError("expected body"))
        } finally {
            overResponse.body?.close()
        }
        assertEquals(
            "chunked body one byte over maxBytes must stop at maxBytes",
            bodySize,
            overBytes.size
        )
        assertArrayEquals("capped prefix", overPayload.copyOf(bodySize), overBytes)
    }

    @Test
    fun emptyErrorBodyAnd304Passthrough() {
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(ZoteroErrorBodyLimitInterceptor())
            .build()

        server.enqueue(MockResponse().setResponseCode(500).setBody(""))
        val emptyError = client.newCall(Request.Builder().url(server.url("/empty")).build()).execute()
        try {
            assertEquals(500, emptyError.code)
            val body = emptyError.body ?: throw AssertionError("expected a non-null empty error body")
            assertEquals(0L, body.contentLength())
            assertEquals("", body.string())
        } finally {
            emptyError.body?.close()
        }

        server.enqueue(MockResponse().setResponseCode(304).addHeader("Last-Modified-Version", "77"))
        val notModified = client.newCall(Request.Builder().url(server.url("/not-modified")).build()).execute()
        try {
            assertEquals(304, notModified.code)
            assertEquals("77", notModified.headers["Last-Modified-Version"])
            assertEquals("", notModified.body?.string().orEmpty())
        } finally {
            notModified.body?.close()
        }

        val passthroughRequest = Request.Builder().url("https://example.invalid/items").build()
        val nullBodyResponse = OkHttpResponse.Builder()
            .request(passthroughRequest)
            .protocol(Protocol.HTTP_1_1)
            .code(304)
            .message("Not Modified")
            .header("Last-Modified-Version", "77")
            .body(null)
            .build()
        // OkHttp's RealInterceptorChain rejects a null-body response from any interceptor before
        // ZoteroErrorBodyLimitInterceptor could observe it, so feed the body-less 304 directly.
        val directChain = object : Interceptor.Chain {
            override fun request(): Request = passthroughRequest
            override fun proceed(request: Request): OkHttpResponse = nullBodyResponse
            override fun connection(): Connection? = null
            override fun call(): Call = error("not used")
            override fun connectTimeoutMillis(): Int = 0
            override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
            override fun readTimeoutMillis(): Int = 0
            override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
            override fun writeTimeoutMillis(): Int = 0
            override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        }
        val raw = ZoteroErrorBodyLimitInterceptor(16L).intercept(directChain)
        assertEquals(304, raw.code)
        assertNull("body-less 304 must stay body-less", raw.body)
        assertEquals("77", raw.headers["Last-Modified-Version"])
    }

    @Test
    fun successResponseNotWrapped() {
        val counting = CountingBodyInterceptor()
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(counting)
            .build()
        val api = ZoteroApiClientFactory.create(client, server.url("/").toString())
        val payloadSize = 2 * 1024 * 1024
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody(Buffer().write(ByteArray(payloadSize) { 'z'.code.toByte() }), 64 * 1024)
        )

        val response = runBlocking { api.getDeleted(userId = "123456", apiKey = "RO_KEY", since = 0L) }
        val all = try {
            assertTrue(response.isSuccessful)
            assertEquals("nothing may be read before the caller consumes the body", 0L, counting.bytesRead)
            val body = response.body() ?: throw AssertionError("expected response body")
            body.use { b ->
                val source = b.source()
                val head = source.readByteArray(16)
                assertEquals(16, head.size)
                assertTrue(
                    "success body must stream: bytesRead=${counting.bytesRead}",
                    counting.bytesRead in 1L..(64L * 1024L)
                )
                val tail = source.readByteArray()
                head + tail
            }
        } finally {
            closeResponseQuietly(response)
        }
        assertEquals(payloadSize, all.size)
        assertTrue(all.all { it == 'z'.code.toByte() })
        assertEquals("full success body must be read", payloadSize.toLong(), counting.bytesRead)
        assertTrue("success body must be closed", counting.bodyClosed)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun declaredLengthLowerThanActualStillCapped() {
        assertLyingLengthStillCapped(maxBytes = 1024L, actualBytes = 64 * 1024)
        assertLyingLengthStillCapped(
            maxBytes = ERROR_BODY_MAX_RESPONSE_BYTES,
            actualBytes = 2 * 1024 * 1024
        )
    }

    private fun assertLyingLengthStillCapped(maxBytes: Long, actualBytes: Int) {
        val generated = GeneratedBody(
            totalBytes = actualBytes,
            declaredLength = 100L,
            byteValue = 0x61.toByte()
        )
        val inner = Interceptor { chain ->
            OkHttpResponse.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(500)
                .message("Server Error")
                .header("Retry-After", "3")
                .body(generated)
                .build()
        }
        val client = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor(ZoteroErrorBodyLimitInterceptor(maxBytes))
            .addInterceptor(inner)
            .build()
        val raw = client.newCall(Request.Builder().url("https://example.invalid/error").build()).execute()
        try {
            assertEquals(500, raw.code)
            assertEquals("3", raw.headers["Retry-After"])
            val body = raw.body ?: throw AssertionError("expected body")
            assertEquals("declared Content-Length must be preserved", 100L, body.contentLength())
            val bytes = readAllBytes(body)
            assertEquals(
                "must be capped to maxBytes even when Content-Length lies low",
                maxBytes.toInt(),
                bytes.size
            )
            assertTrue(bytes.all { it == 0x61.toByte() })
        } finally {
            raw.body?.close()
        }
        assertTrue(
            "upstream bytesRead=${generated.bytesRead} should stop around maxBytes with segment slack",
            generated.bytesRead.toLong() in maxBytes..(maxBytes + STREAM_OBSERVED_OVERHEAD_BYTES)
        )
        assertTrue("upstream must not read the whole body", generated.bytesRead < actualBytes)
        assertTrue("lying body must be closed", generated.closed)
    }

    // -------------------------------------------------------------------------
    // C3D repository / interceptor-mapping / cancellation / 304 additions
    // -------------------------------------------------------------------------

    private class RequestLogInterceptor : Interceptor {
        val requests = CopyOnWriteArrayList<Request>()

        override fun intercept(chain: Interceptor.Chain): OkHttpResponse {
            val request = chain.request()
            requests.add(request)
            return chain.proceed(request)
        }

        val itemKeyRequests: List<List<String>>
            get() = requests.mapNotNull { request ->
                val url = request.url
                if (url.encodedPath.endsWith("/items") &&
                    url.queryParameter("format") == null &&
                    url.queryParameter("itemKey") != null
                ) {
                    url.queryParameter("itemKey").orEmpty().split(",").filter { it.isNotBlank() }
                } else {
                    null
                }
            }
    }

    private class BodyTrackingInterceptor(
        private val shouldTrack: (Request) -> Boolean
    ) : Interceptor {
        val trackedCount = AtomicInteger(0)
        val bodyClosed = AtomicBoolean(false)
        val sourceClosed = AtomicBoolean(false)
        val eofReached = AtomicBoolean(false)

        override fun intercept(chain: Interceptor.Chain): OkHttpResponse {
            val request = chain.request()
            val response = chain.proceed(request)
            if (!shouldTrack(request)) return response
            val original = response.body ?: return response
            trackedCount.incrementAndGet()
            val wrapped = object : ResponseBody() {
                override fun contentType(): MediaType? = original.contentType()
                override fun contentLength(): Long = original.contentLength()
                override fun source(): BufferedSource {
                    val tracking = object : ForwardingSource(original.source()) {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            val read = super.read(sink, byteCount)
                            if (read < 0L) eofReached.set(true)
                            return read
                        }

                        override fun close() {
                            sourceClosed.set(true)
                            super.close()
                        }
                    }
                    return tracking.buffer()
                }

                override fun close() {
                    bodyClosed.set(true)
                    original.close()
                }
            }
            return response.newBuilder().body(wrapped).build()
        }
    }

    private class PathCountingInterceptor(
        private val shouldTrack: (Request) -> Boolean
    ) : Interceptor {
        val trackedCount = AtomicInteger(0)
        val bytesRead = AtomicLong(0)
        val bodyClosed = AtomicBoolean(false)

        override fun intercept(chain: Interceptor.Chain): OkHttpResponse {
            val request = chain.request()
            val response = chain.proceed(request)
            if (!shouldTrack(request)) return response
            val original = response.body ?: return response
            trackedCount.incrementAndGet()
            val counting = object : ForwardingSource(original.source()) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val read = super.read(sink, byteCount)
                    if (read > 0) bytesRead.addAndGet(read)
                    return read
                }

                override fun close() {
                    bodyClosed.set(true)
                    super.close()
                }
            }
            val wrapped = object : ResponseBody() {
                override fun contentType(): MediaType? = original.contentType()
                override fun contentLength(): Long = original.contentLength()
                override fun source(): BufferedSource = counting.buffer()
                override fun close() {
                    bodyClosed.set(true)
                    original.close()
                }
            }
            return response.newBuilder().body(wrapped).build()
        }
    }

    private class CancellingOversizedBody(
        private val cancel: () -> Unit,
        private val declaredLength: Long,
        private val bytes: ByteArray = ByteArray(0)
    ) : ResponseBody() {
        override fun contentType(): MediaType? = "application/json".toMediaType()

        override fun contentLength(): Long {
            cancel()
            return declaredLength
        }

        override fun source(): BufferedSource {
            val source = object : Source {
                private var position = 0
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (position >= bytes.size) return -1L
                    val n = minOf(byteCount.toInt(), bytes.size - position)
                    sink.write(bytes, position, n)
                    position += n
                    return n.toLong()
                }

                override fun timeout(): Timeout = Timeout.NONE
                override fun close() {}
            }
            return source.buffer()
        }
    }

    private class CancelWrappingInterceptor(
        private val shouldWrap: (Request) -> Boolean,
        private val bodyFor: (Request) -> ResponseBody
    ) : Interceptor {
        val wrappedRequests = AtomicInteger(0)

        override fun intercept(chain: Interceptor.Chain): OkHttpResponse {
            val request = chain.request()
            val response = chain.proceed(request)
            if (!shouldWrap(request)) return response
            wrappedRequests.incrementAndGet()
            return response.newBuilder().body(bodyFor(request)).build()
        }
    }

    private fun boundsNonItem(
        request: RecordedRequest,
        headerVersion: Int,
        versionOf: Map<String, Long>
    ): MockResponse? {
        val url = request.requestUrl ?: return null
        return when {
            url.encodedPath.endsWith("/collections") -> jsonResponse(headerVersion, "[]")
            url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(headerVersion)
            url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                val since = url.queryParameter("since")?.toLongOrNull() ?: 0L
                jsonResponse(headerVersion, versionsBody(versionOf.filterValues { it > since }))
            }
            else -> null
        }
    }

    private fun boundsItemKeys(request: RecordedRequest): List<String> =
        request.requestUrl?.queryParameter("itemKey").orEmpty().split(",").filter { it.isNotBlank() }

    private fun boundsDispatcher(
        headerVersion: Int,
        versionOf: Map<String, Long>,
        onItems: (List<String>) -> MockResponse
    ): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            boundsNonItem(request, headerVersion, versionOf)?.let { return it }
            val url = request.requestUrl
            if (url?.encodedPath?.endsWith("/items") == true) {
                return onItems(boundsItemKeys(request))
            }
            return MockResponse().setResponseCode(400).setBody("unexpected request")
        }
    }

    private fun boundsClient(vararg interceptors: Interceptor): OkHttpClient =
        OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .apply { interceptors.forEach { addInterceptor(it) } }
            .build()

    private fun installBoundsParser(
        repo: ZoteroSyncRepository,
        failWhen: (String) -> Throwable?
    ) {
        repo.itemsBatchParser = { reader, _, _ ->
            val text = reader.readText()
            failWhen(text)?.let { throw it }
            ZoteroJsonParser.parseItemsBatch(text)
        }
    }

    private fun resetBoundsParser(repo: ZoteroSyncRepository) {
        repo.itemsBatchParser = { reader, limits, _ ->
            ZoteroJsonParser.parseItemsBatchStreaming(reader, limits)
        }
    }

    private fun elementCountOf(text: String): Int = text.split("\"itemType\"").size - 1

    @Test
    fun doesNotAlterRetryOrErrorMapping() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        // 500 + fail-fast: one request, unchanged copy, oversized error body bounded and closed.
        val failFastHarness = SyncTestHarness()
        val counting = CountingBodyInterceptor()
        try {
            failFastHarness.setUpCredentials()
            val requests = AtomicInteger(0)
            val hugeErrorBody = "SENTINEL_ERROR_BODY" + "x".repeat(2_000_000)
            failFastHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.incrementAndGet()
                    return MockResponse().setResponseCode(500).setChunkedBody(hugeErrorBody, 64 * 1024)
                }
            }
            val repo = failFastHarness.failFastRepository(client = boundsClient(counting))
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("500 must fail", result.isFailure)
            assertEquals(1, requests.get())
            val reason = failFastHarness.strings[R.string.data_zotero_sync_http_server_unavailable]
            assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
            assertEquals(reason, failFastHarness.dao.getSyncState()?.lastError)
            assertTrue("error body must be closed", counting.bodyClosed)
            assertTrue(
                "error body must be bounded (read=${counting.bytesRead})",
                counting.bytesRead <= ERROR_BODY_MAX_RESPONSE_BYTES + STREAM_OBSERVED_OVERHEAD_BYTES
            )
            assertTrue(
                "error body sentinel must not leak",
                repo.syncProgress.value.errorMessage.orEmpty().contains("SENTINEL_ERROR_BODY").not() &&
                    SafeCrashRecorder.getRecentNonFatals().all { !it.contains("SENTINEL_ERROR_BODY") }
            )
        } finally {
            failFastHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // 503 with maxRetries=1: exactly one retry, mapping unchanged.
        val retryHarness = SyncTestHarness()
        try {
            retryHarness.setUpCredentials()
            val requests = AtomicInteger(0)
            retryHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.incrementAndGet()
                    return MockResponse().setResponseCode(503).setBody("busy")
                }
            }
            val policy = SyncRetryPolicy(
                maxRetries = 1,
                minDelayMs = 1L,
                baseDelayMs = 1L,
                maxDelayMs = 5L,
                minRequestIntervalMs = 0L
            )
            val repo = retryHarness.newRepository(retryPolicy = policy)
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("503 must fail after maxRetries=1", result.isFailure)
            assertEquals(2, requests.get())
            val reason = retryHarness.strings[R.string.data_zotero_sync_http_server_unavailable]
            assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
            assertEquals(reason, retryHarness.dao.getSyncState()?.lastError)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
        } finally {
            retryHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // 401/403/404: no retry, fixed copy unchanged.
        val cases = listOf(
            401 to R.string.data_zotero_sync_http_unauthorized,
            403 to R.string.data_zotero_sync_http_unauthorized,
            404 to R.string.data_zotero_sync_http_not_found
        )
        for ((code, expectedRes) in cases) {
            val harness = SyncTestHarness()
            try {
                harness.setUpCredentials()
                val requests = AtomicInteger(0)
                harness.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        requests.incrementAndGet()
                        return MockResponse().setResponseCode(code).setBody("SENTINEL_HTTP_ERROR")
                    }
                }
                val repo = harness.newRepository()
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("HTTP $code must fail", result.isFailure)
                assertEquals("HTTP $code must not be retried", 1, requests.get())
                val reason = harness.strings[expectedRes]
                assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
                assertEquals(reason, harness.dao.getSyncState()?.lastError)
                assertTrue(SafeCrashRecorder.getRecentNonFatals().all { !it.contains("SENTINEL_HTTP_ERROR") })
            } finally {
                harness.close()
                SafeCrashRecorder.clearRecentNonFatalsForTest()
            }
        }
    }

    @Test
    fun oversizedItemsBatchChunkedSingleKeyIsSkipped() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val key = "K0000001"
            val version = 7L
            val versionOf = mapOf(key to version)
            val itemRequests = AtomicInteger(0)
            val hugeBody = "[" + "SENTINEL_BODY".repeat(6000) + "]"
            assertTrue(hugeBody.toByteArray().size > 64 * 1024)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(7, "[]")
                        url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(7)
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" ->
                            jsonResponse(7, versionsBody(versionOf))
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            chunkedResponse(7, hugeBody, maxChunkSize = 1024)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val itemCounter = PathCountingInterceptor { request ->
                request.url.encodedPath.endsWith("/items") && request.url.queryParameter("format") == null
            }
            val repo = harness.newRepository(client = boundsClient(itemCounter))
            repo.responseLimits = repo.responseLimits.copy(itemsBatchBytes = 1024L)
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("run must succeed with skipped leaf: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(0, outcome.papersChanged)
                assertEquals(1, itemRequests.get())
                assertEquals(1, itemCounter.trackedCount.get())
                assertEquals(7L, harness.dao.getSyncState()?.libraryVersion)
                assertTrue(harness.dao.items.isEmpty())
                val read = itemCounter.bytesRead.get()
                assertTrue("item bytesRead=$read must be in 1025..9216", read in 1025L..9216L)
                assertTrue("oversized body must be closed", itemCounter.bodyClosed.get())
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected fixed oversized skip diagnostic, got: $diags",
                    diags.any {
                        it.contains("zotero_item_skipped_oversized") &&
                            it.contains("item skipped: response size limit")
                    }
                )
                assertTrue(
                    "diagnostics must be fixed text with no key/body leak, got: $diags",
                    diags.none { it.contains(key) || it.contains("SENTINEL") || it.contains("http") }
                )
                assertTrue(diags.none { it.contains("zotero_sync_batch_split") })
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun oversizedItemsBatchDeclaredContentLengthSingleKeyIsSkippedBeforeReading() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val key = "K0000002"
            val version = 9L
            val versionOf = mapOf(key to version)
            val itemRequests = AtomicInteger(0)
            val bigBody = "[" + "x".repeat(64 * 1024) + "]"
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(9, "[]")
                        url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(9)
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" ->
                            jsonResponse(9, versionsBody(versionOf))
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            jsonResponse(9, bigBody)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val itemCounter = PathCountingInterceptor { request ->
                request.url.encodedPath.endsWith("/items") && request.url.queryParameter("format") == null
            }
            val repo = harness.newRepository(client = boundsClient(itemCounter))
            repo.responseLimits = repo.responseLimits.copy(itemsBatchBytes = 1024L)
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("run must succeed with skipped leaf: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(1, itemRequests.get())
                assertEquals(9L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals("declared oversized body must not be read", 0L, itemCounter.bytesRead.get())
                assertTrue("declared oversized body must be closed", itemCounter.bodyClosed.get())
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected fixed skip diagnostic, got: $diags",
                    diags.any {
                        it.contains("zotero_item_skipped_oversized") &&
                            it.contains("item skipped: response size limit")
                    }
                )
                assertTrue(diags.none { it.contains(key) || it.contains("SENTINEL") })
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun oversizedNonBatchEndpointFailsFastMapsRetryLaterAndLeaksNoInfo() = runBlocking {
        val deletedHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            deletedHarness.setUpCredentials()
            val deletedRequests = AtomicInteger(0)
            val versionsRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            val body = "{\"items\":[\"SENTINEL_DELETED_BODY\",\"K_SECRET\",\"QUJDREVGRw==\",\"https://example.invalid/secret\"]}" +
                " ".repeat(64 * 1024)
            deletedHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(10, "[]")
                        url.encodedPath.endsWith("/deleted") -> {
                            deletedRequests.incrementAndGet()
                            chunkedResponse(10, body, maxChunkSize = 1024)
                        }
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            jsonResponse(10, "{}")
                        }
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            MockResponse().setResponseCode(400)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = deletedHarness.newRepository()
            repo.responseLimits = repo.responseLimits.copy(deletedBytes = 1024L)
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue(result.isFailure)
                assertEquals(1, deletedRequests.get())
                assertEquals(0, versionsRequests.get())
                assertEquals(0, itemRequests.get())
                val reason = deletedHarness.strings[R.string.data_zotero_sync_retry_later]
                assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
                assertEquals(reason, deletedHarness.dao.getSyncState()?.lastError)
                assertEquals(0L, deletedHarness.dao.getSyncState()?.libraryVersion ?: 0L)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected fixed O1 tag, got: $diags",
                    diags.any { it.contains("ZoteroSync:ResponseTooLargeException") }
                )
                val allText = diags.joinToString("\n") + "\n" + repo.syncProgress.value.errorMessage.orEmpty()
                assertTrue("must not leak sentinel body", !allText.contains("SENTINEL_DELETED_BODY"))
                assertTrue("must not leak key", !allText.contains("K_SECRET"))
                assertTrue("must not leak base64", !allText.contains("QUJDREVGRw=="))
                assertTrue("must not leak url", !allText.contains("example.invalid"))
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            deletedHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        val collectionsHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            collectionsHarness.setUpCredentials()
            val collectionsRequests = AtomicInteger(0)
            val deletedRequests = AtomicInteger(0)
            val body = "[\"SENTINEL_COLLECTIONS_BODY\"" + " ".repeat(64 * 1024) + "]"
            collectionsHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> {
                            collectionsRequests.incrementAndGet()
                            chunkedResponse(10, body, maxChunkSize = 1024)
                        }
                        url.encodedPath.endsWith("/deleted") -> {
                            deletedRequests.incrementAndGet()
                            emptyDeletedResponse(10)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = collectionsHarness.newRepository()
            repo.responseLimits = repo.responseLimits.copy(collectionsPageBytes = 1024L)
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue(result.isFailure)
                assertEquals(1, collectionsRequests.get())
                assertEquals(0, deletedRequests.get())
                val reason = collectionsHarness.strings[R.string.data_zotero_sync_retry_later]
                assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
                assertEquals(reason, collectionsHarness.dao.getSyncState()?.lastError)
                assertEquals(0L, collectionsHarness.dao.getSyncState()?.libraryVersion ?: 0L)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected fixed O1 tag, got: $diags",
                    diags.any { it.contains("ZoteroSync:ResponseTooLargeException") }
                )
                val allText = diags.joinToString("\n") + "\n" + repo.syncProgress.value.errorMessage.orEmpty()
                assertTrue("must not leak sentinel body", !allText.contains("SENTINEL_COLLECTIONS_BODY"))
                assertTrue("must not leak base64", !allText.contains("QUJDREVGRw=="))
                assertTrue("must not leak url", !allText.contains("example.invalid"))
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            collectionsHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun oversizedKeyInfoFailsVerifyWithKeyVerificationFailedCopy() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            val requests = AtomicInteger(0)
            val body = """{"key":"KEY_SECRET","userID":123456,"username":"u","access":{"user":{"library":true,"write":false}}}""" +
                " ".repeat(64 * 1024)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.incrementAndGet()
                    return chunkedResponse(1, body, maxChunkSize = 1024)
                }
            }
            val repo = harness.newRepository()
            repo.responseLimits = repo.responseLimits.copy(keyInfoBytes = 1024L)
            try {
                val result = withTimeout(5_000L) { repo.verifyApiKey("KEY_SECRET_SENTINEL") }
                assertTrue(result.isFailure)
                val expected = harness.strings[R.string.data_zotero_sync_key_verification_failed]
                assertEquals(expected, result.exceptionOrNull()?.message)
                assertEquals(expected, repo.syncProgress.value.errorMessage)
                assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
                assertEquals(1, requests.get())
                assertTrue(
                    "verify failure must not write prefs",
                    harness.prefs.zoteroApiKey == null && harness.prefs.zoteroUserId == null
                )
                assertTrue(!result.exceptionOrNull()?.message.orEmpty().contains("SENTINEL"))
                assertTrue(!repo.syncProgress.value.errorMessage.orEmpty().contains("KEY_SECRET"))
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun responseTooLargeIsNotRetried() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val versionsRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            val body = "[" + "SENTINEL_VERSIONS_BODY".repeat(4000) + "]"
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(5, "[]")
                        url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(5)
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            chunkedResponse(5, body, maxChunkSize = 1024)
                        }
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            MockResponse().setResponseCode(400)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = harness.newRepository()
            repo.responseLimits = repo.responseLimits.copy(itemVersionsBytes = 1024L)
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue(result.isFailure)
                assertEquals("RTL must not be retried", 1, versionsRequests.get())
                assertEquals(0, itemRequests.get())
                val reason = harness.strings[R.string.data_zotero_sync_retry_later]
                assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
                assertEquals(reason, harness.dao.getSyncState()?.lastError)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected O1 tag, got: $diags",
                    diags.any { it.contains("ZoteroSync:ResponseTooLargeException") }
                )
                assertTrue(diags.all { !it.contains("SENTINEL_VERSIONS_BODY") })
                assertEquals(0, repo.syncProgress.value.retryAttempt)
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun verifyApiKey_withoutLibraryAccess_requestsKeyInfoOnce() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            val requests = AtomicInteger(0)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.incrementAndGet()
                    return MockResponse().setResponseCode(200).setBody(
                        """{"key":"NO_READ_KEY","userID":123456,"username":"u","access":{"user":{"library":false,"write":false}}}"""
                    )
                }
            }
            val repo = harness.newRepository()
            val result = withTimeout(5_000L) { repo.verifyApiKey("NO_READ_KEY") }
            assertTrue(result.isFailure)
            assertEquals("permission check must stay outside retry loop", 1, requests.get())
            val expected = harness.strings[R.string.data_zotero_sync_key_library_access_missing]
            assertEquals(expected, result.exceptionOrNull()?.message)
            assertEquals(expected, repo.syncProgress.value.errorMessage)
            assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertTrue(
                "unreadable key must not write prefs",
                harness.prefs.zoteroApiKey == null && harness.prefs.zoteroUserId == null
            )
            assertTrue(harness.dao.getSyncState() == null)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun readPhaseZoteroSyncExceptionIsNotRetried() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = boundsDispatcher(1, mapOf("K0000001" to 1L)) { keys ->
                jsonResponse(1, batchBody(keys.map { it to 1 }))
            }
            val log = RequestLogInterceptor()
            val repo = harness.newRepository(client = boundsClient(log))
            installBoundsParser(repo) { _ ->
                ZoteroSyncException("fixed parse sync failure", cause = IllegalStateException("SENTINEL_CAUSE"))
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("ZoteroSyncException read must fail", result.isFailure)
                assertEquals("read-phase ZoteroSyncException must not be retried", 1, log.itemKeyRequests.size)
                val err = result.exceptionOrNull()
                assertTrue("expected ZoteroSyncException, got: $err", err is ZoteroSyncException)
                assertNull("raw cause must be stripped from user-facing failure", err?.cause)
                assertTrue(!err?.message.orEmpty().contains("SENTINEL_CAUSE"))
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "read-phase ZoteroSyncException must not emit P17 fixed tags, got: $diags",
                    diags.none {
                        it.contains("zotero_sync_batch_split") ||
                            it.contains("zotero_item_skipped_") ||
                            it.contains("ZoteroSync:ResponseTooLargeException") ||
                            it.contains("ZoteroSync:RecordTooLargeException")
                    }
                )
                assertTrue(
                    "cause sentinel must not reach diagnostics, got: $diags",
                    diags.none { it.contains("SENTINEL_CAUSE") }
                )
                assertEquals("fixed parse sync failure", harness.dao.getSyncState()?.lastError)
                assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
                assertEquals(0, repo.syncProgress.value.skippedParseCount)
                assertEquals(0, repo.syncProgress.value.pendingParseCount)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
            } finally {
                resetBoundsParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun readPhaseCancellationClosesBodyAndPropagates() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = boundsDispatcher(1, mapOf("K0000001" to 1L)) { keys ->
                jsonResponse(1, batchBody(keys.map { it to 1 }))
            }
            val log = RequestLogInterceptor()
            val itemBodies = BodyTrackingInterceptor { request ->
                request.url.encodedPath.endsWith("/items") && request.url.queryParameter("format") == null
            }
            val repo = harness.newRepository(client = boundsClient(log, itemBodies))
            installBoundsParser(repo) { _ ->
                throw CancellationException("SENTINEL_PARSE_CE")
            }
            try {
                val result = withTimeout(5_000L) {
                    runCatching { repo.syncLibraryWithResult(false) }
                }
                val thrown = result.exceptionOrNull()
                assertTrue("expected CancellationException, got: $thrown", thrown is CancellationException)
                assertTrue(thrown?.message.orEmpty().contains("SENTINEL_PARSE_CE"))
                assertEquals(1, log.itemKeyRequests.size)
                assertTrue("item body must be closed on read-phase cancellation", itemBodies.bodyClosed.get())
                assertEquals(0, repo.syncProgress.value.skippedParseCount)
                assertEquals(0, repo.syncProgress.value.pendingParseCount)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
                assertTrue(harness.dao.items.isEmpty())
                assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
                assertTrue(SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_item_skipped_") })
            } finally {
                resetBoundsParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun cancellationDuringVersionsReadClosesBodyAndPropagates() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val versionsRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            val slowBody = "{\"slow\":\"" + "x".repeat(64 * 1024) + "\"}"
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(10, "[]")
                        url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(10)
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "10")
                                .setBody(Buffer().write(slowBody.toByteArray()))
                                .throttleBody(2048L, 200L, TimeUnit.MILLISECONDS)
                        }
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            MockResponse().setResponseCode(400)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val versionBodies = BodyTrackingInterceptor { request ->
                request.url.encodedPath.endsWith("/items") && request.url.queryParameter("format") == "versions"
            }
            val repo = harness.newRepository(client = boundsClient(versionBodies))
            var thrown: Throwable? = null
            var returned: Result<SyncOutcome>? = null
            val job = launch(Dispatchers.IO) {
                try {
                    returned = repo.syncLibraryWithResult(false)
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            try {
                val sawRequest = withTimeoutOrNull(5_000L) {
                    while (versionsRequests.get() == 0) delay(10L)
                    true
                }
                assertTrue("versions request was not issued", sawRequest == true)
                delay(250L)
                val started = System.nanoTime()
                withTimeout(5_000L) { job.cancelAndJoin() }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertTrue("job must be cancelled", job.isCancelled)
                assertTrue("expected CancellationException, got: $thrown", thrown is CancellationException)
                assertNull("cancelled run must not return a Result", returned)
                assertTrue("versions body must be closed", versionBodies.bodyClosed.get())
                assertTrue("cancel must finish before the whole slow transfer (elapsed=${elapsedMs}ms)", elapsedMs < 4_000L)
                assertEquals(1, versionsRequests.get())
                assertEquals(0, itemRequests.get())
                assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
                assertNull(repo.syncProgress.value.errorMessage)
            } finally {
                if (!job.isCompleted) {
                    withTimeoutOrNull(2_000L) { job.cancelAndJoin() }
                }
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun cancellationDuringCollectionsReadClosesBodyAndPropagates() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val collectionsRequests = AtomicInteger(0)
            val laterRequests = AtomicInteger(0)
            val slowBody = "[" + "x".repeat(64 * 1024) + "]"
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> {
                            collectionsRequests.incrementAndGet()
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "10")
                                .setBody(Buffer().write(slowBody.toByteArray()))
                                .throttleBody(2048L, 200L, TimeUnit.MILLISECONDS)
                        }
                        else -> {
                            laterRequests.incrementAndGet()
                            MockResponse().setResponseCode(400).setBody("unexpected request")
                        }
                    }
                }
            }
            val collectionBodies = BodyTrackingInterceptor { request ->
                request.url.encodedPath.endsWith("/collections")
            }
            val repo = harness.newRepository(client = boundsClient(collectionBodies))
            var thrown: Throwable? = null
            var returned: Result<SyncOutcome>? = null
            val job = launch(Dispatchers.IO) {
                try {
                    returned = repo.syncLibraryWithResult(false)
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            try {
                val sawRequest = withTimeoutOrNull(5_000L) {
                    while (collectionsRequests.get() == 0) delay(10L)
                    true
                }
                assertTrue("collections request was not issued", sawRequest == true)
                delay(250L)
                val started = System.nanoTime()
                withTimeout(5_000L) { job.cancelAndJoin() }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertTrue("job must be cancelled", job.isCancelled)
                assertTrue("expected CancellationException, got: $thrown", thrown is CancellationException)
                assertNull("cancelled run must not return a Result", returned)
                assertTrue("collections body must be closed", collectionBodies.bodyClosed.get())
                assertTrue("cancel must finish before the whole slow transfer (elapsed=${elapsedMs}ms)", elapsedMs < 4_000L)
                assertEquals(1, collectionsRequests.get())
                assertEquals(0, laterRequests.get())
                assertTrue("failed/cancelled read must not persist a sync state", harness.dao.getSyncState() == null)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
                assertNull(repo.syncProgress.value.errorMessage)
                assertTrue(
                    SafeCrashRecorder.getRecentNonFatals().none {
                        it.contains("ZoteroSync:ResponseTooLargeException")
                    }
                )
            } finally {
                if (!job.isCompleted) {
                    withTimeoutOrNull(2_000L) { job.cancelAndJoin() }
                }
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun cancelledOversizedVersionsResponsePropagatesCancellation() = runBlocking {
        for (declared in listOf(true, false)) {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            val harness = SyncTestHarness()
            try {
                harness.setUpCredentials()
                val versionsRequests = AtomicInteger(0)
                val itemRequests = AtomicInteger(0)
                harness.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        return when {
                            url.encodedPath.endsWith("/collections") -> jsonResponse(10, "[]")
                            url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(10)
                            url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                                versionsRequests.incrementAndGet()
                                jsonResponse(10, "{\"K0000001\":10}")
                            }
                            url.encodedPath.endsWith("/items") -> {
                                itemRequests.incrementAndGet()
                                MockResponse().setResponseCode(400)
                            }
                            else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                        }
                    }
                }
                val jobRef = AtomicReference<Job>()
                val wrapper = CancelWrappingInterceptor(
                    shouldWrap = { request ->
                        request.url.encodedPath.endsWith("/items") &&
                            request.url.queryParameter("format") == "versions"
                    },
                    bodyFor = {
                        CancellingOversizedBody(
                            cancel = { jobRef.get()?.cancel() },
                            declaredLength = if (declared) 65_536L else -1L,
                            bytes = "{\"K0000001\":10}".toByteArray()
                        )
                    }
                )
                val repo = harness.newRepository(client = boundsClient(wrapper))
                repo.responseLimits = repo.responseLimits.copy(itemVersionsBytes = 1024L)
                var thrown: Throwable? = null
                var returned: Result<SyncOutcome>? = null
                val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        returned = repo.syncLibraryWithResult(false)
                    } catch (e: Throwable) {
                        thrown = e
                        throw e
                    }
                }
                jobRef.set(job)
                try {
                    job.start()
                    withTimeout(5_000L) { job.join() }
                    assertTrue(
                        "declared=$declared: expected CancellationException, got: $thrown",
                        thrown is CancellationException
                    )
                    assertNull("declared=$declared: cancelled run must not return", returned)
                    assertEquals(1, versionsRequests.get())
                    assertEquals(0, itemRequests.get())
                    assertEquals(1, wrapper.wrappedRequests.get())
                    assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
                    assertNull(repo.syncProgress.value.errorMessage)
                    assertEquals(0, repo.syncProgress.value.retryAttempt)
                    val diags = SafeCrashRecorder.getRecentNonFatals()
                    assertTrue(
                        "declared=$declared: must not record O1, got: $diags",
                        diags.none { it.contains("ZoteroSync:ResponseTooLargeException") }
                    )
                    assertTrue(
                        "declared=$declared: cancel must not end in ERROR",
                        repo.syncProgress.value.stage != SyncStage.ERROR
                    )
                } finally {
                    if (!job.isCompleted) {
                        withTimeoutOrNull(2_000L) { job.cancelAndJoin() }
                    }
                    repo.responseLimits = SyncResponseLimits()
                }
            } finally {
                harness.close()
                SafeCrashRecorder.clearRecentNonFatalsForTest()
            }
        }
    }

    @Test
    fun cancelledDeclaredOversizedCollectionsPropagatesCancellation() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val collectionsRequests = AtomicInteger(0)
            val laterRequests = AtomicInteger(0)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> {
                            collectionsRequests.incrementAndGet()
                            jsonResponse(10, "[]")
                        }
                        else -> {
                            laterRequests.incrementAndGet()
                            MockResponse().setResponseCode(400).setBody("unexpected request")
                        }
                    }
                }
            }
            val jobRef = AtomicReference<Job>()
            val wrapper = CancelWrappingInterceptor(
                shouldWrap = { request -> request.url.encodedPath.endsWith("/collections") },
                bodyFor = {
                    CancellingOversizedBody(
                        cancel = { jobRef.get()?.cancel() },
                        declaredLength = 65_536L
                    )
                }
            )
            val repo = harness.newRepository(client = boundsClient(wrapper))
            repo.responseLimits = repo.responseLimits.copy(collectionsPageBytes = 1024L)
            var thrown: Throwable? = null
            var returned: Result<SyncOutcome>? = null
            val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    returned = repo.syncLibraryWithResult(false)
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            jobRef.set(job)
            try {
                job.start()
                withTimeout(5_000L) { job.join() }
                assertTrue("expected CancellationException, got: $thrown", thrown is CancellationException)
                assertNull("cancelled run must not return", returned)
                assertEquals(1, collectionsRequests.get())
                assertEquals(0, laterRequests.get())
                assertEquals(1, wrapper.wrappedRequests.get())
                assertTrue("cancelled read must not persist a sync state", harness.dao.getSyncState() == null)
                assertNull(repo.syncProgress.value.errorMessage)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "must not record O1 on cancellation, got: $diags",
                    diags.none { it.contains("ZoteroSync:ResponseTooLargeException") }
                )
                assertTrue(
                    "cancel must not end in ERROR",
                    repo.syncProgress.value.stage != SyncStage.ERROR
                )
            } finally {
                if (!job.isCompleted) {
                    withTimeoutOrNull(2_000L) { job.cancelAndJoin() }
                }
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun cancelDuringBoundedCharsReadCrossingLimitPropagatesCancellation() = runBlocking {
        withTimeout(5_000L) {
            var readObserved = false
            val body = TrackedBody(
                bytes = ByteArray(4096) { 'a'.code.toByte() },
                declaredLength = -1L,
                onRead = { readObserved = true }
            )
            try {
                val thrown = assertThrows(CancellationException::class.java) {
                    readBoundedChars(
                        body = body,
                        maxBytes = 1024L,
                        endpoint = "test",
                        checkActive = {
                            if (readObserved) throw CancellationException("SENTINEL_CANCEL")
                        }
                    ) { reader -> reader.readText() }
                }
                assertTrue(thrown.message.orEmpty().contains("SENTINEL_CANCEL"))
                assertFalse(ResponseTooLargeException::class.java.isAssignableFrom(thrown.javaClass))
                assertTrue("upstream must have been read before cancellation", body.bytesRead > 0)
                assertTrue(
                    "must stop near the ceiling (bytesRead=${body.bytesRead})",
                    body.bytesRead <= 1024 + 8192
                )
            } finally {
                body.close()
            }
            assertTrue("body must be closed", body.closed)
        }
    }

    @Test
    fun cancelledOversizedTopRequestDoesNotRecordTopFirstDiagnostic() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val keys = (0 until 500).map { "T" + it.toString().padStart(4, '0') }
            val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
            val headerVersion = 500
            val topRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items/top")) {
                        topRequests.incrementAndGet()
                        return jsonResponse(headerVersion, "[]")
                    }
                    boundsNonItem(request, headerVersion, versionOf)?.let { return it }
                    return when {
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            val requested = boundsItemKeys(request)
                            jsonResponse(
                                headerVersion,
                                batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                            )
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val jobRef = AtomicReference<Job>()
            val wrapper = CancelWrappingInterceptor(
                shouldWrap = { request -> request.url.encodedPath.endsWith("/items/top") },
                bodyFor = {
                    CancellingOversizedBody(
                        cancel = { jobRef.get()?.cancel() },
                        declaredLength = 2048L
                    )
                }
            )
            val repo = harness.newRepository(client = boundsClient(wrapper), topFirstEnabled = true)
            repo.responseLimits = repo.responseLimits.copy(topItemsPageBytes = 1024L)
            var thrown: Throwable? = null
            var returned: Result<SyncOutcome>? = null
            val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    returned = repo.syncLibraryWithResult(false)
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            jobRef.set(job)
            try {
                job.start()
                withTimeout(5_000L) { job.join() }
                assertTrue("expected CancellationException, got: $thrown", thrown is CancellationException)
                assertNull("cancelled run must not return", returned)
                assertEquals(1, topRequests.get())
                assertEquals(0, itemRequests.get())
                assertEquals(1, wrapper.wrappedRequests.get())
                assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
                assertNull(repo.syncProgress.value.errorMessage)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "cancellation must not record zotero_top_first, got: $diags",
                    diags.none { it.contains("zotero_top_first") }
                )
                assertTrue(
                    "cancellation must not record O1, got: $diags",
                    diags.none { it.contains("ZoteroSync:ResponseTooLargeException") }
                )
                assertTrue("cancel must not end in ERROR", repo.syncProgress.value.stage != SyncStage.ERROR)
            } finally {
                if (!job.isCompleted) {
                    withTimeoutOrNull(2_000L) { job.cancelAndJoin() }
                }
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun retryOverlayClearedOnSuccessArrivalBeforeReadCompletes() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val key = "K0000001"
            val versionOf = mapOf(key to 1L)
            val itemRequests = AtomicInteger(0)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    boundsNonItem(request, 1, versionOf)?.let { return it }
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items")) {
                        val n = itemRequests.incrementAndGet()
                        if (n == 1) return MockResponse().setResponseCode(503).setBody("busy")
                        return jsonResponse(1, batchBody(boundsItemKeys(request).map { it to 1 }))
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val repo = harness.newRepository()
            repo.itemsBatchParser = { reader, _, _ ->
                val text = reader.readText()
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                ZoteroJsonParser.parseItemsBatch(text)
            }
            val deferred = async { repo.syncLibraryWithResult(false) }
            try {
                val reachedRead = withTimeoutOrNull(5_000L) {
                    while (!entered.await(5, TimeUnit.MILLISECONDS)) delay(5L)
                    true
                }
                assertTrue("parser did not reach read phase", reachedRead == true)
                assertEquals(
                    "retry overlay must be cleared when the successful response arrives",
                    0,
                    repo.syncProgress.value.retryAttempt
                )
                assertEquals(0, repo.syncProgress.value.retryDelaySeconds)
                release.countDown()
                val result = withTimeout(5_000L) { deferred.await() }
                assertTrue("run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, outcome.papersChanged)
                assertEquals(2, itemRequests.get())
                assertEquals(1L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
                assertNull(repo.syncProgress.value.errorMessage)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
            } finally {
                release.countDown()
                if (!deferred.isCompleted) {
                    withTimeoutOrNull(2_000L) {
                        try {
                            deferred.await()
                        } catch (_: Throwable) {
                        }
                    }
                }
                resetBoundsParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun retryOverlayClearedBeforeSuccessBackoffRejection() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val versionOf = mapOf("K0000001" to 1L)
            val itemRequests = AtomicInteger(0)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    boundsNonItem(request, 1, versionOf)?.let { return it }
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items")) {
                        val n = itemRequests.incrementAndGet()
                        if (n == 1) return MockResponse().setResponseCode(503).setBody("busy")
                        return jsonResponse(1, batchBody(listOf("K0000001" to 1))).addHeader("Backoff", "120")
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository()
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("success Backoff over ceiling must fail the run", result.isFailure)
            assertEquals(2, itemRequests.get())
            val reason = harness.strings[R.string.data_zotero_sync_cooldown_too_long]
            assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
            assertEquals(reason, harness.dao.getSyncState()?.lastError)
            assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertEquals(0, repo.syncProgress.value.retryDelaySeconds)
            assertTrue("must not have processed the item body", harness.dao.items.isEmpty())
            assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun syncLibrary_versions304YieldsEmptyAndUsesHeaderVersion() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val versionsRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(77, "[]")
                        url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(77)
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            MockResponse()
                                .setResponseCode(304)
                                .addHeader("Last-Modified-Version", "77")
                                .setBody("not-modified")
                        }
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            MockResponse().setResponseCode(400)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val versionBodies = BodyTrackingInterceptor { request ->
                request.url.encodedPath.endsWith("/items") && request.url.queryParameter("format") == "versions"
            }
            val repo = harness.newRepository(client = boundsClient(versionBodies))
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("304 versions must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            val outcome = result.getOrThrow()
            assertEquals(0, outcome.papersChanged)
            assertEquals(0, outcome.skippedParseCount)
            assertEquals(0, outcome.pendingParseCount)
            assertEquals(0L, outcome.fromVersion)
            assertEquals(77L, outcome.toVersion)
            assertEquals(77L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(1, versionsRequests.get())
            assertEquals(0, itemRequests.get())
            assertEquals(1, versionBodies.trackedCount.get())
            assertTrue(
                "304 body must be closed/consumed",
                versionBodies.bodyClosed.get() || versionBodies.sourceClosed.get() || versionBodies.eofReached.get()
            )
            assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertNull(repo.syncProgress.value.errorMessage)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun syncLibrary_deleted304AndCollections304CloseErrorBodyAndProceed() = runBlocking {
        // /collections 304: empty page, its Last-Modified-Version still drives collection watermark.
        val collectionsHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            collectionsHarness.setUpCredentials()
            val collectionsRequests = AtomicInteger(0)
            val deletedRequests = AtomicInteger(0)
            val versionsRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            collectionsHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> {
                            collectionsRequests.incrementAndGet()
                            MockResponse()
                                .setResponseCode(304)
                                .addHeader("Last-Modified-Version", "33")
                                .setBody("not-modified")
                        }
                        url.encodedPath.endsWith("/deleted") -> {
                            deletedRequests.incrementAndGet()
                            emptyDeletedResponse(44)
                        }
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            jsonResponse(44, "{}")
                        }
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            MockResponse().setResponseCode(400)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val collectionBodies = BodyTrackingInterceptor { request ->
                request.url.encodedPath.endsWith("/collections")
            }
            val repo = collectionsHarness.newRepository(client = boundsClient(collectionBodies))
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("collections 304 must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(1, collectionsRequests.get())
            assertEquals(1, deletedRequests.get())
            assertEquals(1, versionsRequests.get())
            assertEquals(0, itemRequests.get())
            assertEquals(33L, collectionsHarness.dao.getSyncState()?.lastCollectionVersion)
            assertEquals(44L, collectionsHarness.dao.getSyncState()?.libraryVersion)
            assertEquals(1, collectionBodies.trackedCount.get())
            assertTrue(
                "collections 304 body must be closed/consumed",
                collectionBodies.bodyClosed.get() || collectionBodies.sourceClosed.get() || collectionBodies.eofReached.get()
            )
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
        } finally {
            collectionsHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // /deleted 304: empty DTO, its Last-Modified-Version still caps the library watermark.
        val deletedHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            deletedHarness.setUpCredentials()
            val collectionsRequests = AtomicInteger(0)
            val deletedRequests = AtomicInteger(0)
            val versionsRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            deletedHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> {
                            collectionsRequests.incrementAndGet()
                            jsonResponse(44, "[]")
                        }
                        url.encodedPath.endsWith("/deleted") -> {
                            deletedRequests.incrementAndGet()
                            MockResponse()
                                .setResponseCode(304)
                                .addHeader("Last-Modified-Version", "33")
                                .setBody("not-modified")
                        }
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            jsonResponse(44, "{}")
                        }
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            MockResponse().setResponseCode(400)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val deletedBodies = BodyTrackingInterceptor { request ->
                request.url.encodedPath.endsWith("/deleted")
            }
            val repo = deletedHarness.newRepository(client = boundsClient(deletedBodies))
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("deleted 304 must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(1, collectionsRequests.get())
            assertEquals(1, deletedRequests.get())
            assertEquals(1, versionsRequests.get())
            assertEquals(0, itemRequests.get())
            assertEquals(44L, deletedHarness.dao.getSyncState()?.lastCollectionVersion)
            assertEquals(33L, deletedHarness.dao.getSyncState()?.libraryVersion)
            assertEquals(1, deletedBodies.trackedCount.get())
            assertTrue(
                "deleted 304 body must be closed/consumed",
                deletedBodies.bodyClosed.get() || deletedBodies.sourceClosed.get() || deletedBodies.eofReached.get()
            )
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
        } finally {
            deletedHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun syncLibrary_top304StopsPrefetchWithoutFailure() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val keys = (0 until 500).map { "K" + it.toString().padStart(4, '0') }
            val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
            val headerVersion = 500
            val topRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items/top")) {
                        topRequests.incrementAndGet()
                        return MockResponse()
                            .setResponseCode(304)
                            .addHeader("Last-Modified-Version", headerVersion.toString())
                            .setBody("not-modified")
                    }
                    boundsNonItem(request, headerVersion, versionOf)?.let { return it }
                    if (url.encodedPath.endsWith("/items")) {
                        itemRequests.incrementAndGet()
                        val requested = boundsItemKeys(request)
                        return jsonResponse(
                            headerVersion,
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val topBodies = BodyTrackingInterceptor { request -> request.url.encodedPath.endsWith("/items/top") }
            val repo = harness.newRepository(client = boundsClient(topBodies), topFirstEnabled = true)
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("top 304 must not fail the run: ${result.exceptionOrNull()}", result.isSuccess)
            val outcome = result.getOrThrow()
            assertEquals(500, outcome.papersChanged)
            assertEquals(0, outcome.skippedParseCount)
            assertEquals(0, outcome.pendingParseCount)
            assertEquals(500L, outcome.toVersion)
            assertEquals(500L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(500, harness.dao.items.size)
            assertEquals(1, topRequests.get())
            assertEquals(10, itemRequests.get())
            assertEquals(1, topBodies.trackedCount.get())
            assertTrue(
                "top 304 body must be closed/consumed",
                topBodies.bodyClosed.get() || topBodies.sourceClosed.get() || topBodies.eofReached.get()
            )
            assertTrue(SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_top_first") })
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun syncLibrary_204ResponsesKeepLegacyEmptySemantics() = runBlocking {
        // /collections 204 -> empty page; collection watermark stays at 0.
        val collectionsHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            collectionsHarness.setUpCredentials()
            val collectionsRequests = AtomicInteger(0)
            val deletedRequests = AtomicInteger(0)
            val versionsRequests = AtomicInteger(0)
            collectionsHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> {
                            collectionsRequests.incrementAndGet()
                            MockResponse().setResponseCode(204)
                        }
                        url.encodedPath.endsWith("/deleted") -> {
                            deletedRequests.incrementAndGet()
                            emptyDeletedResponse(5)
                        }
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            jsonResponse(5, "{}")
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = collectionsHarness.newRepository()
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("collections 204 must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(1, collectionsRequests.get())
            assertEquals(1, deletedRequests.get())
            assertEquals(1, versionsRequests.get())
            assertEquals(5L, collectionsHarness.dao.getSyncState()?.libraryVersion)
            assertEquals(0L, collectionsHarness.dao.getSyncState()?.lastCollectionVersion)
        } finally {
            collectionsHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // /deleted 204 -> empty DTO, watermark only from versions header.
        val deletedHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            deletedHarness.setUpCredentials()
            val deletedRequests = AtomicInteger(0)
            val versionsRequests = AtomicInteger(0)
            deletedHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(5, "[]")
                        url.encodedPath.endsWith("/deleted") -> {
                            deletedRequests.incrementAndGet()
                            MockResponse().setResponseCode(204)
                        }
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            jsonResponse(5, "{}")
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = deletedHarness.newRepository()
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("deleted 204 must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(1, deletedRequests.get())
            assertEquals(1, versionsRequests.get())
            assertEquals(5L, deletedHarness.dao.getSyncState()?.libraryVersion)
            assertEquals(5L, deletedHarness.dao.getSyncState()?.lastCollectionVersion)
        } finally {
            deletedHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // /items?format=versions 204 -> empty map, watermark still from /deleted header.
        val versionsHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            versionsHarness.setUpCredentials()
            val versionsRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            versionsHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(5, "[]")
                        url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(5)
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            MockResponse().setResponseCode(204)
                        }
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            MockResponse().setResponseCode(400)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = versionsHarness.newRepository()
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("versions 204 must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(1, versionsRequests.get())
            assertEquals(0, itemRequests.get())
            assertEquals(5L, versionsHarness.dao.getSyncState()?.libraryVersion)
            assertEquals(0, result.getOrThrow().papersChanged)
        } finally {
            versionsHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // /items?itemKey=... 204 -> empty batch, no persistence, watermark advances via header.
        val itemsHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            itemsHarness.setUpCredentials()
            val key = "K0000001"
            val versionOf = mapOf(key to 5L)
            val itemRequests = AtomicInteger(0)
            itemsHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    boundsNonItem(request, 5, versionOf)?.let { return it }
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items")) {
                        itemRequests.incrementAndGet()
                        return MockResponse().setResponseCode(204)
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = itemsHarness.newRepository()
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("items 204 must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            val outcome = result.getOrThrow()
            assertEquals(1, itemRequests.get())
            assertEquals(0, outcome.papersChanged)
            assertEquals(1, outcome.processedCount)
            assertEquals(5L, itemsHarness.dao.getSyncState()?.libraryVersion)
            assertTrue(itemsHarness.dao.items.isEmpty())
            assertTrue(itemsHarness.dao.persistedItemKeyBatches.isEmpty())
        } finally {
            itemsHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // /items/top 204 -> prefetch stops immediately, main loop still completes.
        val topHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            topHarness.setUpCredentials()
            val keys = (0 until 500).map { "T" + it.toString().padStart(4, '0') }
            val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
            val headerVersion = 500
            val topRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            topHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items/top")) {
                        topRequests.incrementAndGet()
                        return MockResponse().setResponseCode(204)
                    }
                    boundsNonItem(request, headerVersion, versionOf)?.let { return it }
                    if (url.encodedPath.endsWith("/items")) {
                        itemRequests.incrementAndGet()
                        val requested = boundsItemKeys(request)
                        return jsonResponse(
                            headerVersion,
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = topHarness.newRepository(topFirstEnabled = true)
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("top 204 must not fail the run: ${result.exceptionOrNull()}", result.isSuccess)
            val outcome = result.getOrThrow()
            assertEquals(1, topRequests.get())
            assertEquals(10, itemRequests.get())
            assertEquals(500, outcome.papersChanged)
            assertEquals(500L, topHarness.dao.getSyncState()?.libraryVersion)
            assertEquals(500, topHarness.dao.items.size)
            assertTrue(SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_top_first") })
        } finally {
            topHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // /keys/current 204 -> empty body -> parse_failed on verifyApiKey, no prefs writes.
        val keyHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            val requests = AtomicInteger(0)
            keyHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.incrementAndGet()
                    return MockResponse().setResponseCode(204)
                }
            }
            val repo = keyHarness.newRepository()
            val result = withTimeout(5_000L) { repo.verifyApiKey("KEY_204") }
            assertTrue("keyInfo 204 must fail verification", result.isFailure)
            val expected = keyHarness.strings[R.string.data_zotero_sync_parse_failed]
            assertEquals(expected, result.exceptionOrNull()?.message)
            assertEquals(expected, repo.syncProgress.value.errorMessage)
            assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
            assertEquals(1, requests.get())
            assertTrue(
                "failed verification must not write prefs",
                keyHarness.prefs.zoteroApiKey == null && keyHarness.prefs.zoteroUserId == null
            )
        } finally {
            keyHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun buildSafeSyncErrorMessage_mapsBothToFallback() = runBlocking {
        // Sync path: ResponseTooLargeException maps to retry_later fallback, not the raw boundary message.
        val syncHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            syncHarness.setUpCredentials()
            val body = "[" + " ".repeat(64 * 1024) + "]"
            syncHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return if (url.encodedPath.endsWith("/collections")) {
                        chunkedResponse(1, body, maxChunkSize = 1024)
                    } else {
                        MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = syncHarness.newRepository()
            repo.responseLimits = repo.responseLimits.copy(collectionsPageBytes = 1024L)
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue(result.isFailure)
                val fallback = syncHarness.strings[R.string.data_zotero_sync_retry_later]
                assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(fallback))
                assertEquals(fallback, syncHarness.dao.getSyncState()?.lastError)
                assertTrue(
                    "raw boundary text must not become the user-facing reason",
                    !repo.syncProgress.value.errorMessage.orEmpty().contains("Zotero response too large") &&
                        !syncHarness.dao.getSyncState()?.lastError.orEmpty().contains("Zotero response too large")
                )
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            syncHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // Verify path: the same boundary exception maps to key_verification_failed fallback.
        val verifyHarness = SyncTestHarness()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            val body = "{\"key\":\"K\"}" + " ".repeat(64 * 1024)
            verifyHarness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return chunkedResponse(1, body, maxChunkSize = 1024)
                }
            }
            val repo = verifyHarness.newRepository()
            repo.responseLimits = repo.responseLimits.copy(keyInfoBytes = 1024L)
            try {
                val result = withTimeout(5_000L) { repo.verifyApiKey("KEY") }
                assertTrue(result.isFailure)
                val fallback = verifyHarness.strings[R.string.data_zotero_sync_key_verification_failed]
                assertEquals(fallback, result.exceptionOrNull()?.message)
                assertEquals(fallback, repo.syncProgress.value.errorMessage)
                assertTrue(!repo.syncProgress.value.errorMessage.orEmpty().contains("Zotero response too large"))
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            verifyHarness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
}
