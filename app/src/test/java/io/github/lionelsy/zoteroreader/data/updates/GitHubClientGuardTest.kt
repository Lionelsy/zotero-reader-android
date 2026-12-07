package io.github.lionelsy.zoteroreader.data.updates

import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The two guards of the update-check client, the same pair every network client of this app has.
 *
 * H-48 keeps the update check at "read one document": the application interceptor refuses every
 * verb but GET before a request exists on the wire, and the network interceptor repeats that at
 * the socket and adds the host pin, so the one thing this client does can never turn into a
 * write to GitHub or a request to whoever else.
 */
class GitHubClientGuardTest {

    /** Records what an interceptor hands on, and answers with an empty 200. */
    private class RecordingChain(private val original: Request) : Interceptor.Chain {
        var forwarded: Request? = null

        override fun request(): Request = original

        override fun proceed(request: Request): Response {
            forwarded = request
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{}".toResponseBody())
                .build()
        }

        override fun connection(): Connection? = null

        override fun call(): Call = error("neither guard touches the call")

        override fun connectTimeoutMillis(): Int = 0

        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

        override fun readTimeoutMillis(): Int = 0

        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

        override fun writeTimeoutMillis(): Int = 0

        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }

    private val headerGuard = GitHubReadOnlyHeaderInterceptor("app/1.0")
    private val hostGuard = GitHubHostPinInterceptor(expectedHost = "api.github.com", expectedPort = 443, requireHttps = true)

    private fun request(
        method: String = "GET",
        url: String = "https://api.github.com/repos/octo/reader/releases/latest",
        headers: Map<String, String> = emptyMap()
    ): Request {
        // OkHttp insists on a body for anything but GET and HEAD; the guards never let it matter.
        val body = if (method == "GET" || method == "HEAD") null else ByteArray(0).toRequestBody()
        return Request.Builder().url(url).method(method, body).apply {
            headers.forEach { (name, value) -> header(name, value) }
        }.build()
    }

    @Test
    fun everyMethodButGETIsStoppedByBothGuards_beforeAnythingIsForwarded() {
        val guards = listOf<Interceptor>(headerGuard, hostGuard)
        listOf("POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS").forEach { method ->
            guards.forEach { guard ->
                val chain = RecordingChain(request(method = method))
                try {
                    guard.intercept(chain)
                    fail("$method must be refused by ${guard.javaClass.simpleName}")
                } catch (expected: IOException) {
                    assertNull("$method was handed on by ${guard.javaClass.simpleName}", chain.forwarded)
                }
            }
        }
    }

    @Test
    fun aGETCarriesWhatGitHubAsksFor_andNoCredential() {
        val chain = RecordingChain(
            request(
                headers = mapOf(
                    "Authorization" to "Bearer somebody-elses-token",
                    "Cookie" to "session=1",
                    "Accept" to "text/html",
                    "User-Agent" to "okhttp/4.12.0"
                )
            )
        )

        headerGuard.intercept(chain)

        val sent = chain.forwarded!!
        assertEquals("GET", sent.method)
        assertEquals(GitHubApiConstants.ACCEPT, sent.header("Accept"))
        assertEquals(GitHubApiConstants.API_VERSION, sent.header(GitHubApiConstants.HEADER_API_VERSION))
        assertEquals("app/1.0", sent.header("User-Agent"))
        assertNull(sent.header("Authorization"))
        assertNull(sent.header("Cookie"))
    }

    @Test
    fun theHostPinRefusesCleartext_OtherHostsAndOtherPorts() {
        hostGuard.intercept(RecordingChain(request()))

        val refused = listOf(
            "http://api.github.com/repos/octo/reader/releases/latest",
            "https://api.github.com.evil.example/repos/octo/reader/releases/latest",
            "https://evil.example/repos/octo/reader/releases/latest",
            "https://api.github.com:8443/repos/octo/reader/releases/latest",
            "http://localhost/repos/octo/reader/releases/latest"
        )
        refused.forEach { url ->
            val chain = RecordingChain(request(url = url))
            try {
                hostGuard.intercept(chain)
                fail("[$url] must be refused")
            } catch (expected: IOException) {
                assertNull("[$url] was handed on", chain.forwarded)
            }
        }
    }

    @Test
    fun throughARealClient_aPOSTNeverReachesTheServer() {
        val server = MockWebServer()
        server.start()
        try {
            val client = guardedClient(server)
            try {
                client.newCall(request(method = "POST", url = server.url("/x").toString())).execute().close()
                fail("the POST must be refused")
            } catch (expected: IOException) {
                assertEquals("nothing may arrive", 0, server.requestCount)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun throughARealClient_aRequestToAnotherServerIsStoppedAtTheSocket() {
        val pinned = MockWebServer()
        val other = MockWebServer()
        pinned.start()
        other.start()
        try {
            val client = guardedClient(pinned)
            try {
                client.newCall(request(url = other.url("/x").toString())).execute().close()
                fail("the other server must be refused")
            } catch (expected: IOException) {
                assertTrue(expected.message!!, expected.message!!.contains("unexpected destination host"))
                assertEquals("the request must not be sent to the other server", 0, other.requestCount)
            }
        } finally {
            pinned.shutdown()
            other.shutdown()
        }
    }

    @Test
    fun theRetrofitContractDeclaresOneEndpointAndItIsAGet() {
        val methods = GitHubReleasesApi::class.java.declaredMethods
        assertTrue(methods.isNotEmpty())

        methods.forEach { method ->
            val get = method.getAnnotation(GET::class.java)
            assertTrue("${method.name} must be a @GET", get != null)
            assertEquals(GitHubApiConstants.LATEST_RELEASE_PATH, get.value)
            listOf(POST::class.java, PUT::class.java, PATCH::class.java, DELETE::class.java, HTTP::class.java).forEach { marker ->
                assertFalse("${method.name} must not also be ${marker.simpleName}", method.isAnnotationPresent(marker))
            }
        }
    }

    @Test
    fun aRepositorySlugCannotCarryAPath_orAQuery() {
        listOf("Lionelsy", "zotero-reader-android", "a.b_c-d").forEach { assertTrue(it, isRepositorySlug(it)) }
        listOf("", "octo/reader", "octo?x=1", "octo#f", "..", ".", "...", "-_", "a b", "a\nb", "x".repeat(101)).forEach {
            assertFalse(it, isRepositorySlug(it))
        }
    }

    /** The client the factory builds, recreated here because the factory only hands out the API. */
    private fun guardedClient(pinned: MockWebServer): OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .addInterceptor(GitHubReadOnlyHeaderInterceptor("app/1.0"))
        .addNetworkInterceptor(
            GitHubHostPinInterceptor(expectedHost = pinned.hostName, expectedPort = pinned.port, requireHttps = false)
        )
        .build()
}
