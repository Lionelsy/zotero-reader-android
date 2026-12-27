package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Types

/**
 * Executes the production conditional cache-pointer statement
 * (`LibraryDao.UPDATE_ATTACHMENT_CACHE_IF_IDENTITY_MATCHES_SQL`) on a real SQLite engine via
 * sqlite-jdbc. The statement must write only while the row is still live and its version, filename
 * and normalized MD5 still match the identity captured at the start of the download / copy.
 *
 * The named parameters are replaced in textual order with `?` and bound positionally in the same
 * order: localCachePath, remoteETag, cachedSizeBytes, lastOpenedAt (twice), attachmentKey,
 * expectedVersion, expectedFilename, expectedMd5.
 */
class AttachmentPublishIdentitySqlTest {

    @Test
    fun conditionalUpdateWritesOnlyWhenKeyDeletedVersionFilenameAndMd5AllMatch() {
        withDatabase { connection ->
            insertRow(
                connection = connection,
                key = "K1",
                isDeleted = 0,
                version = 3L,
                filename = "Paper.pdf",
                md5 = MD5
            )

            val updated = applyUpdate(
                connection = connection,
                localCachePath = "/c/Paper.pdf",
                remoteETag = "\"etag-1\"",
                cachedSizeBytes = 59L,
                lastOpenedAt = 1_700_000_000_000L,
                attachmentKey = "K1",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = MD5
            )

            assertEquals(1, updated)
            val row = readRow(connection, "K1")
            assertNotNull("row K1 must still exist", row)
            val stored = row!!
            assertEquals("/c/Paper.pdf", stored.localCachePath)
            assertEquals("\"etag-1\"", stored.remoteETag)
            assertEquals(59L, stored.cachedSizeBytes)
            assertEquals(1_700_000_000_000L, stored.lastOpenedAt)
            assertEquals(3L, stored.version)
            assertEquals("Paper.pdf", stored.filename)
            assertEquals(MD5, stored.md5)
            assertEquals(0, stored.isDeleted)
        }
    }

    @Test
    fun conditionalUpdateMatchesNullAndBlankMd5AsEmptyExpectedMd5() {
        withDatabase { connection ->
            insertRow(
                connection = connection,
                key = "K_NULL",
                isDeleted = 0,
                version = 3L,
                filename = "Paper.pdf",
                md5 = null
            )
            insertRow(
                connection = connection,
                key = "K_EMPTY",
                isDeleted = 0,
                version = 3L,
                filename = "Paper.pdf",
                md5 = ""
            )
            insertRow(
                connection = connection,
                key = "K_ABC",
                isDeleted = 0,
                version = 3L,
                filename = "Paper.pdf",
                md5 = "abc",
                localCachePath = "/old/abc.pdf",
                remoteETag = "\"old-abc\"",
                cachedSizeBytes = 7L,
                lastOpenedAt = 70L
            )

            val nullMd5Updated = applyUpdate(
                connection = connection,
                localCachePath = "/c/null.pdf",
                remoteETag = "\"e-null\"",
                cachedSizeBytes = 10L,
                lastOpenedAt = 100L,
                attachmentKey = "K_NULL",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = ""
            )
            assertEquals(1, nullMd5Updated)
            val nullRow = readRow(connection, "K_NULL")!!
            assertEquals("/c/null.pdf", nullRow.localCachePath)
            assertEquals("\"e-null\"", nullRow.remoteETag)
            assertEquals(10L, nullRow.cachedSizeBytes)
            assertEquals(100L, nullRow.lastOpenedAt)

            val emptyMd5Updated = applyUpdate(
                connection = connection,
                localCachePath = "/c/empty.pdf",
                remoteETag = "\"e-empty\"",
                cachedSizeBytes = 20L,
                lastOpenedAt = 200L,
                attachmentKey = "K_EMPTY",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = ""
            )
            assertEquals(1, emptyMd5Updated)
            val emptyRow = readRow(connection, "K_EMPTY")!!
            assertEquals("/c/empty.pdf", emptyRow.localCachePath)
            assertEquals("\"e-empty\"", emptyRow.remoteETag)
            assertEquals(20L, emptyRow.cachedSizeBytes)
            assertEquals(200L, emptyRow.lastOpenedAt)

            val abcBefore = readRow(connection, "K_ABC")!!
            val abcUpdated = applyUpdate(
                connection = connection,
                localCachePath = "/c/abc.pdf",
                remoteETag = "\"e-abc\"",
                cachedSizeBytes = 30L,
                lastOpenedAt = 300L,
                attachmentKey = "K_ABC",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = ""
            )
            assertEquals(0, abcUpdated)
            assertEquals(abcBefore, readRow(connection, "K_ABC"))
        }
    }

    @Test
    fun conditionalUpdateMatchesMd5CaseInsensitivelyAgainstLowercaseExpected() {
        withDatabase { connection ->
            insertRow(
                connection = connection,
                key = "K1",
                isDeleted = 0,
                version = 3L,
                filename = "Paper.pdf",
                md5 = "ABCDEF0123456789ABCDEF0123456789"
            )

            val updated = applyUpdate(
                connection = connection,
                localCachePath = "/c/Paper.pdf",
                remoteETag = "\"e-case\"",
                cachedSizeBytes = 59L,
                lastOpenedAt = 1_000L,
                attachmentKey = "K1",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = "abcdef0123456789abcdef0123456789"
            )

            assertEquals(1, updated)
            val row = readRow(connection, "K1")!!
            assertEquals("/c/Paper.pdf", row.localCachePath)
            assertEquals("\"e-case\"", row.remoteETag)
            assertEquals(59L, row.cachedSizeBytes)
            assertEquals(1_000L, row.lastOpenedAt)
            assertEquals("ABCDEF0123456789ABCDEF0123456789", row.md5)
        }
    }

    @Test
    fun conditionalUpdateMatchesMd5WithSurroundingWhitespaceAfterTrim() {
        withDatabase { connection ->
            insertRow(
                connection = connection,
                key = "K_SPACED",
                isDeleted = 0,
                version = 3L,
                filename = "Paper.pdf",
                md5 = "  ABCDEF0123456789  "
            )
            insertRow(
                connection = connection,
                key = "K_BLANK",
                isDeleted = 0,
                version = 3L,
                filename = "Paper.pdf",
                md5 = "   "
            )

            val spacedUpdated = applyUpdate(
                connection = connection,
                localCachePath = "/c/spaced.pdf",
                remoteETag = "\"e-spaced\"",
                cachedSizeBytes = 20L,
                lastOpenedAt = 200L,
                attachmentKey = "K_SPACED",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = "abcdef0123456789"
            )
            assertEquals(1, spacedUpdated)
            val spacedRow = readRow(connection, "K_SPACED")!!
            assertEquals("/c/spaced.pdf", spacedRow.localCachePath)
            assertEquals("\"e-spaced\"", spacedRow.remoteETag)
            assertEquals(20L, spacedRow.cachedSizeBytes)
            assertEquals(200L, spacedRow.lastOpenedAt)

            val blankUpdated = applyUpdate(
                connection = connection,
                localCachePath = "/c/blank.pdf",
                remoteETag = "\"e-blank\"",
                cachedSizeBytes = 30L,
                lastOpenedAt = 300L,
                attachmentKey = "K_BLANK",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = ""
            )
            assertEquals(1, blankUpdated)
            val blankRow = readRow(connection, "K_BLANK")!!
            assertEquals("/c/blank.pdf", blankRow.localCachePath)
            assertEquals("\"e-blank\"", blankRow.remoteETag)
            assertEquals(30L, blankRow.cachedSizeBytes)
            assertEquals(300L, blankRow.lastOpenedAt)
        }
    }

    @Test
    fun conditionalUpdateReturnsZeroForVersionBumpRenameDeleteAndMissingRow() {
        withDatabase { connection ->
            insertRow(
                connection = connection,
                key = "K_VERSION",
                isDeleted = 0,
                version = 4L,
                filename = "Paper.pdf",
                md5 = MD5,
                localCachePath = "/old/version.pdf",
                remoteETag = "\"old-version\"",
                cachedSizeBytes = 11L,
                lastOpenedAt = 101L
            )
            insertRow(
                connection = connection,
                key = "K_FILENAME",
                isDeleted = 0,
                version = 3L,
                filename = "Renamed.pdf",
                md5 = MD5,
                localCachePath = "/old/filename.pdf",
                remoteETag = "\"old-filename\"",
                cachedSizeBytes = 12L,
                lastOpenedAt = 102L
            )
            insertRow(
                connection = connection,
                key = "K_DELETED",
                isDeleted = 1,
                version = 3L,
                filename = "Paper.pdf",
                md5 = MD5,
                localCachePath = "/old/deleted.pdf",
                remoteETag = "\"old-deleted\"",
                cachedSizeBytes = 13L,
                lastOpenedAt = 103L
            )

            val versionBefore = readRow(connection, "K_VERSION")!!
            val versionResult = applyUpdate(
                connection = connection,
                localCachePath = "/new/Paper.pdf",
                remoteETag = "\"new\"",
                cachedSizeBytes = 59L,
                lastOpenedAt = 999L,
                attachmentKey = "K_VERSION",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = MD5
            )
            assertEquals(0, versionResult)
            assertEquals(versionBefore, readRow(connection, "K_VERSION"))

            val filenameBefore = readRow(connection, "K_FILENAME")!!
            val filenameResult = applyUpdate(
                connection = connection,
                localCachePath = "/new/Paper.pdf",
                remoteETag = "\"new\"",
                cachedSizeBytes = 59L,
                lastOpenedAt = 999L,
                attachmentKey = "K_FILENAME",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = MD5
            )
            assertEquals(0, filenameResult)
            assertEquals(filenameBefore, readRow(connection, "K_FILENAME"))

            val deletedBefore = readRow(connection, "K_DELETED")!!
            val deletedResult = applyUpdate(
                connection = connection,
                localCachePath = "/new/Paper.pdf",
                remoteETag = "\"new\"",
                cachedSizeBytes = 59L,
                lastOpenedAt = 999L,
                attachmentKey = "K_DELETED",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = MD5
            )
            assertEquals(0, deletedResult)
            assertEquals(deletedBefore, readRow(connection, "K_DELETED"))
            assertTrue(deletedBefore.isDeleted == 1)

            val countBefore = rowCount(connection)
            assertNull(readRow(connection, "MISSING"))
            val missingResult = applyUpdate(
                connection = connection,
                localCachePath = "/new/Paper.pdf",
                remoteETag = "\"new\"",
                cachedSizeBytes = 59L,
                lastOpenedAt = 999L,
                attachmentKey = "MISSING",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = MD5
            )
            assertEquals(0, missingResult)
            assertNull(readRow(connection, "MISSING"))
            assertEquals(countBefore, rowCount(connection))
            assertEquals(3, rowCount(connection))
        }
    }

    @Test
    fun conditionalUpdateReturnsZeroForMd5Change() {
        withDatabase { connection ->
            val newMd5 = "11111111111111111111111111111111"
            insertRow(
                connection = connection,
                key = "K1",
                isDeleted = 0,
                version = 3L,
                filename = "Paper.pdf",
                md5 = newMd5,
                localCachePath = "/old/Paper.pdf",
                remoteETag = "\"old\"",
                cachedSizeBytes = 5L,
                lastOpenedAt = 50L
            )
            val before = readRow(connection, "K1")!!

            val updated = applyUpdate(
                connection = connection,
                localCachePath = "/new/Paper.pdf",
                remoteETag = "\"new\"",
                cachedSizeBytes = 59L,
                lastOpenedAt = 900L,
                attachmentKey = "K1",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = MD5
            )

            assertEquals(0, updated)
            assertEquals(before, readRow(connection, "K1"))
        }
    }

    @Test
    fun conditionalUpdateKeepsRecordedLastOpenedAtWhenPassedZero() {
        withDatabase { connection ->
            insertRow(
                connection = connection,
                key = "K1",
                isDeleted = 0,
                version = 3L,
                filename = "Paper.pdf",
                md5 = MD5,
                localCachePath = "/old/Paper.pdf",
                remoteETag = "\"old\"",
                cachedSizeBytes = 5L,
                lastOpenedAt = 500L
            )

            val kept = applyUpdate(
                connection = connection,
                localCachePath = "/c/Paper.pdf",
                remoteETag = "\"e1\"",
                cachedSizeBytes = 59L,
                lastOpenedAt = 0L,
                attachmentKey = "K1",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = MD5
            )
            assertEquals(1, kept)
            val afterZero = readRow(connection, "K1")!!
            assertEquals(500L, afterZero.lastOpenedAt)
            assertEquals("/c/Paper.pdf", afterZero.localCachePath)
            assertEquals("\"e1\"", afterZero.remoteETag)
            assertEquals(59L, afterZero.cachedSizeBytes)

            val replaced = applyUpdate(
                connection = connection,
                localCachePath = "/c/Paper2.pdf",
                remoteETag = "\"e2\"",
                cachedSizeBytes = 60L,
                lastOpenedAt = 700L,
                attachmentKey = "K1",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = MD5
            )
            assertEquals(1, replaced)
            val afterSevenHundred = readRow(connection, "K1")!!
            assertEquals(700L, afterSevenHundred.lastOpenedAt)
            assertEquals("/c/Paper2.pdf", afterSevenHundred.localCachePath)
        }
    }

    @Test
    fun conditionalUpdateWritesAllCacheColumnsWhenMatched() {
        withDatabase { connection ->
            insertRow(
                connection = connection,
                key = "K1",
                isDeleted = 0,
                version = 3L,
                filename = "Paper.pdf",
                md5 = MD5,
                localCachePath = "/old/Paper.pdf",
                remoteETag = "\"old-etag\"",
                cachedSizeBytes = 1L,
                lastOpenedAt = 1L
            )

            val updated = applyUpdate(
                connection = connection,
                localCachePath = "/new/Paper.pdf",
                remoteETag = "\"new-etag\"",
                cachedSizeBytes = 77L,
                lastOpenedAt = 9_000L,
                attachmentKey = "K1",
                expectedVersion = 3L,
                expectedFilename = "Paper.pdf",
                expectedMd5 = MD5
            )

            assertEquals(1, updated)
            val row = readRow(connection, "K1")!!
            assertEquals("/new/Paper.pdf", row.localCachePath)
            assertEquals("\"new-etag\"", row.remoteETag)
            assertEquals(77L, row.cachedSizeBytes)
            assertEquals(9_000L, row.lastOpenedAt)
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
                    "CREATE TABLE attachments (`key` TEXT PRIMARY KEY, " +
                        "isDeleted INTEGER NOT NULL DEFAULT 0, " +
                        "version INTEGER NOT NULL DEFAULT 0, " +
                        "filename TEXT NOT NULL DEFAULT '', " +
                        "md5 TEXT, " +
                        "localCachePath TEXT, " +
                        "remoteETag TEXT, " +
                        "cachedSizeBytes INTEGER NOT NULL DEFAULT 0, " +
                        "lastOpenedAt INTEGER NOT NULL DEFAULT 0)"
                )
            }
            block(connection)
        }
    }

    private fun insertRow(
        connection: Connection,
        key: String,
        isDeleted: Int = 0,
        version: Long = 0L,
        filename: String = "",
        md5: String? = null,
        localCachePath: String? = null,
        remoteETag: String? = null,
        cachedSizeBytes: Long = 0L,
        lastOpenedAt: Long = 0L
    ) {
        connection.prepareStatement(
            "INSERT INTO attachments (`key`, isDeleted, version, filename, md5, " +
                "localCachePath, remoteETag, cachedSizeBytes, lastOpenedAt) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setInt(2, isDeleted)
            statement.setLong(3, version)
            statement.setString(4, filename)
            if (md5 == null) statement.setNull(5, Types.VARCHAR) else statement.setString(5, md5)
            if (localCachePath == null) {
                statement.setNull(6, Types.VARCHAR)
            } else {
                statement.setString(6, localCachePath)
            }
            if (remoteETag == null) {
                statement.setNull(7, Types.VARCHAR)
            } else {
                statement.setString(7, remoteETag)
            }
            statement.setLong(8, cachedSizeBytes)
            statement.setLong(9, lastOpenedAt)
            statement.executeUpdate()
        }
    }

    private fun applyUpdate(
        connection: Connection,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long,
        attachmentKey: String,
        expectedVersion: Long,
        expectedFilename: String,
        expectedMd5: String
    ): Int {
        val sql = LibraryDao.UPDATE_ATTACHMENT_CACHE_IF_IDENTITY_MATCHES_SQL
            .replace(":localCachePath", "?")
            .replace(":remoteETag", "?")
            .replace(":cachedSizeBytes", "?")
            .replace(":lastOpenedAt", "?")
            .replace(":attachmentKey", "?")
            .replace(":expectedVersion", "?")
            .replace(":expectedFilename", "?")
            .replace(":expectedMd5", "?")
        connection.prepareStatement(sql).use { statement ->
            if (localCachePath == null) {
                statement.setNull(1, Types.VARCHAR)
            } else {
                statement.setString(1, localCachePath)
            }
            if (remoteETag == null) {
                statement.setNull(2, Types.VARCHAR)
            } else {
                statement.setString(2, remoteETag)
            }
            statement.setLong(3, cachedSizeBytes)
            statement.setLong(4, lastOpenedAt)
            statement.setLong(5, lastOpenedAt)
            statement.setString(6, attachmentKey)
            statement.setLong(7, expectedVersion)
            statement.setString(8, expectedFilename)
            statement.setString(9, expectedMd5)
            return statement.executeUpdate()
        }
    }

    private fun readRow(connection: Connection, key: String): StoredRow? {
        connection.prepareStatement(
            "SELECT `key`, isDeleted, version, filename, md5, localCachePath, remoteETag, " +
                "cachedSizeBytes, lastOpenedAt FROM attachments WHERE `key` = ?"
        ).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { resultSet ->
                if (!resultSet.next()) return null
                return StoredRow(
                    key = resultSet.getString("key"),
                    isDeleted = resultSet.getInt("isDeleted"),
                    version = resultSet.getLong("version"),
                    filename = resultSet.getString("filename"),
                    md5 = resultSet.getString("md5"),
                    localCachePath = resultSet.getString("localCachePath"),
                    remoteETag = resultSet.getString("remoteETag"),
                    cachedSizeBytes = resultSet.getLong("cachedSizeBytes"),
                    lastOpenedAt = resultSet.getLong("lastOpenedAt")
                )
            }
        }
    }

    private fun rowCount(connection: Connection): Int {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM attachments").use { resultSet ->
                resultSet.next()
                return resultSet.getInt(1)
            }
        }
    }

    private data class StoredRow(
        val key: String,
        val isDeleted: Int,
        val version: Long,
        val filename: String,
        val md5: String?,
        val localCachePath: String?,
        val remoteETag: String?,
        val cachedSizeBytes: Long,
        val lastOpenedAt: Long
    )

    private companion object {
        const val MD5 = "abcdef0123456789abcdef0123456789"
    }
}
