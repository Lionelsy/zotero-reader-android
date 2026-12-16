package io.github.lionelsy.zoteroreader.data.updates

import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckFailure
import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckResult
import io.github.lionelsy.zoteroreader.domain.AppVersion
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * [AppUpdateChecker] against a local server standing in for `api.github.com`.
 *
 * The repository is whoever controls the GitHub releases, so what comes back is treated as
 * data: the tag has to parse as a version before it is compared or put into a URL, `html_url` is
 * never used, a document that is not a stable release is refused, and no failure repeats text
 * from the response. The request side is pinned too: one anonymous GET per check, no redirect
 * followed, nothing posted.
 */
class AppUpdateCheckerTest {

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

    private fun plainClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    private fun checker(
        running: String = "1.0.1",
        client: OkHttpClient = plainClient(),
        owner: String = "octo",
        repo: String = "reader"
    ) = AppUpdateChecker(
        okHttpClient = client,
        owner = owner,
        repo = repo,
        currentVersion = { running },
        baseUrl = server.url("/").toString(),
        webBaseUrl = WEB
    )

    private fun check(checker: AppUpdateChecker): AppUpdateCheckResult = runBlocking {
        checker.checkForUpdate()
    }

    private fun release(tag: String, extra: String = "", status: Int = 200): MockResponse = MockResponse()
        .setResponseCode(status)
        .setHeader("Content-Type", "application/json; charset=utf-8")
        .setBody("""{"tag_name": "$tag"$extra}""")

    private fun failed(result: AppUpdateCheckResult): AppUpdateCheckResult.Failed = when (result) {
        is AppUpdateCheckResult.Failed -> result
        else -> throw AssertionError("expected a failure, got $result")
    }

    @Test
    fun aNewerStableReleaseIsReported_andThePageIsBuiltHereNotTakenFromTheDocument() {
        server.enqueue(
            release(
                tag = "v1.0.2",
                extra = """, "html_url": "https://evil.example/pretend/this/is/the/release",
                    "prerelease": false, "draft": false, "body": "notes with a link https://evil.example/apk""""
            )
        )

        val result = check(checker())

        assertEquals(
            AppUpdateCheckResult.Available(AppVersion(1, 0, 2), WEB + "octo/reader/releases/tag/v1.0.2"),
            result
        )
        assertEquals(WEB + "octo/reader/releases/", checker().releasesPageUrl)
    }

    @Test
    fun theSameOrAnOlderReleaseMeansThereIsNothingToInstall() {
        server.enqueue(release("v1.0.1"))
        assertEquals(AppUpdateCheckResult.UpToDate(AppVersion(1, 0, 1)), check(checker()))
        server.enqueue(release("v1.0.0"))
        assertEquals(AppUpdateCheckResult.UpToDate(AppVersion(1, 0, 0)), check(checker()))
    }

    @Test
    fun aPreReleaseBuildIsOnlyOfferedAStableReleaseThatIsNewer() {
        // Someone installed 1.0.2-rc.1 by hand: the stable 1.0.1 release is not an update for it.
        server.enqueue(release("v1.0.1"))
        assertEquals(AppUpdateCheckResult.UpToDate(AppVersion(1, 0, 1)), check(checker(running = "1.0.2-rc.1")))
        // The stable 1.0.2 that the release candidate led to is.
        server.enqueue(release("v1.0.2"))
        val result = check(checker(running = "1.0.2-rc.1"))
        assertEquals((result as AppUpdateCheckResult.Available).version, AppVersion(1, 0, 2))
    }

    @Test
    fun aRepositoryWithoutAReleaseAnswers404_andIsReportedAsSuch() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message": "Not Found"}"""))
        assertEquals(AppUpdateCheckResult.Failed(AppUpdateCheckFailure.NO_RELEASE, "HTTP 404"), check(checker()))
    }

    @Test
    fun rateLimitingIsToldApartFromOtherRefusals() {
        server.enqueue(MockResponse().setResponseCode(403).setHeader("X-RateLimit-Remaining", "0"))
        assertEquals(AppUpdateCheckResult.Failed(AppUpdateCheckFailure.RATE_LIMITED, "HTTP 403"), check(checker()))
        server.enqueue(MockResponse().setResponseCode(429))
        assertEquals(AppUpdateCheckResult.Failed(AppUpdateCheckFailure.RATE_LIMITED, "HTTP 429"), check(checker()))
        server.enqueue(MockResponse().setResponseCode(403).setHeader("X-RateLimit-Remaining", "52"))
        assertEquals(AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, "HTTP 403"), check(checker()))
    }

    @Test
    fun serverErrorsAreReportedAsGitHubBeingUnavailable() {
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(AppUpdateCheckResult.Failed(AppUpdateCheckFailure.SERVER_ERROR, "HTTP 500"), check(checker()))
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(AppUpdateCheckResult.Failed(AppUpdateCheckFailure.SERVER_ERROR, "HTTP 503"), check(checker()))
    }

    @Test
    fun aRedirectIsAnsweredNotFollowed() {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", server.url("/somewhere/else").toString())
        )
        assertEquals(AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, "HTTP 302"), check(checker()))
        assertEquals("the redirected request must never be made", 1, server.requestCount)
    }

    @Test
    fun anUnreachableGitHubIsOffline_withOnlyTheExceptionClassAsDetail() {
        val closed = MockWebServer()
        closed.start()
        val deadBaseUrl = closed.url("/").toString()
        closed.shutdown()

        val result = failed(
            check(
                AppUpdateChecker(
                    okHttpClient = plainClient(),
                    owner = "octo",
                    repo = "reader",
                    currentVersion = { "1.0.1" },
                    baseUrl = deadBaseUrl,
                    webBaseUrl = WEB
                )
            )
        )

        assertEquals(AppUpdateCheckFailure.OFFLINE, result.reason)
        assertTrue("a class name, nothing more: [${result.detail}]", Regex("^[A-Za-z]+(Exception|Error)$").matches(result.detail))
        assertFalse(result.detail.contains("localhost"))
        assertFalse(result.detail.contains("127.0.0.1"))
    }

    @Test
    fun aDocumentThatIsNotAUsableStableReleaseIsRefusedWithoutEchoingIt() {
        val oversized = """{"tag_name": "v1.0.2", "body": "${"x".repeat(GitHubApiConstants.MAX_RESPONSE_BYTES.toInt())}"}"""
        val cases = listOf(
            "not json at all <b>sign in</b>" to "HTTP 200",
            """{"message": "Not Found", "documentation_url": "https://docs.github.com/rest"}""" to "HTTP 200",
            """{"tag_name": "v1.0"}""" to "unrecognised tag",
            """{"tag_name": "nightly"}""" to "unrecognised tag",
            """{"tag_name": "v1.0.2-rc.1", "prerelease": true}""" to "not a stable release",
            """{"tag_name": "v1.0.2", "draft": true}""" to "not a stable release",
            oversized to "oversized document"
        )
        cases.forEach { (body, detail) ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            val result = failed(check(checker()))
            assertEquals("for [$body]", AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, detail), result)
        }
    }

    @Test
    fun anOversizedStreamingBodyIsRefusedWithoutReadingItIntoMemory() {
        val counting = CountingBodyInterceptor()
        val client = plainClient().newBuilder()
            .addInterceptor(counting)
            .build()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setChunkedBody(Buffer().write(ByteArray(5 * 1024 * 1024)), 16 * 1024)
        )

        val result = failed(check(checker(client = client)))

        assertEquals(
            AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, "oversized document"),
            result
        )
        val limit = GitHubApiConstants.MAX_RESPONSE_BYTES
        assertTrue(
            "read ${counting.bytesRead} bytes, expected at most ${limit + 8192}",
            counting.bytesRead <= limit + 8192
        )
        assertTrue(
            "the limit must be enforced while reading the stream: ${counting.bytesRead}",
            counting.bytesRead > limit
        )
        assertTrue("the oversized body must be closed", counting.bodyClosed)
    }

    @Test
    fun anOversizedCheckReadsTheBodyOffTheCallersThread() {
        val counting = CountingBodyInterceptor()
        val client = plainClient().newBuilder()
            .addInterceptor(counting)
            .build()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setChunkedBody(Buffer().write(ByteArray(5 * 1024 * 1024)), 16 * 1024)
        )
        val callerThread = Thread.currentThread().name

        val result = failed(check(checker(client = client)))

        assertEquals(
            AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, "oversized document"),
            result
        )
        assertTrue("expected the body to be read at least once", counting.bytesRead > 0)
        assertTrue(
            "the body was read on the caller thread [$callerThread]",
            counting.firstReadThread != null && counting.firstReadThread != callerThread
        )
    }

    @Test
    fun aDocumentOfExactlyTheLimitIsAccepted_oneByteMoreIsRefused() {
        val limit = GitHubApiConstants.MAX_RESPONSE_BYTES.toInt()
        val before = """{"tag_name": "v1.0.2", "body": """ + "\""
        val after = "\"}"
        val padding = limit - before.length - after.length
        val exact = before + "x".repeat(padding) + after
        val overByOne = before + "x".repeat(padding + 1) + after
        assertEquals(limit, exact.length)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(exact)
        )
        assertEquals(
            AppUpdateCheckResult.Available(AppVersion(1, 0, 2), WEB + "octo/reader/releases/tag/v1.0.2"),
            check(checker())
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(overByOne)
        )
        assertEquals(
            AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, "oversized document"),
            check(checker())
        )
    }

    @Test
    fun aStreamThatBreaksOffMidBodyIsReportedAsOffline_withOnlyTheExceptionClassAsDetail() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(Buffer().write(ByteArray(64 * 1024)))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )

        val result = failed(check(checker()))

        assertEquals(AppUpdateCheckFailure.OFFLINE, result.reason)
        assertTrue(
            "a class name, nothing more: [${result.detail}]",
            Regex("^[A-Za-z]+(Exception|Error)$").matches(result.detail)
        )
        assertFalse(result.detail.contains("localhost"))
        assertFalse(result.detail.contains("127.0.0.1"))
        assertFalse(result.detail.contains("tag_name"))
    }

    @Test
    fun anInstalledVersionThatDoesNotParseFailsBeforeAnyRequestIsMade() {
        val result = failed(check(checker(running = "banana")))
        assertEquals(AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, "installed version"), result)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun theRequestIsOneAnonymousGET_thatCarriesOnlyWhatGitHubAsksFor() {
        // The shared base client of the app gains an auth header one day; this client must not send it.
        val clientWithCredentials = plainClient().newBuilder()
            .addInterceptor(
                Interceptor { chain ->
                    chain.proceed(
                        chain.request().newBuilder()
                            .header("Authorization", "Bearer secret-token")
                            .header("Cookie", "session=secret-session")
                            .header("User-Agent", "something-else/9")
                            .build()
                    )
                }
            )
            .build()
        server.enqueue(release("v1.0.2"))

        check(checker(client = clientWithCredentials))

        assertEquals(1, server.requestCount)
        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("path", "/repos/octo/reader/releases/latest", recorded.path)
        assertEquals(GitHubApiConstants.ACCEPT, recorded.getHeader("Accept"))
        assertEquals(GitHubApiConstants.API_VERSION, recorded.getHeader(GitHubApiConstants.HEADER_API_VERSION))
        assertEquals(AppUpdateChecker.DEFAULT_USER_AGENT, recorded.getHeader("User-Agent"))
        assertNull("no credential may leave with this request", recorded.getHeader("Authorization"))
        assertNull("no cookie may leave with this request", recorded.getHeader("Cookie"))
        assertEquals("a GET carries no body", 0L, recorded.body.size)
        assertTrue(recorded.getHeader("Host")!!.startsWith(server.hostName))
    }

    @Test
    fun everyCheckCostsExactlyOneRequest() {
        repeat(3) { server.enqueue(release("v1.0.1")) }
        val checker = checker()
        repeat(3) { check(checker) }
        assertEquals("no retry, no second lookup", 3, server.requestCount)
    }

    @Test
    fun ownerAndRepositoryAreCheckedBeforeTheyCanBecomeAPath() {
        listOf("octo/reader", "octo?x=1", "..", "", "a b", "octo#frag").forEach { bad ->
            try {
                checker(owner = bad)
                fail("[$bad] must be refused")
            } catch (expected: IllegalArgumentException) {
                // the name never reaches a URL
            }
        }
    }

    @Test
    fun theReleasesPageRefusesToBeServedOverPlainHTTP() {
        try {
            AppUpdateChecker(
                okHttpClient = plainClient(),
                owner = "octo",
                repo = "reader",
                currentVersion = { "1.0.1" },
                baseUrl = server.url("/").toString(),
                webBaseUrl = "http://github.example/"
            )
            fail("an http releases page must be refused")
        } catch (expected: IllegalArgumentException) {
            // fine
        }
    }

    private companion object {
        const val WEB = "https://github.example/"
    }
}
