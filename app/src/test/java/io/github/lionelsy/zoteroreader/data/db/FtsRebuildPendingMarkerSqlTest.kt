package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Runs the production FTS-pending statements ([LibraryDao.FTS_REBUILD_PENDING_MARKER_SQL] and
 * [LibraryDao.FTS_REBUILD_PENDING_CHECK_SQL]), the production cleanup behind `deleteAllFts`
 * ([LibraryDao.DELETE_ALL_FTS_SQL]) and the production item-list search statements against a real
 * SQLite FTS4 engine through sqlite-jdbc.
 *
 * The marker is a reserved row inside `item_fts` (docid -1, all indexed columns empty), so the
 * full-index rebuild's DELETE removes it atomically. These tests pin that the row cannot collide
 * with ordinary inserts, cannot be matched by the production search statements, and disappears
 * together with the index content.
 */
class FtsRebuildPendingMarkerSqlTest {

    @Test
    fun markerRowIsIdempotentHiddenFromSearchAndClearedByTheIndexDelete() {
        withDatabase { connection ->
            assertFalse("a fresh index has no pending rebuild", isPending(connection))

            exec(connection, LibraryDao.FTS_REBUILD_PENDING_MARKER_SQL)
            // A second full-sync batch in the same run must not fail on the reserved docid.
            exec(connection, LibraryDao.FTS_REBUILD_PENDING_MARKER_SQL)
            assertTrue(isPending(connection))
            assertEquals(1, count(connection, "SELECT COUNT(*) FROM item_fts"))
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT docid, itemKey, title, creatorsSummary, creatorsText, publicationTitle, " +
                        "abstractNote, tagsText, notesText FROM item_fts"
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(-1L, rs.getLong("docid"))
                    assertEquals("__fts_rebuild_pending__", rs.getString("itemKey"))
                    assertEquals("", rs.getString("title"))
                    assertEquals("", rs.getString("creatorsSummary"))
                    assertEquals("", rs.getString("creatorsText"))
                    assertEquals("", rs.getString("publicationTitle"))
                    assertEquals("", rs.getString("abstractNote"))
                    assertEquals("", rs.getString("tagsText"))
                    assertEquals("", rs.getString("notesText"))
                    assertFalse("the marker is the only row", rs.next())
                }
            }

            // Ordinary inserts (which do not pass a docid) must not collide with the marker.
            insertFts(connection, "ITEM0001", "Deep Learning", "Seungwoo Shin")
            insertFts(connection, "ITEM0002", "Graph Search", "Jaehoon Lee")
            assertTrue(isPending(connection))
            assertEquals(3, count(connection, "SELECT COUNT(*) FROM item_fts"))
            assertEquals(2, count(connection, "SELECT COUNT(DISTINCT docid) FROM item_fts WHERE docid != -1"))
            assertEquals(
                "MATCH only sees the real items, never the empty marker row",
                listOf("ITEM0001", "ITEM0002"),
                connection.prepareStatement(
                    "SELECT itemKey FROM item_fts WHERE item_fts MATCH 'Deep OR Graph' ORDER BY itemKey"
                ).use { statement ->
                    statement.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getString(1)) }
                    }
                }
            )

            // What rebuildFtsIndex starts with: the production delete removes the marker atomically.
            exec(connection, LibraryDao.DELETE_ALL_FTS_SQL)
            assertFalse(isPending(connection))
            assertEquals(0, count(connection, "SELECT COUNT(*) FROM item_fts"))

            // And a repopulated index does not inherit the old docid.
            insertFts(connection, "ITEM0003", "After Rebuild", "Minsoo Kim")
            assertFalse(isPending(connection))
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT docid, itemKey FROM item_fts").use { rs ->
                    assertTrue(rs.next())
                    assertNotEquals(-1L, rs.getLong("docid"))
                    assertEquals("ITEM0003", rs.getString("itemKey"))
                    assertFalse(rs.next())
                }
            }
        }
    }

    @Test
    fun pendingMarkerStaysOutOfTheProductionItemListSearch() {
        withDatabase { connection ->
            insertItem(connection, "ITEM0001", "Deep Learning")
            insertFts(connection, "ITEM0001", "Deep Learning", "Seungwoo Shin")
            exec(connection, LibraryDao.FTS_REBUILD_PENDING_MARKER_SQL)

            val ftsSql = LibraryDao.ITEM_LIST_FTS_SEARCH_SQL.replace(":ftsQuery", "?")
            val hits = connection.prepareStatement(ftsSql).use { statement ->
                statement.setString(1, LibraryQueryHelpers.buildFtsMatchQuery("Deep"))
                statement.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getString("key")) }
                }
            }
            assertEquals("the production FTS search returns only the real item", listOf("ITEM0001"), hits)

            // The LIKE half reads item_fts.creatorsText through the production statement; the
            // marker's itemKey is not an items row and its empty creatorsText cannot surface a
            // phantom item, even for the wildcard-shaped pattern built from an empty query.
            assertEquals(
                "the production LIKE search returns only the real item",
                listOf("ITEM0001"),
                searchLike(connection, "Deep")
            )
            assertEquals(listOf("ITEM0001"), searchLike(connection, ""))
            assertEquals(
                listOf(emptyList<String>()),
                listOf(searchLike(connection, "__fts_rebuild_pending__"))
            )
            assertEquals(
                "the marker row is never matched as a token of its own",
                0,
                count(connection, "SELECT COUNT(*) FROM item_fts WHERE item_fts MATCH 'pending'")
            )
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun isPending(connection: Connection): Boolean =
        connection.createStatement().use { statement ->
            statement.executeQuery(LibraryDao.FTS_REBUILD_PENDING_CHECK_SQL).use { rs ->
                assertTrue(rs.next())
                rs.getInt(1) != 0
            }
        }

    private fun count(connection: Connection, sql: String): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rs ->
                assertTrue(rs.next())
                rs.getInt(1)
            }
        }

    private fun exec(connection: Connection, sql: String) {
        connection.createStatement().use { statement -> statement.executeUpdate(sql) }
    }

    /** Runs the production LIKE statement with the production pattern for [rawQuery]. */
    private fun searchLike(connection: Connection, rawQuery: String): List<String> {
        val pattern = LibraryQueryHelpers.buildLikePattern(rawQuery)
        val sql = LibraryDao.ITEM_LIST_LIKE_SEARCH_SQL.replace(":pattern", "?")
        val bindCount = sql.count { it == '?' }
        assertTrue("the statement must bind the pattern", bindCount >= 1)
        return connection.prepareStatement(sql).use { statement ->
            repeat(bindCount) { index -> statement.setString(index + 1, pattern) }
            statement.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString("key")) }
            }
        }
    }

    private fun withDatabase(block: (Connection) -> Unit) {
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

    private fun insertItem(connection: Connection, key: String, title: String) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, itemType, title, creatorsJson, creatorsSummary, dateModified) " +
                "VALUES (?, 'journalArticle', ?, '[]', 'Shin et al.', '2024-01-01')"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, title)
            statement.executeUpdate()
        }
    }

    private fun insertFts(connection: Connection, key: String, title: String, creatorsSummary: String) {
        connection.prepareStatement(
            "INSERT INTO item_fts (`itemKey`, `title`, `creatorsSummary`, `creatorsText`, " +
                "`publicationTitle`, `abstractNote`, `tagsText`, `notesText`) " +
                "VALUES (?, ?, ?, '', '', '', '', '')"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, title)
            statement.setString(3, creatorsSummary)
            statement.executeUpdate()
        }
    }
}
