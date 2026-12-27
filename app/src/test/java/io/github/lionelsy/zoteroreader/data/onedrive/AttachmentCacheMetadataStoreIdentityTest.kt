package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Identity-guarded conditional cache-pointer writes on the metadata-store facade:
 *  - the interface default implementation of `updateAttachmentCacheIfIdentityMatches`, exercised
 *    through [StubDefaultStore] which implements only the pre-existing abstract members;
 *  - the atomic in-memory overrides of `FakeAttachmentCacheMetadataStore` for
 *    `updateAttachmentCacheIfIdentityMatches` and `clearAttachmentCacheIfPathMatches`.
 */
class AttachmentCacheMetadataStoreIdentityTest {

    @Test
    fun defaultMethodReturnsOneAndWritesWhenRowMatchesIdentity() = runBlocking {
        val backing = FakeAttachmentCacheMetadataStore()
        backing.putAttachment(
            row(
                version = 2L,
                filename = "Paper.pdf",
                md5 = MD5,
                localCachePath = "/old/Paper.pdf",
                remoteETag = "\"old\"",
                cachedSizeBytes = 5L,
                lastOpenedAt = 1L
            )
        )
        val store = StubDefaultStore(backing)

        val result = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = KEY,
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )

        assertEquals(1, result)
        val updated = backing.getAttachmentByKey(KEY)!!
        assertEquals("/c/Paper.pdf", updated.localCachePath)
        assertEquals("\"e\"", updated.remoteETag)
        assertEquals(42L, updated.cachedSizeBytes)
        assertEquals(9L, updated.lastOpenedAt)
        assertEquals(2L, updated.version)
        assertEquals("Paper.pdf", updated.filename)
        assertEquals(MD5, updated.md5)
    }

    @Test
    fun defaultMethodReturnsZeroWithoutWritingWhenVersionFilenameOrMd5Differs() = runBlocking {
        val cases = listOf(
            IdentityMismatchCase("KEYVER01", expectedVersion = 3L, expectedFilename = "Paper.pdf", expectedMd5 = MD5),
            IdentityMismatchCase("KEYNAM01", expectedVersion = 2L, expectedFilename = "Renamed.pdf", expectedMd5 = MD5),
            IdentityMismatchCase("KEYMD501", expectedVersion = 2L, expectedFilename = "Paper.pdf", expectedMd5 = OTHER_MD5)
        )

        for (testCase in cases) {
            val seed = row(
                key = testCase.key,
                version = 2L,
                filename = "Paper.pdf",
                md5 = MD5,
                localCachePath = "/old/${testCase.key}.pdf",
                remoteETag = "\"old\"",
                cachedSizeBytes = 5L,
                lastOpenedAt = 100L
            )
            val backing = FakeAttachmentCacheMetadataStore()
            backing.putAttachment(seed)
            val store = StubDefaultStore(backing)

            val result = store.updateAttachmentCacheIfIdentityMatches(
                attachmentKey = testCase.key,
                localCachePath = "/new/${testCase.key}.pdf",
                remoteETag = "\"new\"",
                cachedSizeBytes = 42L,
                lastOpenedAt = 9L,
                expectedVersion = testCase.expectedVersion,
                expectedFilename = testCase.expectedFilename,
                expectedMd5 = testCase.expectedMd5
            )

            assertEquals("expected 0 for ${testCase.key}", 0, result)
            assertEquals("row must stay unchanged for ${testCase.key}", seed, backing.getAttachmentByKey(testCase.key))
        }
    }

    @Test
    fun defaultMethodNormalizesNullBlankAndCaseForMd5() = runBlocking {
        val cases = listOf(
            Md5Case("KNULL001", rowMd5 = null, expectedMd5 = "", expectedResult = 1),
            Md5Case("KUPPER01", rowMd5 = "ABCDEF", expectedMd5 = "abcdef", expectedResult = 1),
            Md5Case("KSPACE01", rowMd5 = "  ABCDEF ", expectedMd5 = "abcdef", expectedResult = 1),
            Md5Case("KABC0001", rowMd5 = "abc", expectedMd5 = "  ", expectedResult = 0)
        )

        for (testCase in cases) {
            val seed = row(
                key = testCase.key,
                version = 2L,
                filename = "Paper.pdf",
                md5 = testCase.rowMd5,
                localCachePath = "/old/${testCase.key}.pdf",
                remoteETag = "\"old\"",
                cachedSizeBytes = 5L,
                lastOpenedAt = 100L
            )
            val backing = FakeAttachmentCacheMetadataStore()
            backing.putAttachment(seed)
            val store = StubDefaultStore(backing)

            val result = store.updateAttachmentCacheIfIdentityMatches(
                attachmentKey = testCase.key,
                localCachePath = "/c/${testCase.key}.pdf",
                remoteETag = "\"new\"",
                cachedSizeBytes = 42L,
                lastOpenedAt = 9L,
                expectedVersion = 2L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = testCase.expectedMd5
            )

            assertEquals("unexpected result for ${testCase.key}", testCase.expectedResult, result)
            val stored = backing.getAttachmentByKey(testCase.key)!!
            if (testCase.expectedResult == 1) {
                assertEquals("/c/${testCase.key}.pdf", stored.localCachePath)
                assertEquals("\"new\"", stored.remoteETag)
                assertEquals(42L, stored.cachedSizeBytes)
                assertEquals(9L, stored.lastOpenedAt)
            } else {
                assertEquals(seed, stored)
            }
        }
    }

    @Test
    fun defaultMethodReturnsZeroForDeletedOrMissingRow() = runBlocking {
        val backing = FakeAttachmentCacheMetadataStore()
        val deletedSeed = row(
            key = "KDELETED",
            version = 2L,
            filename = "Paper.pdf",
            md5 = MD5,
            isDeleted = true,
            localCachePath = "/old/Deleted.pdf",
            remoteETag = "\"old\"",
            cachedSizeBytes = 5L,
            lastOpenedAt = 100L
        )
        backing.putAttachment(deletedSeed)
        val store = StubDefaultStore(backing)

        val deletedResult = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "KDELETED",
            localCachePath = "/new/Deleted.pdf",
            remoteETag = "\"new\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(0, deletedResult)
        assertEquals(deletedSeed, backing.getAttachmentByKey("KDELETED"))

        val sizeBefore = backing.attachments.size
        val missingResult = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "MISSING1",
            localCachePath = "/new/Missing.pdf",
            remoteETag = "\"new\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(0, missingResult)
        assertNull(backing.getAttachmentByKey("MISSING1"))
        assertNull(backing.attachments["MISSING1"])
        assertEquals(sizeBefore, backing.attachments.size)
    }

    @Test
    fun delegatingStoreInheritsDefaultConditionalUpdate() = runBlocking {
        val backing = FakeAttachmentCacheMetadataStore()
        val matchSeed = seededRow(key = "MATCH001")
        val mismatchSeed = seededRow(key = "MISMATCH")
        backing.putAttachment(matchSeed)
        backing.putAttachment(mismatchSeed)
        val store = StubDefaultStore(backing)

        val matched = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "MATCH001",
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(1, matched)
        val updatedMatch = backing.getAttachmentByKey("MATCH001")!!
        assertEquals("/c/Paper.pdf", updatedMatch.localCachePath)
        assertEquals("\"e\"", updatedMatch.remoteETag)
        assertEquals(42L, updatedMatch.cachedSizeBytes)
        assertEquals(9L, updatedMatch.lastOpenedAt)

        val mismatched = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "MISMATCH",
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 3L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(0, mismatched)
        assertEquals(mismatchSeed, backing.getAttachmentByKey("MISMATCH"))
    }

    @Test
    fun fakeStoreConditionalUpdateWritesOnlyOnExactIdentityMatch() = runBlocking {
        val store = FakeAttachmentCacheMetadataStore()
        val matchSeed = seededRow(key = "MATCH001")
        val versionSeed = seededRow(key = "VERSION1", version = 3L)
        val filenameSeed = seededRow(key = "FILENAME", filename = "Renamed.pdf")
        val md5Seed = seededRow(key = "MD5XXXX1", md5 = OTHER_MD5)
        val deletedSeed = seededRow(key = "DELETED1", isDeleted = true)
        store.putAttachment(matchSeed)
        store.putAttachment(versionSeed)
        store.putAttachment(filenameSeed)
        store.putAttachment(md5Seed)
        store.putAttachment(deletedSeed)

        val matched = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "MATCH001",
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(1, matched)
        val matchedRow = store.getAttachmentByKey("MATCH001")!!
        assertEquals("/c/Paper.pdf", matchedRow.localCachePath)
        assertEquals("\"e\"", matchedRow.remoteETag)
        assertEquals(42L, matchedRow.cachedSizeBytes)
        assertEquals(9L, matchedRow.lastOpenedAt)

        val versionMismatch = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "VERSION1",
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(0, versionMismatch)
        assertEquals(versionSeed, store.getAttachmentByKey("VERSION1"))

        val filenameMismatch = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "FILENAME",
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(0, filenameMismatch)
        assertEquals(filenameSeed, store.getAttachmentByKey("FILENAME"))

        val md5Mismatch = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "MD5XXXX1",
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(0, md5Mismatch)
        assertEquals(md5Seed, store.getAttachmentByKey("MD5XXXX1"))

        val deletedMismatch = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "DELETED1",
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(0, deletedMismatch)
        val storedDeleted = store.getAttachmentByKey("DELETED1")!!
        assertTrue(storedDeleted.isDeleted)
        assertEquals(deletedSeed, storedDeleted)
    }

    @Test
    fun fakeStoreConditionalUpdateDoesNotCreateMissingRow() = runBlocking {
        val store = FakeAttachmentCacheMetadataStore()

        val result = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "MISSING1",
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )

        assertEquals(0, result)
        assertNull(store.attachments["MISSING1"])
        assertNull(store.getAttachmentByKey("MISSING1"))
        assertTrue(store.attachments.isEmpty())
    }

    @Test
    fun fakeStoreNormalizesMd5ForTheCondition() = runBlocking {
        val store = FakeAttachmentCacheMetadataStore()
        val cases = listOf(
            Md5Case("KNULL001", rowMd5 = null, expectedMd5 = ""),
            Md5Case("KBLANK01", rowMd5 = "   ", expectedMd5 = ""),
            Md5Case("KUPPER01", rowMd5 = "ABCDEF", expectedMd5 = "abcdef"),
            Md5Case("KSPACE01", rowMd5 = "  ABCDEF ", expectedMd5 = "abcdef")
        )

        for (testCase in cases) {
            store.putAttachment(
                seededRow(
                    key = testCase.key,
                    md5 = testCase.rowMd5,
                    localCachePath = "/old/${testCase.key}.pdf",
                    remoteETag = "\"old\"",
                    cachedSizeBytes = 5L,
                    lastOpenedAt = 100L
                )
            )

            val result = store.updateAttachmentCacheIfIdentityMatches(
                attachmentKey = testCase.key,
                localCachePath = "/c/${testCase.key}.pdf",
                remoteETag = "\"new\"",
                cachedSizeBytes = 42L,
                lastOpenedAt = 9L,
                expectedVersion = 2L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = testCase.expectedMd5
            )

            assertEquals(
                "expected match for rowMd5='${testCase.rowMd5}' vs expectedMd5='${testCase.expectedMd5}'",
                1,
                result
            )
            val updated = store.getAttachmentByKey(testCase.key)!!
            assertEquals("/c/${testCase.key}.pdf", updated.localCachePath)
            assertEquals("\"new\"", updated.remoteETag)
            assertEquals(42L, updated.cachedSizeBytes)
            assertEquals(9L, updated.lastOpenedAt)
        }
    }

    @Test
    fun fakeStoreConditionalUpdateKeepsLastOpenedAtWhenZero() = runBlocking {
        val store = FakeAttachmentCacheMetadataStore()
        val seed = seededRow(key = KEY, lastOpenedAt = 500L)
        store.putAttachment(seed)

        val first = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = KEY,
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e1\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 0L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(1, first)
        val afterFirst = store.getAttachmentByKey(KEY)!!
        assertEquals(500L, afterFirst.lastOpenedAt)
        assertEquals("/c/Paper.pdf", afterFirst.localCachePath)
        assertEquals("\"e1\"", afterFirst.remoteETag)
        assertEquals(42L, afterFirst.cachedSizeBytes)

        val second = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = KEY,
            localCachePath = "/c/Paper2.pdf",
            remoteETag = "\"e2\"",
            cachedSizeBytes = 43L,
            lastOpenedAt = 700L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(1, second)
        val afterSecond = store.getAttachmentByKey(KEY)!!
        assertEquals(700L, afterSecond.lastOpenedAt)
        assertEquals("/c/Paper2.pdf", afterSecond.localCachePath)
    }

    @Test
    fun fakeStoreConditionalUpdateReturnsZeroForDeletedRow() = runBlocking {
        val store = FakeAttachmentCacheMetadataStore()
        val seed = seededRow(
            key = "DELETED1",
            isDeleted = true,
            localCachePath = "/c/Paper.pdf",
            remoteETag = "\"e\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 500L
        )
        store.putAttachment(seed)

        val result = store.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = "DELETED1",
            localCachePath = "/c/New.pdf",
            remoteETag = "\"new\"",
            cachedSizeBytes = 99L,
            lastOpenedAt = 9L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )

        assertEquals(0, result)
        val stored = store.getAttachmentByKey("DELETED1")!!
        assertTrue(stored.isDeleted)
        assertEquals(seed, stored)
        assertEquals("/c/Paper.pdf", stored.localCachePath)
        assertEquals(42L, stored.cachedSizeBytes)
    }

    @Test
    fun fakeStoreClearIfPathMatchesClearsOnlyWhenPathMatches() = runBlocking {
        val store = FakeAttachmentCacheMetadataStore()
        val matchSeed = namedCacheRow("MATCH001")
        val mismatchSeed = namedCacheRow("MISMATCH")
        store.putAttachment(matchSeed)
        store.putAttachment(mismatchSeed)

        val matched = store.clearAttachmentCacheIfPathMatches("MATCH001", "/c/Paper.pdf")
        assertEquals(1, matched)
        val cleared = store.getAttachmentByKey("MATCH001")!!
        assertNull(cleared.localCachePath)
        assertNull(cleared.remoteETag)
        assertEquals(0L, cleared.cachedSizeBytes)
        assertEquals(
            "only the three cache columns may be cleared",
            matchSeed.copy(localCachePath = null, remoteETag = null, cachedSizeBytes = 0L),
            cleared
        )
        assertEquals(500L, cleared.lastOpenedAt)

        val mismatched = store.clearAttachmentCacheIfPathMatches("MISMATCH", "/c/Other.pdf")
        assertEquals(0, mismatched)
        assertEquals(mismatchSeed, store.getAttachmentByKey("MISMATCH"))

        val sizeBefore = store.attachments.size
        val missing = store.clearAttachmentCacheIfPathMatches("MISSING1", "/c/Paper.pdf")
        assertEquals(0, missing)
        assertNull(store.attachments["MISSING1"])
        assertEquals(sizeBefore, store.attachments.size)
    }

    @Test
    fun fakeStoreClearIfPathMatchesIsAtomicAgainstConcurrentPointerMove() = runBlocking {
        val backing = FakeAttachmentCacheMetadataStore()
        val staleRow = row(
            key = KEY,
            version = 2L,
            filename = "Paper.pdf",
            md5 = MD5,
            localCachePath = "/c/A.pdf",
            remoteETag = "\"e-a\"",
            cachedSizeBytes = 42L,
            lastOpenedAt = 500L
        )
        backing.putAttachment(staleRow)
        val delegating = DelegatingStore(backing, staleRows = mapOf(KEY to staleRow))

        // A reader observed the old snapshot (pointer /c/A.pdf) before the pointer moved.
        val staleSnapshot = delegating.getAttachmentByKey(KEY)
        assertEquals(staleRow, staleSnapshot)
        assertEquals("/c/A.pdf", staleSnapshot?.localCachePath)
        assertEquals(1, delegating.getAttachmentByKeyCalls)

        // A concurrent writer conditionally moves the backing row to /c/B.pdf.
        val moved = backing.updateAttachmentCacheIfIdentityMatches(
            attachmentKey = KEY,
            localCachePath = "/c/B.pdf",
            remoteETag = "\"e-b\"",
            cachedSizeBytes = 43L,
            lastOpenedAt = 700L,
            expectedVersion = 2L,
            expectedFilename = "Paper.pdf",
            expectedMd5 = MD5
        )
        assertEquals(1, moved)
        val movedRow = backing.getAttachmentByKey(KEY)!!
        assertEquals("/c/B.pdf", movedRow.localCachePath)
        assertEquals("\"e-b\"", movedRow.remoteETag)
        assertEquals(43L, movedRow.cachedSizeBytes)
        assertEquals(700L, movedRow.lastOpenedAt)

        // The stale expected path must not clear the newer pointer. The atomic conditional clear
        // compares and clears inside the backing store without re-reading through the wrapper.
        val clearedThroughWrapper = delegating.clearAttachmentCacheIfPathMatches(KEY, "/c/A.pdf")
        assertEquals(0, clearedThroughWrapper)
        assertEquals(1, delegating.getAttachmentByKeyCalls)
        assertEquals(0, delegating.updateAttachmentCacheCalls)
        assertEquals(0, delegating.clearAttachmentCacheCalls)

        // Calling the backing store directly gives the same result with no row read either.
        val clearedDirectly = backing.clearAttachmentCacheIfPathMatches(KEY, "/c/A.pdf")
        assertEquals(0, clearedDirectly)
        assertEquals(1, delegating.getAttachmentByKeyCalls)

        val afterClear = backing.getAttachmentByKey(KEY)!!
        assertEquals("/c/B.pdf", afterClear.localCachePath)
        assertEquals("\"e-b\"", afterClear.remoteETag)
        assertEquals(43L, afterClear.cachedSizeBytes)
        assertEquals(700L, afterClear.lastOpenedAt)
        assertEquals(movedRow, afterClear)
        assertEquals(1, backing.attachments.size)
    }

    // -------------------------------------------------------------------------
    // Test-local fixtures
    // -------------------------------------------------------------------------

    private fun row(
        key: String = KEY,
        version: Long = 2L,
        filename: String = "Paper.pdf",
        md5: String? = MD5,
        isDeleted: Boolean = false,
        localCachePath: String? = null,
        remoteETag: String? = null,
        cachedSizeBytes: Long = 0L,
        lastOpenedAt: Long = 0L
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM0001",
        filename = filename,
        contentType = "application/pdf",
        md5 = md5,
        version = version,
        isDeleted = isDeleted,
        localCachePath = localCachePath,
        remoteETag = remoteETag,
        cachedSizeBytes = cachedSizeBytes,
        lastOpenedAt = lastOpenedAt
    )

    private fun seededRow(
        key: String = KEY,
        version: Long = 2L,
        filename: String = "Paper.pdf",
        md5: String? = MD5,
        isDeleted: Boolean = false,
        localCachePath: String = "/old/$key.pdf",
        remoteETag: String = "\"old\"",
        cachedSizeBytes: Long = 5L,
        lastOpenedAt: Long = 100L
    ): AttachmentEntity = row(
        key = key,
        version = version,
        filename = filename,
        md5 = md5,
        isDeleted = isDeleted,
        localCachePath = localCachePath,
        remoteETag = remoteETag,
        cachedSizeBytes = cachedSizeBytes,
        lastOpenedAt = lastOpenedAt
    )

    private fun namedCacheRow(key: String): AttachmentEntity = row(
        key = key,
        version = 2L,
        filename = "Paper.pdf",
        md5 = MD5,
        localCachePath = "/c/Paper.pdf",
        remoteETag = "\"e\"",
        cachedSizeBytes = 42L,
        lastOpenedAt = 500L
    )

    private data class IdentityMismatchCase(
        val key: String,
        val expectedVersion: Long,
        val expectedFilename: String,
        val expectedMd5: String
    )

    private data class Md5Case(
        val key: String,
        val rowMd5: String?,
        val expectedMd5: String?,
        val expectedResult: Int = 1
    )

    private companion object {
        const val KEY = "KEY00001"
        const val MD5 = "abcdef0123456789abcdef0123456789"
        const val OTHER_MD5 = "11111111111111111111111111111111"
    }

/**
 * Implements only the pre-existing abstract members of [AttachmentCacheMetadataStore] and
 * deliberately does NOT override `updateAttachmentCacheIfIdentityMatches`, so calls exercise the
 * interface default implementation. `clearAttachmentCacheIfPathMatches` explicitly forwards to the
 * backing store's atomic override instead of consuming the interface default.
 */
private class StubDefaultStore(
    private val backing: FakeAttachmentCacheMetadataStore
) : AttachmentCacheMetadataStore {

    override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? =
        backing.getAttachmentByKey(attachmentKey)

    override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> =
        backing.getCachedAttachmentsOrderByLru()

    override suspend fun updateAttachmentCache(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long
    ) {
        backing.updateAttachmentCache(attachmentKey, localCachePath, remoteETag, cachedSizeBytes, lastOpenedAt)
    }

    override suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long) {
        backing.updateAttachmentLastOpened(attachmentKey, lastOpenedAt)
    }

    override suspend fun clearAttachmentCache(attachmentKey: String) {
        backing.clearAttachmentCache(attachmentKey)
    }

    override suspend fun clearAttachmentCacheIfPathMatches(attachmentKey: String, expectedPath: String): Int =
        backing.clearAttachmentCacheIfPathMatches(attachmentKey, expectedPath)

    override suspend fun clearAllAttachmentCaches() {
        backing.clearAllAttachmentCaches()
    }

    override suspend fun refreshItemAttachmentFlags(itemKey: String) {
        backing.refreshItemAttachmentFlags(itemKey)
    }

    override suspend fun refreshAllItemAttachmentFlags() {
        backing.refreshAllItemAttachmentFlags()
    }

    override suspend fun getCollectionTreeKeys(rootCollectionKey: String): List<String> =
        backing.getCollectionTreeKeys(rootCollectionKey)

    override suspend fun getPdfAttachmentsInCollections(collectionKeys: List<String>): List<AttachmentEntity> =
        backing.getPdfAttachmentsInCollections(collectionKeys)
    }

/**
 * Test-local wrapper that forwards every store member explicitly to the backing store (including
 * both atomic conditional methods) while optionally serving stale snapshots from
 * [getAttachmentByKey] and counting calls for the deterministic race fixture.
 */
private class DelegatingStore(
    private val delegate: AttachmentCacheMetadataStore,
    private val staleRows: Map<String, AttachmentEntity> = emptyMap()
) : AttachmentCacheMetadataStore {

    var getAttachmentByKeyCalls: Int = 0
        private set
    var updateAttachmentCacheCalls: Int = 0
        private set
    var clearAttachmentCacheCalls: Int = 0
        private set

    override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
        getAttachmentByKeyCalls++
        return staleRows[attachmentKey] ?: delegate.getAttachmentByKey(attachmentKey)
    }

    override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> =
        delegate.getCachedAttachmentsOrderByLru()

    override suspend fun updateAttachmentCache(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long
    ) {
        updateAttachmentCacheCalls++
        delegate.updateAttachmentCache(attachmentKey, localCachePath, remoteETag, cachedSizeBytes, lastOpenedAt)
    }

    override suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long) {
        delegate.updateAttachmentLastOpened(attachmentKey, lastOpenedAt)
    }

    override suspend fun clearAttachmentCache(attachmentKey: String) {
        clearAttachmentCacheCalls++
        delegate.clearAttachmentCache(attachmentKey)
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
    ): Int = delegate.updateAttachmentCacheIfIdentityMatches(
        attachmentKey = attachmentKey,
        localCachePath = localCachePath,
        remoteETag = remoteETag,
        cachedSizeBytes = cachedSizeBytes,
        lastOpenedAt = lastOpenedAt,
        expectedVersion = expectedVersion,
        expectedFilename = expectedFilename,
        expectedMd5 = expectedMd5
    )

    override suspend fun clearAttachmentCacheIfPathMatches(attachmentKey: String, expectedPath: String): Int =
        delegate.clearAttachmentCacheIfPathMatches(attachmentKey, expectedPath)

    override suspend fun clearAllAttachmentCaches() {
        delegate.clearAllAttachmentCaches()
    }

    override suspend fun refreshItemAttachmentFlags(itemKey: String) {
        delegate.refreshItemAttachmentFlags(itemKey)
    }

    override suspend fun refreshAllItemAttachmentFlags() {
        delegate.refreshAllItemAttachmentFlags()
    }

    override suspend fun getCollectionTreeKeys(rootCollectionKey: String): List<String> =
        delegate.getCollectionTreeKeys(rootCollectionKey)

    override suspend fun getPdfAttachmentsInCollections(collectionKeys: List<String>): List<AttachmentEntity> =
        delegate.getPdfAttachmentsInCollections(collectionKeys)
    }
}
