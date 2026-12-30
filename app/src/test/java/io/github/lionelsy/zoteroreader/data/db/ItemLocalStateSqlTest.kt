package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes the production narrow local-state projection statement
 * [LibraryDao.ITEM_LOCAL_STATES_BY_KEYS_SQL] against a real SQLite engine (sqlite-jdbc,
 * `items` table created from the database schema version 5). Even when a stored row carries
 * multi-megabyte title, abstract, extra and creators JSON columns, the statement must
 * return exactly the six narrow columns with their exact values, omit missing keys, and
 * accept a 500-key bind list.
 */
class ItemLocalStateSqlTest {

    @Test
    fun itemLocalStatesSql_readsOnlySixNarrowColumns() {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(ITEMS_TABLE_SQL)
            }
            insertItemRow(
                connection = connection,
                key = "LEGACY_BIG",
                title = "T".repeat(2_500_000),
                abstractNote = "A".repeat(2_500_000),
                extra = "E".repeat(2_500_000),
                creatorsJson = "J".repeat(2_500_000),
                isRead = 1,
                lastReadAt = 777L,
                hasPdfAttachment = 1,
                hasBilingualDualPdf = 0,
                hasCachedPdf = 1
            )
            insertItemRow(
                connection = connection,
                key = "NORMAL0001",
                title = "Normal paper",
                abstractNote = "Normal abstract",
                extra = "",
                creatorsJson = "[{\"firstName\":\"Ada\",\"lastName\":\"Lovelace\"}]",
                isRead = 0,
                lastReadAt = 42L,
                hasPdfAttachment = 0,
                hasBilingualDualPdf = 1,
                hasCachedPdf = 0
            )

            val rows = queryNarrowRows(connection, listOf("LEGACY_BIG", "NORMAL0001", "MISSING_KEY"))
            assertEquals(2, rows.size)
            assertEquals(setOf("LEGACY_BIG", "NORMAL0001"), rows.map { it.key }.toSet())

            val legacy = rows.first { it.key == "LEGACY_BIG" }
            assertEquals(1, legacy.isRead)
            assertEquals(777L, legacy.lastReadAt)
            assertEquals(1, legacy.hasPdfAttachment)
            assertEquals(0, legacy.hasBilingualDualPdf)
            assertEquals(1, legacy.hasCachedPdf)

            val normal = rows.first { it.key == "NORMAL0001" }
            assertEquals(0, normal.isRead)
            assertEquals(42L, normal.lastReadAt)
            assertEquals(0, normal.hasPdfAttachment)
            assertEquals(1, normal.hasBilingualDualPdf)
            assertEquals(0, normal.hasCachedPdf)

            val manyKeys = (0 until 500).map { index ->
                if (index == 250) "NORMAL0001" else "PAD" + index.toString().padStart(4, '0')
            }
            val manyRows = queryNarrowRows(connection, manyKeys)
            assertEquals(1, manyRows.size)
            assertEquals("NORMAL0001", manyRows.single().key)
            assertEquals(42L, manyRows.single().lastReadAt)
            assertEquals(1, manyRows.single().hasBilingualDualPdf)
        }
    }

    private fun queryNarrowRows(connection: Connection, keys: List<String>): List<NarrowRow> {
        val placeholders = keys.joinToString(", ") { "?" }
        val sql = LibraryDao.ITEM_LOCAL_STATES_BY_KEYS_SQL.replace(":keys", placeholders)
        connection.prepareStatement(sql).use { statement ->
            keys.forEachIndexed { index, key -> statement.setString(index + 1, key) }
            statement.executeQuery().use { cursor ->
                val metaData = cursor.metaData
                assertEquals(6, metaData.columnCount)
                val columnNames = (1..metaData.columnCount).map { metaData.getColumnName(it) }
                assertEquals(EXPECTED_COLUMNS, columnNames)
                val rows = ArrayList<NarrowRow>()
                while (cursor.next()) {
                    rows.add(
                        NarrowRow(
                            key = cursor.getString("key"),
                            isRead = cursor.getInt("isRead"),
                            lastReadAt = cursor.getLong("lastReadAt"),
                            hasPdfAttachment = cursor.getInt("hasPdfAttachment"),
                            hasBilingualDualPdf = cursor.getInt("hasBilingualDualPdf"),
                            hasCachedPdf = cursor.getInt("hasCachedPdf")
                        )
                    )
                }
                return rows
            }
        }
    }

    private fun insertItemRow(
        connection: Connection,
        key: String,
        title: String,
        abstractNote: String,
        extra: String,
        creatorsJson: String,
        isRead: Int,
        lastReadAt: Long,
        hasPdfAttachment: Int,
        hasBilingualDualPdf: Int,
        hasCachedPdf: Int
    ) {
        connection.prepareStatement(
            "INSERT INTO `items` (`key`, itemType, title, creatorsJson, creatorsSummary, date, year, " +
                "publicationTitle, doi, url, abstractNote, extra, citationKey, volume, issue, pages, " +
                "publisher, dateAdded, dateModified, version, deleted, isTrashed, isRead, lastReadAt, " +
                "hasPdfAttachment, hasBilingualDualPdf, hasCachedPdf) " +
                "VALUES (?, 'journalArticle', ?, ?, '', '', '', '', '', '', ?, ?, '', '', '', '', '', '', '', " +
                "1, 0, 0, ?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, title)
            statement.setString(3, creatorsJson)
            statement.setString(4, abstractNote)
            statement.setString(5, extra)
            statement.setInt(6, isRead)
            statement.setLong(7, lastReadAt)
            statement.setInt(8, hasPdfAttachment)
            statement.setInt(9, hasBilingualDualPdf)
            statement.setInt(10, hasCachedPdf)
            statement.executeUpdate()
        }
    }

    private data class NarrowRow(
        val key: String,
        val isRead: Int,
        val lastReadAt: Long,
        val hasPdfAttachment: Int,
        val hasBilingualDualPdf: Int,
        val hasCachedPdf: Int
    )

    private companion object {
        val EXPECTED_COLUMNS = listOf(
            "key",
            "isRead",
            "lastReadAt",
            "hasPdfAttachment",
            "hasBilingualDualPdf",
            "hasCachedPdf"
        )

        const val ITEMS_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS `items` (`key` TEXT NOT NULL, `itemType` TEXT NOT NULL, `title` TEXT NOT NULL, `creatorsJson` TEXT NOT NULL, `creatorsSummary` TEXT NOT NULL, `date` TEXT NOT NULL, `year` TEXT NOT NULL, `publicationTitle` TEXT NOT NULL, `doi` TEXT NOT NULL, `url` TEXT NOT NULL, `abstractNote` TEXT NOT NULL, `extra` TEXT NOT NULL, `citationKey` TEXT NOT NULL, `volume` TEXT NOT NULL, `issue` TEXT NOT NULL, `pages` TEXT NOT NULL, `publisher` TEXT NOT NULL, `dateAdded` TEXT NOT NULL, `dateModified` TEXT NOT NULL, `version` INTEGER NOT NULL, `deleted` INTEGER NOT NULL, `isTrashed` INTEGER NOT NULL, `isRead` INTEGER NOT NULL, `lastReadAt` INTEGER NOT NULL, `hasPdfAttachment` INTEGER NOT NULL, `hasBilingualDualPdf` INTEGER NOT NULL, `hasCachedPdf` INTEGER NOT NULL, PRIMARY KEY(`key`))"
    }
}
