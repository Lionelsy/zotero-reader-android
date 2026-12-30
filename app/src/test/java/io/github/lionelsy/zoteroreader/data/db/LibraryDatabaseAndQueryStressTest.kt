package io.github.lionelsy.zoteroreader.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteQuery
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

/**
 * Notes paging strategy used by the in-memory DAO fakes: the primary OFFSET window or the
 * fallback rowid keyset cursor. Both modes return the same ordered rows on the same fixture.
 */
internal enum class NotesPagingMode {
    PRIMARY_OFFSET,
    KEYSET
}

/**
 * Pure-JVM stress and safety tests for the Room data layer:
 * - FTS4 special-character sanitization (`#世界模型`, symbols, reserved operators, giant pastes)
 * - Cycle-safe collection traversal and parent-cycle breaking
 * - CursorWindow-safe chunked note loading (`loadNoteSafely`) for >2 MB legacy HTML notes
 * - 999 SQLite bind-parameter chunking (`observeItemsByCollections`, `getPdfAttachmentsInCollections`, etc.)
 * - 2,500-item + >2 MB note FTS index rebuild without loading `htmlContent`
 * - Merged sidebar count / list-metadata projections and incremental FTS maintenance (v3)
 * - Non-destructive `AppDatabase.MIGRATION_1_2`, `MIGRATION_2_3`, `MIGRATION_3_4` and `MIGRATION_4_5` contracts
 */
class LibraryDatabaseAndQueryStressTest {

    private val strings = ResourceFileAppStrings()

    // -------------------------------------------------------------------------
    // FTS4 & LIKE Sanitization Tests
    // -------------------------------------------------------------------------

    @Test
    fun buildFtsMatchQuery_sanitizesCjkHashtagsAndSpecialCharacters() {
        assertEquals("世界模型*", LibraryQueryHelpers.buildFtsMatchQuery("#世界模型"))
        assertEquals("世界模型* 强化学习*", LibraryQueryHelpers.buildFtsMatchQuery("#世界模型 / 强化学习!"))

        val messy = """#世界模型 C++ (transformer) "exact" title:foo* a^b-c_d"""
        val fts = LibraryQueryHelpers.buildFtsMatchQuery(messy)
        // Token "c" is intentionally deduplicated case-insensitively against earlier "C" from "C++".
        assertEquals("世界模型* C* transformer* exact* title* foo* a* b* d*", fts)
        assertFalse(fts.contains('#'))
        assertFalse(fts.contains('"'))
        assertFalse(fts.contains(':'))
        assertFalse(fts.contains('('))
        assertFalse(fts.contains(')'))
        assertFalse(fts.contains('^'))
        assertFalse(fts.contains('_'))

        // Symbol-only or empty queries must return empty string rather than malformed MATCH syntax.
        assertEquals("", LibraryQueryHelpers.buildFtsMatchQuery(""))
        assertEquals("", LibraryQueryHelpers.buildFtsMatchQuery("   "))
        assertEquals("", LibraryQueryHelpers.buildFtsMatchQuery("### *** () \"\" ___ ---"))
    }

    @Test
    fun buildFtsMatchQuery_neutralizesBooleanOperatorsAndBoundsGiantPaste() {
        assertEquals(
            "not* or* and* near*",
            LibraryQueryHelpers.buildFtsMatchQuery("NOT OR AND NEAR")
        )
        assertEquals(
            "world* or* not* model*",
            LibraryQueryHelpers.buildFtsMatchQuery("world OR NOT model WORLD")
        )

        val fiveThousandTokens = (1..5_000).joinToString(" ") { "token$it" }
        val longSingleToken = "x".repeat(500)
        // A query that needs more tokens than one MATCH may carry must not be silently truncated:
        // an empty result sends the caller to the single multi-term LIKE statement, which requires
        // every word instead of only the first MAX_FTS_TOKENS.
        assertEquals(
            "",
            LibraryQueryHelpers.buildFtsMatchQuery("$longSingleToken $fiveThousandTokens")
        )

        // A query at the cap still builds the complete MATCH.
        val cappedTokens = (1..LibraryQueryHelpers.MAX_FTS_TOKENS).joinToString(" ") { "token$it" }
        val fts = LibraryQueryHelpers.buildFtsMatchQuery(cappedTokens)
        val parts = fts.split(" ").filter { it.isNotEmpty() }

        assertEquals(LibraryQueryHelpers.MAX_FTS_TOKENS, parts.size)
        assertEquals("token1*", parts.first())
        assertTrue(parts.all { it.endsWith("*") && it.length <= LibraryQueryHelpers.MAX_FTS_TOKEN_LENGTH + 1 })
    }

    @Test
    fun buildFtsMatchQuery_splitsPunctuationAndKeepsSurrogateTokensWellFormed() {
        // Hyphens/apostrophes/parentheses are token separators, never MATCH metacharacters.
        assertEquals("transformer* based*", LibraryQueryHelpers.buildFtsMatchQuery("transformer-based"))
        assertEquals("transformer* s*", LibraryQueryHelpers.buildFtsMatchQuery("transformer's"))
        assertEquals("world*", LibraryQueryHelpers.buildFtsMatchQuery("(world)"))
        assertEquals(
            "world* or* xyzzy* model*",
            LibraryQueryHelpers.buildFtsMatchQuery("world or xyzzy model")
        )
        assertEquals(
            "世界模型World* Models*",
            LibraryQueryHelpers.buildFtsMatchQuery("世界模型World Models")
        )

        // A hard 64-char cut must not leave a dangling high surrogate behind.
        val deseretCapital = "\uD801\uDC00" // U+10400, a Unicode letter encoded as a surrogate pair.
        val splitPair = "a".repeat(63) + deseretCapital
        val splitQuery = LibraryQueryHelpers.buildFtsMatchQuery(splitPair)
        assertEquals("a".repeat(63) + "*", splitQuery)
        assertFalse(splitQuery.dropLast(1).any { Character.isHighSurrogate(it) })

        // A well-formed pair that fits exactly in the 64-char budget survives intact.
        val wholePairs = deseretCapital.repeat(LibraryQueryHelpers.MAX_FTS_TOKEN_LENGTH / 2)
        val wholeQuery = LibraryQueryHelpers.buildFtsMatchQuery(wholePairs)
        assertEquals(wholePairs + "*", wholeQuery)
        assertTrue(Character.isLowSurrogate(wholeQuery[wholeQuery.length - 2]))
    }

    @Test
    fun buildLikePattern_escapesWildcardsStripsNulAndCapsLength() {
        assertEquals("%#世界模型%", LibraryQueryHelpers.buildLikePattern("  #世界模型  "))
        assertEquals("%100\\%\\_abc%", LibraryQueryHelpers.buildLikePattern("100%_a\u0000bc"))

        val giant = "世界".repeat(30_000)
        val pattern = LibraryQueryHelpers.buildLikePattern(giant)
        assertTrue(pattern.startsWith("%") && pattern.endsWith("%"))
        assertEquals(LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH + 2, pattern.length)
        assertFalse(pattern.substring(1, pattern.length - 1).contains('%'))
        assertFalse(pattern.substring(1, pattern.length - 1).contains('_'))
        assertFalse(pattern.contains('\u0000'))
    }

    // -------------------------------------------------------------------------
    // Collection Cycle & Anomaly Protection Tests
    // -------------------------------------------------------------------------

    @Test
    fun collectSubcollectionKeys_andBreakCycles_handleAllGraphAnomalies() {
        val collections = buildList {
            // Self-loop
            add(CollectionEntity(key = "SELF", name = "Self", parentKey = "SELF"))
            // 2-cycle
            add(CollectionEntity(key = "C2A", name = "2A", parentKey = "C2B"))
            add(CollectionEntity(key = "C2B", name = "2B", parentKey = "C2A"))
            // 3-cycle with a valid child hanging off one cycle node
            add(CollectionEntity(key = "C3A", name = "3A", parentKey = "C3C"))
            add(CollectionEntity(key = "C3B", name = "3B", parentKey = "C3A"))
            add(CollectionEntity(key = "C3C", name = "3C", parentKey = "C3B"))
            add(CollectionEntity(key = "LEAF", name = "Leaf", parentKey = "C3B"))
            // Dangling parent & deleted parent
            add(CollectionEntity(key = "ORPHAN", name = "Orphan", parentKey = "DOES_NOT_EXIST"))
            add(CollectionEntity(key = "DEL_P", name = "Deleted Parent", parentKey = null, isDeleted = true))
            add(CollectionEntity(key = "CHILD_OF_DEL", name = "Child", parentKey = "DEL_P"))
            // Deep 120-level valid chain
            add(CollectionEntity(key = "CHAIN_0", name = "Chain 0", parentKey = null))
            for (i in 1..120) {
                add(CollectionEntity(key = "CHAIN_$i", name = "Chain $i", parentKey = "CHAIN_${i - 1}"))
            }
        }

        assertEquals(emptyList<String>(), LibraryQueryHelpers.collectSubcollectionKeys("   ", collections))
        assertEquals(listOf("SELF"), LibraryQueryHelpers.collectSubcollectionKeys("SELF", collections))
        assertEquals(setOf("C2A", "C2B"), LibraryQueryHelpers.collectSubcollectionKeys("C2A", collections).toSet())
        assertEquals(
            setOf("C3A", "C3B", "C3C", "LEAF"),
            LibraryQueryHelpers.collectSubcollectionKeys("C3A", collections).toSet()
        )
        assertEquals(121, LibraryQueryHelpers.collectSubcollectionKeys("CHAIN_0", collections).size)

        val acyclic = LibraryQueryHelpers.breakCollectionParentCycles(collections)
        val byKey = acyclic.associateBy { it.key }
        assertNull("Deleted collection must be excluded", byKey["DEL_P"])
        assertNull("Self-loop must become root", byKey.getValue("SELF").parentKey)
        assertNull("Dangling parent must become root", byKey.getValue("ORPHAN").parentKey)
        assertNull("Deleted parent link must become root", byKey.getValue("CHILD_OF_DEL").parentKey)
        assertEquals("C3B", byKey.getValue("LEAF").parentKey)

        // Verify strictly acyclic: walking parentKey from every node terminates in <= N steps.
        for (col in acyclic) {
            val visited = HashSet<String>()
            var cur: String? = col.key
            while (cur != null) {
                assertTrue("Cycle still exists at $cur", visited.add(cur))
                cur = byKey[cur]?.parentKey
            }
        }
    }

    // -------------------------------------------------------------------------
    // CursorWindow >2 MB Note Safe Loading Tests
    // -------------------------------------------------------------------------

    @Test
    fun loadNoteSafely_reconstructsOversized3MbNoteViaSubstrAndCaps5MbNote() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()

        val smallNote = NoteEntity(
            key = "NOTE_SMALL",
            parentItemKey = "ITEM1",
            title = "Normal Note",
            htmlContent = "<p>Normal short note</p>",
            plainText = "Normal short note"
        )
        val huge3MbHtml = "<div><h1>3MB Note</h1><p>" + "X".repeat(3_200_000) + "</p></div>"
        val huge3MbPlain = "3MB Note\n" + "Y".repeat(120_000)
        val huge3MbNote = NoteEntity(
            key = "NOTE_3MB",
            parentItemKey = "ITEM1",
            title = "3MB Note",
            htmlContent = huge3MbHtml,
            plainText = huge3MbPlain
        )
        val huge5MbHtml = "<p>" + "Z".repeat(5_000_000) + "</p>"
        val huge5MbNote = NoteEntity(
            key = "NOTE_5MB",
            parentItemKey = "ITEM1",
            title = "5MB Note",
            htmlContent = huge5MbHtml,
            plainText = "5MB plain"
        )
        dao.upsertNotes(listOf(smallNote, huge3MbNote, huge5MbNote))

        // Small note uses direct fast read
        val loadedSmall = dao.loadNoteSafely("NOTE_SMALL", strings)
        assertEquals(smallNote, loadedSmall)
        assertEquals(1, dao.directNoteReadCalls)

        // 3.2 MB note bypasses direct read (which would throw CursorWindow overflow) and reassembles losslessly
        val loaded3Mb = dao.loadNoteSafely("NOTE_3MB", strings)
        assertNotNull(loaded3Mb)
        assertEquals(huge3MbHtml, loaded3Mb!!.htmlContent)
        assertEquals(huge3MbPlain, loaded3Mb.plainText)
        assertEquals(1, dao.directNoteReadCalls) // unchanged!
        assertTrue("Expected multiple SUBSTR html chunk reads", dao.htmlChunkReadCalls >= 16)

        // 5.0 MB extreme note is safely capped with a clear truncation notice
        val loaded5Mb = dao.loadNoteSafely("NOTE_5MB", strings)
        assertNotNull(loaded5Mb)
        assertTrue(loaded5Mb!!.htmlContent.contains(strings[R.string.reader_note_truncated_notice_html]))
        assertTrue(loaded5Mb.htmlContent.length <= LibraryDao.MAX_SAFE_NOTE_HTML_CHARS + 200)
        assertNull(dao.loadNoteSafely("NON_EXISTENT", strings))
    }

    @Test
    fun buildBoundedFtsNotesText_trimsAndCapsByUnicodeCodePoints() {
        val notes = listOf(
            NoteFtsSourceRow(
                parentItemKey = "ITEM1",
                title = "",
                plainText = "A".repeat(31_999) + "\uD83D\uDE00" + "TAIL"
            )
        )
        val method = LibraryDao::class.java.getDeclaredMethod(
            "buildBoundedFtsNotesText",
            List::class.java
        )
        method.isAccessible = true
        val actual = method.invoke(CursorWindowGuardedLibraryDao(), notes) as String

        val segment = "${notes.single().title} ${notes.single().plainText}".trim { it == ' ' }
        val expected = segment.substring(0, segment.offsetByCodePoints(0, 32_000))
        assertEquals(expected, actual)
        assertEquals(32_000, actual.codePointCount(0, actual.length))
        assertEquals(
            "Truncation must not split the emoji surrogate pair",
            "\uD83D\uDE00",
            actual.substring(actual.length - 2)
        )
    }

    @Test
    fun loadNoteSafely_advancesByCodePointsAcrossAstralCharacters() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        // 400k code points, with an emoji every 1,000 chars: a chunk boundary that fell back to
        // UTF-16 piece.length would skip ~200 code points per chunk and corrupt the note.
        val pattern = "A".repeat(999) + "\uD83D\uDE00"
        val html = "<p>" + pattern.repeat(400) + "</p>"
        val note = NoteEntity(
            key = "NOTE_EMOJI",
            parentItemKey = "ITEM1",
            title = "Emoji Note",
            htmlContent = html,
            plainText = "plain"
        )
        dao.upsertNotes(listOf(note))

        val loaded = dao.loadNoteSafely("NOTE_EMOJI", strings)
        assertNotNull(loaded)
        assertEquals(html, loaded!!.htmlContent)
        assertEquals(0, dao.directNoteReadCalls)
        assertTrue("Expected multiple chunk reads", dao.htmlChunkReadCalls >= 2)
    }

    // -------------------------------------------------------------------------
    // 2,500-Paper Large Library + 1,200 Collections (999 Param Limit) Stress Test
    // -------------------------------------------------------------------------

    @Test
    fun largeLibrary2500Items_rebuildFtsAnd1200CollectionChunkedQueries_succeedWithoutOverflow() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()

        val collections = (1..1_200).map { idx ->
            CollectionEntity(
                key = "COL%04d".format(idx),
                name = "Collection $idx",
                parentKey = if (idx == 1) null else "COL0001"
            )
        }
        dao.upsertCollections(collections)

        val items = (1..2_500).map { idx ->
            ItemEntity(
                key = "ITEM%04d".format(idx),
                itemType = "journalArticle",
                title = "Paper $idx on World Models",
                creatorsSummary = "Author$idx et al.",
                publicationTitle = "ICML 2025",
                abstractNote = "Abstract for paper $idx about #世界模型.",
                dateAdded = "2025-06-%02dT%02d:00:00Z".format((idx % 28) + 1, idx % 24),
                dateModified = "2025-06-%02dT%02d:00:00Z".format((idx % 28) + 1, idx % 24),
                isRead = idx % 3 == 0
            )
        }
        val refs = buildList {
            for (idx in 1..2_500) {
                val primaryCol = "COL%04d".format((idx % 1_200) + 1)
                val sharedCol = "COL%04d".format(((idx + 600) % 1_200) + 1)
                add(ItemCollectionCrossRef("ITEM%04d".format(idx), primaryCol))
                add(ItemCollectionCrossRef("ITEM%04d".format(idx), sharedCol))
            }
        }
        val tags = buildList {
            for (idx in 1..2_500) {
                add(ItemTagEntity("ITEM%04d".format(idx), "#世界模型", isAutomatic = false))
                add(ItemTagEntity("ITEM%04d".format(idx), "AutoTopic${idx % 20}", isAutomatic = true))
            }
        }
        val attachments = buildList {
            for (idx in 1..1_500) {
                add(
                    AttachmentEntity(
                        key = "ATT_ORIG_%04d".format(idx),
                        parentItemKey = "ITEM%04d".format(idx),
                        filename = "paper_$idx.pdf",
                        contentType = "application/pdf",
                        isBilingualDual = false
                    )
                )
                add(
                    AttachmentEntity(
                        key = "ATT_DUAL_%04d".format(idx),
                        parentItemKey = "ITEM%04d".format(idx),
                        filename = "paper_${idx}_zh-CN_dual.pdf",
                        contentType = "application/pdf",
                        isBilingualDual = true
                    )
                )
            }
        }
        // 5 pre-existing 3.2 MB notes simulating legacy rows already stored in SQLite
        val hugeNotes = (1..5).map { idx ->
            NoteEntity(
                key = "LEGACY_HUGE_%02d".format(idx),
                parentItemKey = "ITEM%04d".format(idx),
                title = "Legacy Huge Note $idx",
                htmlContent = "<p>Header</p><img src=\"data:image/png;base64,${"Q".repeat(3_200_000)}\"/>",
                plainText = "Legacy note $idx keyword 世界模型检索词 " + "正文".repeat(10_000)
            )
        }

        dao.persistSyncBatch(
            items = items,
            itemKeysForRelations = items.map { it.key },
            collectionRefs = refs,
            tags = tags,
            attachments = attachments,
            notes = hugeNotes,
            annotations = emptyList()
        )

        // 1. rebuildFtsIndex must succeed on 2,500 items + 5 x 3.2MB notes without touching htmlContent
        dao.rebuildFtsIndex()
        assertEquals(2_500, dao.ftsEntries.size)
        val fts1 = dao.ftsEntries.first { it.itemKey == "ITEM0001" }
        assertTrue(fts1.tagsText.contains("#世界模型"))
        assertTrue(fts1.notesText.contains("世界模型检索词"))

        // 2. 1,200-collection queries (>999 SQLite limit) must chunk cleanly and deduplicate
        val allColKeys = collections.map { it.key }
        val itemsAcross1200Cols = dao.observeItemsByCollections(allColKeys).first()
        assertEquals(2_500, itemsAcross1200Cols.size)
        assertEquals(2_500, itemsAcross1200Cols.map { it.key }.distinct().size)

        val pdfsAcross1200Cols = dao.getPdfAttachmentsInCollections(allColKeys)
        assertEquals(3_000, pdfsAcross1200Cols.size)
        assertEquals(3_000, pdfsAcross1200Cols.map { it.key }.distinct().size)
        assertTrue("Bilingual dual PDFs must sort before originals", pdfsAcross1200Cols.first().isBilingualDual)
        assertFalse(pdfsAcross1200Cols.last().isBilingualDual)

        // 3. Chunked key lookups and deletions with 1,200 keys stay strictly <= 500 per SQL call
        val fetchedItems = dao.getItemsByKeysChunked(items.take(1_200).map { it.key })
        assertEquals(1_200, fetchedItems.size)
        val fetchedAtts = dao.getAttachmentsByKeysChunked(attachments.take(1_200).map { it.key })
        assertEquals(1_200, fetchedAtts.size)

        // 4. Note summaries cap previewText at 500 chars without scanning htmlContent/LENGTH()
        val summaries = dao.observeAllNoteSummaries().first()
        assertEquals(5, summaries.size)
        assertTrue(
            summaries.all {
                it.previewText.length <= 500 && it.previewText.contains("世界模型检索词")
            }
        )

        // 5. Batch delete > 999 keys stays within bind-parameter limit
        dao.markKeysDeleted(itemKeys = items.take(1_100).map { it.key })
        assertEquals(1_400, dao.countActiveItems())
    }

    // -------------------------------------------------------------------------
    // Merged Sidebar Count & List Metadata Projections (v3)
    // -------------------------------------------------------------------------

    @Test
    fun observeSidebarCounts_matchesFiveLegacyCountFlows() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        seedProjectionFixture(dao)

        val counts = dao.observeSidebarCounts(limit = 50).first()
        assertEquals(dao.observeAllItemsCount().first(), counts.allItems)
        assertEquals(dao.observeUnreadItemsCount().first(), counts.unreadItems)
        assertEquals(dao.observeRecentlyReadItemsCount(limit = 50).first(), counts.recentlyReadItems)
        assertEquals(dao.observeCachedItemsCount().first(), counts.cachedItems)
        assertEquals(dao.observeAllNotesCount().first(), counts.allNotes)
        assertEquals(3, counts.allItems)
        assertEquals(2, counts.unreadItems)
        assertEquals(2, counts.recentlyReadItems)
        assertEquals(2, counts.cachedItems)
        assertEquals(
            "NOTE3 is deleted and NOTE5's parent is in the trash, so neither counts as an All notes entry",
            3,
            counts.allNotes
        )
    }

    @Test
    fun observeListItemMeta_matchesLegacyNoteCountsAndManualTagsForActiveItems() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        seedProjectionFixture(dao)

        val legacyNoteCounts = dao.observeNoteCountsByItem().first()
            .associate { it.itemKey to it.noteCount }
        val legacyTags = dao.observeManualItemTags().first()
            .groupBy({ it.itemKey }, { it.tag })

        val activeKeys = dao.observeAllItemListRows().first().map { it.key }.toSet()
        val meta = dao.observeListItemMeta().first()
        assertEquals(activeKeys, meta.map { it.itemKey }.toSet())

        for (row in meta) {
            assertEquals(legacyNoteCounts[row.itemKey] ?: 0, row.noteCount)
            val tags = row.manualTagsText.split('\n').filter { it.isNotEmpty() }
            assertEquals(
                "Mismatched manual tags for ${row.itemKey}",
                legacyTags[row.itemKey].orEmpty().distinct().sortedBy { it.lowercase() },
                tags.distinct().sortedBy { it.lowercase() }
            )
        }
        // Automatic tags never leak into the manual-tag projection.
        assertTrue(meta.first { it.itemKey == "ITEM2" }.manualTagsText.isEmpty())
        // Trashed/deleted papers never surface list metadata.
        assertFalse(meta.any { it.itemKey == "ITEM_TRASHED" })
        assertFalse(meta.any { it.itemKey == "ITEM_DELETED" })
    }

    private suspend fun seedProjectionFixture(dao: CursorWindowGuardedLibraryDao) {
        dao.upsertBlocking(
            items = listOf(
                ItemEntity(key = "ITEM1", itemType = "journalArticle", title = "Paper One"),
                ItemEntity(
                    key = "ITEM2",
                    itemType = "journalArticle",
                    title = "Paper Two",
                    isRead = true,
                    lastReadAt = 100L
                ),
                ItemEntity(
                    key = "ITEM3",
                    itemType = "journalArticle",
                    title = "Paper Three",
                    lastReadAt = 200L
                ),
                ItemEntity(
                    key = "ITEM_TRASHED",
                    itemType = "journalArticle",
                    title = "Trashed Paper",
                    isTrashed = true
                ),
                ItemEntity(
                    key = "ITEM_DELETED",
                    itemType = "journalArticle",
                    title = "Deleted Paper",
                    deleted = true
                )
            ),
            attachments = listOf(
                AttachmentEntity(
                    key = "ATT1",
                    parentItemKey = "ITEM1",
                    filename = "one.pdf",
                    contentType = "application/pdf",
                    localCachePath = "/cache/one.pdf"
                ),
                AttachmentEntity(
                    key = "ATT2",
                    parentItemKey = "ITEM1",
                    filename = "one_notes.pdf",
                    contentType = "application/pdf",
                    localCachePath = ""
                ),
                AttachmentEntity(
                    key = "ATT3",
                    parentItemKey = "ITEM1",
                    filename = "one_deleted.pdf",
                    contentType = "application/pdf",
                    localCachePath = "/cache/deleted.pdf",
                    isDeleted = true
                ),
                AttachmentEntity(
                    key = "ATT4",
                    parentItemKey = "ITEM3",
                    filename = "three.pdf",
                    contentType = "application/pdf",
                    localCachePath = "/cache/three.pdf"
                )
            ),
            notes = listOf(
                NoteEntity(key = "NOTE1", parentItemKey = "ITEM1", title = "N1", plainText = "one"),
                NoteEntity(key = "NOTE2", parentItemKey = "ITEM1", title = "N2", plainText = "two"),
                NoteEntity(
                    key = "NOTE3",
                    parentItemKey = "ITEM1",
                    title = "N3",
                    plainText = "three",
                    isDeleted = true
                ),
                NoteEntity(key = "NOTE4", parentItemKey = "ITEM2", title = "N4", plainText = "four"),
                NoteEntity(key = "NOTE5", parentItemKey = "ITEM_TRASHED", title = "N5", plainText = "five")
            ),
            tags = listOf(
                ItemTagEntity("ITEM1", "Beta", isAutomatic = false),
                ItemTagEntity("ITEM1", "alpha", isAutomatic = false),
                ItemTagEntity("ITEM1", "AUTO1", isAutomatic = true),
                ItemTagEntity("ITEM2", "AUTO2", isAutomatic = true),
                ItemTagEntity("ITEM3", "Gamma", isAutomatic = false),
                ItemTagEntity("ITEM_TRASHED", "trashed-tag", isAutomatic = false)
            )
        )
    }

    private suspend fun CursorWindowGuardedLibraryDao.upsertBlocking(
        items: List<ItemEntity> = emptyList(),
        attachments: List<AttachmentEntity> = emptyList(),
        notes: List<NoteEntity> = emptyList(),
        tags: List<ItemTagEntity> = emptyList()
    ) {
        if (items.isNotEmpty()) upsertItems(items)
        if (attachments.isNotEmpty()) upsertAttachments(attachments)
        if (notes.isNotEmpty()) upsertNotes(notes)
        if (tags.isNotEmpty()) upsertItemTags(tags)
    }

    // -------------------------------------------------------------------------
    // Incremental FTS Index Maintenance (v3)
    // -------------------------------------------------------------------------

    @Test
    fun rebuildFtsIndexForItems_equalsFullRebuildAfterMixedChanges() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        val items = listOf(
            ItemEntity(
                key = "ITEMA",
                itemType = "journalArticle",
                title = "Alpha world",
                creatorsJson = """[{"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"}]""",
                creatorsSummary = "Author A",
                publicationTitle = "Venue A",
                abstractNote = "abstract a"
            ),
            ItemEntity(
                key = "ITEMB",
                itemType = "journalArticle",
                title = "Beta model",
                creatorsJson = """[{"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"}]""",
                creatorsSummary = "Author B",
                publicationTitle = "Venue B",
                abstractNote = "abstract b"
            ),
            ItemEntity(
                key = "ITEMC",
                itemType = "journalArticle",
                title = "Gamma",
                creatorsJson = """[{"creatorType": "author", "firstName": "伟", "lastName": "王"}]""",
                creatorsSummary = "Author C",
                publicationTitle = "Venue C",
                abstractNote = "abstract c"
            )
        )
        val tags = listOf(
            ItemTagEntity("ITEMA", "tag1"),
            ItemTagEntity("ITEMA", "tag2"),
            ItemTagEntity("ITEMB", "tag3")
        )
        val notes = listOf(
            NoteEntity(key = "NOTE1", parentItemKey = "ITEMA", title = "Note One", plainText = "alpha note"),
            NoteEntity(key = "NOTE2", parentItemKey = "ITEMA", title = "Note Two", plainText = "second note"),
            NoteEntity(key = "NOTE3", parentItemKey = "ITEMB", title = "Note Three", plainText = "beta note")
        )
        dao.upsertBlocking(items = items, attachments = emptyList(), notes = notes, tags = tags)
        dao.rebuildFtsIndex()
        assertEquals(3, dao.ftsEntries.size)

        // Mixed changes: title, tags, note body, note deletion, item trashing, new note.
        dao.upsertItems(listOf(items[0].copy(title = "Alpha world revised")))
        dao.upsertItemTags(listOf(ItemTagEntity("ITEMA", "tag4")))
        dao.upsertNotes(listOf(notes[0].copy(plainText = "alpha note updated marker")))
        dao.upsertNotes(listOf(notes[2].copy(isDeleted = true)))
        dao.upsertItems(listOf(items[1].copy(isTrashed = true)))
        dao.upsertItems(listOf(items[2].copy(title = "Gamma revised")))
        dao.upsertNotes(
            listOf(NoteEntity(key = "NOTE4", parentItemKey = "ITEMC", title = "Note Four", plainText = "gamma fresh note"))
        )

        dao.rebuildFtsIndexForItems(listOf("ITEMA", "ITEMB", "ITEMC", "NOTE1", "NOTE4"))
        assertEquals(
            "Incremental maintenance must not duplicate FTS rows",
            dao.ftsEntries.size,
            dao.ftsEntries.map { it.itemKey }.distinct().size
        )
        val incremental = dao.ftsEntries.associateBy { it.itemKey }

        dao.rebuildFtsIndex()
        val full = dao.ftsEntries.associateBy { it.itemKey }

        assertEquals(full.keys, incremental.keys)
        assertEquals(full, incremental)
        assertTrue(incremental.getValue("ITEMA").title.contains("revised"))
        assertTrue(incremental.getValue("ITEMA").tagsText.contains("tag4"))
        assertTrue(incremental.getValue("ITEMA").notesText.contains("updated marker"))
        assertEquals(
            "the full and incremental rebuilds must index the same author spellings",
            "Seungwoo Shin Shin, Seungwoo",
            incremental.getValue("ITEMA").creatorsText
        )
        assertTrue(
            "the unspaced Chinese name must be indexed",
            incremental.getValue("ITEMC").creatorsText.contains("王伟")
        )
        assertFalse("A trashed item must lose its FTS row", incremental.containsKey("ITEMB"))
        assertTrue(incremental.getValue("ITEMC").notesText.contains("gamma fresh note"))
    }

    @Test
    fun rebuildFtsIndexForItems_refreshesNoteTextOnlyWhenParentKeyIsPassed() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        val note = NoteEntity(
            key = "NOTE1",
            parentItemKey = "ITEM_P",
            title = "Parent Note",
            plainText = "originalword"
        )
        dao.upsertBlocking(
            items = listOf(ItemEntity(key = "ITEM_P", itemType = "journalArticle", title = "Parent")),
            notes = listOf(note)
        )
        dao.rebuildFtsIndex()
        val originalNotesText = dao.ftsEntries.first { it.itemKey == "ITEM_P" }.notesText

        dao.upsertNotes(listOf(note.copy(plainText = "brandnewword")))
        dao.rebuildFtsIndexForItems(listOf("ITEM_OTHER"))
        assertEquals(
            "A note edit without its parent key must not silently rebuild the parent row",
            originalNotesText,
            dao.ftsEntries.first { it.itemKey == "ITEM_P" }.notesText
        )

        dao.rebuildFtsIndexForItems(listOf("ITEM_P"))
        assertTrue(dao.ftsEntries.first { it.itemKey == "ITEM_P" }.notesText.contains("brandnewword"))
    }

    @Test
    fun rebuildFtsIndexForItems_chunksLargeKeySetsBelowBindLimit() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        val keys = (1..1_201).map { "ITEM%05d".format(it) }
        dao.rebuildFtsIndexForItems(keys)
        assertEquals(500, dao.maxFtsChunkSize)
        assertTrue(dao.maxFtsChunkSize <= 500)
    }

    @Test
    fun persistSyncBatchAndMaintainDerivedState_indexesTouchedItemsAndNotes() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        val invalidated = dao.persistSyncBatchAndMaintainDerivedState(
            items = listOf(
                ItemEntity(key = "ITEMA", itemType = "journalArticle", title = "Alpha world")
            ),
            itemKeysForRelations = listOf("ITEMA"),
            collectionRefs = emptyList(),
            tags = listOf(ItemTagEntity("ITEMA", "tag1")),
            attachments = emptyList(),
            notes = listOf(
                NoteEntity(key = "NOTE1", parentItemKey = "ITEMA", title = "Note One", plainText = "local note text")
            ),
            annotations = emptyList()
        )
        assertEquals(emptyList<String>(), invalidated)
        val ftsRow = dao.ftsEntries.first { it.itemKey == "ITEMA" }
        assertEquals("Alpha world", ftsRow.title)
        assertTrue(ftsRow.tagsText.contains("tag1"))
        assertTrue(ftsRow.notesText.contains("local note text"))
    }

    @Test
    fun persistSyncBatch_refreshesAttachmentParentEvenWhenParentItemWasNotInBatch() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        dao.persistSyncBatchAndMaintainDerivedState(
            items = emptyList(),
            itemKeysForRelations = emptyList(),
            collectionRefs = emptyList(),
            tags = emptyList(),
            attachments = listOf(
                AttachmentEntity(
                    key = "ATT_LATE",
                    parentItemKey = "ITEM_LATE",
                    filename = "paper.pdf",
                    contentType = "application/pdf"
                )
            ),
            notes = emptyList(),
            annotations = emptyList()
        )

        assertTrue(
            "An attachment batch that arrives before its parent item must still refresh the " +
                "parent's hasPdfAttachment flag; got ${dao.refreshedFlagKeys}",
            dao.refreshedFlagKeys.contains("ITEM_LATE")
        )
    }

    @Test
    fun persistSyncBatch_clearsMovedNotesTextFromOldParentsFtsRow() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        dao.upsertBlocking(
            items = listOf(
                ItemEntity(key = "OLD_P", itemType = "journalArticle", title = "Old Parent"),
                ItemEntity(key = "NEW_P", itemType = "journalArticle", title = "New Parent")
            ),
            notes = listOf(
                NoteEntity(
                    key = "NOTE_MOVE",
                    parentItemKey = "OLD_P",
                    title = "Moving Note",
                    plainText = "movedword body"
                ),
                NoteEntity(
                    key = "NOTE_STAY",
                    parentItemKey = "OLD_P",
                    title = "Staying Note",
                    plainText = "stayword body"
                )
            )
        )
        dao.rebuildFtsIndex()
        val seededOldParent = dao.ftsEntries.first { it.itemKey == "OLD_P" }
        assertTrue(seededOldParent.notesText.contains("movedword"))
        assertTrue(seededOldParent.notesText.contains("stayword"))

        dao.persistSyncBatchAndMaintainDerivedState(
            items = emptyList(),
            itemKeysForRelations = emptyList(),
            collectionRefs = emptyList(),
            tags = emptyList(),
            attachments = emptyList(),
            notes = listOf(
                NoteEntity(
                    key = "NOTE_MOVE",
                    parentItemKey = "NEW_P",
                    title = "Moving Note",
                    plainText = "movedword body"
                )
            ),
            annotations = emptyList()
        )

        val oldParentFts = dao.ftsEntries.first { it.itemKey == "OLD_P" }
        assertFalse(
            "Moving a note away must clear its text from the old parent's FTS row; got ${oldParentFts.notesText}",
            oldParentFts.notesText.contains("movedword")
        )
        assertTrue(
            "The old parent's FTS row must still index the note that stayed; got ${oldParentFts.notesText}",
            oldParentFts.notesText.contains("stayword")
        )
        assertTrue(
            "The new parent's FTS row must index the moved note",
            dao.ftsEntries.first { it.itemKey == "NEW_P" }.notesText.contains("movedword")
        )
    }

    @Test
    fun persistSyncBatch_clearsMovedNoteTextFromOldParentFtsRowWhenNoteBecomesStandalone() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        dao.upsertBlocking(
            items = listOf(ItemEntity(key = "OLD_P", itemType = "journalArticle", title = "Old Parent")),
            notes = listOf(
                NoteEntity(
                    key = "NOTE_MOVE",
                    parentItemKey = "OLD_P",
                    title = "Moving Note",
                    plainText = "standaloneword body"
                )
            )
        )
        dao.rebuildFtsIndex()
        assertTrue(dao.ftsEntries.first { it.itemKey == "OLD_P" }.notesText.contains("standaloneword"))

        dao.persistSyncBatchAndMaintainDerivedState(
            items = emptyList(),
            itemKeysForRelations = emptyList(),
            collectionRefs = emptyList(),
            tags = emptyList(),
            attachments = emptyList(),
            notes = listOf(
                NoteEntity(
                    key = "NOTE_MOVE",
                    parentItemKey = null,
                    title = "Moving Note",
                    plainText = "standaloneword body"
                )
            ),
            annotations = emptyList()
        )

        val oldParentFts = dao.ftsEntries.first { it.itemKey == "OLD_P" }
        assertFalse(
            "Moving a note to standalone must clear its text from the old parent's FTS row; got ${oldParentFts.notesText}",
            oldParentFts.notesText.contains("standaloneword")
        )
    }

    @Test
    fun persistSyncBatch_refreshesOldParentFlagsWhenAttachmentMoves() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        dao.persistSyncBatchAndMaintainDerivedState(
            items = listOf(
                ItemEntity(key = "OLD_P", itemType = "journalArticle", title = "Old Parent"),
                ItemEntity(key = "NEW_P", itemType = "journalArticle", title = "New Parent")
            ),
            itemKeysForRelations = emptyList(),
            collectionRefs = emptyList(),
            tags = emptyList(),
            attachments = listOf(
                AttachmentEntity(
                    key = "ATT_MOVE",
                    parentItemKey = "OLD_P",
                    filename = "paper.pdf",
                    contentType = "application/pdf"
                )
            ),
            notes = emptyList(),
            annotations = emptyList()
        )
        dao.refreshedFlagKeys.clear()

        dao.persistSyncBatchAndMaintainDerivedState(
            items = emptyList(),
            itemKeysForRelations = emptyList(),
            collectionRefs = emptyList(),
            tags = emptyList(),
            attachments = listOf(
                AttachmentEntity(
                    key = "ATT_MOVE",
                    parentItemKey = "NEW_P",
                    filename = "paper.pdf",
                    contentType = "application/pdf"
                )
            ),
            notes = emptyList(),
            annotations = emptyList()
        )

        assertTrue(
            "Moving an attachment away must refresh the old parent's attachment flags; got ${dao.refreshedFlagKeys}",
            dao.refreshedFlagKeys.contains("OLD_P")
        )
        assertTrue(
            "The new attachment parent must still be refreshed; got ${dao.refreshedFlagKeys}",
            dao.refreshedFlagKeys.contains("NEW_P")
        )
    }

    @Test
    fun persistSyncBatch_refreshesOldParentFlagsWhenAttachmentBecomesStandalone() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        dao.persistSyncBatchAndMaintainDerivedState(
            items = listOf(
                ItemEntity(key = "OLD_P", itemType = "journalArticle", title = "Old Parent")
            ),
            itemKeysForRelations = emptyList(),
            collectionRefs = emptyList(),
            tags = emptyList(),
            attachments = listOf(
                AttachmentEntity(
                    key = "ATT_MOVE",
                    parentItemKey = "OLD_P",
                    filename = "paper.pdf",
                    contentType = "application/pdf"
                )
            ),
            notes = emptyList(),
            annotations = emptyList()
        )
        dao.refreshedFlagKeys.clear()

        dao.persistSyncBatchAndMaintainDerivedState(
            items = emptyList(),
            itemKeysForRelations = emptyList(),
            collectionRefs = emptyList(),
            tags = emptyList(),
            attachments = listOf(
                AttachmentEntity(
                    key = "ATT_MOVE",
                    parentItemKey = null,
                    filename = "paper.pdf",
                    contentType = "application/pdf"
                )
            ),
            notes = emptyList(),
            annotations = emptyList()
        )

        assertNull(dao.attachments.getValue("ATT_MOVE").parentItemKey)
        assertEquals(listOf("OLD_P"), dao.refreshedFlagKeys)
    }

    // -------------------------------------------------------------------------
    // Non-Destructive Room Migration v2 -> v3 Contract Tests
    // -------------------------------------------------------------------------

    @Test
    fun migration2To3_isRegisteredAndExecutesOnlyApprovedStatements() {
        assertTrue(AppDatabase.ALL_MIGRATIONS.contains(AppDatabase.MIGRATION_1_2))
        assertTrue(AppDatabase.ALL_MIGRATIONS.contains(AppDatabase.MIGRATION_2_3))
        assertEquals(2, AppDatabase.MIGRATION_2_3.startVersion)
        assertEquals(3, AppDatabase.MIGRATION_2_3.endVersion)

        val executedSql = mutableListOf<String>()
        val recordingDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executedSql.add(args[0] as String)
                return@newProxyInstance null
            }
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        } as SupportSQLiteDatabase

        AppDatabase.MIGRATION_2_3.migrate(recordingDb)

        assertEquals("MIGRATION_2_3 must execute exactly 5 statements", 5, executedSql.size)

        assertEquals(
            "CREATE INDEX IF NOT EXISTS `index_notes_parentItemKey_isDeleted_dateModified` " +
                "ON `notes` (`parentItemKey`, `isDeleted`, `dateModified`)",
            executedSql[0]
        )
        assertEquals(
            "CREATE INDEX IF NOT EXISTS `index_attachments_parentItemKey_isDeleted_isBilingualDual` " +
                "ON `attachments` (`parentItemKey`, `isDeleted`, `isBilingualDual`)",
            executedSql[1]
        )
        assertEquals("DROP TABLE IF EXISTS `item_fts`", executedSql[2])
        assertTrue(
            executedSql[3].startsWith("CREATE VIRTUAL TABLE IF NOT EXISTS `item_fts` USING FTS4(")
        )
        assertTrue(executedSql[3].contains("notindexed=`itemKey`"))
        assertFalse(executedSql[3].contains("NOT INDEXED"))
        assertTrue(executedSql[4].startsWith("INSERT INTO `item_fts`"))
        assertTrue(executedSql[4].contains("WHERE i.deleted = 0 AND i.isTrashed = 0"))
        assertTrue(
            "Migration notes backfill must trim each segment exactly like the Kotlin builder",
            executedSql[4].contains("TRIM(n.title || ' ' || n.plainText)")
        )
        assertFalse(
            "Per-note 16k truncation diverges from buildBoundedFtsNotesText",
            executedSql[4].contains("SUBSTR(plainText, 1, 16000)")
        )

        // Exactly one DROP, and it may only target the derived FTS index.
        val drops = executedSql.filter { it.uppercase().contains("DROP ") }
        assertEquals(1, drops.size)
        assertTrue(drops.single().contains("`item_fts`"))

        val protectedTables = listOf(
            "items", "attachments", "notes", "annotations",
            "collections", "item_tags", "item_collections", "sync_state"
        )
        for (sql in executedSql) {
            val upper = sql.uppercase()
            assertFalse("Migration must never alter tables: $sql", upper.contains("ALTER "))
            assertFalse(
                "Migration must never delete user rows: $sql",
                upper.startsWith("DELETE") || (upper.contains("DELETE FROM") && !sql.contains("item_fts"))
            )
            assertFalse("Migration must never update user rows: $sql", upper.startsWith("UPDATE"))
            for (table in protectedTables) {
                assertFalse(
                    "Migration must not remove $table: $sql",
                    upper.contains("DROP TABLE IF EXISTS `$table`")
                )
            }
        }
    }

    @Test
    fun migration3To4_addsThePairTableAndRebuildsFtsWithCreatorsText() {
        assertTrue(AppDatabase.ALL_MIGRATIONS.contains(AppDatabase.MIGRATION_3_4))
        assertEquals(3, AppDatabase.MIGRATION_3_4.startVersion)
        assertEquals(4, AppDatabase.MIGRATION_3_4.endVersion)

        val executedSql = mutableListOf<String>()
        val recordingDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executedSql.add(args[0] as String)
                return@newProxyInstance null
            }
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        } as SupportSQLiteDatabase

        AppDatabase.MIGRATION_3_4.migrate(recordingDb)

        assertEquals("MIGRATION_3_4 must execute exactly 4 statements", 4, executedSql.size)
        assertEquals(
            "CREATE TABLE IF NOT EXISTS `bilingual_pairs` (" +
                "`itemKey` TEXT NOT NULL, " +
                "`originalAttachmentKey` TEXT, " +
                "`bilingualAttachmentKey` TEXT, " +
                "PRIMARY KEY(`itemKey`))",
            executedSql[0]
        )
        assertEquals("DROP TABLE IF EXISTS `item_fts`", executedSql[1])
        assertTrue(
            executedSql[2].startsWith("CREATE VIRTUAL TABLE IF NOT EXISTS `item_fts` USING FTS4(")
        )
        assertTrue(executedSql[2].contains("`creatorsText` TEXT NOT NULL"))
        assertTrue(executedSql[2].contains("notindexed=`itemKey`"))
        assertFalse(executedSql[2].contains("NOT INDEXED"))
        assertTrue(executedSql[3].startsWith("INSERT INTO `item_fts`"))
        assertTrue(
            "the refill must write the new column as an empty string",
            executedSql[3].contains("`creatorsText`") &&
                executedSql[3].contains("SELECT i.`key`, i.title, i.creatorsSummary, '', i.publicationTitle")
        )
        assertTrue(executedSql[3].contains("WHERE i.deleted = 0 AND i.isTrashed = 0"))
        assertTrue(
            "Migration notes backfill must trim each segment exactly like the Kotlin builder",
            executedSql[3].contains("TRIM(n.title || ' ' || n.plainText)")
        )
        assertFalse(
            "Per-note 16k truncation diverges from buildBoundedFtsNotesText",
            executedSql[3].contains("SUBSTR(plainText, 1, 16000)")
        )

        // Exactly one DROP, and it may only target the derived FTS index.
        val drops = executedSql.filter { it.uppercase().contains("DROP ") }
        assertEquals(1, drops.size)
        assertTrue(drops.single().contains("`item_fts`"))

        val protectedTables = listOf(
            "items", "attachments", "notes", "annotations",
            "collections", "item_tags", "item_collections", "sync_state"
        )
        for (sql in executedSql) {
            val upper = sql.uppercase()
            assertFalse("Migration must never alter tables: $sql", upper.contains("ALTER "))
            assertFalse(
                "Migration must never delete user rows: $sql",
                upper.startsWith("DELETE") || (upper.contains("DELETE FROM") && !sql.contains("item_fts"))
            )
            assertFalse("Migration must never update user rows: $sql", upper.startsWith("UPDATE"))
            for (table in protectedTables) {
                assertFalse(
                    "Migration must not remove $table: $sql",
                    upper.contains("DROP TABLE IF EXISTS `$table`")
                )
            }
        }
    }

    @Test
    fun productionDatabaseOpenPlan_neverEnablesDestructiveFallbackAndRegistersEveryMigration() {
        val sink = RecordingAppDatabaseBuilderSink()

        val plan = configureProductionDatabase(sink)

        assertEquals("AppDatabase must be on schema version 5", 5, plan.schemaVersion)
        assertFalse("destructive fallback must stay disabled", plan.allowDestructiveFallback)
        assertEquals(
            "the production builder must register every explicit migration",
            AppDatabase.ALL_MIGRATIONS.toList(),
            sink.migrations
        )
        assertTrue(
            "the production builder must never enable destructive fallback",
            sink.destructiveFallbackEnabled.isEmpty()
        )

        var version = 1
        for (migration in sink.migrations) {
            assertEquals(
                "explicit migrations must form an unbroken chain from v1",
                version,
                migration.startVersion
            )
            version = migration.endVersion
        }
        assertEquals(
            "explicit migrations must reach the configured schema version",
            plan.schemaVersion,
            version
        )

        // The schema version is consumed by the shared configuration function, not decorative.
        val mismatchedSink = RecordingAppDatabaseBuilderSink()
        try {
            configureProductionDatabase(
                sink = mismatchedSink,
                plan = plan.copy(schemaVersion = plan.schemaVersion + 1)
            )
            fail("a plan whose schema version is not reached by its migrations must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertTrue(
            "a rejected plan must not configure the builder",
            mismatchedSink.migrations.isEmpty()
        )

        // The fallback flag is consumed by the shared configuration function, not decorative.
        val destructiveSink = RecordingAppDatabaseBuilderSink()
        configureProductionDatabase(
            sink = destructiveSink,
            plan = plan.copy(allowDestructiveFallback = true)
        )
        assertEquals(
            "a plan that allows destructive fallback must reach the builder sink",
            1,
            destructiveSink.destructiveFallbackEnabled.size
        )
    }

    private class RecordingAppDatabaseBuilderSink : AppDatabaseBuilderSink {
        val migrations = mutableListOf<Migration>()
        val destructiveFallbackEnabled = mutableListOf<Unit>()

        override fun addMigrations(vararg migrations: Migration) {
            this.migrations += migrations
        }

        override fun enableDestructiveFallback() {
            destructiveFallbackEnabled += Unit
        }
    }

    @Test
    fun schemaV3Json_keepsItsHistoricalIndicesAndNotIndexedFts() {
        val candidates = listOf(
            File("schemas/io.github.lionelsy.zoteroreader.data.db.AppDatabase/3.json"),
            File("app/schemas/io.github.lionelsy.zoteroreader.data.db.AppDatabase/3.json")
        )
        val schemaFile = candidates.firstOrNull { it.isFile }
        assertNotNull("3.json must stay available for MigrationTestHelper", schemaFile)

        val json = schemaFile!!.readText()
        assertTrue(json.contains("\"version\": 3"))
        assertTrue(json.contains("index_notes_parentItemKey_isDeleted_dateModified"))
        assertTrue(json.contains("index_attachments_parentItemKey_isDeleted_isBilingualDual"))
        assertTrue(
            Regex("\"notIndexedColumns\":\\s*\\[\\s*\"itemKey\"\\s*]").containsMatchIn(json)
        )
        assertTrue(json.contains("notindexed=`itemKey`"))
        // 1.json/2.json/3.json must remain available for MigrationTestHelper's upgrade paths.
        val schemaDir = schemaFile.parentFile
        assertTrue(File(schemaDir, "1.json").isFile)
        assertTrue(File(schemaDir, "2.json").isFile)
        assertTrue(File(schemaDir, "4.json").isFile)

        // The historical schema stays self-consistent (identity hash == the setup query's value).
        val identityHash = Regex("\"identityHash\":\\s*\"([0-9a-f]{32})\"")
            .find(json)?.groupValues?.get(1)
        assertNotNull(identityHash)
        val setupHash = Regex("VALUES\\(42, '([0-9a-f]{32})'\\)")
            .find(json)?.groupValues?.get(1)
        assertEquals(identityHash, setupHash)
    }

    @Test
    fun schemaV4Json_declaresBilingualPairsAndStaysSelfConsistent() {
        val schemaFile = sequenceOf(
            File("schemas/io.github.lionelsy.zoteroreader.data.db.AppDatabase/4.json"),
            File("app/schemas/io.github.lionelsy.zoteroreader.data.db.AppDatabase/4.json")
        ).firstOrNull { it.isFile }
        assertNotNull("4.json must be visible from the unit-test working directory", schemaFile)

        val json = schemaFile!!.readText()
        assertTrue(json.contains("\"version\": 4"))
        assertTrue(json.contains("\"tableName\": \"bilingual_pairs\""))
        assertTrue(
            json.contains(
                "`itemKey` TEXT NOT NULL, `originalAttachmentKey` TEXT, " +
                    "`bilingualAttachmentKey` TEXT, PRIMARY KEY(`itemKey`)"
            )
        )
        assertTrue(
            "4.json must record the creatorsText column of the rebuilt FTS table",
            json.contains("`creatorsText` TEXT NOT NULL")
        )

        // The recorded identity hash must match the hash written by the setup query.
        val identityHash = Regex("\"identityHash\":\\s*\"([0-9a-f]{32})\"")
            .find(json)?.groupValues?.get(1)
        assertNotNull(identityHash)
        val setupHash = Regex("VALUES\\(42, '([0-9a-f]{32})'\\)")
            .find(json)?.groupValues?.get(1)
        assertEquals(identityHash, setupHash)

        // The v4 schema is historical and immutable: the v5 paging index belongs to 5.json only.
        assertFalse(json.contains("index_items_deleted_isTrashed_key"))
    }

    @Test
    fun schemaV5Json_declaresTheItemsPagingIndexAndMatchesGeneratedHash() {
        val schemaDir = sequenceOf(
            File("schemas/io.github.lionelsy.zoteroreader.data.db.AppDatabase"),
            File("app/schemas/io.github.lionelsy.zoteroreader.data.db.AppDatabase")
        ).firstOrNull { it.isDirectory }
        assertNotNull("schemas directory must be visible from the unit-test working directory", schemaDir)
        val schemaFile = File(schemaDir!!, "5.json")
        assertTrue("5.json must be exported by KSP next to 1..4.json", schemaFile.isFile)
        for (version in 1..4) {
            assertTrue(
                "$version.json must remain available for MigrationTestHelper",
                File(schemaDir, "$version.json").isFile
            )
        }

        val json = schemaFile.readText()
        assertTrue(json.contains("\"version\": 5"))
        val database = Json.parseToJsonElement(json).jsonObject.getValue("database").jsonObject
        assertEquals(5, database.getValue("version").jsonPrimitive.content.toInt())
        val identityHash = database.getValue("identityHash").jsonPrimitive.content
        val setupQueries = database.getValue("setupQueries").jsonArray
            .joinToString("\n") { it.jsonPrimitive.content }
        assertEquals(
            "5.json identityHash must match the setup query",
            identityHash,
            Regex("VALUES\\(42, '([0-9a-f]{32})'\\)").find(setupQueries)?.groupValues?.get(1)
        )

        val items = database.getValue("entities").jsonArray
            .map { it.jsonObject }
            .single { it.getValue("tableName").jsonPrimitive.content == "items" }
        val indices = items.getValue("indices").jsonArray.map { it.jsonObject }
        assertEquals("items must declare the seven historical indices plus the paging index", 8, indices.size)
        val pagingIndex = indices.single {
            it.getValue("name").jsonPrimitive.content == "index_items_deleted_isTrashed_key"
        }
        assertEquals(
            listOf("deleted", "isTrashed", "key"),
            pagingIndex.getValue("columnNames").jsonArray.map { it.jsonPrimitive.content }
        )
        assertEquals("false", pagingIndex.getValue("unique").jsonPrimitive.content)
        assertEquals(
            "CREATE INDEX IF NOT EXISTS `index_items_deleted_isTrashed_key` " +
                "ON `\${TABLE_NAME}` (`deleted`, `isTrashed`, `key`)",
            pagingIndex.getValue("createSql").jsonPrimitive.content
        )

        val generatedCandidates = listOf(
            File("build/generated/ksp/debug/java/io/github/lionelsy/zoteroreader/data/db/AppDatabase_Impl.java"),
            File("app/build/generated/ksp/debug/java/io/github/lionelsy/zoteroreader/data/db/AppDatabase_Impl.java")
        )
        val generated = generatedCandidates.firstOrNull { it.isFile }
        assertNotNull("KSP-generated AppDatabase_Impl.java must exist", generated)
        val generatedHash = Regex("VALUES\\(42, '([0-9a-f]{32})'\\)")
            .find(generated!!.readText())?.groupValues?.get(1)
        assertNotNull("Generated Room implementation must embed an identity hash", generatedHash)
        assertEquals("Committed 5.json identityHash must match KSP output", generatedHash, identityHash)
    }

    @Test
    fun migration4To5_isRegisteredAndExecutesOnlyNonDestructiveIndexStatement() {
        assertTrue(AppDatabase.ALL_MIGRATIONS.contains(AppDatabase.MIGRATION_4_5))
        assertEquals(4, AppDatabase.MIGRATION_4_5.startVersion)
        assertEquals(5, AppDatabase.MIGRATION_4_5.endVersion)
        assertEquals(
            listOf(
                AppDatabase.MIGRATION_1_2,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5
            ),
            AppDatabase.ALL_MIGRATIONS.toList()
        )

        val executedSql = mutableListOf<String>()
        val recordingDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executedSql.add(args[0] as String)
                return@newProxyInstance null
            }
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        } as SupportSQLiteDatabase

        AppDatabase.MIGRATION_4_5.migrate(recordingDb)

        assertEquals("MIGRATION_4_5 must execute exactly 1 statement", 1, executedSql.size)
        assertEquals(
            "CREATE INDEX IF NOT EXISTS `index_items_deleted_isTrashed_key` " +
                "ON `items` (`deleted`, `isTrashed`, `key`)",
            executedSql.single()
        )
        val upper = executedSql.single().uppercase()
        for (forbidden in listOf(
            "DROP ", "DELETE ", "UPDATE ", "ALTER ", "INSERT ", "CREATE TABLE", "CREATE UNIQUE"
        )) {
            assertFalse(
                "MIGRATION_4_5 must not run '$forbidden': ${executedSql.single()}",
                upper.contains(forbidden)
            )
        }
    }
    // -------------------------------------------------------------------------
    // Non-Destructive Room Migration v1 -> v2 Contract Test
    // -------------------------------------------------------------------------

    @Test
    fun migration1To2_isRegisteredAndExecutesOnlyNonDestructiveIndexStatements() {
        assertTrue(AppDatabase.ALL_MIGRATIONS.contains(AppDatabase.MIGRATION_1_2))
        assertEquals(1, AppDatabase.MIGRATION_1_2.startVersion)
        assertEquals(2, AppDatabase.MIGRATION_1_2.endVersion)

        val executedSql = mutableListOf<String>()
        val recordingDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executedSql.add(args[0] as String)
                return@newProxyInstance null
            }
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        } as SupportSQLiteDatabase

        AppDatabase.MIGRATION_1_2.migrate(recordingDb)

        assertEquals(5, executedSql.size)
        val expectedIndexNames = listOf(
            "index_items_deleted_isTrashed_dateAdded",
            "index_items_isRead_deleted_isTrashed_dateAdded",
            "index_item_tags_isAutomatic_itemKey",
            "index_notes_parentItemKey_isDeleted",
            "index_notes_isDeleted_dateModified"
        )
        for (indexName in expectedIndexNames) {
            assertTrue(
                "Missing expected composite index $indexName in MIGRATION_1_2",
                executedSql.any { it.contains("CREATE INDEX IF NOT EXISTS `$indexName`") }
            )
        }
        for (sql in executedSql) {
            val upper = sql.uppercase()
            assertFalse("Migration must NEVER drop tables: $sql", upper.contains("DROP "))
            assertFalse("Migration must NEVER delete rows: $sql", upper.contains("DELETE "))
            assertFalse("Migration must NEVER alter tables destructively: $sql", upper.contains("ALTER "))
        }
    }

    // -------------------------------------------------------------------------
    // Guarded In-Memory LibraryDao (Enforces 999 SQL Variables & 2 MB CursorWindow)
    // -------------------------------------------------------------------------

    internal open class CursorWindowGuardedLibraryDao : LibraryDao() {
        val collections = LinkedHashMap<String, CollectionEntity>()
        val items = LinkedHashMap<String, ItemEntity>()
        val itemCollections = LinkedHashSet<ItemCollectionCrossRef>()
        val itemTags = LinkedHashMap<Pair<String, String>, ItemTagEntity>()
        val notes = LinkedHashMap<String, NoteEntity>()
        val attachments = LinkedHashMap<String, AttachmentEntity>()
        val bilingualPairs = LinkedHashMap<String, BilingualPairEntity>()
        val annotations = LinkedHashMap<String, AnnotationEntity>()
        val ftsEntries = mutableListOf<ItemFtsEntity>()
        var syncState: SyncStateEntity? = null

        /** The marker row `LibraryDao.markFtsRebuildPending` writes; `deleteAllFts` removes it. */
        var ftsRebuildPending: Boolean = false

        var getAllActiveItemsForFtsCalls: Int = 0
        var getAllItemTagsCalls: Int = 0
        var getAllActiveNotesForFtsCalls: Int = 0
        var getActiveNotesForFtsByParentsChunkCalls: Int = 0
        val ftsCallOrder = mutableListOf<String>()

        /** Green-phase FTS paging counters (same names as FakeLibraryDao's). */
        var getActiveItemsForFtsByKeysChunkCalls: Int = 0
        var itemsPageCalls: Int = 0
        var notesPageCalls: Int = 0
        var ftsInsertCalls: Int = 0
        var maxFtsItemTagsKeysPerQuery: Int = 0
        var maxFtsActiveItemsKeysPerQuery: Int = 0
        var maxFtsNotesParentsPerQuery: Int = 0
        var maxFtsNotesPageRows: Int = 0
        var maxFtsInsertBatchEntries: Int = 0
        var maxFtsItemsPageRows: Int = 0
        var ftsInsertObservedEntriesTotal: Int = 0
        val deleteChunkSizes = mutableListOf<Int>()
        val deleteChunkKeys = mutableListOf<List<String>>()

        /**
         * Stable insertion-order note row ids (1..n) assigned once per note key, and the paging
         * mode used by [fetchActiveNotesForFtsPage] (primary OFFSET or keyset cursor).
         */
        val noteRowIds = HashMap<String, Long>()
        private var nextNoteRowId = 0L
        var notesPagingMode: NotesPagingMode = NotesPagingMode.PRIMARY_OFFSET

        var directNoteReadCalls: Int = 0
        var htmlChunkReadCalls: Int = 0
        var maxFtsChunkSize: Int = 0
        val refreshedFlagKeys = mutableListOf<String>()

        private fun checkBindLimit(keys: List<String>, methodName: String) {
            require(keys.size <= 999) {
                "Simulated SQLiteException: too many SQL variables (${keys.size}) in $methodName"
            }
        }

        /** Emulate SQLite SUBSTR/LENGTH semantics (code points, not UTF-16 units). */
        private fun String.sqliteSubstr(offset: Int, length: Int): String {
            val codePoints = codePoints().toArray()
            val start = (offset - 1).coerceAtLeast(0)
            if (start >= codePoints.size) return ""
            val end = minOf(codePoints.size, start + length)
            return String(codePoints, start, end - start)
        }

        private fun checkFtsChunkLimit(keys: List<String>, methodName: String) {
            maxFtsChunkSize = maxOf(maxFtsChunkSize, keys.size)
            checkBindLimit(keys, methodName)
        }

        private fun checkCursorWindowRow(note: NoteEntity, methodName: String) {
            val approxBytes = note.htmlContent.length + note.plainText.length
            if (approxBytes > 2_000_000) {
                throw IllegalStateException(
                    "Simulated SQLiteBlobTooBigException: Row too big ($approxBytes bytes) in $methodName"
                )
            }
        }

        /**
         * Mirrors `NOTE_PARENT_NOT_TRASHED_SQL`: a note stays in the cross-item note queries only
         * while its parent item is neither trashed nor deleted. Standalone notes and notes whose
         * parent row is missing stay visible.
         */
        private fun NoteEntity.hasLiveParent(): Boolean =
            parentItemKey?.let { parentKey ->
                items[parentKey]?.let { !it.deleted && !it.isTrashed } ?: true
            } ?: true

        private fun ItemEntity.toListRow(): ItemListRow = ItemListRow(
            key = key,
            itemType = itemType,
            title = title,
            creatorsSummary = creatorsSummary,
            date = date,
            year = year,
            publicationTitle = publicationTitle,
            dateAdded = dateAdded,
            dateModified = dateModified,
            isRead = isRead,
            lastReadAt = lastReadAt,
            hasPdfAttachment = hasPdfAttachment,
            hasBilingualDualPdf = hasBilingualDualPdf,
            hasCachedPdf = hasCachedPdf
        )

        override fun observeAllItems(): Flow<List<ItemEntity>> =
            flowOf(items.values.filter { !it.deleted && !it.isTrashed })

        override fun observeItemsByCollection(collectionKey: String): Flow<List<ItemEntity>> {
            val keys = itemCollections.filter { it.collectionKey == collectionKey }.map { it.itemKey }.toSet()
            return flowOf(items.values.filter { it.key in keys && !it.deleted && !it.isTrashed })
        }

        override fun observeItemsByCollectionsChunk(collectionKeys: List<String>): Flow<List<ItemEntity>> {
            checkBindLimit(collectionKeys, "observeItemsByCollectionsChunk")
            val colSet = collectionKeys.toSet()
            val keys = itemCollections.filter { it.collectionKey in colSet }.map { it.itemKey }.toSet()
            return flowOf(items.values.filter { it.key in keys && !it.deleted && !it.isTrashed })
        }

        override fun observeItemsByCollectionRecursive(rootCollectionKey: String): Flow<List<ItemEntity>> =
            observeItemsByCollections(
                LibraryQueryHelpers.collectSubcollectionKeys(rootCollectionKey, collections.values.toList())
            )

        override fun observeItemsByTag(tag: String): Flow<List<ItemEntity>> {
            val keys = itemTags.values.filter { it.tag == tag }.map { it.itemKey }.toSet()
            return flowOf(items.values.filter { it.key in keys && !it.deleted && !it.isTrashed })
        }

        override fun observeUnreadItems(): Flow<List<ItemEntity>> =
            flowOf(items.values.filter { !it.isRead && !it.deleted && !it.isTrashed })

        override fun observeRecentlyReadItems(limit: Int): Flow<List<ItemEntity>> =
            flowOf(items.values.filter { it.lastReadAt > 0 && !it.deleted && !it.isTrashed }.take(limit))

        override fun observeCachedItems(): Flow<List<ItemEntity>> = flowOf(emptyList())

        override fun observeAllNotes(): Flow<List<NoteEntity>> {
            val active = notes.values.filter { !it.isDeleted && it.hasLiveParent() }
            active.forEach { checkCursorWindowRow(it, "observeAllNotes") }
            return flowOf(active)
        }

        override fun observeAllNotesWithItemInfo(): Flow<List<NoteWithItemInfo>> {
            val active = notes.values.filter { !it.isDeleted && it.hasLiveParent() }
            active.forEach { checkCursorWindowRow(it, "observeAllNotesWithItemInfo") }
            return flowOf(active.map { NoteWithItemInfo(it, it.parentItemKey?.let { k -> items[k]?.title }) })
        }

        override fun observeStandaloneNotes(): Flow<List<NoteEntity>> =
            flowOf(notes.values.filter { it.parentItemKey == null && !it.isDeleted })

        override fun observeNotesForItem(itemKey: String): Flow<List<NoteEntity>> =
            flowOf(notes.values.filter { it.parentItemKey == itemKey && !it.isDeleted })

        override fun searchItemsFts(ftsQuery: String): Flow<List<ItemEntity>> = flowOf(emptyList())

        override fun searchItemsLike(pattern: String): Flow<List<ItemEntity>> = flowOf(emptyList())

        override fun observeItemWithDetails(itemKey: String): Flow<ItemWithDetails?> = flowOf(null)

        override suspend fun getItemWithDetails(itemKey: String): ItemWithDetails? = null

        override fun observeAllItemsCount(): Flow<Int> =
            flowOf(items.values.count { !it.deleted && !it.isTrashed })

        override fun observeUnreadItemsCount(): Flow<Int> =
            flowOf(items.values.count { !it.isRead && !it.deleted && !it.isTrashed })

        override fun observeRecentlyReadItemsCount(limit: Int): Flow<Int> =
            flowOf(minOf(limit, items.values.count { it.lastReadAt > 0 && !it.deleted && !it.isTrashed }))

        override fun observeCachedItemsCount(): Flow<Int> {
            val cachedItemKeys = attachments.values
                .filter { !it.isDeleted && it.isCachedLocally() }
                .mapNotNull { it.parentItemKey }
                .toSet()
            return flowOf(items.values.count { it.key in cachedItemKeys && !it.deleted && !it.isTrashed })
        }

        override fun observeAllNotesCount(): Flow<Int> =
            flowOf(notes.values.count { !it.isDeleted && it.hasLiveParent() })

        override suspend fun countActiveItems(): Int =
            items.values.count { !it.deleted && !it.isTrashed }

        override fun observeNoteCountsByItem(): Flow<List<ItemNoteCountRow>> =
            flowOf(
                notes.values
                    .filter { !it.isDeleted && !it.parentItemKey.isNullOrBlank() }
                    .groupingBy { it.parentItemKey!! }
                    .eachCount()
                    .map { (k, c) -> ItemNoteCountRow(k, c) }
            )

        override fun observeManualItemTags(): Flow<List<ItemManualTagRow>> =
            flowOf(
                itemTags.values
                    .filter { !it.isAutomatic }
                    .map { ItemManualTagRow(it.itemKey, it.tag) }
            )

        override fun observeSidebarCounts(limit: Int): Flow<SidebarCountsRow> {
            val activeItems = items.values.filter { !it.deleted && !it.isTrashed }
            val cachedItemKeys = attachments.values
                .filter { !it.isDeleted && it.isCachedLocally() }
                .mapNotNull { it.parentItemKey }
                .toSet()
            return flowOf(
                SidebarCountsRow(
                    allItems = activeItems.size,
                    unreadItems = activeItems.count { !it.isRead },
                    recentlyReadItems = minOf(limit, activeItems.count { it.lastReadAt > 0 }),
                    cachedItems = activeItems.count { it.key in cachedItemKeys },
                    allNotes = notes.values.count { !it.isDeleted && it.hasLiveParent() }
                )
            )
        }

        override fun observeListItemMeta(): Flow<List<ItemListMetaRow>> {
            val activeItems = items.values.filter { !it.deleted && !it.isTrashed }
            return flowOf(
                activeItems.map { item ->
                    ItemListMetaRow(
                        itemKey = item.key,
                        noteCount = notes.values.count { it.parentItemKey == item.key && !it.isDeleted },
                        manualTagsText = itemTags.values
                            .filter { it.itemKey == item.key && !it.isAutomatic }
                            .joinToString("\n") { it.tag }
                    )
                }
            )
        }

        override fun observeAllItemListRows(): Flow<List<ItemListRow>> =
            flowOf(items.values.filter { !it.deleted && !it.isTrashed }.map { it.toListRow() })

        override fun observeUnreadItemListRows(): Flow<List<ItemListRow>> =
            flowOf(items.values.filter { !it.isRead && !it.deleted && !it.isTrashed }.map { it.toListRow() })

        override fun observeRecentlyReadItemListRows(limit: Int): Flow<List<ItemListRow>> =
            flowOf(items.values.filter { it.lastReadAt > 0 && !it.deleted && !it.isTrashed }.take(limit).map { it.toListRow() })

        override fun observeCachedItemListRows(): Flow<List<ItemListRow>> = flowOf(emptyList())

        override fun observeItemListRowsByCollectionRecursive(rootCollectionKey: String): Flow<List<ItemListRow>> =
            flowOf(emptyList())

        override fun observeItemListRowsByTag(tag: String, includeAutomatic: Boolean): Flow<List<ItemListRow>> = flowOf(emptyList())

        override fun searchItemListRowsFts(ftsQuery: String): Flow<List<ItemSearchListRow>> = flowOf(emptyList())

        override fun searchItemListRowsLike(pattern: String): Flow<List<ItemSearchListRow>> = flowOf(emptyList())

        override fun searchItemListRowsLikeTerms(query: SupportSQLiteQuery): Flow<List<ItemSearchListRow>> = flowOf(emptyList())

        override fun searchNoteSummariesByTerms(query: SupportSQLiteQuery): Flow<List<NoteSummaryRow>> = flowOf(emptyList())

        override fun observeAllNoteSummaries(): Flow<List<NoteSummaryRow>> =
            flowOf(
                notes.values.filter { !it.isDeleted && it.hasLiveParent() }.map { n ->
                    NoteSummaryRow(
                        key = n.key,
                        parentItemKey = n.parentItemKey,
                        title = n.title,
                        previewText = n.plainText.take(500),
                        dateAdded = n.dateAdded,
                        dateModified = n.dateModified,
                        parentItemTitle = n.parentItemKey?.let { items[it]?.title }
                    )
                }
            )

        override fun searchNoteSummaries(pattern: String): Flow<List<NoteSummaryRow>> {
            val needle = pattern.removePrefix("%").removeSuffix("%")
            return flowOf(
                notes.values.filter { !it.isDeleted && it.hasLiveParent() }.filter { n ->
                    n.plainText.contains(needle, ignoreCase = true) ||
                        n.title.contains(needle, ignoreCase = true) ||
                        n.parentItemKey?.let { items[it]?.title }
                            ?.contains(needle, ignoreCase = true) == true
                }.map { n ->
                    NoteSummaryRow(
                        key = n.key,
                        parentItemKey = n.parentItemKey,
                        title = n.title,
                        previewText = n.plainText.take(500),
                        dateAdded = n.dateAdded,
                        dateModified = n.dateModified,
                        parentItemTitle = n.parentItemKey?.let { items[it]?.title }
                    )
                }
            )
        }

        override fun observeNoteSummariesForItem(itemKey: String): Flow<List<NoteSummaryRow>> =
            flowOf(
                notes.values.filter { it.parentItemKey == itemKey && !it.isDeleted }.map { n ->
                    NoteSummaryRow(
                        key = n.key,
                        parentItemKey = n.parentItemKey,
                        title = n.title,
                        previewText = n.plainText.take(500),
                        dateAdded = n.dateAdded,
                        dateModified = n.dateModified,
                        parentItemTitle = items[itemKey]?.title
                    )
                }
            )

        override fun observeItemCoreDetails(itemKey: String): Flow<ItemCoreDetails?> = flowOf(null)

        override suspend fun getItemCoreDetails(itemKey: String): ItemCoreDetails? = null

        /** Times the lightweight continue-reading probe was subscribed; target pairs in order. */
        var observeContinueReadingTargetLiveCalls: Int = 0
        val observedContinueReadingTargets = mutableListOf<Pair<String, String>>()

        override fun observeContinueReadingTargetLive(
            itemKey: String,
            attachmentKey: String
        ): Flow<Boolean> {
            observeContinueReadingTargetLiveCalls++
            observedContinueReadingTargets += itemKey to attachmentKey
            val item = items[itemKey]
            val attachment = attachments[attachmentKey]
            return flowOf(
                item != null && !item.deleted && !item.isTrashed &&
                    attachment != null &&
                    attachment.parentItemKey == itemKey &&
                    !attachment.isDeleted &&
                    attachment.isPdf()
            )
        }

        override suspend fun getNoteMetaWithLengths(noteKey: String): NoteMetaWithLengths? {
            val n = notes[noteKey] ?: return null
            return NoteMetaWithLengths(
                key = n.key,
                parentItemKey = n.parentItemKey,
                title = n.title,
                dateAdded = n.dateAdded,
                dateModified = n.dateModified,
                version = n.version,
                isDeleted = n.isDeleted,
                // SQLite LENGTH() counts Unicode code points, not UTF-16 units.
                htmlLength = n.htmlContent.codePointCount(0, n.htmlContent.length),
                plainTextLength = n.plainText.codePointCount(0, n.plainText.length)
            )
        }

        override suspend fun getNoteByKeyDirect(noteKey: String): NoteEntity? {
            directNoteReadCalls++
            val note = notes[noteKey] ?: return null
            checkCursorWindowRow(note, "getNoteByKeyDirect")
            return note
        }

        override suspend fun getNoteVersionsByKeys(keys: List<String>): List<SyncedRecordKeyVersion> {
            checkBindLimit(keys, "getNoteVersionsByKeys")
            return keys.mapNotNull { key ->
                notes[key]?.let { SyncedRecordKeyVersion(it.key, it.version) }
            }
        }

        override suspend fun getNoteHtmlChunk(noteKey: String, offset: Int, length: Int): String? {
            htmlChunkReadCalls++
            require(length <= 500_000) { "Chunk size too large for CursorWindow: $length" }
            val html = notes[noteKey]?.htmlContent ?: return null
            return html.sqliteSubstr(offset, length)
        }

        override suspend fun getNotePlainTextChunk(noteKey: String, offset: Int, length: Int): String? {
            require(length <= 500_000) { "Chunk size too large for CursorWindow: $length" }
            val plain = notes[noteKey]?.plainText ?: return null
            return plain.sqliteSubstr(offset, length)
        }

        override fun observeAllCollections(): Flow<List<CollectionEntity>> =
            flowOf(collections.values.filter { !it.isDeleted })

        override suspend fun getAllCollections(): List<CollectionEntity> =
            collections.values.filter { !it.isDeleted }

        override fun observeCollectionsWithCount(): Flow<List<CollectionWithCount>> = flowOf(emptyList())

        override fun observeActiveCollectionItemMemberships(): Flow<List<CollectionItemMembership>> =
            flowOf(emptyList())

        override fun observeTags(includeAutomatic: Boolean): Flow<List<TagWithCount>> = flowOf(emptyList())

        override fun observeAttachmentsForItem(itemKey: String): Flow<List<AttachmentEntity>> =
            flowOf(attachments.values.filter { it.parentItemKey == itemKey && !it.isDeleted })

        override fun observeAttachmentByKey(attachmentKey: String): Flow<AttachmentEntity?> =
            flowOf(attachments[attachmentKey])

        override fun observeBilingualPair(itemKey: String): Flow<BilingualPairEntity?> =
            flowOf(bilingualPairs[itemKey])

        override suspend fun getBilingualPair(itemKey: String): BilingualPairEntity? =
            bilingualPairs[itemKey]

        override suspend fun upsertBilingualPair(pair: BilingualPairEntity) {
            bilingualPairs[pair.itemKey] = pair
        }

        override suspend fun deleteBilingualPair(itemKey: String) {
            bilingualPairs.remove(itemKey)
        }

        override suspend fun deleteAllBilingualPairs() {
            bilingualPairs.clear()
        }

        override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? =
            attachments[attachmentKey]

        override suspend fun getAttachmentsByKeys(keys: List<String>): List<AttachmentEntity> {
            checkBindLimit(keys, "getAttachmentsByKeys")
            return keys.mapNotNull { attachments[it] }
        }

        override suspend fun getAttachmentsForItem(itemKey: String): List<AttachmentEntity> =
            attachments.values.filter { it.parentItemKey == itemKey && !it.isDeleted }

        override suspend fun getAttachmentsForItemsChunk(itemKeys: List<String>): List<AttachmentEntity> {
            checkBindLimit(itemKeys, "getAttachmentsForItemsChunk")
            val wanted = itemKeys.toSet()
            return attachments.values
                .filter { it.parentItemKey in wanted }
                .sortedWith(compareBy<AttachmentEntity> { it.parentItemKey.orEmpty() }.thenBy { it.key })
        }

        override suspend fun getBilingualPairsForItemsChunk(itemKeys: List<String>): List<BilingualPairEntity> {
            checkBindLimit(itemKeys, "getBilingualPairsForItemsChunk")
            val wanted = itemKeys.toSet()
            return bilingualPairs.values.filter { it.itemKey in wanted }
        }

        override suspend fun getItemsWithReadTimestamps(): List<ReadingProgressItemRow> =
            items.values
                .filter { it.lastReadAt > 0 }
                .sortedBy { it.key }
                .map { ReadingProgressItemRow(it.key, it.isRead, it.lastReadAt) }

        override suspend fun getAttachmentsWithReadingPosition(): List<ReadingProgressAttachmentRow> =
            attachments.values
                .filter { it.lastReadPage > 0 }
                .sortedBy { it.key }
                .map { ReadingProgressAttachmentRow(it.key, it.lastReadPage, it.totalPages) }

        override suspend fun getItemsWithReadStateChunk(keys: List<String>): List<ReadingProgressItemRow> {
            checkBindLimit(keys, "getItemsWithReadStateChunk")
            return keys.mapNotNull { key ->
                items[key]?.let { ReadingProgressItemRow(it.key, it.isRead, it.lastReadAt) }
            }
        }

        override suspend fun getAttachmentPageStatesChunk(
            keys: List<String>
        ): List<ReadingProgressAttachmentRow> {
            checkBindLimit(keys, "getAttachmentPageStatesChunk")
            return keys.mapNotNull { key ->
                attachments[key]?.let {
                    ReadingProgressAttachmentRow(it.key, it.lastReadPage, it.totalPages)
                }
            }
        }

        override suspend fun applyImportedItemProgress(
            itemKey: String,
            isRead: Boolean,
            lastReadAt: Long
        ): Int {
            val item = items[itemKey] ?: return 0
            if (item.lastReadAt != 0L) return 0
            items[itemKey] = item.copy(isRead = isRead, lastReadAt = lastReadAt)
            return 1
        }

        override suspend fun applyImportedAttachmentProgress(
            attachmentKey: String,
            lastReadPage: Int,
            totalPages: Int
        ): Int {
            val attachment = attachments[attachmentKey] ?: return 0
            if (attachment.lastReadPage != 0) return 0
            attachments[attachmentKey] = attachment.copy(
                lastReadPage = lastReadPage,
                totalPages = if (totalPages > 0) totalPages else attachment.totalPages
            )
            return 1
        }

        override suspend fun getPdfAttachmentsInCollectionsChunk(
            collectionKeys: List<String>
        ): List<AttachmentEntity> {
            checkBindLimit(collectionKeys, "getPdfAttachmentsInCollectionsChunk")
            val colSet = collectionKeys.toSet()
            val itemKeys = itemCollections.filter { it.collectionKey in colSet }.map { it.itemKey }.toSet()
            return attachments.values.filter {
                it.parentItemKey in itemKeys && !it.isDeleted && it.isPdf()
            }
        }

        override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> = emptyList()

        override fun observeCachedAttachments(): Flow<List<AttachmentEntity>> = flowOf(emptyList())

        override suspend fun getTotalCachedBytes(): Long = 0L

        override suspend fun getCachedFileCount(): Int = 0

        override suspend fun updateAttachmentCache(
            attachmentKey: String,
            localCachePath: String?,
            remoteETag: String?,
            cachedSizeBytes: Long,
            lastOpenedAt: Long
        ) = Unit

        override suspend fun updateAttachmentCacheIfIdentityMatches(
            attachmentKey: String,
            localCachePath: String?,
            remoteETag: String?,
            cachedSizeBytes: Long,
            lastOpenedAt: Long,
            expectedVersion: Long,
            expectedFilename: String,
            expectedMd5: String
        ): Int = synchronized(attachments) {
            val existing = attachments[attachmentKey] ?: return@synchronized 0
            if (existing.isDeleted) return@synchronized 0
            if (existing.version != expectedVersion) return@synchronized 0
            if (existing.filename != expectedFilename) return@synchronized 0
            val normalizedExpected = io.github.lionelsy.zoteroreader.data.onedrive.normalizePublishMd5(expectedMd5)
            val normalizedStored = io.github.lionelsy.zoteroreader.data.onedrive.normalizePublishMd5(existing.md5)
            if (normalizedStored != normalizedExpected) return@synchronized 0
            attachments[attachmentKey] = existing.copy(
                localCachePath = localCachePath,
                remoteETag = remoteETag,
                cachedSizeBytes = cachedSizeBytes,
                lastOpenedAt = if (lastOpenedAt > 0L) lastOpenedAt else existing.lastOpenedAt
            )
            1
        }

        override suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long) = Unit

        override suspend fun updateReadProgress(
            attachmentKey: String,
            lastReadPage: Int,
            totalPages: Int,
            lastOpenedAt: Long
        ) = Unit

        override suspend fun clearAttachmentCache(attachmentKey: String) = Unit

        override suspend fun clearAttachmentCacheIfPathMatches(
            attachmentKey: String,
            expectedPath: String
        ): Int = 0

        override suspend fun clearAllAttachmentCaches() = Unit

        override fun observeAnnotationsForAttachment(attachmentKey: String): Flow<List<AnnotationEntity>> =
            flowOf(emptyList())

        override fun observeAnnotationsForItem(itemKey: String): Flow<List<AnnotationEntity>> =
            flowOf(emptyList())

        override suspend fun getItemsByKeys(keys: List<String>): List<ItemEntity> {
            checkBindLimit(keys, "getItemsByKeys")
            return keys.mapNotNull { items[it] }
        }

        override suspend fun getItemLocalStatesByKeys(keys: List<String>): List<ItemLocalStateRow> {
            checkBindLimit(keys, "getItemLocalStatesByKeys")
            return keys.mapNotNull { k ->
                items[k]?.let { ItemLocalStateRow(it.key, it.isRead, it.lastReadAt, it.hasPdfAttachment, it.hasBilingualDualPdf, it.hasCachedPdf) }
            }
        }

        override suspend fun getAnnotationVersionsByKeys(
            keys: List<String>
        ): List<SyncedRecordKeyVersion> {
            checkBindLimit(keys, "getAnnotationVersionsByKeys")
            return keys.mapNotNull { key ->
                annotations[key]?.let { SyncedRecordKeyVersion(it.key, it.version) }
            }
        }

        override suspend fun getAllActiveItems(): List<ItemEntity> =
            items.values.filter { !it.deleted && !it.isTrashed }

        override suspend fun getAllItemTags(): List<ItemTagEntity> {
            getAllItemTagsCalls++
            ftsCallOrder += "getAllItemTags"
            return itemTags.values.toList()
        }

        override suspend fun getAllActiveNotes(): List<NoteEntity> {
            val active = notes.values.filter { !it.isDeleted }
            active.forEach { checkCursorWindowRow(it, "getAllActiveNotes") }
            return active
        }

        override suspend fun getAllActiveItemsForFts(): List<ItemFtsSourceRow> {
            getAllActiveItemsForFtsCalls++
            ftsCallOrder += "getAllActiveItemsForFts"
            return items.values.filter { !it.deleted && !it.isTrashed }.map {
                ItemFtsSourceRow(
                    key = it.key,
                    title = it.title,
                    creatorsSummary = it.creatorsSummary,
                    creatorsJson = it.creatorsJson,
                    publicationTitle = it.publicationTitle,
                    abstractNote = it.abstractNote.take(8_000)
                )
            }
        }

        override suspend fun getAllActiveNotesForFts(): List<NoteFtsSourceRow> {
            getAllActiveNotesForFtsCalls++
            ftsCallOrder += "getAllActiveNotesForFts"
            return notes.values.filter { !it.isDeleted && it.parentItemKey != null }.map {
                NoteFtsSourceRow(
                    parentItemKey = it.parentItemKey,
                    title = it.title,
                    plainText = it.plainText.take(32_000)
                )
            }
        }

        override suspend fun deleteFtsEntriesForItemsChunk(itemKeys: List<String>) {
            checkFtsChunkLimit(itemKeys, "deleteFtsEntriesForItemsChunk")
            deleteChunkSizes.add(itemKeys.size)
            deleteChunkKeys.add(itemKeys.toList())
            val keySet = itemKeys.toSet()
            ftsEntries.removeAll { it.itemKey in keySet }
        }

        /**
         * Stable insertion-order note row ids: the first page call assigns 1..n following
         * [notes] insertion order; existing ids never change, deleted notes keep theirs, and a
         * value update keeps the note's id.
         */
        private fun ensureNoteRowIdsAssigned() {
            for (key in notes.keys) {
                if (noteRowIds[key] == null) {
                    noteRowIds[key] = ++nextNoteRowId
                }
            }
        }

        private fun activeFtsItemsSorted(): List<ItemEntity> =
            items.values
                .filter { !it.deleted && !it.isTrashed }
                .sortedWith(Comparator<ItemEntity> { a, b -> legacyCompareSqliteBinary(a.key, b.key) })

        private fun ItemEntity.toFtsSourceRow(): ItemFtsSourceRow = ItemFtsSourceRow(
            key = key,
            title = title,
            creatorsSummary = creatorsSummary,
            creatorsJson = creatorsJson,
            publicationTitle = publicationTitle,
            abstractNote = abstractNote.sqliteSubstr(1, 8_000)
        )

        /**
         * Shared notes page computation for both the `@Query`-shaped entry point and the
         * adapter override: active notes of the requested parents, projected with SQLite
         * SUBSTR semantics, ordered by (SQLite BINARY parent, stable rowId). In
         * [NotesPagingMode.PRIMARY_OFFSET] the request window is `drop(offset).take(limit)`;
         * in [NotesPagingMode.KEYSET] rows must be strictly past the `(afterParentKey,
         * afterRowId)` cursor. Both modes yield the same rows on the same ordered fixture.
         * Unlike the legacy whole-chunk note read this projected page never touches
         * `htmlContent`, so no CursorWindow row-size guard is applied here.
         */
        private fun activeNotesForParentsPage(request: FtsNotesPageRequest): List<NoteFtsPageRow> {
            // Primary query binds the parents plus :limit and :offset.
            checkBindLimit(request.parentItemKeys + listOf("", ""), "getActiveNotesForFtsPage")
            ensureNoteRowIdsAssigned()
            val parentSet = request.parentItemKeys.toSet()
            val ordered = notes.values
                .mapNotNull { note ->
                    val parent = note.parentItemKey
                    if (note.isDeleted || parent == null || parent !in parentSet) {
                        return@mapNotNull null
                    }
                    NoteFtsPageRow(
                        parentItemKey = parent,
                        title = note.title,
                        plainText = note.plainText.sqliteSubstr(1, 32_000),
                        rowId = noteRowIds.getValue(note.key)
                    )
                }
                .sortedWith(Comparator<NoteFtsPageRow> { a, b ->
                    val byParent = legacyCompareSqliteBinary(
                        a.parentItemKey.orEmpty(),
                        b.parentItemKey.orEmpty()
                    )
                    if (byParent != 0) byParent else a.rowId.compareTo(b.rowId)
                })
            return when (notesPagingMode) {
                NotesPagingMode.PRIMARY_OFFSET -> ordered.drop(request.offset).take(request.limit)
                NotesPagingMode.KEYSET -> ordered
                    .filter { row ->
                        val parent = row.parentItemKey.orEmpty()
                        legacyCompareSqliteBinary(parent, request.afterParentKey) > 0 ||
                            (parent == request.afterParentKey && row.rowId > request.afterRowId)
                    }
                    .take(request.limit)
            }
        }

        override suspend fun getActiveItemsForFtsFirstPage(limit: Int): List<ItemFtsSourceRow> {
            itemsPageCalls++
            val page = activeFtsItemsSorted().take(limit).map { it.toFtsSourceRow() }
            maxFtsItemsPageRows = maxOf(maxFtsItemsPageRows, page.size)
            return page
        }

        override suspend fun getActiveItemsForFtsAfterKey(
            afterKey: String,
            limit: Int
        ): List<ItemFtsSourceRow> {
            itemsPageCalls++
            val page = activeFtsItemsSorted()
                .filter { legacyCompareSqliteBinary(it.key, afterKey) > 0 }
                .take(limit)
                .map { it.toFtsSourceRow() }
            maxFtsItemsPageRows = maxOf(maxFtsItemsPageRows, page.size)
            return page
        }

        override suspend fun getActiveNotesForFtsPage(
            parentItemKeys: List<String>,
            limit: Int,
            offset: Int
        ): List<NoteFtsPageRow> = activeNotesForParentsPage(
            FtsNotesPageRequest(
                parentItemKeys = parentItemKeys,
                limit = limit,
                offset = offset
            )
        )

        override suspend fun fetchActiveNotesForFtsPage(
            request: FtsNotesPageRequest
        ): List<NoteFtsPageRow> {
            notesPageCalls++
            maxFtsNotesParentsPerQuery = maxOf(maxFtsNotesParentsPerQuery, request.parentItemKeys.size)
            val page = activeNotesForParentsPage(request)
            maxFtsNotesPageRows = maxOf(maxFtsNotesPageRows, page.size)
            return page
        }

        override suspend fun getActiveItemsForFtsByKeysChunk(
            itemKeys: List<String>
        ): List<ItemFtsSourceRow> {
            checkFtsChunkLimit(itemKeys, "getActiveItemsForFtsByKeysChunk")
            getActiveItemsForFtsByKeysChunkCalls++
            maxFtsActiveItemsKeysPerQuery = maxOf(maxFtsActiveItemsKeysPerQuery, itemKeys.size)
            val keySet = itemKeys.toSet()
            return activeFtsItemsSorted()
                .filter { it.key in keySet }
                .map { it.toFtsSourceRow() }
        }

        override suspend fun getActiveNotesForFtsByParentsChunk(
            parentItemKeys: List<String>
        ): List<NoteFtsSourceRow> {
            getActiveNotesForFtsByParentsChunkCalls++
            ftsCallOrder += "getActiveNotesForFtsByParentsChunk"
            checkFtsChunkLimit(parentItemKeys, "getActiveNotesForFtsByParentsChunk")
            val parentSet = parentItemKeys.toSet()
            return notes.values
                .filter {
                    !it.isDeleted &&
                        !it.parentItemKey.isNullOrBlank() &&
                        it.parentItemKey in parentSet
                }
                .map {
                    NoteFtsSourceRow(
                        parentItemKey = it.parentItemKey,
                        title = it.title,
                        plainText = it.plainText.take(32_000)
                    )
                }
        }

        override suspend fun getItemTagsForItemsChunk(itemKeys: List<String>): List<ItemTagEntity> {
            checkFtsChunkLimit(itemKeys, "getItemTagsForItemsChunk")
            maxFtsItemTagsKeysPerQuery = maxOf(maxFtsItemTagsKeysPerQuery, itemKeys.size)
            val keySet = itemKeys.toSet()
            return itemTags.values
                .filter { it.itemKey in keySet }
                .sortedWith(Comparator<ItemTagEntity> { a, b ->
                    val byItem = legacyCompareSqliteBinary(a.itemKey, b.itemKey)
                    if (byItem != 0) byItem else legacyCompareSqliteBinary(a.tag, b.tag)
                })
        }

        override suspend fun getNoteParentItemKeysChunk(noteKeys: List<String>): List<String> {
            checkBindLimit(noteKeys, "getNoteParentItemKeysChunk")
            val keySet = noteKeys.toSet()
            return notes.values
                .filter { it.key in keySet && !it.parentItemKey.isNullOrBlank() }
                .mapNotNull { it.parentItemKey }
                .distinct()
        }

        override suspend fun markItemRead(itemKey: String, isRead: Boolean, lastReadAt: Long) = Unit

        override suspend fun toggleItemRead(itemKey: String, lastReadAt: Long): Int = 0

        override suspend fun refreshItemAttachmentFlags(itemKey: String) {
            refreshedFlagKeys.add(itemKey)
        }

        override suspend fun refreshAllItemAttachmentFlags() = Unit

        override fun observeSyncState(): Flow<SyncStateEntity?> = flowOf(syncState)

        override suspend fun getSyncState(): SyncStateEntity? = syncState

        override suspend fun upsertSyncState(state: SyncStateEntity) {
            syncState = state
        }

        override suspend fun upsertCollections(collections: List<CollectionEntity>) {
            collections.forEach { this.collections[it.key] = it }
        }

        override suspend fun upsertItems(items: List<ItemEntity>) {
            items.forEach { this.items[it.key] = it }
        }

        override suspend fun upsertItemCollectionCrossRefs(refs: List<ItemCollectionCrossRef>) {
            itemCollections.addAll(refs)
        }

        override suspend fun deleteCollectionsForItemsChunk(itemKeys: List<String>) {
            checkBindLimit(itemKeys, "deleteCollectionsForItemsChunk")
            val keySet = itemKeys.toSet()
            itemCollections.removeAll { it.itemKey in keySet }
        }

        override suspend fun upsertItemTags(tags: List<ItemTagEntity>) {
            tags.forEach { itemTags[it.itemKey to it.tag] = it }
        }

        override suspend fun deleteTagsForItemsChunk(itemKeys: List<String>) {
            checkBindLimit(itemKeys, "deleteTagsForItemsChunk")
            val keySet = itemKeys.toSet()
            itemTags.keys.removeAll { it.first in keySet }
        }

        override suspend fun upsertNotes(notes: List<NoteEntity>) {
            notes.forEach { this.notes[it.key] = it }
        }

        override suspend fun upsertAttachments(attachments: List<AttachmentEntity>) {
            attachments.forEach { this.attachments[it.key] = it }
        }

        override suspend fun upsertAnnotations(annotations: List<AnnotationEntity>) {
            annotations.forEach { this.annotations[it.key] = it }
        }

        override suspend fun markCollectionsDeletedChunk(keys: List<String>) {
            checkBindLimit(keys, "markCollectionsDeletedChunk")
            keys.forEach { k -> collections[k]?.let { collections[k] = it.copy(isDeleted = true) } }
        }

        override suspend fun markItemsDeletedChunk(keys: List<String>) {
            checkBindLimit(keys, "markItemsDeletedChunk")
            keys.forEach { k -> items[k]?.let { items[k] = it.copy(deleted = true) } }
        }

        override suspend fun markNotesDeletedChunk(keys: List<String>) {
            checkBindLimit(keys, "markNotesDeletedChunk")
            keys.forEach { k -> notes[k]?.let { notes[k] = it.copy(isDeleted = true) } }
        }

        override suspend fun markAttachmentsDeletedChunk(keys: List<String>) {
            checkBindLimit(keys, "markAttachmentsDeletedChunk")
            keys.forEach { k -> attachments[k]?.let { attachments[k] = it.copy(isDeleted = true) } }
        }

        override suspend fun markAnnotationsDeletedChunk(keys: List<String>) {
            checkBindLimit(keys, "markAnnotationsDeletedChunk")
            keys.forEach { k -> annotations[k]?.let { annotations[k] = it.copy(isDeleted = true) } }
        }

        override suspend fun deleteAllFts() {
            ftsCallOrder += "deleteAllFts"
            ftsEntries.clear()
            ftsRebuildPending = false
        }

        override suspend fun markFtsRebuildPending() {
            ftsRebuildPending = true
        }

        override suspend fun isFtsRebuildPending(): Boolean = ftsRebuildPending

        override suspend fun insertFtsEntries(entries: List<ItemFtsEntity>) {
            ftsInsertCalls++
            ftsInsertObservedEntriesTotal += entries.size
            maxFtsInsertBatchEntries = maxOf(maxFtsInsertBatchEntries, entries.size)
            ftsCallOrder += "insertFtsEntries"
            ftsEntries.addAll(entries)
        }

        override suspend fun deleteAllCollections() {
            collections.clear()
        }

        override suspend fun deleteAllItems() {
            items.clear()
        }

        override suspend fun deleteAllItemCollections() {
            itemCollections.clear()
        }

        override suspend fun deleteAllItemTags() {
            itemTags.clear()
        }

        override suspend fun deleteAllNotes() {
            notes.clear()
        }

        override suspend fun deleteAllAttachments() {
            attachments.clear()
        }

        override suspend fun deleteAllAnnotations() {
            annotations.clear()
        }

        override suspend fun deleteSyncState() {
            syncState = null
        }
    }

    private class OversizedItemRowGuardDao : CursorWindowGuardedLibraryDao() {
        override suspend fun getItemsByKeys(keys: List<String>): List<ItemEntity> {
            return keys.mapNotNull { items[it] }.onEach { item ->
                val rowBytesUtf8 = item.title.toByteArray(Charsets.UTF_8).size +
                    item.abstractNote.toByteArray(Charsets.UTF_8).size +
                    item.extra.toByteArray(Charsets.UTF_8).size +
                    item.creatorsJson.toByteArray(Charsets.UTF_8).size
                if (rowBytesUtf8 > 2_000_000) {
                    throw IllegalStateException(
                        "Simulated SQLiteBlobTooBigException: Row too big ($rowBytesUtf8 bytes) in getItemsByKeys"
                    )
                }
            }
        }
    }

    @Test
    fun upsertItemsPreservingLocalState_mergesLegacyOversizedItemWithoutWholeRowRead() = runBlocking {
        val dao = OversizedItemRowGuardDao()
        val legacyOversized = ItemEntity(
            key = "LEGACY_BIG",
            itemType = "journalArticle",
            title = "Legacy " + "T".repeat(600_000),
            creatorsJson = "[]",
            abstractNote = "A".repeat(1_500_000),
            extra = "E".repeat(100_000),
            version = 1L,
            isRead = true,
            lastReadAt = 777L,
            hasPdfAttachment = true,
            hasBilingualDualPdf = true,
            hasCachedPdf = true
        )
        dao.upsertItems(listOf(legacyOversized))
        val guardError = runCatching { dao.getItemsByKeys(listOf(legacyOversized.key)) }.exceptionOrNull()
        val guardMessage = (guardError as? IllegalStateException)?.message.orEmpty()
        assertTrue(
            "the oversized legacy row must trip the whole-row guard, got: $guardError",
            guardError is IllegalStateException &&
                guardMessage.startsWith("Simulated SQLiteBlobTooBigException")
        )
        val incoming = ItemEntity(
            key = "LEGACY_BIG",
            itemType = "journalArticle",
            title = "Healed title",
            creatorsJson = "[]",
            abstractNote = "short abstract",
            extra = "",
            version = 2L,
            isRead = false,
            lastReadAt = 0L,
            hasPdfAttachment = false,
            hasBilingualDualPdf = false,
            hasCachedPdf = false
        )
        dao.upsertItemsPreservingLocalState(listOf(incoming))
        val merged = dao.items.getValue("LEGACY_BIG")
        assertEquals("Healed title", merged.title)
        assertEquals("short abstract", merged.abstractNote)
        assertEquals("", merged.extra)
        assertEquals(2L, merged.version)
        assertTrue(merged.isRead)
        assertEquals(777L, merged.lastReadAt)
        assertTrue(merged.hasPdfAttachment)
        assertTrue(merged.hasBilingualDualPdf)
        assertTrue(merged.hasCachedPdf)
    }

    @Test
    fun upsertItemsPreservingLocalState_preservesLocalStateOnNormalMerge() = runBlocking {
        val dao = CursorWindowGuardedLibraryDao()
        val existing = ItemEntity(
            key = "ITEM_MERGE",
            itemType = "journalArticle",
            title = "Old title",
            abstractNote = "old abstract",
            extra = "old extra",
            version = 1L,
            isRead = true,
            lastReadAt = 555L,
            hasPdfAttachment = true,
            hasBilingualDualPdf = true,
            hasCachedPdf = true
        )
        dao.upsertItems(listOf(existing))
        val incomingUpdate = existing.copy(
            title = "New title",
            abstractNote = "new abstract",
            extra = "new extra",
            version = 2L,
            isRead = false,
            lastReadAt = 0L,
            hasPdfAttachment = false,
            hasBilingualDualPdf = false,
            hasCachedPdf = false
        )
        val incomingNew = ItemEntity(
            key = "ITEM_NEW",
            itemType = "journalArticle",
            title = "Brand new",
            abstractNote = "fresh body",
            version = 1L
        )
        dao.upsertItemsPreservingLocalState(listOf(incomingUpdate, incomingNew))
        val merged = dao.items.getValue("ITEM_MERGE")
        assertEquals("New title", merged.title)
        assertEquals("new abstract", merged.abstractNote)
        assertEquals("new extra", merged.extra)
        assertEquals(2L, merged.version)
        assertTrue(merged.isRead)
        assertEquals(555L, merged.lastReadAt)
        assertTrue(merged.hasPdfAttachment)
        assertTrue(merged.hasBilingualDualPdf)
        assertTrue(merged.hasCachedPdf)
        assertEquals(incomingNew, dao.items.getValue("ITEM_NEW"))
    }
}
