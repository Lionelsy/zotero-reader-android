package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Regression tests for orphan eviction against a concurrent commit.
 *
 * Baseline-compilable: only the existing [PdfCacheEvictor.evictWithOutcome] entry point and the
 * existing [AttachmentCacheMetadataStore] methods are used.
 */
class PdfCacheEvictionConcurrencyTest {
    private val strings = ResourceFileAppStrings()
    @get:Rule val tempFolder = TemporaryFolder()
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore

    @Before fun setUp() {
        PdfCacheEvictor.resetPostCommitCoalescingForTests()
        cacheDir = tempFolder.newFolder("pdf_cache")
        metadata = FakeAttachmentCacheMetadataStore()
    }

    private fun orphan(key: String, size: Int, mtime: Long): File {
        val file = File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf")
        file.writeBytes(ByteArray(size) { 0x25 })
        assertTrue("fixture mtime must stick", file.setLastModified(mtime))
        return file
    }

    private fun liveRow(key: String, file: File, lastOpenedAt: Long = 1L): AttachmentEntity =
        pdfAttachment(key).copy(
            localCachePath = file.absolutePath,
            cachedSizeBytes = file.length(),
            lastOpenedAt = lastOpenedAt
        )

    private fun evict(
        store: AttachmentCacheMetadataStore = metadata,
        limitBytes: Long,
        active: () -> Set<String> = { emptySet() }
    ): PdfCacheEvictor.EvictionOutcome = runBlocking {
        PdfCacheEvictor.evictWithOutcome(
            cacheRootDir = cacheDir,
            metadataStore = store,
            limitBytes = limitBytes,
            protectedAttachmentKey = null,
            activeAttachmentKeys = active
        )
    }

    @Test
    fun orphanCommittedAfterTheRowsSnapshotIsNotDeleted() {
        val committed = "COMMIT001"
        val idle = "IDLE00001"
        val fresh = orphan(committed, 100, 2_000_000L)
        val old = orphan(idle, 100, 1_000_000L)
        metadata.putAttachment(liveRow(idle, old, 5L))
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> {
                val rows = metadata.getCachedAttachmentsOrderByLru()
                if (metadata.lruQueryCount == 2) {
                    metadata.putAttachment(liveRow(committed, fresh, 9L))
                }
                return rows
            }
        }

        val outcome = evict(store, limitBytes = 150L)

        assertTrue("a committed orphan must survive", fresh.exists())
        assertEquals(fresh.absolutePath, metadata.attachments.getValue(committed).localCachePath)
        assertFalse(old.exists())
        assertEquals(1, outcome.evictedCount)
        assertEquals(setOf(idle), outcome.evictedKeys)
        assertTrue(outcome.clearedMissingKeys.isEmpty())
        assertTrue(outcome.clearedMissingKeys.none { it == committed })
    }

    @Test
    fun orphanCommittedBetweenEarlierOrphanDeletionAndItsOwnDeletionIsNotDeleted() {
        val staleKey = "STALE001"
        val lateKey = "LATE0001"
        val stale = orphan(staleKey, 50, 1_000_000L)
        val late = orphan(lateKey, 50, 2_000_000L)
        var lookups = 0
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                lookups++
                if (attachmentKey == lateKey && !stale.exists() &&
                    metadata.attachments[lateKey]?.localCachePath == null
                ) {
                    metadata.putAttachment(liveRow(lateKey, late, 9L))
                }
                return metadata.getAttachmentByKey(attachmentKey)
            }
        }

        val outcome = evict(store, limitBytes = 30L)

        assertFalse(stale.exists())
        assertTrue("an orphan committed after an earlier deletion must survive", late.exists())
        assertEquals(late.absolutePath, metadata.attachments.getValue(lateKey).localCachePath)
        assertEquals(1, outcome.evictedCount)
        assertTrue(outcome.evictedKeys.isEmpty())
        assertTrue(outcome.clearedMissingKeys.isEmpty())
        assertTrue("each deletion candidate must be rechecked per file", lookups >= 2)
    }

    @Test
    fun orphanIsNotDeletedWhenItsRowLookupFails() {
        val raceKey = "DBFAIL01"
        val race = orphan(raceKey, 100, 1_000_000L)
        var lookups = 0
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                lookups++
                if (attachmentKey == raceKey) throw IOException("simulated row read failure")
                return metadata.getAttachmentByKey(attachmentKey)
            }
        }

        val outcome = evict(store, limitBytes = 50L)

        assertTrue("a failed row lookup must keep the orphan", race.exists())
        assertEquals(0, outcome.evictedCount)
        assertTrue(outcome.evictedKeys.isEmpty())
        assertTrue(outcome.clearedMissingKeys.isEmpty())
        assertEquals(1, lookups)
    }

    @Test
    fun liveRowThatCannotBeCanonicalizedProtectsTheOrphan() {
        val loops = tempFolder.newFolder("loops")
        Files.createSymbolicLink(File(loops, "a").toPath(), File(loops, "b").toPath())
        Files.createSymbolicLink(File(loops, "b").toPath(), File(loops, "a").toPath())
        val raceKey = "LOOP0001"
        val race = orphan(raceKey, 100, 1_000_000L)
        // A child path under the looping link cannot be canonicalized (ELOOP); the bare loop
        // link itself is reported as a lexically resolved path by File.canonicalFile.
        val unresolvablePointer = File(File(loops, "a"), "Paper.pdf").absolutePath
        metadata.putAttachment(
            pdfAttachment(raceKey).copy(
                localCachePath = unresolvablePointer,
                isDeleted = false,
                lastOpenedAt = 3L
            )
        )

        val outcome = evict(limitBytes = 50L)

        assertTrue("a pointer that cannot be canonicalized must protect the orphan", race.exists())
        assertEquals(0, outcome.evictedCount)
        assertTrue(outcome.clearedMissingKeys.isEmpty())
    }

    @Test
    fun orphanReferencedThroughASymlinkAliasAfterTheSnapshotIsNotDeleted() {
        val raceKey = "ALIAS001"
        val race = orphan(raceKey, 100, 1_000_000L)
        val aliasDir = File(tempFolder.root, "alias_key")
        Files.createSymbolicLink(aliasDir.toPath(), File(cacheDir, raceKey).toPath())
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> {
                val rows = metadata.getCachedAttachmentsOrderByLru()
                if (metadata.lruQueryCount == 2) {
                    metadata.putAttachment(
                        pdfAttachment(raceKey).copy(
                            localCachePath = File(aliasDir, "Paper.pdf").absolutePath,
                            lastOpenedAt = 9L
                        )
                    )
                }
                return rows
            }
        }

        val outcome = evict(store, limitBytes = 50L)

        assertTrue("a symlink alias to the same file must still protect it", race.exists())
        assertEquals(
            race.canonicalPath,
            File(metadata.attachments.getValue(raceKey).localCachePath!!).canonicalPath
        )
        assertEquals(0, outcome.evictedCount)
    }

    @Test
    fun activeKeyRegisteringDuringTheRowLookupStillProtectsTheOrphan() {
        val lateKey = "LATE0001"
        val late = orphan(lateKey, 100, 1_000_000L)
        var active: Set<String> = emptySet()
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                if (attachmentKey == lateKey) active = setOf(lateKey)
                return metadata.getAttachmentByKey(attachmentKey)
            }
        }

        val outcome = evict(store, limitBytes = 50L, active = { active })

        assertEquals(setOf(lateKey), active)
        assertTrue("active keys must be refreshed after the row lookup", late.exists())
        assertEquals(0, outcome.evictedCount)
        assertTrue(outcome.clearedMissingKeys.isEmpty())
    }

    @Test
    fun postDeleteRowLookupFailureLeavesTheRowForSelfHealing() {
        val raceKey = "HEAL0001"
        val race = orphan(raceKey, 100, 1_000_000L)
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                if (attachmentKey == raceKey && !race.exists()) {
                    metadata.putAttachment(liveRow(raceKey, race, 9L))
                    throw IOException("simulated failure after delete")
                }
                return metadata.getAttachmentByKey(attachmentKey)
            }
        }

        val outcome = evict(store, limitBytes = 50L)

        assertFalse(race.exists())
        assertEquals(1, outcome.evictedCount)
        assertTrue(outcome.clearedMissingKeys.isEmpty())
        assertEquals(race.absolutePath, metadata.attachments.getValue(raceKey).localCachePath)
        assertTrue(outcome.evictedKeys.isEmpty())
    }

    @Test
    fun orphanWithActiveOperationKeyIsNotDeletedEvenWithoutAnyRow() {
        val activeKey = "ACTIVE001"
        val file = orphan(activeKey, 100, 1_000_000L)

        val outcome = evict(limitBytes = 50L, active = { setOf(activeKey) })

        assertTrue(file.exists())
        assertEquals(0, outcome.evictedCount)
        assertTrue(outcome.evictedKeys.isEmpty())
        assertTrue(outcome.clearedMissingKeys.isEmpty())
        assertEquals(2, metadata.lruQueryCount)
    }

    @Test
    fun orphanKeepsCommittedMeanwhileProtectionEvenIfItsRowChangedAgain() {
        val raceKey = "RACE0001"
        val race = orphan(raceKey, 100, 1_000_000L)
        var lruCalls = 0
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> {
                lruCalls++
                if (lruCalls == 2) {
                    metadata.putAttachment(liveRow(raceKey, race, 9L))
                    val snapshot = metadata.getCachedAttachmentsOrderByLru()
                    metadata.clearAttachmentCache(raceKey)
                    return snapshot
                }
                return metadata.getCachedAttachmentsOrderByLru()
            }
        }

        val outcome = evict(store, limitBytes = 50L)

        assertTrue(
            "committedMeanwhile must protect the orphan even after its row changes",
            race.exists()
        )
        assertEquals(100L, race.length())
        assertEquals(0, outcome.evictedCount)
        assertTrue(outcome.clearedMissingKeys.isEmpty())
        assertNull(metadata.attachments.getValue(raceKey).localCachePath)
    }

    @Test
    fun tombstonedDbRowForAnOrphanDoesNotProtectTheOrphanFile() {
        val deadKey = "DEAD0001"
        val dead = orphan(deadKey, 100, 1_000_000L)
        metadata.putAttachment(
            pdfAttachment(deadKey).copy(
                localCachePath = dead.absolutePath,
                isDeleted = true,
                lastOpenedAt = 3L
            )
        )

        val outcome = evict(limitBytes = 50L)

        assertFalse(dead.exists())
        assertEquals(1, outcome.evictedCount)
        assertTrue(outcome.evictedKeys.isEmpty())
        assertTrue(outcome.clearedMissingKeys.isEmpty())
        assertTrue(metadata.attachments.getValue(deadKey).isDeleted)
        assertEquals(dead.absolutePath, metadata.attachments.getValue(deadKey).localCachePath)
    }
}
