package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes the production statements behind the optional reading-progress backup section against a
 * real SQLite engine via sqlite-jdbc:
 *
 * - the export queries `LibraryDao.ITEMS_WITH_READ_TIMESTAMPS_SQL` and
 *   `ATTACHMENTS_WITH_READING_POSITION_SQL`;
 * - the import's two conditional writes `LibraryDao.APPLY_IMPORTED_ITEM_PROGRESS_SQL` and
 *   `APPLY_IMPORTED_ATTACHMENT_PROGRESS_SQL`.
 *
 * A read mark only exists locally, so these rows are the only copy a backup has. The export
 * statements must return exactly the rows with a timestamp/page — including an item read and then
 * marked unread, whose timestamp is kept — and no row for something that was never opened. The
 * writes must never overwrite a local timestamp/page and must not touch a row twice.
 */
class ReadingProgressSqlTest {

    @Test
    fun itemUpdateOnlyWritesIntoARowWithoutALocalTimestamp() {
        withDatabase { connection ->
            insertItem(connection, "EMPTY", isRead = 0, lastReadAt = 0L)
            insertItem(connection, "READ", isRead = 0, lastReadAt = 500L)

            assertEquals(
                "an imported mark is written into a row that has none",
                1,
                applyItemProgress(connection, "EMPTY", isRead = true, lastReadAt = 700L)
            )
            assertEquals(
                "a local timestamp wins over the backup's",
                0,
                applyItemProgress(connection, "READ", isRead = true, lastReadAt = 700L)
            )
            assertEquals(
                "a row the library does not have is never created",
                0,
                applyItemProgress(connection, "MISSING", isRead = true, lastReadAt = 700L)
            )

            assertEquals(ItemProgress(isRead = true, lastReadAt = 700L), readItem(connection, "EMPTY"))
            assertEquals(ItemProgress(isRead = false, lastReadAt = 500L), readItem(connection, "READ"))
        }
    }

    @Test
    fun attachmentUpdateOnlyWritesIntoARowWithoutAPage_andKeepsTotalPagesWhenTheBackupHasNone() {
        withDatabase { connection ->
            insertAttachment(connection, "EMPTY", lastReadPage = 0, totalPages = 30)
            insertAttachment(connection, "NO_TOTAL", lastReadPage = 0, totalPages = 0)
            insertAttachment(connection, "PAGED", lastReadPage = 4, totalPages = 10)

            assertEquals(
                "a page is written; totalPages = 0 keeps the local total",
                1,
                applyAttachmentProgress(connection, "EMPTY", lastReadPage = 7, totalPages = 0)
            )
            assertEquals(
                "a positive totalPages is written",
                1,
                applyAttachmentProgress(connection, "NO_TOTAL", lastReadPage = 5, totalPages = 12)
            )
            assertEquals(
                "a local page wins over the backup's",
                0,
                applyAttachmentProgress(connection, "PAGED", lastReadPage = 9, totalPages = 99)
            )
            assertEquals(
                "a row the library does not have is never created",
                0,
                applyAttachmentProgress(connection, "MISSING", lastReadPage = 1, totalPages = 2)
            )

            assertEquals(AttachmentProgress(7, 30), readAttachment(connection, "EMPTY"))
            assertEquals(AttachmentProgress(5, 12), readAttachment(connection, "NO_TOTAL"))
            assertEquals(AttachmentProgress(4, 10), readAttachment(connection, "PAGED"))
        }
    }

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

    private data class ItemProgress(val isRead: Boolean, val lastReadAt: Long)

    private data class AttachmentProgress(val lastReadPage: Int, val totalPages: Int)

    private fun applyItemProgress(
        connection: Connection,
        key: String,
        isRead: Boolean,
        lastReadAt: Long
    ): Int {
        // Room binds `:name`; JDBC only has positional placeholders, so replace them in their
        // occurrence order: SET isRead, lastReadAt, then WHERE key.
        val sql = LibraryDao.APPLY_IMPORTED_ITEM_PROGRESS_SQL
            .replace(":isRead", "?")
            .replace(":lastReadAt", "?")
            .replace(":itemKey", "?")
        return connection.prepareStatement(sql).use { statement ->
            statement.setInt(1, if (isRead) 1 else 0)
            statement.setLong(2, lastReadAt)
            statement.setString(3, key)
            statement.executeUpdate()
        }
    }

    private fun readItem(connection: Connection, key: String): ItemProgress =
        connection.prepareStatement(
            "SELECT isRead, lastReadAt FROM items WHERE `key` = ?"
        ).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rs ->
                assertTrue("missing item $key", rs.next())
                ItemProgress(isRead = rs.getInt("isRead") != 0, lastReadAt = rs.getLong("lastReadAt"))
            }
        }

    private fun applyAttachmentProgress(
        connection: Connection,
        key: String,
        lastReadPage: Int,
        totalPages: Int
    ): Int {
        // Occurrence order: SET lastReadPage, totalPages (CASE checks and writes it), WHERE key.
        val sql = LibraryDao.APPLY_IMPORTED_ATTACHMENT_PROGRESS_SQL
            .replace(":lastReadPage", "?")
            .replace(":totalPages", "?")
            .replace(":attachmentKey", "?")
        return connection.prepareStatement(sql).use { statement ->
            statement.setInt(1, lastReadPage)
            statement.setInt(2, totalPages)
            statement.setInt(3, totalPages)
            statement.setString(4, key)
            statement.executeUpdate()
        }
    }

    private fun readAttachment(connection: Connection, key: String): AttachmentProgress =
        connection.prepareStatement(
            "SELECT lastReadPage, totalPages FROM attachments WHERE `key` = ?"
        ).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rs ->
                assertTrue("missing attachment $key", rs.next())
                AttachmentProgress(
                    lastReadPage = rs.getInt("lastReadPage"),
                    totalPages = rs.getInt("totalPages")
                )
            }
        }
}
