package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Types

private const val DDL_ITEMS =
    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, " +
        "deleted INTEGER NOT NULL DEFAULT 0, isTrashed INTEGER NOT NULL DEFAULT 0)"
private const val DDL_ATTACHMENTS =
    "CREATE TABLE attachments (`key` TEXT NOT NULL PRIMARY KEY, " +
        "parentItemKey TEXT, filename TEXT NOT NULL DEFAULT '', " +
        "contentType TEXT NOT NULL DEFAULT '', isDeleted INTEGER NOT NULL DEFAULT 0)"

/** Binds `:itemKey`/`:attachmentKey` in occurrence order and runs the production statement. */
private fun queryLive(connection: Connection, itemKey: String, attachmentKey: String): Boolean {
    val parameter = Regex(":(itemKey|attachmentKey)\\b")
    val binds = parameter.findAll(LibraryDao.CONTINUE_READING_TARGET_LIVE_SQL)
        .map { it.groupValues[1] }
        .toList()
    assertTrue("the production statement must bind both keys", binds.isNotEmpty())
    val sql = parameter.replace(LibraryDao.CONTINUE_READING_TARGET_LIVE_SQL, "?")
    return connection.prepareStatement(sql).use { statement ->
        binds.forEachIndexed { i, name ->
            statement.setString(i + 1, if (name == "itemKey") itemKey else attachmentKey)
        }
        statement.executeQuery().use { rs ->
            assertTrue("EXISTS must return exactly one row", rs.next())
            val value = rs.getInt(1)
            assertTrue("EXISTS must return 0 or 1, was $value", value == 0 || value == 1)
            assertFalse("EXISTS must return exactly one row", rs.next())
            value != 0
        }
    }
}

/**
 * Executes the production continue-reading liveness statement against a real SQLite engine via
 * sqlite-jdbc: one `SELECT EXISTS` decides whether the item is active and the attachment is an
 * undeleted PDF owned by it.
 */
class ContinueReadingTargetLiveSqlTest {

    @Test
    fun livePdfAttachmentIsLive() {
        withDatabase { connection ->
            insertItem(connection, "ITEM")
            insertAttachment(
                connection,
                "ATT",
                parentItemKey = "ITEM",
                filename = "paper.pdf",
                contentType = "application/pdf"
            )
            assertTrue(queryLive(connection, "ITEM", "ATT"))
        }
    }

    @Test
    fun isPdfPredicateIsCaseInsensitiveAndExact() {
        withDatabase { connection ->
            insertItem(connection, "ITEM")
            val cases = listOf(
                Triple("application/pdf", "x.docx", true),
                Triple("", "x.pdf", true),
                Triple("application/pdf", "x.PDF", true),
                Triple("APPLICATION/PDF", "x.bin", true),
                Triple("Application/Pdf", "", true),
                Triple("application/octet-stream", "scan.PdF", true),
                Triple("text/pdf", "x.bin", false),
                Triple("application/pdf2", "x.txt", false),
                Triple("text/html", "x.pdf.html", false),
                Triple("text/html", "x.txt", false),
                Triple("text/plain", "x.pdfx", false),
                Triple("text/plain", "x.pdf ", false)
            )
            cases.forEachIndexed { index, (contentType, filename, expected) ->
                val attachmentKey = "ATT_$index"
                insertAttachment(
                    connection,
                    attachmentKey,
                    parentItemKey = "ITEM",
                    filename = filename,
                    contentType = contentType
                )
                assertEquals(
                    "contentType='$contentType' filename='$filename'",
                    expected,
                    queryLive(connection, "ITEM", attachmentKey)
                )
            }
        }
    }

    @Test
    fun deletedTrashedOrMissingItemIsNotLive() {
        withDatabase { connection ->
            insertItem(connection, "ITEM_DEL", deleted = 1)
            insertAttachment(
                connection,
                "ATT_DEL_ITEM",
                parentItemKey = "ITEM_DEL",
                filename = "paper.pdf",
                contentType = "application/pdf"
            )
            insertItem(connection, "ITEM_TRASH", isTrashed = 1)
            insertAttachment(
                connection,
                "ATT_TRASH_ITEM",
                parentItemKey = "ITEM_TRASH",
                filename = "paper.pdf",
                contentType = "application/pdf"
            )
            insertAttachment(
                connection,
                "ATT_ORPHAN",
                parentItemKey = "GHOST",
                filename = "paper.pdf",
                contentType = "application/pdf"
            )

            assertFalse(queryLive(connection, "ITEM_DEL", "ATT_DEL_ITEM"))
            assertFalse(queryLive(connection, "ITEM_TRASH", "ATT_TRASH_ITEM"))
            assertFalse(queryLive(connection, "GHOST", "ATT_ORPHAN"))

            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "UPDATE items SET isTrashed = 0 WHERE `key` = 'ITEM_TRASH'"
                )
            }
            assertTrue(queryLive(connection, "ITEM_TRASH", "ATT_TRASH_ITEM"))
        }
    }

    @Test
    fun missingDeletedOrUnownedAttachmentIsNotLive() {
        withDatabase { connection ->
            insertItem(connection, "ITEM")
            insertItem(connection, "OTHER")

            // Active item with no attachments at all.
            assertFalse(queryLive(connection, "ITEM", "ATT_MISSING"))

            insertAttachment(
                connection,
                "ATT_DEL",
                parentItemKey = "ITEM",
                filename = "paper.pdf",
                contentType = "application/pdf",
                isDeleted = 1
            )
            insertAttachment(
                connection,
                "ATT_FOREIGN",
                parentItemKey = "OTHER",
                filename = "paper.pdf",
                contentType = "application/pdf"
            )
            insertAttachment(
                connection,
                "ATT_NO_PARENT",
                parentItemKey = null,
                filename = "paper.pdf",
                contentType = "application/pdf"
            )
            insertAttachment(
                connection,
                "ATT_OTHER",
                parentItemKey = "ITEM",
                filename = "paper.pdf",
                contentType = "application/pdf"
            )

            assertFalse(queryLive(connection, "ITEM", "ATT_DEL"))
            assertFalse(queryLive(connection, "ITEM", "ATT_FOREIGN"))
            assertFalse(queryLive(connection, "ITEM", "ATT_NO_PARENT"))
            assertFalse(queryLive(connection, "ITEM", "ATT_MISSING"))
            assertTrue(queryLive(connection, "OTHER", "ATT_FOREIGN"))

            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "UPDATE attachments SET isDeleted = 0 WHERE `key` = 'ATT_DEL'"
                )
            }
            assertTrue(queryLive(connection, "ITEM", "ATT_DEL"))
        }
    }

    @Test
    fun itemAndAttachmentMustBothBeLiveInTheSameQuery() {
        withDatabase { connection ->
            insertItem(connection, "ITEM_A")
            insertAttachment(
                connection,
                "ATT_A",
                parentItemKey = "ITEM_A",
                filename = "a.pdf",
                contentType = "application/pdf"
            )
            insertItem(connection, "ITEM_B")
            insertAttachment(
                connection,
                "ATT_B",
                parentItemKey = "ITEM_B",
                filename = "b.pdf",
                contentType = "application/pdf",
                isDeleted = 1
            )
            insertItem(connection, "ITEM_C", isTrashed = 1)
            insertAttachment(
                connection,
                "ATT_C",
                parentItemKey = "ITEM_C",
                filename = "c.pdf",
                contentType = "application/pdf"
            )

            val itemKeys = listOf("ITEM_A", "ITEM_B", "ITEM_C")
            val attachmentKeys = listOf("ATT_A", "ATT_B", "ATT_C")
            fun results(): List<Boolean> = itemKeys.flatMap { itemKey ->
                attachmentKeys.map { attachmentKey ->
                    queryLive(connection, itemKey, attachmentKey)
                }
            }

            val expected = listOf(
                true, false, false,
                false, false, false,
                false, false, false
            )
            val first = results()
            val second = results()
            assertEquals(expected, first)
            assertEquals(first, second)
        }
    }

    private fun withDatabase(block: (Connection) -> Unit) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(DDL_ITEMS)
                statement.executeUpdate(DDL_ATTACHMENTS)
            }
            block(connection)
        }
    }

    private fun insertItem(
        connection: Connection,
        key: String,
        deleted: Int = 0,
        isTrashed: Int = 0
    ) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, deleted, isTrashed) VALUES (?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setInt(2, deleted)
            statement.setInt(3, isTrashed)
            statement.executeUpdate()
        }
    }

    private fun insertAttachment(
        connection: Connection,
        key: String,
        parentItemKey: String?,
        filename: String,
        contentType: String,
        isDeleted: Int = 0
    ) {
        connection.prepareStatement(
            "INSERT INTO attachments (`key`, parentItemKey, filename, contentType, isDeleted) " +
                "VALUES (?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            if (parentItemKey == null) {
                statement.setNull(2, Types.VARCHAR)
            } else {
                statement.setString(2, parentItemKey)
            }
            statement.setString(3, filename)
            statement.setString(4, contentType)
            statement.setInt(5, isDeleted)
            statement.executeUpdate()
        }
    }
}
