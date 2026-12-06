package io.github.lionelsy.zoteroreader.data.onedrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Quality backlog onedrive-2, list half. A prefetch no longer stamps `lastOpenedAt`, so the two
 * cached-copy orderings in `LibraryDao` now see `lastOpenedAt == 0` for every never-opened
 * prefetched copy. This runs the DAO's own SQL text (read from the source, so it cannot drift)
 * against a real SQLite engine and states the resulting order:
 *
 *  - LRU (`getCachedAttachmentsOrderByLru`): never opened first in `key` order, then least
 *    recently opened first;
 *  - "已缓存离线" (`observeCachedItemListRows`): items the user read, most recently opened first,
 *    and only then the items a prefetch brought in, newest modification first.
 *
 * Room itself cannot run on the plain JVM test classpath; desktop SQLite shares the ordering
 * semantics of the Android engine for this SQL (no FTS, no device-specific collation).
 */
class CachedListOrderingSqlTest {

    private fun dao(): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/data/db/LibraryDao.kt")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    /** The SQL of the `@Query` that precedes [daoFunctionName], taken verbatim from the DAO source. */
    private fun queryOf(daoFunctionName: String): String {
        // The SQL body may not contain another triple quote, so the match cannot reach back into
        // an earlier query.
        val pattern = "@Query\\(\\s*\"\"\"\\s*((?:(?!\"\"\")[\\s\\S])*?)\"\"\"\\s*\\)\\s*" +
            "abstract\\s+(?:suspend\\s+)?fun\\s+" + Regex.escape(daoFunctionName) + "\\s*\\("
        val match = Regex(pattern).find(dao())
            ?: error("no @Query found for LibraryDao.$daoFunctionName")
        return match.groupValues[1].trim()
    }

    @Test
    fun neverOpenedCopiesAreFirstForLruAndLastInTheCachedOfflineList() {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, itemType TEXT NOT NULL DEFAULT '', " +
                        "title TEXT NOT NULL DEFAULT '', creatorsSummary TEXT NOT NULL DEFAULT '', " +
                        "date TEXT NOT NULL DEFAULT '', year TEXT NOT NULL DEFAULT '', " +
                        "publicationTitle TEXT NOT NULL DEFAULT '', dateAdded TEXT NOT NULL DEFAULT '', " +
                        "dateModified TEXT NOT NULL DEFAULT '', isRead INTEGER NOT NULL DEFAULT 0, " +
                        "lastReadAt INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, " +
                        "isTrashed INTEGER NOT NULL DEFAULT 0, hasPdfAttachment INTEGER NOT NULL DEFAULT 0, " +
                        "hasBilingualDualPdf INTEGER NOT NULL DEFAULT 0, hasCachedPdf INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE TABLE attachments (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "localCachePath TEXT, lastOpenedAt INTEGER NOT NULL DEFAULT 0, isDeleted INTEGER NOT NULL DEFAULT 0)"
                )
                fun item(key: String, dateModified: String) = statement.executeUpdate(
                    "INSERT INTO items (`key`, dateModified) VALUES ('$key', '$dateModified')"
                )
                fun attachment(key: String, itemKey: String, openedAt: Long, cached: Boolean = true, deleted: Boolean = false) =
                    statement.executeUpdate(
                        "INSERT INTO attachments (`key`, parentItemKey, localCachePath, lastOpenedAt, isDeleted) " +
                            "VALUES ('$key', '$itemKey', " +
                            (if (cached) "'/pdf_cache/$key/Paper.pdf'" else "NULL") +
                            ", $openedAt, ${if (deleted) 1 else 0})"
                    )

                item("I_READ1", "2024-01-01 00:00:00")
                item("I_READ2", "2024-02-01 00:00:00")
                item("I_MIXED", "2024-03-01 00:00:00")
                item("I_NEWER", "2025-05-01 00:00:00")
                item("I_OLDER", "2025-04-01 00:00:00")
                // Two papers the user read, oldest first.
                attachment("A_READ1", "I_READ1", openedAt = 1_000L)
                attachment("A_READ2", "I_READ2", openedAt = 2_000L)
                // A paper with a read PDF and a second, never-opened PDF.
                attachment("A_MIXED_READ", "I_MIXED", openedAt = 3_000L)
                attachment("A_MIXED_NEW", "I_MIXED", openedAt = 0L)
                // Papers only a prefetch brought in.
                attachment("A_NEWER", "I_NEWER", openedAt = 0L)
                attachment("A_OLDER", "I_OLDER", openedAt = 0L)
                // Noise that must not appear: a deleted attachment, and one without a cache pointer.
                attachment("A_DELETED", "I_READ1", openedAt = 9_000L, deleted = true)
                attachment("A_EVICTED", "I_NEWER", openedAt = 8_000L, cached = false)
            }

            fun rows(sql: String, map: (java.sql.ResultSet) -> String): List<String> =
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { resultSet ->
                        buildList {
                            while (resultSet.next()) add(map(resultSet))
                        }
                    }
                }

            assertEquals(
                "LRU order: never opened first (key order), then least recently opened first",
                listOf("A_MIXED_NEW", "A_NEWER", "A_OLDER", "A_READ1", "A_READ2", "A_MIXED_READ"),
                rows(queryOf("getCachedAttachmentsOrderByLru")) { it.getString("key") }
            )
            assertEquals(
                "cached-offline list: read papers most recently opened first, prefetched ones last",
                listOf("I_MIXED", "I_READ2", "I_READ1", "I_NEWER", "I_OLDER"),
                rows(queryOf("observeCachedItemListRows")) { it.getString("key") }
            )
        }
    }
}
