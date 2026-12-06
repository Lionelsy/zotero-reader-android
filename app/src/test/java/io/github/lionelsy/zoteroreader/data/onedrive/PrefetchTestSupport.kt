package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Shared builders for the prefetch regression tests (quality backlog onedrive-1 / onedrive-2).
 *
 * Those defects live in the production resolve/commit path (the `lastOpenedAt` stamp a commit
 * writes, the post-commit LRU pass it triggers), which a fake `OneDriveFileService` cannot
 * reproduce. The tests therefore run the real [OneDriveFileManager] against a MockWebServer.
 */
internal const val PREFETCH_TEST_PDF_BYTES = 100

internal fun pdfAttachment(key: String, filename: String = "Paper.pdf"): AttachmentEntity =
    AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        filename = filename,
        contentType = "application/pdf"
    )

internal fun newGraphFileManager(
    cacheDir: File,
    metadata: FakeAttachmentCacheMetadataStore,
    prefs: AppPreferences,
    authService: OneDriveAuthService,
    server: MockWebServer,
    strings: ResourceFileAppStrings
): OneDriveFileManager = OneDriveFileManager(
    cacheRootDir = cacheDir,
    metadataStore = metadata,
    prefs = prefs,
    authService = authService,
    okHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build(),
    graphBaseUrl = server.url("/").toString(),
    strings = strings
)

/** Queues the Graph lookup and the pre-signed download answer for one [PREFETCH_TEST_PDF_BYTES] PDF. */
internal fun MockWebServer.enqueuePdfDownload(index: Int) {
    val path = "/download/prefetch-$index"
    enqueue(
        MockResponse().setResponseCode(200).setBody(
            """
            {
              "id": "drive-item-$index",
              "name": "Paper.pdf",
              "size": $PREFETCH_TEST_PDF_BYTES,
              "eTag": "\"etag-$index\"",
              "@microsoft.graph.downloadUrl": "${url(path)}"
            }
            """.trimIndent()
        )
    )
    enqueue(
        MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(PREFETCH_TEST_PDF_BYTES) { index.toByte() }))
    )
}

/**
 * Seeds an app-private cache copy exactly as an earlier reader open leaves it: the file is on
 * disk, the row points at it, and [openedAt] is the read the user really made.
 */
internal suspend fun FakeAttachmentCacheMetadataStore.seedCachedCopy(
    cacheDir: File,
    key: String,
    openedAt: Long,
    bytes: Int = PREFETCH_TEST_PDF_BYTES,
    filename: String = "Paper.pdf"
): File {
    val file = File(File(cacheDir, key).apply { mkdirs() }, filename).apply {
        writeBytes(ByteArray(bytes) { 0x25 })
    }
    putAttachment(
        AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_$key",
            filename = filename,
            contentType = "application/pdf",
            localCachePath = file.absolutePath,
            remoteETag = "\"etag-seed-$key\"",
            cachedSizeBytes = bytes.toLong(),
            lastOpenedAt = openedAt
        )
    )
    return file
}
