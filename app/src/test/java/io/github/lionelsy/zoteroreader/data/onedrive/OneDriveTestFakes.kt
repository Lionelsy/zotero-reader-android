package io.github.lionelsy.zoteroreader.data.onedrive

import android.content.Intent
import android.net.Uri
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

internal class FakeOneDriveAuthService(
    private var tokenProvider: suspend () -> Result<String> = { Result.success("test-access-token") },
    private var forceRefreshProvider: (suspend () -> Result<String>)? = null
) : OneDriveAuthService {

    var forceRefreshCount: Int = 0
        private set

    private val _accountState = MutableStateFlow(
        OneDriveAccountInfo(
            isSignedIn = true,
            displayName = "Test Researcher",
            email = "researcher@example.com",
            expiresAtMillis = Long.MAX_VALUE
        )
    )
    override val accountState: StateFlow<OneDriveAccountInfo> = _accountState.asStateFlow()

    override fun buildAuthorizeIntent(clientId: String): Result<Intent> =
        Result.failure(UnsupportedOperationException("Not used in fake"))

    override suspend fun handleAuthCallback(redirectUri: Uri): Result<OneDriveAccountInfo> =
        Result.failure(UnsupportedOperationException("Not used in fake"))

    override suspend fun handlePastedCallbackUrl(raw: String): Result<OneDriveAccountInfo> =
        Result.failure(UnsupportedOperationException("Not used in fake"))

    override fun oauthCallbackRejection(redirectUri: Uri): OAuthCallbackRejection? = null

    override fun cancelPendingOAuthSession() = Unit

    override suspend fun getValidAccessToken(): Result<String> = tokenProvider()

    override suspend fun forceRefreshAccessToken(): Result<String> {
        forceRefreshCount++
        return forceRefreshProvider?.invoke() ?: tokenProvider()
    }

    override suspend fun signOut() {
        _accountState.value = OneDriveAccountInfo(isSignedIn = false)
    }

    /** Runs the restore write and, like the real manager, shows the session as signed in again. */
    override suspend fun <T> adoptRestoredSession(restore: () -> T): T {
        val restored = restore()
        _accountState.value = OneDriveAccountInfo(
            isSignedIn = true,
            displayName = "Test Researcher",
            email = "researcher@example.com",
            expiresAtMillis = Long.MAX_VALUE
        )
        return restored
    }
}

internal class FakeAttachmentCacheMetadataStore : AttachmentCacheMetadataStore {
    val attachments = ConcurrentHashMap<String, AttachmentEntity>()
    val refreshedItemKeys = mutableListOf<String>()
    var refreshAllCount: Int = 0
    val collectionTreeMap = mutableMapOf<String, List<String>>()
    val collectionPdfMap = mutableMapOf<String, List<AttachmentEntity>>()

    /** Number of full cached-row queries; each real LRU pass issues exactly one. */
    @Volatile
    var lruQueryCount: Int = 0
        private set

    fun putAttachment(attachment: AttachmentEntity) {
        attachments[attachment.key] = attachment
    }

    override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? =
        attachments[attachmentKey]

    override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> {
        lruQueryCount++
        return attachments.values
            .filter { !it.isDeleted && !it.localCachePath.isNullOrBlank() }
            .sortedWith(compareBy<AttachmentEntity> { it.lastOpenedAt }.thenBy { it.key })
    }

    override suspend fun updateAttachmentCache(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long
    ) {
        val current = attachments[attachmentKey] ?: AttachmentEntity(key = attachmentKey)
        attachments[attachmentKey] = current.copy(
            localCachePath = localCachePath,
            remoteETag = remoteETag,
            cachedSizeBytes = cachedSizeBytes,
            lastOpenedAt = if (lastOpenedAt > 0L) lastOpenedAt else current.lastOpenedAt
        )
    }

    override suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long) {
        val current = attachments[attachmentKey] ?: return
        attachments[attachmentKey] = current.copy(lastOpenedAt = lastOpenedAt)
    }

    override suspend fun clearAttachmentCache(attachmentKey: String) {
        val current = attachments[attachmentKey] ?: return
        attachments[attachmentKey] = current.copy(
            localCachePath = null,
            remoteETag = null,
            cachedSizeBytes = 0L
        )
    }

    override suspend fun updateAttachmentCacheIfIdentityMatches(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long,
        expectedVersion: Long,
        expectedFilename: String,
        expectedMd5: String?
    ): Int = synchronized(attachments) {
        val current = attachments[attachmentKey] ?: return@synchronized 0
        if (current.isDeleted) return@synchronized 0
        if (current.version != expectedVersion) return@synchronized 0
        if (current.filename != expectedFilename) return@synchronized 0
        if (normalizePublishMd5(current.md5) != normalizePublishMd5(expectedMd5)) return@synchronized 0
        attachments[attachmentKey] = current.copy(
            localCachePath = localCachePath,
            remoteETag = remoteETag,
            cachedSizeBytes = cachedSizeBytes,
            lastOpenedAt = if (lastOpenedAt > 0L) lastOpenedAt else current.lastOpenedAt
        )
        1
    }

    override suspend fun clearAttachmentCacheIfPathMatches(
        attachmentKey: String,
        expectedPath: String
    ): Int = synchronized(attachments) {
        val current = attachments[attachmentKey] ?: return@synchronized 0
        if (current.localCachePath != expectedPath) return@synchronized 0
        attachments[attachmentKey] = current.copy(
            localCachePath = null,
            remoteETag = null,
            cachedSizeBytes = 0L
        )
        1
    }

    override suspend fun clearAllAttachmentCaches() {
        attachments.keys.forEach { key ->
            attachments[key]?.let { att ->
                attachments[key] = att.copy(
                    localCachePath = null,
                    remoteETag = null,
                    cachedSizeBytes = 0L
                )
            }
        }
    }

    override suspend fun refreshItemAttachmentFlags(itemKey: String) {
        synchronized(refreshedItemKeys) {
            refreshedItemKeys.add(itemKey)
        }
    }

    override suspend fun refreshAllItemAttachmentFlags() {
        refreshAllCount++
    }

    override suspend fun getCollectionTreeKeys(rootCollectionKey: String): List<String> =
        collectionTreeMap[rootCollectionKey] ?: listOf(rootCollectionKey)

    override suspend fun getPdfAttachmentsInCollections(collectionKeys: List<String>): List<AttachmentEntity> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<AttachmentEntity>()
        for (colKey in collectionKeys) {
            for (att in collectionPdfMap[colKey].orEmpty()) {
                if (seen.add(att.key)) {
                    result.add(att)
                }
            }
        }
        return result
    }
}
