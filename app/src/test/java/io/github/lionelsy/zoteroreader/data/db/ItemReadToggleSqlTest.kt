package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes the production statement behind toggling an item's read flag against a real SQLite
 * engine via sqlite-jdbc:
 * `LibraryDao.TOGGLE_ITEM_READ_STATUS_SQL`.
 *
 * The detail pane hands the ViewModel the item it last rendered, which can lag a write the user
 * has not seen yet. The statement must flip whatever the row holds at update time so two rapid
 * taps flip twice instead of writing the same target value twice.
 */
class ItemReadToggleSqlTest {

    @Test
    fun aTapFlipsWhateverTheRowHoldsNow_evenWhenThatDiffersFromTheRenderedSnapshot() {
        withDatabase { connection ->
            // The pane still shows unread, but another writer already marked the row read.
            insertItem(connection, "ITEM_1", isRead = 1, lastReadAt = 500L)

            assertEquals(
                "the tap updates the row",
                1,
                toggleItemRead(connection, "ITEM_1", lastReadAt = 700L)
            )
            assertEquals(
                ItemReadState(isRead = false, lastReadAt = 500L),
                readItem(connection, "ITEM_1")
            )
        }
    }

    @Test
    fun twoTapsFlipTwiceAndReturnToTheOriginalState() {
        withDatabase { connection ->
            insertItem(connection, "ITEM_1", isRead = 0, lastReadAt = 0L)

            assertEquals(1, toggleItemRead(connection, "ITEM_1", lastReadAt = 1000L))
            assertEquals(
                ItemReadState(isRead = true, lastReadAt = 1000L),
                readItem(connection, "ITEM_1")
            )

            assertEquals(1, toggleItemRead(connection, "ITEM_1", lastReadAt = 2000L))
            assertEquals(
                ItemReadState(isRead = false, lastReadAt = 1000L),
                readItem(connection, "ITEM_1")
            )
        }
    }

    @Test
    fun becomingReadStampsTheTime_andBecomingUnreadKeepsIt() {
        withDatabase { connection ->
            insertItem(connection, "ITEM_1", isRead = 1, lastReadAt = 300L)

            assertEquals(1, toggleItemRead(connection, "ITEM_1", lastReadAt = 400L))
            assertEquals(
                "marking unread keeps the earlier timestamp",
                ItemReadState(isRead = false, lastReadAt = 300L),
                readItem(connection, "ITEM_1")
            )

            assertEquals(1, toggleItemRead(connection, "ITEM_1", lastReadAt = 500L))
            assertEquals(
                "marking read again stamps the new time",
                ItemReadState(isRead = true, lastReadAt = 500L),
                readItem(connection, "ITEM_1")
            )
        }
    }

    @Test
    fun aTapOnAMissingKeyUpdatesNothingAndCreatesNoRow() {
        withDatabase { connection ->
            insertItem(connection, "ITEM_1", isRead = 0, lastReadAt = 0L)

            assertEquals(
                "a key the library no longer has updates nothing",
                0,
                toggleItemRead(connection, "GONE", lastReadAt = 700L)
            )
            assertEquals("no row is created for the missing key", 1, countItems(connection))
            assertEquals(
                "the existing row is untouched",
                ItemReadState(isRead = false, lastReadAt = 0L),
                readItem(connection, "ITEM_1")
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
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, " +
                        "isRead INTEGER NOT NULL DEFAULT 0, lastReadAt INTEGER NOT NULL DEFAULT 0)"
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

    private data class ItemReadState(val isRead: Boolean, val lastReadAt: Long)

    private fun toggleItemRead(connection: Connection, key: String, lastReadAt: Long): Int {
        // Room binds `:name`; JDBC only has positional placeholders, so replace them in their
        // occurrence order: the CASE's :lastReadAt, then WHERE key.
        val sql = LibraryDao.TOGGLE_ITEM_READ_STATUS_SQL
            .replace(":lastReadAt", "?")
            .replace(":itemKey", "?")
        return connection.prepareStatement(sql).use { statement ->
            statement.setLong(1, lastReadAt)
            statement.setString(2, key)
            statement.executeUpdate()
        }
    }

    private fun readItem(connection: Connection, key: String): ItemReadState =
        connection.prepareStatement(
            "SELECT isRead, lastReadAt FROM items WHERE `key` = ?"
        ).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rs ->
                assertTrue("missing item $key", rs.next())
                ItemReadState(
                    isRead = rs.getInt("isRead") != 0,
                    lastReadAt = rs.getLong("lastReadAt")
                )
            }
        }

    private fun countItems(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM items").use { rs ->
                assertTrue(rs.next())
                rs.getInt(1)
            }
        }
}
