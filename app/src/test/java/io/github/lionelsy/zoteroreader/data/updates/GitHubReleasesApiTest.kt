package io.github.lionelsy.zoteroreader.data.updates

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Counting interceptor shared by update-check tests: wraps the response body handed to the
 * caller so tests can see how many body bytes were actually read, whether the body was closed,
 * and which thread performed the first read.
 */
internal class CountingBodyInterceptor : okhttp3.Interceptor {

    private val readBytes = AtomicLong(0)
    private val closed = AtomicBoolean(false)
    private val firstRead = AtomicReference<String?>(null)

    val bytesRead: Long get() = readBytes.get()
    val bodyClosed: Boolean get() = closed.get()
    val firstReadThread: String? get() = firstRead.get()

    override fun intercept(chain: okhttp3.Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val original = response.body ?: return response
        val counting = object : ForwardingSource(original.source()) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val read = super.read(sink, byteCount)
                if (read > 0) {
                    firstRead.compareAndSet(null, Thread.currentThread().name)
                    readBytes.addAndGet(read)
                }
                return read
            }

            override fun close() {
                closed.set(true)
                super.close()
            }
        }
        val buffered = counting.buffer()
        val wrapped = object : ResponseBody() {
            override fun contentType() = original.contentType()
            override fun contentLength(): Long = original.contentLength()
            override fun source(): BufferedSource = buffered
        }
        return response.newBuilder().body(wrapped).build()
    }
}

/**
 * The Retrofit contract on the wire: the latest-release response must be handed to the caller
 * as a live stream, not buffered in full while Retrofit converts it.
 */
class GitHubReleasesApiTest {

    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() {
        server.shutdown()
    }

    @Test
    fun theReleaseResponseIsStreamed_notBufferedBeforeItIsRead() {
        val counting = CountingBodyInterceptor()
        val client = OkHttpClient.Builder()
            .addInterceptor(counting)
            .build()
        val api = GitHubApiClientFactory.create(client, server.url("/").toString(), "test-agent")
        val bodyBytes = 5 * 1024 * 1024
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(Buffer().write(ByteArray(bodyBytes)))
        )

        val response = runBlocking { api.getLatestRelease("octo", "reader") }

        assertTrue("expected a successful response", response.isSuccessful)
        assertEquals(
            "the response body must not be read before the caller reads it",
            0L,
            counting.bytesRead
        )
        val body = response.body() ?: throw AssertionError("expected a response body")
        body.use { streamed ->
            val prefix = streamed.source().readByteArray(16)
            assertEquals(16, prefix.size)
        }
        assertTrue(
            "reading 16 bytes must not consume the whole stream: ${counting.bytesRead}",
            counting.bytesRead in 16L..(64L * 1024L)
        )
        assertTrue("the caller must be able to close the streamed body", counting.bodyClosed)
    }
}
