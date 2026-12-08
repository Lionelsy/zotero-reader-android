package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * Executes the six cross-item note statements (`LibraryDao.ALL_NOTES_SQL`,
 * `ALL_NOTES_WITH_ITEM_INFO_SQL`, `ALL_NOTE_SUMMARIES_SQL`, `NOTE_SUMMARY_SEARCH_SQL`,
 * `ALL_NOTES_COUNT_SQL` and `SIDEBAR_COUNTS_SQL`) against a real SQLite engine via sqlite-jdbc.
 *
 * Trashing a paper only flips `items.isTrashed`; its child notes keep `notes.isDeleted = 0`. Every
 * statement that lists, searches or counts notes across the whole library therefore has to look at
 * the parent itself. The fixture holds one note per parent state (including a read paper that must
 * stay visible), plus a standalone note and one whose parent row is missing — both of those must
 * stay visible.
 */
class NoteVisibilitySqlTest {

    @Test
    fun crossItemListSearchAndCountsHideNotesOfTrashedOrDeletedParents() {
        withDatabase { connection ->
            seedLibrary(connection)

            assertEquals(
                "the plain note list leaves out notes whose paper is trashed or deleted",
                VISIBLE_NOTES,
                noteKeys(connection, LibraryDao.ALL_NOTES_SQL)
            )
            assertEquals(
                "the note list that also reads the parent title leaves out the same notes",
                VISIBLE_NOTES,
                noteKeys(connection, LibraryDao.ALL_NOTES_WITH_ITEM_INFO_SQL)
            )
            assertEquals(
                "the All notes projection leaves out the same notes",
                VISIBLE_NOTES,
                noteKeys(connection, LibraryDao.ALL_NOTE_SUMMARIES_SQL)
            )
            assertEquals(
                "a keyword match inside a hidden note must not reach the search results",
                VISIBLE_NOTES,
                searchNoteKeys(connection, NOTE_TEXT_MARKER)
            )
            assertEquals(
                "the cross-item note count matches the visible list",
                VISIBLE_NOTES.size,
                allNotesCount(connection)
            )
            assertEquals(
                "the sidebar All notes badge matches the visible list",
                VISIBLE_NOTES.size,
                sidebarAllNotes(connection)
            )
        }
    }

    @Test
    fun restoringTheParentItemBringsItsNotesBack() {
        withDatabase { connection ->
            seedLibrary(connection)
            setItemTrashed(connection, "ITEM_TRASHED", trashed = false)

            val visibleAfterRestore = listOf(
                "NOTE_READ_PARENT",
                "NOTE_LIVE",
                "NOTE_TRASHED",
                "NOTE_STANDALONE",
                "NOTE_ORPHAN"
            )

            assertEquals(visibleAfterRestore, noteKeys(connection, LibraryDao.ALL_NOTES_SQL))
            assertEquals(visibleAfterRestore, noteKeys(connection, LibraryDao.ALL_NOTES_WITH_ITEM_INFO_SQL))
            assertEquals(visibleAfterRestore, noteKeys(connection, LibraryDao.ALL_NOTE_SUMMARIES_SQL))
            assertEquals(visibleAfterRestore, searchNoteKeys(connection, NOTE_TEXT_MARKER))
            assertEquals(visibleAfterRestore.size, allNotesCount(connection))
            assertEquals(visibleAfterRestore.size, sidebarAllNotes(connection))
        }
    }

    @Test
    fun titleMatchesUseTheSameVisibilityRuleAsThePlainTextMatch() {
        withDatabase { connection ->
            seedLibrary(connection)

            assertEquals(
                "a parent-title match must not reveal a note of a trashed paper",
                emptyList<String>(),
                searchNoteKeys(connection, "回收站文献")
            )
            assertEquals(
                "a parent-title match must not reveal a note of a deleted paper",
                emptyList<String>(),
                searchNoteKeys(connection, "已删除文献")
            )
            assertEquals(
                "a parent-title match still finds the note of a read paper",
                listOf("NOTE_READ_PARENT"),
                searchNoteKeys(connection, "已读文献")
            )
            assertEquals(
                "a note-title match still finds a visible note",
                listOf("NOTE_LIVE"),
                searchNoteKeys(connection, "可见笔记标题")
            )
            assertEquals(
                "a note-title match must not reveal a hidden note",
                emptyList<String>(),
                searchNoteKeys(connection, "隐藏笔记标题")
            )
        }
    }

    // -------------------------------------------------------------------------
    // Fixture
    // -------------------------------------------------------------------------

    private fun seedLibrary(connection: Connection) {
        insertItem(connection, "ITEM_LIVE", "正常文献")
        insertItem(connection, "ITEM_READ", "已读文献", isRead = true)
        insertItem(connection, "ITEM_TRASHED", "回收站文献", isTrashed = true)
        insertItem(connection, "ITEM_DELETED", "已删除文献", deleted = true)

        // dateModified also fixes the expected list order (newest first).
        insertNote(connection, "NOTE_READ_PARENT", "ITEM_READ", "2024-01-06")
        insertNote(connection, "NOTE_LIVE", "ITEM_LIVE", "2024-01-05", title = "可见笔记标题")
        insertNote(connection, "NOTE_TRASHED", "ITEM_TRASHED", "2024-01-04", title = "隐藏笔记标题")
        insertNote(connection, "NOTE_DELETED_PARENT", "ITEM_DELETED", "2024-01-03")
        insertNote(connection, "NOTE_STANDALONE", null, "2024-01-02")
        insertNote(connection, "NOTE_ORPHAN", "ITEM_MISSING", "2024-01-01")
    }

    // -------------------------------------------------------------------------
    // Statement runners
    // -------------------------------------------------------------------------

    private fun noteKeys(connection: Connection, sql: String): List<String> =
        connection.prepareStatement(sql).use { statement ->
            statement.executeQuery().use { resultSet -> resultSet.column("key") }
        }

    private fun searchNoteKeys(connection: Connection, query: String): List<String> {
        val pattern = LibraryQueryHelpers.buildLikePattern(query)
        val sql = LibraryDao.NOTE_SUMMARY_SEARCH_SQL.replace(":pattern", "?")
        val bindCount = sql.count { it == '?' }
        assertTrue("the search predicate must bind the pattern at least once", bindCount >= 1)

        connection.prepareStatement(sql).use { statement ->
            repeat(bindCount) { index -> statement.setString(index + 1, pattern) }
            statement.executeQuery().use { resultSet -> return resultSet.column("key") }
        }
    }

    private fun allNotesCount(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery(LibraryDao.ALL_NOTES_COUNT_SQL).use { resultSet ->
                resultSet.next()
                resultSet.getInt(1)
            }
        }

    private fun sidebarAllNotes(connection: Connection): Int {
        val sql = LibraryDao.SIDEBAR_COUNTS_SQL.replace(":limit", "?")
        connection.prepareStatement(sql).use { statement ->
            statement.setInt(1, 50)
            statement.executeQuery().use { resultSet ->
                resultSet.next()
                return resultSet.getInt("allNotes")
            }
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
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT NOT NULL DEFAULT '', deleted INTEGER NOT NULL DEFAULT 0, " +
                        "isTrashed INTEGER NOT NULL DEFAULT 0, isRead INTEGER NOT NULL DEFAULT 0, " +
                        "lastReadAt INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE TABLE notes (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "title TEXT NOT NULL DEFAULT '', htmlContent TEXT NOT NULL DEFAULT '', " +
                        "plainText TEXT NOT NULL DEFAULT '', dateAdded TEXT NOT NULL DEFAULT '', " +
                        "dateModified TEXT NOT NULL DEFAULT '', version INTEGER NOT NULL DEFAULT 0, " +
                        "isDeleted INTEGER NOT NULL DEFAULT 0)"
                )
                // SIDEBAR_COUNTS_SQL also counts cached attachments; the fixture has none, so an
                // empty table is all that subquery needs to stay runnable.
                statement.executeUpdate(
                    "CREATE TABLE attachments (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "localCachePath TEXT, isDeleted INTEGER NOT NULL DEFAULT 0)"
                )
            }
            block(connection)
        }
    }

    private fun insertItem(
        connection: Connection,
        key: String,
        title: String,
        deleted: Boolean = false,
        isTrashed: Boolean = false,
        isRead: Boolean = false
    ) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, title, deleted, isTrashed, isRead) VALUES (?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, title)
            statement.setInt(3, if (deleted) 1 else 0)
            statement.setInt(4, if (isTrashed) 1 else 0)
            statement.setInt(5, if (isRead) 1 else 0)
            statement.executeUpdate()
        }
    }

    private fun insertNote(
        connection: Connection,
        key: String,
        parentItemKey: String?,
        dateModified: String,
        title: String = "笔记 $key"
    ) {
        connection.prepareStatement(
            "INSERT INTO notes (`key`, parentItemKey, title, plainText, dateAdded, dateModified, isDeleted) " +
                "VALUES (?, ?, ?, ?, ?, ?, 0)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, parentItemKey)
            statement.setString(3, title)
            statement.setString(4, "$NOTE_TEXT_MARKER $key")
            statement.setString(5, dateModified)
            statement.setString(6, dateModified)
            statement.executeUpdate()
        }
    }

    private fun setItemTrashed(connection: Connection, key: String, trashed: Boolean) {
        connection.prepareStatement("UPDATE items SET isTrashed = ? WHERE `key` = ?").use { statement ->
            statement.setInt(1, if (trashed) 1 else 0)
            statement.setString(2, key)
            statement.executeUpdate()
        }
    }

    private fun ResultSet.column(column: String): List<String> {
        val values = ArrayList<String>()
        while (next()) values.add(getString(column))
        return values
    }

    private companion object {
        const val NOTE_TEXT_MARKER = "共同关键词"

        val VISIBLE_NOTES = listOf("NOTE_READ_PARENT", "NOTE_LIVE", "NOTE_STANDALONE", "NOTE_ORPHAN")
    }
}
