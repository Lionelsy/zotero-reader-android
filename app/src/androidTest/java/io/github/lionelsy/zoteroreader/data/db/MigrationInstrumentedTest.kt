package io.github.lionelsy.zoteroreader.data.db

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Migration coverage for [AppDatabase] that runs against the **real Android SQLite** engine
 * (framework `SQLiteDatabase` via `SupportSQLiteDatabase`), not Robolectric or a desktop JDBC
 * substitute. It exercises the exact schema versions exported to `app/schemas`
 * (`io.github.lionelsy.zoteroreader.data.db.AppDatabase/1.json` .. `5.json`) through
 * [MigrationTestHelper], which is mounted as androidTest assets by `app/build.gradle.kts`
 * (`androidTest.assets.srcDir("$projectDir/schemas")`).
 *
 * Every supported upgrade path is covered:
 *  - v1 -> v5 (fresh installs from the first release): `MIGRATION_1_2` + `MIGRATION_2_3` +
 *    `MIGRATION_3_4` + `MIGRATION_4_5`
 *  - v2 -> v5: `MIGRATION_2_3` + `MIGRATION_3_4` + `MIGRATION_4_5`
 *  - v3 -> v5: `MIGRATION_3_4` + `MIGRATION_4_5`
 *  - v4 -> v5 (installs already at v4): `MIGRATION_4_5`
 *
 * The assertions pin the guarantees the migrations promise:
 *  - local read state, PDF reading position, cache pointers, bilingual pairs and the manually
 *    maintained `item_fts` rows survive every upgrade; the v4 -> v5 migration only adds the
 *    composite index `index_items_deleted_isTrashed_key` on `items` (`deleted`, `isTrashed`, `key`)
 *    and leaves every table, row and `notindexed=itemKey` declaration untouched,
 *  - the v2/v3 indices exist after the upgrade and the v5 index exists on every path,
 *  - the v5 index serves both FTS keyset paging queries without a temporary B-tree sort,
 *  - ordinary queries (including the production DAO) still read the migrated rows.
 */
@RunWith(AndroidJUnit4::class)
class MigrationInstrumentedTest {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java
    )

    private val appContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun v1ToV5_preservesReadPageCachePointers_andBackfillsFts() {
        val dbName = DATABASE_V1_TO_V5

        helper.createDatabase(dbName, 1).use { legacyDatabase ->
            seedLegacyV1V2Database(legacyDatabase)
        }

        val migrated = helper.runMigrationsAndValidate(
            dbName,
            APP_DATABASE_VERSION,
            true,
            AppDatabase.MIGRATION_1_2,
            AppDatabase.MIGRATION_2_3,
            AppDatabase.MIGRATION_3_4,
            AppDatabase.MIGRATION_4_5
        )
        try {
            assertEquals(APP_DATABASE_VERSION, migrated.version)

            assertUserOwnedStatePreserved(migrated)
            assertFtsBackfilledFromLegacyRows(migrated)
            assertIndicesPresent(migrated, V2_INDICES + V3_INDICES + V5_INDICES)
            assertBilingualPairsTable(migrated)
            assertBasicSqlQueries(migrated)
        } finally {
            migrated.close()
        }

        // Open through the same Room configuration the app uses. This re-checks the schema
        // identity hash written by the migration and runs the production DAO queries.
        assertProductionDaoReadsMigratedRows(dbName)
    }

    @Test
    fun v2ToV5_rebuildsFtsWithoutStaleRows_andPreservesUserState() {
        val dbName = DATABASE_V2_TO_V5

        helper.createDatabase(dbName, 2).use { legacyDatabase ->
            seedLegacyV1V2Database(legacyDatabase)
            // v2 already had a manually maintained item_fts table. Leave a stale row behind:
            // MIGRATION_2_3 must DROP and refill it, so this token must not survive.
            legacyDatabase.execSQL(
                "INSERT INTO item_fts (" +
                    "itemKey, title, creatorsSummary, publicationTitle, abstractNote, " +
                    "tagsText, notesText) VALUES (?, ?, '', '', '', '', '')",
                arrayOf<Any?>(STALE_FTS_ITEM_KEY, STALE_FTS_TOKEN)
            )
            assertEquals(1L, legacyDatabase.longValue("SELECT COUNT(*) FROM item_fts"))
        }

        val migrated = helper.runMigrationsAndValidate(
            dbName,
            APP_DATABASE_VERSION,
            true,
            AppDatabase.MIGRATION_2_3,
            AppDatabase.MIGRATION_3_4,
            AppDatabase.MIGRATION_4_5
        )
        try {
            assertEquals(APP_DATABASE_VERSION, migrated.version)

            assertUserOwnedStatePreserved(migrated)
            // The stale v2 FTS row is gone and only active v3 items were re-indexed.
            assertEquals(1L, migrated.longValue("SELECT COUNT(*) FROM item_fts"))
            assertEquals(
                0L,
                migrated.longValue(
                    "SELECT COUNT(*) FROM item_fts WHERE item_fts MATCH ?",
                    STALE_FTS_TOKEN
                )
            )
            assertFtsBackfilledFromLegacyRows(migrated)
            assertIndicesPresent(migrated, V2_INDICES + V3_INDICES + V5_INDICES)
            assertBilingualPairsTable(migrated)
            assertBasicSqlQueries(migrated)
        } finally {
            migrated.close()
        }
    }

    @Test
    fun v3ToV5_addsThePairTableAndRebuildsFtsWithCreatorsText() {
        val dbName = DATABASE_V3_TO_V5

        helper.createDatabase(dbName, 3).use { legacyDatabase ->
            seedLegacyV1V2Database(legacyDatabase)
            // A v3 database already has the FTS row MIGRATION_2_3 backfilled. MIGRATION_3_4
            // recreates the table with creatorsText, so the refill from the same seeded local
            // data replaces this row (the ordinary queries below still need it).
            legacyDatabase.execSQL(
                "INSERT INTO item_fts (" +
                    "itemKey, title, creatorsSummary, publicationTitle, abstractNote, " +
                    "tagsText, notesText) VALUES (?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(
                    ITEM_KEY,
                    "Deep Reading",
                    "Ada Lovelace",
                    "Journal of Migrations",
                    "abstracttoken",
                    "alpha beta",
                    "Research note noteonlytoken"
                )
            )
        }

        val migrated = helper.runMigrationsAndValidate(
            dbName,
            APP_DATABASE_VERSION,
            true,
            AppDatabase.MIGRATION_3_4,
            AppDatabase.MIGRATION_4_5
        )
        try {
            assertEquals(APP_DATABASE_VERSION, migrated.version)

            assertUserOwnedStatePreserved(migrated)
            assertIndicesPresent(migrated, V2_INDICES + V3_INDICES + V5_INDICES)
            assertItemsPagingIndexShape(migrated)
            assertBilingualPairsTable(migrated)
            assertBasicSqlQueries(migrated)
            assertEquals(
                "creatorsText is filled by the one-time post-startup rebuild, not by SQL",
                "",
                migrated.stringValue("SELECT creatorsText FROM item_fts WHERE itemKey = ?", ITEM_KEY)
            )

            // A one-sided manual choice is valid at v4: the missing side is simply null.
            migrated.execSQL(
                "INSERT INTO bilingual_pairs (`itemKey`, `originalAttachmentKey`, `bilingualAttachmentKey`) " +
                    "VALUES (?, ?, NULL)",
                arrayOf<Any?>(ITEM_KEY, ATTACHMENT_KEY)
            )
            assertEquals(
                1L,
                migrated.longValue(
                    "SELECT COUNT(*) FROM bilingual_pairs " +
                        "WHERE `itemKey` = ? AND `originalAttachmentKey` = ? " +
                        "AND `bilingualAttachmentKey` IS NULL",
                    ITEM_KEY,
                    ATTACHMENT_KEY
                )
            )
        } finally {
            migrated.close()
        }
    }

    @Test
    fun v4ToV5_addsTheCompositePagingIndexAndPreservesRows() {
        val dbName = DATABASE_V4_TO_V5

        helper.createDatabase(dbName, 4).use { legacyDatabase ->
            seedLegacyV1V2Database(legacyDatabase)
            // v4 already has creatorsText and the local pair table. Seed both so the index-only
            // v5 migration is proven not to drop, recreate or refill either of them.
            legacyDatabase.execSQL(
                "INSERT INTO item_fts (itemKey, title, creatorsSummary, creatorsText, " +
                    "publicationTitle, abstractNote, tagsText, notesText) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(
                    ITEM_KEY,
                    "Deep Reading",
                    "Ada Lovelace",
                    "",
                    "Journal of Migrations",
                    "abstracttoken " + "A".repeat(FTS_ABSTRACT_CAP - "abstracttoken ".length),
                    "alpha beta",
                    "Research note noteonlytoken"
                )
            )
            legacyDatabase.execSQL(
                "INSERT INTO bilingual_pairs (`itemKey`, `originalAttachmentKey`, `bilingualAttachmentKey`) " +
                    "VALUES (?, ?, NULL)",
                arrayOf<Any?>(ITEM_KEY, ATTACHMENT_KEY)
            )
            legacyDatabase.execSQL(
                "INSERT INTO bilingual_pairs (`itemKey`, `originalAttachmentKey`, `bilingualAttachmentKey`) " +
                    "VALUES (?, NULL, ?)",
                arrayOf<Any?>(TRASHED_ITEM_KEY, SECOND_ATTACHMENT_KEY)
            )
        }

        val migrated = helper.runMigrationsAndValidate(
            dbName,
            APP_DATABASE_VERSION,
            true,
            AppDatabase.MIGRATION_4_5
        )
        try {
            assertEquals(APP_DATABASE_VERSION, migrated.version)
            assertEquals(5, migrated.version)

            assertUserOwnedStatePreserved(migrated)
            assertFtsBackfilledFromLegacyRows(migrated)
            assertIndicesPresent(migrated, V2_INDICES + V3_INDICES + V5_INDICES)
            assertItemsPagingIndexShape(migrated)
            assertBilingualPairsTable(migrated, expectedRows = 2L)
            assertEquals(
                ATTACHMENT_KEY,
                migrated.stringValue(
                    "SELECT originalAttachmentKey FROM bilingual_pairs WHERE `itemKey` = ?",
                    ITEM_KEY
                )
            )
            assertEquals(
                SECOND_ATTACHMENT_KEY,
                migrated.stringValue(
                    "SELECT bilingualAttachmentKey FROM bilingual_pairs WHERE `itemKey` = ?",
                    TRASHED_ITEM_KEY
                )
            )

            // Real Android SQLite must use the new index for both FTS paging queries on a
            // non-trivial active set; the synthetic rows are removed before the library checks.
            seedPagingIndexRows(migrated)
            assertFtsPagingQueriesAvoidTemporaryBTree(migrated)
            migrated.execSQL("DELETE FROM items WHERE `key` LIKE 'PV5-%'")
            assertEquals(3L, migrated.longValue("SELECT COUNT(*) FROM items"))

            assertBasicSqlQueries(migrated)
        } finally {
            migrated.close()
        }

        assertProductionDaoReadsMigratedRows(dbName)
    }

    // ---------------------------------------------------------------------------------------
    // Legacy (v1 / v2 share the same columns) data seeding
    // ---------------------------------------------------------------------------------------

    /**
     * Seeds one readable/cached item with a PDF, two active notes (one blank), one deleted note,
     * two tags inserted out of order, plus one trashed and one deleted item. The two latter items
     * must never reach `item_fts`.
     */
    private fun seedLegacyV1V2Database(db: SupportSQLiteDatabase) {
        // Deliberately uses a key starting with "Q" so a prefix query can prove `itemKey` is
        // excluded from the FTS index after the v2 -> v3 rebuild.
        insertItem(
            db = db,
            key = ITEM_KEY,
            title = "Deep Reading",
            creatorsSummary = "Ada Lovelace",
            publicationTitle = "Journal of Migrations",
            abstractNote = "abstracttoken " + "A".repeat(ABSTRACT_TRUNCATION_SENTINEL_LENGTH),
            dateAdded = "2024-01-02T03:04:05Z",
            isRead = true,
            lastReadAt = LAST_READ_AT,
            hasPdfAttachment = true,
            hasBilingualDualPdf = true,
            hasCachedPdf = true
        )
        insertItem(
            db = db,
            key = TRASHED_ITEM_KEY,
            title = "Trashed paper",
            dateAdded = "2024-01-03T00:00:00Z",
            isTrashed = true
        )
        insertItem(
            db = db,
            key = DELETED_ITEM_KEY,
            title = "Deleted paper",
            dateAdded = "2024-01-04T00:00:00Z",
            deleted = true
        )

        insertAttachment(
            db = db,
            key = ATTACHMENT_KEY,
            parentItemKey = ITEM_KEY,
            filename = "$ITEM_KEY.pdf",
            localCachePath = CACHE_PATH,
            remoteETag = REMOTE_ETAG,
            cachedSizeBytes = CACHED_SIZE_BYTES,
            lastOpenedAt = LAST_OPENED_AT,
            lastReadPage = LAST_READ_PAGE,
            totalPages = TOTAL_PAGES,
            isBilingualDual = true
        )

        insertNote(db, NOTE_KEY, ITEM_KEY, "Research note", "noteonlytoken", isDeleted = false)
        insertNote(db, BLANK_NOTE_KEY, ITEM_KEY, "", "", isDeleted = false)
        insertNote(db, DELETED_NOTE_KEY, ITEM_KEY, "Hidden", "deletednotetoken", isDeleted = true)

        // Inserted reverse-alphabetically on purpose: MIGRATION_2_3 must order by (itemKey, tag)
        // so the backfilled tagsText matches LibraryDao.buildFtsEntries ("alpha beta").
        insertTag(db, ITEM_KEY, "beta", isAutomatic = false)
        insertTag(db, ITEM_KEY, "alpha", isAutomatic = false)
        insertTag(db, TRASHED_ITEM_KEY, "trashedtag", isAutomatic = true)

        db.execSQL(
            "INSERT INTO collections (`key`, name, parentKey, version, isDeleted) " +
                "VALUES (?, ?, NULL, 1, 0)",
            arrayOf<Any?>(COLLECTION_KEY, "Migration Collection")
        )
        db.execSQL(
            "INSERT INTO item_collections (itemKey, collectionKey) VALUES (?, ?)",
            arrayOf<Any?>(ITEM_KEY, COLLECTION_KEY)
        )
    }

    private fun insertItem(
        db: SupportSQLiteDatabase,
        key: String,
        title: String,
        dateAdded: String,
        creatorsSummary: String = "",
        publicationTitle: String = "",
        abstractNote: String = "",
        isRead: Boolean = false,
        lastReadAt: Long = 0L,
        deleted: Boolean = false,
        isTrashed: Boolean = false,
        hasPdfAttachment: Boolean = false,
        hasBilingualDualPdf: Boolean = false,
        hasCachedPdf: Boolean = false
    ) {
        db.execSQL(
            """
            INSERT INTO items (
                `key`, itemType, title, creatorsJson, creatorsSummary, `date`, year,
                publicationTitle, doi, url, abstractNote, extra, citationKey, volume, issue,
                pages, publisher, dateAdded, dateModified, version, deleted, isTrashed,
                isRead, lastReadAt, hasPdfAttachment, hasBilingualDualPdf, hasCachedPdf
            ) VALUES (
                ?, 'journalArticle', ?, '[]', ?, '', '', ?, '', '', ?, '', '', '', '', '', '',
                ?, ?, 1, ?, ?, ?, ?, ?, ?, ?
            )
            """.trimIndent(),
            arrayOf<Any?>(
                key,
                title,
                creatorsSummary,
                publicationTitle,
                abstractNote,
                dateAdded,
                dateAdded,
                if (deleted) 1 else 0,
                if (isTrashed) 1 else 0,
                if (isRead) 1 else 0,
                lastReadAt,
                if (hasPdfAttachment) 1 else 0,
                if (hasBilingualDualPdf) 1 else 0,
                if (hasCachedPdf) 1 else 0
            )
        )
    }

    private fun insertAttachment(
        db: SupportSQLiteDatabase,
        key: String,
        parentItemKey: String,
        filename: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long,
        lastReadPage: Int,
        totalPages: Int,
        isBilingualDual: Boolean
    ) {
        db.execSQL(
            """
            INSERT INTO attachments (
                `key`, parentItemKey, title, filename, contentType, linkMode, md5, mtime,
                tagsJson, isBilingualDual, localCachePath, remoteETag, cachedSizeBytes,
                lastOpenedAt, lastReadPage, totalPages, version, isDeleted
            ) VALUES (
                ?, ?, ?, ?, 'application/pdf', 'imported_file', NULL, NULL,
                '[]', ?, ?, ?, ?, ?, ?, ?, 1, 0
            )
            """.trimIndent(),
            arrayOf<Any?>(
                key,
                parentItemKey,
                filename,
                filename,
                if (isBilingualDual) 1 else 0,
                localCachePath,
                remoteETag,
                cachedSizeBytes,
                lastOpenedAt,
                lastReadPage,
                totalPages
            )
        )
    }

    private fun insertNote(
        db: SupportSQLiteDatabase,
        key: String,
        parentItemKey: String,
        title: String,
        plainText: String,
        isDeleted: Boolean
    ) {
        db.execSQL(
            """
            INSERT INTO notes (
                `key`, parentItemKey, title, htmlContent, plainText, dateAdded, dateModified,
                version, isDeleted
            ) VALUES (?, ?, ?, ?, ?, '2024-02-01T00:00:00Z', '2024-02-01T00:00:00Z', 1, ?)
            """.trimIndent(),
            arrayOf<Any?>(key, parentItemKey, title, "<p>$plainText</p>", plainText, if (isDeleted) 1 else 0)
        )
    }

    private fun insertTag(
        db: SupportSQLiteDatabase,
        itemKey: String,
        tag: String,
        isAutomatic: Boolean
    ) {
        db.execSQL(
            "INSERT INTO item_tags (itemKey, tag, isAutomatic) VALUES (?, ?, ?)",
            arrayOf<Any?>(itemKey, tag, if (isAutomatic) 1 else 0)
        )
    }

    // ---------------------------------------------------------------------------------------
    // Assertions
    // ---------------------------------------------------------------------------------------

    private fun assertUserOwnedStatePreserved(db: SupportSQLiteDatabase) {
        db.query(
            """
            SELECT isRead, lastReadAt, hasPdfAttachment, hasBilingualDualPdf, hasCachedPdf
            FROM items WHERE `key` = ?
            """.trimIndent(),
            arrayOf<Any?>(ITEM_KEY)
        ).use { cursor ->
            assertTrue("Migrated item row is missing", cursor.moveToFirst())
            assertEquals(1, cursor.getInt(cursor.getColumnIndexOrThrow("isRead")))
            assertEquals(LAST_READ_AT, cursor.getLong(cursor.getColumnIndexOrThrow("lastReadAt")))
            assertEquals(1, cursor.getInt(cursor.getColumnIndexOrThrow("hasPdfAttachment")))
            assertEquals(1, cursor.getInt(cursor.getColumnIndexOrThrow("hasBilingualDualPdf")))
            assertEquals(1, cursor.getInt(cursor.getColumnIndexOrThrow("hasCachedPdf")))
        }

        db.query(
            """
            SELECT lastReadPage, totalPages, localCachePath, remoteETag, cachedSizeBytes,
                   lastOpenedAt, isBilingualDual
            FROM attachments WHERE `key` = ?
            """.trimIndent(),
            arrayOf<Any?>(ATTACHMENT_KEY)
        ).use { cursor ->
            assertTrue("Migrated attachment row is missing", cursor.moveToFirst())
            assertEquals(LAST_READ_PAGE, cursor.getInt(cursor.getColumnIndexOrThrow("lastReadPage")))
            assertEquals(TOTAL_PAGES, cursor.getInt(cursor.getColumnIndexOrThrow("totalPages")))
            assertEquals(CACHE_PATH, cursor.getString(cursor.getColumnIndexOrThrow("localCachePath")))
            assertEquals(REMOTE_ETAG, cursor.getString(cursor.getColumnIndexOrThrow("remoteETag")))
            assertEquals(CACHED_SIZE_BYTES, cursor.getLong(cursor.getColumnIndexOrThrow("cachedSizeBytes")))
            assertEquals(LAST_OPENED_AT, cursor.getLong(cursor.getColumnIndexOrThrow("lastOpenedAt")))
            assertEquals(1, cursor.getInt(cursor.getColumnIndexOrThrow("isBilingualDual")))
        }

        // Nothing was deleted or duplicated by either migration.
        assertEquals(3L, db.longValue("SELECT COUNT(*) FROM items"))
        assertEquals(3L, db.longValue("SELECT COUNT(*) FROM notes"))
        assertEquals(1L, db.longValue("SELECT COUNT(*) FROM attachments"))
        assertEquals(3L, db.longValue("SELECT COUNT(*) FROM item_tags"))
        assertEquals(1L, db.longValue("SELECT COUNT(*) FROM collections"))
        assertEquals(1L, db.longValue("SELECT COUNT(*) FROM item_collections"))
        assertEquals(1L, db.longValue("SELECT isTrashed FROM items WHERE `key` = ?", TRASHED_ITEM_KEY))
        assertEquals(1L, db.longValue("SELECT deleted FROM items WHERE `key` = ?", DELETED_ITEM_KEY))
    }

    private fun assertFtsBackfilledFromLegacyRows(db: SupportSQLiteDatabase) {
        // Only the single active item is indexed; the trashed and deleted items are not.
        assertEquals(1L, db.longValue("SELECT COUNT(*) FROM item_fts"))
        assertEquals(
            "Deep Reading",
            db.stringValue("SELECT title FROM item_fts WHERE itemKey = ?", ITEM_KEY)
        )

        // Title, tag and note text were all copied from the pre-migration rows.
        assertEquals(ITEM_KEY, db.stringValue("SELECT itemKey FROM item_fts WHERE item_fts MATCH 'deep*'"))
        assertEquals(ITEM_KEY, db.stringValue("SELECT itemKey FROM item_fts WHERE item_fts MATCH 'alpha'"))
        assertEquals(
            ITEM_KEY,
            db.stringValue("SELECT itemKey FROM item_fts WHERE item_fts MATCH 'noteonlytoken'")
        )

        // Deleted notes, blank notes and trashed items must not be indexed.
        assertEquals(
            0L,
            db.longValue("SELECT COUNT(*) FROM item_fts WHERE item_fts MATCH 'deletednotetoken'")
        )
        assertEquals(
            0L,
            db.longValue("SELECT COUNT(*) FROM item_fts WHERE item_fts MATCH 'trashedtag'")
        )

        // Deterministic concatenation order, byte-for-byte what LibraryDao.buildFtsEntries emits.
        assertEquals(
            "alpha beta",
            db.stringValue("SELECT tagsText FROM item_fts WHERE itemKey = ?", ITEM_KEY)
        )
        assertEquals(
            "Research note noteonlytoken",
            db.stringValue("SELECT notesText FROM item_fts WHERE itemKey = ?", ITEM_KEY)
        )

        // MIGRATION_2_3 caps the abstract at 8,000 characters.
        assertEquals(
            FTS_ABSTRACT_CAP.toLong(),
            db.longValue("SELECT LENGTH(abstractNote) FROM item_fts WHERE itemKey = ?", ITEM_KEY)
        )

        // itemKey is declared `notindexed`: a prefix that would match the key when indexed must
        // not return the row. The title prefix above proves MATCH itself works on this table.
        assertEquals(
            0L,
            db.longValue("SELECT COUNT(*) FROM item_fts WHERE item_fts MATCH 'qkey*'")
        )
    }

    private fun assertIndicesPresent(db: SupportSQLiteDatabase, indexNames: List<String>) {
        indexNames.forEach { indexName ->
            assertEquals(
                "Migration did not create index $indexName",
                1L,
                db.longValue(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = ?",
                    indexName
                )
            )
        }
    }

    private fun assertItemsPagingIndexShape(db: SupportSQLiteDatabase) {
        val columns = mutableListOf<String>()
        db.query("PRAGMA index_info(`index_items_deleted_isTrashed_key`)").use { cursor ->
            while (cursor.moveToNext()) {
                columns += cursor.getString(cursor.getColumnIndexOrThrow("name"))
            }
        }
        assertEquals(listOf("deleted", "isTrashed", "key"), columns)
        var seen = false
        db.query("PRAGMA index_list(`items`)").use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow("name")
            val uniqueColumn = cursor.getColumnIndexOrThrow("unique")
            val partialColumn = cursor.getColumnIndexOrThrow("partial")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameColumn) == "index_items_deleted_isTrashed_key") {
                    seen = true
                    assertEquals(0, cursor.getInt(uniqueColumn))
                    assertEquals(0, cursor.getInt(partialColumn))
                }
            }
        }
        assertTrue("PRAGMA index_list(items) must contain the v5 paging index", seen)
    }

    private fun seedPagingIndexRows(db: SupportSQLiteDatabase) {
        db.beginTransaction()
        try {
            for (i in 0 until 240) {
                val key = "PV5-%04d".format((i * 37) % 240)
                insertItem(db, key, "Paging $key", "2024-01-01T00:00:00Z")
            }
            for (i in 0 until 20) {
                insertItem(db, "PV5-D%02d".format(i), "Deleted $i", "2024-01-01T00:00:00Z", deleted = true)
                insertItem(db, "PV5-T%02d".format(i), "Trashed $i", "2024-01-01T00:00:00Z", isTrashed = true)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun assertFtsPagingQueriesAvoidTemporaryBTree(db: SupportSQLiteDatabase) {
        val queries = listOf(
            "FIRST page" to LibraryDao.ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL.replace(":limit", "100"),
            "AFTER_KEY page" to LibraryDao.ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL
                .replace(":afterKey", "'PV5-0000'")
                .replace(":limit", "100")
        )
        for ((label, sql) in queries) {
            val details = mutableListOf<String>()
            db.query("EXPLAIN QUERY PLAN $sql").use { cursor ->
                val detailColumn = cursor.getColumnIndex("detail")
                    .let { if (it >= 0) it else cursor.columnCount - 1 }
                while (cursor.moveToNext()) details += cursor.getString(detailColumn)
            }
            val plan = details.joinToString("\n")
            assertTrue(
                "$label must use index_items_deleted_isTrashed_key, plan was:\n$plan",
                Regex("SEARCH (TABLE )?items USING INDEX index_items_deleted_isTrashed_key").containsMatchIn(plan)
            )
            assertFalse(
                "$label must not use a temporary B-tree, plan was:\n$plan",
                plan.uppercase().contains("USE TEMP B-TREE FOR ORDER BY")
            )
        }
    }

    /**
     * The v4 pair table must accept the entity's shape: a required item key as primary key plus
     * two nullable attachment keys, so the user can store one side before choosing the other.
     */
    private fun assertBilingualPairsTable(db: SupportSQLiteDatabase, expectedRows: Long = 0L) {
        assertEquals(
            "MIGRATION_3_4 did not create bilingual_pairs",
            1L,
            db.longValue(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?",
                "bilingual_pairs"
            )
        )
        val columns = mutableListOf<Triple<String, Boolean, Int>>()
        db.query("PRAGMA table_info(`bilingual_pairs`)").use { cursor ->
            assertTrue("bilingual_pairs has no columns", cursor.moveToFirst())
            do {
                columns += Triple(
                    cursor.getString(cursor.getColumnIndexOrThrow("name")),
                    cursor.getInt(cursor.getColumnIndexOrThrow("notnull")) != 0,
                    cursor.getInt(cursor.getColumnIndexOrThrow("pk"))
                )
            } while (cursor.moveToNext())
        }
        assertEquals(
            listOf(
                Triple("itemKey", true, 1),
                Triple("originalAttachmentKey", false, 0),
                Triple("bilingualAttachmentKey", false, 0)
            ),
            columns
        )
        assertEquals(expectedRows, db.longValue("SELECT COUNT(*) FROM bilingual_pairs"))
    }

    private fun assertBasicSqlQueries(db: SupportSQLiteDatabase) {
        assertEquals(
            1L,
            db.longValue("SELECT COUNT(*) FROM items WHERE deleted = 0 AND isTrashed = 0")
        )
        assertEquals(
            "Deep Reading",
            db.stringValue(
                "SELECT title FROM items WHERE `key` = ? AND deleted = 0 AND isTrashed = 0",
                ITEM_KEY
            )
        )
        assertEquals(
            ITEM_KEY,
            db.stringValue(
                "SELECT items.`key` FROM items " +
                    "JOIN item_fts ON items.`key` = item_fts.itemKey " +
                    "WHERE item_fts MATCH 'noteonlytoken'"
            )
        )
        assertEquals(
            1L,
            db.longValue(
                "SELECT COUNT(*) FROM attachments WHERE parentItemKey = ? AND isDeleted = 0",
                ITEM_KEY
            )
        )
    }

    /**
     * Reopens the migrated file through the production Room stack and runs real DAO queries.
     * Room validates the identity hash again, so this also catches a schema/migration mismatch
     * that `runMigrationsAndValidate` happened to accept.
     */
    private fun assertProductionDaoReadsMigratedRows(dbName: String) {
        val roomDb = Room.databaseBuilder(
            appContext,
            AppDatabase::class.java,
            dbName
        )
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = roomDb.libraryDao()

            val details = runBlocking { dao.getItemCoreDetails(ITEM_KEY) }
            assertNotNull("Room could not read the migrated item", details)
            val itemDetails = checkNotNull(details)
            assertTrue(itemDetails.item.isRead)
            assertEquals(LAST_READ_AT, itemDetails.item.lastReadAt)
            assertEquals(1, itemDetails.attachments.size)
            assertEquals(
                LAST_READ_PAGE,
                itemDetails.attachments.single().attachment.lastReadPage
            )
            assertEquals(
                TOTAL_PAGES,
                itemDetails.attachments.single().attachment.totalPages
            )
            assertEquals(
                CACHE_PATH,
                itemDetails.attachments.single().attachment.localCachePath
            )
            assertEquals(REMOTE_ETAG, itemDetails.attachments.single().attachment.remoteETag)
            assertEquals(CACHED_SIZE_BYTES, itemDetails.attachments.single().attachment.cachedSizeBytes)
            assertEquals(2, itemDetails.tags.size)
            assertEquals(1, itemDetails.collections.size)
            assertEquals(COLLECTION_KEY, itemDetails.collections.single().key)

            // Production search SQL runs against the backfilled FTS table.
            val ftsHits = runBlocking { dao.searchItemsFts("noteonlytoken").first() }
            assertEquals(1, ftsHits.size)
            assertEquals(ITEM_KEY, ftsHits.single().key)

            // The v4 pair table is writable/readable through the production DAO even with one
            // side still unspecified.
            val pair = BilingualPairEntity(
                itemKey = ITEM_KEY,
                originalAttachmentKey = ATTACHMENT_KEY,
                bilingualAttachmentKey = null
            )
            runBlocking { dao.upsertBilingualPair(pair) }
            assertEquals(pair, runBlocking { dao.getBilingualPair(ITEM_KEY) })
            assertEquals(pair, runBlocking { dao.observeBilingualPair(ITEM_KEY).first() })

            assertEquals(1, runBlocking { dao.countActiveItems() })

            // A complete pair is accepted only when both attachment keys are live migrated rows,
            // and clearing the library also clears the stored pair.
            val secondAttachment = AttachmentEntity(
                key = SECOND_ATTACHMENT_KEY,
                parentItemKey = ITEM_KEY,
                title = "Translation",
                filename = "translation.pdf",
                contentType = "application/pdf"
            )
            runBlocking { dao.upsertAttachments(listOf(secondAttachment)) }
            val livePair = BilingualPairEntity(
                itemKey = ITEM_KEY,
                originalAttachmentKey = ATTACHMENT_KEY,
                bilingualAttachmentKey = SECOND_ATTACHMENT_KEY
            )
            assertTrue(runBlocking { dao.upsertBilingualPairIfAttachmentsLive(livePair) })
            assertEquals(livePair, runBlocking { dao.getBilingualPair(ITEM_KEY) })

            val missingSidePair = BilingualPairEntity(
                itemKey = ITEM_KEY,
                originalAttachmentKey = ATTACHMENT_KEY,
                bilingualAttachmentKey = "MISSING01"
            )
            assertFalse(runBlocking { dao.upsertBilingualPairIfAttachmentsLive(missingSidePair) })
            assertEquals(livePair, runBlocking { dao.getBilingualPair(ITEM_KEY) })

            runBlocking { dao.clearAllLibraryData() }
            assertNull(runBlocking { dao.getBilingualPair(ITEM_KEY) })
            assertEquals(0, runBlocking { dao.countActiveItems() })
        } finally {
            roomDb.close()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Query helpers (real Android SQLite cursors)
    // ---------------------------------------------------------------------------------------

    private fun SupportSQLiteDatabase.longValue(sql: String, vararg args: Any?): Long =
        query(sql, args).use { cursor ->
            assertTrue("Query returned no rows: $sql", cursor.moveToFirst())
            cursor.getLong(0)
        }

    private fun SupportSQLiteDatabase.stringValue(sql: String, vararg args: Any?): String? =
        query(sql, args).use { cursor ->
            assertTrue("Query returned no rows: $sql", cursor.moveToFirst())
            cursor.getString(0)
        }

    private companion object {
        const val APP_DATABASE_VERSION = 5

        const val DATABASE_V1_TO_V5 = "migration-v1-to-v5-test.db"
        const val DATABASE_V2_TO_V5 = "migration-v2-to-v5-test.db"
        const val DATABASE_V3_TO_V5 = "migration-v3-to-v5-test.db"
        const val DATABASE_V4_TO_V5 = "migration-v4-to-v5-test.db"

        // "QKEY..." so `MATCH 'qkey*'` proves itemKey is not part of the FTS index.
        const val ITEM_KEY = "QKEYITEM"
        const val TRASHED_ITEM_KEY = "TRASHED1"
        const val DELETED_ITEM_KEY = "DELETED1"
        const val ATTACHMENT_KEY = "ATTACH01"
        const val SECOND_ATTACHMENT_KEY = "ATTACH02"
        const val NOTE_KEY = "NOTE0001"
        const val BLANK_NOTE_KEY = "NOTE0002"
        const val DELETED_NOTE_KEY = "NOTE0003"
        const val COLLECTION_KEY = "COLL0001"
        const val STALE_FTS_ITEM_KEY = "STALEFTS"
        const val STALE_FTS_TOKEN = "staletoken"

        const val LAST_READ_AT = 1_700_000_000_000L
        const val LAST_READ_PAGE = 42
        const val TOTAL_PAGES = 320
        const val CACHED_SIZE_BYTES = 123_456L
        const val LAST_OPENED_AT = 1_700_000_100_000L
        const val CACHE_PATH = "/data/user/0/io.github.lionelsy.zoteroreader/files/pdf-cache/QKEYITEM.pdf"
        const val REMOTE_ETAG = "\"etag-abc123\""

        const val ABSTRACT_TRUNCATION_SENTINEL_LENGTH = 8_500
        const val FTS_ABSTRACT_CAP = 8_000

        val V2_INDICES = listOf(
            "index_items_deleted_isTrashed_dateAdded",
            "index_items_isRead_deleted_isTrashed_dateAdded",
            "index_item_tags_isAutomatic_itemKey",
            "index_notes_parentItemKey_isDeleted",
            "index_notes_isDeleted_dateModified"
        )

        val V3_INDICES = listOf(
            "index_notes_parentItemKey_isDeleted_dateModified",
            "index_attachments_parentItemKey_isDeleted_isBilingualDual"
        )

        val V5_INDICES = listOf("index_items_deleted_isTrashed_key")
    }
}
