package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.data.updates.CountingBodyInterceptor
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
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
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * P1-7 API streaming tests.
 *
 * - [allZoteroApiSuccessBodiesAreStreamedNotBufferedBeforeRead]: baseline RED. Without
 *   `@Streaming`, Retrofit buffers each successful `Response<ResponseBody>` inside `call()`, so
 *   [CountingBodyInterceptor.bytesRead] is already the full body size before the caller reads.
 *   With `@Streaming` on all six endpoints, `call()` returns before any body byte is read.
 * - [readPhaseIOExceptionIsRetriedLikeCallPhaseFailure]: GREEN regression lock (passes at
 *   baseline too). An `IOException` thrown while reading the body is retried like a call-phase
 *   failure, and the retried request completes the sync.
 *
 * Only baseline symbols are referenced here (`CountingBodyInterceptor` already exists and is
 * `internal` in the same module).
 */
class ZoteroApiStreamingTest {

    private lateinit var server: MockWebServer

    private class EndpointCase(
        val name: String,
        val call: suspend (ZoteroApi) -> Response<ResponseBody>
    )

    private val endpoints: List<EndpointCase> = listOf(
        EndpointCase("getCurrentKey") { api ->
            api.getCurrentKey(apiKey = "RO_KEY")
        },
        EndpointCase("getCollections") { api ->
            api.getCollections(userId = "123456", apiKey = "RO_KEY", since = 0L)
        },
        EndpointCase("getItemVersions") { api ->
            api.getItemVersions(userId = "123456", apiKey = "RO_KEY", since = 0L)
        },
        EndpointCase("getItemsByKeys") { api ->
            api.getItemsByKeys(userId = "123456", apiKey = "RO_KEY", itemKeys = "KEY0001")
        },
        EndpointCase("getTopItems") { api ->
            api.getTopItems(userId = "123456", apiKey = "RO_KEY", since = 0L)
        },
        EndpointCase("getDeleted") { api ->
            api.getDeleted(userId = "123456", apiKey = "RO_KEY", since = 0L)
        }
    )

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
    fun allZoteroApiSuccessBodiesAreStreamedNotBufferedBeforeRead() {
        try {
            for (endpoint in endpoints) {
                val name = endpoint.name
                val counter = CountingBodyInterceptor()
                val client = OkHttpClient.Builder()
                    .retryOnConnectionFailure(false)
                    .addInterceptor(counter)
                    .build()
                val api = ZoteroApiClientFactory.create(client, server.url("/").toString())
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("x".repeat(32_768))
                )

                var response: Response<ResponseBody>? = null
                try {
                    val obtained = runBlocking { endpoint.call(api) }
                    response = obtained
                    assertTrue("$name must succeed", obtained.isSuccessful)
                    assertEquals(
                        "$name must not buffer before caller reads",
                        0L,
                        counter.bytesRead
                    )
                    val body = obtained.body()
                        ?: throw AssertionError("$name expected a response body")
                    val head = body.source().readByteArray(16)
                    assertEquals("$name should stream the first 16 bytes", 16, head.size)
                    assertTrue(
                        "$name bytesRead after 16B=${counter.bytesRead}",
                        counter.bytesRead in 16L..65_536L
                    )
                    body.close()
                    assertTrue("$name bodyClosed", counter.bodyClosed)
                } finally {
                    response?.let { r ->
                        runCatching { r.body()?.close() }
                        runCatching { r.errorBody()?.close() }
                    }
                }
            }
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun readPhaseIOExceptionIsRetriedLikeCallPhaseFailure() {
        val collectionsCalls = AtomicInteger(0)
        val failing = Interceptor { chain ->
            val request = chain.request()
            val response = chain.proceed(request)
            val isFirstCollectionsCall =
                request.url.encodedPath.endsWith("/collections") &&
                    collectionsCalls.incrementAndGet() == 1
            val original = response.body
            if (isFirstCollectionsCall && original != null) {
                val failingSource = object : ForwardingSource(original.source()) {
                    private var failed = false

                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (!failed) {
                            failed = true
                            throw IOException("simulated read failure")
                        }
                        return super.read(sink, byteCount)
                    }
                }
                val wrapped = object : ResponseBody() {
                    override fun contentType(): MediaType? = original.contentType()
                    override fun contentLength(): Long = original.contentLength()
                    override fun source(): BufferedSource = failingSource.buffer()
                }
                response.newBuilder().body(wrapped).build()
            } else {
                response
            }
        }

        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            // collections (first read fails), collections retry, deleted, item versions.
            harness.server.enqueue(jsonResponse(0, "[]"))
            harness.server.enqueue(jsonResponse(0, "[]"))
            harness.server.enqueue(emptyDeletedResponse(0))
            harness.server.enqueue(jsonResponse(0, "{}"))

            val client = OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addInterceptor(failing)
                .build()
            val repo = harness.newRepository(
                client = client,
                retryPolicy = SyncRetryPolicy(
                    maxRetries = 2,
                    minDelayMs = 1L,
                    baseDelayMs = 1L,
                    maxDelayMs = 5L,
                    minRequestIntervalMs = 0L
                )
            )

            val result = runBlocking { repo.syncLibraryWithResult(forceFullSync = false) }

            assertTrue(
                "sync must succeed after retrying the read-phase IOException: ${result.exceptionOrNull()}",
                result.isSuccess
            )
            assertEquals(
                "collections must be requested exactly twice (first read fails, retry succeeds)",
                2,
                collectionsCalls.get()
            )
            assertEquals("expected exactly four HTTP requests", 4, harness.server.requestCount)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
}
