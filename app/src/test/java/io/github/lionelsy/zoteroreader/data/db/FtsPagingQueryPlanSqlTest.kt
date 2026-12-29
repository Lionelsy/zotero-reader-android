package io.github.lionelsy.zoteroreader.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement

/**
 * Real SQLite query-plan test for the two FTS keyset paging statements, built only from symbols
 * that already exist before the v5 schema change: the committed v4 schema JSON, the registered
 * migrations in AppDatabase.ALL_MIGRATIONS, and the SQL constants in LibraryDao.
 *
 * The baseline registers no migration from v4 onward and has no `(deleted, isTrashed, key)` index,
 * so the test compiles and fails at run time: the registered chain does not reach v5 and the
 * plans fall back to a temporary B-tree. Once the v4 -> v5 migration registers the composite
 * index, both paging queries are served by `index_items_deleted_isTrashed_key` in key order.
 */
class FtsPagingQueryPlanSqlTest {

    @Test
    fun registeredMigrationsFromV4CreateTheItemsPagingIndexWithOrderedColumns() {
        withV4Database { connection ->
            val keys = seedPagingRows(connection, ACTIVE_ROWS)
            val before = dumpTable(connection, "items")
            val indicesBefore = indexNames(connection)
            assertTrue(indicesBefore.containsAll(V4_ITEMS_INDICES))
            assertFalse(indicesBefore.contains(NEW_INDEX))

            applyRegisteredMigrationsFromV4(connection)

            assertEquals(
                "ALL_MIGRATIONS must register exactly the v4 -> v5 migration",
                listOf(4 to 5),
                registeredMigrationsFromV4().map { it.startVersion to it.endVersion }
            )
            assertPagingIndexShape(connection)
            assertTrue(indexNames(connection).containsAll(V4_ITEMS_INDICES))
            assertEquals(before, dumpTable(connection, "items"))
            assertEquals((ACTIVE_ROWS + 2L * BLOCKED_ROWS), before.size.toLong())
            assertEquals(
                ACTIVE_ROWS.toLong(),
                count(connection, "SELECT COUNT(*) FROM items WHERE deleted = 0 AND isTrashed = 0")
            )
            assertEquals(
                2L * BLOCKED_ROWS,
                count(connection, "SELECT COUNT(*) FROM items WHERE deleted = 1 OR isTrashed = 1")
            )
            assertEquals(ACTIVE_ROWS, keys.active.size)
            assertEquals(BLOCKED_ROWS, keys.deleted.size)
            assertEquals(BLOCKED_ROWS, keys.trashed.size)
        }
    }

    @Test
    fun firstAndAfterKeyFtsPagingQueriesUseThePagingIndexWithoutTemporaryBTree() {
        withV4Database { connection ->
            val keys = seedPagingRows(connection, ACTIVE_ROWS)
            applyRegisteredMigrationsFromV4(connection)
            assertPagingIndexShape(connection)

            val expectedOrder = keys.active.sortedWith(Utf8BinaryOrder)
            val first = firstPageSql(PAGE_SIZE)
            assertUsesPagingIndexWithoutTempBTree(explainQueryPlan(connection, first), "FIRST page")
            assertEquals(expectedOrder.take(PAGE_SIZE), queryKeys(connection, first))

            val anchor = expectedOrder[PAGE_SIZE - 1]
            val after = afterKeyPageSql(anchor, PAGE_SIZE)
            assertUsesPagingIndexWithoutTempBTree(explainQueryPlan(connection, after), "AFTER_KEY page")
            assertEquals(expectedOrder.drop(PAGE_SIZE).take(PAGE_SIZE), queryKeys(connection, after))

            val walked = walkAllPages(connection)
            assertEquals(expectedOrder, walked)
            assertTrue(
                "deleted/trashed rows must never appear in a paging walk",
                (walked.toSet() intersect (keys.deleted + keys.trashed).toSet()).isEmpty()
            )
        }
    }

    private fun withV4Database(block: (Connection) -> Unit) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            createSchema(connection)
            block(connection)
        }
    }

    private fun createSchema(connection: Connection) {
        val file = sequenceOf(
            File("schemas/$SCHEMA_DIR/4.json"),
            File("app/schemas/$SCHEMA_DIR/4.json")
        ).firstOrNull { it.isFile }
        assertNotNull("4.json must be visible from the unit-test working directory", file)
        val database = Json.parseToJsonElement(file!!.readText()).jsonObject.getValue("database").jsonObject
        connection.createStatement().use { statement ->
            for (element in database.getValue("entities").jsonArray) {
                val entity = element.jsonObject
                val tableName = entity.getValue("tableName").jsonPrimitive.content
                statement.executeUpdate(
                    entity.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", tableName)
                )
                val indices = entity["indices"]
                if (indices is JsonArray) {
                    for (indexElement in indices) {
                        val index = indexElement.jsonObject
                        statement.executeUpdate(
                            index.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", tableName)
                        )
                    }
                }
            }
            for (query in database.getValue("setupQueries").jsonArray) {
                statement.executeUpdate(query.jsonPrimitive.content)
            }
        }
    }

    private fun registeredMigrationsFromV4() =
        AppDatabase.ALL_MIGRATIONS.filter { it.startVersion >= 4 }.sortedBy { it.startVersion }

    private fun applyRegisteredMigrationsFromV4(connection: Connection) {
        val recorder = RecordingSupportDatabase(connection)
        val nextVersion = registeredMigrationsFromV4().fold(4) { version, migration ->
            assertEquals("migrations from v4 must form an unbroken chain", version, migration.startVersion)
            migration.migrate(recorder.database)
            migration.endVersion
        }
        assertEquals("registered migrations from v4 must reach schema version 5", 5, nextVersion)
    }

    private fun seedPagingRows(connection: Connection, activeCount: Int): PagingKeys {
        val active = (0 until activeCount).map { index ->
            when (index % 5) {
                0 -> "Page-%04d-%s".format(index, "\u03A9")
                1 -> "page_%04d".format(index)
                else -> "PAGE-%04d".format(index)
            }
        }
        val deleted = (0 until BLOCKED_ROWS).map { "deleted_%04d".format(it) }
        val trashed = (0 until BLOCKED_ROWS).map { "trashed_%04d".format(it) }
        connection.autoCommit = false
        try {
            for (key in active.shuffled(java.util.Random(42))) insertItem(connection, key, deleted = false, isTrashed = false)
            for (key in deleted) insertItem(connection, key, deleted = true, isTrashed = false)
            for (key in trashed) insertItem(connection, key, deleted = false, isTrashed = true)
            connection.commit()
        } finally {
            connection.autoCommit = true
        }
        return PagingKeys(active, deleted, trashed)
    }

    private fun insertItem(connection: Connection, key: String, deleted: Boolean, isTrashed: Boolean) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, itemType, title, creatorsJson, creatorsSummary, `date`, year, " +
                "publicationTitle, doi, url, abstractNote, extra, citationKey, volume, issue, pages, " +
                "publisher, dateAdded, dateModified, version, deleted, isTrashed, isRead, lastReadAt, " +
                "hasPdfAttachment, hasBilingualDualPdf, hasCachedPdf) VALUES (?, 'journalArticle', ?, " +
                "'[]', '', '', '', '', '', '', '', '', '', '', '', '', '', '2024-01-01T00:00:00Z', " +
                "'2024-01-01T00:00:00Z', 1, ?, ?, 0, 0, 0, 0, 0)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, "Title $key")
            statement.setInt(3, if (deleted) 1 else 0)
            statement.setInt(4, if (isTrashed) 1 else 0)
            statement.executeUpdate()
        }
    }

    private fun indexNames(connection: Connection): Set<String> =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'items'")
                .use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        }

    private fun assertPagingIndexShape(connection: Connection) {
        assertEquals(
            "exactly one explicit index named $NEW_INDEX must exist on items",
            1L,
            count(
                connection,
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND tbl_name = 'items' AND name = ?",
                NEW_INDEX
            )
        )
        val columns = mutableListOf<String>()
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA index_info(`$NEW_INDEX`)").use { rs ->
                while (rs.next()) columns += rs.getString("name")
            }
        }
        assertEquals(listOf("deleted", "isTrashed", "key"), columns)
        var seen = false
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA index_list(`items`)").use { rs ->
                while (rs.next()) {
                    if (rs.getString("name") == NEW_INDEX) {
                        seen = true
                        assertEquals("$NEW_INDEX must not be UNIQUE", 0, rs.getInt("unique"))
                    }
                }
            }
        }
        assertTrue("PRAGMA index_list(items) must contain $NEW_INDEX", seen)
    }

    private fun count(connection: Connection, sql: String, vararg args: Any?): Long =
        connection.prepareStatement(sql).use { statement ->
            bindArgs(statement, args.toList())
            statement.executeQuery().use { rs ->
                assertTrue("Query returned no rows: $sql", rs.next())
                rs.getLong(1)
            }
        }

    private fun dumpTable(connection: Connection, table: String): List<List<String?>> {
        val columns = mutableListOf<String>()
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(`$table`)").use { rs ->
                while (rs.next()) columns += rs.getString("name")
            }
        }
        val rows = mutableListOf<List<String?>>()
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT ${columns.joinToString(", ") { "`$it`" }} FROM `$table` ORDER BY rowid"
            ).use { rs ->
                while (rs.next()) rows += columns.indices.map { index -> rs.getString(index + 1) }
            }
        }
        return rows
    }

    private fun firstPageSql(limit: Int): Pair<String, List<Any>> {
        val sql = LibraryDao.ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL.replace(":limit", "?")
        assertFalse("FIRST page SQL must bind :limit", sql.contains(":limit"))
        return sql to listOf(limit)
    }

    private fun afterKeyPageSql(afterKey: String, limit: Int): Pair<String, List<Any>> {
        val sql = LibraryDao.ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL
            .replace(":afterKey", "?")
            .replace(":limit", "?")
        assertFalse("AFTER_KEY SQL must bind :afterKey", sql.contains(":afterKey"))
        assertFalse("AFTER_KEY SQL must bind :limit", sql.contains(":limit"))
        return sql to listOf(afterKey, limit)
    }

    private fun explainQueryPlan(connection: Connection, statement: Pair<String, List<Any>>): List<String> =
        connection.prepareStatement("EXPLAIN QUERY PLAN ${statement.first}").use { prepared ->
            bindArgs(prepared, statement.second)
            prepared.executeQuery().use { rs ->
                val detailColumn = rs.metaData.columnCount
                buildList { while (rs.next()) add(rs.getString(detailColumn)) }
            }
        }

    private fun assertUsesPagingIndexWithoutTempBTree(details: List<String>, label: String) {
        val plan = details.joinToString("\n")
        assertTrue(
            "$label must use SEARCH items USING INDEX $NEW_INDEX, plan was:\n$plan",
            plan.contains("SEARCH items USING INDEX $NEW_INDEX")
        )
        assertFalse(
            "$label must not sort in a temporary B-tree, plan was:\n$plan",
            plan.uppercase().contains("USE TEMP B-TREE FOR ORDER BY")
        )
    }

    private fun queryKeys(connection: Connection, statement: Pair<String, List<Any>>): List<String> =
        connection.prepareStatement(statement.first).use { prepared ->
            bindArgs(prepared, statement.second)
            prepared.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }

    private fun walkAllPages(connection: Connection): List<String> {
        val walked = mutableListOf<String>()
        var cursor: String? = null
        var pages = 0
        while (true) {
            val statement = if (cursor == null) firstPageSql(PAGE_SIZE) else afterKeyPageSql(cursor, PAGE_SIZE)
            val page = queryKeys(connection, statement)
            assertTrue("page must not exceed $PAGE_SIZE rows", page.size <= PAGE_SIZE)
            walked += page
            pages++
            assertTrue("keyset walk did not terminate after $pages pages", pages <= MAX_PAGES)
            if (page.size < PAGE_SIZE) break
            cursor = page.last()
        }
        return walked
    }

    private fun bindArgs(statement: PreparedStatement, args: List<Any?>) {
        args.forEachIndexed { index, value ->
            when (value) {
                null -> statement.setNull(index + 1, java.sql.Types.NULL)
                is Int -> statement.setInt(index + 1, value)
                is Long -> statement.setLong(index + 1, value)
                is String -> statement.setString(index + 1, value)
                else -> throw AssertionError("Unsupported bind type: ${value::class}")
            }
        }
    }

    private class RecordingSupportDatabase(private val connection: Connection) {
        val database: SupportSQLiteDatabase = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                connection.createStatement().use { it.execute(args[0] as String) }
                null
            } else {
                when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            }
        } as SupportSQLiteDatabase
    }

    private data class PagingKeys(val active: List<String>, val deleted: List<String>, val trashed: List<String>)

    private object Utf8BinaryOrder : Comparator<String> {
        override fun compare(a: String, b: String): Int =
            java.util.Arrays.compareUnsigned(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    private companion object {
        const val SCHEMA_DIR = "io.github.lionelsy.zoteroreader.data.db.AppDatabase"
        const val NEW_INDEX = "index_items_deleted_isTrashed_key"
        const val ACTIVE_ROWS = 240
        const val BLOCKED_ROWS = 20
        const val PAGE_SIZE = 100
        const val MAX_PAGES = ACTIVE_ROWS / PAGE_SIZE + 2
        val V4_ITEMS_INDICES = listOf(
            "index_items_dateAdded",
            "index_items_dateModified",
            "index_items_lastReadAt",
            "index_items_isRead",
            "index_items_deleted_isTrashed",
            "index_items_deleted_isTrashed_dateAdded",
            "index_items_isRead_deleted_isTrashed_dateAdded"
        )
    }
}
