package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes the production membership statement
 * (`LibraryDao.ACTIVE_COLLECTION_ITEM_MEMBERSHIPS_SQL`, the exact string behind
 * `observeActiveCollectionItemMemberships`) against a real SQLite engine via sqlite-jdbc.
 *
 * The sidebar tree counts the union of these pairs, so a row for a deleted/trashed item or a
 * duplicate pair would inflate a badge. The fixture table deliberately has no unique constraint:
 * that is the only way to inject the duplicate pair and prove `DISTINCT` still collapses it.
 */
class CollectionItemMembershipSqlTest {

    @Test
    fun returnsOnlyLivePairsAndCollapsesDuplicates() {
        withDatabase { connection ->
            insertItem(connection, "LIVE1")
            insertItem(connection, "LIVE2")
            insertItem(connection, "DELETED", deleted = 1)
            insertItem(connection, "TRASHED", isTrashed = 1)

            insertMembership(connection, "COLL_A", "LIVE1")
            insertMembership(connection, "COLL_A", "LIVE1") // duplicate pair
            insertMembership(connection, "COLL_A", "LIVE2")
            insertMembership(connection, "COLL_A", "DELETED")
            insertMembership(connection, "COLL_B", "TRASHED")
            insertMembership(connection, "COLL_B", "LIVE1")
            insertMembership(connection, "COLL_C", "MISSING_ITEM")

            val rows = query(connection)

            assertEquals(
                "deleted, trashed and missing items are dropped, and the shared paper stays once per collection",
                listOf(
                    CollectionItemMembership("COLL_A", "LIVE1"),
                    CollectionItemMembership("COLL_A", "LIVE2"),
                    CollectionItemMembership("COLL_B", "LIVE1")
                ),
                rows.sortedWith(compareBy({ it.collectionKey }, { it.itemKey }))
            )
        }
    }

    @Test
    fun anEmptyMembershipTableProducesNoRows() {
        withDatabase { connection ->
            insertItem(connection, "LIVE1")

            assertEquals(emptyList<CollectionItemMembership>(), query(connection))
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
                        "deleted INTEGER NOT NULL DEFAULT 0, isTrashed INTEGER NOT NULL DEFAULT 0)"
                )
                statement.executeUpdate(
                    "CREATE TABLE item_collections (collectionKey TEXT NOT NULL, itemKey TEXT NOT NULL)"
                )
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

    private fun insertMembership(connection: Connection, collectionKey: String, itemKey: String) {
        connection.prepareStatement(
            "INSERT INTO item_collections (collectionKey, itemKey) VALUES (?, ?)"
        ).use { statement ->
            statement.setString(1, collectionKey)
            statement.setString(2, itemKey)
            statement.executeUpdate()
        }
    }

    private fun query(connection: Connection): List<CollectionItemMembership> {
        connection.prepareStatement(LibraryDao.ACTIVE_COLLECTION_ITEM_MEMBERSHIPS_SQL).use { statement ->
            statement.executeQuery().use { rs ->
                val rows = ArrayList<CollectionItemMembership>()
                while (rs.next()) {
                    rows.add(
                        CollectionItemMembership(
                            collectionKey = rs.getString("collectionKey"),
                            itemKey = rs.getString("itemKey")
                        )
                    )
                }
                return rows
            }
        }
    }
}
