package io.github.lionelsy.zoteroreader.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteQuery
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf

@Dao
abstract class LibraryDao {

    // -------------------------------------------------------------------------
    // Reactive Library Queries (Flow) — Legacy Full-Entity APIs (Preserved)
    // -------------------------------------------------------------------------

    @Query(
        """
        SELECT * FROM items
        WHERE deleted = 0 AND isTrashed = 0
        ORDER BY dateAdded DESC
        """
    )
    abstract fun observeAllItems(): Flow<List<ItemEntity>>

    @Query(
        """
        SELECT DISTINCT i.* FROM items i
        INNER JOIN item_collections ic ON i.`key` = ic.itemKey
        WHERE ic.collectionKey = :collectionKey
          AND i.deleted = 0 AND i.isTrashed = 0
        ORDER BY i.dateAdded DESC
        """
    )
    abstract fun observeItemsByCollection(collectionKey: String): Flow<List<ItemEntity>>

    @Query(
        """
        SELECT DISTINCT i.* FROM items i
        INNER JOIN item_collections ic ON i.`key` = ic.itemKey
        WHERE ic.collectionKey IN (:collectionKeys)
          AND i.deleted = 0 AND i.isTrashed = 0
        ORDER BY i.dateAdded DESC
        """
    )
    abstract fun observeItemsByCollectionsChunk(collectionKeys: List<String>): Flow<List<ItemEntity>>

    /**
     * Chunk-safe wrapper over [observeItemsByCollectionsChunk] that stays strictly below
     * SQLite's 999 bind-parameter limit and deduplicates items across chunks.
     */
    open fun observeItemsByCollections(collectionKeys: List<String>): Flow<List<ItemEntity>> {
        val uniqueKeys = collectionKeys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return flowOf(emptyList())
        if (uniqueKeys.size <= SQLITE_BIND_CHUNK) {
            return observeItemsByCollectionsChunk(uniqueKeys)
        }
        val chunkFlows = uniqueKeys.chunked(SQLITE_BIND_CHUNK).map { chunk ->
            observeItemsByCollectionsChunk(chunk)
        }
        return combine(chunkFlows) { lists ->
            val byKey = LinkedHashMap<String, ItemEntity>()
            for (list in lists) {
                for (item in list) {
                    byKey.putIfAbsent(item.key, item)
                }
            }
            byKey.values.sortedByDescending { it.dateAdded }
        }
    }

    @Query(
        """
        WITH RECURSIVE sub_cols(colKey) AS (
            SELECT `key` FROM collections WHERE `key` = :rootCollectionKey AND isDeleted = 0
            UNION
            SELECT c.`key` FROM collections c
            INNER JOIN sub_cols sc ON c.parentKey = sc.colKey
            WHERE c.isDeleted = 0
        )
        SELECT i.* FROM items i
        WHERE i.`key` IN (
            SELECT ic.itemKey FROM item_collections ic
            WHERE ic.collectionKey IN (SELECT colKey FROM sub_cols)
        )
          AND i.deleted = 0 AND i.isTrashed = 0
        ORDER BY i.dateAdded DESC
        """
    )
    abstract fun observeItemsByCollectionRecursive(rootCollectionKey: String): Flow<List<ItemEntity>>

    @Query(
        """
        SELECT i.* FROM items i
        WHERE i.`key` IN (
            SELECT t.itemKey FROM item_tags t WHERE t.tag = :tag
        )
          AND i.deleted = 0 AND i.isTrashed = 0
        ORDER BY i.dateAdded DESC
        """
    )
    abstract fun observeItemsByTag(tag: String): Flow<List<ItemEntity>>

    @Query(
        """
        SELECT * FROM items
        WHERE isRead = 0 AND deleted = 0 AND isTrashed = 0
        ORDER BY dateAdded DESC
        """
    )
    abstract fun observeUnreadItems(): Flow<List<ItemEntity>>

    @Query(
        """
        SELECT * FROM items
        WHERE lastReadAt > 0 AND deleted = 0 AND isTrashed = 0
        ORDER BY lastReadAt DESC
        LIMIT :limit
        """
    )
    abstract fun observeRecentlyReadItems(limit: Int = 50): Flow<List<ItemEntity>>

    @Query(
        """
        SELECT i.* FROM items i
        INNER JOIN attachments a ON i.`key` = a.parentItemKey
        WHERE a.localCachePath IS NOT NULL
          AND a.localCachePath != ''
          AND a.isDeleted = 0
          AND i.deleted = 0 AND i.isTrashed = 0
        GROUP BY i.`key`
        ORDER BY MAX(a.lastOpenedAt) DESC, i.dateModified DESC
        """
    )
    abstract fun observeCachedItems(): Flow<List<ItemEntity>>

    @Query(ALL_NOTES_SQL)
    abstract fun observeAllNotes(): Flow<List<NoteEntity>>

    @Query(ALL_NOTES_WITH_ITEM_INFO_SQL)
    abstract fun observeAllNotesWithItemInfo(): Flow<List<NoteWithItemInfo>>

    @Query(
        """
        SELECT * FROM notes
        WHERE parentItemKey IS NULL AND isDeleted = 0
        ORDER BY dateModified DESC
        """
    )
    abstract fun observeStandaloneNotes(): Flow<List<NoteEntity>>

    @Query(
        """
        SELECT * FROM notes
        WHERE parentItemKey = :itemKey AND isDeleted = 0
        ORDER BY dateModified DESC
        """
    )
    abstract fun observeNotesForItem(itemKey: String): Flow<List<NoteEntity>>

    @Query(
        """
        SELECT items.* FROM items
        WHERE items.`key` IN (
            SELECT itemKey FROM item_fts WHERE item_fts MATCH :ftsQuery
        )
          AND items.deleted = 0 AND items.isTrashed = 0
        ORDER BY items.dateModified DESC
        """
    )
    abstract fun searchItemsFts(ftsQuery: String): Flow<List<ItemEntity>>

    @Query(
        """
        SELECT items.* FROM items
        WHERE items.deleted = 0 AND items.isTrashed = 0 AND (
            items.title LIKE :pattern ESCAPE '\' OR
            items.creatorsSummary LIKE :pattern ESCAPE '\' OR
            items.abstractNote LIKE :pattern ESCAPE '\' OR
            items.publicationTitle LIKE :pattern ESCAPE '\' OR
            items.citationKey LIKE :pattern ESCAPE '\' OR
            items.doi LIKE :pattern ESCAPE '\' OR
            EXISTS (
                SELECT 1 FROM item_tags t
                WHERE t.itemKey = items.`key` AND t.tag LIKE :pattern ESCAPE '\'
            ) OR
            EXISTS (
                SELECT 1 FROM notes n
                WHERE n.parentItemKey = items.`key`
                  AND n.isDeleted = 0
                  AND n.plainText LIKE :pattern ESCAPE '\'
            )
        )
        ORDER BY items.dateModified DESC
        """
    )
    abstract fun searchItemsLike(pattern: String): Flow<List<ItemEntity>>

    @Transaction
    @Query("SELECT * FROM items WHERE `key` = :itemKey AND deleted = 0 AND isTrashed = 0")
    abstract fun observeItemWithDetails(itemKey: String): Flow<ItemWithDetails?>

    @Transaction
    @Query("SELECT * FROM items WHERE `key` = :itemKey AND deleted = 0 AND isTrashed = 0")
    abstract suspend fun getItemWithDetails(itemKey: String): ItemWithDetails?

    // -------------------------------------------------------------------------
    // Lightweight Aggregate Counts & CursorWindow-Safe Projections
    // -------------------------------------------------------------------------

    @Query("SELECT COUNT(*) FROM items WHERE deleted = 0 AND isTrashed = 0")
    abstract fun observeAllItemsCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM items WHERE isRead = 0 AND deleted = 0 AND isTrashed = 0")
    abstract fun observeUnreadItemsCount(): Flow<Int>

    @Query(
        """
        SELECT COUNT(*) FROM (
            SELECT 1 FROM items
            WHERE lastReadAt > 0 AND deleted = 0 AND isTrashed = 0
            LIMIT :limit
        )
        """
    )
    abstract fun observeRecentlyReadItemsCount(limit: Int = 50): Flow<Int>

    @Query(
        """
        SELECT COUNT(DISTINCT i.`key`) FROM items i
        INNER JOIN attachments a ON i.`key` = a.parentItemKey
        WHERE a.localCachePath IS NOT NULL
          AND a.localCachePath != ''
          AND a.isDeleted = 0
          AND i.deleted = 0 AND i.isTrashed = 0
        """
    )
    abstract fun observeCachedItemsCount(): Flow<Int>

    @Query(ALL_NOTES_COUNT_SQL)
    abstract fun observeAllNotesCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM items WHERE deleted = 0 AND isTrashed = 0")
    abstract suspend fun countActiveItems(): Int

    @Query(
        """
        SELECT COALESCE(parentItemKey, '') AS itemKey, COUNT(*) AS noteCount
        FROM notes
        WHERE isDeleted = 0 AND parentItemKey IS NOT NULL AND parentItemKey != ''
        GROUP BY parentItemKey
        """
    )
    abstract fun observeNoteCountsByItem(): Flow<List<ItemNoteCountRow>>

    @Query(
        """
        SELECT t.itemKey AS itemKey, t.tag AS tag
        FROM item_tags t
        INNER JOIN items i ON t.itemKey = i.`key`
        WHERE t.isAutomatic = 0
          AND i.deleted = 0 AND i.isTrashed = 0
        """
    )
    abstract fun observeManualItemTags(): Flow<List<ItemManualTagRow>>

    /**
     * One-row projection of every sidebar counter. Replaces five independent `COUNT` Flows so a
     * single library invalidation triggers one query instead of five; the scalar subqueries are
     * exactly the legacy count queries.
     */
    @Query(SIDEBAR_COUNTS_SQL)
    abstract fun observeSidebarCounts(limit: Int = 50): Flow<SidebarCountsRow>

    /**
     * One row per active item with its note count and manual tags, replacing the
     * `observeNoteCountsByItem()` + `observeManualItemTags()` pair with a single query so list
     * metadata stays consistent within one snapshot.
     */
    @Query(
        """
        SELECT i.`key` AS itemKey,
               (SELECT COUNT(*) FROM notes n
                   WHERE n.parentItemKey = i.`key` AND n.isDeleted = 0) AS noteCount,
               COALESCE((SELECT group_concat(t.tag, char(10)) FROM item_tags t
                   WHERE t.itemKey = i.`key` AND t.isAutomatic = 0), '') AS manualTagsText
        FROM items i
        WHERE i.deleted = 0 AND i.isTrashed = 0
        """
    )
    abstract fun observeListItemMeta(): Flow<List<ItemListMetaRow>>

    @Query(
        """
        SELECT `key`, itemType, title, creatorsSummary, date, year, publicationTitle,
               dateAdded, dateModified, isRead, lastReadAt,
               hasPdfAttachment, hasBilingualDualPdf, hasCachedPdf
        FROM items
        WHERE deleted = 0 AND isTrashed = 0
        ORDER BY dateAdded DESC
        """
    )
    abstract fun observeAllItemListRows(): Flow<List<ItemListRow>>

    @Query(
        """
        SELECT `key`, itemType, title, creatorsSummary, date, year, publicationTitle,
               dateAdded, dateModified, isRead, lastReadAt,
               hasPdfAttachment, hasBilingualDualPdf, hasCachedPdf
        FROM items
        WHERE isRead = 0 AND deleted = 0 AND isTrashed = 0
        ORDER BY dateAdded DESC
        """
    )
    abstract fun observeUnreadItemListRows(): Flow<List<ItemListRow>>

    @Query(
        """
        SELECT `key`, itemType, title, creatorsSummary, date, year, publicationTitle,
               dateAdded, dateModified, isRead, lastReadAt,
               hasPdfAttachment, hasBilingualDualPdf, hasCachedPdf
        FROM items
        WHERE lastReadAt > 0 AND deleted = 0 AND isTrashed = 0
        ORDER BY lastReadAt DESC
        LIMIT :limit
        """
    )
    abstract fun observeRecentlyReadItemListRows(limit: Int = 50): Flow<List<ItemListRow>>

    /**
     * The SQL lives in [CACHED_ITEM_LIST_ROWS_SQL] so the JVM test can execute the exact
     * statement.
     */
    @Query(CACHED_ITEM_LIST_ROWS_SQL)
    abstract fun observeCachedItemListRows(): Flow<List<ItemListRow>>

    @Query(
        """
        WITH RECURSIVE sub_cols(colKey) AS (
            SELECT `key` FROM collections WHERE `key` = :rootCollectionKey AND isDeleted = 0
            UNION
            SELECT c.`key` FROM collections c
            INNER JOIN sub_cols sc ON c.parentKey = sc.colKey
            WHERE c.isDeleted = 0
        )
        SELECT i.`key`, i.itemType, i.title, i.creatorsSummary, i.date, i.year, i.publicationTitle,
               i.dateAdded, i.dateModified, i.isRead, i.lastReadAt,
               i.hasPdfAttachment, i.hasBilingualDualPdf, i.hasCachedPdf
        FROM items i
        WHERE i.`key` IN (
            SELECT ic.itemKey FROM item_collections ic
            WHERE ic.collectionKey IN (SELECT colKey FROM sub_cols)
        )
          AND i.deleted = 0 AND i.isTrashed = 0
        ORDER BY i.dateAdded DESC
        """
    )
    abstract fun observeItemListRowsByCollectionRecursive(rootCollectionKey: String): Flow<List<ItemListRow>>

    @Query(ITEM_LIST_ROWS_BY_TAG_SQL)
    abstract fun observeItemListRowsByTag(
        tag: String,
        includeAutomatic: Boolean = false
    ): Flow<List<ItemListRow>>

    @Query(ITEM_LIST_FTS_SEARCH_SQL)
    abstract fun searchItemListRowsFts(ftsQuery: String): Flow<List<ItemSearchListRow>>

    /**
     * The per-word `LIKE` half of the item search: one pattern, one parameter. The SQL lives in
     * [ITEM_LIST_LIKE_SEARCH_SQL] so the JVM test can execute the exact statement.
     */
    @Query(ITEM_LIST_LIKE_SEARCH_SQL)
    abstract fun searchItemListRowsLike(pattern: String): Flow<List<ItemSearchListRow>>

    /**
     * The multi-word `LIKE` half of the item search as ONE statement, built by
     * [MultiTermSearchSql.itemLikeSearchSql]. Every word is an `AND` group (each an `OR` over the
     * nine branches of [ITEM_LIST_LIKE_SEARCH_SQL]), so SQLite returns only the final
     * intersection rows instead of N full-library row lists combined in Kotlin.
     *
     * `observedEntities` mirrors the tables the statement touches (`items`, `item_fts`,
     * `item_tags`, `notes`), exactly the set Room derives for [ITEM_LIST_LIKE_SEARCH_SQL].
     */
    @RawQuery(
        observedEntities = [
            ItemEntity::class,
            ItemFtsEntity::class,
            ItemTagEntity::class,
            NoteEntity::class
        ]
    )
    abstract fun searchItemListRowsLikeTerms(query: SupportSQLiteQuery): Flow<List<ItemSearchListRow>>

    @Query(ALL_NOTE_SUMMARIES_SQL)
    abstract fun observeAllNoteSummaries(): Flow<List<NoteSummaryRow>>

    /**
     * Notes-list search over the FULL `notes.plainText` while still returning only the bounded
     * [NoteSummaryRow.previewText] projection. Previously the ViewModel filtered the 500-character
     * preview in Kotlin, so any keyword after character 500 was unreachable. Matching stays a LIKE
     * (no FTS index for standalone notes) and also keeps the note title / parent item title
     * matches the old in-memory filter provided.
     *
     * The SQL lives in [NOTE_SUMMARY_SEARCH_SQL] so the JVM test can execute the exact statement
     * against a real SQLite engine instead of re-implementing the predicate. The pattern is
     * [LibraryQueryHelpers.buildLikePattern]'s, which escapes `\`, `%` and `_`; every `LIKE` in
     * the statement carries `ESCAPE '\'` to match.
     */
    @Query(NOTE_SUMMARY_SEARCH_SQL)
    abstract fun searchNoteSummaries(pattern: String): Flow<List<NoteSummaryRow>>

    /**
     * The multi-word notes-list search as ONE statement, built by
     * [MultiTermSearchSql.noteSearchSql]. Every word is an `AND` group over `notes.plainText`,
     * `notes.title` and the parent item title; `observedEntities` mirrors `notes` and `items`,
     * the tables touched by [NOTE_SUMMARY_SEARCH_SQL].
     */
    @RawQuery(observedEntities = [NoteEntity::class, ItemEntity::class])
    abstract fun searchNoteSummariesByTerms(query: SupportSQLiteQuery): Flow<List<NoteSummaryRow>>

    @Query(
        """
        SELECT n.`key`,
               n.parentItemKey,
               n.title,
               SUBSTR(n.plainText, 1, 500) AS previewText,
               n.dateAdded,
               n.dateModified,
               i.title AS parentItemTitle
        FROM notes n
        LEFT JOIN items i ON n.parentItemKey = i.`key` AND i.deleted = 0 AND i.isTrashed = 0
        WHERE n.parentItemKey = :itemKey AND n.isDeleted = 0
        ORDER BY n.dateModified DESC
        """
    )
    abstract fun observeNoteSummariesForItem(itemKey: String): Flow<List<NoteSummaryRow>>

    @Transaction
    @Query("SELECT * FROM items WHERE `key` = :itemKey AND deleted = 0 AND isTrashed = 0")
    abstract fun observeItemCoreDetails(itemKey: String): Flow<ItemCoreDetails?>

    @Transaction
    @Query("SELECT * FROM items WHERE `key` = :itemKey AND deleted = 0 AND isTrashed = 0")
    abstract suspend fun getItemCoreDetails(itemKey: String): ItemCoreDetails?

    /**
     * Lightweight liveness probe: item `deleted = 0 AND isTrashed = 0` and the recorded PDF
     * attachment exists, belongs to it, is undeleted and passes [AttachmentEntity.isPdf] in one
     * `SELECT EXISTS` over only `items`/`attachments` (see [CONTINUE_READING_TARGET_LIVE_SQL]).
     */
    @Query(CONTINUE_READING_TARGET_LIVE_SQL)
    abstract fun observeContinueReadingTargetLive(itemKey: String, attachmentKey: String): Flow<Boolean>

    @Query(NOTE_META_WITH_LENGTHS_SQL)
    abstract suspend fun getNoteMetaWithLengths(noteKey: String): NoteMetaWithLengths?

    @Query(NOTE_BY_KEY_DIRECT_SQL)
    abstract suspend fun getNoteByKeyDirect(noteKey: String): NoteEntity?

    @Query("SELECT `key`, version FROM notes WHERE `key` IN (:keys)")
    abstract suspend fun getNoteVersionsByKeys(keys: List<String>): List<SyncedRecordKeyVersion>

    open suspend fun getNoteVersionsByKeysChunked(keys: List<String>): List<SyncedRecordKeyVersion> {
        val uniqueKeys = keys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return emptyList()
        if (uniqueKeys.size <= SQLITE_BIND_CHUNK) return getNoteVersionsByKeys(uniqueKeys)
        val result = ArrayList<SyncedRecordKeyVersion>(uniqueKeys.size)
        uniqueKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            result.addAll(getNoteVersionsByKeys(chunk))
        }
        return result
    }

    @Query(NOTE_HTML_CHUNK_SQL)
    abstract suspend fun getNoteHtmlChunk(noteKey: String, offset: Int, length: Int): String?

    @Query(NOTE_PLAIN_TEXT_CHUNK_SQL)
    abstract suspend fun getNotePlainTextChunk(noteKey: String, offset: Int, length: Int): String?

    /**
     * Loads a single note safely without ever exceeding Android's 2 MB SQLite CursorWindow.
     *
     * Small notes (`htmlLength + plainTextLength <= 350_000`) use a single fast row read;
     * oversized notes (e.g. legacy >2 MB notes with embedded base64 images) are assembled
     * chunk-by-chunk via SQLite `SUBSTR` within safe character caps. Both chunk loops run inside
     * one Room transaction, and [readNoteSnapshot] additionally re-reads the row metadata after
     * the loops and retries a bounded number of times when any metadata field changed, so a
     * concurrent sync can never produce a mixed-version or silently shortened body.
     *
     * Kept as a thin compatibility wrapper over [loadNoteSafelyOutcome].
     */
    @Transaction
    open suspend fun loadNoteSafely(noteKey: String, strings: AppStrings): NoteEntity? =
        when (val result = loadNoteSafelyOutcome(noteKey, strings)) {
            is NoteLoadResult.Loaded -> result.note
            NoteLoadResult.MissingOrDeleted, NoteLoadResult.RetryExhausted -> null
        }

    @Transaction
    open suspend fun loadNoteSafelyOutcome(noteKey: String, strings: AppStrings): NoteLoadResult {
        return readNoteSnapshot(
            noteKey = noteKey,
            readMeta = { key -> getNoteMetaWithLengths(key) },
            readDirect = { key -> getNoteByKeyDirect(key) },
            readHtmlChunk = { key, offset, length -> getNoteHtmlChunk(key, offset, length) },
            readPlainTextChunk = { key, offset, length -> getNotePlainTextChunk(key, offset, length) },
            truncatedHtmlNotice = strings[R.string.reader_note_truncated_notice_html],
            maxAttempts = NOTE_LOAD_MAX_ATTEMPTS
        )
    }

    // -------------------------------------------------------------------------
    // Collections & Tags
    // -------------------------------------------------------------------------

    @Query(
        """
        SELECT * FROM collections
        WHERE isDeleted = 0
        ORDER BY name COLLATE NOCASE ASC
        """
    )
    abstract fun observeAllCollections(): Flow<List<CollectionEntity>>

    @Query(
        """
        SELECT * FROM collections
        WHERE isDeleted = 0
        ORDER BY name COLLATE NOCASE ASC
        """
    )
    abstract suspend fun getAllCollections(): List<CollectionEntity>

    @Query(
        """
        SELECT c.*, COUNT(DISTINCT i.`key`) AS directItemCount
        FROM collections c
        LEFT JOIN item_collections ic ON c.`key` = ic.collectionKey
        LEFT JOIN items i ON ic.itemKey = i.`key` AND i.deleted = 0 AND i.isTrashed = 0
        WHERE c.isDeleted = 0
        GROUP BY c.`key`
        ORDER BY c.name COLLATE NOCASE ASC
        """
    )
    abstract fun observeCollectionsWithCount(): Flow<List<CollectionWithCount>>

    @Query(ACTIVE_COLLECTION_ITEM_MEMBERSHIPS_SQL)
    abstract fun observeActiveCollectionItemMemberships(): Flow<List<CollectionItemMembership>>

    @Query(OBSERVE_TAGS_SQL)
    abstract fun observeTags(includeAutomatic: Boolean): Flow<List<TagWithCount>>

    suspend fun getCollectionTreeKeys(rootCollectionKey: String): List<String> {
        val all = getAllCollections()
        return LibraryQueryHelpers.collectSubcollectionKeys(rootCollectionKey, all)
    }

    // -------------------------------------------------------------------------
    // Attachments, Annotations, Reading Progress & Cache Management
    // -------------------------------------------------------------------------

    @Query(ITEMS_WITH_READ_TIMESTAMPS_SQL)
    abstract suspend fun getItemsWithReadTimestamps(): List<ReadingProgressItemRow>

    @Query(ATTACHMENTS_WITH_READING_POSITION_SQL)
    abstract suspend fun getAttachmentsWithReadingPosition(): List<ReadingProgressAttachmentRow>

    /**
     * Local read state for a batch of keys, including rows that have no timestamp yet: the import
     * restore has to tell "row exists, no progress" (write it) from "row missing" (stage it).
     */
    @Query(
        """
        SELECT `key`, isRead, lastReadAt
        FROM items
        WHERE `key` IN (:keys)
        """
    )
    abstract suspend fun getItemsWithReadStateChunk(keys: List<String>): List<ReadingProgressItemRow>

    /** Chunk-safe wrapper over [getItemsWithReadStateChunk] for a whole backup's rows. */
    open suspend fun getItemsWithReadState(keys: List<String>): List<ReadingProgressItemRow> {
        val uniqueKeys = keys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return emptyList()
        if (uniqueKeys.size <= SQLITE_BIND_CHUNK) return getItemsWithReadStateChunk(uniqueKeys)
        val rows = ArrayList<ReadingProgressItemRow>(uniqueKeys.size)
        uniqueKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            rows.addAll(getItemsWithReadStateChunk(chunk))
        }
        return rows
    }

    /** Local page state for a batch of keys, including attachments that were never paged through. */
    @Query(
        """
        SELECT `key`, lastReadPage, totalPages
        FROM attachments
        WHERE `key` IN (:keys)
        """
    )
    abstract suspend fun getAttachmentPageStatesChunk(keys: List<String>): List<ReadingProgressAttachmentRow>

    /** Chunk-safe wrapper over [getAttachmentPageStatesChunk]. */
    open suspend fun getAttachmentPageStates(keys: List<String>): List<ReadingProgressAttachmentRow> {
        val uniqueKeys = keys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return emptyList()
        if (uniqueKeys.size <= SQLITE_BIND_CHUNK) return getAttachmentPageStatesChunk(uniqueKeys)
        val rows = ArrayList<ReadingProgressAttachmentRow>(uniqueKeys.size)
        uniqueKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            rows.addAll(getAttachmentPageStatesChunk(chunk))
        }
        return rows
    }

    /**
     * Conditional write of an imported read mark. `lastReadAt = 0` in the WHERE clause is what
     * makes a local mark always win, even over a write that arrived after the row was read.
     */
    @Query(APPLY_IMPORTED_ITEM_PROGRESS_SQL)
    abstract suspend fun applyImportedItemProgress(
        itemKey: String,
        isRead: Boolean,
        lastReadAt: Long
    ): Int

    /**
     * Conditional write of an imported page. `lastReadPage = 0` in the WHERE clause keeps a local
     * position, and `totalPages` is written only when the backup has a positive one.
     */
    @Query(APPLY_IMPORTED_ATTACHMENT_PROGRESS_SQL)
    abstract suspend fun applyImportedAttachmentProgress(
        attachmentKey: String,
        lastReadPage: Int,
        totalPages: Int
    ): Int

    @Query(
        """
        SELECT * FROM attachments
        WHERE parentItemKey = :itemKey AND isDeleted = 0
        ORDER BY isBilingualDual DESC, filename COLLATE NOCASE ASC
        """
    )
    abstract fun observeAttachmentsForItem(itemKey: String): Flow<List<AttachmentEntity>>

    @Query("SELECT * FROM attachments WHERE `key` = :attachmentKey LIMIT 1")
    abstract fun observeAttachmentByKey(attachmentKey: String): Flow<AttachmentEntity?>

    @Query("SELECT * FROM attachments WHERE `key` = :attachmentKey LIMIT 1")
    abstract suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity?

    @Query("SELECT * FROM attachments WHERE `key` IN (:keys)")
    abstract suspend fun getAttachmentsByKeys(keys: List<String>): List<AttachmentEntity>

    open suspend fun getAttachmentsByKeysChunked(keys: List<String>): List<AttachmentEntity> {
        val uniqueKeys = keys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return emptyList()
        if (uniqueKeys.size <= SQLITE_BIND_CHUNK) return getAttachmentsByKeys(uniqueKeys)
        val result = ArrayList<AttachmentEntity>(uniqueKeys.size)
        uniqueKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            result.addAll(getAttachmentsByKeys(chunk))
        }
        return result
    }

    @Query(
        """
        SELECT * FROM attachments
        WHERE parentItemKey = :itemKey AND isDeleted = 0
        ORDER BY isBilingualDual DESC, filename COLLATE NOCASE ASC
        """
    )
    abstract suspend fun getAttachmentsForItem(itemKey: String): List<AttachmentEntity>

    @Query(
        """
        SELECT DISTINCT a.* FROM attachments a
        INNER JOIN item_collections ic ON a.parentItemKey = ic.itemKey
        INNER JOIN items i ON i.`key` = a.parentItemKey
        WHERE ic.collectionKey IN (:collectionKeys)
          AND a.isDeleted = 0
          AND i.deleted = 0 AND i.isTrashed = 0
          AND (a.contentType = 'application/pdf' OR LOWER(a.filename) LIKE '%.pdf')
        ORDER BY a.isBilingualDual DESC, a.filename COLLATE NOCASE ASC
        """
    )
    abstract suspend fun getPdfAttachmentsInCollectionsChunk(
        collectionKeys: List<String>
    ): List<AttachmentEntity>

    /**
     * Chunk-safe wrapper over [getPdfAttachmentsInCollectionsChunk] to prevent SQLite
     * `too many SQL variables` (999-parameter cap) on deep/wide collection subtrees.
     */
    open suspend fun getPdfAttachmentsInCollections(
        collectionKeys: List<String>
    ): List<AttachmentEntity> {
        val uniqueKeys = collectionKeys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return emptyList()
        if (uniqueKeys.size <= SQLITE_BIND_CHUNK) {
            return getPdfAttachmentsInCollectionsChunk(uniqueKeys)
        }
        val byKey = LinkedHashMap<String, AttachmentEntity>()
        uniqueKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            getPdfAttachmentsInCollectionsChunk(chunk).forEach { att ->
                byKey.putIfAbsent(att.key, att)
            }
        }
        return byKey.values.sortedWith(
            compareByDescending<AttachmentEntity> { it.isBilingualDual }
                .thenBy { it.filename.lowercase() }
        )
    }

    /**
     * The SQL lives in [CACHED_ATTACHMENTS_ORDER_BY_LRU_SQL] so the JVM test can execute the
     * exact statement.
     */
    @Query(CACHED_ATTACHMENTS_ORDER_BY_LRU_SQL)
    abstract suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity>

    @Query(
        """
        SELECT * FROM attachments
        WHERE localCachePath IS NOT NULL AND localCachePath != '' AND isDeleted = 0
        ORDER BY lastOpenedAt DESC, `key` ASC
        """
    )
    abstract fun observeCachedAttachments(): Flow<List<AttachmentEntity>>

    @Query(
        """
        SELECT COALESCE(SUM(cachedSizeBytes), 0) FROM attachments
        WHERE localCachePath IS NOT NULL AND localCachePath != '' AND isDeleted = 0
        """
    )
    abstract suspend fun getTotalCachedBytes(): Long

    @Query(
        """
        SELECT COUNT(*) FROM attachments
        WHERE localCachePath IS NOT NULL AND localCachePath != '' AND isDeleted = 0
        """
    )
    abstract suspend fun getCachedFileCount(): Int

    @Query(
        """
        UPDATE attachments
        SET localCachePath = :localCachePath,
            remoteETag = :remoteETag,
            cachedSizeBytes = :cachedSizeBytes,
            lastOpenedAt = CASE WHEN :lastOpenedAt > 0 THEN :lastOpenedAt ELSE lastOpenedAt END
        WHERE `key` = :attachmentKey
        """
    )
    abstract suspend fun updateAttachmentCache(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long = 0L
    )

    @Query(UPDATE_ATTACHMENT_CACHE_IF_IDENTITY_MATCHES_SQL)
    abstract suspend fun updateAttachmentCacheIfIdentityMatches(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long = 0L,
        expectedVersion: Long,
        expectedFilename: String,
        expectedMd5: String
    ): Int

    @Query(
        """
        UPDATE attachments
        SET lastOpenedAt = :lastOpenedAt
        WHERE `key` = :attachmentKey
        """
    )
    abstract suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long)

    @Query(
        """
        UPDATE attachments
        SET lastReadPage = :lastReadPage,
            totalPages = CASE WHEN :totalPages > 0 THEN :totalPages ELSE totalPages END,
            lastOpenedAt = CASE WHEN :lastOpenedAt > 0 THEN :lastOpenedAt ELSE lastOpenedAt END
        WHERE `key` = :attachmentKey
        """
    )
    abstract suspend fun updateReadProgress(
        attachmentKey: String,
        lastReadPage: Int,
        totalPages: Int,
        lastOpenedAt: Long = System.currentTimeMillis()
    )

    @Query(
        """
        UPDATE attachments
        SET localCachePath = NULL,
            remoteETag = NULL,
            cachedSizeBytes = 0
        WHERE `key` = :attachmentKey
        """
    )
    abstract suspend fun clearAttachmentCache(attachmentKey: String)

    /**
     * Clears the cache columns only while the row still records [expectedPath]. The offline-truth
     * probe uses this so a concurrent download that committed a new pointer between the probe's
     * read and its write cannot be wiped by a stale probe.
     */
    @Query(
        """
        UPDATE attachments
        SET localCachePath = NULL,
            remoteETag = NULL,
            cachedSizeBytes = 0
        WHERE `key` = :attachmentKey AND localCachePath = :expectedPath
        """
    )
    abstract suspend fun clearAttachmentCacheIfPathMatches(
        attachmentKey: String,
        expectedPath: String
    ): Int

    @Query(
        """
        UPDATE attachments
        SET localCachePath = NULL,
            remoteETag = NULL,
            cachedSizeBytes = 0
        """
    )
    abstract suspend fun clearAllAttachmentCaches()

    @Query(
        """
        SELECT * FROM annotations
        WHERE parentAttachmentKey = :attachmentKey AND isDeleted = 0
        ORDER BY sortIndex ASC
        """
    )
    abstract fun observeAnnotationsForAttachment(attachmentKey: String): Flow<List<AnnotationEntity>>

    // -------------------------------------------------------------------------
    // Manual Bilingual Pairs (local-only)
    // -------------------------------------------------------------------------

    /**
     * The user-picked original <-> translation pair for [itemKey]. A row with only one side means
     * the user has picked the first file and not its counterpart yet; an empty Flow value means
     * "no manual pair", and automatic detection applies.
     */
    @Query("SELECT * FROM bilingual_pairs WHERE itemKey = :itemKey LIMIT 1")
    abstract fun observeBilingualPair(itemKey: String): Flow<BilingualPairEntity?>

    @Query("SELECT * FROM bilingual_pairs WHERE itemKey = :itemKey LIMIT 1")
    abstract suspend fun getBilingualPair(itemKey: String): BilingualPairEntity?

    /** Replaces the whole row for the pair's item; either attachment key may be null. */
    @Upsert
    abstract suspend fun upsertBilingualPair(pair: BilingualPairEntity)

    /**
     * Writes [pair] only while every side it names is still a live PDF of the pair's item.
     *
     * The liveness read and the upsert share one transaction, so they serialize against
     * [clearAllLibraryData] (also a transaction). A clear-all or account switch that deletes the
     * attachments first leaves nothing for this write to attach to; a write that lands first is
     * deleted by that wipe afterwards. Without this check an assignment coroutine already in IO
     * could upsert after the wipe and leave a pair pointing at deleted attachments.
     *
     * Returns false when nothing was written because a side is missing or no longer a live PDF.
     */
    @Transaction
    open suspend fun upsertBilingualPairIfAttachmentsLive(pair: BilingualPairEntity): Boolean =
        writeBilingualPairIfAttachmentsLive(
            pair = pair,
            attachmentsForItem = { itemKey -> getAttachmentsForItem(itemKey) },
            write = { livePair -> upsertBilingualPair(livePair) }
        )

    @Query("DELETE FROM bilingual_pairs WHERE itemKey = :itemKey")
    abstract suspend fun deleteBilingualPair(itemKey: String)

    @Query("DELETE FROM bilingual_pairs")
    abstract suspend fun deleteAllBilingualPairs()

    @Query(
        """
        SELECT ann.* FROM annotations ann
        INNER JOIN attachments att ON ann.parentAttachmentKey = att.`key`
        WHERE att.parentItemKey = :itemKey
          AND att.isDeleted = 0
          AND ann.isDeleted = 0
        ORDER BY ann.sortIndex ASC
        """
    )
    abstract fun observeAnnotationsForItem(itemKey: String): Flow<List<AnnotationEntity>>

    @Query("SELECT `key`, version FROM annotations WHERE `key` IN (:keys)")
    abstract suspend fun getAnnotationVersionsByKeys(keys: List<String>): List<SyncedRecordKeyVersion>

    open suspend fun getAnnotationVersionsByKeysChunked(
        keys: List<String>
    ): List<SyncedRecordKeyVersion> {
        val uniqueKeys = keys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return emptyList()
        if (uniqueKeys.size <= SQLITE_BIND_CHUNK) return getAnnotationVersionsByKeys(uniqueKeys)
        val result = ArrayList<SyncedRecordKeyVersion>(uniqueKeys.size)
        uniqueKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            result.addAll(getAnnotationVersionsByKeys(chunk))
        }
        return result
    }

    // -------------------------------------------------------------------------
    // Local Read Status, FTS Projections & Item Attachment Flags
    // -------------------------------------------------------------------------

    @Query(
        """
        SELECT * FROM attachments
        WHERE parentItemKey IN (:itemKeys)
        ORDER BY parentItemKey ASC, `key` ASC
        """
    )
    abstract suspend fun getAttachmentsForItemsChunk(itemKeys: List<String>): List<AttachmentEntity>

    open suspend fun getAttachmentsForItemsChunked(itemKeys: List<String>): List<AttachmentEntity> {
        val uniqueKeys = itemKeys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return emptyList()
        if (uniqueKeys.size <= SQLITE_BIND_CHUNK) return getAttachmentsForItemsChunk(uniqueKeys)
        val result = ArrayList<AttachmentEntity>()
        uniqueKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            result.addAll(getAttachmentsForItemsChunk(chunk))
        }
        return result
    }

    @Query("SELECT * FROM bilingual_pairs WHERE itemKey IN (:itemKeys)")
    abstract suspend fun getBilingualPairsForItemsChunk(itemKeys: List<String>): List<BilingualPairEntity>

    open suspend fun getBilingualPairsForItemsChunked(
        itemKeys: List<String>
    ): List<BilingualPairEntity> {
        val uniqueKeys = itemKeys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return emptyList()
        if (uniqueKeys.size <= SQLITE_BIND_CHUNK) return getBilingualPairsForItemsChunk(uniqueKeys)
        val result = ArrayList<BilingualPairEntity>()
        uniqueKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            result.addAll(getBilingualPairsForItemsChunk(chunk))
        }
        return result
    }

    @Query("SELECT * FROM items WHERE `key` IN (:keys)")
    abstract suspend fun getItemsByKeys(keys: List<String>): List<ItemEntity>

    open suspend fun getItemsByKeysChunked(keys: List<String>): List<ItemEntity> {
        val uniqueKeys = keys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return emptyList()
        if (uniqueKeys.size <= SQLITE_BIND_CHUNK) return getItemsByKeys(uniqueKeys)
        val result = ArrayList<ItemEntity>(uniqueKeys.size)
        uniqueKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            result.addAll(getItemsByKeys(chunk))
        }
        return result
    }

    /**
     * Narrow local-only projection used by [upsertItemsPreservingLocalState]: five local columns
     * plus the primary key, never `title`/`abstractNote`/`extra`/`creatorsJson`. Keeps the merge
     * read CursorWindow-safe for legacy rows written before the parser enforced its UTF-8
     * budgets. [getItemsByKeys] stays for callers that need full entities.
     */
    @Query(ITEM_LOCAL_STATES_BY_KEYS_SQL)
    abstract suspend fun getItemLocalStatesByKeys(keys: List<String>): List<ItemLocalStateRow>

    @Query("SELECT * FROM items WHERE deleted = 0 AND isTrashed = 0")
    abstract suspend fun getAllActiveItems(): List<ItemEntity>

    /**
     * Legacy unbounded tag read kept for compatibility tests; production FTS maintenance reads
     * tags per bounded parent batch via [getItemTagsForItemsChunk] instead. `ORDER BY itemKey,
     * tag` keeps the concatenated FTS `tagsText` identical between the full rebuild and the
     * incremental per-chunk rebuild.
     */
    @Query("SELECT * FROM item_tags ORDER BY itemKey, tag")
    abstract suspend fun getAllItemTags(): List<ItemTagEntity>

    @Query("SELECT * FROM notes WHERE isDeleted = 0")
    abstract suspend fun getAllActiveNotes(): List<NoteEntity>

    /**
     * Legacy unbounded FTS item projection kept for compatibility tests. [rebuildFtsIndex] now
     * reads active items in bounded keyset pages via [getActiveItemsForFtsFirstPage] and
     * [getActiveItemsForFtsAfterKey], and incremental maintenance reads bounded batches via
     * [getActiveItemsForFtsByKeysChunk]; production no longer calls this method.
     */
    @Query(
        """
        SELECT `key`, title, creatorsSummary, publicationTitle,
               SUBSTR(abstractNote, 1, 8000) AS abstractNote, creatorsJson
        FROM items
        WHERE deleted = 0 AND isTrashed = 0
        """
    )
    abstract suspend fun getAllActiveItemsForFts(): List<ItemFtsSourceRow>

    /**
     * Legacy unbounded FTS note projection kept for compatibility tests. Production rebuild and
     * incremental maintenance stream notes through [ACTIVE_NOTES_FOR_FTS_PAGE_SQL] via
     * [fetchActiveNotesForFtsPage] and no longer call this method.
     */
    @Query(
        """
        SELECT parentItemKey, title,
               SUBSTR(plainText, 1, 32000) AS plainText
        FROM notes
        WHERE isDeleted = 0 AND parentItemKey IS NOT NULL
        ORDER BY parentItemKey, rowid
        """
    )
    abstract suspend fun getAllActiveNotesForFts(): List<NoteFtsSourceRow>

    @Query(
        """
        UPDATE items
        SET isRead = :isRead,
            lastReadAt = CASE WHEN :lastReadAt > 0 THEN :lastReadAt ELSE lastReadAt END
        WHERE `key` = :itemKey
        """
    )
    abstract suspend fun markItemRead(itemKey: String, isRead: Boolean, lastReadAt: Long = 0L)

    /**
     * Flips the item's local read flag in one statement. `isRead = 0` reads the row's value
     * *before* the update, so only a row that was unread gets `lastReadAt`; marking unread keeps
     * the timestamp, like [markItemRead]. A key the library no longer has updates nothing and is
     * not recreated.
     */
    @Query(TOGGLE_ITEM_READ_STATUS_SQL)
    abstract suspend fun toggleItemRead(itemKey: String, lastReadAt: Long): Int

    @Query(
        """
        UPDATE items SET
            hasPdfAttachment = EXISTS(
                SELECT 1 FROM attachments a
                WHERE a.parentItemKey = items.`key`
                  AND a.isDeleted = 0
                  AND (a.contentType = 'application/pdf' OR LOWER(a.filename) LIKE '%.pdf')
            ),
            hasBilingualDualPdf = EXISTS(
                SELECT 1 FROM attachments a
                WHERE a.parentItemKey = items.`key`
                  AND a.isDeleted = 0
                  AND a.isBilingualDual = 1
                  AND (a.contentType = 'application/pdf' OR LOWER(a.filename) LIKE '%.pdf')
            ),
            hasCachedPdf = EXISTS(
                SELECT 1 FROM attachments a
                WHERE a.parentItemKey = items.`key`
                  AND a.isDeleted = 0
                  AND a.localCachePath IS NOT NULL
                  AND a.localCachePath != ''
            )
        WHERE `key` = :itemKey
        """
    )
    abstract suspend fun refreshItemAttachmentFlags(itemKey: String)

    @Query(
        """
        UPDATE items SET
            hasPdfAttachment = EXISTS(
                SELECT 1 FROM attachments a
                WHERE a.parentItemKey = items.`key`
                  AND a.isDeleted = 0
                  AND (a.contentType = 'application/pdf' OR LOWER(a.filename) LIKE '%.pdf')
            ),
            hasBilingualDualPdf = EXISTS(
                SELECT 1 FROM attachments a
                WHERE a.parentItemKey = items.`key`
                  AND a.isDeleted = 0
                  AND a.isBilingualDual = 1
                  AND (a.contentType = 'application/pdf' OR LOWER(a.filename) LIKE '%.pdf')
            ),
            hasCachedPdf = EXISTS(
                SELECT 1 FROM attachments a
                WHERE a.parentItemKey = items.`key`
                  AND a.isDeleted = 0
                  AND a.localCachePath IS NOT NULL
                  AND a.localCachePath != ''
            )
        """
    )
    abstract suspend fun refreshAllItemAttachmentFlags()

    /**
     * Refreshes the three attachment-derived flags for exactly [itemKeys] in one transaction.
     * Used by sync batches and cache maintenance so a large library no longer needs the full
     * `refreshAllItemAttachmentFlags()` scan on every write. Each lookup is an index point query
     * via `index_attachments_parentItemKey_isDeleted_isBilingualDual`.
     */
    @Transaction
    open suspend fun refreshAttachmentFlagsForItems(itemKeys: List<String>) {
        itemKeys.asSequence()
            .filter { it.isNotBlank() }
            .distinct()
            .forEach { refreshItemAttachmentFlags(it) }
    }

    @Query(
        """
        SELECT DISTINCT parentItemKey FROM notes
        WHERE parentItemKey IS NOT NULL AND parentItemKey != ''
          AND `key` IN (:noteKeys)
        """
    )
    abstract suspend fun getNoteParentItemKeysChunk(noteKeys: List<String>): List<String>

    /**
     * Chunk-safe wrapper over [getNoteParentItemKeysChunk] so callers can map changed notes
     * (including deleted/trashed ones) back to the items whose FTS rows must be refreshed.
     */
    open suspend fun getNoteParentItemKeysChunked(noteKeys: List<String>): List<String> {
        val uniqueKeys = noteKeys.filter { it.isNotBlank() }.distinct()
        if (uniqueKeys.isEmpty()) return emptyList()
        val parents = LinkedHashSet<String>()
        uniqueKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            getNoteParentItemKeysChunk(chunk).forEach { parent ->
                if (parent.isNotBlank()) parents.add(parent)
            }
        }
        return parents.toList()
    }

    // -------------------------------------------------------------------------
    // Sync State
    // -------------------------------------------------------------------------

    @Query("SELECT * FROM sync_state WHERE id = 1 LIMIT 1")
    abstract fun observeSyncState(): Flow<SyncStateEntity?>

    @Query("SELECT * FROM sync_state WHERE id = 1 LIMIT 1")
    abstract suspend fun getSyncState(): SyncStateEntity?

    @Upsert
    abstract suspend fun upsertSyncState(state: SyncStateEntity)

    // -------------------------------------------------------------------------
    // Batch Upsert, Delete & FTS Index Rebuild
    // -------------------------------------------------------------------------

    @Upsert
    abstract suspend fun upsertCollections(collections: List<CollectionEntity>)

    @Upsert
    abstract suspend fun upsertItems(items: List<ItemEntity>)

    @Upsert
    abstract suspend fun upsertItemCollectionCrossRefs(refs: List<ItemCollectionCrossRef>)

    @Query("DELETE FROM item_collections WHERE itemKey IN (:itemKeys)")
    abstract suspend fun deleteCollectionsForItemsChunk(itemKeys: List<String>)

    @Upsert
    abstract suspend fun upsertItemTags(tags: List<ItemTagEntity>)

    @Query("DELETE FROM item_tags WHERE itemKey IN (:itemKeys)")
    abstract suspend fun deleteTagsForItemsChunk(itemKeys: List<String>)

    @Upsert
    abstract suspend fun upsertNotes(notes: List<NoteEntity>)

    @Upsert
    abstract suspend fun upsertAttachments(attachments: List<AttachmentEntity>)

    @Upsert
    abstract suspend fun upsertAnnotations(annotations: List<AnnotationEntity>)

    @Query("UPDATE collections SET isDeleted = 1 WHERE `key` IN (:keys)")
    abstract suspend fun markCollectionsDeletedChunk(keys: List<String>)

    @Query("UPDATE items SET deleted = 1 WHERE `key` IN (:keys)")
    abstract suspend fun markItemsDeletedChunk(keys: List<String>)

    @Query("UPDATE notes SET isDeleted = 1 WHERE `key` IN (:keys)")
    abstract suspend fun markNotesDeletedChunk(keys: List<String>)

    @Query("UPDATE attachments SET isDeleted = 1 WHERE `key` IN (:keys)")
    abstract suspend fun markAttachmentsDeletedChunk(keys: List<String>)

    @Query("UPDATE annotations SET isDeleted = 1 WHERE `key` IN (:keys)")
    abstract suspend fun markAnnotationsDeletedChunk(keys: List<String>)

    @Query(DELETE_ALL_FTS_SQL)
    abstract suspend fun deleteAllFts()

    /**
     * Deletes the FTS rows of exactly [itemKeys]. FTS4 has no unique constraint on `itemKey`,
     * so incremental maintenance always deletes before re-inserting. Runs once per 500-key chunk
     * on the incremental path; duplicate keys are harmless.
     */
    @Query(DELETE_FTS_ENTRIES_FOR_ITEMS_CHUNK_SQL)
    abstract suspend fun deleteFtsEntriesForItemsChunk(itemKeys: List<String>)

    /**
     * Writes the row that says `item_fts` is behind the library: some items were persisted without
     * their FTS rows and a whole-index rebuild is owed. A full sync writes its batches that way and
     * rebuilds once at its end, so this runs in the same transaction as every such batch.
     *
     * The row lives in the index it describes, under a reserved `docid` no ordinary insert can take
     * (rows written by [insertFtsEntries] get the next free docid) and with every indexed column
     * empty, so no `MATCH` can return it. It is gone the moment the index is rebuilt, because
     * [rebuildFtsIndex] and [clearAllLibraryData] start with `DELETE FROM item_fts`: the mark can
     * never outlive the rebuild it asks for, and no rebuild can leave it behind. [isFtsRebuildPending]
     * is a rowid lookup, so a sync can ask on every run. Kept as a `const` so
     * [io.github.lionelsy.zoteroreader.data.db.FtsRebuildPendingMarkerSqlTest] can run the same SQL.
     */
    @Query(FTS_REBUILD_PENDING_MARKER_SQL)
    abstract suspend fun markFtsRebuildPending()

    /** Whether a full sync left [markFtsRebuildPending] behind; see [FTS_REBUILD_PENDING_CHECK_SQL]. */
    @Query(FTS_REBUILD_PENDING_CHECK_SQL)
    abstract suspend fun isFtsRebuildPending(): Boolean

    /**
     * First keyset page of active FTS item projections, ordered by SQLite BINARY `key`. Mirrors
     * [getAllActiveItemsForFts] so full and incremental rebuilds index identical content.
     */
    @Query(ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL)
    abstract suspend fun getActiveItemsForFtsFirstPage(limit: Int): List<ItemFtsSourceRow>

    /** Continuation page: active FTS item projections with `key` strictly greater than [afterKey]. */
    @Query(ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL)
    abstract suspend fun getActiveItemsForFtsAfterKey(
        afterKey: String,
        limit: Int
    ): List<ItemFtsSourceRow>

    /**
     * One bounded page of active notes for a parent batch (at most 25 parents, at most [limit]
     * rows), ordered by `(parentItemKey, rowid)` so repeated content keeps insertion order.
     * `rowid AS rowId` projects the real SQLite row id; never reads `htmlContent`.
     */
    @Query(ACTIVE_NOTES_FOR_FTS_PAGE_SQL)
    abstract suspend fun getActiveNotesForFtsPage(
        parentItemKeys: List<String>,
        limit: Int,
        offset: Int
    ): List<NoteFtsPageRow>

    /**
     * Stable notes-page adapter used by the paging engine and incremental maintenance. The
     * primary implementation reads the bounded `@Query` window directly from SQLite; tests
     * override this single method to drive the paging engine from an in-memory fixture.
     */
    open suspend fun fetchActiveNotesForFtsPage(
        request: FtsNotesPageRequest
    ): List<NoteFtsPageRow> =
        getActiveNotesForFtsPage(request.parentItemKeys, request.limit, request.offset)

    /**
     * FTS source projection for a bounded key chunk. Mirrors [getAllActiveItemsForFts] so
     * incremental and full rebuilds index identical content. SQL `IN` ignores duplicate binds.
     */
    @Query(ACTIVE_ITEMS_FOR_FTS_BY_KEYS_CHUNK_SQL)
    abstract suspend fun getActiveItemsForFtsByKeysChunk(itemKeys: List<String>): List<ItemFtsSourceRow>

    /**
     * Legacy whole-chunk note projection kept for compatibility tests only; production rebuild
     * and incremental maintenance no longer call this method and stream notes through
     * [ACTIVE_NOTES_FOR_FTS_PAGE_SQL] instead. Never reads `htmlContent`.
     */
    @Query(ACTIVE_NOTES_FOR_FTS_BY_PARENTS_CHUNK_SQL)
    abstract suspend fun getActiveNotesForFtsByParentsChunk(parentItemKeys: List<String>): List<NoteFtsSourceRow>

    /** Tags for a bounded parent batch, ordered by `(itemKey, tag)` BINARY. */
    @Query(ITEM_TAGS_FOR_ITEMS_CHUNK_SQL)
    abstract suspend fun getItemTagsForItemsChunk(itemKeys: List<String>): List<ItemTagEntity>

    @Insert
    abstract suspend fun insertFtsEntries(entries: List<ItemFtsEntity>)

    @Query("DELETE FROM collections")
    abstract suspend fun deleteAllCollections()

    @Query("DELETE FROM items")
    abstract suspend fun deleteAllItems()

    @Query("DELETE FROM item_collections")
    abstract suspend fun deleteAllItemCollections()

    @Query("DELETE FROM item_tags")
    abstract suspend fun deleteAllItemTags()

    @Query("DELETE FROM notes")
    abstract suspend fun deleteAllNotes()

    @Query("DELETE FROM attachments")
    abstract suspend fun deleteAllAttachments()

    @Query("DELETE FROM annotations")
    abstract suspend fun deleteAllAnnotations()

    @Query("DELETE FROM sync_state")
    abstract suspend fun deleteSyncState()

    // -------------------------------------------------------------------------
    // Chunk-Safe Transactional Merge Helpers
    // -------------------------------------------------------------------------

    @Transaction
    open suspend fun upsertItemsPreservingLocalState(items: List<ItemEntity>) {
        if (items.isEmpty()) return
        val existingMap = HashMap<String, ItemLocalStateRow>(items.size)
        items.map { it.key }.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            getItemLocalStatesByKeys(chunk).forEach { existingMap[it.key] = it }
        }
        val merged = items.map { incoming ->
            val prev = existingMap[incoming.key]
            if (prev == null) {
                incoming
            } else {
                incoming.copy(
                    isRead = prev.isRead, lastReadAt = prev.lastReadAt,
                    hasPdfAttachment = prev.hasPdfAttachment, hasBilingualDualPdf = prev.hasBilingualDualPdf,
                    hasCachedPdf = prev.hasCachedPdf
                )
            }
        }
        upsertItems(merged)
    }

    /**
     * Upserts remote attachment metadata while preserving local PDF cache pointers and
     * reading progress ([lastOpenedAt], [lastReadPage], [totalPages]) unless the remote
     * filename or content checksum ([AttachmentEntity.md5]) changed, or the attachment
     * was trashed/deleted remotely.
     *
     * @return List of invalidated local cache file paths that callers should remove from disk
     * so replaced/renamed/deleted attachments do not leave orphaned PDFs behind.
     */
    @Transaction
    open suspend fun upsertAttachmentsPreservingCache(
        attachments: List<AttachmentEntity>
    ): List<String> {
        if (attachments.isEmpty()) return emptyList()
        val existingMap = HashMap<String, AttachmentEntity>(attachments.size)
        attachments.map { it.key }.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            getAttachmentsByKeys(chunk).forEach { existingMap[it.key] = it }
        }
        val invalidatedPaths = ArrayList<String>()
        val merged = attachments.map { incoming ->
            val prev = existingMap[incoming.key]
            if (prev == null) {
                incoming
            } else {
                val sameFilename = prev.filename == incoming.filename || incoming.filename.isBlank()
                val sameMd5 = prev.md5.isNullOrBlank() ||
                    incoming.md5.isNullOrBlank() ||
                    prev.md5.equals(incoming.md5, ignoreCase = true)
                val sameFile = !incoming.isDeleted && sameFilename && sameMd5
                if (sameFile) {
                    incoming.copy(
                        localCachePath = incoming.localCachePath ?: prev.localCachePath,
                        remoteETag = incoming.remoteETag ?: prev.remoteETag,
                        cachedSizeBytes = if (incoming.cachedSizeBytes > 0L) incoming.cachedSizeBytes else prev.cachedSizeBytes,
                        lastOpenedAt = maxOf(incoming.lastOpenedAt, prev.lastOpenedAt),
                        lastReadPage = if (incoming.lastReadPage > 0) incoming.lastReadPage else prev.lastReadPage,
                        totalPages = if (incoming.totalPages > 0) incoming.totalPages else prev.totalPages
                    )
                } else {
                    prev.localCachePath?.takeIf { it.isNotBlank() }?.let { invalidatedPaths.add(it) }
                    incoming.copy(
                        localCachePath = null,
                        remoteETag = null,
                        cachedSizeBytes = 0L,
                        lastOpenedAt = prev.lastOpenedAt,
                        lastReadPage = if (sameFilename && !incoming.isDeleted) prev.lastReadPage else 0,
                        totalPages = if (sameFilename && !incoming.isDeleted) prev.totalPages else 0
                    )
                }
            }
        }
        upsertAttachments(merged)
        return invalidatedPaths
    }

    @Transaction
    open suspend fun replaceItemRelations(
        itemKeys: List<String>,
        crossRefs: List<ItemCollectionCrossRef>,
        tags: List<ItemTagEntity>
    ) {
        if (itemKeys.isEmpty()) return
        itemKeys.chunked(SQLITE_BIND_CHUNK).forEach { chunk ->
            deleteCollectionsForItemsChunk(chunk)
            deleteTagsForItemsChunk(chunk)
        }
        if (crossRefs.isNotEmpty()) {
            upsertItemCollectionCrossRefs(crossRefs)
        }
        if (tags.isNotEmpty()) {
            upsertItemTags(tags)
        }
    }

    /**
     * Persists a single Zotero sync batch atomically in one transaction to minimize Room
     * `InvalidationTracker` churn during large-library syncs.
     *
     * @return Local PDF cache paths invalidated by remote filename/MD5 changes or deletion.
     */
    @Transaction
    open suspend fun persistSyncBatch(
        items: List<ItemEntity>,
        itemKeysForRelations: List<String>,
        collectionRefs: List<ItemCollectionCrossRef>,
        tags: List<ItemTagEntity>,
        attachments: List<AttachmentEntity>,
        notes: List<NoteEntity>,
        annotations: List<AnnotationEntity>
    ): List<String> {
        if (items.isNotEmpty()) {
            upsertItemsPreservingLocalState(items)
            replaceItemRelations(
                itemKeys = itemKeysForRelations,
                crossRefs = collectionRefs,
                tags = tags
            )
        }
        val invalidatedPaths = if (attachments.isNotEmpty()) {
            upsertAttachmentsPreservingCache(attachments)
        } else {
            emptyList()
        }
        if (notes.isNotEmpty()) {
            upsertNotes(notes)
        }
        if (annotations.isNotEmpty()) {
            upsertAnnotations(annotations)
        }
        return invalidatedPaths
    }

    /**
     * Same contract as [persistSyncBatch] but also keeps derived state in step with the batch,
     * inside one transaction:
     * - With [maintainFts] true, FTS rows for the touched items (and for parents of touched notes)
     *   are rebuilt incrementally instead of rebuilding the whole index after a sync. Parents that
     *   notes were moved away from are refreshed too so their stale note text is cleared.
     * - With [maintainFts] false, the batch's FTS rows are not touched: a full sync pays for one
     *   whole-index rebuild at its end instead of every batch, and [markFtsRebuildPending] records
     *   the debt in that same transaction. A cancelled, failed or killed full sync therefore never
     *   leaves persisted items unindexed without a mark: the sync attempts the repair at most once
     *   on its way out, and a mark left by a killed process is repaired by the next sync before it
     *   does anything else. If a whole-index rebuild already failed in the same run, the repair is
     *   skipped and the mark stays for the next run. The rebuild (`DELETE FROM item_fts` inside
     *   [rebuildFtsIndex]) clears the mark with it.
     * - Attachment-derived item flags (`hasPdfAttachment`, `hasBilingualDualPdf`, `hasCachedPdf`)
     *   are refreshed for every item in the batch as well as the parents of touched attachments,
     *   including the previous parents of attachments moved to another item or to standalone.
     *   A batch can contain the attachment before (or without) a re-delivered parent item, and the
     *   inserted item row starts with all flags false; refreshing only attachment parents would
     *   leave the parent stale until the next unrelated attachment change.
     *
     * @return Local PDF cache paths invalidated by remote filename/MD5 changes or deletion.
     */
    @Transaction
    open suspend fun persistSyncBatchAndMaintainDerivedState(
        items: List<ItemEntity>,
        itemKeysForRelations: List<String>,
        collectionRefs: List<ItemCollectionCrossRef>,
        tags: List<ItemTagEntity>,
        attachments: List<AttachmentEntity>,
        notes: List<NoteEntity>,
        annotations: List<AnnotationEntity>,
        maintainFts: Boolean = true
    ): List<String> {
        val previousNoteParents = if (notes.isEmpty()) {
            emptyList()
        } else {
            getNoteParentItemKeysChunked(notes.map { it.key })
        }
        val previousAttachmentParents = if (attachments.isEmpty()) {
            emptyList()
        } else {
            getAttachmentsByKeysChunked(attachments.map { it.key })
                .mapNotNull { it.parentItemKey }
        }
        val invalidatedPaths = persistSyncBatch(
            items = items,
            itemKeysForRelations = itemKeysForRelations,
            collectionRefs = collectionRefs,
            tags = tags,
            attachments = attachments,
            notes = notes,
            annotations = annotations
        )
        if (maintainFts) {
            rebuildFtsIndexForItems(
                itemKeysForRelations + notes.mapNotNull { it.parentItemKey } + previousNoteParents
            )
        } else {
            markFtsRebuildPending()
        }
        refreshAttachmentFlagsForItems(
            (
                items.map { it.key } +
                    attachments.mapNotNull { it.parentItemKey } +
                    previousAttachmentParents
            ).distinct()
        )
        return invalidatedPaths
    }

    @Transaction
    open suspend fun markKeysDeleted(
        collectionKeys: List<String> = emptyList(),
        itemKeys: List<String> = emptyList(),
        noteKeys: List<String> = emptyList(),
        attachmentKeys: List<String> = emptyList(),
        annotationKeys: List<String> = emptyList()
    ) {
        collectionKeys.chunked(SQLITE_BIND_CHUNK).forEach { markCollectionsDeletedChunk(it) }
        itemKeys.chunked(SQLITE_BIND_CHUNK).forEach {
            markItemsDeletedChunk(it)
            deleteCollectionsForItemsChunk(it)
            deleteTagsForItemsChunk(it)
        }
        noteKeys.chunked(SQLITE_BIND_CHUNK).forEach { markNotesDeletedChunk(it) }
        attachmentKeys.chunked(SQLITE_BIND_CHUNK).forEach { markAttachmentsDeletedChunk(it) }
        annotationKeys.chunked(SQLITE_BIND_CHUNK).forEach { markAnnotationsDeletedChunk(it) }
    }

    /**
     * Applies a `/deleted` payload and all of its derived maintenance (attachment flags, FTS rows)
     * inside ONE transaction, so no observer can see the tombstones while stale derived state is
     * still visible. The pre-delete reads necessarily run inside the same transaction: they map
     * deleted keys back to the item rows that must be re-indexed.
     *
     * Caller contract for [itemKeys]: keys must already be trimmed and non-empty, as produced by
     * the `/deleted` parser; their order is preserved and duplicates are allowed. Delete is
     * idempotent and active rows come only from the distinct note parents, so a duplicate key
     * cannot produce a duplicate FTS row. Any other direct caller must normalize its keys first.
     *
     * With [maintainFts] false (a full sync, which rebuilds the whole index once at its end) the
     * transaction records the pending rebuild marker instead of re-indexing the touched keys.
     * With [maintainFts] true, [rebuildFtsIndexForNormalizedItems] refreshes `uniqueItems +
     * noteParentKeys` (concatenated without deduplication).
     *
     * @return Local PDF cache paths that must be removed from disk.
     */
    @Transaction
    open suspend fun applyDeletedKeysAndMaintainDerivedState(
        collectionKeys: List<String>,
        itemKeys: List<String>,
        maintainFts: Boolean = true
    ): List<String> {
        val uniqueItems = itemKeys
        val staleAttachments = if (uniqueItems.isEmpty()) {
            emptyList()
        } else {
            getAttachmentsByKeysChunked(uniqueItems)
        }
        val invalidatedPaths = staleAttachments.mapNotNull { attachment ->
            attachment.localCachePath?.takeIf { it.isNotBlank() }
        }
        val noteParentKeys = if (uniqueItems.isEmpty()) {
            emptyList()
        } else {
            getNoteParentItemKeysChunked(uniqueItems)
        }
        markKeysDeleted(
            collectionKeys = collectionKeys,
            itemKeys = uniqueItems,
            noteKeys = uniqueItems,
            attachmentKeys = uniqueItems,
            annotationKeys = uniqueItems
        )
        refreshAttachmentFlagsForItems(staleAttachments.mapNotNull { it.parentItemKey })
        if (maintainFts) {
            rebuildFtsIndexForNormalizedItems(uniqueItems + noteParentKeys)
        } else if (uniqueItems.isNotEmpty() || noteParentKeys.isNotEmpty()) {
            markFtsRebuildPending()
        }
        return invalidatedPaths
    }

    /**
     * Rebuilds the whole FTS index inside one transaction without materialising the whole
     * library. The first statement is [deleteAllFts] (old rows and the pending-rebuild marker),
     * even on an empty library. Active items are read in keyset pages of 100 keys ordered by
     * SQLite BINARY `key`; each page is split into 25-parent batches, and each batch reads its
     * tags and streams its notes in pages of 32 rows ordered by `(parentItemKey, rowid)` before
     * inserting at most one row per parent. Output matches [rebuildFtsIndexForItems].
     */
    @Transaction
    open suspend fun rebuildFtsIndex() {
        rebuildFtsIndexInPages(
            fetchFirstPage = { limit -> getActiveItemsForFtsFirstPage(limit) },
            fetchAfterKeyPage = { afterKey, limit -> getActiveItemsForFtsAfterKey(afterKey, limit) },
            fetchTags = { keys -> getItemTagsForItemsChunk(keys) },
            fetchNotesPage = { request -> fetchActiveNotesForFtsPage(request) },
            insertEntries = { entries -> insertFtsEntries(entries) },
            deleteAllFts = { deleteAllFts() }
        )
    }

    /**
     * Incrementally refreshes the FTS rows of exactly [itemKeys] (the affected items plus the
     * parents of any changed notes). Used after every sync batch so a large library no longer
     * pays a full index rebuild per sync.
     *
     * Keys that are no longer active (deleted, trashed, or unknown) simply lose their stale FTS
     * rows, so deletions are reflected without a follow-up call. Input keys are trimmed, blank
     * keys dropped and duplicates removed before maintenance. Deletes stay in chunks of 500 keys;
     * active items, tags, notes and inserts use batches of at most 25 parents with notes streamed
     * in pages of 32 rows. Entry assembly and paging are shared with [rebuildFtsIndex] so both
     * paths index identical fields and truncation limits.
     */
    @Transaction
    open suspend fun rebuildFtsIndexForItems(itemKeys: List<String>) {
        rebuildFtsForItemKeys(
            itemKeys = itemKeys,
            fetchActiveItems = { keys -> getActiveItemsForFtsByKeysChunk(keys) },
            fetchTags = { keys -> getItemTagsForItemsChunk(keys) },
            fetchNotesPage = { request -> fetchActiveNotesForFtsPage(request) },
            deleteEntries = { keys -> deleteFtsEntriesForItemsChunk(keys) },
            insertEntries = { entries -> insertFtsEntries(entries) }
        )
    }

    /**
     * Normalized incremental rebuild: the caller guarantees that [keys] are already trimmed and
     * non-empty, and duplicates are allowed. Keys are taken as-is, with no second trim, blank
     * filter or distinct pass. Each duplicate delete is idempotent (`DELETE FROM item_fts WHERE
     * itemKey IN (...)`), and active rows come from a SQL `IN` lookup that matches each active
     * item once, so a duplicate never produces a duplicate FTS row. The 500-key delete chunks
     * and the 25-parent active/tag/notes/insert batches (with their upper-bound checks) match
     * [rebuildFtsIndexForItems].
     *
     * Not annotated with `@Transaction`: it runs inside the transaction of its caller
     * ([applyDeletedKeysAndMaintainDerivedState]); empty input returns without any DAO call.
     */
    internal suspend fun rebuildFtsIndexForNormalizedItems(keys: List<String>) {
        if (keys.isEmpty()) return
        rebuildFtsForNormalizedItemKeys(
            keys = keys,
            fetchActiveItems = { chunk -> getActiveItemsForFtsByKeysChunk(chunk) },
            fetchTags = { chunk -> getItemTagsForItemsChunk(chunk) },
            fetchNotesPage = { request -> fetchActiveNotesForFtsPage(request) },
            deleteEntries = { chunk -> deleteFtsEntriesForItemsChunk(chunk) },
            insertEntries = { entries -> insertFtsEntries(entries) }
        )
    }

    @Transaction
    open suspend fun clearAllLibraryData() {
        deleteAllFts()
        // Local-only user choices are part of the library too: a "clear all" or an account switch
        // must not leave a pairing pointing at attachments that no longer exist.
        deleteAllBilingualPairs()
        deleteAllAnnotations()
        deleteAllAttachments()
        deleteAllNotes()
        deleteAllItemTags()
        deleteAllItemCollections()
        deleteAllItems()
        deleteAllCollections()
        deleteSyncState()
    }

    /**
     * Thin wrapper for tests that reach this private member by reflection; delegates to the
     * shared streaming builder used by the paged rebuild.
     */
    private fun buildBoundedFtsNotesText(notes: List<NoteFtsSourceRow>): String =
        buildBoundedFtsNotesTextRows(notes)

    companion object {
        internal const val SQLITE_BIND_CHUNK = 500
        internal const val FTS_INSERT_BATCH = 200

        /**
         * Exact statement behind [observeContinueReadingTargetLive]: active item + undeleted PDF
         * attachment owned by it (`isPdf` mirrored case-insensitively). Only `items` and
         * `attachments` are referenced; kept as a `const` so
         * [io.github.lionelsy.zoteroreader.data.db.ContinueReadingTargetLiveSqlTest] executes it.
         */
        internal const val CONTINUE_READING_TARGET_LIVE_SQL =
            "SELECT EXISTS(" +
                "SELECT 1 FROM items i " +
                "WHERE i.`key` = :itemKey AND i.deleted = 0 AND i.isTrashed = 0 " +
                "AND EXISTS(" +
                "SELECT 1 FROM attachments a " +
                "WHERE a.`key` = :attachmentKey " +
                "AND a.parentItemKey = :itemKey " +
                "AND a.isDeleted = 0 " +
                "AND (LOWER(a.contentType) = 'application/pdf' OR LOWER(a.filename) LIKE '%.pdf')" +
                "))"

        /** First keyset page of active FTS source rows, ordered by SQLite BINARY `key`. */
        internal const val ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL =
            "SELECT `key`, title, creatorsSummary, publicationTitle, " +
                "SUBSTR(abstractNote, 1, 8000) AS abstractNote, creatorsJson " +
                "FROM items WHERE deleted = 0 AND isTrashed = 0 " +
                "ORDER BY `key` LIMIT :limit"

        /** Continuation keyset page: active FTS source rows with `key` greater than the last key. */
        internal const val ACTIVE_ITEMS_FOR_FTS_AFTER_KEY_PAGE_SQL =
            "SELECT `key`, title, creatorsSummary, publicationTitle, " +
                "SUBSTR(abstractNote, 1, 8000) AS abstractNote, creatorsJson " +
                "FROM items WHERE deleted = 0 AND isTrashed = 0 AND `key` > :afterKey " +
                "ORDER BY `key` LIMIT :limit"

        /**
         * One bounded page of active notes for a parent batch, ordered by `(parentItemKey, rowid)`.
         * `rowid AS rowId` projects the SQLite implicit row id; `plainText` is capped to 32,000
         * code points by SQLite SUBSTR and `htmlContent` is never read.
         */
        internal const val ACTIVE_NOTES_FOR_FTS_PAGE_SQL =
            "SELECT parentItemKey, title, SUBSTR(plainText, 1, 32000) AS plainText, rowid AS rowId " +
                "FROM notes WHERE isDeleted = 0 AND parentItemKey IS NOT NULL " +
                "AND parentItemKey IN (:parentItemKeys) " +
                "ORDER BY parentItemKey, rowid LIMIT :limit OFFSET :offset"

        /**
         * Tags for a bounded item-key chunk. `ORDER BY itemKey, tag` keeps the concatenated FTS
         * `tagsText` identical between the full rebuild and the incremental rebuild.
         */
        internal const val ITEM_TAGS_FOR_ITEMS_CHUNK_SQL =
            "SELECT * FROM item_tags WHERE itemKey IN (:itemKeys) ORDER BY itemKey, tag"

        /**
         * Deletes the FTS rows of an incremental key chunk. FTS4 has no unique constraint on
         * `itemKey`, so incremental maintenance always deletes before re-inserting.
         */
        internal const val DELETE_FTS_ENTRIES_FOR_ITEMS_CHUNK_SQL =
            "DELETE FROM item_fts WHERE itemKey IN (:itemKeys)"

        /**
         * Active FTS source rows for a bounded item-key chunk. Mirrors
         * [ACTIVE_ITEMS_FOR_FTS_FIRST_PAGE_SQL]; SQL `IN` ignores duplicate bind values.
         */
        internal const val ACTIVE_ITEMS_FOR_FTS_BY_KEYS_CHUNK_SQL =
            "SELECT `key`, title, creatorsSummary, publicationTitle, " +
                "SUBSTR(abstractNote, 1, 8000) AS abstractNote, creatorsJson " +
                "FROM items WHERE deleted = 0 AND isTrashed = 0 AND `key` IN (:itemKeys)"

        /**
         * Legacy note projection for a bounded item-key chunk. Retained with its `@Query`
         * declaration for compatibility tests only; production rebuild and incremental
         * maintenance stream notes through [ACTIVE_NOTES_FOR_FTS_PAGE_SQL] instead.
         */
        internal const val ACTIVE_NOTES_FOR_FTS_BY_PARENTS_CHUNK_SQL =
            "SELECT parentItemKey, title, SUBSTR(plainText, 1, 32000) AS plainText " +
                "FROM notes WHERE isDeleted = 0 AND parentItemKey IS NOT NULL " +
                "AND parentItemKey IN (:parentItemKeys) ORDER BY parentItemKey, rowid"

        /**
         * The row [markFtsRebuildPending] writes: docid -1 (never handed out to an ordinary insert)
         * and a key no Zotero record can have, with every indexed column empty. `OR IGNORE` keeps a
         * second full-sync batch in the same run from failing on the primary key.
         */
        internal const val FTS_REBUILD_PENDING_MARKER_SQL =
            "INSERT OR IGNORE INTO item_fts(docid, itemKey, title, creatorsSummary, creatorsText, " +
                "publicationTitle, abstractNote, tagsText, notesText) " +
                "VALUES(-1, '__fts_rebuild_pending__', '', '', '', '', '', '', '')"

        /** Rowid lookup for the row above; the FTS4 `docid` is what makes it cheap. */
        internal const val FTS_REBUILD_PENDING_CHECK_SQL =
            "SELECT EXISTS(SELECT 1 FROM item_fts WHERE docid = -1)"

        /**
         * The production cleanup behind [deleteAllFts]; kept as a `const` so
         * [io.github.lionelsy.zoteroreader.data.db.FtsRebuildPendingMarkerSqlTest] runs the exact
         * statement and proves it removes the pending-rebuild marker too.
         */
        internal const val DELETE_ALL_FTS_SQL = "DELETE FROM item_fts"

        internal const val SAFE_DIRECT_NOTE_CHARS = 350_000
        internal const val NOTE_SUBSTR_CHUNK_CHARS = 200_000
        internal const val MAX_SAFE_NOTE_HTML_CHARS = 4_000_000
        internal const val MAX_SAFE_NOTE_PLAIN_CHARS = 500_000

        internal const val NOTE_LOAD_MAX_ATTEMPTS = 3

        /**
         * Exact note-loading statements behind [getNoteMetaWithLengths], [getNoteByKeyDirect],
         * [getNoteHtmlChunk] and [getNotePlainTextChunk]; kept as `const`s so `NoteLoadSqlTest` runs
         * the same SQL on sqlite-jdbc (code-point LENGTH/SUBSTR, NULL vs "" and one-version snapshots).
         */
        internal const val NOTE_META_WITH_LENGTHS_SQL = """
            SELECT `key`,
                   parentItemKey,
                   title,
                   dateAdded,
                   dateModified,
                   version,
                   isDeleted,
                   LENGTH(htmlContent) AS htmlLength,
                   LENGTH(plainText) AS plainTextLength
            FROM notes
            WHERE `key` = :noteKey
            LIMIT 1
        """
        internal const val NOTE_BY_KEY_DIRECT_SQL =
            "SELECT * FROM notes WHERE `key` = :noteKey LIMIT 1"
        internal const val NOTE_HTML_CHUNK_SQL =
            "SELECT SUBSTR(htmlContent, :offset, :length) FROM notes WHERE `key` = :noteKey LIMIT 1"
        internal const val NOTE_PLAIN_TEXT_CHUNK_SQL =
            "SELECT SUBSTR(plainText, :offset, :length) FROM notes WHERE `key` = :noteKey LIMIT 1"
        /** Per-item cap on concatenated notes text, shared with [BoundedFtsNotesTextBuilder]. */
        internal const val MAX_FTS_NOTES_TEXT_PER_ITEM = 32_000

        /**
         * Guard shared by every cross-item note query: a note is visible only while its parent item
         * is neither in the trash nor marked deleted. Zotero trashing an item flips only
         * `items.isTrashed`, so the child notes keep `notes.isDeleted = 0`; without this check they
         * would stay in the All notes list, its search and its sidebar badge while their parent
         * title turns null. `NOT EXISTS` also keeps standalone notes (`parentItemKey IS NULL`) and
         * notes whose parent row is missing, which must still show.
         *
         * The fragment is embedded in all six statements below so they cannot drift apart. The
         * single-item queries never reach a trashed item and keep their simpler predicates.
         */
        internal const val NOTE_PARENT_NOT_TRASHED_SQL =
            "NOT EXISTS (SELECT 1 FROM items p WHERE p.`key` = n.parentItemKey AND (p.deleted = 1 OR p.isTrashed = 1))"

        /**
         * Exact statement behind [observeAllNotes]. Kept as a `const` (referenced by the `@Query`
         * annotation) so [io.github.lionelsy.zoteroreader.data.db.NoteVisibilitySqlTest] can run
         * the same SQL on sqlite-jdbc and prove that notes under a trashed or deleted parent are
         * left out while standalone and orphaned notes stay.
         */
        internal const val ALL_NOTES_SQL = """
            SELECT n.* FROM notes n
            WHERE n.isDeleted = 0
              AND ${NOTE_PARENT_NOT_TRASHED_SQL}
            ORDER BY n.dateModified DESC
        """

        /**
         * Exact statement behind [observeAllNotesWithItemInfo]. Same visibility rule as
         * [ALL_NOTES_SQL]; the `LEFT JOIN` only supplies the parent title of the notes that pass.
         */
        internal const val ALL_NOTES_WITH_ITEM_INFO_SQL = """
            SELECT n.*, i.title AS parentItemTitle
            FROM notes n
            LEFT JOIN items i ON n.parentItemKey = i.`key` AND i.deleted = 0 AND i.isTrashed = 0
            WHERE n.isDeleted = 0
              AND ${NOTE_PARENT_NOT_TRASHED_SQL}
            ORDER BY n.dateModified DESC
        """

        /**
         * Exact statement behind [observeAllNotesCount]. Same visibility rule as [ALL_NOTES_SQL],
         * so the count and the list always agree.
         */
        internal const val ALL_NOTES_COUNT_SQL = """
            SELECT COUNT(*) FROM notes n
            WHERE n.isDeleted = 0
              AND ${NOTE_PARENT_NOT_TRASHED_SQL}
        """

        /**
         * Exact statement behind [observeAllNoteSummaries], the data source of the All notes list.
         * Same visibility rule as [ALL_NOTES_SQL]; the `LEFT JOIN` only supplies the parent title
         * of the notes that pass.
         */
        internal const val ALL_NOTE_SUMMARIES_SQL = """
            SELECT n.`key`,
                   n.parentItemKey,
                   n.title,
                   SUBSTR(n.plainText, 1, 500) AS previewText,
                   n.dateAdded,
                   n.dateModified,
                   i.title AS parentItemTitle
            FROM notes n
            LEFT JOIN items i ON n.parentItemKey = i.`key` AND i.deleted = 0 AND i.isTrashed = 0
            WHERE n.isDeleted = 0
              AND ${NOTE_PARENT_NOT_TRASHED_SQL}
            ORDER BY n.dateModified DESC
        """

        /**
         * Exact statement behind [observeSidebarCounts]. The `allNotes` scalar subquery keeps the
         * same visibility rule as [ALL_NOTES_COUNT_SQL], so the sidebar badge and the list agree.
         * Kept as a `const` for the same sqlite-jdbc test as [ALL_NOTES_SQL].
         */
        internal const val SIDEBAR_COUNTS_SQL = """
            SELECT
                (SELECT COUNT(*) FROM items WHERE deleted = 0 AND isTrashed = 0) AS allItems,
                (SELECT COUNT(*) FROM items WHERE isRead = 0 AND deleted = 0 AND isTrashed = 0) AS unreadItems,
                (SELECT COUNT(*) FROM (
                    SELECT 1 FROM items
                    WHERE lastReadAt > 0 AND deleted = 0 AND isTrashed = 0
                    LIMIT :limit
                )) AS recentlyReadItems,
                (SELECT COUNT(DISTINCT i.`key`) FROM items i
                    INNER JOIN attachments a ON i.`key` = a.parentItemKey
                    WHERE a.localCachePath IS NOT NULL
                      AND a.localCachePath != ''
                      AND a.isDeleted = 0
                      AND i.deleted = 0 AND i.isTrashed = 0) AS cachedItems,
                (SELECT COUNT(*) FROM notes n
                    WHERE n.isDeleted = 0
                      AND ${NOTE_PARENT_NOT_TRASHED_SQL}) AS allNotes
        """

        /**
         * Exact statements behind [observeItemListRowsByTag] and [observeTags]. Kept as `const`s
         * so [io.github.lionelsy.zoteroreader.data.db.TagFilterSqlTest] can run both on
         * sqlite-jdbc and prove the tag rows and the sidebar badge follow the same
         * "show automatic tags" predicate (decision A2).
         *
         * `IN` collapses repeated `(itemKey, tag)` rows and `COUNT(DISTINCT t.itemKey)` counts an
         * active item once, so the badge count and the tag row count agree. `MIN(t.isAutomatic)`
         * keeps `isAutomatic = false` when one item has a manual and an automatic row of the same
         * name (only reachable in relaxed historical fixtures; the live PK forbids it).
         */
        internal const val ITEM_LIST_ROWS_BY_TAG_SQL = """
            SELECT i.`key`, i.itemType, i.title, i.creatorsSummary, i.date, i.year, i.publicationTitle,
                   i.dateAdded, i.dateModified, i.isRead, i.lastReadAt,
                   i.hasPdfAttachment, i.hasBilingualDualPdf, i.hasCachedPdf
            FROM items i
            WHERE i.`key` IN (
                SELECT t.itemKey FROM item_tags t
                WHERE t.tag = :tag
                  AND (:includeAutomatic = 1 OR t.isAutomatic = 0)
            )
              AND i.deleted = 0 AND i.isTrashed = 0
            ORDER BY i.dateAdded DESC
        """

        internal const val OBSERVE_TAGS_SQL = """
            SELECT t.tag AS tag,
                   CASE WHEN MIN(t.isAutomatic) = 1 THEN 1 ELSE 0 END AS isAutomatic,
                   COUNT(DISTINCT t.itemKey) AS itemCount
            FROM item_tags t
            INNER JOIN items i ON t.itemKey = i.`key`
            WHERE i.deleted = 0 AND i.isTrashed = 0
              AND (:includeAutomatic = 1 OR t.isAutomatic = 0)
            GROUP BY t.tag
            ORDER BY itemCount DESC, t.tag COLLATE NOCASE ASC
        """

        /**
         * Exact statement behind [searchNoteSummaries]. Kept as a `const` (referenced by the
         * `@Query` annotation) so [io.github.lionelsy.zoteroreader.data.db.NoteSummarySearchSqlTest] can run
         * the same SQL on sqlite-jdbc and prove that a keyword after the 500-character preview
         * boundary still matches while the returned preview stays bounded. The note visibility
         * rule is the same as [ALL_NOTES_SQL]: a note under a trashed or deleted parent must not
         * be searchable in the cross-item note list.
         *
         * Every `LIKE` carries `ESCAPE '\'` because the pattern is built by
         * [LibraryQueryHelpers.buildLikePattern], which escapes `\`, `%` and `_`: a `snake_case`
         * identifier in a note is matched literally.
         */
        internal const val NOTE_SUMMARY_SEARCH_SQL = """
            SELECT n.`key`,
                   n.parentItemKey,
                   n.title,
                   SUBSTR(n.plainText, 1, 500) AS previewText,
                   n.dateAdded,
                   n.dateModified,
                   i.title AS parentItemTitle
            FROM notes n
            LEFT JOIN items i ON n.parentItemKey = i.`key` AND i.deleted = 0 AND i.isTrashed = 0
            WHERE n.isDeleted = 0
              AND ${NOTE_PARENT_NOT_TRASHED_SQL}
              AND (
                  n.plainText LIKE :pattern ESCAPE '\' OR
                  n.title LIKE :pattern ESCAPE '\' OR
                  i.title LIKE :pattern ESCAPE '\'
              )
            ORDER BY n.dateModified DESC
        """

        /**
         * Exact statement behind [searchItemListRowsFts]. Kept as a `const` so
         * [io.github.lionelsy.zoteroreader.data.db.ItemListFtsSearchSqlTest] can run the same SQL
         * on sqlite-jdbc and prove that a match on a later author in `creatorsText` returns the
         * item (with `creatorsJson` for the label) and that deleted/trashed items stay out.
         */
        internal const val ITEM_LIST_FTS_SEARCH_SQL = """
            SELECT items.`key`, items.itemType, items.title, items.creatorsSummary, items.date,
                   items.year, items.publicationTitle, items.dateAdded, items.dateModified,
                   items.isRead, items.lastReadAt, items.hasPdfAttachment,
                   items.hasBilingualDualPdf, items.hasCachedPdf, items.creatorsJson
            FROM items
            WHERE items.`key` IN (
                SELECT itemKey FROM item_fts WHERE item_fts MATCH :ftsQuery
            )
              AND items.deleted = 0 AND items.isTrashed = 0
            ORDER BY items.dateModified DESC
        """

        /**
         * Exact statement behind [searchItemListRowsLike], the per-word `LIKE` half of the item
         * search. Kept as a `const` (referenced by the `@Query` annotation) so
         * [io.github.lionelsy.zoteroreader.data.db.ItemListLikeSearchSqlTest] can run the same SQL
         * on sqlite-jdbc.
         *
         * A creator is matched on `item_fts.creatorsText`, the plain name spellings built by
         * `CreatorNames.buildFtsText`, never on the `items.creatorsJson` raw text: its
         * `firstName` and `lastName` keys made `name`, `first` or `last` hit nearly every item.
         * The subquery is deliberately not correlated. `itemKey` is `notindexed`, so
         * `EXISTS (... f.itemKey = items.key ...)` would scan the virtual table once per item,
         * while this `IN (SELECT ...)` scans it once.
         *
         * Every `LIKE` carries `ESCAPE '\'`, which is what [LibraryQueryHelpers.buildLikePattern]
         * escapes `\`, `%` and `_` for: a citation key such as `smith_2020_deep` and a
         * `snake_case` note are matched literally. A `LIKE` without the clause would look for the
         * backslashes themselves.
         */
        internal const val ITEM_LIST_LIKE_SEARCH_SQL = """
            SELECT items.`key`, items.itemType, items.title, items.creatorsSummary, items.date,
                   items.year, items.publicationTitle, items.dateAdded, items.dateModified,
                   items.isRead, items.lastReadAt, items.hasPdfAttachment,
                   items.hasBilingualDualPdf, items.hasCachedPdf, items.creatorsJson
            FROM items
            WHERE items.deleted = 0 AND items.isTrashed = 0 AND (
                items.title LIKE :pattern ESCAPE '\' OR
                items.creatorsSummary LIKE :pattern ESCAPE '\' OR
                items.`key` IN (
                    SELECT itemKey FROM item_fts WHERE creatorsText LIKE :pattern ESCAPE '\'
                ) OR
                items.abstractNote LIKE :pattern ESCAPE '\' OR
                items.publicationTitle LIKE :pattern ESCAPE '\' OR
                items.citationKey LIKE :pattern ESCAPE '\' OR
                items.doi LIKE :pattern ESCAPE '\' OR
                EXISTS (
                    SELECT 1 FROM item_tags t
                    WHERE t.itemKey = items.`key` AND t.tag LIKE :pattern ESCAPE '\'
                ) OR
                EXISTS (
                    SELECT 1 FROM notes n
                    WHERE n.parentItemKey = items.`key`
                      AND n.isDeleted = 0
                      AND n.plainText LIKE :pattern ESCAPE '\'
                )
            )
            ORDER BY items.dateModified DESC
        """

        /**
         * Exact statement behind [observeActiveCollectionItemMemberships]. Kept as a `const` so
         * [io.github.lionelsy.zoteroreader.data.db.CollectionItemMembershipSqlTest] can run the
         * same SQL on sqlite-jdbc and prove that deleted/trashed items are excluded and each
         * (collection, item) pair is returned once.
         */
        internal const val ACTIVE_COLLECTION_ITEM_MEMBERSHIPS_SQL = """
            SELECT DISTINCT ic.collectionKey AS collectionKey, ic.itemKey AS itemKey
            FROM item_collections ic
            INNER JOIN items i ON ic.itemKey = i.`key`
            WHERE i.deleted = 0 AND i.isTrashed = 0
        """

        /**
         * Exact statement behind [getItemsWithReadTimestamps]. `lastReadAt > 0` selects every item
         * the device has read — including one read and then marked unread, whose timestamp is kept
         * — and leaves never-opened items out. Kept as a `const` so
         * [io.github.lionelsy.zoteroreader.data.db.ReadingProgressSqlTest] can run the same SQL on
         * sqlite-jdbc and prove what it selects and returns.
         */
        internal const val ITEMS_WITH_READ_TIMESTAMPS_SQL = """
            SELECT `key`, isRead, lastReadAt
            FROM items
            WHERE lastReadAt > 0
            ORDER BY `key` ASC
        """

        /**
         * Exact statement behind [getItemLocalStatesByKeys]. Kept as a `const` so
         * [io.github.lionelsy.zoteroreader.data.db.ItemLocalStateSqlTest] can run the same SQL on
         * sqlite-jdbc: the projection returns exactly the six narrow columns and never
         * materializes an oversized text column.
         */
        internal const val ITEM_LOCAL_STATES_BY_KEYS_SQL = """
            SELECT `key`, isRead, lastReadAt, hasPdfAttachment, hasBilingualDualPdf, hasCachedPdf
            FROM items
            WHERE `key` IN (:keys)
        """

        /**
         * Exact statement behind [getAttachmentsWithReadingPosition]. `lastReadPage > 0` leaves out
         * attachments that were never paged through. Kept as a `const` for
         * [io.github.lionelsy.zoteroreader.data.db.ReadingProgressSqlTest], like the item statement
         * above.
         */
        internal const val ATTACHMENTS_WITH_READING_POSITION_SQL = """
            SELECT `key`, lastReadPage, totalPages
            FROM attachments
            WHERE lastReadPage > 0
            ORDER BY `key` ASC
        """

        /**
         * Exact statement behind [applyImportedItemProgress]. The `lastReadAt = 0` condition is the
         * rule "local progress wins": a row that already has a timestamp is left alone (and counts
         * as matched). Kept as a `const` so
         * [io.github.lionelsy.zoteroreader.data.db.ReadingProgressSqlTest] can run it on sqlite-jdbc.
         */
        internal const val APPLY_IMPORTED_ITEM_PROGRESS_SQL = """
            UPDATE items
            SET isRead = :isRead, lastReadAt = :lastReadAt
            WHERE `key` = :itemKey AND lastReadAt = 0
        """

        /**
         * Exact statement behind [toggleItemRead]. Kept as a `const` (referenced by the `@Query`)
         * so [io.github.lionelsy.zoteroreader.data.db.ItemReadToggleSqlTest] can run the same SQL
         * on sqlite-jdbc: two taps must flip the row's current value twice, not write a value the
         * pane rendered before the first write.
         */
        internal const val TOGGLE_ITEM_READ_STATUS_SQL = """
            UPDATE items
            SET isRead = NOT isRead,
                lastReadAt = CASE WHEN isRead = 0 THEN :lastReadAt ELSE lastReadAt END
            WHERE `key` = :itemKey
        """

        /**
         * Exact statement behind [applyImportedAttachmentProgress]. `lastReadPage = 0` keeps a
         * local position, and `totalPages` only takes the backup's value when it is positive.
         * Kept as a `const` for the same sqlite-jdbc test as the item statement above.
         */
        internal const val APPLY_IMPORTED_ATTACHMENT_PROGRESS_SQL = """
            UPDATE attachments
            SET lastReadPage = :lastReadPage,
                totalPages = CASE WHEN :totalPages > 0 THEN :totalPages ELSE totalPages END
            WHERE `key` = :attachmentKey AND lastReadPage = 0
        """

        /**
         * Exact statement behind [getCachedAttachmentsOrderByLru]. Never-opened cached copies
         * have `lastOpenedAt == 0`, so they sort first in `key` order ahead of the least recently
         * opened ones. Kept as a `const` (referenced by the `@Query` annotation) so
         * [io.github.lionelsy.zoteroreader.data.onedrive.CachedListOrderingSqlTest] can run the
         * same SQL on sqlite-jdbc.
         */
        internal const val CACHED_ATTACHMENTS_ORDER_BY_LRU_SQL = """
            SELECT * FROM attachments
            WHERE localCachePath IS NOT NULL AND localCachePath != '' AND isDeleted = 0
            ORDER BY lastOpenedAt ASC, `key` ASC
        """

        /**
         * Exact statement behind [observeCachedItemListRows]. A cached item the user read sorts
         * by its latest `lastOpenedAt` first, while prefetched items with only `lastOpenedAt == 0`
         * copies follow in `dateModified` order. Kept as a `const` (referenced by the `@Query`
         * annotation) so
         * [io.github.lionelsy.zoteroreader.data.onedrive.CachedListOrderingSqlTest] can run the
         * same SQL on sqlite-jdbc.
         */
        internal const val CACHED_ITEM_LIST_ROWS_SQL = """
            SELECT i.`key`, i.itemType, i.title, i.creatorsSummary, i.date, i.year, i.publicationTitle,
                   i.dateAdded, i.dateModified, i.isRead, i.lastReadAt,
                   i.hasPdfAttachment, i.hasBilingualDualPdf, i.hasCachedPdf
            FROM items i
            INNER JOIN attachments a ON i.`key` = a.parentItemKey
            WHERE a.localCachePath IS NOT NULL
              AND a.localCachePath != ''
              AND a.isDeleted = 0
              AND i.deleted = 0 AND i.isTrashed = 0
            GROUP BY i.`key`
            ORDER BY MAX(a.lastOpenedAt) DESC, i.dateModified DESC
        """

        /**
         * Exact statement behind [updateAttachmentCacheIfIdentityMatches]. Updates the cache pointer
         * only while the row still has the identity the download captured: live (isDeleted = 0),
         * same version, same filename and the same MD5 normalised to lowercase (null/blank collapse
         * to ""). Kept as a `const` so the sqlite-jdbc test can run the same SQL on a real SQLite
         * engine.
         */
        internal const val UPDATE_ATTACHMENT_CACHE_IF_IDENTITY_MATCHES_SQL = """
            UPDATE attachments
            SET localCachePath = :localCachePath,
                remoteETag = :remoteETag,
                cachedSizeBytes = :cachedSizeBytes,
                lastOpenedAt = CASE WHEN :lastOpenedAt > 0 THEN :lastOpenedAt ELSE lastOpenedAt END
            WHERE `key` = :attachmentKey
              AND isDeleted = 0
              AND version = :expectedVersion
              AND filename = :expectedFilename
              AND LOWER(TRIM(COALESCE(md5, ''))) = :expectedMd5
        """
    }
}

/**
 * The liveness rule behind [LibraryDao.upsertBilingualPairIfAttachmentsLive], with the
 * transaction's read and write supplied by the caller so a JVM test can exercise the decision
 * without Room. A pair is written only when it names at least one side and every named side is a
 * live PDF of the pair's item; an empty pair is refused rather than stored as a row with no sides.
 */
internal suspend fun writeBilingualPairIfAttachmentsLive(
    pair: BilingualPairEntity,
    attachmentsForItem: suspend (String) -> List<AttachmentEntity>,
    write: suspend (BilingualPairEntity) -> Unit
): Boolean {
    val livePdfKeys = attachmentsForItem(pair.itemKey)
        .filter { it.isPdf() && !it.isDeleted }
        .mapTo(HashSet()) { it.key }
    val sides = listOfNotNull(
        pair.originalAttachmentKey?.takeIf { it.isNotBlank() },
        pair.bilingualAttachmentKey?.takeIf { it.isNotBlank() }
    )
    if (sides.isEmpty() || sides.any { it !in livePdfKeys }) return false
    write(pair)
    return true
}
