package io.github.lionelsy.zoteroreader.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes MIGRATION_3_4 against a real SQLite engine instead of only recording `execSQL`
 * strings. The plain JVM test classpath has no Robolectric/Android SQLite, so sqlite-jdbc is used
 * as the closest executable substitute; it catches SQL syntax errors, an FTS4 table definition
 * that does not accept `creatorsText`, and a backfill that loses the old columns.
 *
 * The migration adds `bilingual_pairs` and recreates `item_fts` with `creatorsText`; the rows the
 * user already had (items, attachments) must still be readable afterwards.
 */
class Migration3To4ExecutionTest {

    @Test
    fun migration3To4_addsThePairTableAndRebuildsFtsWithCreatorsText() {
        withDatabase { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT NOT NULL DEFAULT '', creatorsSummary TEXT NOT NULL DEFAULT '', " +
                        "publicationTitle TEXT NOT NULL DEFAULT '', abstractNote TEXT NOT NULL DEFAULT '', " +
                        "deleted INTEGER NOT NULL DEFAULT 0, isTrashed INTEGER NOT NULL DEFAULT 0, " +
                        "lastReadAt INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE TABLE notes (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "title TEXT NOT NULL DEFAULT '', plainText TEXT NOT NULL DEFAULT '', " +
                        "isDeleted INTEGER NOT NULL DEFAULT 0, dateModified TEXT NOT NULL DEFAULT '')"
                )
                statement.executeUpdate(
                    "CREATE TABLE item_tags (itemKey TEXT NOT NULL, tag TEXT NOT NULL)"
                )
                statement.executeUpdate(
                    "CREATE TABLE attachments (`key` TEXT NOT NULL PRIMARY KEY, " +
                        "parentItemKey TEXT, filename TEXT NOT NULL DEFAULT '', " +
                        "lastReadPage INTEGER NOT NULL DEFAULT 0)"
                )
                // A v3 item_fts with the old seven columns, as an upgraded install really has it.
                statement.executeUpdate(
                    "CREATE VIRTUAL TABLE item_fts USING FTS4(" +
                        "itemKey, title, creatorsSummary, publicationTitle, abstractNote, " +
                        "tagsText, notesText, notindexed=itemKey)"
                )
                statement.executeUpdate(
                    "INSERT INTO item_fts VALUES (" +
                        "'ITEM1', 'Old title', 'Old summary', 'Old pub', 'Old abstract', " +
                        "'oldtag', 'oldnote')"
                )

                statement.executeUpdate(
                    "INSERT INTO items (`key`, title, creatorsSummary, publicationTitle, " +
                        "abstractNote, deleted, isTrashed, lastReadAt) " +
                        "VALUES ('ITEM1', 'Deep Reading', 'Shin et al.', 'arXiv', " +
                        "'An abstract', 0, 0, 1700000000000)"
                )
                statement.executeUpdate(
                    "INSERT INTO items (`key`, title, creatorsSummary, publicationTitle, " +
                        "abstractNote, deleted, isTrashed, lastReadAt) " +
                        "VALUES ('ITEM2', 'Trashed', '', '', '', 0, 1, 0)"
                )
                statement.executeUpdate(
                    "INSERT INTO items (`key`, title, creatorsSummary, publicationTitle, " +
                        "abstractNote, deleted, isTrashed, lastReadAt) " +
                        "VALUES ('ITEM3', 'Deleted', '', '', '', 1, 0, 0)"
                )
                statement.executeUpdate(
                    "INSERT INTO notes (`key`, parentItemKey, title, plainText) " +
                        "VALUES ('NOTE1', 'ITEM1', 'Note', 'Note body')"
                )
                statement.executeUpdate("INSERT INTO item_tags (itemKey, tag) VALUES ('ITEM1', 'tagB')")
                statement.executeUpdate("INSERT INTO item_tags (itemKey, tag) VALUES ('ITEM1', 'tagA')")
                statement.executeUpdate(
                    "INSERT INTO attachments (`key`, parentItemKey, filename, lastReadPage) " +
                        "VALUES ('ATT1', 'ITEM1', 'paper.pdf', 42)"
                )
            }

            AppDatabase.MIGRATION_3_4.migrate(recordingDatabase(connection))

            // The user's existing library rows survived untouched.
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT title, lastReadAt FROM items WHERE `key` = 'ITEM1'"
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals("Deep Reading", rs.getString(1))
                    assertEquals(1_700_000_000_000L, rs.getLong(2))
                }
            }
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT filename, lastReadPage FROM attachments WHERE `key` = 'ATT1'"
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals("paper.pdf", rs.getString(1))
                    assertEquals(42, rs.getInt(2))
                }
            }

            // item_fts was recreated with the new column in the entity's order.
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA table_info(`item_fts`)").use { rs ->
                    val columns = mutableListOf<String>()
                    while (rs.next()) {
                        columns += rs.getString("name")
                    }
                    assertEquals(
                        listOf(
                            "itemKey", "title", "creatorsSummary", "creatorsText",
                            "publicationTitle", "abstractNote", "tagsText", "notesText"
                        ),
                        columns
                    )
                }
            }

            // The old index row is gone and only the active item was refilled. creatorsText starts
            // empty (SQLite cannot parse items.creatorsJson); the startup rebuild fills it later.
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT itemKey, title, creatorsSummary, creatorsText, publicationTitle, " +
                        "abstractNote, tagsText, notesText FROM item_fts"
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals("ITEM1", rs.getString(1))
                    assertEquals("Deep Reading", rs.getString(2))
                    assertEquals("Shin et al.", rs.getString(3))
                    assertEquals("", rs.getString(4))
                    assertEquals("arXiv", rs.getString(5))
                    assertEquals("An abstract", rs.getString(6))
                    assertEquals("tagA tagB", rs.getString(7))
                    assertEquals("Note Note body", rs.getString(8))
                    assertTrue("trashed/deleted items must not be indexed", !rs.next())
                }
            }

            // The new table has exactly the entity's shape: required item key, two nullable
            // attachment keys, and the item key as primary key.
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA table_info(`bilingual_pairs`)").use { rs ->
                    val columns = mutableListOf<Triple<String, Boolean, Int>>()
                    while (rs.next()) {
                        columns += Triple(rs.getString("name"), rs.getInt("notnull") == 1, rs.getInt("pk"))
                    }
                    assertEquals(
                        listOf(
                            Triple("itemKey", true, 1),
                            Triple("originalAttachmentKey", false, 0),
                            Triple("bilingualAttachmentKey", false, 0)
                        ),
                        columns
                    )
                }
            }

            // Every side may be missing, and a complete row round-trips.
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO bilingual_pairs (`itemKey`, `originalAttachmentKey`, `bilingualAttachmentKey`) " +
                        "VALUES ('ITEM1', 'ATT1', NULL)"
                )
                statement.executeUpdate(
                    "INSERT INTO bilingual_pairs (`itemKey`, `originalAttachmentKey`, `bilingualAttachmentKey`) " +
                        "VALUES ('ITEM2', NULL, 'ATT2')"
                )
                statement.executeUpdate(
                    "INSERT INTO bilingual_pairs (`itemKey`, `originalAttachmentKey`, `bilingualAttachmentKey`) " +
                        "VALUES ('ITEM3', 'ATT1', 'ATT2')"
                )
            }
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT COUNT(*) FROM bilingual_pairs " +
                        "WHERE (`itemKey` = 'ITEM1' AND `bilingualAttachmentKey` IS NULL) " +
                        "OR (`itemKey` = 'ITEM2' AND `originalAttachmentKey` IS NULL) " +
                        "OR (`itemKey` = 'ITEM3' AND `originalAttachmentKey` = 'ATT1' " +
                        "AND `bilingualAttachmentKey` = 'ATT2')"
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(3, rs.getInt(1))
                }
            }
        }
    }

    @Test
    fun migration3To4_canRerunWithoutLosingThePairTableOrDuplicatingFtsRows() {
        withDatabase { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT NOT NULL DEFAULT '', creatorsSummary TEXT NOT NULL DEFAULT '', " +
                        "publicationTitle TEXT NOT NULL DEFAULT '', abstractNote TEXT NOT NULL DEFAULT '', " +
                        "deleted INTEGER NOT NULL DEFAULT 0, isTrashed INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE TABLE notes (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "title TEXT NOT NULL DEFAULT '', plainText TEXT NOT NULL DEFAULT '', " +
                        "isDeleted INTEGER NOT NULL DEFAULT 0, dateModified TEXT NOT NULL DEFAULT '')"
                )
                statement.executeUpdate("CREATE TABLE item_tags (itemKey TEXT NOT NULL, tag TEXT NOT NULL)")
                statement.executeUpdate(
                    "INSERT INTO items (`key`, title) VALUES ('ITEM1', 'Deep Reading')"
                )
            }

            AppDatabase.MIGRATION_3_4.migrate(recordingDatabase(connection))
            connection.createStatement().use { statement ->
                statement.executeUpdate("INSERT INTO bilingual_pairs (`itemKey`) VALUES ('ITEM1')")
            }

            // `CREATE TABLE IF NOT EXISTS` must not fail or wipe an already-stored choice, and the
            // derived FTS table must be refilled once rather than accumulating rows.
            AppDatabase.MIGRATION_3_4.migrate(recordingDatabase(connection))

            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT COUNT(*) FROM bilingual_pairs WHERE `itemKey` = 'ITEM1'"
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                }
                statement.executeQuery(
                    "SELECT COUNT(*), MAX(creatorsText) FROM item_fts WHERE itemKey = 'ITEM1'"
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                    assertEquals("", rs.getString(2))
                }
            }
        }
    }

    private fun withDatabase(block: (Connection) -> Unit) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use(block)
    }

    /** Minimal SupportSQLiteDatabase adapter: MIGRATION_3_4 only calls execSQL. */
    private fun recordingDatabase(connection: Connection): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            when {
                method.name == "execSQL" && args != null && args.isNotEmpty() -> {
                    connection.createStatement().use { it.execute(args[0] as String) }
                    null
                }
                method.returnType == java.lang.Boolean.TYPE -> false
                method.returnType == java.lang.Integer.TYPE -> 0
                method.returnType == java.lang.Long.TYPE -> 0L
                else -> null
            }
        } as SupportSQLiteDatabase
}
