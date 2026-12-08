package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes the production item-list FTS statement (`LibraryDao.ITEM_LIST_FTS_SEARCH_SQL`, the exact
 * string behind `searchItemListRowsFts`) against a real SQLite FTS4 engine via sqlite-jdbc.
 *
 * The point of `creatorsText` is that a search can hit a second or third author, whom
 * `creatorsSummary` has already cut off. The index content here is built with the production
 * [CreatorNames.buildFtsText], and the MATCH expression with
 * [LibraryQueryHelpers.buildFtsMatchQuery], so the test covers the three pieces that have to agree.
 */
class ItemListFtsSearchSqlTest {

    @Test
    fun aMatchOnALaterAuthorInCreatorsTextReturnsTheItemWithItsCreatorsJson() {
        withDatabase { connection ->
            val creators = threeAuthors()
            insertItem(connection, "ITEM_THREE", creators, dateModified = "2024-01-01")
            insertFts(connection, "ITEM_THREE", creators, title = "A paper")

            val rows = search(connection, "Jaehoon")

            assertEquals(1, rows.size)
            val row = rows.single()
            assertEquals("ITEM_THREE", row.item.key)
            assertEquals("A paper", row.item.title)
            assertEquals(
                "the projection keeps creatorsJson so the hidden-author label can name the hit",
                creators,
                row.creatorsJson
            )
        }
    }

    @Test
    fun everyTokenMustMatch_andDeletedOrTrashedItemsAreLeftOut() {
        withDatabase { connection ->
            val creators = threeAuthors()
            insertItem(connection, "ITEM_VISIBLE", creators, dateModified = "2024-01-01")
            insertItem(connection, "ITEM_DELETED", creators, dateModified = "2024-02-01", deleted = 1)
            insertItem(connection, "ITEM_TRASHED", creators, dateModified = "2024-03-01", isTrashed = 1)
            listOf("ITEM_VISIBLE", "ITEM_DELETED", "ITEM_TRASHED").forEach { key ->
                insertFts(connection, key, creators, title = "A paper")
            }

            // FTS4 requires every word of the MATCH by default; "Seungwoo" alone is not enough.
            assertEquals(listOf("ITEM_VISIBLE"), search(connection, "Seungwoo").map { it.item.key })
            assertEquals(listOf("ITEM_VISIBLE"), search(connection, "Seungwoo Jaehoon").map { it.item.key })
            assertEquals(emptyList<String>(), search(connection, "Seungwoo Nobody").map { it.item.key })

            // The newest matching row comes first, as the list query orders them.
            insertItem(connection, "ITEM_NEWER", creators, dateModified = "2024-04-01")
            insertFts(connection, "ITEM_NEWER", creators, title = "Another paper")
            assertEquals(
                listOf("ITEM_NEWER", "ITEM_VISIBLE"),
                search(connection, "Jaehoon").map { it.item.key }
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
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, itemType TEXT NOT NULL DEFAULT '', " +
                        "title TEXT NOT NULL DEFAULT '', creatorsJson TEXT NOT NULL DEFAULT '[]', " +
                        "creatorsSummary TEXT NOT NULL DEFAULT '', date TEXT NOT NULL DEFAULT '', " +
                        "year TEXT NOT NULL DEFAULT '', publicationTitle TEXT NOT NULL DEFAULT '', " +
                        "dateAdded TEXT NOT NULL DEFAULT '', dateModified TEXT NOT NULL DEFAULT '', " +
                        "isRead INTEGER NOT NULL DEFAULT 0, lastReadAt INTEGER NOT NULL DEFAULT 0, " +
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
            }
            block(connection)
        }
    }

    private fun insertItem(
        connection: Connection,
        key: String,
        creatorsJson: String,
        dateModified: String,
        deleted: Int = 0,
        isTrashed: Int = 0
    ) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, itemType, title, creatorsJson, creatorsSummary, dateModified, " +
                "deleted, isTrashed) VALUES (?, 'journalArticle', 'A paper', ?, 'Shin et al.', ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, creatorsJson)
            statement.setString(3, dateModified)
            statement.setInt(4, deleted)
            statement.setInt(5, isTrashed)
            statement.executeUpdate()
        }
    }

    private fun insertFts(
        connection: Connection,
        key: String,
        creatorsJson: String,
        title: String
    ) {
        connection.prepareStatement(
            "INSERT INTO item_fts (`itemKey`, `title`, `creatorsSummary`, `creatorsText`, " +
                "`publicationTitle`, `abstractNote`, `tagsText`, `notesText`) " +
                "VALUES (?, ?, 'Shin et al.', ?, '', '', '', '')"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, title)
            statement.setString(3, CreatorNames.buildFtsText(creatorsJson))
            statement.executeUpdate()
        }
    }

    private fun search(connection: Connection, rawQuery: String): List<ItemSearchListRow> {
        val ftsQuery = LibraryQueryHelpers.buildFtsMatchQuery(rawQuery)
        val sql = LibraryDao.ITEM_LIST_FTS_SEARCH_SQL.replace(":ftsQuery", "?")
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, ftsQuery)
            statement.executeQuery().use { rs ->
                val rows = ArrayList<ItemSearchListRow>()
                while (rs.next()) {
                    rows.add(
                        ItemSearchListRow(
                            item = ItemListRow(
                                key = rs.getString("key"),
                                itemType = rs.getString("itemType"),
                                title = rs.getString("title"),
                                creatorsSummary = rs.getString("creatorsSummary"),
                                date = rs.getString("date"),
                                year = rs.getString("year"),
                                publicationTitle = rs.getString("publicationTitle"),
                                dateAdded = rs.getString("dateAdded"),
                                dateModified = rs.getString("dateModified"),
                                isRead = rs.getInt("isRead") != 0,
                                lastReadAt = rs.getLong("lastReadAt"),
                                hasPdfAttachment = rs.getInt("hasPdfAttachment") != 0,
                                hasBilingualDualPdf = rs.getInt("hasBilingualDualPdf") != 0,
                                hasCachedPdf = rs.getInt("hasCachedPdf") != 0
                            ),
                            creatorsJson = rs.getString("creatorsJson")
                        )
                    )
                }
                return rows
            }
        }
    }

    private fun threeAuthors(): String = """
        [
          {"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"},
          {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"},
          {"creatorType": "author", "firstName": "Jaehoon", "lastName": "Lee"}
        ]
    """.trimIndent()
}
