package io.github.lionelsy.zoteroreader.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes MIGRATION_2_3 against a real SQLite engine instead of only recording `execSQL`
 * strings. The plain JVM test classpath has no Robolectric/Android SQLite, so sqlite-jdbc is
 * used as the closest executable substitute; it catches SQL syntax and FTS4 backfill errors.
 */
class Migration2To3ExecutionTest {

    @Test
    fun migration2To3_executesAndBackfillsNotesTextWithoutLeadingSpaceDrift() {
        withDatabase { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE items (" +
                        "`key` TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL DEFAULT '', " +
                        "creatorsSummary TEXT NOT NULL DEFAULT '', " +
                        "publicationTitle TEXT NOT NULL DEFAULT '', " +
                        "abstractNote TEXT NOT NULL DEFAULT '', " +
                        "deleted INTEGER NOT NULL DEFAULT 0, isTrashed INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE TABLE notes (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "title TEXT NOT NULL DEFAULT '', plainText TEXT NOT NULL DEFAULT '', " +
                        "isDeleted INTEGER NOT NULL DEFAULT 0, dateModified TEXT NOT NULL DEFAULT '')"
                )
                statement.executeUpdate(
                    "CREATE TABLE attachments (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "isDeleted INTEGER NOT NULL DEFAULT 0, isBilingualDual INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE TABLE item_tags (itemKey TEXT NOT NULL, tag TEXT NOT NULL)"
                )
                statement.executeUpdate(
                    "INSERT INTO items (`key`, title, creatorsSummary, publicationTitle, abstractNote) " +
                        "VALUES ('ITEM1', 'Title', 'Creator', 'Pub', 'Abstract')"
                )
                statement.executeUpdate(
                    "INSERT INTO notes (`key`, parentItemKey, title, plainText) " +
                        "VALUES ('NOTE1', 'ITEM1', 'Title', ' leading text')"
                )
                statement.executeUpdate("INSERT INTO item_tags (itemKey, tag) VALUES ('ITEM1', 'tagA')")
            }

            AppDatabase.MIGRATION_2_3.migrate(recordingDatabase(connection))

            // Kotlin's buildBoundedFtsNotesText trims each "title plainText" segment as a whole;
            // it keeps the interior space between title and a plainText that itself starts with
            // a space. The migration must produce the same prefix.
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT notesText FROM item_fts WHERE itemKey = 'ITEM1'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("Title  leading text", rs.getString(1))
                }
            }
        }
    }

    @Test
    fun migration2To3_capsNotesTextByUnicodeCodePointsWithoutSplittingEmoji() {
        withDatabase { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL DEFAULT '', " +
                        "creatorsSummary TEXT NOT NULL DEFAULT '', " +
                        "publicationTitle TEXT NOT NULL DEFAULT '', " +
                        "abstractNote TEXT NOT NULL DEFAULT '', " +
                        "deleted INTEGER NOT NULL DEFAULT 0, isTrashed INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE TABLE notes (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "title TEXT NOT NULL DEFAULT '', plainText TEXT NOT NULL DEFAULT '', " +
                        "isDeleted INTEGER NOT NULL DEFAULT 0, dateModified TEXT NOT NULL DEFAULT '')"
                )
                statement.executeUpdate(
                    "CREATE TABLE attachments (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "isDeleted INTEGER NOT NULL DEFAULT 0, isBilingualDual INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate("CREATE TABLE item_tags (itemKey TEXT NOT NULL, tag TEXT NOT NULL)")
                statement.executeUpdate(
                    "INSERT INTO items (`key`, title, creatorsSummary, publicationTitle, abstractNote) " +
                        "VALUES ('ITEM2', '', '', '', '')"
                )
            }
            val hugePlainText = "A".repeat(31_999) + "\uD83D\uDE00" + "TAIL"
            connection.prepareStatement(
                "INSERT INTO notes (`key`, parentItemKey, title, plainText) VALUES (?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, "NOTE2")
                statement.setString(2, "ITEM2")
                statement.setString(3, "")
                statement.setString(4, hugePlainText)
                statement.executeUpdate()
            }

            AppDatabase.MIGRATION_2_3.migrate(recordingDatabase(connection))

            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT notesText FROM item_fts WHERE itemKey = 'ITEM2'").use { rs ->
                    assertTrue(rs.next())
                    val notesText = rs.getString(1)
                    assertEquals(32_000, notesText.codePointCount(0, notesText.length))
                    assertTrue("SQLite SUBSTR must not split the surrogate pair", notesText.endsWith("\uD83D\uDE00"))
                }
            }
        }
    }

    private fun withDatabase(block: (Connection) -> Unit) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use(block)
    }

    /** Minimal SupportSQLiteDatabase adapter: MIGRATION_2_3 only calls execSQL. */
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
