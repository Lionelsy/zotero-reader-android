package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes the production tag statements (`LibraryDao.ITEM_LIST_ROWS_BY_TAG_SQL` and
 * `LibraryDao.OBSERVE_TAGS_SQL`, the exact strings behind `observeItemListRowsByTag` and
 * `observeTags`) against a real SQLite engine via sqlite-jdbc.
 *
 * The sidebar badge and the tag list must follow the same "show automatic tags" predicate
 * (decision A2): for the same `includeAutomatic` value, a tag's badge count equals the number
 * of distinct active items its tag rows return, and deleted/trashed items stay out of both
 * sides. The strict fixture uses the v4 `PRIMARY KEY(itemKey, tag)`; the relaxed fixture drops
 * it so the historical same-item manual+automatic duplicate pair can be injected and
 * `COUNT(DISTINCT ...)`, `IN` and `MIN(isAutomatic)` must collapse it.
 */
class TagFilterSqlTest {

    @Test
    fun offAndOnKeepTagRowsAndSidebarBadgeCountsInStep() {
        withDatabase { connection ->
            insertItem(connection, key = "00000001", dateAdded = "00001")
            insertItem(connection, key = "00000002", dateAdded = "00002")
            insertTag(connection, itemKey = "00000001", tag = "AI", isAutomatic = 0)
            insertTag(connection, itemKey = "00000002", tag = "AI", isAutomatic = 1)

            val offBadges = badges(connection, includeAutomatic = false)
            val offRows = tagRows(connection, tag = "AI", includeAutomatic = false)
            assertEquals(
                "OFF counts only the manual tag row",
                listOf(TagWithCount("AI", false, 1)),
                offBadges
            )
            assertEquals("OFF returns only the manual-tagged item", listOf("00000001"), offRows)
            assertEquals(
                "OFF badge count equals the tag row count",
                offBadges.single().itemCount,
                offRows.size
            )

            val onBadges = badges(connection, includeAutomatic = true)
            val onRows = tagRows(connection, tag = "AI", includeAutomatic = true)
            assertEquals(
                "ON counts manual and automatic rows",
                listOf(TagWithCount("AI", false, 2)),
                onBadges
            )
            assertEquals(
                "ON returns both items newest first",
                listOf("00000002", "00000001"),
                onRows
            )
            assertEquals(
                "ON badge count equals the tag row count",
                onBadges.single().itemCount,
                onRows.size
            )
        }
    }

    @Test
    fun relaxedDuplicateRowsCountOnceAndHiddenItemsStayOut() {
        withDatabase(relaxedItemTags = true) { connection ->
            insertItem(connection, key = "00000001", dateAdded = "00001")
            insertItem(connection, key = "00000002", dateAdded = "00002")
            insertItem(connection, key = "00000003", dateAdded = "00003")
            insertItem(connection, key = "00000004", dateAdded = "00004")
            insertItem(connection, key = "00000005", dateAdded = "00005", deleted = 1)
            insertItem(connection, key = "00000006", dateAdded = "00006", isTrashed = 1)

            insertTag(connection, itemKey = "00000001", tag = "AI", isAutomatic = 0)
            insertTag(connection, itemKey = "00000002", tag = "AI", isAutomatic = 1)
            insertTag(connection, itemKey = "00000003", tag = "AI", isAutomatic = 0)
            insertTag(connection, itemKey = "00000003", tag = "AI", isAutomatic = 1)
            insertTag(connection, itemKey = "00000004", tag = "OTHER", isAutomatic = 1)
            insertTag(connection, itemKey = "00000005", tag = "AI", isAutomatic = 0)
            insertTag(connection, itemKey = "00000006", tag = "AI", isAutomatic = 0)

            val offBadges = badges(connection, includeAutomatic = false)
            val offAiRows = tagRows(connection, tag = "AI", includeAutomatic = false)
            val offOtherRows = tagRows(connection, tag = "OTHER", includeAutomatic = false)
            assertEquals(
                "OFF counts each active manually tagged item once",
                listOf(TagWithCount("AI", false, 2)),
                offBadges
            )
            assertEquals(
                "OFF returns the duplicate-row item once, newest first",
                listOf("00000003", "00000001"),
                offAiRows
            )
            assertEquals("OFF has no OTHER tag rows", emptyList<String>(), offOtherRows)
            assertEquals(
                "OFF badge count equals the AI tag row count",
                offBadges.single().itemCount,
                offAiRows.size
            )
            assertFalse("deleted item is hidden when off", "00000005" in offAiRows)
            assertFalse("trashed item is hidden when off", "00000006" in offAiRows)

            val onBadges = badges(connection, includeAutomatic = true)
            val onAiRows = tagRows(connection, tag = "AI", includeAutomatic = true)
            val onOtherRows = tagRows(connection, tag = "OTHER", includeAutomatic = true)
            assertEquals(
                "ON counts manual and automatic items once each",
                listOf(
                    TagWithCount("AI", false, 3),
                    TagWithCount("OTHER", true, 1)
                ),
                onBadges
            )
            assertEquals(
                "ON returns every active AI item once, newest first",
                listOf("00000003", "00000002", "00000001"),
                onAiRows
            )
            assertEquals("ON returns the automatic OTHER item", listOf("00000004"), onOtherRows)
            assertEquals("ON AI badge count equals the AI tag row count", 3, onAiRows.size)
            assertEquals("ON OTHER badge count equals the OTHER tag row count", 1, onOtherRows.size)
            assertEquals(
                "every badge count equals its tag row count",
                onBadges.map { it.tag to it.itemCount },
                listOf("AI" to onAiRows.size, "OTHER" to onOtherRows.size)
            )
            assertFalse("deleted item is hidden when on", "00000005" in onAiRows)
            assertFalse("trashed item is hidden when on", "00000006" in onAiRows)
        }
    }

    @Test
    fun tagNamesCompareCaseSensitivelyAndBadgeOrderIsStable() {
        withDatabase { connection ->
            insertItem(connection, key = "00000001", dateAdded = "00001")
            insertItem(connection, key = "00000002", dateAdded = "00002")
            insertItem(connection, key = "00000003", dateAdded = "00003")
            insertItem(connection, key = "00000004", dateAdded = "00004")
            insertItem(connection, key = "00000005", dateAdded = "00005")

            insertTag(connection, itemKey = "00000001", tag = "mix", isAutomatic = 0)
            insertTag(connection, itemKey = "00000002", tag = "Mix", isAutomatic = 0)
            insertTag(connection, itemKey = "00000003", tag = "mix", isAutomatic = 0)
            insertTag(connection, itemKey = "00000004", tag = "Alpha", isAutomatic = 0)
            insertTag(connection, itemKey = "00000005", tag = "beta", isAutomatic = 0)

            val expectedBadges = listOf(
                TagWithCount("mix", false, 2),
                TagWithCount("Alpha", false, 1),
                TagWithCount("beta", false, 1),
                TagWithCount("Mix", false, 1)
            )
            assertEquals(
                "badges order by count then tag name case-insensitively",
                expectedBadges,
                badges(connection, includeAutomatic = false)
            )
            assertEquals(
                "tag rows match the tag name case-sensitively",
                listOf("00000003", "00000001"),
                tagRows(connection, tag = "mix", includeAutomatic = false)
            )
            assertEquals(
                "a differently cased tag name is a different tag",
                listOf("00000002"),
                tagRows(connection, tag = "Mix", includeAutomatic = false)
            )

            assertEquals(
                "ON keeps the same badges when every row is manual",
                expectedBadges,
                badges(connection, includeAutomatic = true)
            )
            assertEquals(
                "ON keeps the same tag rows when every row is manual",
                listOf("00000003", "00000001"),
                tagRows(connection, tag = "mix", includeAutomatic = true)
            )
            assertEquals(
                "ON keeps the same other-cased tag rows when every row is manual",
                listOf("00000002"),
                tagRows(connection, tag = "Mix", includeAutomatic = true)
            )
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun withDatabase(relaxedItemTags: Boolean = false, block: (Connection) -> Unit) {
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
                        "lastReadAt INTEGER NOT NULL DEFAULT 0, hasPdfAttachment INTEGER NOT NULL DEFAULT 0, " +
                        "hasBilingualDualPdf INTEGER NOT NULL DEFAULT 0, hasCachedPdf INTEGER NOT NULL DEFAULT 0, " +
                        "deleted INTEGER NOT NULL DEFAULT 0, isTrashed INTEGER NOT NULL DEFAULT 0)"
                )
                val tagsDdl = if (relaxedItemTags) {
                    "CREATE TABLE item_tags (itemKey TEXT NOT NULL, tag TEXT NOT NULL, " +
                        "isAutomatic INTEGER NOT NULL)"
                } else {
                    "CREATE TABLE item_tags (itemKey TEXT NOT NULL, tag TEXT NOT NULL, " +
                        "isAutomatic INTEGER NOT NULL, PRIMARY KEY(itemKey, tag))"
                }
                statement.executeUpdate(tagsDdl)
            }
            block(connection)
        }
    }

    private fun insertItem(
        connection: Connection,
        key: String,
        dateAdded: String,
        deleted: Int = 0,
        isTrashed: Int = 0
    ) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, dateAdded, deleted, isTrashed) VALUES (?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, dateAdded)
            statement.setInt(3, deleted)
            statement.setInt(4, isTrashed)
            statement.executeUpdate()
        }
    }

    private fun insertTag(connection: Connection, itemKey: String, tag: String, isAutomatic: Int) {
        connection.prepareStatement(
            "INSERT INTO item_tags (itemKey, tag, isAutomatic) VALUES (?, ?, ?)"
        ).use { statement ->
            statement.setString(1, itemKey)
            statement.setString(2, tag)
            statement.setInt(3, isAutomatic)
            statement.executeUpdate()
        }
    }

    private fun badges(connection: Connection, includeAutomatic: Boolean): List<TagWithCount> {
        val sql = LibraryDao.OBSERVE_TAGS_SQL.replace(":includeAutomatic", "?")
        assertEquals("OBSERVE_TAGS_SQL binds one placeholder", 1, sql.count { it == '?' })
        connection.prepareStatement(sql).use { statement ->
            statement.setInt(1, if (includeAutomatic) 1 else 0)
            statement.executeQuery().use { resultSet ->
                val rows = ArrayList<TagWithCount>()
                while (resultSet.next()) {
                    rows.add(
                        TagWithCount(
                            tag = resultSet.getString("tag"),
                            isAutomatic = resultSet.getInt("isAutomatic") != 0,
                            itemCount = resultSet.getInt("itemCount")
                        )
                    )
                }
                return rows
            }
        }
    }

    private fun tagRows(connection: Connection, tag: String, includeAutomatic: Boolean): List<String> {
        val sql = LibraryDao.ITEM_LIST_ROWS_BY_TAG_SQL
            .replace(":tag", "?")
            .replace(":includeAutomatic", "?")
        assertEquals("ITEM_LIST_ROWS_BY_TAG_SQL binds two placeholders", 2, sql.count { it == '?' })
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, tag)
            statement.setInt(2, if (includeAutomatic) 1 else 0)
            statement.executeQuery().use { resultSet ->
                val keys = ArrayList<String>()
                while (resultSet.next()) {
                    keys.add(resultSet.getString("key"))
                }
                return keys
            }
        }
    }
}
