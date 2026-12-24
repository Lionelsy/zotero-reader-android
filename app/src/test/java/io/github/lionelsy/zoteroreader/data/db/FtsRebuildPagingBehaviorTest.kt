package io.github.lionelsy.zoteroreader.data.db

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Baseline-red behaviour tests for P1-6 (paged FTS rebuild).
 *
 * Red at baseline `bccf882` (with the test-only prep applied to
 * [LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao]):
 * - D1 [rebuildFtsIndex_doesNotCallLegacyUnboundedQueries]
 * - D2 [rebuildFtsIndex_deletesAllFtsBeforeReadingSources]
 * - D3 [rebuildFtsIndexForItems_doesNotCallLegacyWholeChunkNotesQuery]
 *
 * The green-phase C2 author appends the paging, early-stop and oracle tests to this file. These
 * red tests only use baseline symbols plus the prep counters on the fake DAO.
 */
class FtsRebuildPagingBehaviorTest {

    @Test
    fun rebuildFtsIndex_doesNotCallLegacyUnboundedQueries() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        dao.items["ITEM0001"] = ItemEntity(
            key = "ITEM0001",
            itemType = "journalArticle",
            title = "Alpha world",
            creatorsJson = """[{"creatorType":"author","firstName":"Ada","lastName":"Lovelace"}]""",
            creatorsSummary = "Author A",
            publicationTitle = "Venue A",
            abstractNote = "abstract a"
        )
        dao.items["ITEM0002"] = ItemEntity(
            key = "ITEM0002",
            itemType = "journalArticle",
            title = "Beta model",
            creatorsSummary = "Author B",
            publicationTitle = "Venue B",
            abstractNote = "abstract b"
        )
        dao.itemTags[Pair("ITEM0001", "alpha-tag")] = ItemTagEntity("ITEM0001", "alpha-tag")
        dao.itemTags[Pair("ITEM0002", "beta-tag")] = ItemTagEntity("ITEM0002", "beta-tag")
        dao.notes["NOTE0001"] = NoteEntity(
            key = "NOTE0001",
            parentItemKey = "ITEM0001",
            title = "",
            plainText = "alpha note body"
        )
        dao.notes["NOTE0002"] = NoteEntity(
            key = "NOTE0002",
            parentItemKey = "ITEM0002",
            title = "",
            plainText = "beta note body"
        )

        dao.rebuildFtsIndex()

        assertEquals(0, dao.getAllActiveItemsForFtsCalls)
        assertEquals(0, dao.getAllItemTagsCalls)
        assertEquals(0, dao.getAllActiveNotesForFtsCalls)
        // Behaviour that must hold both before and after the paged rebuild.
        assertTrue(dao.ftsEntries.any { it.itemKey == "ITEM0001" })
        assertFalse(dao.ftsRebuildPending)
    }

    @Test
    fun rebuildFtsIndex_deletesAllFtsBeforeReadingSources() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        dao.items["ITEM0001"] = ItemEntity(
            key = "ITEM0001",
            itemType = "journalArticle",
            title = "Alpha world",
            creatorsSummary = "Author A",
            publicationTitle = "Venue A",
            abstractNote = "abstract a"
        )
        dao.itemTags[Pair("ITEM0001", "alpha-tag")] = ItemTagEntity("ITEM0001", "alpha-tag")
        dao.notes["NOTE0001"] = NoteEntity(
            key = "NOTE0001",
            parentItemKey = "ITEM0001",
            title = "",
            plainText = "alpha note body"
        )

        dao.rebuildFtsIndex()

        assertEquals("deleteAllFts", dao.ftsCallOrder.first())
        val deleteIndex = dao.ftsCallOrder.indexOf("deleteAllFts")
        val insertIndex = dao.ftsCallOrder.indexOf("insertFtsEntries")
        assertTrue("deleteAllFts must be recorded in ${dao.ftsCallOrder}", deleteIndex >= 0)
        if (insertIndex >= 0) {
            assertTrue(
                "deleteAllFts must run before insertFtsEntries: ${dao.ftsCallOrder}",
                deleteIndex < insertIndex
            )
        }
    }

    @Test
    fun rebuildFtsIndexForItems_doesNotCallLegacyWholeChunkNotesQuery() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        dao.items["P1000001"] = ItemEntity(
            key = "P1000001",
            itemType = "journalArticle",
            title = "Parent item",
            creatorsSummary = "Author P",
            publicationTitle = "Venue P",
            abstractNote = "abstract p"
        )
        dao.notes["PNOTE0001"] = NoteEntity(
            key = "PNOTE0001",
            parentItemKey = "P1000001",
            title = "",
            plainText = "first note body"
        )
        dao.notes["PNOTE0002"] = NoteEntity(
            key = "PNOTE0002",
            parentItemKey = "P1000001",
            title = "",
            plainText = "second note body"
        )

        dao.rebuildFtsIndexForItems(listOf("P1000001"))

        assertEquals(0, dao.getActiveNotesForFtsByParentsChunkCalls)
        assertTrue(
            "The rebuilt row must keep both notes' text",
            dao.ftsEntries.any {
                it.itemKey == "P1000001" &&
                    it.notesText.contains("first note body") &&
                    it.notesText.contains("second note body")
            }
        )
    }

    @Test
    fun rebuildFtsIndex_pagesItemsByHundredParentsByTwentyFiveAndInsertsPerBatch() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        val items = (0 until 150).map { i ->
            val key = "P%03d".format(i)
            item(key, title = "Title $key", abstractNote = "Abstract $key")
        }
        val notes = items.mapIndexed { i, entity ->
            note("N%03d".format(i), entity.key, plainText = "note body $i")
        }
        val tags = buildList {
            for (entity in items) {
                add(tag(entity.key, "zeta-${entity.key}"))
                add(tag(entity.key, "Alpha-${entity.key}"))
            }
        }
        for (entity in items) dao.items[entity.key] = entity
        for (n in notes) dao.notes[n.key] = n
        for (t in tags) dao.itemTags[Pair(t.itemKey, t.tag)] = t

        dao.rebuildFtsIndex()

        assertEquals(2, dao.itemsPageCalls) // 100 + 50
        assertTrue("item page rows must be <=100", dao.maxFtsItemsPageRows <= 100)
        assertEquals(100, dao.maxFtsItemsPageRows)
        assertTrue("tags keys must be <=25", dao.maxFtsItemTagsKeysPerQuery <= 25)
        assertEquals(25, dao.maxFtsItemTagsKeysPerQuery)
        assertTrue("notes parents must be <=25", dao.maxFtsNotesParentsPerQuery <= 25)
        assertEquals(25, dao.maxFtsNotesParentsPerQuery)
        assertTrue("notes page rows must be <=32", dao.maxFtsNotesPageRows <= 32)
        assertTrue("insert batch must be <=25", dao.maxFtsInsertBatchEntries <= 25)
        assertEquals(25, dao.maxFtsInsertBatchEntries)
        assertEquals(6, dao.ftsInsertCalls) // ceil(150 / 25) = 6: one insert per parent batch
        assertEquals(150, dao.ftsInsertObservedEntriesTotal)
        assertEquals(0, dao.getAllActiveItemsForFtsCalls)
        assertEquals(0, dao.getAllItemTagsCalls)
        assertEquals(0, dao.getAllActiveNotesForFtsCalls)
        assertEquals(0, dao.getActiveNotesForFtsByParentsChunkCalls)
        assertEquals("deleteAllFts", dao.ftsCallOrder.first())
        assertEquals(6, dao.notesPageCalls) // each batch has 25 notes < 32 -> one short page
        assertEquals(150, dao.ftsEntries.size)
        val expected = legacyExpectedEntriesForDao(items, tags, notes)
        assertFtsEntriesEqualByKey(expected, dao.ftsEntries)
    }

    @Test
    fun rebuildFtsIndex_singleParentFortyNotesPagesAt32AndCapsAt32000() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        val p0 = item("P0")
        val p1 = item("P1")
        dao.items[p0.key] = p0
        dao.items[p1.key] = p1
        val p0Notes = (0 until 40).map { i ->
            note("N0-%02d".format(i), "P0", title = "", plainText = "p0 body $i")
        }
        val p1Notes = listOf(
            note("N1-0", "P1", title = "", plainText = "p1 first"),
            note("N1-1", "P1", title = "", plainText = "p1 second")
        )
        for (n in p0Notes + p1Notes) dao.notes[n.key] = n

        dao.rebuildFtsIndex()

        assertEquals("32 + 10 rows -> two pages", 2, dao.notesPageCalls)
        assertEquals(32, dao.maxFtsNotesPageRows)
        assertEquals(0, dao.getActiveNotesForFtsByParentsChunkCalls)
        val expected = legacyExpectedEntriesForDao(listOf(p0, p1), emptyList(), p0Notes + p1Notes)
        assertFtsEntriesEqualByKey(expected, dao.ftsEntries)
        assertEquals(
            expected.getValue("P0").notesText,
            dao.ftsEntries.first { it.itemKey == "P0" }.notesText
        )
        assertEquals(
            expected.getValue("P1").notesText,
            dao.ftsEntries.first { it.itemKey == "P1" }.notesText
        )

        // Second fixture: 32,000 code-point early stop and the trailing separator space at 32,000.
        val capped = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        val q0 = item("Q0")
        val q1 = item("Q1")
        capped.items[q0.key] = q0
        capped.items[q1.key] = q1
        val q0Notes = listOf("A", "B", "C", "D", "E").mapIndexed { index, ch ->
            note("M0-$index", "Q0", title = "", plainText = ch.repeat(10_000))
        }
        val q1Notes = listOf(
            note("M1-0", "Q1", title = "", plainText = "A".repeat(31_999)),
            note("M1-1", "Q1", title = "", plainText = "B")
        )
        for (n in q0Notes + q1Notes) capped.notes[n.key] = n

        capped.rebuildFtsIndex()

        assertEquals(1, capped.notesPageCalls) // 7 notes < 32 -> one short page
        val q0Text = capped.ftsEntries.first { it.itemKey == "Q0" }.notesText
        val expectedQ0 = "A".repeat(10_000) + " " + "B".repeat(10_000) + " " +
            "C".repeat(10_000) + " " + "D".repeat(1_997)
        assertEquals(expectedQ0, q0Text)
        assertEquals(32_000, q0Text.codePointCount(0, q0Text.length))
        assertFalse("the 5th note must not be appended after the cap", q0Text.contains("E"))
        assertEquals(legacyBoundedFtsNotesText(q0Notes.map { it.title to it.plainText }), q0Text)
        val q1Text = capped.ftsEntries.first { it.itemKey == "Q1" }.notesText
        assertEquals("A".repeat(31_999) + " ", q1Text)
        assertEquals(32_000, q1Text.codePointCount(0, q1Text.length))
        assertEquals(legacyBoundedFtsNotesText(q1Notes.map { it.title to it.plainText }), q1Text)
        assertFtsEntriesEqualByKey(
            legacyExpectedEntriesForDao(listOf(q0, q1), emptyList(), q0Notes + q1Notes),
            capped.ftsEntries
        )
    }

    @Test
    fun rebuildFtsIndex_allParentsTerminal_stopsFetchingFurtherPages() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        val p0 = item("P0")
        dao.items[p0.key] = p0
        val notes = (0 until 64).map { i ->
            note("N%02d".format(i), "P0", title = "", plainText = "C".repeat(20_000))
        }
        for (n in notes) dao.notes[n.key] = n

        dao.rebuildFtsIndex()

        assertEquals(
            "all parents closed after page 1: page 2 must not be requested",
            1,
            dao.notesPageCalls
        )
        assertEquals(32, dao.maxFtsNotesPageRows)
        val notesText = dao.ftsEntries.single().notesText
        assertEquals(32_000, notesText.codePointCount(0, notesText.length))
        assertEquals(legacyBoundedFtsNotesText(notes.map { it.title to it.plainText }), notesText)
        assertFtsEntriesEqualByKey(
            legacyExpectedEntriesForDao(listOf(p0), emptyList(), notes),
            dao.ftsEntries
        )
    }

    @Test
    fun rebuildFtsIndex_matchesLegacyOracleForSpecialKeysTypesTagsAndBlankParent() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        val longAbstractTail = "X".repeat(8_000) + "TAIL"
        val emojiAbstractTail = "\uD83D\uDE00".repeat(8_001)
        val accentedAbstractTail = "é".repeat(8_001)
        val items = listOf(
            item(
                "a",
                title = "Title a",
                abstractNote = longAbstractTail,
                creatorsJson = """[{"creatorType":"author","firstName":"Seungwoo","lastName":"Shin"}]"""
            ),
            item(
                "Z",
                title = "Title Z",
                abstractNote = emojiAbstractTail,
                creatorsJson = """[{"creatorType":"author","name":"World Health Organization"}]"""
            ),
            item(
                "é",
                title = "Title é",
                abstractNote = accentedAbstractTail,
                creatorsJson = """[{"creatorType":"author","firstName":"伟","lastName":"王"}]"""
            ),
            item("\uE000", title = "Title U+E000"),
            item("\uD83D\uDE00", title = "Title emoji"),
            item("A", title = "Title A", creatorsJson = "[]"),
            item("A0", title = "Title A0"),
            item("A00", title = "Title A00"),
            item("", title = "Title blank key"),
            item("DUP00001", title = "Title dup", abstractNote = "Abstract dup", creatorsJson = "[]"),
            item("DEL00001", title = "Deleted parent", deleted = true),
            item("TRS00001", title = "Trashed parent", isTrashed = true)
        )
        val tags = listOf(
            tag("a", "#世界模型"),
            tag("a", "Zed"),
            tag("a", "alpha"),
            tag("a", "\uD83D\uDE00"),
            tag("a", "\uE000"),
            tag("a", "10"),
            tag("a", "2"),
            tag("a", "Beta"),
            tag("A", "b"),
            tag("A", "A"),
            tag("A0", "t"),
            tag("A0", "T"),
            tag("", "blank-key-tag"),
            tag("DEL00001", "deleted-tag"),
            tag("TRS00001", "trashed-tag"),
            tag("DUP00001", "dup-tag")
        )
        val notes = mutableListOf<NoteEntity>()
        notes += note("NA001", "A", title = "", plainText = "")
        notes += note("NA002", "A", title = "", plainText = "\u3000全角\u3000")
        notes += note("NA003", "A", title = "del", plainText = "DELETED_NOTE_TEXT", isDeleted = true)
        notes += note("NOTE_B", "A0", title = "", plainText = "bbb")
        notes += note("NOTE_A", "A0", title = "", plainText = "aaa")
        notes += note("NOTE_C", "A0", title = "", plainText = "ccc")
        notes += note("NAA001", "A00", title = "  Spaced  ", plainText = "  body  ")
        notes += note("NA1", "a", title = "Note a", plainText = "alpha body")
        notes += note("NZ1", "Z", title = "", plainText = "A".repeat(31_999) + "\uD83D\uDE00" + "TAIL")
        notes += note("NE1", "é", title = "", plainText = "A".repeat(31_999))
        notes += note("NE2", "é", title = "", plainText = "B")
        notes += note("NBLANK1", "", title = "", plainText = "blank parent note")
        notes += note("NBLANK2", "  ", title = "", plainText = "whitespace parent note")
        notes += note("NNULL", null, title = "standalone", plainText = "NULL_PARENT_TEXT")
        notes += note("NDEL", "DEL00001", title = "", plainText = "deleted parent note")
        notes += note("NTRS", "TRS00001", title = "", plainText = "trashed parent note")
        for (i in 1..70) notes += note("DUP%03d".format(i), "DUP00001", title = "T", plainText = "X")

        for (entity in items) dao.items[entity.key] = entity
        for (t in tags) dao.itemTags[Pair(t.itemKey, t.tag)] = t
        for (n in notes) dao.notes[n.key] = n

        dao.rebuildFtsIndex()

        assertEquals(0, dao.getAllActiveItemsForFtsCalls)
        assertEquals(0, dao.getAllItemTagsCalls)
        assertEquals(0, dao.getAllActiveNotesForFtsCalls)
        assertEquals(0, dao.getActiveNotesForFtsByParentsChunkCalls)
        assertTrue("notes page rows must be <=32", dao.maxFtsNotesPageRows <= 32)
        assertEquals(32, dao.maxFtsNotesPageRows)
        assertEquals(3, dao.notesPageCalls) // 80 active notes -> 32 + 32 + 16
        assertFalse(dao.ftsEntries.any { it.itemKey == "DEL00001" || it.itemKey == "TRS00001" })

        val activeItems = items.filter { !it.deleted && !it.isTrashed }
        val expected = legacyExpectedEntriesForDao(items, tags, notes)
        assertFtsEntriesEqualByKey(expected, dao.ftsEntries)

        val activeKeys = activeItems.map { it.key }
        assertEquals(legacyBinarySort(activeKeys), dao.ftsEntries.map { it.itemKey })
        assertTrue(
            "\uE000 must come before the astral emoji",
            dao.ftsEntries.indexOfFirst { it.itemKey == "\uE000" } <
                dao.ftsEntries.indexOfFirst { it.itemKey == "\uD83D\uDE00" }
        )
        assertTrue(
            "Kotlin UTF-16 order would put the emoji first",
            activeKeys.sorted().indexOf("\uD83D\uDE00") < activeKeys.sorted().indexOf("\uE000")
        )

        val byKey = dao.ftsEntries.associateBy { it.itemKey }
        assertEquals("", byKey.getValue("").notesText)
        assertEquals("blank-key-tag", byKey.getValue("").tagsText)
        assertEquals("NOTE_B then NOTE_A then NOTE_C by rowid", "bbb aaa ccc", byKey.getValue("A0").notesText)
        assertEquals(
            legacyBoundedFtsNotesText(listOf("  Spaced  " to "  body  ")),
            byKey.getValue("A00").notesText
        )
        assertEquals("\u3000全角\u3000", byKey.getValue("A").notesText)
        assertFalse(byKey.getValue("A").notesText.contains("DELETED_NOTE_TEXT"))
        assertEquals("Note a alpha body", byKey.getValue("a").notesText)
        assertEquals("X".repeat(8_000), byKey.getValue("a").abstractNote)
        assertEquals("Seungwoo Shin Shin, Seungwoo", byKey.getValue("a").creatorsText)
        assertEquals(
            legacyBinarySort(
                listOf("#世界模型", "Zed", "alpha", "\uD83D\uDE00", "\uE000", "10", "2", "Beta")
            ).joinToString(" "),
            byKey.getValue("a").tagsText
        )
        assertEquals("World Health Organization", byKey.getValue("Z").creatorsText)
        val zText = byKey.getValue("Z").notesText
        assertEquals(32_000, zText.codePointCount(0, zText.length))
        assertTrue(zText.endsWith("\uD83D\uDE00"))
        assertFalse(zText.contains("TAIL"))
        assertEquals("伟 王 王, 伟 王伟 伟王", byKey.getValue("é").creatorsText)
        assertEquals("A".repeat(31_999) + " ", byKey.getValue("é").notesText)
        assertEquals(32_000, byKey.getValue("é").notesText.codePointCount(0, byKey.getValue("é").notesText.length))
        assertEquals(
            "70 identical template notes must page by rowid and match the oracle",
            legacyBoundedFtsNotesText(List(70) { "T" to "X" }),
            byKey.getValue("DUP00001").notesText
        )
        assertEquals(279, byKey.getValue("DUP00001").notesText.codePointCount(0, byKey.getValue("DUP00001").notesText.length))
    }

    @Test
    fun rebuildFtsIndexForItems_boundsActiveItemsTagsNotesInsertAt25AndKeepsDeleteChunk500() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        val activeItems = (0 until 60).map { i ->
            val key = "ACT%03d".format(i)
            item(key, title = "Active $key", abstractNote = "Abs $key")
        }
        val missingKeys = (0 until 460).map { "MIS%03d".format(it) }
        val activeKeys = activeItems.map { it.key }
        // 520 input keys: 30 active + 460 missing + 30 active, so both 500-key chunks hold actives.
        val inputKeys = activeKeys.take(30) + missingKeys + activeKeys.drop(30)
        assertEquals(520, inputKeys.size)

        val notes = mutableListOf<NoteEntity>()
        for ((index, entity) in activeItems.withIndex()) {
            val count = if (index == 0) 40 else 1
            repeat(count) { n ->
                notes += note("N-%s-%02d".format(entity.key, n), entity.key, title = "", plainText = "body ${entity.key}-$n")
            }
        }
        val tags = activeItems.flatMap { entity ->
            listOf(tag(entity.key, "z-${entity.key}"), tag(entity.key, "A-${entity.key}"))
        }
        for (entity in activeItems) dao.items[entity.key] = entity
        for (n in notes) dao.notes[n.key] = n
        for (t in tags) dao.itemTags[Pair(t.itemKey, t.tag)] = t

        dao.rebuildFtsIndexForItems(inputKeys)

        assertEquals(listOf(500, 20), dao.deleteChunkSizes)
        assertEquals(inputKeys.take(500), dao.deleteChunkKeys[0])
        assertEquals(inputKeys.drop(500), dao.deleteChunkKeys[1])
        assertEquals(500, dao.maxFtsChunkSize)
        assertEquals(21, dao.getActiveItemsForFtsByKeysChunkCalls) // 20 batches + 1 batch
        assertTrue("active items keys must be <=25", dao.maxFtsActiveItemsKeysPerQuery <= 25)
        assertEquals(25, dao.maxFtsActiveItemsKeysPerQuery)
        assertTrue("tags keys must be <=25", dao.maxFtsItemTagsKeysPerQuery <= 25)
        assertTrue("notes parents must be <=25", dao.maxFtsNotesParentsPerQuery <= 25)
        assertTrue("notes page rows must be <=32", dao.maxFtsNotesPageRows <= 32)
        assertTrue("insert batch must be <=25", dao.maxFtsInsertBatchEntries <= 25)
        assertEquals(0, dao.getActiveNotesForFtsByParentsChunkCalls)
        assertTrue("the 40-note parent must page through the notes query", dao.notesPageCalls >= 2)
        assertEquals(6, dao.notesPageCalls) // 3 pages for batch 0 (64 rows = 32+32+0), 1 per other active batch
        assertEquals(4, dao.ftsInsertCalls) // active batches: 25 + 5 + 10 + 20
        assertEquals(60, dao.ftsInsertObservedEntriesTotal)
        assertEquals(60, dao.ftsEntries.size)
        assertTrue("fixture must contain >25 active parents", activeItems.size > 25)

        val expected = legacyExpectedEntriesForDao(activeItems, tags, notes)
        assertFtsEntriesEqualByKey(expected, dao.ftsEntries)
    }

    @Test
    fun rebuildFtsIndex_emptyLibraryClearsAllFtsAndMarkerWithoutUnboundedReads() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        dao.ftsEntries += ItemFtsEntity(
            itemKey = "OLD",
            title = "Old title",
            creatorsSummary = "Old summary",
            creatorsText = "Old creators",
            publicationTitle = "Old venue",
            abstractNote = "Old abstract",
            tagsText = "old-tag",
            notesText = "old-notes"
        )
        dao.ftsRebuildPending = true

        dao.rebuildFtsIndex()

        assertTrue("old FTS rows must be cleared", dao.ftsEntries.isEmpty())
        assertFalse("the pending marker must be cleared", dao.ftsRebuildPending)
        assertEquals(1, dao.itemsPageCalls)
        assertEquals(0, dao.getAllActiveItemsForFtsCalls)
        assertEquals(0, dao.getAllItemTagsCalls)
        assertEquals(0, dao.getAllActiveNotesForFtsCalls)
        assertEquals(0, dao.getActiveNotesForFtsByParentsChunkCalls)
        assertEquals("deleteAllFts", dao.ftsCallOrder.first())
        assertEquals(0, dao.ftsInsertCalls)
        assertEquals(0, dao.notesPageCalls)
        assertTrue(dao.deleteChunkSizes.isEmpty())
    }

    @Test
    fun rebuildFtsIndex_blankSegmentsFullwidthAndExact32kBoundaryMatchesLegacy() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        val items = listOf(
            item("P0"), item("P1"), item("P2"), item("P3"), item("P4"), item("P5")
        )
        val notes = listOf(
            note("N0-1", "P0", title = "", plainText = "   "),
            note("N0-2", "P0", title = "  ", plainText = " "),
            note("N0-3", "P0", title = "", plainText = "\u3000"),
            note("N0-4", "P0", title = "", plainText = "\u3000全角\u3000"),
            note("N1-1", "P1", title = "", plainText = "A".repeat(31_999) + "\uD83D\uDE00" + "TAIL"),
            note("N2-1", "P2", title = "", plainText = " ".repeat(32_000)),
            note("N2-2", "P2", title = "", plainText = " ".repeat(32_000) + "Z"),
            note("N2-3", "P2", title = " ".repeat(32_000) + "Z", plainText = ""),
            note("N3-1", "P3", title = "", plainText = "A".repeat(31_999)),
            note("N3-2", "P3", title = "", plainText = "B"),
            note("N4-1", "P4", title = "", plainText = "\uD83D\uDE00".repeat(32_001)),
            note("N4-2", "P4", title = "", plainText = "A".repeat(31_998)),
            note("N4-3", "P4", title = "", plainText = "\uD83D\uDE00"),
            note("N5-1", "P5", title = "  Title  ", plainText = "  Body  "),
            note("N5-2", "P5", title = "\t", plainText = "  ")
        )
        for (entity in items) dao.items[entity.key] = entity
        for (n in notes) dao.notes[n.key] = n

        dao.rebuildFtsIndex()

        assertFtsEntriesEqualByKey(legacyExpectedEntriesForDao(items, emptyList(), notes), dao.ftsEntries)
        val byKey = dao.ftsEntries.associateBy { it.itemKey }

        // P0: blank segments are ignored; full-width spaces are preserved verbatim.
        assertEquals("\u3000 \u3000全角\u3000", byKey.getValue("P0").notesText)

        // P1: capped at 32,000 code points ending on the astral emoji; never a lone surrogate.
        val p1 = byKey.getValue("P1").notesText
        assertEquals(32_000, p1.codePointCount(0, p1.length))
        assertTrue(p1.endsWith("\uD83D\uDE00"))
        assertFalse(p1.contains("TAIL"))
        assertNoLoneSurrogates(p1)

        // P2: an all-space 32,000 segment trims empty (and SUBSTR cuts the trailing "Z"); only the
        // title-side "Z" segment survives and contributes once.
        assertEquals("Z", byKey.getValue("P2").notesText)

        // P3: the separator lands exactly on 32,000 and is kept as a trailing space.
        val p3 = byKey.getValue("P3").notesText
        assertEquals("A".repeat(31_999) + " ", p3)
        assertEquals(32_000, p3.codePointCount(0, p3.length))

        // P4: 32,000 astral code points (64,000 UTF-16 units); later notes are ignored.
        val p4 = byKey.getValue("P4").notesText
        assertEquals("\uD83D\uDE00".repeat(32_000), p4)
        assertEquals(32_000, p4.codePointCount(0, p4.length))
        assertEquals(64_000, p4.length)
        assertNoLoneSurrogates(p4)
    }

    @Test
    fun rebuildFtsIndexForItems_trimsEmptyDistinctAndInactiveKeys() = runBlocking {
        val dao = LibraryDatabaseAndQueryStressTest.CursorWindowGuardedLibraryDao()
        val p1 = item("P1", title = "Parent one", abstractNote = "Abs P1")
        val p1Notes = listOf(
            note("NP1-0", "P1", title = "Note", plainText = "first body"),
            note("NP1-1", "P1", title = "", plainText = "second body")
        )
        val p1Tags = listOf(tag("P1", "t1"))
        dao.items[p1.key] = p1
        for (n in p1Notes) dao.notes[n.key] = n
        for (t in p1Tags) dao.itemTags[Pair(t.itemKey, t.tag)] = t

        // Public entry normalizes through rebuildFtsForItemKeys: trim, drop blanks, distinct, order kept.
        dao.rebuildFtsIndexForItems(listOf(" P1 ", "", "  ", "P1", "DEAD"))

        assertEquals(listOf(listOf("P1", "DEAD")), dao.deleteChunkKeys)
        assertEquals(listOf(2), dao.deleteChunkSizes)
        assertEquals(1, dao.getActiveItemsForFtsByKeysChunkCalls)
        assertEquals(1, dao.ftsInsertCalls)
        assertEquals(listOf("P1"), dao.ftsEntries.map { it.itemKey })
        assertFalse("inactive DEAD must have no row", dao.ftsEntries.any { it.itemKey == "DEAD" })
        assertFtsEntriesEqualByKey(
            legacyExpectedEntriesForDao(listOf(p1), p1Tags, p1Notes),
            dao.ftsEntries
        )

        // Empty / blank-only inputs perform zero DAO calls and leave every counter untouched.
        val beforeDeleteSizes = dao.deleteChunkKeys.toList()
        val beforeActiveCalls = dao.getActiveItemsForFtsByKeysChunkCalls
        val beforeInsertCalls = dao.ftsInsertCalls
        val beforeNotesCalls = dao.notesPageCalls
        val beforeEntries = dao.ftsEntries.toList()
        for (emptyInput in listOf(emptyList<String>(), listOf("", "   ", "\t"))) {
            dao.rebuildFtsIndexForItems(emptyInput)
        }
        assertEquals(beforeDeleteSizes, dao.deleteChunkKeys)
        assertEquals(beforeActiveCalls, dao.getActiveItemsForFtsByKeysChunkCalls)
        assertEquals(beforeInsertCalls, dao.ftsInsertCalls)
        assertEquals(beforeNotesCalls, dao.notesPageCalls)
        assertEquals(beforeEntries, dao.ftsEntries)
    }

    private fun assertNoLoneSurrogates(text: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue(
                    "lone high surrogate at index $i",
                    i + 1 < text.length && Character.isLowSurrogate(text[i + 1])
                )
                i += 2
            } else {
                assertFalse("lone low surrogate at index $i", Character.isLowSurrogate(c))
                i++
            }
        }
    }
}
