package io.github.lionelsy.zoteroreader.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
 * Executes [AppDatabase.MIGRATION_4_5] on a real SQLite engine, starting from the committed v4
 * schema JSON under app/schemas and checking the upgraded database against the exported v5 JSON.
 *
 * sqlite-jdbc is the closest executable substitute on the plain JVM classpath (no Robolectric or
 * Android SQLite here). Covered: the single non-destructive statement, full row fidelity across
 * all ten tables, PRAGMA integrity, idempotent reruns, index shape (name, column order, non-unique),
 * schema equivalence with 5.json, and the real query plans of both FTS keyset paging statements.
 */
class Migration4To5ExecutionTest {

    @Test
    fun migration4To5_upgradesTheCommittedV4SchemaWithoutLosingAnyRow() {
        withV4Database { connection, v4Schema ->
            seedV4Database(connection)
            val before = dumpAllTables(connection, v4Schema)

            val recorder = RecordingSupportDatabase(connection)
            registeredMigrationFromV4().migrate(recorder.database)

            assertOnlyNonDestructiveIndexStatement(recorder.executedSql)
            assertIntegrityOk(connection)
            assertItemsPagingIndexShape(connection)
            assertV4IndicesAndAutoindexRetained(connection)
            assertEquals(before, dumpAllTables(connection, v4Schema))

            assertEquals(5L, scalarLong(connection, "SELECT COUNT(*) FROM items"))
            assertEquals(3L, scalarLong(connection, "SELECT COUNT(*) FROM items WHERE deleted = 0 AND isTrashed = 0"))
            assertEquals(1L, scalarLong(connection, "SELECT COUNT(*) FROM items WHERE deleted = 1"))
            assertEquals(1L, scalarLong(connection, "SELECT COUNT(*) FROM items WHERE isTrashed = 1"))
            assertEquals(
                1L,
                scalarLong(
                    connection,
                    "SELECT COUNT(*) FROM items WHERE `key` = 'ITEM0001' AND isRead = 1 " +
                        "AND lastReadAt = 1700000000000 AND hasPdfAttachment = 1 " +
                        "AND hasBilingualDualPdf = 1 AND hasCachedPdf = 1"
                )
            )
            assertEquals(
                1L,
                scalarLong(
                    connection,
                    "SELECT COUNT(*) FROM attachments WHERE `key` = 'ATT0001' " +
                        "AND lastReadPage = 42 AND totalPages = 320 " +
                        "AND localCachePath = '/data/user/0/io.github.lionelsy.zoteroreader/files/pdf-cache/ITEM0001.pdf' " +
                        "AND remoteETag = '\"etag-abc123\"' AND cachedSizeBytes = 123456 " +
                        "AND lastOpenedAt = 1700000100000 AND isBilingualDual = 1"
                )
            )
            assertEquals(2L, scalarLong(connection, "SELECT COUNT(*) FROM attachments"))
            assertEquals(2L, scalarLong(connection, "SELECT COUNT(*) FROM notes"))
            assertEquals(2L, scalarLong(connection, "SELECT COUNT(*) FROM annotations"))
            assertEquals(3L, scalarLong(connection, "SELECT COUNT(*) FROM item_tags"))
            assertEquals(2L, scalarLong(connection, "SELECT COUNT(*) FROM collections"))
            assertEquals(2L, scalarLong(connection, "SELECT COUNT(*) FROM item_collections"))
            assertEquals(2L, scalarLong(connection, "SELECT COUNT(*) FROM bilingual_pairs"))
            assertEquals(1L, scalarLong(connection, "SELECT COUNT(*) FROM sync_state WHERE id = 1"))
            assertEquals(
                1L,
                scalarLong(
                    connection,
                    "SELECT COUNT(*) FROM item_fts WHERE itemKey = 'ITEM0001' AND title = 'Deep Reading' " +
                        "AND creatorsText = '' AND notesText = 'Research note noteonlytoken'"
                )
            )
        }
    }

    @Test
    fun migration4To5_canRerunWithoutDuplicatingTheIndexOrTouchingRows() {
        withV4Database { connection, v4Schema ->
            seedV4Database(connection)
            val before = dumpAllTables(connection, v4Schema)

            val first = RecordingSupportDatabase(connection)
            registeredMigrationFromV4().migrate(first.database)
            val afterFirst = dumpAllTables(connection, v4Schema)

            val second = RecordingSupportDatabase(connection)
            registeredMigrationFromV4().migrate(second.database)

            assertOnlyNonDestructiveIndexStatement(first.executedSql)
            assertOnlyNonDestructiveIndexStatement(second.executedSql)
            assertIntegrityOk(connection)
            assertItemsPagingIndexShape(connection)
            assertEquals(before, afterFirst)
            assertEquals(before, dumpAllTables(connection, v4Schema))
            assertEquals(
                1L,
                scalarLong(
                    connection,
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = ?",
                    NEW_INDEX
                )
            )
        }
    }

    @Test
    fun migration4To5_schemaV5JsonOnlyAddsTheItemsPagingIndex() {
        val v4 = parseSchema("4.json")
        val v5 = parseSchema("5.json")
        assertEquals(4, v4.version)
        assertEquals(5, v5.version)
        assertEquals(APP_DATABASE_SCHEMA_VERSION, v5.version)
        assertEquals("5.json identityHash must match its setup query", v5.identityHash, v5.setupHash)
        assertEquals(10, v5.entities.size)

        val v4Tables = v4.entities.associateBy { it.tableName }
        val v5Tables = v5.entities.associateBy { it.tableName }
        assertEquals(v4Tables.keys, v5Tables.keys)
        for ((tableName, v4Table) in v4Tables) {
            val v5Table = v5Tables.getValue(tableName)
            assertEquals("$tableName fields must not change in v5", v4Table.fields, v5Table.fields)
            assertEquals("$tableName createSql must not change in v5", v4Table.createSql, v5Table.createSql)
            val v4Indices = v4Table.indices.associateBy { it.name }
            val v5Indices = v5Table.indices.associateBy { it.name }
            if (tableName == "items") {
                assertEquals("items must only gain $NEW_INDEX", v4Indices.keys + NEW_INDEX, v5Indices.keys)
                for ((name, v4Index) in v4Indices) {
                    assertEquals("index $name must not change", v4Index, v5Indices.getValue(name))
                }
                val added = v5Indices.getValue(NEW_INDEX)
                assertEquals(listOf("deleted", "isTrashed", "key"), added.columnNames)
                assertFalse("$NEW_INDEX must not be UNIQUE", added.unique)
                assertEquals(
                    "5.json createSql must match the migration DDL",
                    normalizeSql(MIGRATION_SQL),
                    normalizeSql(added.createSql)
                )
            } else {
                assertEquals("$tableName indices must not change in v5", v4Indices, v5Indices)
            }
        }
        assertTrue(
            "item_fts must keep notindexed=itemKey",
            v5Tables.getValue("item_fts").createSql.contains("notindexed=`itemKey`")
        )
    }

    @Test
    fun migration4To5_removesTheTemporaryBTreeFromBothFtsPagingQueries() {
        withV4Database { connection, _ ->
            val keys = seedPagingRows(connection, ACTIVE_ROWS)
            val expectedOrder = keys.active.sortedWith(Utf8BinaryOrder)
            val anchor = expectedOrder[PAGE_SIZE - 1]

            // Control group: the untouched v4 schema sorts the same fixture in a temporary B-tree.
            // Kept only while sqlite-jdbc 3.45.3 picks that plan; if not, remove these four lines
            // and keep the post-migration assertions below as the contract.
            val beforeFirst = explainQueryPlan(connection, firstPageSql(PAGE_SIZE)).joinToString("\n")
            val beforeAfter = explainQueryPlan(connection, afterKeyPageSql(anchor, PAGE_SIZE)).joinToString("\n")
            assertTrue(beforeFirst.uppercase().contains("USE TEMP B-TREE FOR ORDER BY"))
            assertTrue(beforeAfter.uppercase().contains("USE TEMP B-TREE FOR ORDER BY"))

            registeredMigrationFromV4().migrate(RecordingSupportDatabase(connection).database)
            assertItemsPagingIndexShape(connection)

            assertUsesPagingIndexWithoutTempBTree(
                explainQueryPlan(connection, firstPageSql(PAGE_SIZE)),
                "FIRST page"
            )
            assertUsesPagingIndexWithoutTempBTree(
                explainQueryPlan(connection, afterKeyPageSql(anchor, PAGE_SIZE)),
                "AFTER_KEY page"
            )
            assertEquals(expectedOrder.take(PAGE_SIZE), queryKeys(connection, firstPageSql(PAGE_SIZE)))
            assertEquals(
                expectedOrder.drop(PAGE_SIZE).take(PAGE_SIZE),
                queryKeys(connection, afterKeyPageSql(anchor, PAGE_SIZE))
            )
            val walked = walkAllPages(connection)
            assertEquals(expectedOrder, walked)
            assertTrue(
                "deleted/trashed rows must never appear in a paging walk",
                (walked.toSet() intersect (keys.deleted + keys.trashed).toSet()).isEmpty()
            )
            assertTrue("LIMIT 0 must return no rows", queryKeys(connection, firstPageSql(0)).isEmpty())
        }
    }

    @Test
    fun freshV5SchemaFromCommittedJsonUsesThePagingIndexForBothQueries() {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            createSchema(connection, parseSchema("5.json"))
            assertItemsPagingIndexShape(connection)
            val keys = seedPagingRows(connection, ACTIVE_ROWS)
            val expectedOrder = keys.active.sortedWith(Utf8BinaryOrder)
            val anchor = expectedOrder[PAGE_SIZE - 1]
            assertUsesPagingIndexWithoutTempBTree(
                explainQueryPlan(connection, firstPageSql(PAGE_SIZE)),
                "fresh v5 FIRST page"
            )
            assertUsesPagingIndexWithoutTempBTree(
                explainQueryPlan(connection, afterKeyPageSql(anchor, PAGE_SIZE)),
                "fresh v5 AFTER_KEY page"
            )
            assertEquals(expectedOrder, walkAllPages(connection))
        }
    }

    // ---------------------------------------------------------------------------------------
    // SQLite JDBC helpers
    // ---------------------------------------------------------------------------------------

    private fun withV4Database(block: (Connection, SchemaJson) -> Unit) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            val schema = parseSchema("4.json")
            createSchema(connection, schema)
            block(connection, schema)
        }
    }

    private fun parseSchema(name: String): SchemaJson {
        val file = sequenceOf(
            File("schemas/$SCHEMA_DIR/$name"),
            File("app/schemas/$SCHEMA_DIR/$name")
        ).firstOrNull { it.isFile }
        assertNotNull("$name must be visible from the unit-test working directory", file)
        val database = Json.parseToJsonElement(file!!.readText())
            .jsonObject.getValue("database").jsonObject
        val setupQueries = database.getValue("setupQueries").jsonArray.map { it.jsonPrimitive.content }
        val setupHash = Regex("VALUES\\(42, '([0-9a-f]{32})'\\)")
            .find(setupQueries.joinToString("\n"))?.groupValues?.get(1)
        assertNotNull("$name setupQueries must carry the room_master_table identity hash", setupHash)
        val entities = database.getValue("entities").jsonArray.map { element ->
            val entity = element.jsonObject
            val indicesElement = entity["indices"]
            val indices = if (indicesElement is JsonArray) {
                indicesElement.map { indexElement ->
                    val index = indexElement.jsonObject
                    IndexSchema(
                        name = index.getValue("name").jsonPrimitive.content,
                        columnNames = index.getValue("columnNames").jsonArray.map { it.jsonPrimitive.content },
                        unique = index.getValue("unique").jsonPrimitive.content == "true",
                        createSql = index.getValue("createSql").jsonPrimitive.content
                    )
                }
            } else {
                emptyList()
            }
            TableSchema(
                tableName = entity.getValue("tableName").jsonPrimitive.content,
                createSql = entity.getValue("createSql").jsonPrimitive.content,
                fields = entity.getValue("fields"),
                indices = indices
            )
        }
        return SchemaJson(
            version = database.getValue("version").jsonPrimitive.content.toInt(),
            identityHash = database.getValue("identityHash").jsonPrimitive.content,
            setupHash = setupHash!!,
            setupQueries = setupQueries,
            entities = entities
        )
    }

    private fun createSchema(connection: Connection, schema: SchemaJson) {
        connection.createStatement().use { statement ->
            for (entity in schema.entities) {
                statement.executeUpdate(entity.createSql.replace("\${TABLE_NAME}", entity.tableName))
                for (index in entity.indices) {
                    statement.executeUpdate(index.createSql.replace("\${TABLE_NAME}", entity.tableName))
                }
            }
            for (sql in schema.setupQueries) statement.executeUpdate(sql)
        }
    }

    private fun registeredMigrationFromV4(): Migration {
        assertEquals(
            listOf(1 to 2, 2 to 3, 3 to 4, 4 to 5),
            AppDatabase.ALL_MIGRATIONS.map { it.startVersion to it.endVersion }
        )
        val matches = AppDatabase.ALL_MIGRATIONS.filter { it.startVersion == 4 && it.endVersion == 5 }
        assertEquals("ALL_MIGRATIONS must register exactly one v4 -> v5 migration", 1, matches.size)
        val migration = matches.single()
        assertTrue(
            "the registered v4 -> v5 migration must be MIGRATION_4_5",
            migration === AppDatabase.MIGRATION_4_5
        )
        return migration
    }

    private fun assertOnlyNonDestructiveIndexStatement(executedSql: List<String>) {
        assertEquals("MIGRATION_4_5 must execute exactly one statement", 1, executedSql.size)
        assertEquals(MIGRATION_SQL, executedSql.single())
        val upper = executedSql.single().uppercase()
        for (forbidden in listOf(
            "DROP ", "DELETE ", "UPDATE ", "ALTER ", "INSERT ", "CREATE TABLE", "CREATE UNIQUE", "CREATE TRIGGER"
        )) {
            assertFalse(
                "MIGRATION_4_5 must not run '$forbidden': ${executedSql.single()}",
                upper.contains(forbidden)
            )
        }
    }

    private fun assertIntegrityOk(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA integrity_check").use { rs ->
                assertTrue(rs.next())
                assertEquals("ok", rs.getString(1))
            }
        }
    }

    private fun assertItemsPagingIndexShape(connection: Connection) {
        assertEquals(
            "exactly one explicit index named $NEW_INDEX must exist on items",
            1L,
            scalarLong(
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
                        assertEquals("$NEW_INDEX must not be partial", 0, rs.getInt("partial"))
                    }
                }
            }
        }
        assertTrue("PRAGMA index_list(items) must contain $NEW_INDEX", seen)
    }

    private fun assertV4IndicesAndAutoindexRetained(connection: Connection) {
        val names = indexNames(connection)
        assertEquals(
            "items must keep the 7 v4 indices plus the new one",
            (V4_ITEMS_INDICES + NEW_INDEX).toSet(),
            names.filter { it != AUTOINDEX }.toSet()
        )
        assertEquals(
            "the implicit primary-key index for items(key) must remain",
            1L,
            scalarLong(
                connection,
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND tbl_name = 'items' " +
                    "AND name = ? AND sql IS NULL",
                AUTOINDEX
            )
        )
    }

    private fun indexNames(connection: Connection): Set<String> =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'items'")
                .use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        }

    private fun dumpAllTables(connection: Connection, schema: SchemaJson): List<Pair<String, List<List<String?>>>> =
        schema.entities.map { it.tableName to dumpTable(connection, it.tableName) }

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

    private fun normalizeSql(sql: String): String = sql
        .replace("`", "")
        .replace("\${TABLE_NAME}", "items")
        .replace(Regex("\\s+"), " ")
        .trim()
        .lowercase()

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
            for (key in active.shuffled(java.util.Random(42))) {
                insertFullItem(connection, key, "Title $key", false, false, false, 0L, false, false, false)
            }
            for (key in deleted) {
                insertFullItem(connection, key, "Title $key", true, false, false, 0L, false, false, false)
            }
            for (key in trashed) {
                insertFullItem(connection, key, "Title $key", false, true, false, 0L, false, false, false)
            }
            connection.commit()
        } finally {
            connection.autoCommit = true
        }
        return PagingKeys(active, deleted, trashed)
    }

    private fun seedV4Database(connection: Connection) {
        insertFullItem(
            connection, "ITEM0001", "Deep Reading", deleted = false, isTrashed = false,
            isRead = true, lastReadAt = 1_700_000_000_000L, hasPdfAttachment = true,
            hasBilingualDualPdf = true, hasCachedPdf = true,
            creatorsJson = "[{\"firstName\":\"Ada\",\"lastName\":\"Lovelace\"}]",
            creatorsSummary = "Ada Lovelace", abstractNote = "abstracttoken"
        )
        insertFullItem(connection, "ITEM0002", "Trashed paper", false, true, false, 0L, false, false, false)
        insertFullItem(connection, "ITEM0003", "Deleted paper", true, false, false, 0L, false, false, false)
        insertFullItem(connection, "apple01", "Lowercase key paper", false, false, false, 0L, false, false, false)
        insertFullItem(connection, "\u03A9mega01", "Non-ASCII key paper", false, false, false, 0L, false, false, false)

        execute(
            connection,
            "INSERT INTO attachments (`key`, parentItemKey, title, filename, contentType, linkMode, md5, mtime, " +
                "tagsJson, isBilingualDual, localCachePath, remoteETag, cachedSizeBytes, lastOpenedAt, " +
                "lastReadPage, totalPages, version, isDeleted) VALUES (?, ?, ?, ?, 'application/pdf', " +
                "'imported_file', ?, ?, '[]', ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            "ATT0001", "ITEM0001", "PDF", "ITEM0001.pdf", "d41d8cd98f00b204e9800998ecf8427e", 1_700_000_001_000L,
            1, "/data/user/0/io.github.lionelsy.zoteroreader/files/pdf-cache/ITEM0001.pdf", "\"etag-abc123\"",
            123_456L, 1_700_000_100_000L, 42, 320, 3, 0
        )
        execute(
            connection,
            "INSERT INTO attachments (`key`, parentItemKey, title, filename, contentType, linkMode, md5, mtime, " +
                "tagsJson, isBilingualDual, localCachePath, remoteETag, cachedSizeBytes, lastOpenedAt, " +
                "lastReadPage, totalPages, version, isDeleted) VALUES (?, ?, ?, ?, 'application/pdf', " +
                "'imported_file', ?, ?, '[]', ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            "ATT0002", "ITEM0001", "Translation", "translation.pdf", null, null, 1, null, null, 0L, 0L, 5, 300, 1, 0
        )
        execute(
            connection,
            "INSERT INTO notes (`key`, parentItemKey, title, htmlContent, plainText, dateAdded, dateModified, version, isDeleted) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            "NOTE0001", "ITEM0001", "Research note", "<p>noteonlytoken</p>", "noteonlytoken",
            "2024-02-01T00:00:00Z", "2024-02-01T00:00:00Z", 4, false
        )
        execute(
            connection,
            "INSERT INTO notes (`key`, parentItemKey, title, htmlContent, plainText, dateAdded, dateModified, version, isDeleted) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            "NOTE0002", "ITEM0001", "Hidden", "<p>deletednotetoken</p>", "deletednotetoken",
            "2024-02-01T00:00:00Z", "2024-02-01T00:00:00Z", 1, true
        )
        execute(
            connection,
            "INSERT INTO annotations (`key`, parentAttachmentKey, type, text, comment, color, pageLabel, sortIndex, " +
                "dateModified, version, isDeleted) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            "ANNO0001", "ATT0001", "highlight", "highlighted text", "a comment", "#ffd400", "12",
            "00010|00000001", "2024-03-01T00:00:00Z", 2, false
        )
        execute(
            connection,
            "INSERT INTO annotations (`key`, parentAttachmentKey, type, text, comment, color, pageLabel, sortIndex, " +
                "dateModified, version, isDeleted) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            "ANNO0002", "ATT0001", "note", "second text", "", "#ff6666", "13",
            "00010|00000002", "2024-03-02T00:00:00Z", 1, true
        )
        execute(
            connection,
            "INSERT INTO collections (`key`, name, parentKey, version, isDeleted) VALUES (?, ?, ?, ?, ?)",
            "COLL0001", "Migration Collection", null, 3, false
        )
        execute(
            connection,
            "INSERT INTO collections (`key`, name, parentKey, version, isDeleted) VALUES (?, ?, ?, ?, ?)",
            "COLL0002", "Child Collection", "COLL0001", 1, true
        )
        execute(connection, "INSERT INTO item_collections (itemKey, collectionKey) VALUES (?, ?)", "ITEM0001", "COLL0001")
        execute(connection, "INSERT INTO item_collections (itemKey, collectionKey) VALUES (?, ?)", "ITEM0002", "COLL0002")
        execute(connection, "INSERT INTO item_tags (itemKey, tag, isAutomatic) VALUES (?, ?, ?)", "ITEM0001", "alpha", false)
        execute(connection, "INSERT INTO item_tags (itemKey, tag, isAutomatic) VALUES (?, ?, ?)", "ITEM0001", "beta", false)
        execute(connection, "INSERT INTO item_tags (itemKey, tag, isAutomatic) VALUES (?, ?, ?)", "ITEM0002", "trashedtag", true)
        execute(
            connection,
            "INSERT INTO bilingual_pairs (`itemKey`, `originalAttachmentKey`, `bilingualAttachmentKey`) VALUES (?, ?, ?)",
            "ITEM0001", "ATT0001", null
        )
        execute(
            connection,
            "INSERT INTO bilingual_pairs (`itemKey`, `originalAttachmentKey`, `bilingualAttachmentKey`) VALUES (?, ?, ?)",
            "ITEM0002", null, "ATT0002"
        )
        execute(
            connection,
            "INSERT INTO sync_state (id, libraryVersion, lastSyncTimestamp, lastCollectionVersion, lastError, " +
                "totalItemsSynced) VALUES (?, ?, ?, ?, ?, ?)",
            1, 1234L, 1_700_000_200_000L, 567L, null, 42L
        )
        execute(
            connection,
            "INSERT INTO item_fts (itemKey, title, creatorsSummary, creatorsText, publicationTitle, abstractNote, " +
                "tagsText, notesText) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            "ITEM0001", "Deep Reading", "Ada Lovelace", "", "Journal of Migrations", "abstracttoken",
            "alpha beta", "Research note noteonlytoken"
        )
        execute(
            connection,
            "INSERT INTO item_fts (itemKey, title, creatorsSummary, creatorsText, publicationTitle, abstractNote, " +
                "tagsText, notesText) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            "apple01", "Lowercase key paper", "", "", "", "abstracttoken apple", "", ""
        )
    }

    private fun insertFullItem(
        connection: Connection,
        key: String,
        title: String,
        deleted: Boolean,
        isTrashed: Boolean,
        isRead: Boolean,
        lastReadAt: Long,
        hasPdfAttachment: Boolean,
        hasBilingualDualPdf: Boolean,
        hasCachedPdf: Boolean,
        creatorsJson: String = "[]",
        creatorsSummary: String = "",
        abstractNote: String = ""
    ) {
        execute(
            connection,
            """
            INSERT INTO items (
                `key`, itemType, title, creatorsJson, creatorsSummary, `date`, year,
                publicationTitle, doi, url, abstractNote, extra, citationKey, volume, issue,
                pages, publisher, dateAdded, dateModified, version, deleted, isTrashed,
                isRead, lastReadAt, hasPdfAttachment, hasBilingualDualPdf, hasCachedPdf
            ) VALUES (
                ?, 'journalArticle', ?, ?, ?, '2024', '2024', 'Journal of Migrations', ?, ?,
                ?, 'extra', ?, '1', '2', '1-10', 'Press', '2024-01-02T03:04:05Z',
                '2024-02-03T04:05:06Z', 7, ?, ?, ?, ?, ?, ?, ?
            )
            """.trimIndent(),
            key, title, creatorsJson, creatorsSummary, "10.1000/$key", "https://example.invalid/$key",
            abstractNote, "cite-$key", deleted, isTrashed, isRead, lastReadAt,
            hasPdfAttachment, hasBilingualDualPdf, hasCachedPdf
        )
    }

    private fun execute(connection: Connection, sql: String, vararg args: Any?) {
        connection.prepareStatement(sql).use { statement ->
            bindArgs(statement, args.toList())
            statement.executeUpdate()
        }
    }

    private fun scalarLong(connection: Connection, sql: String, vararg args: Any?): Long =
        connection.prepareStatement(sql).use { statement ->
            bindArgs(statement, args.toList())
            statement.executeQuery().use { rs ->
                assertTrue("Query returned no rows: $sql", rs.next())
                rs.getLong(1)
            }
        }

    private fun bindArgs(statement: PreparedStatement, args: List<Any?>) {
        args.forEachIndexed { index, value ->
            when (value) {
                null -> statement.setNull(index + 1, java.sql.Types.NULL)
                is Boolean -> statement.setInt(index + 1, if (value) 1 else 0)
                is Int -> statement.setInt(index + 1, value)
                is Long -> statement.setLong(index + 1, value)
                is String -> statement.setString(index + 1, value)
                else -> throw AssertionError("Unsupported bind type: ${value::class}")
            }
        }
    }

    private class RecordingSupportDatabase(private val connection: Connection) {
        val executedSql = mutableListOf<String>()
        val database: SupportSQLiteDatabase = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                val sql = args[0] as String
                executedSql += sql
                connection.createStatement().use { it.execute(sql) }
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

    private data class IndexSchema(
        val name: String,
        val columnNames: List<String>,
        val unique: Boolean,
        val createSql: String
    )

    private data class TableSchema(
        val tableName: String,
        val createSql: String,
        val fields: JsonElement,
        val indices: List<IndexSchema>
    )

    private data class SchemaJson(
        val version: Int,
        val identityHash: String,
        val setupHash: String,
        val setupQueries: List<String>,
        val entities: List<TableSchema>
    )

    private data class PagingKeys(val active: List<String>, val deleted: List<String>, val trashed: List<String>)

    private object Utf8BinaryOrder : Comparator<String> {
        override fun compare(a: String, b: String): Int =
            java.util.Arrays.compareUnsigned(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    private companion object {
        const val SCHEMA_DIR = "io.github.lionelsy.zoteroreader.data.db.AppDatabase"
        const val NEW_INDEX = "index_items_deleted_isTrashed_key"
        const val AUTOINDEX = "sqlite_autoindex_items_1"
        const val MIGRATION_SQL =
            "CREATE INDEX IF NOT EXISTS `index_items_deleted_isTrashed_key` " +
                "ON `items` (`deleted`, `isTrashed`, `key`)"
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
