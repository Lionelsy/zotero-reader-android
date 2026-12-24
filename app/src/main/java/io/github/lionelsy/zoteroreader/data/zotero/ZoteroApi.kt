package io.github.lionelsy.zoteroreader.data.zotero

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Streaming
import java.io.IOException

/**
 * Strictly read-only Zotero Web API v3 Retrofit contract.
 *
 * SECURITY INVARIANT:
 * - Only HTTP GET endpoints are declared here; POST/PUT/PATCH/DELETE are forbidden.
 * - Every request carries `Zotero-API-Version: 3` and `Zotero-API-Key`.
 * - `Zotero-API-Key` is redacted from any OkHttp logging interceptor and never logged.
 */
interface ZoteroApi {

    @Streaming
    @GET("keys/current")
    suspend fun getCurrentKey(
        @Header(ZoteroApiConstants.HEADER_API_KEY) apiKey: String
    ): Response<ResponseBody>

    @Streaming
    @GET("users/{uid}/collections")
    suspend fun getCollections(
        @Path("uid") userId: String,
        @Header(ZoteroApiConstants.HEADER_API_KEY) apiKey: String,
        @Query("since") since: Long,
        @Query("limit") limit: Int = ZoteroApiConstants.COLLECTION_PAGE_SIZE,
        @Query("start") start: Int = 0
    ): Response<ResponseBody>

    @Streaming
    @GET("users/{uid}/items")
    suspend fun getItemVersions(
        @Path("uid") userId: String,
        @Header(ZoteroApiConstants.HEADER_API_KEY) apiKey: String,
        @Query("since") since: Long,
        @Query("format") format: String = "versions",
        @Query("includeTrashed") includeTrashed: Int = 1
    ): Response<ResponseBody>

    @Streaming
    @GET("users/{uid}/items")
    suspend fun getItemsByKeys(
        @Path("uid") userId: String,
        @Header(ZoteroApiConstants.HEADER_API_KEY) apiKey: String,
        @Query(value = "itemKey", encoded = true) itemKeys: String,
        @Query("limit") limit: Int = ZoteroApiConstants.ITEM_KEY_BATCH_SIZE,
        @Query("includeTrashed") includeTrashed: Int = 1
    ): Response<ResponseBody>

    /**
     * Top-level items only. Used for a best-effort "papers first" pass on a large first sync;
     * child notes, attachments and annotations still arrive through the normal key batches.
     */
    @Streaming
    @GET("users/{uid}/items/top")
    suspend fun getTopItems(
        @Path("uid") userId: String,
        @Header(ZoteroApiConstants.HEADER_API_KEY) apiKey: String,
        @Query("since") since: Long,
        @Query("limit") limit: Int = 100,
        @Query("start") start: Int = 0,
        @Query("includeTrashed") includeTrashed: Int = 1
    ): Response<ResponseBody>

    @Streaming
    @GET("users/{uid}/deleted")
    suspend fun getDeleted(
        @Path("uid") userId: String,
        @Header(ZoteroApiConstants.HEADER_API_KEY) apiKey: String,
        @Query("since") since: Long
    ): Response<ResponseBody>
}

object ZoteroApiConstants {
    const val DEFAULT_BASE_URL = "https://api.zotero.org/"
    const val API_VERSION = "3"
    const val HEADER_API_VERSION = "Zotero-API-Version"
    const val HEADER_API_KEY = "Zotero-API-Key"
    const val HEADER_LAST_MODIFIED_VERSION = "Last-Modified-Version"
    const val HEADER_TOTAL_RESULTS = "Total-Results"
    const val HEADER_BACKOFF = "Backoff"
    const val HEADER_RETRY_AFTER = "Retry-After"
    const val COLLECTION_PAGE_SIZE = 100
    const val ITEM_KEY_BATCH_SIZE = 50
}

/**
 * Defense-in-depth OkHttp interceptor that:
 * 1. Enforces read-only HTTP GET semantics (blocks any mutating HTTP verb).
 * 2. Attaches `Zotero-API-Version: 3` and `Accept: application/json` to every call.
 * 3. Never logs request headers or API keys.
 */
internal class ZoteroReadOnlyHeaderInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val original = chain.request()
        if (!original.method.equals("GET", ignoreCase = true)) {
            throw IOException(
                "Zotero client is strictly read-only; blocked non-GET request: ${original.method}"
            )
        }
        val request = original.newBuilder()
            .header(ZoteroApiConstants.HEADER_API_VERSION, ZoteroApiConstants.API_VERSION)
            .header("Accept", "application/json")
            .build()
        return chain.proceed(request)
    }
}

/**
 * Caps non-2xx error bodies at [maxBytes] so a failing endpoint cannot stream an unbounded
 * error body into Retrofit's in-memory `errorBody` buffer.
 *
 * - Successful responses are returned untouched; bounded reads of success bodies belong to the
 *   caller.
 * - Responses whose `body` is null pass through unchanged. A real OkHttp 304 carries a non-null
 *   empty body and is therefore handled by the wrapper below, which preserves its status and
 *   headers and reads zero bytes.
 * - When the declared `Content-Length` exceeds [maxBytes], the original body is closed without
 *   reading and replaced with an empty body; the status code and every header (including
 *   `Backoff`, `Retry-After` and `Last-Modified-Version`) are preserved.
 * - Chunked or unknown-length bodies (and bodies that under-report their length) are wrapped in
 *   a [ForwardingSource] that returns EOF once [maxBytes] bytes have been delivered.
 */
internal class ZoteroErrorBodyLimitInterceptor(
    private val maxBytes: Long = ERROR_BODY_MAX_RESPONSE_BYTES
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val response = chain.proceed(chain.request())
        if (response.isSuccessful) return response
        val body = response.body ?: return response
        val bodyContentType = body.contentType()
        val declared = body.contentLength()
        if (declared > maxBytes) {
            body.close()
            return response.newBuilder()
                .body(ByteArray(0).toResponseBody(bodyContentType))
                .build()
        }
        val capped = object : ResponseBody() {
            override fun contentType(): MediaType? = bodyContentType
            override fun contentLength(): Long = if (declared >= 0L) declared else -1L
            override fun source(): BufferedSource {
                var read = 0L
                val upstream = body.source()
                val limited = object : ForwardingSource(upstream) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val remaining = maxBytes - read
                        if (remaining <= 0L) return -1L
                        val n = super.read(sink, minOf(byteCount, remaining))
                        if (n > 0L) read += n
                        return n
                    }
                }
                return limited.buffer()
            }
            override fun close() = body.close()
        }
        return response.newBuilder().body(capped).build()
    }
}

/**
 * Network-layer defense-in-depth interceptor that pins every outgoing Zotero API request
 * to the configured host/port (and HTTPS when configured with HTTPS) and re-verifies GET-only,
 * guaranteeing `Zotero-API-Key` is never transmitted to any unexpected destination.
 */
internal class ZoteroHostPinInterceptor(
    private val expectedHost: String,
    private val expectedPort: Int,
    private val requireHttps: Boolean
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val request = chain.request()
        if (!request.method.equals("GET", ignoreCase = true)) {
            throw IOException(
                "Zotero client is strictly read-only; blocked non-GET network request: ${request.method}"
            )
        }
        val url = request.url
        if (requireHttps && !url.isHttps) {
            throw IOException("Zotero request blocked: cleartext HTTP is forbidden for HTTPS endpoint")
        }
        if (!url.host.equals(expectedHost, ignoreCase = true) || url.port != expectedPort) {
            throw IOException("Zotero request blocked: unexpected destination host")
        }
        return chain.proceed(request)
    }
}

internal object ZoteroApiClientFactory {
    fun create(
        okHttpClient: OkHttpClient,
        baseUrl: String = ZoteroApiConstants.DEFAULT_BASE_URL
    ): ZoteroApi {
        redactSensitiveHeadersOnLoggers(okHttpClient)
        val normalizedBaseUrl = normalizeBaseUrl(baseUrl)
        val parsedBaseUrl = normalizedBaseUrl.toHttpUrl()
        val hardenedClient = okHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(ZoteroReadOnlyHeaderInterceptor())
            .addInterceptor(ZoteroErrorBodyLimitInterceptor())
            .addNetworkInterceptor(
                ZoteroHostPinInterceptor(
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
            .create(ZoteroApi::class.java)
    }

    fun normalizeBaseUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim()
        require(trimmed.isNotEmpty()) { "Zotero baseUrl must not be blank" }
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }

    private fun redactSensitiveHeadersOnLoggers(client: OkHttpClient) {
        val allInterceptors = client.interceptors + client.networkInterceptors
        for (interceptor in allInterceptors) {
            val redactMethod = runCatching {
                interceptor.javaClass.getMethod("redactHeader", String::class.java)
            }.getOrNull() ?: continue
            runCatching {
                redactMethod.invoke(interceptor, ZoteroApiConstants.HEADER_API_KEY)
                redactMethod.invoke(interceptor, "Authorization")
            }
        }
    }
}

internal fun <T> Response<T>.lastModifiedVersion(): Long? =
    headers()[ZoteroApiConstants.HEADER_LAST_MODIFIED_VERSION]?.trim()?.toLongOrNull()

internal fun <T> Response<T>.totalResults(): Int? =
    headers()[ZoteroApiConstants.HEADER_TOTAL_RESULTS]?.trim()?.toIntOrNull()

internal fun <T> Response<T>.retryAfterSeconds(): Long? =
    headers()[ZoteroApiConstants.HEADER_RETRY_AFTER]?.trim()?.toLongOrNull()

internal fun <T> Response<T>.backoffSeconds(): Long? =
    headers()[ZoteroApiConstants.HEADER_BACKOFF]?.trim()?.toLongOrNull()
