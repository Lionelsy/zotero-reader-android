package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes the production notes-list search statement (`LibraryDao.NOTE_SUMMARY_SEARCH_SQL`, the
 * exact string behind `searchNoteSummaries`) against a real SQLite engine via sqlite-jdbc.
 *
 * This is the regression test for the old bug: the notes list used to filter
 * `SUBSTR(plainText, 1, 500)` in Kotlin, so a keyword after character 500 could never match. The
 * SQL must match the *whole* `plainText` while still returning only the bounded preview.
 *
 * Notes have no FTS, so this statement is the only way to find a `snake_case` identifier in a
 * note. `\`, `%` and `_` in a keyword are therefore matched literally: the pattern built by
 * [LibraryQueryHelpers.buildLikePattern] escapes them, and every `LIKE` in the statement carries
 * `ESCAPE '\'`. The item-list statement is covered the same way by `ItemListLikeSearchSqlTest`.
 */
class NoteSummarySearchSqlTest {

    @Test
    fun keywordAfterTheFiveHundredCharacterPreviewBoundaryStillMatches() {
        withDatabase { connection ->
            insertItem(connection, "ITEM1", "父文献标题")
            val longPlainText = "甲".repeat(600) + "边界关键词"
            insertNote(
                connection = connection,
                key = "NOTE_LONG",
                parentItemKey = "ITEM1",
                title = "长笔记",
                plainText = longPlainText,
                dateModified = "2024-02-01"
            )

            // Sanity: the 500-character preview really cannot contain the keyword, which is why
            // the old in-memory filter missed it.
            assertFalse(longPlainText.take(500).contains("边界关键词"))

            val rows = search(connection, "边界关键词")

            assertEquals(1, rows.size)
            val row = rows.single()
            assertEquals("NOTE_LONG", row.key)
            assertEquals("ITEM1", row.parentItemKey)
            assertEquals("父文献标题", row.parentItemTitle)
            assertEquals("the returned preview stays bounded", 500, row.previewText.length)
            assertFalse("matching is done on the full text, not the preview", row.previewText.contains("边界关键词"))
        }
    }

    @Test
    fun titleParentTitleAndBoundedPreviewKeepThePreviousNotesListSemantics() {
        withDatabase { connection ->
            insertItem(connection, "ITEM_Q", "量子计算综述")
            insertNote(connection, "NOTE_PARENT", "ITEM_Q", "普通标题", "没有命中的正文", "2024-01-01")
            insertNote(connection, "NOTE_TITLE", null, "标题里有量子计算", "正文", "2024-02-01")
            insertNote(connection, "NOTE_DELETED", null, "已删除", "量子计算", "2024-03-01", isDeleted = 1)
            insertNote(connection, "NOTE_EARLY", null, "早期", "早期关键词在开头", "2024-04-01")

            val titleMatches = search(connection, "量子计算")
            assertEquals(
                "title and parent-title matches survive, deleted notes are excluded",
                listOf("NOTE_TITLE", "NOTE_PARENT"),
                titleMatches.map { it.key }
            )
            assertEquals(
                "a title match still returns the note-body preview, never the title",
                listOf("正文", "没有命中的正文"),
                titleMatches.map { it.previewText }
            )

            val earlyMatch = search(connection, "早期关键词")
            assertEquals(1, earlyMatch.size)
            assertEquals("早期关键词在开头", earlyMatch.single().previewText)
        }
    }

    @Test
    fun tailMatchStillReturnsExactlyTheLeadingPreviewSlice() {
        withDatabase { connection ->
            insertItem(connection, "ITEM_TAIL", "父文献")
            val prefix = "开头".repeat(300)
            val fullText = prefix + "尾部命中"
            insertNote(
                connection = connection,
                key = "NOTE_TAIL",
                parentItemKey = "ITEM_TAIL",
                title = "长笔记",
                plainText = fullText,
                dateModified = "2024-06-01"
            )

            assertFalse(
                "the keyword sits beyond the 500-character preview",
                prefix.take(500).contains("尾部命中")
            )

            val row = search(connection, "尾部命中").single()
            assertEquals("the match uses the full note body", "NOTE_TAIL", row.key)
            assertEquals(
                "the list receives the bounded leading slice, not the whole body",
                prefix.take(500),
                row.previewText
            )
            assertEquals(500, row.previewText.length)
        }
    }

    @Test
    fun anUnderscoreInAKeywordIsMatchedLiterally() {
        withDatabase { connection ->
            insertNote(connection, "NOTE_SNAKE", null, "代码", "use snake_case here", "2024-02-01")
            insertNote(connection, "NOTE_FLAT", null, "正文", "use snakecase here", "2024-03-01")

            assertEquals(listOf("NOTE_SNAKE"), search(connection, "snake_case").map { it.key })
        }
    }

    @Test
    fun aPercentSignAndABackslashAreMatchedLiterally() {
        withDatabase { connection ->
            insertNote(connection, "NOTE_SYMBOLS", null, "符号", """reached 100% on a\b""", "2024-02-01")
            insertNote(connection, "NOTE_PLAIN", null, "正文", "reached 1000 on ab", "2024-03-01")

            assertEquals(listOf("NOTE_SYMBOLS"), search(connection, "100%").map { it.key })
            assertEquals(listOf("NOTE_SYMBOLS"), search(connection, """a\b""").map { it.key })
        }
    }

    @Test
    fun everySearchedColumnMatchesAnUnderscoreLiterally() {
        withDatabase { connection ->
            // One `LIKE` per searched column. For each of them: a note whose text holds `x_y`,
            // and one whose text holds `xy` instead.
            insertItem(connection, "ITEM_PARENT", "Journal of x_y")
            insertItem(connection, "ITEM_FLAT_PARENT", "Journal of xy")
            insertNote(connection, "NOTE_BODY", null, "标题", "about x_y", "2024-01-01")
            insertNote(connection, "NOTE_FLAT_BODY", null, "标题", "about xy", "2024-02-01")
            insertNote(connection, "NOTE_TITLE", null, "x_y explained", "正文", "2024-03-01")
            insertNote(connection, "NOTE_FLAT_TITLE", null, "xy explained", "正文", "2024-04-01")
            insertNote(connection, "NOTE_PARENT_TITLE", "ITEM_PARENT", "标题", "正文", "2024-05-01")
            insertNote(connection, "NOTE_FLAT_PARENT_TITLE", "ITEM_FLAT_PARENT", "标题", "正文", "2024-06-01")

            assertEquals(
                "each column's `LIKE` must honour the escape, or that column cannot be searched for `_`",
                setOf("NOTE_BODY", "NOTE_TITLE", "NOTE_PARENT_TITLE"),
                search(connection, "x_y").map { it.key }.toSet()
            )
            assertEquals(
                "an underscore in the stored text is not dropped to match a plain keyword",
                setOf("NOTE_FLAT_BODY", "NOTE_FLAT_TITLE", "NOTE_FLAT_PARENT_TITLE"),
                search(connection, "xy").map { it.key }.toSet()
            )
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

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

    private fun search(connection: Connection, rawQuery: String): List<NoteSummaryRow> {
        val pattern = LibraryQueryHelpers.buildLikePattern(rawQuery)
        val sql = LibraryDao.NOTE_SUMMARY_SEARCH_SQL.replace(":pattern", "?")
        val bindCount = sql.count { it == '?' }
        assertTrue("the search predicate must bind the pattern at least once", bindCount >= 1)

        connection.prepareStatement(sql).use { statement ->
            repeat(bindCount) { index ->
                statement.setString(index + 1, pattern)
            }
            statement.executeQuery().use { rs ->
                val rows = ArrayList<NoteSummaryRow>()
                while (rs.next()) {
                    rows.add(
                        NoteSummaryRow(
                            key = rs.getString("key"),
                            parentItemKey = rs.getString("parentItemKey"),
                            title = rs.getString("title"),
                            previewText = rs.getString("previewText"),
                            dateAdded = rs.getString("dateAdded"),
                            dateModified = rs.getString("dateModified"),
                            parentItemTitle = rs.getString("parentItemTitle")
                        )
                    )
                }
                return rows
            }
        }
    }
}
