package io.github.lionelsy.zoteroreader.data.updates

import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckFailure
import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckResult
import io.github.lionelsy.zoteroreader.domain.AppUpdateService
import io.github.lionelsy.zoteroreader.domain.AppVersion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import java.io.IOException

/** The fields of a `releases/latest` document the check reads; everything else is ignored. */
internal data class LatestRelease(
    val tagName: String,
    val prerelease: Boolean,
    val draft: Boolean
)

private val releaseJson = Json { ignoreUnknownKeys = true }

/**
 * Reads `tag_name`, `prerelease` and `draft` out of a `releases/latest` document. Returns null
 * when the text is not a JSON object or has no non-blank string `tag_name`; unknown fields and
 * any length of release notes are fine.
 */
internal fun parseLatestRelease(text: String): LatestRelease? {
    val root = runCatching { releaseJson.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
    val tag = (root["tag_name"] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.takeIf { it.isNotBlank() }
        ?: return null
    fun flag(name: String): Boolean = (root[name] as? JsonPrimitive)?.booleanOrNull ?: false
    return LatestRelease(tagName = tag, prerelease = flag("prerelease"), draft = flag("draft"))
}

/**
 * [AppUpdateService] over the GitHub REST API: the newest stable release of one repository,
 * compared with the running [AppVersion].
 *
 * What it guarantees, and what `AppUpdateCheckerTest` pins:
 *  - one anonymous `GET` per call; no credential, no redirect followed (the client refuses to
 *    connect anywhere but its API host);
 *  - the response is read as data, never as instructions: the release page is assembled from the
 *    repository name and a tag that parsed as a version, and `html_url` from the document is
 *    not used;
 *  - every failure is classified into [AppUpdateCheckFailure] with a fixed `detail`; no text of
 *    the response or of an exception message reaches the UI;
 *  - `releases/latest` answers 404 for a repository without a release, which is reported as
 *    [AppUpdateCheckFailure.NO_RELEASE].
 */
class AppUpdateChecker(
    okHttpClient: OkHttpClient,
    private val owner: String = AppUpdateSource.OWNER,
    private val repo: String = AppUpdateSource.REPOSITORY,
    private val currentVersion: () -> String?,
    baseUrl: String = GitHubApiConstants.DEFAULT_BASE_URL,
    webBaseUrl: String = GitHubApiConstants.DEFAULT_WEB_BASE_URL,
    userAgent: String = DEFAULT_USER_AGENT
) : AppUpdateService {

    init {
        require(isRepositorySlug(owner)) { "owner is not a repository path segment" }
        require(isRepositorySlug(repo)) { "repo is not a repository path segment" }
    }

    private val api = GitHubApiClientFactory.create(okHttpClient, baseUrl, userAgent)
    private val webBase = normalizeWebBaseUrl(webBaseUrl)

    override val releasesPageUrl: String
        get() = "$webBase$owner/$repo/releases/"

    override suspend fun checkForUpdate(): AppUpdateCheckResult = withContext(Dispatchers.IO) {
        performCheck()
    }

    private suspend fun performCheck(): AppUpdateCheckResult {
        val running = AppVersion.parse(currentVersion())
            ?: return AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, "installed version")
        val response = try {
            api.getLatestRelease(owner, repo)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (offline: IOException) {
            return AppUpdateCheckResult.Failed(AppUpdateCheckFailure.OFFLINE, offline.javaClass.simpleName)
        }
        val status = "HTTP ${response.code()}"
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            return failedStatus(response.code(), response.headers()[GitHubApiConstants.HEADER_RATE_LIMIT_REMAINING])
                ?: AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, status)
        }
        val body = response.body()
            ?: return AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, status)
        val text = try {
            readBounded(body, GitHubApiConstants.MAX_RESPONSE_BYTES)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (offline: IOException) {
            return AppUpdateCheckResult.Failed(AppUpdateCheckFailure.OFFLINE, offline.javaClass.simpleName)
        }
        if (text == null) {
            return AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, "oversized document")
        }
        val release = parseLatestRelease(text)
            ?: return AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, status)
        if (release.prerelease || release.draft) {
            // `latest` excludes both; a document that says otherwise is not what this reads.
            return AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, "not a stable release")
        }
        val latest = AppVersion.parse(release.tagName)
            ?: return AppUpdateCheckResult.Failed(AppUpdateCheckFailure.UNEXPECTED, "unrecognised tag")
        return if (latest > running) {
            AppUpdateCheckResult.Available(latest, releasePageUrl(latest))
        } else {
            AppUpdateCheckResult.UpToDate(latest)
        }
    }

    /** The browser page of one release; the tag is rebuilt from the parsed version, not echoed. */
    internal fun releasePageUrl(version: AppVersion): String = "$webBase$owner/$repo/releases/tag/v$version"

    private fun failedStatus(code: Int, rateLimitRemaining: String?): AppUpdateCheckResult.Failed? {
        val detail = "HTTP $code"
        return when {
            code == 404 -> AppUpdateCheckResult.Failed(AppUpdateCheckFailure.NO_RELEASE, detail)
            code == 429 || (code == 403 && rateLimitRemaining == "0") ->
                AppUpdateCheckResult.Failed(AppUpdateCheckFailure.RATE_LIMITED, detail)
            code in 500..599 -> AppUpdateCheckResult.Failed(AppUpdateCheckFailure.SERVER_ERROR, detail)
            else -> null
        }
    }

    private fun readBounded(body: ResponseBody, maxBytes: Long): String? = body.use { stream ->
        val source = stream.source()
        source.request(maxBytes + 1)
        if (source.buffer.size > maxBytes) {
            return@use null
        }
        val charset = stream.contentType()?.charset() ?: Charsets.UTF_8
        source.buffer.readString(charset)
    }

    private fun normalizeWebBaseUrl(webBaseUrl: String): String {
        val parsed = webBaseUrl.trim().toHttpUrl()
        require(parsed.isHttps) { "the releases page must be served over HTTPS" }
        val text = parsed.toString()
        return if (text.endsWith("/")) text else "$text/"
    }

    companion object {
        const val DEFAULT_USER_AGENT = "ZoteroReader-Android"
    }
}
