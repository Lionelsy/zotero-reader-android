package io.github.lionelsy.zoteroreader.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Single source of truth for the Room schema version: both the annotation and open plan use it. */
internal const val APP_DATABASE_SCHEMA_VERSION = 5

@Database(
    entities = [
        CollectionEntity::class,
        ItemEntity::class,
        ItemCollectionCrossRef::class,
        ItemTagEntity::class,
        NoteEntity::class,
        AttachmentEntity::class,
        AnnotationEntity::class,
        ItemFtsEntity::class,
        BilingualPairEntity::class,
        SyncStateEntity::class
    ],
    version = APP_DATABASE_SCHEMA_VERSION,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun libraryDao(): LibraryDao

    /**
     * Truncates the SQLite WAL file after clearing or switching accounts so deleted
     * library content does not linger in `-wal` sidecar files. Must be called outside
     * an active transaction.
     */
    suspend fun walCheckpointTruncate() {
        withContext(Dispatchers.IO) {
            runCatching {
                openHelper.writableDatabase
                    .query("PRAGMA wal_checkpoint(TRUNCATE)")
                    .use { it.moveToFirst() }
            }
        }
    }

    /**
     * Reclaims SQLite freelist pages after wiping all local library data. Must be called
     * outside an active transaction.
     */
    suspend fun vacuum() {
        withContext(Dispatchers.IO) {
            runCatching {
                openHelper.writableDatabase.execSQL("VACUUM")
            }
        }
    }

    companion object {
        internal const val DATABASE_NAME = "zotero_od.db"

        /**
         * Strictly non-destructive schema migration v1 -> v2.
         *
         * Adds composite indexes for large-library list sorting, unread counts, manual tag
         * lookup, and note/parent filtering without altering or dropping any existing table
         * or local-only column (`isRead`, `lastReadAt`, `lastReadPage`, `localCachePath`).
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_items_deleted_isTrashed_dateAdded` " +
                        "ON `items` (`deleted`, `isTrashed`, `dateAdded`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_items_isRead_deleted_isTrashed_dateAdded` " +
                        "ON `items` (`isRead`, `deleted`, `isTrashed`, `dateAdded`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_item_tags_isAutomatic_itemKey` " +
                        "ON `item_tags` (`isAutomatic`, `itemKey`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_notes_parentItemKey_isDeleted` " +
                        "ON `notes` (`parentItemKey`, `isDeleted`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_notes_isDeleted_dateModified` " +
                        "ON `notes` (`isDeleted`, `dateModified`)"
                )
            }
        }

        /**
         * Strictly non-destructive schema migration v2 -> v3.
         *
         * - Adds the composite indexes that keep per-item note lists and the
         *   `hasPdfAttachment`/`hasBilingualDualPdf`/`hasCachedPdf` flag refresh on O(log n)
         *   lookups instead of scanning every note/attachment row.
         * - Recreates the manually maintained `item_fts` table with `notindexed=itemKey`, then
         *   refills it from the existing local data. Rebuilding inside the migration (rather than
         *   lazily after startup) guarantees old papers stay searchable even though incremental
         *   sync no longer performs a full FTS rebuild.
         *
         * No user-owned column (`isRead`, `lastReadAt`, `lastReadPage`, `totalPages`,
         * `localCachePath`, `remoteETag`, ...) is altered. `item_fts` is a derived index only:
         * dropping and refilling it loses no user state.
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_notes_parentItemKey_isDeleted_dateModified` " +
                        "ON `notes` (`parentItemKey`, `isDeleted`, `dateModified`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_attachments_parentItemKey_isDeleted_isBilingualDual` " +
                        "ON `attachments` (`parentItemKey`, `isDeleted`, `isBilingualDual`)"
                )
                db.execSQL("DROP TABLE IF EXISTS `item_fts`")
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `item_fts` USING FTS4(" +
                        "`itemKey` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`creatorsSummary` TEXT NOT NULL, `publicationTitle` TEXT NOT NULL, " +
                        "`abstractNote` TEXT NOT NULL, `tagsText` TEXT NOT NULL, " +
                        "`notesText` TEXT NOT NULL, notindexed=`itemKey`)"
                )
                db.execSQL(
                    "INSERT INTO `item_fts` (" +
                        "`itemKey`, `title`, `creatorsSummary`, `publicationTitle`, " +
                        "`abstractNote`, `tagsText`, `notesText`) " +
                        "SELECT i.`key`, i.title, i.creatorsSummary, i.publicationTitle, " +
                        "SUBSTR(i.abstractNote, 1, 8000), " +
                        // The derived tables force a deterministic concat order identical to the
                        // Kotlin builder (`FtsRebuildEngine.buildFtsEntries`: tags by (itemKey, tag),
                        // notes by (parentItemKey, rowid)). Without it SQLite may emit a different
                        // order than an incremental rebuild, so the 32,000-char notes cap would
                        // index a different tail after a migration vs. after a later sync.
                        "COALESCE((SELECT group_concat(tag, ' ') FROM " +
                        "(SELECT itemKey, tag FROM item_tags ORDER BY itemKey, tag) t " +
                        "WHERE t.itemKey = i.`key`), ''), " +
                        // Mirror FtsRebuildEngine.BoundedFtsNotesTextBuilder: trim each
                        // "title plainText" segment, skip blank notes, join with one space, then
                        // cap the TOTAL at 32,000 (not each note at 16,000) so a later incremental
                        // rebuild does not index a different tail.
                        "SUBSTR(COALESCE((SELECT group_concat(TRIM(n.title || ' ' || n.plainText), ' ') FROM " +
                        "(SELECT parentItemKey, title, plainText FROM notes " +
                        "WHERE isDeleted = 0 AND TRIM(title || ' ' || plainText) <> '' " +
                        "ORDER BY parentItemKey, rowid) n " +
                        "WHERE n.parentItemKey = i.`key`), ''), 1, 32000) " +
                        "FROM items i WHERE i.deleted = 0 AND i.isTrashed = 0"
                )
            }
        }

        /**
         * Strictly non-destructive schema migration v3 -> v4.
         *
         * - Adds the local-only `bilingual_pairs` table that stores a user-specified original <->
         *   translation pair per item. A one-sided choice can be written now and completed later.
         * - Recreates the manually maintained `item_fts` table with the new `creatorsText` column,
         *   which holds every author's name spellings. FTS4 cannot add a column in place, so the
         *   table is dropped and refilled from the existing local data exactly like
         *   [MIGRATION_2_3] does. `creatorsText` starts empty: SQLite cannot parse
         *   `items.creatorsJson`, so a one-time full rebuild after startup fills it in
         *   (see `data/db/FtsCreatorsUpgrade.kt`), while the other columns already copied keep
         *   every current hit working in the meantime.
         *
         * `item_fts` is a derived index only: dropping and refilling it loses no user state.
         */
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `bilingual_pairs` (" +
                        "`itemKey` TEXT NOT NULL, " +
                        "`originalAttachmentKey` TEXT, " +
                        "`bilingualAttachmentKey` TEXT, " +
                        "PRIMARY KEY(`itemKey`))"
                )
                db.execSQL("DROP TABLE IF EXISTS `item_fts`")
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `item_fts` USING FTS4(" +
                        "`itemKey` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`creatorsSummary` TEXT NOT NULL, `creatorsText` TEXT NOT NULL, " +
                        "`publicationTitle` TEXT NOT NULL, `abstractNote` TEXT NOT NULL, " +
                        "`tagsText` TEXT NOT NULL, `notesText` TEXT NOT NULL, notindexed=`itemKey`)"
                )
                db.execSQL(
                    "INSERT INTO `item_fts` (" +
                        "`itemKey`, `title`, `creatorsSummary`, `creatorsText`, " +
                        "`publicationTitle`, `abstractNote`, `tagsText`, `notesText`) " +
                        "SELECT i.`key`, i.title, i.creatorsSummary, '', i.publicationTitle, " +
                        "SUBSTR(i.abstractNote, 1, 8000), " +
                        // Same deterministic concat order as MIGRATION_2_3 and
                        // `FtsRebuildEngine.buildFtsEntries`: tags by (itemKey, tag), notes by
                        // (parentItemKey, rowid), the notes text capped at 32,000 chars.
                        "COALESCE((SELECT group_concat(tag, ' ') FROM " +
                        "(SELECT itemKey, tag FROM item_tags ORDER BY itemKey, tag) t " +
                        "WHERE t.itemKey = i.`key`), ''), " +
                        "SUBSTR(COALESCE((SELECT group_concat(TRIM(n.title || ' ' || n.plainText), ' ') FROM " +
                        "(SELECT parentItemKey, title, plainText FROM notes " +
                        "WHERE isDeleted = 0 AND TRIM(title || ' ' || plainText) <> '' " +
                        "ORDER BY parentItemKey, rowid) n " +
                        "WHERE n.parentItemKey = i.`key`), ''), 1, 32000) " +
                        "FROM items i WHERE i.deleted = 0 AND i.isTrashed = 0"
                )
            }
        }

        /**
         * Strictly non-destructive schema migration v4 -> v5.
         *
         * Adds the `items` (`deleted`, `isTrashed`, `key`) composite index so keyset paging of
         * active FTS source rows (`WHERE deleted = 0 AND isTrashed = 0 ORDER BY key LIMIT :limit`
         * and its `key > :afterKey` continuation) walks the index in key order instead of
         * filtering another index and sorting every page in a temporary B-tree.
         *
         * Only one `CREATE INDEX IF NOT EXISTS` runs: no table, column, row, FTS row or
         * `bilingual_pairs` choice is altered, and a rerun is a no-op. The index needs no
         * `ANALYZE` statistics to be chosen; the production database never runs `ANALYZE`.
         */
        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_items_deleted_isTrashed_key` " +
                        "ON `items` (`deleted`, `isTrashed`, `key`)"
                )
            }
        }

        /**
         * Explicit non-destructive Room migrations.
         *
         * Destructive fallback (`fallbackToDestructiveMigration`) is intentionally disabled so
         * future schema upgrades can never silently wipe local-only user state (`isRead`,
         * `lastReadAt`, `lastReadPage`, `totalPages`, and cached PDF pointers). Any future
         * version bump MUST append a tested [Migration] here.
         */
        val ALL_MIGRATIONS: Array<Migration> =
            arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)

        private val SECURE_DELETE_CALLBACK = object : Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                super.onOpen(db)
                runCatching {
                    db.query("PRAGMA secure_delete = ON").use { it.moveToFirst() }
                }
            }
        }

        @Volatile
        private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: run {
                    val plan = productionAppDatabaseOpenPlan()
                    val builder = Room.databaseBuilder(
                        context.applicationContext,
                        AppDatabase::class.java,
                        plan.databaseName
                    )
                    configureProductionDatabase(
                        sink = object : AppDatabaseBuilderSink {
                            override fun addMigrations(vararg migrations: Migration) {
                                builder.addMigrations(*migrations)
                            }

                            override fun enableDestructiveFallback() {
                                builder.fallbackToDestructiveMigration()
                            }
                        },
                        plan = plan
                    )
                    builder.addCallback(SECURE_DELETE_CALLBACK)
                    builder.build().also { instance = it }
                }
            }
        }

        fun createInMemory(context: Context): AppDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                AppDatabase::class.java
            )
                .allowMainThreadQueries()
                .build()
        }
    }
}

/** Pure-JVM description of how the production database is opened. */
internal data class AppDatabaseOpenPlan(
    val databaseName: String,
    val schemaVersion: Int,
    val migrations: List<Migration>,
    val allowDestructiveFallback: Boolean
)

/**
 * Room builder operations used by the production open plan. [AppDatabase.getInstance] adapts its
 * real builder to this sink, and JVM tests drive the same [configureProductionDatabase] path with
 * a recording sink.
 */
internal interface AppDatabaseBuilderSink {
    fun addMigrations(vararg migrations: Migration)
    fun enableDestructiveFallback()
}

internal fun productionAppDatabaseOpenPlan(): AppDatabaseOpenPlan = AppDatabaseOpenPlan(
    databaseName = AppDatabase.DATABASE_NAME,
    schemaVersion = APP_DATABASE_SCHEMA_VERSION,
    migrations = AppDatabase.ALL_MIGRATIONS.toList(),
    allowDestructiveFallback = false
)

/**
 * Applies the open plan consumed by [AppDatabase.getInstance] to [sink]. The plan's schema
 * version must be reached by an unbroken migration chain from v1. Destructive fallback is only
 * requested when the plan allows it, which the production plan never does.
 */
internal fun configureProductionDatabase(
    sink: AppDatabaseBuilderSink,
    plan: AppDatabaseOpenPlan = productionAppDatabaseOpenPlan()
): AppDatabaseOpenPlan {
    var version = 1
    for (migration in plan.migrations) {
        require(migration.startVersion == version) {
            "AppDatabase migrations must form an unbroken chain from v1; " +
                "${migration.startVersion}->${migration.endVersion} does not continue from v$version"
        }
        version = migration.endVersion
    }
    require(version == plan.schemaVersion) {
        "AppDatabase schema version ${plan.schemaVersion} is not reached by the " +
            "registered migration chain (ends at v$version)"
    }
    sink.addMigrations(*plan.migrations.toTypedArray())
    if (plan.allowDestructiveFallback) {
        sink.enableDestructiveFallback()
    }
    return plan
}
