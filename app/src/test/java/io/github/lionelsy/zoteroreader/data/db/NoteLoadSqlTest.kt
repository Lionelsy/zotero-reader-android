package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager

/**
 * red-newapi SQL tests for H3-04: the four note-loading statements behind
 * [LibraryDao.loadNoteSafely] run against a real SQLite engine via sqlite-jdbc.
 *
 * They pin SQLite's code-point `LENGTH`/`SUBSTR` semantics (astral characters), NULL vs "", the
 * torn result of an autocommit chunk sequence across a concurrent update, and the single-version
 * snapshot a transaction keeps in WAL mode.
 */
class NoteLoadSqlTest {

    private data class NoteMetaRow(
        val key: String,
        val parentItemKey: String?,
        val title: String,
        val dateAdded: String,
        val dateModified: String,
        val version: Long,
        val isDeleted: Boolean,
        val htmlLength: Int,
        val plainTextLength: Int
    )

    @Test
    fun noteMetaSqlReportsCodePointLengthsVersionAndDeletionFlag() {
        withDatabase { connection ->
            val astralHtml = "A".repeat(199_999) + "😀" + "B".repeat(200_000) + "\uD840\uDC00"
            insertNote(
                connection = connection,
                key = "N_ASTRAL",
                parentItemKey = "ITEM1",
                title = "Astral note",
                htmlContent = astralHtml,
                plainText = "",
                dateAdded = "2024-01-01",
                dateModified = "2024-01-02",
                version = 7L,
                isDeleted = false
            )
            insertNote(
                connection = connection,
                key = "N_DELETED",
                parentItemKey = "ITEM1",
                title = "Deleted note",
                htmlContent = "<p>deleted</p>",
                plainText = "",
                dateAdded = "2024-01-03",
                dateModified = "2024-01-04",
                version = 3L,
                isDeleted = true
            )

            val astral = metaRow(connection, "N_ASTRAL")
            assertNotNull(astral)
            assertEquals("N_ASTRAL", astral!!.key)
            assertEquals("ITEM1", astral.parentItemKey)
            assertEquals("Astral note", astral.title)
            assertEquals("2024-01-01", astral.dateAdded)
            assertEquals("2024-01-02", astral.dateModified)
            assertEquals(400_001, astral.htmlLength)
            assertEquals(0, astral.plainTextLength)
            assertEquals(7L, astral.version)
            assertFalse(astral.isDeleted)

            val deleted = metaRow(connection, "N_DELETED")
            assertNotNull(deleted)
            assertTrue(deleted!!.isDeleted)

            assertNull(metaRow(connection, "MISSING"))
        }
    }

    @Test
    fun noteChunkSqlSlicesByCodePointsAndDoesNotSplitSurrogatePairs() {
        withDatabase { connection ->
            val astralHtml = "A".repeat(199_999) + "😀" + "B".repeat(200_000) + "\uD840\uDC00"
            insertNote(
                connection = connection,
                key = "N_ASTRAL",
                parentItemKey = "ITEM1",
                title = "Astral note",
                htmlContent = astralHtml,
                plainText = "",
                dateAdded = "2024-01-01",
                dateModified = "2024-01-02",
                version = 7L,
                isDeleted = false
            )
            insertNote(
                connection = connection,
                key = "N_PLAIN",
                parentItemKey = "ITEM1",
                title = "Plain note",
                htmlContent = "",
                plainText = "P".repeat(10),
                dateAdded = "2024-01-01",
                dateModified = "2024-01-02",
                version = 1L,
                isDeleted = false
            )

            val first = htmlChunk(connection, "N_ASTRAL", 1, 200_000)
            assertNotNull(first)
            assertEquals("A".repeat(199_999) + "😀", first)
            val second = htmlChunk(connection, "N_ASTRAL", 200_001, 200_000)
            assertNotNull(second)
            assertEquals("B".repeat(200_000), second)
            val third = htmlChunk(connection, "N_ASTRAL", 400_001, 1)
            assertNotNull(third)
            assertEquals("\uD840\uDC00", third)

            val rebuilt = first!! + second!! + third!!
            assertEquals(astralHtml, rebuilt)
            assertEquals(400_001, rebuilt.codePointCount(0, rebuilt.length))
            assertEquals("", htmlChunk(connection, "N_ASTRAL", 400_002, 10))
            assertNull(htmlChunk(connection, "MISSING", 1, 1))

            assertEquals("PPPPP", plainChunk(connection, "N_PLAIN", 1, 5))
            assertEquals("", plainChunk(connection, "N_PLAIN", 11, 5))
            assertNull(plainChunk(connection, "MISSING", 1, 5))
        }
    }

    @Test
    fun autocommitChunkSequenceTearsAcrossConcurrentUpdate() {
        withDatabase { connection ->
            insertNote(
                connection = connection,
                key = "N",
                parentItemKey = "ITEM1",
                title = "v1",
                htmlContent = "A".repeat(400_001),
                plainText = "",
                dateAdded = "2024-01-01",
                dateModified = "2024-01-02",
                version = 1L,
                isDeleted = false
            )

            val meta = metaRow(connection, "N")
            assertNotNull(meta)
            assertEquals(1L, meta!!.version)
            assertEquals(400_001, meta.htmlLength)

            val first = htmlChunk(connection, "N", 1, 200_000)
            assertEquals("A".repeat(200_000), first)

            connection.prepareStatement(
                "UPDATE notes SET title = ?, version = ?, htmlContent = ? WHERE `key` = ?"
            ).use { statement ->
                statement.setString(1, "v2")
                statement.setInt(2, 2)
                statement.setString(3, "B".repeat(400_001))
                statement.setString(4, "N")
                statement.executeUpdate()
            }

            val second = htmlChunk(connection, "N", 200_001, 200_000)
            val third = htmlChunk(connection, "N", 400_001, 1)
            val result = buildString {
                append(first.orEmpty())
                append(second.orEmpty())
                append(third.orEmpty())
            }
            assertEquals("AAAABBBB", result.substring(199_996, 200_004))
            assertTrue(result != "A".repeat(400_001))
            assertTrue(result != "B".repeat(400_001))
        }
    }

    @Test
    fun singleTransactionSnapshotKeepsAllChunksOnOneVersion() {
        val dbFile = Files.createTempFile("note-load", ".db")
        var connectionA: Connection? = null
        var connectionB: Connection? = null
        try {
            Class.forName("org.sqlite.JDBC")
            val dbA = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath())
            connectionA = dbA
            val journalMode = dbA.createStatement().use { statement ->
                statement.executeQuery("PRAGMA journal_mode=WAL").use { resultSet ->
                    assertTrue(resultSet.next())
                    resultSet.getString(1)
                }
            }
            assertEquals("wal", journalMode)
            createNotesTable(dbA)
            insertNote(
                connection = dbA,
                key = "N",
                parentItemKey = "ITEM1",
                title = "v1",
                htmlContent = "A".repeat(400_001),
                plainText = "",
                dateAdded = "2024-01-01",
                dateModified = "2024-01-02",
                version = 1L,
                isDeleted = false
            )

            dbA.autoCommit = false
            val meta = metaRow(dbA, "N")
            assertNotNull(meta)
            assertEquals(1L, meta!!.version)
            val firstChunk = htmlChunk(dbA, "N", 1, 200_000)
            assertEquals("A".repeat(200_000), firstChunk)

            val dbB = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath())
            connectionB = dbB
            dbB.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout=1000")
            }
            dbB.autoCommit = false
            dbB.prepareStatement(
                "UPDATE notes SET title = ?, version = ?, htmlContent = ? WHERE `key` = ?"
            ).use { statement ->
                statement.setString(1, "v2")
                statement.setInt(2, 2)
                statement.setString(3, "B".repeat(400_001))
                statement.setString(4, "N")
                assertEquals(1, statement.executeUpdate())
            }
            dbB.commit()

            val secondChunk = htmlChunk(dbA, "N", 200_001, 200_000)
            val thirdChunk = htmlChunk(dbA, "N", 400_001, 1)
            val rebuiltInTransaction = buildString {
                append(firstChunk.orEmpty())
                append(secondChunk.orEmpty())
                append(thirdChunk.orEmpty())
            }
            assertEquals("A".repeat(400_001), rebuiltInTransaction)

            dbA.commit()

            val refreshedMeta = metaRow(dbA, "N")
            assertNotNull(refreshedMeta)
            assertEquals(2L, refreshedMeta!!.version)
            assertEquals("B".repeat(200_000), htmlChunk(dbA, "N", 1, 200_000))
        } finally {
            connectionA?.let { runCatching { it.close() } }
            connectionB?.let { runCatching { it.close() } }
            val walFile = dbFile.resolveSibling(dbFile.fileName.toString() + "-wal")
            val shmFile = dbFile.resolveSibling(dbFile.fileName.toString() + "-shm")
            Files.deleteIfExists(dbFile)
            Files.deleteIfExists(walFile)
            Files.deleteIfExists(shmFile)
        }
    }

    private fun withDatabase(block: (Connection) -> Unit) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            createNotesTable(connection)
            block(connection)
        }
    }

    private fun createNotesTable(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.executeUpdate(
                "CREATE TABLE notes (" +
                    "`key` TEXT NOT NULL PRIMARY KEY, " +
                    "parentItemKey TEXT, " +
                    "title TEXT NOT NULL, " +
                    "htmlContent TEXT NOT NULL, " +
                    "plainText TEXT NOT NULL, " +
                    "dateAdded TEXT NOT NULL, " +
                    "dateModified TEXT NOT NULL, " +
                    "version INTEGER NOT NULL, " +
                    "isDeleted INTEGER NOT NULL)"
            )
        }
    }

    private fun insertNote(
        connection: Connection,
        key: String,
        parentItemKey: String?,
        title: String,
        htmlContent: String,
        plainText: String,
        dateAdded: String,
        dateModified: String,
        version: Long,
        isDeleted: Boolean
    ) {
        connection.prepareStatement(
            "INSERT INTO notes (`key`, parentItemKey, title, htmlContent, plainText, dateAdded, dateModified, version, isDeleted) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, parentItemKey)
            statement.setString(3, title)
            statement.setString(4, htmlContent)
            statement.setString(5, plainText)
            statement.setString(6, dateAdded)
            statement.setString(7, dateModified)
            statement.setLong(8, version)
            statement.setInt(9, if (isDeleted) 1 else 0)
            statement.executeUpdate()
        }
    }

    private fun metaRow(connection: Connection, key: String): NoteMetaRow? {
        val sql = LibraryDao.NOTE_META_WITH_LENGTHS_SQL.replace(":noteKey", "?")
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { resultSet ->
                if (!resultSet.next()) return null
                return NoteMetaRow(
                    key = resultSet.getString("key"),
                    parentItemKey = resultSet.getString("parentItemKey"),
                    title = resultSet.getString("title"),
                    dateAdded = resultSet.getString("dateAdded"),
                    dateModified = resultSet.getString("dateModified"),
                    version = resultSet.getLong("version"),
                    isDeleted = resultSet.getInt("isDeleted") != 0,
                    htmlLength = resultSet.getInt("htmlLength"),
                    plainTextLength = resultSet.getInt("plainTextLength")
                )
            }
        }
    }

    private fun htmlChunk(connection: Connection, key: String, offset: Int, length: Int): String? {
        val sql = LibraryDao.NOTE_HTML_CHUNK_SQL
            .replace(":offset", "?")
            .replace(":length", "?")
            .replace(":noteKey", "?")
        connection.prepareStatement(sql).use { statement ->
            statement.setInt(1, offset)
            statement.setInt(2, length)
            statement.setString(3, key)
            statement.executeQuery().use { resultSet ->
                if (!resultSet.next()) return null
                return resultSet.getString(1)
            }
        }
    }

    private fun plainChunk(connection: Connection, key: String, offset: Int, length: Int): String? {
        val sql = LibraryDao.NOTE_PLAIN_TEXT_CHUNK_SQL
            .replace(":offset", "?")
            .replace(":length", "?")
            .replace(":noteKey", "?")
        connection.prepareStatement(sql).use { statement ->
            statement.setInt(1, offset)
            statement.setInt(2, length)
            statement.setString(3, key)
            statement.executeQuery().use { resultSet ->
                if (!resultSet.next()) return null
                return resultSet.getString(1)
            }
        }
    }
}
