package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes the two production statements behind the optional reading-progress backup section
 * (`LibraryDao.ITEMS_WITH_READ_TIMESTAMPS_SQL` and `ATTACHMENTS_WITH_READING_POSITION_SQL`) against
 * a real SQLite engine via sqlite-jdbc.
 *
 * A read mark only exists locally, so these rows are the only copy a backup has. The statements
 * must return exactly the rows with a timestamp/page — including an item read and then marked
 * unread, whose timestamp is kept — and no row for something that was never opened.
 */
class ReadingProgressSqlTest {

    @Test
    fun itemQuerySelectsOnlyRowsWithAReadTimestamp() {
        withDatabase { connection ->
            insertItem(connection, "READ_B", isRead = 0, lastReadAt = 222L)
            insertItem(connection, "READ_A", isRead = 1, lastReadAt = 111L)
            insertItem(connection, "MARKED_UNREAD_ONLY", isRead = 1, lastReadAt = 0L)
            insertItem(connection, "NEVER_OPENED", isRead = 0, lastReadAt = 0L)

            assertEquals(
                "items read and then marked unread keep their timestamp; never-opened items are out",
                listOf(
                    ReadingProgressItemRow(key = "READ_A", isRead = true, lastReadAt = 111L),
                    ReadingProgressItemRow(key = "READ_B", isRead = false, lastReadAt = 222L)
                ),
                queryItems(connection)
            )
        }
    }

    @Test
    fun attachmentQuerySelectsOnlyRowsWithASavedPage() {
        withDatabase { connection ->
            insertAttachment(connection, "ATT_B", lastReadPage = 7, totalPages = 20)
            insertAttachment(connection, "ATT_A", lastReadPage = 3, totalPages = 12)
            insertAttachment(connection, "ATT_NEVER_PAGED", lastReadPage = 0, totalPages = 30)

            assertEquals(
                listOf(
                    ReadingProgressAttachmentRow(key = "ATT_A", lastReadPage = 3, totalPages = 12),
                    ReadingProgressAttachmentRow(key = "ATT_B", lastReadPage = 7, totalPages = 20)
                ),
                queryAttachments(connection)
            )
        }
    }

    @Test
    fun emptyTablesProduceEmptyLists() {
        withDatabase { connection ->
            assertEquals(emptyList<ReadingProgressItemRow>(), queryItems(connection))
            assertEquals(emptyList<ReadingProgressAttachmentRow>(), queryAttachments(connection))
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
                        "isRead INTEGER NOT NULL DEFAULT 0, lastReadAt INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE TABLE attachments (`key` TEXT NOT NULL PRIMARY KEY, " +
                        "lastReadPage INTEGER NOT NULL DEFAULT 0, " +
                        "totalPages INTEGER NOT NULL DEFAULT 0)"
                )
            }
            block(connection)
        }
    }

    private fun insertItem(connection: Connection, key: String, isRead: Int, lastReadAt: Long) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, isRead, lastReadAt) VALUES (?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setInt(2, isRead)
            statement.setLong(3, lastReadAt)
            statement.executeUpdate()
        }
    }

    private fun insertAttachment(
        connection: Connection,
        key: String,
        lastReadPage: Int,
        totalPages: Int
    ) {
        connection.prepareStatement(
            "INSERT INTO attachments (`key`, lastReadPage, totalPages) VALUES (?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setInt(2, lastReadPage)
            statement.setInt(3, totalPages)
            statement.executeUpdate()
        }
    }

    private fun queryItems(connection: Connection): List<ReadingProgressItemRow> =
        connection.prepareStatement(LibraryDao.ITEMS_WITH_READ_TIMESTAMPS_SQL).use { statement ->
            statement.executeQuery().use { rs ->
                val rows = ArrayList<ReadingProgressItemRow>()
                while (rs.next()) {
                    rows.add(
                        ReadingProgressItemRow(
                            key = rs.getString("key"),
                            isRead = rs.getInt("isRead") != 0,
                            lastReadAt = rs.getLong("lastReadAt")
                        )
                    )
                }
                rows
            }
        }

    private fun queryAttachments(connection: Connection): List<ReadingProgressAttachmentRow> =
        connection.prepareStatement(LibraryDao.ATTACHMENTS_WITH_READING_POSITION_SQL).use { statement ->
            statement.executeQuery().use { rs ->
                val rows = ArrayList<ReadingProgressAttachmentRow>()
                while (rs.next()) {
                    rows.add(
                        ReadingProgressAttachmentRow(
                            key = rs.getString("key"),
                            lastReadPage = rs.getInt("lastReadPage"),
                            totalPages = rs.getInt("totalPages")
                        )
                    )
                }
                rows
            }
        }
}
