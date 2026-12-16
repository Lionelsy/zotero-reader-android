package io.github.lionelsy.zoteroreader.data.updates

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Streaming

/**
 * Strictly read-only GitHub REST contract for the manual update check: only an explicit tap
 * starts a check, and the response is used only to report whether a newer release exists.
 *
 * SECURITY INVARIANT:
 * - The only endpoint is `GET /repos/{owner}/{repo}/releases/latest`; no other verb is declared.
 * - No credential is ever attached: the call is anonymous, and the client removes any
 *   `Authorization` or `Cookie` header it may have inherited.
 * - Redirects are not followed (see [GitHubApiClientFactory]), so the request can never be
 *   replayed against another host.
 * - The successful response body is handed over as a live stream (`@Streaming`); the caller
 *   must read it with a byte limit and close it on every path.
 */
interface GitHubReleasesApi {

    @Streaming
    @GET(GitHubApiConstants.LATEST_RELEASE_PATH)
    suspend fun getLatestRelease(
        @Path("owner") owner: String,
        @Path("repo") repo: String
    ): Response<ResponseBody>
}

object GitHubApiConstants {
    const val DEFAULT_BASE_URL = "https://api.github.com/"
    /** Web front end of GitHub; the release page a browser opens lives under this prefix. */
    const val DEFAULT_WEB_BASE_URL = "https://github.com/"
    const val LATEST_RELEASE_PATH = "repos/{owner}/{repo}/releases/latest"
    const val HEADER_API_VERSION = "X-GitHub-Api-Version"
    const val API_VERSION = "2022-11-28"
    const val ACCEPT = "application/vnd.github+json"
    const val HEADER_RATE_LIMIT_REMAINING = "X-RateLimit-Remaining"
    /** Longest release document that is read; `latest` is a few KB, body text included. */
    const val MAX_RESPONSE_BYTES = 256L * 1024L
}

/**
 * The repository this build checks against. Kept in one place so the API path and the web page
 * cannot disagree.
 */
object AppUpdateSource {
    const val OWNER = "Lionelsy"
    const val REPOSITORY = "zotero-reader-android"
}

/**
 * Defense-in-depth application interceptor:
 * 1. Refuses every HTTP verb but GET before the request leaves the process.
 * 2. Sends the headers GitHub asks for (`Accept`, API version) and a `User-Agent` naming the app.
 * 3. Strips `Authorization` and `Cookie`: this client must stay anonymous whatever the shared
 *    base client grows later.
 * 4. Logs nothing.
 */
internal class GitHubReadOnlyHeaderInterceptor(
    private val userAgent: String
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val original = chain.request()
        if (!original.method.equals("GET", ignoreCase = true)) {
            throw java.io.IOException(
                "GitHub client is strictly read-only; blocked non-GET request: ${original.method}"
            )
        }
        val request = original.newBuilder()
            .header("Accept", GitHubApiConstants.ACCEPT)
            .header(GitHubApiConstants.HEADER_API_VERSION, GitHubApiConstants.API_VERSION)
            .header("User-Agent", userAgent)
            .removeHeader("Authorization")
            .removeHeader("Cookie")
            .build()
        return chain.proceed(request)
    }
}

/**
 * Network-layer defense-in-depth interceptor: pins the request to the configured host and port
 * (and HTTPS when the base URL is HTTPS) and verifies GET once more at the socket.
 */
internal class GitHubHostPinInterceptor(
    private val expectedHost: String,
    private val expectedPort: Int,
    private val requireHttps: Boolean
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val request = chain.request()
        if (!request.method.equals("GET", ignoreCase = true)) {
            throw java.io.IOException(
                "GitHub client is strictly read-only; blocked non-GET network request: ${request.method}"
            )
        }
        val url = request.url
        if (requireHttps && !url.isHttps) {
            throw java.io.IOException("GitHub request blocked: cleartext HTTP is forbidden for HTTPS endpoint")
        }
        if (!url.host.equals(expectedHost, ignoreCase = true) || url.port != expectedPort) {
            throw java.io.IOException("GitHub request blocked: unexpected destination host")
        }
        return chain.proceed(request)
    }
}

internal object GitHubApiClientFactory {
    fun create(
        okHttpClient: OkHttpClient,
        baseUrl: String = GitHubApiConstants.DEFAULT_BASE_URL,
        userAgent: String
    ): GitHubReleasesApi {
        val normalizedBaseUrl = normalizeBaseUrl(baseUrl)
        val parsedBaseUrl = normalizedBaseUrl.toHttpUrl()
        val hardenedClient = okHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(GitHubReadOnlyHeaderInterceptor(userAgent))
            .addNetworkInterceptor(
                GitHubHostPinInterceptor(
                    expectedHost = parsedBaseUrl.host,
                    expectedPort = parsedBaseUrl.port,
                    requireHttps = parsedBaseUrl.isHttps
                )
            )
            .build()

        return Retrofit.Builder()
            .baseUrl(normalizedBaseUrl)
            .client(hardenedClient)
            .build()
            .create(GitHubReleasesApi::class.java)
    }

    fun normalizeBaseUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim()
        require(trimmed.isNotEmpty()) { "GitHub baseUrl must not be blank" }
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }
}

/**
 * A GitHub owner or repository name as it may appear in a path segment: letters, digits, dot,
 * underscore and hyphen only, and at least one letter or digit. A path parameter is not a trust
 * boundary in Retrofit (a `/` would cut the path, and `..` would be resolved away by the URL
 * builder), so the two names are checked before they are ever put into a URL.
 */
internal fun isRepositorySlug(text: String): Boolean = SLUG.matches(text)

private val SLUG = Regex("^(?=.*[A-Za-z0-9])[A-Za-z0-9._-]{1,100}$")
