package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * Executes the single multi-word notes-list `LIKE` statement built by [MultiTermSearchSql] on a
 * real SQLite engine via sqlite-jdbc and compares the full projected rows against the legacy
 * per-word statement intersected in Kotlin.
 */
class NoteSummaryMultiTermSearchSqlTest {

    @Test
    fun singleTermCombinedNoteSqlMatchesTheLegacyStatementAndKeepsTheBoundedPreview() {
        withDatabase { connection ->
            insertItem(connection, "ITEM_LONG_PARENT", "long parent title")
            insertItem(connection, "ITEM_TITLE_PARENT", "parent title target words")
            val longPlainText = "a".repeat(600) + "tailkeyword"
            insertNote(
                connection,
                key = "NOTE_LONG",
                parentItemKey = "ITEM_LONG_PARENT",
                title = "ordinary note",
                plainText = longPlainText,
                dateModified = stamp(1)
            )
            insertNote(
                connection,
                key = "NOTE_TITLE",
                parentItemKey = null,
                title = "note title holds titlekeyword",
                plainText = "body only",
                dateModified = stamp(2)
            )
            insertNote(
                connection,
                key = "NOTE_PARENT_TITLE",
                parentItemKey = "ITEM_TITLE_PARENT",
                title = "ordinary note",
                plainText = "body only",
                dateModified = stamp(3)
            )
            insertNote(
                connection,
                key = "NOTE_STANDALONE",
                parentItemKey = null,
                title = "standalone note",
                plainText = "standalone hit keyword",
                dateModified = stamp(4)
            )

            assertFalse(longPlainText.take(500).contains("tailkeyword"))
            val longRows = assertNoteTermsMatchLegacy(connection, listOf("tailkeyword"), listOf("NOTE_LONG"), 3)
            val longRow = longRows.single()
            assertEquals(500, longRow.previewText.length)
            assertEquals("a".repeat(500), longRow.previewText)
            assertFalse(longRow.previewText.contains("tailkeyword"))
            assertEquals("long parent title", longRow.parentItemTitle)

            val titleRows = assertNoteTermsMatchLegacy(
                connection,
                listOf("titlekeyword"),
                listOf("NOTE_TITLE"),
                3
            )
            assertEquals("body only", titleRows.single().previewText)
            assertNull(titleRows.single().parentItemTitle)

            val parentRows = assertNoteTermsMatchLegacy(
                connection,
                listOf("parent title target words"),
                listOf("NOTE_PARENT_TITLE"),
                3
            )
            assertEquals("body only", parentRows.single().previewText)
            assertEquals("parent title target words", parentRows.single().parentItemTitle)

            val standaloneRows = assertNoteTermsMatchLegacy(
                connection,
                listOf("standalone hit keyword"),
                listOf("NOTE_STANDALONE"),
                3
            )
            assertEquals("standalone hit keyword", standaloneRows.single().previewText)
            assertNull(standaloneRows.single().parentItemKey)
            assertNull(standaloneRows.single().parentItemTitle)
        }
    }

    @Test
    fun twoEightAnd32WordsMatchTheLegacyPerWordIntersectionAcrossNoteFields() {
        withDatabase { connection ->
            insertItem(connection, "ITEM_TWO_PARENT", "beta parent title")
            insertItem(connection, "ITEM_PLAIN_PARENT", "plain parent title")
            insertItem(connection, "ITEM_BETA_ONLY_PARENT", "beta only parent")
            insertNote(
                connection,
                key = "NOTE_TWO_BOTH",
                parentItemKey = "ITEM_TWO_PARENT",
                title = "ordinary note",
                plainText = "alpha body",
                dateModified = stamp(3)
            )
            insertNote(
                connection,
                key = "NOTE_TWO_ALPHA_ONLY",
                parentItemKey = "ITEM_PLAIN_PARENT",
                title = "ordinary note",
                plainText = "alpha body",
                dateModified = stamp(2)
            )
            insertNote(
                connection,
                key = "NOTE_TWO_BETA_ONLY",
                parentItemKey = "ITEM_BETA_ONLY_PARENT",
                title = "ordinary note",
                plainText = "plain body",
                dateModified = stamp(1)
            )
            assertNoteTermsMatchLegacy(connection, listOf("alpha", "beta"), listOf("NOTE_TWO_BOTH"), 6)

            insertItem(connection, "ITEM_EIGHT_PARENT", "m03 m06 parent")
            val eightAllTitle = "note m02 m05 m08"
            val eightAllBody = "body m01 m04 m07"
            insertNote(
                connection,
                key = "NOTE_EIGHT_ALL_OLD",
                parentItemKey = "ITEM_EIGHT_PARENT",
                title = eightAllTitle,
                plainText = eightAllBody,
                dateModified = stamp(19)
            )
            insertNote(
                connection,
                key = "NOTE_EIGHT_ALL_NEW",
                parentItemKey = "ITEM_EIGHT_PARENT",
                title = eightAllTitle,
                plainText = eightAllBody,
                dateModified = stamp(20)
            )
            insertNote(
                connection,
                key = "NOTE_EIGHT_MISSING",
                parentItemKey = "ITEM_EIGHT_PARENT",
                title = "note m02 m05",
                plainText = eightAllBody,
                dateModified = stamp(21)
            )
            insertNote(
                connection,
                key = "NOTE_EIGHT_FIRST_ONLY",
                parentItemKey = "ITEM_PLAIN_PARENT",
                title = "ordinary note",
                plainText = "m01 only",
                dateModified = stamp(18)
            )
            val eightTerms = (1..8).map { "m" + it.toString().padStart(2, '0') }
            assertNoteTermsMatchLegacy(
                connection,
                eightTerms,
                listOf("NOTE_EIGHT_ALL_NEW", "NOTE_EIGHT_ALL_OLD"),
                24
            )

            val terms = (1..32).map { "k" + it.toString().padStart(2, '0') }
            val plainWords = terms.filterIndexed { index, _ -> index % 3 == 0 }
            val titleWords = terms.filterIndexed { index, _ -> index % 3 == 1 }
            val parentWords = terms.filterIndexed { index, _ -> index % 3 == 2 }
            assertEquals(terms, (plainWords + titleWords + parentWords).sorted())
            insertItem(connection, "ITEM_K32_PARENT", "parent " + parentWords.joinToString(" "))
            val allTitle = "note " + titleWords.joinToString(" ")
            val allBody = "body " + plainWords.joinToString(" ")
            insertNote(
                connection,
                key = "NOTE_K32_ALL_OLD",
                parentItemKey = "ITEM_K32_PARENT",
                title = allTitle,
                plainText = allBody,
                dateModified = stamp(39)
            )
            insertNote(
                connection,
                key = "NOTE_K32_ALL_NEW",
                parentItemKey = "ITEM_K32_PARENT",
                title = allTitle,
                plainText = allBody,
                dateModified = stamp(40)
            )
            insertNote(
                connection,
                key = "NOTE_K32_MISSING",
                parentItemKey = "ITEM_K32_PARENT",
                title = "note " + titleWords.filter { it != "k32" }.joinToString(" "),
                plainText = allBody,
                dateModified = stamp(41)
            )
            assertNoteTermsMatchLegacy(
                connection,
                terms,
                listOf("NOTE_K32_ALL_NEW", "NOTE_K32_ALL_OLD"),
                96
            )
        }
    }
    @Test
    fun wildcardsAndEscapesAreMatchedLiterallyInNotes() {
        withDatabase { connection ->
            insertNote(
                connection,
                key = "NOTE_COMBO",
                parentItemKey = null,
                title = "combo note",
                plainText = "use snake_case and reached 100% recall",
                dateModified = stamp(8)
            )
            insertNote(
                connection,
                key = "NOTE_SLASH",
                parentItemKey = null,
                title = "path note",
                plainText = "paths like a\\b in practice",
                dateModified = stamp(7)
            )
            insertNote(
                connection,
                key = "NOTE_SLASH_OVER",
                parentItemKey = null,
                title = "path note",
                plainText = "paths like ab in practice",
                dateModified = stamp(6)
            )
            insertNote(
                connection,
                key = "NOTE_PERCENT",
                parentItemKey = null,
                title = "percent note",
                plainText = "reached 100% recall",
                dateModified = stamp(5)
            )
            insertNote(
                connection,
                key = "NOTE_PERCENT_OVER",
                parentItemKey = null,
                title = "percent note",
                plainText = "reached 1000 recall",
                dateModified = stamp(4)
            )
            insertNote(
                connection,
                key = "NOTE_SNAKE",
                parentItemKey = null,
                title = "code note",
                plainText = "use snake_case here",
                dateModified = stamp(3)
            )
            insertNote(
                connection,
                key = "NOTE_SNAKE_OVER",
                parentItemKey = null,
                title = "code note",
                plainText = "use snakeXcase here",
                dateModified = stamp(2)
            )

            val snakeKeys = assertNoteTermsMatchLegacy(
                connection,
                listOf("snake_case"),
                listOf("NOTE_COMBO", "NOTE_SNAKE"),
                3
            ).map { it.key }
            val percentKeys = assertNoteTermsMatchLegacy(
                connection,
                listOf("100%"),
                listOf("NOTE_COMBO", "NOTE_PERCENT"),
                3
            ).map { it.key }
            val slashKeys = assertNoteTermsMatchLegacy(
                connection,
                listOf("a\\b"),
                listOf("NOTE_SLASH"),
                3
            ).map { it.key }
            val comboKeys = assertNoteTermsMatchLegacy(
                connection,
                listOf("snake_case", "100%"),
                listOf("NOTE_COMBO"),
                6
            ).map { it.key }

            val allKeys = snakeKeys + percentKeys + slashKeys + comboKeys
            listOf("NOTE_SNAKE_OVER", "NOTE_PERCENT_OVER", "NOTE_SLASH_OVER").forEach { key ->
                assertFalse(allKeys.contains(key))
            }

            // 2) Every one of the 3 note LIKE branches matches "_" literally.
            insertNote(
                connection,
                key = "NOTE_TEXT_HIT",
                parentItemKey = null,
                title = "ordinary note",
                plainText = "contains plain_x_y",
                dateModified = stamp(13)
            )
            insertNote(
                connection,
                key = "NOTE_TEXT_MISS",
                parentItemKey = null,
                title = "ordinary note",
                plainText = "contains plainXxY",
                dateModified = stamp(12)
            )
            insertNote(
                connection,
                key = "NOTE_TITLE_HIT",
                parentItemKey = null,
                title = "contains note_title_x_y",
                plainText = "body only",
                dateModified = stamp(11)
            )
            insertNote(
                connection,
                key = "NOTE_TITLE_MISS",
                parentItemKey = null,
                title = "contains note_titleXxY",
                plainText = "body only",
                dateModified = stamp(10)
            )
            insertItem(connection, "ITEM_PARENT_TITLE_HIT", "contains parent_title_x_y")
            insertItem(connection, "ITEM_PARENT_TITLE_MISS", "contains parent_titleXxY")
            insertNote(
                connection,
                key = "NOTE_PARENT_TITLE_HIT",
                parentItemKey = "ITEM_PARENT_TITLE_HIT",
                title = "ordinary note",
                plainText = "body only",
                dateModified = stamp(9)
            )
            insertNote(
                connection,
                key = "NOTE_PARENT_TITLE_MISS",
                parentItemKey = "ITEM_PARENT_TITLE_MISS",
                title = "ordinary note",
                plainText = "body only",
                dateModified = stamp(8)
            )

            val literalPairs = listOf(
                Triple("plain_x_y", "NOTE_TEXT_HIT", "NOTE_TEXT_MISS"),
                Triple("note_title_x_y", "NOTE_TITLE_HIT", "NOTE_TITLE_MISS"),
                Triple("parent_title_x_y", "NOTE_PARENT_TITLE_HIT", "NOTE_PARENT_TITLE_MISS")
            )
            assertEquals(MultiTermSearchSql.NOTE_BRANCHES_PER_TERM, literalPairs.size)
            literalPairs.forEach { (term, hitKey, missKey) ->
                val matchedKeys = assertNoteTermsMatchLegacy(
                    connection,
                    listOf(term),
                    listOf(hitKey),
                    3
                ).map { it.key }
                assertEquals(listOf(hitKey), matchedKeys)
                assertFalse(matchedKeys.contains(missKey))
            }
        }
    }

    @Test
    fun trashedOrDeletedParentNotesStayOutWhileStandaloneAndOrphanNotesStayIn() {
        withDatabase { connection ->
            insertItem(connection, "ITEM_TRASHED", "alpha trashed parent", isTrashed = 1)
            insertItem(connection, "ITEM_DELETED", "alpha deleted parent", deleted = 1)
            insertItem(connection, "ITEM_ACTIVE", "alpha active parent")
            insertNote(
                connection,
                key = "NOTE_TRASHED_PARENT",
                parentItemKey = "ITEM_TRASHED",
                title = "child",
                plainText = "alpha body",
                dateModified = stamp(7)
            )
            insertNote(
                connection,
                key = "NOTE_DELETED_PARENT",
                parentItemKey = "ITEM_DELETED",
                title = "child",
                plainText = "alpha body",
                dateModified = stamp(6)
            )
            insertNote(
                connection,
                key = "NOTE_SELF_DELETED",
                parentItemKey = null,
                title = "deleted note",
                plainText = "alpha body",
                dateModified = stamp(5),
                isDeleted = 1
            )
            insertNote(
                connection,
                key = "NOTE_STANDALONE",
                parentItemKey = null,
                title = "standalone",
                plainText = "alpha standalone",
                dateModified = stamp(4)
            )
            insertNote(
                connection,
                key = "NOTE_ORPHAN",
                parentItemKey = "ITEM_ABSENT",
                title = "orphan",
                plainText = "alpha orphan",
                dateModified = stamp(3)
            )
            insertNote(
                connection,
                key = "NOTE_ACTIVE_CHILD",
                parentItemKey = "ITEM_ACTIVE",
                title = "child",
                plainText = "alpha active child",
                dateModified = stamp(2)
            )
            insertNote(
                connection,
                key = "NOTE_ACTIVE_PARENT_TITLE",
                parentItemKey = "ITEM_ACTIVE",
                title = "other",
                plainText = "body without term",
                dateModified = stamp(1)
            )

            val rows = assertNoteTermsMatchLegacy(
                connection,
                listOf("alpha"),
                listOf(
                    "NOTE_STANDALONE",
                    "NOTE_ORPHAN",
                    "NOTE_ACTIVE_CHILD",
                    "NOTE_ACTIVE_PARENT_TITLE"
                ),
                3
            )
            val keys = rows.map { it.key }
            listOf("NOTE_TRASHED_PARENT", "NOTE_DELETED_PARENT", "NOTE_SELF_DELETED").forEach { key ->
                assertFalse(keys.contains(key))
            }
            assertEquals("alpha active parent", rows.last().parentItemTitle)
        }
    }

    @Test
    fun bindCountIsCappedAt96AndRejectsAnEmptyTermList() {
        val terms = (1..32).map { "w" + it.toString().padStart(2, '0') }
        val bound = MultiTermSearchSql.noteSearchSql(terms)
        assertEquals(96, bound.args.size)
        assertEquals(96, bound.sql.count { it == '?' })
        assertEquals(96, escapeClauseCount(bound.sql))
        assertTrue(bound.args.size <= 999)
        assertEquals(96, MultiTermSearchSql.MAX_NOTE_BINDS)
        assertEquals(3, MultiTermSearchSql.NOTE_BRANCHES_PER_TERM)
        assertTrue(bound.sql.length < 64_000)
        assertEquals(96, LibraryQueryHelpers.MAX_FTS_TOKENS * MultiTermSearchSql.NOTE_BRANCHES_PER_TERM)
        assertEquals(
            terms.flatMap { term -> List(3) { LibraryQueryHelpers.buildLikePattern(term) } },
            bound.args
        )
        assertThrows(IllegalArgumentException::class.java) {
            MultiTermSearchSql.noteSearchSql(emptyList())
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun stamp(sequence: Int): String = "stamp-" + sequence.toString().padStart(6, '0')

    private fun escapeClauseCount(sql: String): Int = sql.split("ESCAPE '\\'").size - 1

    private fun assertNoteTermsMatchLegacy(
        connection: Connection,
        terms: List<String>,
        expectedKeys: List<String>,
        expectedBindCount: Int
    ): List<NoteSummaryRow> {
        val bound = MultiTermSearchSql.noteSearchSql(terms)
        val expectedArgs = terms.flatMap { term ->
            List(MultiTermSearchSql.NOTE_BRANCHES_PER_TERM) { LibraryQueryHelpers.buildLikePattern(term) }
        }
        assertEquals(expectedArgs, bound.args)
        assertEquals(expectedArgs.size, bound.sql.count { it == '?' })
        assertEquals(expectedArgs.size, escapeClauseCount(bound.sql))
        assertEquals(expectedBindCount, bound.args.size)
        assertTrue(bound.args.size <= 999)
        val legacy = legacyNoteSearch(connection, terms)
        val fresh = freshNoteSearch(connection, bound)
        assertEquals(legacy, fresh)
        assertEquals(expectedKeys, fresh.map { it.key })
        assertEquals(expectedKeys, legacy.map { it.key })
        return fresh
    }

    private fun withDatabase(block: (Connection) -> Unit) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL DEFAULT '', " +
                        "deleted INTEGER NOT NULL DEFAULT 0, isTrashed INTEGER NOT NULL DEFAULT 0)"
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
        title: String,
        deleted: Int = 0,
        isTrashed: Int = 0
    ) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, title, deleted, isTrashed) VALUES (?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, title)
            statement.setInt(3, deleted)
            statement.setInt(4, isTrashed)
            statement.executeUpdate()
        }
    }

    private fun insertNote(
        connection: Connection,
        key: String,
        parentItemKey: String?,
        title: String,
        plainText: String,
        dateModified: String,
        isDeleted: Int = 0
    ) {
        connection.prepareStatement(
            "INSERT INTO notes (`key`, parentItemKey, title, plainText, dateAdded, dateModified, isDeleted) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, parentItemKey)
            statement.setString(3, title)
            statement.setString(4, plainText)
            statement.setString(5, dateModified)
            statement.setString(6, dateModified)
            statement.setInt(7, isDeleted)
            statement.executeUpdate()
        }
    }

    private fun readNoteRows(resultSet: ResultSet): List<NoteSummaryRow> {
        val rows = ArrayList<NoteSummaryRow>()
        while (resultSet.next()) {
            rows.add(
                NoteSummaryRow(
                    key = resultSet.getString("key"),
                    parentItemKey = resultSet.getString("parentItemKey"),
                    title = resultSet.getString("title"),
                    previewText = resultSet.getString("previewText"),
                    dateAdded = resultSet.getString("dateAdded"),
                    dateModified = resultSet.getString("dateModified"),
                    parentItemTitle = resultSet.getString("parentItemTitle")
                )
            )
        }
        return rows
    }

    private fun legacyNoteSearch(connection: Connection, terms: List<String>): List<NoteSummaryRow> {
        val lists = terms.map { term ->
            val pattern = LibraryQueryHelpers.buildLikePattern(term)
            val sql = LibraryDao.NOTE_SUMMARY_SEARCH_SQL.replace(":pattern", "?")
            val bindCount = sql.count { it == '?' }
            assertEquals(3, bindCount)
            connection.prepareStatement(sql).use { statement ->
                repeat(bindCount) { index -> statement.setString(index + 1, pattern) }
                statement.executeQuery().use { resultSet -> readNoteRows(resultSet) }
            }
        }
        return LibraryQueryHelpers.intersectByKey(lists) { it.key }
    }

    private fun freshNoteSearch(connection: Connection, bound: BoundSearchSql): List<NoteSummaryRow> {
        assertEquals(bound.args.size, bound.sql.count { it == '?' })
        connection.prepareStatement(bound.sql).use { statement ->
            bound.args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { resultSet ->
                return readNoteRows(resultSet)
            }
        }
    }
}
