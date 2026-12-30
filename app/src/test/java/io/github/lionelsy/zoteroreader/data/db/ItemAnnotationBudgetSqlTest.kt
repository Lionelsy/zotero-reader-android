package io.github.lionelsy.zoteroreader.data.db

import io.github.lionelsy.zoteroreader.data.zotero.ZoteroCreatorDto
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroJsonParser
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement

/**
 * Round-trips a clipped item row and a clipped annotation row through a real SQLite engine
 * (sqlite-jdbc in-memory database, tables created from the database schema version 5) to
 * verify that every string column stays within its column cap, the stored row text stays
 * within the 512 KiB UTF-8 byte budget, all columns equal the parser output on read-back,
 * the creators JSON still decodes with a consistent summary and full-text string, and an
 * upsert of a new version for the same key replaces the stored values.
 */
class ItemAnnotationBudgetSqlTest {

    @Test
    fun sqliteJdbc_clippedItemRowRoundTripsWithinBudget() {
        val creators = (0 until 600).map { index ->
            val suffix = index.toString().padStart(3, '0')
            ZoteroCreatorDto(
                firstName = "F".repeat(180) + suffix,
                lastName = "L".repeat(180) + suffix
            )
        }
        val data = buildJsonObject {
            put("title", "Oversized payload paper")
            put("creators", encodedJson(creators))
            put("abstractNote", "A".repeat(2_500_000))
            put(
                "extra",
                "x".repeat(200_000) +
                    "\nDOI: 10.1000/" + "d".repeat(2_500_000) +
                    "\nCitation Key: " + "k".repeat(200_000)
            )
            put("date", "2024")
            put("publicationTitle", "Journal of Large Rows")
            put("url", "https://example.org/paper")
            put("volume", "12")
            put("issue", "3")
            put("pages", "1-10")
            put("publisher", "Test Press")
            put("dateAdded", "20240101")
            put("dateModified", "20240102")
        }
        val parsed = ZoteroJsonParser.parseLibraryItem(
            key = "ITEM0001",
            version = 7L,
            itemType = "journalArticle",
            meta = null,
            data = data
        )

        withDatabase(ITEMS_TABLE_SQL) { connection ->
            insertItem(connection, parsed.item)
            val row = selectItem(connection, "ITEM0001")
            assertNotNull("the inserted item row must be readable", row)
            val stored = row!!
            assertEquals(parsed.item, stored)

            assertEquals("A".repeat(196_608), stored.abstractNote)
            assertEquals("x".repeat(131_072), stored.extra)
            assertEquals("10.1000/" + "d".repeat(1016), stored.doi)
            assertEquals("k".repeat(1024), stored.citationKey)
            assertEquals("2024", stored.year)
            assertEquals("Journal of Large Rows", stored.publicationTitle)
            assertEquals("https://example.org/paper", stored.url)
            assertEquals("Test Press", stored.publisher)
            assertEquals("20240102", stored.dateModified)

            val decoded = ZoteroJsonParser.json.decodeFromString(
                ListSerializer(ZoteroCreatorDto.serializer()),
                stored.creatorsJson
            )
            assertTrue(
                "oversized creators must be clipped at whole objects, got ${decoded.size}",
                decoded.size in 1 until creators.size
            )
            assertEquals(creators.take(decoded.size), decoded)
            assertTrue(
                "creatorsJson must stay within its 128 KiB column cap",
                ZoteroJsonParser.utf8ByteLength(stored.creatorsJson) <= 131_072
            )
            assertEquals(
                ZoteroJsonParser.formatCreatorsSummary(decoded, null),
                stored.creatorsSummary
            )
            assertEquals(expectedCreatorFtsText(decoded), CreatorNames.buildFtsText(stored.creatorsJson))

            val kotlinBytes = itemTextByteSum(stored)
            val sqlBytes = sqlTextColumnBytes(connection, "items", ITEM_TEXT_COLUMNS, "ITEM0001")
            ITEM_TEXT_COLUMNS.zip(itemTextValues(stored)).forEach { (column, value) ->
                assertEquals(
                    "SQL BLOB length must match UTF-8 length of $column",
                    ZoteroJsonParser.utf8ByteLength(value).toLong(),
                    sqlBytes.getValue(column)
                )
            }
            assertEquals(kotlinBytes.toLong(), sqlBytes.values.sum())
            assertTrue(
                "item row text must fit the 512 KiB budget, got $kotlinBytes bytes",
                kotlinBytes <= 524_288 && sqlBytes.values.sum() <= 524_288L
            )

            val updatedData = buildJsonObject {
                put("title", "Updated small paper")
                put(
                    "creators",
                    encodedJson(listOf(ZoteroCreatorDto(firstName = "Ada", lastName = "Lovelace")))
                )
                put("abstractNote", "updated abstract")
                put("extra", "DOI: 10.1000/updated\nCitation Key: upd2025")
                put("date", "2025")
                put("publicationTitle", "Updated Venue")
                put("url", "https://example.org/updated")
                put("volume", "1")
                put("issue", "2")
                put("pages", "3-4")
                put("publisher", "Updated Press")
                put("dateAdded", "20250101")
                put("dateModified", "20250102")
            }
            val updatedParsed = ZoteroJsonParser.parseLibraryItem(
                key = "ITEM0001",
                version = 8L,
                itemType = "book",
                meta = null,
                data = updatedData
            )
            upsertItem(connection, updatedParsed.item)
            val reread = selectItem(connection, "ITEM0001")
            assertNotNull("the upserted item row must be readable", reread)
            val updatedRow = reread!!
            assertEquals(updatedParsed.item, updatedRow)
            assertEquals("Updated small paper", updatedRow.title)
            assertEquals(8L, updatedRow.version)
            assertEquals("10.1000/updated", updatedRow.doi)
            assertEquals("upd2025", updatedRow.citationKey)
            assertEquals(1, countRows(connection, "items"))
        }
    }

    @Test
    fun sqliteJdbc_clippedAnnotationRowRoundTripsWithinBudget() {
        val data = buildJsonObject {
            put("parentItem", "ATT00001")
            put("annotationType", "highlight")
            put("annotationText", "X".repeat(2_500_000))
            put("annotationComment", "Y".repeat(2_500_000))
            put("annotationColor", "#ffd400")
            put("annotationPageLabel", "1")
            put("annotationSortIndex", "00001|000000|00000")
            put("dateModified", "rev1")
        }
        val parsed = ZoteroJsonParser.parseAnnotation("ANN00001", 3L, data)
        assertNotNull("the annotation fixture must parse", parsed)
        val annotation = parsed!!

        withDatabase(ANNOTATIONS_TABLE_SQL) { connection ->
            insertAnnotation(connection, annotation)
            val row = selectAnnotation(connection, "ANN00001")
            assertNotNull("the inserted annotation row must be readable", row)
            val stored = row!!
            assertEquals(annotation, stored)

            assertEquals("X".repeat(196_608), stored.text)
            assertEquals("Y".repeat(131_072), stored.comment)
            assertEquals("highlight", stored.type)
            assertEquals("#ffd400", stored.color)
            assertEquals("1", stored.pageLabel)
            assertEquals("00001|000000|00000", stored.sortIndex)
            assertEquals("rev1", stored.dateModified)
            assertEquals(3L, stored.version)

            val kotlinBytes = annotationTextByteSum(stored)
            val sqlBytes = sqlTextColumnBytes(connection, "annotations", ANNOTATION_TEXT_COLUMNS, "ANN00001")
            ANNOTATION_TEXT_COLUMNS.zip(annotationTextValues(stored)).forEach { (column, value) ->
                assertEquals(
                    "SQL BLOB length must match UTF-8 length of $column",
                    ZoteroJsonParser.utf8ByteLength(value).toLong(),
                    sqlBytes.getValue(column)
                )
            }
            assertEquals(196_608L, sqlBytes.getValue("text"))
            assertEquals(131_072L, sqlBytes.getValue("comment"))
            assertEquals(kotlinBytes.toLong(), sqlBytes.values.sum())
            assertTrue(
                "annotation row text must fit the 512 KiB budget, got $kotlinBytes bytes",
                kotlinBytes <= 524_288 && sqlBytes.values.sum() <= 524_288L
            )

            val updatedData = buildJsonObject {
                put("parentItem", "ATT00001")
                put("annotationType", "note")
                put("annotationText", "short annotation text")
                put("annotationComment", "short comment")
                put("annotationColor", "#2ea8e5")
                put("annotationPageLabel", "2")
                put("annotationSortIndex", "00002|000000|00000")
                put("dateModified", "rev2")
            }
            val updatedParsed = ZoteroJsonParser.parseAnnotation("ANN00001", 5L, updatedData)
            assertNotNull("the updated annotation fixture must parse", updatedParsed)
            val updatedAnnotation = updatedParsed!!
            upsertAnnotation(connection, updatedAnnotation)
            val reread = selectAnnotation(connection, "ANN00001")
            assertNotNull("the upserted annotation row must be readable", reread)
            val updatedRow = reread!!
            assertEquals(updatedAnnotation, updatedRow)
            assertEquals(5L, updatedRow.version)
            assertEquals("short annotation text", updatedRow.text)
            assertEquals("short comment", updatedRow.comment)
            assertEquals(1, countRows(connection, "annotations"))
        }
    }

    private fun encodedJson(creators: List<ZoteroCreatorDto>) =
        ZoteroJsonParser.json.parseToJsonElement(
            ZoteroJsonParser.json.encodeToString(
                ListSerializer(ZoteroCreatorDto.serializer()),
                creators
            )
        )

    private fun withDatabase(createTableSql: String, block: (Connection) -> Unit) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(createTableSql)
            }
            block(connection)
        }
    }

    private fun insertItem(connection: Connection, item: ItemEntity) {
        connection.prepareStatement(
            "INSERT INTO `items` (${quotedColumns(ITEM_COLUMNS)}) " +
                "VALUES (${placeholders(ITEM_COLUMNS)})"
        ).use { statement ->
            bindItem(statement, item)
            statement.executeUpdate()
        }
    }

    private fun upsertItem(connection: Connection, item: ItemEntity) {
        val updates = ITEM_COLUMNS.drop(1).joinToString(", ") { "${quote(it)} = excluded.${quote(it)}" }
        connection.prepareStatement(
            "INSERT INTO `items` (${quotedColumns(ITEM_COLUMNS)}) " +
                "VALUES (${placeholders(ITEM_COLUMNS)}) " +
                "ON CONFLICT(`key`) DO UPDATE SET $updates"
        ).use { statement ->
            bindItem(statement, item)
            statement.executeUpdate()
        }
    }

    private fun bindItem(statement: PreparedStatement, item: ItemEntity) {
        statement.setString(1, item.key)
        statement.setString(2, item.itemType)
        statement.setString(3, item.title)
        statement.setString(4, item.creatorsJson)
        statement.setString(5, item.creatorsSummary)
        statement.setString(6, item.date)
        statement.setString(7, item.year)
        statement.setString(8, item.publicationTitle)
        statement.setString(9, item.doi)
        statement.setString(10, item.url)
        statement.setString(11, item.abstractNote)
        statement.setString(12, item.extra)
        statement.setString(13, item.citationKey)
        statement.setString(14, item.volume)
        statement.setString(15, item.issue)
        statement.setString(16, item.pages)
        statement.setString(17, item.publisher)
        statement.setString(18, item.dateAdded)
        statement.setString(19, item.dateModified)
        statement.setLong(20, item.version)
        statement.setInt(21, if (item.deleted) 1 else 0)
        statement.setInt(22, if (item.isTrashed) 1 else 0)
        statement.setInt(23, if (item.isRead) 1 else 0)
        statement.setLong(24, item.lastReadAt)
        statement.setInt(25, if (item.hasPdfAttachment) 1 else 0)
        statement.setInt(26, if (item.hasBilingualDualPdf) 1 else 0)
        statement.setInt(27, if (item.hasCachedPdf) 1 else 0)
    }

    private fun selectItem(connection: Connection, key: String): ItemEntity? {
        connection.prepareStatement("SELECT * FROM `items` WHERE `key` = ?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { cursor ->
                if (!cursor.next()) return null
                return ItemEntity(
                    key = cursor.getString("key"),
                    itemType = cursor.getString("itemType"),
                    title = cursor.getString("title"),
                    creatorsJson = cursor.getString("creatorsJson"),
                    creatorsSummary = cursor.getString("creatorsSummary"),
                    date = cursor.getString("date"),
                    year = cursor.getString("year"),
                    publicationTitle = cursor.getString("publicationTitle"),
                    doi = cursor.getString("doi"),
                    url = cursor.getString("url"),
                    abstractNote = cursor.getString("abstractNote"),
                    extra = cursor.getString("extra"),
                    citationKey = cursor.getString("citationKey"),
                    volume = cursor.getString("volume"),
                    issue = cursor.getString("issue"),
                    pages = cursor.getString("pages"),
                    publisher = cursor.getString("publisher"),
                    dateAdded = cursor.getString("dateAdded"),
                    dateModified = cursor.getString("dateModified"),
                    version = cursor.getLong("version"),
                    deleted = cursor.getInt("deleted") != 0,
                    isTrashed = cursor.getInt("isTrashed") != 0,
                    isRead = cursor.getInt("isRead") != 0,
                    lastReadAt = cursor.getLong("lastReadAt"),
                    hasPdfAttachment = cursor.getInt("hasPdfAttachment") != 0,
                    hasBilingualDualPdf = cursor.getInt("hasBilingualDualPdf") != 0,
                    hasCachedPdf = cursor.getInt("hasCachedPdf") != 0
                )
            }
        }
    }

    private fun insertAnnotation(connection: Connection, annotation: AnnotationEntity) {
        connection.prepareStatement(
            "INSERT INTO `annotations` (${quotedColumns(ANNOTATION_COLUMNS)}) " +
                "VALUES (${placeholders(ANNOTATION_COLUMNS)})"
        ).use { statement ->
            bindAnnotation(statement, annotation)
            statement.executeUpdate()
        }
    }

    private fun upsertAnnotation(connection: Connection, annotation: AnnotationEntity) {
        val updates = ANNOTATION_COLUMNS.drop(1)
            .joinToString(", ") { "${quote(it)} = excluded.${quote(it)}" }
        connection.prepareStatement(
            "INSERT INTO `annotations` (${quotedColumns(ANNOTATION_COLUMNS)}) " +
                "VALUES (${placeholders(ANNOTATION_COLUMNS)}) " +
                "ON CONFLICT(`key`) DO UPDATE SET $updates"
        ).use { statement ->
            bindAnnotation(statement, annotation)
            statement.executeUpdate()
        }
    }

    private fun bindAnnotation(statement: PreparedStatement, annotation: AnnotationEntity) {
        statement.setString(1, annotation.key)
        statement.setString(2, annotation.parentAttachmentKey)
        statement.setString(3, annotation.type)
        statement.setString(4, annotation.text)
        statement.setString(5, annotation.comment)
        statement.setString(6, annotation.color)
        statement.setString(7, annotation.pageLabel)
        statement.setString(8, annotation.sortIndex)
        statement.setString(9, annotation.dateModified)
        statement.setLong(10, annotation.version)
        statement.setInt(11, if (annotation.isDeleted) 1 else 0)
    }

    private fun selectAnnotation(connection: Connection, key: String): AnnotationEntity? {
        connection.prepareStatement("SELECT * FROM `annotations` WHERE `key` = ?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { cursor ->
                if (!cursor.next()) return null
                return AnnotationEntity(
                    key = cursor.getString("key"),
                    parentAttachmentKey = cursor.getString("parentAttachmentKey"),
                    type = cursor.getString("type"),
                    text = cursor.getString("text"),
                    comment = cursor.getString("comment"),
                    color = cursor.getString("color"),
                    pageLabel = cursor.getString("pageLabel"),
                    sortIndex = cursor.getString("sortIndex"),
                    dateModified = cursor.getString("dateModified"),
                    version = cursor.getLong("version"),
                    isDeleted = cursor.getInt("isDeleted") != 0
                )
            }
        }
    }

    private fun sqlTextColumnBytes(
        connection: Connection,
        table: String,
        columns: List<String>,
        key: String
    ): Map<String, Long> {
        val expressions = columns.joinToString(", ") { "length(CAST(${quote(it)} AS BLOB))" }
        connection.prepareStatement("SELECT $expressions FROM `$table` WHERE `key` = ?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { cursor ->
                assertTrue("row $key must exist in $table", cursor.next())
                val lengths = LinkedHashMap<String, Long>(columns.size)
                columns.forEachIndexed { index, column ->
                    lengths[column] = cursor.getLong(index + 1)
                }
                return lengths
            }
        }
    }

    private fun countRows(connection: Connection, table: String): Int {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM `$table`").use { cursor ->
                assertTrue(cursor.next())
                return cursor.getInt(1)
            }
        }
    }

    private fun quotedColumns(columns: List<String>): String = columns.joinToString(", ") { quote(it) }

    private fun placeholders(columns: List<String>): String = columns.joinToString(", ") { "?" }

    private fun quote(column: String): String = "`$column`"

    private fun itemTextByteSum(item: ItemEntity): Int =
        itemTextValues(item).sumOf { ZoteroJsonParser.utf8ByteLength(it) }

    private fun itemTextValues(item: ItemEntity): List<String> = listOf(
        item.key,
        item.itemType,
        item.title,
        item.creatorsJson,
        item.creatorsSummary,
        item.date,
        item.year,
        item.publicationTitle,
        item.doi,
        item.url,
        item.abstractNote,
        item.extra,
        item.citationKey,
        item.volume,
        item.issue,
        item.pages,
        item.publisher,
        item.dateAdded,
        item.dateModified
    )

    private fun annotationTextByteSum(annotation: AnnotationEntity): Int =
        annotationTextValues(annotation).sumOf { ZoteroJsonParser.utf8ByteLength(it) }

    private fun annotationTextValues(annotation: AnnotationEntity): List<String> = listOf(
        annotation.key,
        annotation.parentAttachmentKey,
        annotation.type,
        annotation.text,
        annotation.comment,
        annotation.color,
        annotation.pageLabel,
        annotation.sortIndex,
        annotation.dateModified
    )

    private fun expectedCreatorFtsText(creators: List<ZoteroCreatorDto>): String {
        val forms = LinkedHashSet<String>()
        for (creator in creators) {
            val first = creator.firstName.orEmpty()
            val last = creator.lastName.orEmpty()
            if (first.isNotEmpty() && last.isNotEmpty()) {
                forms.add("$first $last")
                forms.add("$last, $first")
            } else {
                val single = last.ifEmpty { first }
                if (single.isNotEmpty()) forms.add(single)
            }
        }
        return forms.joinToString(" ")
    }

    private companion object {
        const val ITEMS_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS `items` (`key` TEXT NOT NULL, `itemType` TEXT NOT NULL, `title` TEXT NOT NULL, `creatorsJson` TEXT NOT NULL, `creatorsSummary` TEXT NOT NULL, `date` TEXT NOT NULL, `year` TEXT NOT NULL, `publicationTitle` TEXT NOT NULL, `doi` TEXT NOT NULL, `url` TEXT NOT NULL, `abstractNote` TEXT NOT NULL, `extra` TEXT NOT NULL, `citationKey` TEXT NOT NULL, `volume` TEXT NOT NULL, `issue` TEXT NOT NULL, `pages` TEXT NOT NULL, `publisher` TEXT NOT NULL, `dateAdded` TEXT NOT NULL, `dateModified` TEXT NOT NULL, `version` INTEGER NOT NULL, `deleted` INTEGER NOT NULL, `isTrashed` INTEGER NOT NULL, `isRead` INTEGER NOT NULL, `lastReadAt` INTEGER NOT NULL, `hasPdfAttachment` INTEGER NOT NULL, `hasBilingualDualPdf` INTEGER NOT NULL, `hasCachedPdf` INTEGER NOT NULL, PRIMARY KEY(`key`))"

        const val ANNOTATIONS_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS `annotations` (`key` TEXT NOT NULL, `parentAttachmentKey` TEXT NOT NULL, `type` TEXT NOT NULL, `text` TEXT NOT NULL, `comment` TEXT NOT NULL, `color` TEXT NOT NULL, `pageLabel` TEXT NOT NULL, `sortIndex` TEXT NOT NULL, `dateModified` TEXT NOT NULL, `version` INTEGER NOT NULL, `isDeleted` INTEGER NOT NULL, PRIMARY KEY(`key`))"

        val ITEM_COLUMNS = listOf(
            "key", "itemType", "title", "creatorsJson", "creatorsSummary", "date", "year",
            "publicationTitle", "doi", "url", "abstractNote", "extra", "citationKey", "volume",
            "issue", "pages", "publisher", "dateAdded", "dateModified", "version", "deleted",
            "isTrashed", "isRead", "lastReadAt", "hasPdfAttachment", "hasBilingualDualPdf",
            "hasCachedPdf"
        )

        val ITEM_TEXT_COLUMNS = ITEM_COLUMNS.take(19)

        val ANNOTATION_COLUMNS = listOf(
            "key", "parentAttachmentKey", "type", "text", "comment", "color", "pageLabel",
            "sortIndex", "dateModified", "version", "isDeleted"
        )

        val ANNOTATION_TEXT_COLUMNS = ANNOTATION_COLUMNS.take(9)
    }
}
