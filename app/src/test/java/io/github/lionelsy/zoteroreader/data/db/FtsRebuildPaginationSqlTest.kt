package io.github.lionelsy.zoteroreader.data.db

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Green-phase sqlite-jdbc tests for the P1-6 paged FTS rebuild. Every production `internal const
 * val` SQL constant is executed verbatim against a real in-memory SQLite engine (`:memory:`):
 * the constants must be executable, not just plausible strings.
 *
 * `rowid AS rowId` is exercised directly (`NoteFtsPageRow.rowId` is asserted positive, unique and
 * increasing in insertion order). The fallback keyset SQL differential is not present because the
 * worktree has no fallback symbols / `FALLBACK-ENABLED.txt` (primary OFFSET path only).
 */
class FtsRebuildPaginationSqlTest {

    @Test
    fun itemsFirstPage_ordersByKeyBinaryFiltersInactiveAndLimits() {
        withDatabase { connection ->
            val activeKeys = listOf("A", "A0", "A00", "Z", "a", "é", "\uE000", "\uD83D\uDE00", "", "a'b")
            for (key in activeKeys) {
                insertItem(connection, key, title = "Title [$key]", abstractNote = "Abs [$key]")
            }
            insertItem(connection, "DEL00001", title = "Deleted", deleted = true)
            insertItem(connection, "TRS00001", title = "Trashed", isTrashed = true)

            val expectedOrder = listOf("", "A", "A0", "A00", "Z", "a", "a'b", "é", "\uE000", "\uD83D\uDE00")
            assertEquals(expectedOrder, legacyBinarySort(activeKeys))

            val rows = queryBound(
                connection,
                LibraryDao.ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL,
                mapOf("limit" to 100),
                expectedBindCount = 1
            ) { it.itemSourceRow() }
            assertEquals(expectedOrder, rows.map { it.key })
            assertFalse(rows.any { it.key == "DEL00001" || it.key == "TRS00001" })
            assertTrue(
                "U+E000 must precede the astral emoji in SQLite BINARY order",
                rows.indexOfFirst { it.key == "\uE000" } < rows.indexOfFirst { it.key == "\uD83D\uDE00" }
            )
            val kotlinOrder = activeKeys.sorted()
            assertTrue(
                "Kotlin UTF-16 order would put the emoji before U+E000",
                kotlinOrder.indexOf("\uD83D\uDE00") < kotlinOrder.indexOf("\uE000")
            )
            assertEquals("Title []", rows.first { it.key == "" }.title)
            assertEquals("Title [a'b]", rows.first { it.key == "a'b" }.title)

            val limited = queryBound(
                connection,
                LibraryDao.ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL,
                mapOf("limit" to 5),
                expectedBindCount = 1
            ) { it.itemSourceRow() }
            assertEquals(expectedOrder.take(5), limited.map { it.key })
        }
    }

    @Test
    fun itemsAfterKey_pagingEqualsFullScanNoDupNoSkipIncludingExactMultiples() {
        withDatabase { connection ->
            val activeKeys = listOf("A", "A0") + (0 until 998).map { "K%04d".format(it) }
            for (key in activeKeys) insertItem(connection, key)
            insertItem(connection, "DEL00001", deleted = true)
            insertItem(connection, "TRS00001", isTrashed = true)
            val expectedKeys = legacyBinarySort(activeKeys)
            assertEquals(1000, expectedKeys.size)

            val paged = mutableListOf<ItemFtsSourceRow>()
            val pageSizes = mutableListOf<Int>()
            var afterKey: String? = null
            var guard = 0
            while (true) {
                assertTrue("pagination must terminate", ++guard <= 20)
                val page = if (afterKey == null) {
                    queryBound(
                        connection,
                        LibraryDao.ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL,
                        mapOf("limit" to 100),
                        expectedBindCount = 1
                    ) { it.itemSourceRow() }
                } else {
                    queryBound(
                        connection,
                        LibraryDao.ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL,
                        mapOf("afterKey" to afterKey, "limit" to 100),
                        expectedBindCount = 2
                    ) { it.itemSourceRow() }
                }
                pageSizes += page.size
                paged += page
                if (page.isEmpty()) break
                afterKey = page.last().key
            }
            assertEquals(
                "1000 items = ten full pages plus an empty tail page",
                listOf(100, 100, 100, 100, 100, 100, 100, 100, 100, 100, 0),
                pageSizes
            )
            assertEquals(expectedKeys, paged.map { it.key })
            assertEquals(1000, paged.map { it.key }.distinct().size)

            val fullScan = connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT `key`, title, creatorsSummary, publicationTitle, " +
                        "SUBSTR(abstractNote, 1, 8000) AS abstractNote, creatorsJson " +
                        "FROM items WHERE deleted = 0 AND isTrashed = 0 ORDER BY `key`"
                ).use { rs -> buildList { while (rs.next()) add(rs.itemSourceRow()) } }
            }
            assertEquals("paged rows must equal the full scan", fullScan, paged)

            // afterKey excludes itself and keeps the A/A0 boundary strict.
            val afterA = queryBound(
                connection,
                LibraryDao.ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL,
                mapOf("afterKey" to "A", "limit" to 100),
                expectedBindCount = 2
            ) { it.itemSourceRow() }
            assertEquals("A0", afterA.first().key)
            assertFalse(afterA.any { it.key == "A" })

            val afterA0 = queryBound(
                connection,
                LibraryDao.ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL,
                mapOf("afterKey" to "A0", "limit" to 100),
                expectedBindCount = 2
            ) { it.itemSourceRow() }
            assertEquals("K0000", afterA0.first().key)
            assertFalse(afterA0.any { it.key == "A0" || it.key == "A" })

            val afterEmpty = queryBound(
                connection,
                LibraryDao.ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL,
                mapOf("afterKey" to "", "limit" to 100),
                expectedBindCount = 2
            ) { it.itemSourceRow() }
            assertEquals("A", afterEmpty.first().key)

            val afterLast = queryBound(
                connection,
                LibraryDao.ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL,
                mapOf("afterKey" to "K0997", "limit" to 100),
                expectedBindCount = 2
            ) { it.itemSourceRow() }
            assertTrue(afterLast.isEmpty())
        }
    }

    @Test
    fun itemsAfterKey_nonAscendingInsertion_stillPagesInSqliteBinaryOrder() {
        withDatabase { connection ->
            // Insertion order is deliberately far from SQLite BINARY order (including the
            // U+E000 vs astral emoji distinction where Kotlin UTF-16 order differs) so that a
            // regression to `ORDER BY rowid` or no ORDER BY cannot pass the paging assertions.
            val insertionOrder = listOf(
                "Z", "A0", "a", "é", "\uE000", "\uD83D\uDE00", "A", "", "b'", "Z0", "aa", "\uE001"
            )
            for (key in insertionOrder) insertItem(connection, key, title = "Title [$key]")
            val expectedOrder = legacyBinarySort(insertionOrder)
            assertTrue("fixture must not be inserted in BINARY order", insertionOrder != expectedOrder)
            assertTrue("BINARY order must not start with the first inserted key", expectedOrder.first() != insertionOrder.first())

            val paged = mutableListOf<ItemFtsSourceRow>()
            val pageSizes = mutableListOf<Int>()
            var afterKey: String? = null
            var guard = 0
            while (true) {
                assertTrue("pagination must terminate", ++guard <= 10)
                val page = if (afterKey == null) {
                    queryBound(
                        connection,
                        LibraryDao.ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL,
                        mapOf("limit" to 3),
                        expectedBindCount = 1
                    ) { it.itemSourceRow() }
                } else {
                    queryBound(
                        connection,
                        LibraryDao.ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL,
                        mapOf("afterKey" to afterKey, "limit" to 3),
                        expectedBindCount = 2
                    ) { it.itemSourceRow() }
                }
                pageSizes += page.size
                paged += page
                if (page.isEmpty()) break
                afterKey = page.last().key
            }
            assertEquals(listOf(3, 3, 3, 3, 0), pageSizes)
            assertEquals(expectedOrder, paged.map { it.key })
            assertEquals(insertionOrder.size, paged.map { it.key }.distinct().size)
            assertEquals("Title [b']", paged.first { it.key == "b'" }.title)

            val afterAa = queryBound(
                connection,
                LibraryDao.ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL,
                mapOf("afterKey" to "aa", "limit" to 3),
                expectedBindCount = 2
            ) { it.itemSourceRow() }
            val expectedAfterAa = expectedOrder
                .filter { legacyCompareSqliteBinary(it, "aa") > 0 }
                .take(3)
            assertEquals(expectedAfterAa, afterAa.map { it.key })
        }
    }

    @Test
    fun itemsProjection_truncatesAbstractAt8000CodePoints() {
        withDatabase { connection ->
            val asciiLong = "A".repeat(8_001)
            val emojiBoundary = "A".repeat(7_999) + "\uD83D\uDE00" + "TAIL"
            val astralLong = "\uD83D\uDE00".repeat(8_001)
            val creatorsJson = """[{"creatorType":"author","firstName":"Ada","lastName":"Lovelace"}]"""
            insertItem(connection, "AST00001", abstractNote = asciiLong, creatorsJson = creatorsJson)
            insertItem(connection, "AST00002", abstractNote = emojiBoundary, creatorsJson = creatorsJson)
            insertItem(connection, "AST00003", abstractNote = astralLong, creatorsJson = "[]")

            val rows = queryBound(
                connection,
                LibraryDao.ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL,
                mapOf("limit" to 100),
                expectedBindCount = 1
            ) { it.itemSourceRow() }
            val byKey = rows.associateBy { it.key }
            assertTrue(rows.all { it.abstractNote.codePointCount(0, it.abstractNote.length) <= 8_000 })

            val first = byKey.getValue("AST00001")
            assertEquals("A".repeat(8_000), first.abstractNote)
            assertEquals(8_000, first.abstractNote.codePointCount(0, first.abstractNote.length))
            assertEquals(creatorsJson, first.creatorsJson)

            val second = byKey.getValue("AST00002")
            assertEquals("A".repeat(7_999) + "\uD83D\uDE00", second.abstractNote)
            assertEquals(8_000, second.abstractNote.codePointCount(0, second.abstractNote.length))
            assertTrue("surrogate pair must not be split", second.abstractNote.endsWith("\uD83D\uDE00"))
            assertEquals(legacySqliteSubstr(emojiBoundary, 8_000), second.abstractNote)

            val third = byKey.getValue("AST00003")
            assertEquals("\uD83D\uDE00".repeat(8_000), third.abstractNote)
            assertEquals(8_000, third.abstractNote.codePointCount(0, third.abstractNote.length))
            assertEquals("[]", third.creatorsJson)
        }
    }

    @Test
    fun tagsChunkConstant_ordersByItemKeyTagBinary() {
        withDatabase { connection ->
            val keys = listOf("a", "Z", "\uE000", "\uD83D\uDE00", "é")
            val inserted = listOf(
                "a" to "zeta",
                "a" to "#世界模型",
                "Z" to "b",
                "Z" to "A",
                "\uE000" to "x",
                "\uD83D\uDE00" to "y",
                "é" to "z",
                "a" to "10",
                "a" to "2",
                "a" to "Alpha"
            )
            for ((itemKey, tag) in inserted) insertTag(connection, itemKey, tag)

            val expectedPairs = keys
                .sortedWith(Comparator { a, b -> legacyCompareSqliteBinary(a, b) })
                .flatMap { key ->
                    inserted.filter { it.first == key }.map { it.second }
                        .sortedWith(Comparator { a, b -> legacyCompareSqliteBinary(a, b) })
                        .map { key to it }
                }
            val actualRows = queryBound(
                connection,
                LibraryDao.ITEM_TAGS_FOR_ITEMS_CHUNK_SQL,
                mapOf("itemKeys" to keys),
                expectedBindCount = keys.size
            ) { it.tagRow() }
            val actualPairs = actualRows.map { it.itemKey to it.tag }
            assertEquals(inserted.size, actualRows.size)
            assertEquals(expectedPairs, actualPairs)
            assertEquals("Z" to "A", actualPairs.first())
            // Within "a": '#'(0x23) < '1'(0x31) < '2'(0x32) < 'A'(0x41) < 'z'(0x7A) < CJK(0xE4..).
            assertEquals(
                listOf("#世界模型", "10", "2", "Alpha", "zeta"),
                actualPairs.filter { it.first == "a" }.map { it.second }
            )
            val rawInsertionOrder = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT itemKey, tag FROM item_tags ORDER BY rowid").use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) }
                }
            }
            assertTrue("ORDER BY must change the row order on this fixture", rawInsertionOrder != actualPairs)
        }
    }

    @Test
    fun notesPageConstant_ordersByParentKeyThenRowidNotNoteKey() {
        withDatabase { connection ->
            insertNote(connection, "NB", "P0", title = "t", plainText = "b")
            insertNote(connection, "NA", "P0", title = "t", plainText = "a")
            insertNote(connection, "NC", "P0", title = "t", plainText = "c")
            insertNote(connection, "ND", "P1", title = "t", plainText = "d")
            insertNote(connection, "NZ", "Z", title = "t", plainText = "z")
            insertNote(connection, "NZ2", "a", title = "t", plainText = "aa")
            val parents = listOf("P0", "P1", "Z", "a")

            val rows = queryBound(
                connection,
                LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                mapOf("parentItemKeys" to parents, "limit" to 32, "offset" to 0),
                expectedBindCount = parents.size + 2
            ) { it.notePageRow() }

            assertEquals(listOf("P0", "P0", "P0", "P1", "Z", "a"), rows.map { it.parentItemKey })
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), rows.map { it.rowId })
            assertTrue(rows.all { it.rowId > 0 })
            assertEquals(rows.size, rows.map { it.rowId }.distinct().size)

            val rowIdToKey = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT rowid, `key` FROM notes ORDER BY rowid").use { rs ->
                    buildList { while (rs.next()) add(rs.getLong(1) to rs.getString(2)) }
                }
            }
            assertEquals(
                listOf(1L to "NB", 2L to "NA", 3L to "NC", 4L to "ND", 5L to "NZ", 6L to "NZ2"),
                rowIdToKey
            )
            val actualNoteKeys = rows.map { row -> rowIdToKey.first { it.first == row.rowId }.second }
            assertEquals("rowid order is insertion order", listOf("NB", "NA", "NC", "ND", "NZ", "NZ2"), actualNoteKeys)
            assertTrue(
                "rowid order must differ from note-key lexicographic order",
                actualNoteKeys != listOf("NA", "NB", "NC", "ND", "NZ", "NZ2")
            )

            val explicit = connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT parentItemKey, title, SUBSTR(plainText, 1, 32000) AS plainText, rowid AS rowId " +
                        "FROM notes WHERE isDeleted = 0 AND parentItemKey IS NOT NULL " +
                        "AND parentItemKey IN ('P0', 'P1', 'Z', 'a') ORDER BY parentItemKey, rowid"
                ).use { rs -> buildList { while (rs.next()) add(rs.notePageRow()) } }
            }
            assertEquals(explicit, rows)
        }
    }

    @Test
    fun notesPageConstant_outOfOrderInsertion_locksParentKeyBinaryPrimaryOrderAcrossPages() = runBlocking {
        withDatabase { connection ->
            // Add the production notes indexes so the query planner may use them; the explicit
            // `ORDER BY parentItemKey, rowid` must still win over index/dateModified/insertion order.
            exec(
                connection,
                "CREATE INDEX IF NOT EXISTS `index_notes_parentItemKey_isDeleted` " +
                    "ON notes(parentItemKey, isDeleted)"
            )
            exec(
                connection,
                "CREATE INDEX IF NOT EXISTS `index_notes_parentItemKey_isDeleted_dateModified` " +
                    "ON notes(parentItemKey, isDeleted, dateModified)"
            )

            // Parent BINARY order is P0, P1, Z, a, é, U+E000, astral emoji, but rows are inserted
            // in a deliberately different order with repeated parents interleaved: Z rowids 1..5
            // precede every P0 row, and Z (36..38) / P0 (39..40) appear again at the tail.
            val insertionParents = buildList {
                addAll(List(5) { "Z" })
                addAll(List(5) { "a" })
                addAll(List(4) { "P1" })
                addAll(List(11) { "P0" })
                addAll(List(3) { "\uD83D\uDE00" })
                addAll(List(3) { "\uE000" })
                addAll(List(4) { "é" })
                addAll(List(3) { "Z" })
                addAll(List(2) { "P0" })
            }
            assertEquals(40, insertionParents.size)
            val rawNotes = insertionParents.mapIndexed { index, parent ->
                val rowNumber = index + 1
                // Note keys descend while rowids ascend so `ORDER BY key` is distinguishable too.
                NoteEntity(
                    key = "NK%02d".format(41 - rowNumber),
                    parentItemKey = parent,
                    title = "P=$parent#$rowNumber",
                    plainText = "body-$rowNumber"
                )
            }
            // dateModified moves opposite to rowid, so an accidental dateModified tiebreak order
            // (the production composite index) cannot match the oracle either.
            rawNotes.forEachIndexed { index, note ->
                insertNote(
                    connection,
                    note.key,
                    note.parentItemKey,
                    title = note.title,
                    plainText = note.plainText,
                    dateModified = "2026-01-01T00:%02d:00Z".format(40 - index)
                )
            }
            val rowIdToKey = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT rowid, `key` FROM notes ORDER BY rowid").use { rs ->
                    buildList { while (rs.next()) add(rs.getLong(1) to rs.getString(2)) }
                }
            }
            assertEquals(
                rawNotes.mapIndexed { index, note -> (index + 1).toLong() to note.key },
                rowIdToKey
            )

            val parents = listOf("Z", "a", "P1", "P0", "é", "\uE000", "\uD83D\uDE00")
            // Independent oracle: SQLite BINARY parent order, then insertion rowid per parent.
            val oracle = rawNotes.mapIndexed { index, note ->
                NoteFtsPageRow(
                    parentItemKey = note.parentItemKey!!,
                    title = note.title,
                    plainText = note.plainText,
                    rowId = (index + 1).toLong()
                )
            }.sortedWith(
                Comparator { left, right ->
                    val byParent = legacyCompareSqliteBinary(left.parentItemKey!!, right.parentItemKey!!)
                    if (byParent != 0) byParent else left.rowId.compareTo(right.rowId)
                }
            )
            val oracleParents = oracle.map { it.parentItemKey }
            assertTrue(
                "rowid insertion order must differ from the BINARY parent-key ordering",
                oracleParents != insertionParents
            )
            assertTrue(
                "rowid ordering would start with Z rows while BINARY ordering starts with P0",
                oracleParents.first() == "P0" && insertionParents.first() == "Z"
            )
            assertEquals(
                "oracle must start with the eleven P0 rows inserted at rowids 15..25",
                (15L..25L).toList(),
                oracle.take(11).map { it.rowId }
            )

            val pageRows = mutableListOf<NoteFtsPageRow>()
            val pageSizes = mutableListOf<Int>()
            val offsets = mutableListOf<Int>()
            var offset = 0
            while (true) {
                val page = queryBound(
                    connection,
                    LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                    mapOf("parentItemKeys" to parents, "limit" to 32, "offset" to offset),
                    expectedBindCount = parents.size + 2
                ) { it.notePageRow() }
                offsets += offset
                pageSizes += page.size
                pageRows += page
                if (page.size < 32) break
                offset += 32
            }
            assertEquals(listOf(0, 32), offsets)
            assertEquals(listOf(32, 8), pageSizes)
            assertEquals(oracle, pageRows)
            assertEquals(
                "first page crosses from P0 through P1/Z/a into é",
                listOf("P0", "P1", "Z", "a", "é"),
                pageRows.take(32).map { it.parentItemKey }.distinct()
            )

            // End-to-end SQL -> collector guard chain over the same scrambled fixture.
            val requests = mutableListOf<FtsNotesPageRequest>()
            val result = collectBoundedFtsNotesText(
                parentItemKeys = parents,
                notesPageSize = 32,
                fetchNotesPage = { request ->
                    requests += request
                    queryBound(
                        connection,
                        LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                        mapOf(
                            "parentItemKeys" to request.parentItemKeys,
                            "limit" to request.limit,
                            "offset" to request.offset
                        ),
                        expectedBindCount = request.parentItemKeys.size + 2
                    ) { it.notePageRow() }
                }
            )
            assertEquals(listOf(0, 32), requests.map { it.offset })
            assertEquals("é", requests[1].afterParentKey)
            assertEquals(33L, requests[1].afterRowId)
            val expectedByParent = parents.associateWith { parent ->
                legacyBoundedFtsNotesText(
                    rawNotes.filter { it.parentItemKey == parent }.map { it.title to it.plainText }
                )
            }
            assertEquals(expectedByParent, result)
        }
    }

    @Test
    fun notesPageConstant_substrCapsAt32000CodePointsAndNeverSplitsSurrogates() {
        withDatabase { connection ->
            val rawA = "A".repeat(40_000)
            val rawEmojiBoundary = "A".repeat(31_999) + "\uD83D\uDE00" + "TAIL"
            val rawSpaces = " ".repeat(32_001) + "Z"
            val rawAstral = "\uD83D\uDE00".repeat(32_001)
            insertNote(connection, "N1", "P0", plainText = rawA)
            insertNote(connection, "N2", "P0", plainText = rawEmojiBoundary)
            insertNote(connection, "N3", "P0", plainText = rawSpaces)
            insertNote(connection, "N4", "P0", plainText = rawAstral)

            val rows = queryBound(
                connection,
                LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                mapOf("parentItemKeys" to listOf("P0"), "limit" to 32, "offset" to 0),
                expectedBindCount = 3
            ) { it.notePageRow() }

            assertEquals(listOf(1L, 2L, 3L, 4L), rows.map { it.rowId })
            assertTrue(rows.all { it.plainText.codePointCount(0, it.plainText.length) <= 32_000 })
            assertEquals("A".repeat(32_000), rows[0].plainText)
            assertEquals("A".repeat(31_999) + "\uD83D\uDE00", rows[1].plainText)
            assertEquals(32_000, rows[1].plainText.codePointCount(0, rows[1].plainText.length))
            assertTrue("surrogate pair must not be split", rows[1].plainText.endsWith("\uD83D\uDE00"))
            assertFalse(rows[1].plainText.contains("TAIL"))
            assertEquals(" ".repeat(32_000), rows[2].plainText)
            assertFalse(rows[2].plainText.contains("Z"))
            assertEquals("\uD83D\uDE00".repeat(32_000), rows[3].plainText)
            assertEquals(32_000, rows[3].plainText.codePointCount(0, rows[3].plainText.length))
            assertEquals(64_000, rows[3].plainText.length)

            val raws = listOf(rawA, rawEmojiBoundary, rawSpaces, rawAstral)
            for ((index, raw) in raws.withIndex()) {
                assertEquals("row ${index + 1} vs code-point SUBSTR oracle", legacySqliteSubstr(raw, 32_000), rows[index].plainText)
            }
        }
    }

    @Test
    fun notesPageConstant_limitOffsetBoundaries() {
        withDatabase { connection ->
            val counts = linkedMapOf("PA" to 0, "PB" to 1, "PC" to 31, "PD" to 32, "PE" to 33, "PF" to 70)
            var noteSequence = 0
            val expectedByRowId = LinkedHashMap<Long, NoteFtsPageRow>()
            for ((parent, count) in counts) {
                repeat(count) { index ->
                    val key = "N-%s-%03d".format(parent, index)
                    val title = "T-$parent-$index"
                    val plain = "body-$parent-$index"
                    insertNote(connection, key, parent, title = title, plainText = plain)
                    noteSequence++
                    val rowId = noteSequence.toLong()
                    expectedByRowId[rowId] = NoteFtsPageRow(parent, title, plain, rowId)
                }
            }
            val parents = counts.keys.toList()
            assertEquals(167, counts.values.sum())

            val collected = mutableListOf<NoteFtsPageRow>()
            val pageSizes = mutableListOf<Int>()
            val seenRowIds = mutableSetOf<Long>()
            var offset = 0
            while (true) {
                val page = queryBound(
                    connection,
                    LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                    mapOf("parentItemKeys" to parents, "limit" to 32, "offset" to offset),
                    expectedBindCount = parents.size + 2
                ) { it.notePageRow() }
                pageSizes += page.size
                for (row in page) {
                    assertTrue("rowId must be positive", row.rowId > 0)
                    assertTrue("rowId must be unique across pages", seenRowIds.add(row.rowId))
                    assertEquals("row ${row.rowId} must match SELECT rowid data", expectedByRowId.getValue(row.rowId), row)
                }
                collected += page
                if (page.size < 32) break
                offset += 32
                assertTrue("offset chain must stay bounded", offset <= 200)
            }
            assertEquals(listOf(32, 32, 32, 32, 32, 7), pageSizes)
            assertEquals(167, collected.size)
            assertEquals(expectedByRowId.values.toList(), collected)
            assertEquals((1L..167L).toList(), collected.map { it.rowId })
            for (i in 1 until collected.size) {
                val prev = collected[i - 1]
                val curr = collected[i]
                val increasing = legacyCompareSqliteBinary(prev.parentItemKey!!, curr.parentItemKey!!) < 0 ||
                    (prev.parentItemKey == curr.parentItemKey && curr.rowId > prev.rowId)
                assertTrue("rows must be ordered by (parent, rowId) at index $i", increasing)
            }

            // Exact multiple: 64 notes -> pages 32, 32, then an empty page.
            repeat(64) { index -> insertNote(connection, "NEX-%03d".format(index), "PEX", plainText = "e$index") }
            val exact64Pages = mutableListOf<Int>()
            var offset64 = 0
            while (true) {
                val page = queryBound(
                    connection,
                    LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                    mapOf("parentItemKeys" to listOf("PEX"), "limit" to 32, "offset" to offset64),
                    expectedBindCount = 3
                ) { it.notePageRow() }
                exact64Pages += page.size
                if (page.isEmpty()) break
                offset64 += 32
            }
            assertEquals(listOf(32, 32, 0), exact64Pages)

            // Exact multiple: 32 notes -> pages 32, then an empty page.
            repeat(32) { index -> insertNote(connection, "NEX32-%03d".format(index), "PEX32", plainText = "x$index") }
            val exact32Pages = mutableListOf<Int>()
            var offset32 = 0
            while (true) {
                val page = queryBound(
                    connection,
                    LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                    mapOf("parentItemKeys" to listOf("PEX32"), "limit" to 32, "offset" to offset32),
                    expectedBindCount = 3
                ) { it.notePageRow() }
                exact32Pages += page.size
                if (page.isEmpty()) break
                offset32 += 32
            }
            assertEquals(listOf(32, 0), exact32Pages)
        }
    }

    @Test
    fun notesPagedViaEngineDefaultSizes_equalsWholeLegacyOracle() = runBlocking {
        withDatabase { connection ->
            val activeKeys = (0 until 108).map { "ITEM%03d".format(it) }
            val rawItems = activeKeys.map { key -> item(key) }
            for (entity in rawItems) {
                insertItem(
                    connection,
                    entity.key,
                    title = entity.title,
                    creatorsJson = entity.creatorsJson,
                    creatorsSummary = entity.creatorsSummary,
                    publicationTitle = entity.publicationTitle,
                    abstractNote = entity.abstractNote,
                    deleted = entity.deleted,
                    isTrashed = entity.isTrashed
                )
            }
            insertItem(connection, "DEL00001", deleted = true)
            insertItem(connection, "TRS00001", isTrashed = true)

            val rawNotes = mutableListOf<NoteEntity>()
            val longEmojiTail = "A".repeat(31_999) + "\uD83D\uDE00" + "TAIL"
            // ITEM000: 40 notes; insertion order is the logical order (rowid 1..40) while the note
            // keys run in reverse lexicographic order, so only rowid/insertion order yields the
            // expected sequence.
            for (index in 1..40) {
                val (title, plain) = when (index) {
                    1 -> "Alpha" to "beta gamma"
                    2 -> "" to "\u3000全角\u3000"
                    3 -> "   " to "   "
                    4 -> "" to longEmojiTail
                    else -> "" to "ignored-$index"
                }
                rawNotes += note("NOTE00-%02d".format(41 - index), "ITEM000", title = title, plainText = plain)
            }
            rawNotes += note("NOTE01-1", "ITEM001", plainText = "é".repeat(32_001))
            rawNotes += note("NOTE02-1", "ITEM002", plainText = "A".repeat(31_999))
            rawNotes += note("NOTE02-2", "ITEM002", plainText = "B")
            for (i in 3..20) {
                rawNotes += note("NOTE%02d-1".format(i), "ITEM%03d".format(i), title = "Note $i", plainText = "body $i")
            }
            for (i in 25..27) {
                rawNotes += note("NOTE%02d-1".format(i), "ITEM%03d".format(i), title = "Tail $i", plainText = "tail body $i")
            }
            for (n in rawNotes) insertNote(connection, n.key, n.parentItemKey, title = n.title, plainText = n.plainText)

            val rawTags = listOf(
                tag("ITEM000", "zeta"),
                tag("ITEM000", "#世界模型"),
                tag("ITEM000", "Alpha"),
                tag("ITEM000", "\uD83D\uDE00"),
                tag("ITEM000", "\uE000"),
                tag("ITEM000", "10"),
                tag("ITEM000", "2"),
                tag("ITEM001", "b"),
                tag("ITEM001", "A"),
                tag("ITEM002", "tag2"),
                tag("ITEM025", "tail-tag")
            )
            for (t in rawTags.reversed()) insertTag(connection, t.itemKey, t.tag)

            // Seed an old row and the pending marker: the rebuild must clear both first.
            insertFts(connection, ItemFtsEntity("OLD00001", "Old", "", "", "", "", "", ""))
            exec(connection, LibraryDao.FTS_REBUILD_PENDING_MARKER_SQL)
            assertTrue(isPending(connection))

            val firstPageLimits = mutableListOf<Int>()
            val afterKeyLimits = mutableListOf<Int>()
            var maxTagsKeys = 0
            var maxNotesParents = 0
            var maxNotesPageRows = 0
            var maxInsertBatch = 0
            val notesOffsetsForFirstBatch = mutableListOf<Int>()
            var notesPageCalls = 0
            val inserted = mutableListOf<ItemFtsEntity>()

            rebuildFtsIndexInPages(
                fetchFirstPage = { limit ->
                    firstPageLimits += limit
                    queryBound(
                        connection,
                        LibraryDao.ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL,
                        mapOf("limit" to limit),
                        expectedBindCount = 1
                    ) { it.itemSourceRow() }
                },
                fetchAfterKeyPage = { afterKey, limit ->
                    afterKeyLimits += limit
                    queryBound(
                        connection,
                        LibraryDao.ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL,
                        mapOf("afterKey" to afterKey, "limit" to limit),
                        expectedBindCount = 2
                    ) { it.itemSourceRow() }
                },
                fetchTags = { keys ->
                    maxTagsKeys = maxOf(maxTagsKeys, keys.size)
                    queryBound(
                        connection,
                        LibraryDao.ITEM_TAGS_FOR_ITEMS_CHUNK_SQL,
                        mapOf("itemKeys" to keys),
                        expectedBindCount = keys.size
                    ) { it.tagRow() }
                },
                fetchNotesPage = { request ->
                    notesPageCalls++
                    maxNotesParents = maxOf(maxNotesParents, request.parentItemKeys.size)
                    if (request.parentItemKeys.contains("ITEM000")) notesOffsetsForFirstBatch += request.offset
                    val page = queryBound(
                        connection,
                        LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                        mapOf(
                            "parentItemKeys" to request.parentItemKeys,
                            "limit" to request.limit,
                            "offset" to request.offset
                        ),
                        expectedBindCount = request.parentItemKeys.size + 2
                    ) { it.notePageRow() }
                    maxNotesPageRows = maxOf(maxNotesPageRows, page.size)
                    page
                },
                insertEntries = { entries ->
                    maxInsertBatch = maxOf(maxInsertBatch, entries.size)
                    inserted += entries
                    entries.forEach { insertFts(connection, it) }
                },
                deleteAllFts = { exec(connection, LibraryDao.DELETE_ALL_FTS_SQL) }
            )

            assertTrue("item page limit must be <=100", firstPageLimits.all { it <= 100 })
            assertTrue("afterKey limit must be <=100", afterKeyLimits.all { it <= 100 })
            assertEquals(listOf(100), firstPageLimits)
            assertEquals(listOf(100), afterKeyLimits)
            assertTrue("tags keys must be <=25: $maxTagsKeys", maxTagsKeys <= 25)
            assertTrue("notes parents must be <=25: $maxNotesParents", maxNotesParents <= 25)
            assertTrue("notes page rows must be <=32: $maxNotesPageRows", maxNotesPageRows <= 32)
            assertEquals(32, maxNotesPageRows)
            assertTrue("insert batch must be <=25: $maxInsertBatch", maxInsertBatch <= 25)
            assertEquals(25, maxInsertBatch)
            assertEquals(listOf(0, 32), notesOffsetsForFirstBatch)
            assertEquals(6, notesPageCalls)
            assertEquals(108, inserted.size)
            // Report-only constant check; the behavioural bounds above use literals.
            assertEquals(32, FTS_REBUILD_NOTES_PAGE_SIZE)

            assertFalse("the old FTS row must be gone", inserted.any { it.itemKey == "OLD00001" })
            assertFalse("the pending marker must be cleared by deleteAllFts", isPending(connection))
            assertFalse("inactive items must not be indexed", inserted.any { it.itemKey == "DEL00001" || it.itemKey == "TRS00001" })

            val expected = legacyBuildExpectedEntries(
                rawItems.map { legacySourceRow(it) },
                rawTags,
                rawNotes.map { legacyNoteRow(it) },
                truncateInputs = true
            )
            assertFtsEntriesEqualByKey(expected, inserted)
            assertFtsEntriesEqualByKey(expected, readAllFts(connection))

            val item000 = inserted.first { it.itemKey == "ITEM000" }.notesText
            assertEquals(
                "Alpha beta gamma \u3000全角\u3000 " + "A".repeat(31_978),
                item000
            )
            assertEquals(32_000, item000.codePointCount(0, item000.length))
            assertFalse(item000.contains("TAIL"))
            assertFalse(item000.contains("ignored-"))
            assertEquals("é".repeat(32_000), inserted.first { it.itemKey == "ITEM001" }.notesText)
            assertEquals("A".repeat(31_999) + " ", inserted.first { it.itemKey == "ITEM002" }.notesText)
            assertEquals("Note 3 body 3", inserted.first { it.itemKey == "ITEM003" }.notesText)
            assertEquals(
                legacyBinarySort(listOf("#世界模型", "Alpha", "10", "2", "zeta", "\uE000", "\uD83D\uDE00")).joinToString(" "),
                inserted.first { it.itemKey == "ITEM000" }.tagsText
            )
        }
    }

    @Test
    fun deleteConstants_clearRowsAndPendingMarker() {
        withDatabase { connection ->
            insertFts(connection, ItemFtsEntity("K1", "t1", "c1", "ct1", "p1", "a1", "g1", "n1"))
            insertFts(connection, ItemFtsEntity("K2", "t2", "c2", "ct2", "p2", "a2", "g2", "n2"))
            insertFts(connection, ItemFtsEntity("K3", "t3", "c3", "ct3", "p3", "a3", "g3", "n3"))
            exec(connection, LibraryDao.FTS_REBUILD_PENDING_MARKER_SQL)
            assertTrue(isPending(connection))
            assertEquals(1, countRows(connection, "item_fts WHERE docid = -1"))
            assertEquals(listOf("K1", "K2", "K3"), readAllFts(connection).map { it.itemKey })

            executeBound(
                connection,
                LibraryDao.DELETE_FTS_ENTRIES_FOR_ITEMS_CHUNK_SQL,
                mapOf("itemKeys" to listOf("K1", "K2")),
                expectedBindCount = 2
            )
            assertEquals(listOf("K3"), readAllFts(connection).map { it.itemKey })
            assertTrue("the pending marker must survive a keyed delete", isPending(connection))
            assertEquals(1, countRows(connection, "item_fts WHERE docid = -1"))

            exec(connection, LibraryDao.DELETE_ALL_FTS_SQL)
            assertEquals(0, countRows(connection, "item_fts"))
            assertEquals(0, countRows(connection, "item_fts WHERE docid = -1"))
            assertFalse(isPending(connection))
        }
    }

    @Test
    fun incrementalSqlConstants_matchFullProjections() {
        withDatabase { connection ->
            val longAbstract = "A".repeat(8_001)
            val longPlain = "B".repeat(32_001)
            insertItem(connection, "ITEMA", title = "Alpha", abstractNote = longAbstract, creatorsJson = """[{"name":"Org"}]""")
            insertItem(connection, "ITEMB", title = "Beta", abstractNote = "short b")
            insertItem(connection, "ITEMC", title = "Gamma")
            insertItem(connection, "ITEMD", title = "Deleted", deleted = true)
            insertItem(connection, "ITEME", title = "Trashed", isTrashed = true)
            insertTag(connection, "ITEMA", "z-tag")
            insertTag(connection, "ITEMA", "A-tag")
            insertTag(connection, "ITEMB", "b-tag")
            insertNote(connection, "NB", "ITEMA", title = "tb", plainText = "b")
            insertNote(connection, "NA", "ITEMA", title = "ta", plainText = longPlain)
            insertNote(connection, "NC", "ITEMB", title = "tc", plainText = "c")
            insertNote(connection, "NDEL", "ITEMA", title = "td", plainText = "deleted", isDeleted = true)
            insertNote(connection, "NNULL", null, title = "tn", plainText = "null parent")
            insertNote(connection, "NZ", "ZPARENT", title = "tz", plainText = "orphan")

            val requestedKeys = listOf("ITEMA", "ITEMB", "ITEMC", "ITEMD", "ITEME", "MISSING1", "ITEMA")
            val activeRows = queryBound(
                connection,
                LibraryDao.ACTIVE_ITEMS_FOR_FTS_BY_KEYS_CHUNK_SQL,
                mapOf("itemKeys" to requestedKeys),
                expectedBindCount = requestedKeys.size
            ) { it.itemSourceRow() }
            assertEquals(3, activeRows.size)
            assertEquals(setOf("ITEMA", "ITEMB", "ITEMC"), activeRows.map { it.key }.toSet())
            val byKey = activeRows.associateBy { it.key }
            assertFalse(byKey.containsKey("ITEMD"))
            assertFalse(byKey.containsKey("ITEME"))
            assertEquals("A".repeat(8_000), byKey.getValue("ITEMA").abstractNote)
            assertEquals(8_000, byKey.getValue("ITEMA").abstractNote.codePointCount(0, byKey.getValue("ITEMA").abstractNote.length))
            assertEquals("short b", byKey.getValue("ITEMB").abstractNote)
            assertEquals("""[{"name":"Org"}]""", byKey.getValue("ITEMA").creatorsJson)

            val fullProjection = queryBound(
                connection,
                LibraryDao.ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL,
                mapOf("limit" to 100),
                expectedBindCount = 1
            ) { it.itemSourceRow() }.filter { it.key in requestedKeys }.associateBy { it.key }
            assertEquals("incremental projection must match the full projection", fullProjection, byKey)

            val requestedParents = listOf("ITEMA", "ITEMB", "ITEMD", "ITEME", "ZPARENT")
            val notesChunk = queryBound(
                connection,
                LibraryDao.ACTIVE_NOTES_FOR_FTS_BY_PARENTS_CHUNK_SQL,
                mapOf("parentItemKeys" to requestedParents),
                expectedBindCount = requestedParents.size
            ) { rs ->
                NoteFtsSourceRow(
                    parentItemKey = rs.getString("parentItemKey"),
                    title = rs.getString("title"),
                    plainText = rs.getString("plainText")
                )
            }
            assertEquals(listOf("ITEMA", "ITEMA", "ITEMB", "ZPARENT"), notesChunk.map { it.parentItemKey })
            assertEquals("ordered by (parent BINARY, rowid), not note key", listOf("tb", "ta", "tc", "tz"), notesChunk.map { it.title })
            assertEquals("B".repeat(32_000), notesChunk[1].plainText)
            assertEquals(32_000, notesChunk[1].plainText.codePointCount(0, notesChunk[1].plainText.length))
            assertTrue(notesChunk.none { it.title == "td" || it.title == "tn" })

            val pagedRows = mutableListOf<NoteFtsPageRow>()
            var offset = 0
            while (true) {
                val page = queryBound(
                    connection,
                    LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                    mapOf("parentItemKeys" to requestedParents, "limit" to 32, "offset" to offset),
                    expectedBindCount = requestedParents.size + 2
                ) { it.notePageRow() }
                pagedRows += page
                if (page.size < 32) break
                offset += 32
            }
            assertEquals(
                "chunk projection must equal the paged projection for the same parents",
                pagedRows.map { Triple(it.parentItemKey, it.title, it.plainText) },
                notesChunk.map { Triple(it.parentItemKey, it.title, it.plainText) }
            )
        }
    }

    @Test
    fun transactionRollbackSimulation_restoresOldRowsAndMarker_commitReplacesAtomically() {
        withDatabase { connection ->
            // Seed an old index row set and the pending marker (auto-commit on for the seed).
            insertFts(connection, ItemFtsEntity("OLD1", "Old 1", "", "", "", "", "", "old one"))
            insertFts(connection, ItemFtsEntity("OLD2", "Old 2", "", "", "", "", "", "old two"))
            exec(connection, LibraryDao.FTS_REBUILD_PENDING_MARKER_SQL)
            assertTrue(isPending(connection))
            assertEquals(listOf("OLD1", "OLD2"), readAllFts(connection).map { it.itemKey })

            connection.autoCommit = false
            try {
                // Rollback path: delete everything, insert two partial batches, fail, roll back.
                exec(connection, LibraryDao.DELETE_ALL_FTS_SQL)
                assertFalse(isPending(connection))
                assertEquals(0, readAllFts(connection).size)
                val firstBatch = listOf(
                    ItemFtsEntity("NEW1", "New 1", "", "", "", "", "", "new one"),
                    ItemFtsEntity("NEW2", "New 2", "", "", "", "", "", "new two")
                )
                val secondBatch = listOf(
                    ItemFtsEntity("NEW3", "New 3", "", "", "", "", "", "new three"),
                    ItemFtsEntity("NEW4", "New 4", "", "", "", "", "", "new four")
                )
                firstBatch.forEach { insertFts(connection, it) }
                try {
                    secondBatch.forEach { insertFts(connection, it) }
                    throw RuntimeException("simulated failure after partial inserts")
                } catch (expected: RuntimeException) {
                    assertEquals("simulated failure after partial inserts", expected.message)
                }
                assertEquals(
                    listOf("NEW1", "NEW2", "NEW3", "NEW4"),
                    readAllFts(connection).map { it.itemKey }
                )
                // The test explicitly calls rollback() here: this proves only SQLite transaction
                // semantics and that these SQL statements are rollback-able. Room's generated
                // @Transaction code and a real process-killing OOM rollback are NOT executed by
                // this JVM test (NOT-RUN-DEVICE; see P16 §8.1).
                connection.rollback()
                assertEquals(
                    "rollback restores the old index rows",
                    listOf("OLD1", "OLD2"),
                    readAllFts(connection).map { it.itemKey }
                )
                assertTrue("rollback restores the pending marker", isPending(connection))
                assertEquals(1, countRows(connection, "item_fts WHERE docid = -1"))
                assertTrue(readAllFts(connection).none { it.itemKey.startsWith("NEW") })

                // Commit path: delete everything, insert the new batches, commit.
                exec(connection, LibraryDao.DELETE_ALL_FTS_SQL)
                firstBatch.forEach { insertFts(connection, it) }
                secondBatch.forEach { insertFts(connection, it) }
                connection.commit()
                assertEquals(
                    listOf("NEW1", "NEW2", "NEW3", "NEW4"),
                    readAllFts(connection).map { it.itemKey }
                )
                assertFalse("commit leaves no pending marker", isPending(connection))
                assertEquals(0, countRows(connection, "item_fts WHERE docid = -1"))
                assertTrue(
                    "old rows must be gone after commit",
                    readAllFts(connection).none { it.itemKey == "OLD1" || it.itemKey == "OLD2" }
                )
            } finally {
                connection.autoCommit = true
            }
        }
    }

    @Test
    fun notesPageConstant_singleParentManyBlankNotesMatchesOracle() = runBlocking {
        withDatabase { connection ->
            val rawNotes = (1..100).map { i ->
                val plain = when {
                    i % 2 == 0 -> ""
                    i % 3 == 0 -> " "
                    i % 5 == 0 -> "\t"
                    i % 7 == 0 -> "   "
                    else -> "x"
                }
                val title = if (i % 11 == 0) "  " else ""
                note("BLANK%03d".format(i), "P0", title = title, plainText = plain)
            }
            for (n in rawNotes) insertNote(connection, n.key, n.parentItemKey, title = n.title, plainText = n.plainText)

            val pageRequests = mutableListOf<FtsNotesPageRequest>()
            val pageRows = mutableListOf<List<NoteFtsPageRow>>()
            val result = collectBoundedFtsNotesText(
                parentItemKeys = listOf("P0"),
                notesPageSize = 32,
                fetchNotesPage = { request ->
                    pageRequests += request
                    val page = queryBound(
                        connection,
                        LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                        mapOf(
                            "parentItemKeys" to request.parentItemKeys,
                            "limit" to request.limit,
                            "offset" to request.offset
                        ),
                        expectedBindCount = request.parentItemKeys.size + 2
                    ) { it.notePageRow() }
                    pageRows += page
                    page
                }
            )

            assertEquals(listOf(0, 32, 64, 96), pageRequests.map { it.offset })
            assertEquals("ceil(100 / 32) pages; the 4-row tail is short", 4, pageRequests.size)
            assertTrue(pageRequests.all { it.limit == 32 })
            for (i in 1 until pageRequests.size) {
                assertEquals("P0", pageRequests[i].afterParentKey)
                assertEquals(i * 32L, pageRequests[i].afterRowId)
            }
            assertEquals(listOf(32, 32, 32, 4), pageRows.map { it.size })
            assertTrue(pageRows.all { page -> page.size <= 32 })
            assertTrue(pageRows.flatten().all { it.rowId > 0 })
            assertEquals((1L..100L).toList(), pageRows.flatten().map { it.rowId })
            assertEquals(100, pageRows.flatten().map { it.rowId }.distinct().size)
            val expected = legacyBoundedFtsNotesText(
                rawNotes.map { it.title to legacySqliteSubstr(it.plainText, 32_000) }
            )
            assertEquals(legacyBoundedFtsNotesText(rawNotes.map { it.title to it.plainText }), expected)
            assertEquals(expected, result.getValue("P0"))
        }
    }

    @Test
    fun notesPageConstant_repeatedIdenticalContentRowsPageByRowid() = runBlocking {
        withDatabase { connection ->
            val rawNotes = (1..70).map { i -> note("R%03d".format(i), "P0", title = "T", plainText = "X") }
            for (n in rawNotes) insertNote(connection, n.key, n.parentItemKey, title = n.title, plainText = n.plainText)

            val rowIdToKey = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT rowid, `key` FROM notes ORDER BY rowid").use { rs ->
                    buildList { while (rs.next()) add(rs.getLong(1) to rs.getString(2)) }
                }
            }
            assertEquals((1..70).map { it.toLong() to "R%03d".format(it) }, rowIdToKey)

            val pageRequests = mutableListOf<FtsNotesPageRequest>()
            val pageRows = mutableListOf<List<NoteFtsPageRow>>()
            // Reaching the assertion below without an exception also proves the collector did not
            // mistakenly reject the repeated content ("FTS notes page did not advance").
            val result = collectBoundedFtsNotesText(
                parentItemKeys = listOf("P0"),
                notesPageSize = 32,
                fetchNotesPage = { request ->
                    pageRequests += request
                    val page = queryBound(
                        connection,
                        LibraryDao.ACTIVE_NOTES_FOR_FTS_PAGE_SQL,
                        mapOf(
                            "parentItemKeys" to request.parentItemKeys,
                            "limit" to request.limit,
                            "offset" to request.offset
                        ),
                        expectedBindCount = request.parentItemKeys.size + 2
                    ) { it.notePageRow() }
                    pageRows += page
                    page
                }
            )

            assertEquals(listOf(0, 32, 64), pageRequests.map { it.offset })
            assertEquals(3, pageRequests.size)
            assertEquals(listOf(32, 32, 6), pageRows.map { it.size })
            assertEquals(70, pageRows.sumOf { it.size })
            assertEquals((1L..32L).toList(), pageRows[0].map { it.rowId })
            assertEquals((33L..64L).toList(), pageRows[1].map { it.rowId })
            assertEquals((65L..70L).toList(), pageRows[2].map { it.rowId })
            assertTrue(
                "every projected column must be identical across the 70 rows",
                pageRows.flatten().all { it.parentItemKey == "P0" && it.title == "T" && it.plainText == "X" }
            )
            assertEquals(listOf("P0"), result.keys.toList())
            val expected = legacyBoundedFtsNotesText(rawNotes.map { it.title to it.plainText })
            assertEquals(expected, result.getValue("P0"))
            assertEquals(279, result.getValue("P0").codePointCount(0, result.getValue("P0").length))
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private data class BoundSql(val sql: String, val args: List<Any>)

    /**
     * Replaces named parameters (`:limit`, `:afterKey`, `:parentItemKeys`, `:itemKeys`, `:offset`)
     * with `?` placeholders (lists are expanded to `?, ?, ...`), preserves the parameter order,
     * and asserts the bound-argument / placeholder count.
     */
    private fun bindNamed(
        template: String,
        values: Map<String, Any>,
        expectedBindCount: Int? = null
    ): BoundSql {
        val args = ArrayList<Any>()
        var sql = template
        val nameRegex = Regex(":([A-Za-z][A-Za-z0-9]*)")
        while (true) {
            val match = nameRegex.find(sql) ?: break
            val name = match.groupValues[1]
            val value = values[name] ?: throw AssertionError("No bind value for :$name in $template")
            val bound: List<Any>
            val replacement: String
            if (value is List<*>) {
                bound = value.map { it as Any }
                replacement = bound.joinToString(", ") { "?" }
            } else {
                bound = listOf(value)
                replacement = "?"
            }
            sql = sql.substring(0, match.range.first) + replacement + sql.substring(match.range.last + 1)
            args.addAll(bound)
        }
        assertFalse("unresolved named parameter in: $sql", sql.contains(nameRegex))
        assertEquals("placeholder count must match bound arguments", sql.count { it == '?' }, args.size)
        val expected = expectedBindCount
            ?: values.values.sumOf { if (it is List<*>) it.size else 1 }
        assertEquals("bound argument count", expected, args.size)
        return BoundSql(sql, args)
    }

    private fun bindStatement(connection: Connection, bound: BoundSql): java.sql.PreparedStatement {
        val statement = connection.prepareStatement(bound.sql)
        bound.args.forEachIndexed { index, value ->
            when (value) {
                is String -> statement.setString(index + 1, value)
                is Int -> statement.setInt(index + 1, value)
                is Long -> statement.setLong(index + 1, value)
                else -> throw AssertionError("Unsupported bind type: ${value::class}")
            }
        }
        return statement
    }

    private fun executeBound(
        connection: Connection,
        template: String,
        values: Map<String, Any>,
        expectedBindCount: Int? = null
    ): Int {
        val bound = bindNamed(template, values, expectedBindCount)
        return bindStatement(connection, bound).use { it.executeUpdate() }
    }

    private fun <T> queryBound(
        connection: Connection,
        template: String,
        values: Map<String, Any>,
        expectedBindCount: Int? = null,
        mapper: (java.sql.ResultSet) -> T
    ): List<T> {
        val bound = bindNamed(template, values, expectedBindCount)
        return bindStatement(connection, bound).use { statement ->
            statement.executeQuery().use { rs ->
                buildList { while (rs.next()) add(mapper(rs)) }
            }
        }
    }

    private fun java.sql.ResultSet.itemSourceRow(): ItemFtsSourceRow = ItemFtsSourceRow(
        key = getString("key"),
        title = getString("title"),
        creatorsSummary = getString("creatorsSummary"),
        publicationTitle = getString("publicationTitle"),
        abstractNote = getString("abstractNote"),
        creatorsJson = getString("creatorsJson")
    )

    private fun java.sql.ResultSet.notePageRow(): NoteFtsPageRow = NoteFtsPageRow(
        parentItemKey = getString("parentItemKey"),
        title = getString("title"),
        plainText = getString("plainText"),
        rowId = getLong("rowId")
    )

    private fun java.sql.ResultSet.tagRow(): ItemTagEntity = ItemTagEntity(
        itemKey = getString("itemKey"),
        tag = getString("tag"),
        isAutomatic = getInt("isAutomatic") != 0
    )

    private inline fun withDatabase(block: (Connection) -> Unit) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, itemType TEXT NOT NULL DEFAULT '', " +
                        "title TEXT NOT NULL DEFAULT '', creatorsJson TEXT NOT NULL DEFAULT '[]', " +
                        "creatorsSummary TEXT NOT NULL DEFAULT '', date TEXT NOT NULL DEFAULT '', " +
                        "year TEXT NOT NULL DEFAULT '', publicationTitle TEXT NOT NULL DEFAULT '', " +
                        "doi TEXT NOT NULL DEFAULT '', abstractNote TEXT NOT NULL DEFAULT '', " +
                        "citationKey TEXT NOT NULL DEFAULT '', dateAdded TEXT NOT NULL DEFAULT '', " +
                        "dateModified TEXT NOT NULL DEFAULT '', isRead INTEGER NOT NULL DEFAULT 0, " +
                        "lastReadAt INTEGER NOT NULL DEFAULT 0, " +
                        "hasPdfAttachment INTEGER NOT NULL DEFAULT 0, " +
                        "hasBilingualDualPdf INTEGER NOT NULL DEFAULT 0, " +
                        "hasCachedPdf INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, " +
                        "isTrashed INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE VIRTUAL TABLE item_fts USING FTS4(`itemKey` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, `creatorsSummary` TEXT NOT NULL, " +
                        "`creatorsText` TEXT NOT NULL, `publicationTitle` TEXT NOT NULL, " +
                        "`abstractNote` TEXT NOT NULL, `tagsText` TEXT NOT NULL, " +
                        "`notesText` TEXT NOT NULL, notindexed=`itemKey`)"
                )
                statement.executeUpdate(
                    "CREATE TABLE item_tags (`itemKey` TEXT NOT NULL, `tag` TEXT NOT NULL, " +
                        "isAutomatic INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`itemKey`, `tag`))"
                )
                statement.executeUpdate(
                    "CREATE TABLE notes (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "title TEXT NOT NULL DEFAULT '', plainText TEXT NOT NULL DEFAULT '', " +
                        "dateAdded TEXT NOT NULL DEFAULT '', dateModified TEXT NOT NULL DEFAULT '', " +
                        "isDeleted INTEGER NOT NULL DEFAULT 0)"
                )
            }
            block(connection)
        }
    }

    private fun insertItem(
        connection: Connection,
        key: String,
        title: String = "Title $key",
        creatorsJson: String = "[]",
        creatorsSummary: String = "Summary $key",
        publicationTitle: String = "Venue $key",
        abstractNote: String = "Abstract $key",
        deleted: Boolean = false,
        isTrashed: Boolean = false
    ) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, itemType, title, creatorsJson, creatorsSummary, publicationTitle, " +
                "abstractNote, deleted, isTrashed) VALUES (?, 'journalArticle', ?, ?, ?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, title)
            statement.setString(3, creatorsJson)
            statement.setString(4, creatorsSummary)
            statement.setString(5, publicationTitle)
            statement.setString(6, abstractNote)
            statement.setInt(7, if (deleted) 1 else 0)
            statement.setInt(8, if (isTrashed) 1 else 0)
            statement.executeUpdate()
        }
    }

    private fun insertTag(
        connection: Connection,
        itemKey: String,
        tag: String,
        isAutomatic: Boolean = false
    ) {
        connection.prepareStatement(
            "INSERT INTO item_tags (itemKey, tag, isAutomatic) VALUES (?, ?, ?)"
        ).use { statement ->
            statement.setString(1, itemKey)
            statement.setString(2, tag)
            statement.setInt(3, if (isAutomatic) 1 else 0)
            statement.executeUpdate()
        }
    }

    private fun insertNote(
        connection: Connection,
        key: String,
        parentItemKey: String?,
        title: String = "",
        plainText: String = "",
        isDeleted: Boolean = false,
        dateModified: String = ""
    ) {
        connection.prepareStatement(
            "INSERT INTO notes (`key`, parentItemKey, title, plainText, isDeleted, dateModified) " +
                "VALUES (?, ?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            if (parentItemKey == null) {
                statement.setNull(2, java.sql.Types.VARCHAR)
            } else {
                statement.setString(2, parentItemKey)
            }
            statement.setString(3, title)
            statement.setString(4, plainText)
            statement.setInt(5, if (isDeleted) 1 else 0)
            statement.setString(6, dateModified)
            statement.executeUpdate()
        }
    }

    private fun insertFts(connection: Connection, entity: ItemFtsEntity) {
        connection.prepareStatement(
            "INSERT INTO item_fts (`itemKey`, `title`, `creatorsSummary`, `creatorsText`, " +
                "`publicationTitle`, `abstractNote`, `tagsText`, `notesText`) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, entity.itemKey)
            statement.setString(2, entity.title)
            statement.setString(3, entity.creatorsSummary)
            statement.setString(4, entity.creatorsText)
            statement.setString(5, entity.publicationTitle)
            statement.setString(6, entity.abstractNote)
            statement.setString(7, entity.tagsText)
            statement.setString(8, entity.notesText)
            statement.executeUpdate()
        }
    }

    private fun exec(connection: Connection, sql: String) {
        connection.createStatement().use { it.executeUpdate(sql) }
    }

    private fun countRows(connection: Connection, tableAndWhere: String): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM $tableAndWhere").use { rs ->
                assertTrue(rs.next())
                rs.getInt(1)
            }
        }

    private fun isPending(connection: Connection): Boolean =
        connection.createStatement().use { statement ->
            statement.executeQuery(LibraryDao.FTS_REBUILD_PENDING_CHECK_SQL).use { rs ->
                assertTrue(rs.next())
                rs.getInt(1) != 0
            }
        }

    private fun readAllFts(connection: Connection): List<ItemFtsEntity> =
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT itemKey, title, creatorsSummary, creatorsText, publicationTitle, " +
                    "abstractNote, tagsText, notesText FROM item_fts WHERE docid != -1 ORDER BY rowid"
            ).use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            ItemFtsEntity(
                                itemKey = rs.getString("itemKey"),
                                title = rs.getString("title"),
                                creatorsSummary = rs.getString("creatorsSummary"),
                                creatorsText = rs.getString("creatorsText"),
                                publicationTitle = rs.getString("publicationTitle"),
                                abstractNote = rs.getString("abstractNote"),
                                tagsText = rs.getString("tagsText"),
                                notesText = rs.getString("notesText")
                            )
                        )
                    }
                }
            }
        }
}
