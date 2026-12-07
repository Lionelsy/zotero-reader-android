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
 * as the closest executable substitute; it catches SQL syntax errors and a table definition that
 * would not accept the entity's nullable columns / primary key.
 *
 * The migration must only add `bilingual_pairs`; the rows the user already had (items,
 * attachments) must still be readable afterwards.
 */
class Migration3To4ExecutionTest {

    @Test
    fun migration3To4_addsThePairTableAndLeavesExistingRowsReadable() {
        withDatabase { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT NOT NULL DEFAULT '', lastReadAt INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE TABLE attachments (`key` TEXT NOT NULL PRIMARY KEY, " +
                        "parentItemKey TEXT, filename TEXT NOT NULL DEFAULT '', " +
                        "lastReadPage INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "INSERT INTO items (`key`, title, lastReadAt) " +
                        "VALUES ('ITEM1', 'Deep Reading', 1700000000000)"
                )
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
    fun migration3To4_isIdempotentWhenTheTableAlreadyExists() {
        withDatabase { connection ->
            AppDatabase.MIGRATION_3_4.migrate(recordingDatabase(connection))
            connection.createStatement().use { statement ->
                statement.executeUpdate("INSERT INTO bilingual_pairs (`itemKey`) VALUES ('ITEM1')")
            }

            // `CREATE TABLE IF NOT EXISTS` must not fail or wipe an already-stored choice if the
            // migration runs again on a database that was created at v4.
            AppDatabase.MIGRATION_3_4.migrate(recordingDatabase(connection))

            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT COUNT(*) FROM bilingual_pairs WHERE `itemKey` = 'ITEM1'"
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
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
