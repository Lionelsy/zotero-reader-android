package io.github.lionelsy.zoteroreader.data.db

/**
 * Paged FTS rebuild engine.
 *
 * The whole library is never materialised: active items are read in keyset pages of 100 keys,
 * each page is split into batches of 25 parents, tags are fetched per batch, notes are streamed
 * in pages of 32 rows ordered by `(parentItemKey, rowid)`, and each batch inserts at most one
 * FTS row per parent. Incremental maintenance uses the same per-batch helper with delete chunks
 * of 500 keys.
 */

internal const val FTS_REBUILD_PAGE_SIZE = 100
internal const val FTS_REBUILD_NOTES_PARENT_BATCH_SIZE = 25
internal const val FTS_REBUILD_NOTES_PAGE_SIZE = 32

/**
 * Compares two strings in UTF-8 unsigned byte order, which matches SQLite's BINARY collation and
 * differs from Kotlin's UTF-16 `String.compareTo` for astral code points.
 */
internal fun compareSqliteBinary(a: String, b: String): Int {
    val ab = a.toByteArray(Charsets.UTF_8)
    val bb = b.toByteArray(Charsets.UTF_8)
    val n = minOf(ab.size, bb.size)
    for (i in 0 until n) {
        val x = ab[i].toInt() and 0xFF
        val y = bb[i].toInt() and 0xFF
        if (x != y) return x.compareTo(y)
    }
    return ab.size.compareTo(bb.size)
}

/**
 * Streaming equivalent of the bounded notes-text builder: concatenates `title + " " + plainText`
 * segments (trimming only ASCII spaces) with single-space separators up to [maxCodePoints]
 * Unicode code points, never splitting a surrogate pair.
 */
internal class BoundedFtsNotesTextBuilder(
    private val maxCodePoints: Int = LibraryDao.MAX_FTS_NOTES_TEXT_PER_ITEM
) {
    private val sb = StringBuilder()
    private var codePoints = 0

    /** True once the budget is exactly reached or truncated; later rows are ignored. */
    val isClosed: Boolean get() = codePoints >= maxCodePoints

    fun append(title: String, plainText: String) {
        if (isClosed) return
        // Same as the legacy builder: `title + " " + plainText`, trimming only ASCII space ' '
        // (tabs, newlines and the full-width space are preserved).
        val segment = "$title $plainText".trim { it == ' ' }
        if (segment.isEmpty()) return
        if (sb.isNotEmpty()) {
            // The separator counts toward the SQLite SUBSTR(..., 1, 32000) code-point budget.
            sb.append(' ')
            codePoints++
        }
        val remaining = maxCodePoints - codePoints
        if (remaining <= 0) return
        val segmentCodePoints = segment.codePointCount(0, segment.length)
        if (segmentCodePoints <= remaining) {
            sb.append(segment)
            codePoints += segmentCodePoints
        } else {
            // SQLite SUBSTR counts Unicode code points, so truncate on a code-point boundary.
            sb.append(segment, 0, segment.offsetByCodePoints(0, remaining))
            codePoints = maxCodePoints
        }
    }

    fun text(): String = sb.toString()
}

/**
 * Legacy non-streaming semantics over already projected rows; kept as an in-module oracle and
 * used by the reflection-tested wrapper on [LibraryDao].
 */
internal fun buildBoundedFtsNotesTextRows(notes: List<NoteFtsSourceRow>): String {
    if (notes.isEmpty()) return ""
    val builder = BoundedFtsNotesTextBuilder()
    for (note in notes) {
        if (builder.isClosed) break
        builder.append(note.title, note.plainText)
    }
    return builder.text()
}

/**
 * Streams active notes for one parent batch (at most 25 parents; never chunks again internally)
 * through OFFSET pages of [notesPageSize] rows ordered by `(parentItemKey BINARY, rowid)`.
 *
 * Every page is validated:
 * - page size must not exceed [notesPageSize];
 * - every row has a non-blank parent inside the batch and a positive `rowId`;
 * - rows inside a page are strictly increasing by `(parentItemKey BINARY, rowId)`;
 * - the first row of a non-empty page must advance strictly past the request cursor
 *   `(afterParentKey, afterRowId)`, otherwise `IllegalArgumentException("FTS notes page did not
 *   advance")` is thrown. Because rows inside the page are strictly increasing, this guarantees
 *   the whole page advances and rejects overlapping-prefix pages; identical projected content is
 *   still accepted because SQLite row ids increase.
 *
 * An empty page ends the loop; full pages advance `offset` and the cursor; a short page ends the
 * loop; when every parent's builder is closed no further page is requested. Returned map keys
 * are exactly the non-blank input parents in input order, with `""` for parents without notes.
 */
internal suspend fun collectBoundedFtsNotesText(
    parentItemKeys: List<String>,
    notesPageSize: Int = FTS_REBUILD_NOTES_PAGE_SIZE,
    fetchNotesPage: suspend (FtsNotesPageRequest) -> List<NoteFtsPageRow>
): Map<String, String> {
    require(notesPageSize in 1..FTS_REBUILD_NOTES_PAGE_SIZE) {
        "notesPageSize must be in 1..$FTS_REBUILD_NOTES_PAGE_SIZE"
    }
    require(parentItemKeys.size <= FTS_REBUILD_NOTES_PARENT_BATCH_SIZE) {
        "notes parent batch exceeds $FTS_REBUILD_NOTES_PARENT_BATCH_SIZE: ${parentItemKeys.size}"
    }
    // Equivalent to the legacy `filter { !it.parentItemKey.isNullOrBlank() }`: notes of blank
    // parents are never queried and never indexed, while their active item still gets an FTS row
    // with notesText = "" and tags matched by its original key.
    val validParents = parentItemKeys.filter { it.isNotBlank() }
    if (validParents.isEmpty()) return emptyMap()
    require(validParents.distinct().size == validParents.size) { "duplicate parent keys" }

    val validParentSet = validParents.toSet()
    val builders = LinkedHashMap<String, BoundedFtsNotesTextBuilder>()
    var offset = 0
    var afterParentKey = ""
    var afterRowId = Long.MIN_VALUE

    while (true) {
        val request = FtsNotesPageRequest(
            parentItemKeys = validParents,
            limit = notesPageSize,
            offset = offset,
            afterParentKey = afterParentKey,
            afterRowId = afterRowId
        )
        val page = fetchNotesPage(request)
        require(page.size <= notesPageSize) { "notes page exceeds limit: ${page.size}" }
        if (page.isEmpty()) break

        var prevParent: String? = null
        var prevRowId = 0L
        for (row in page) {
            val parent = row.parentItemKey
            require(!parent.isNullOrBlank()) {
                "notes page row has an invalid parent: $parent"
            }
            require(parent in validParentSet) {
                "notes page returned a parent outside the batch: $parent"
            }
            require(row.rowId > 0L) {
                "notes page row has non-positive rowId: ${row.rowId}"
            }
            if (prevParent != null) {
                val increasing = compareSqliteBinary(prevParent, parent) < 0 ||
                    (prevParent == parent && row.rowId > prevRowId)
                require(increasing) {
                    "notes page rows are not strictly increasing: ($prevParent, $prevRowId) then ($parent, ${row.rowId})"
                }
            }
            prevParent = parent
            prevRowId = row.rowId
        }

        // Rows are strictly increasing inside the page, so checking the first row against the
        // request cursor guarantees the whole page advances; an overlapping prefix page (tail
        // past the cursor but first row at or behind it) is rejected instead of appended twice.
        val firstParent = page.first().parentItemKey!!
        val firstRowId = page.first().rowId
        val advanced = compareSqliteBinary(firstParent, request.afterParentKey) > 0 ||
            (firstParent == request.afterParentKey && firstRowId > request.afterRowId)
        if (!advanced) throw IllegalArgumentException("FTS notes page did not advance")

        val lastParent = prevParent!!
        val lastRowId = prevRowId

        for (row in page) {
            val parent = row.parentItemKey!!
            val builder = builders.getOrPut(parent) { BoundedFtsNotesTextBuilder() }
            if (!builder.isClosed) builder.append(row.title, row.plainText)
        }

        // Only a full page continues: advance offset and the cursor before the next request.
        offset += page.size
        afterParentKey = lastParent
        afterRowId = lastRowId

        if (page.size < notesPageSize) break
        if (builders.size == validParents.size && builders.values.all { it.isClosed }) break
    }
    return validParents.associateWith { builders[it]?.text().orEmpty() }
}

/**
 * Assembles one FTS row per source item from the tags of the batch and each item's bounded notes
 * text. Entries keep the order of [items].
 */
internal fun buildFtsEntries(
    items: List<ItemFtsSourceRow>,
    tagsByItem: Map<String, List<ItemTagEntity>>,
    notesTextByItem: Map<String, String>
): List<ItemFtsEntity> {
    if (items.isEmpty()) return emptyList()
    val entries = ArrayList<ItemFtsEntity>(items.size)
    for (item in items) {
        entries.add(
            ItemFtsEntity(
                itemKey = item.key,
                title = item.title,
                creatorsSummary = item.creatorsSummary,
                creatorsText = CreatorNames.buildFtsText(item.creatorsJson),
                publicationTitle = item.publicationTitle,
                abstractNote = item.abstractNote,
                tagsText = tagsByItem[item.key].orEmpty().joinToString(" ") { it.tag },
                notesText = notesTextByItem[item.key].orEmpty()
            )
        )
    }
    return entries
}

/**
 * Rebuilds the FTS rows of one parent batch (at most 25 items): one tags read, one streamed
 * notes pass, one insert call of at most 25 entries (empty batches do not insert). The inner
 * `chunked(FTS_INSERT_BATCH)` is defensive only because a batch never exceeds 25 entries.
 */
internal suspend fun rebuildFtsEntriesForBatch(
    items: List<ItemFtsSourceRow>,
    notesPageSize: Int = FTS_REBUILD_NOTES_PAGE_SIZE,
    fetchTags: suspend (List<String>) -> List<ItemTagEntity>,
    fetchNotesPage: suspend (FtsNotesPageRequest) -> List<NoteFtsPageRow>,
    insertEntries: suspend (List<ItemFtsEntity>) -> Unit
) {
    require(items.size <= FTS_REBUILD_NOTES_PARENT_BATCH_SIZE) {
        "batch exceeds $FTS_REBUILD_NOTES_PARENT_BATCH_SIZE: ${items.size}"
    }
    if (items.isEmpty()) return
    val keys = items.map { it.key }
    require(keys.distinct().size == keys.size) { "duplicate keys in batch" }
    val tagsByItem = fetchTags(keys).groupBy { it.itemKey }
    val notesTextByItem = collectBoundedFtsNotesText(
        parentItemKeys = keys,
        notesPageSize = notesPageSize,
        fetchNotesPage = fetchNotesPage
    )
    val entries = buildFtsEntries(items, tagsByItem, notesTextByItem)
    require(entries.size <= FTS_REBUILD_NOTES_PARENT_BATCH_SIZE) {
        "entries per insert batch exceed $FTS_REBUILD_NOTES_PARENT_BATCH_SIZE: ${entries.size}"
    }
    if (entries.isEmpty()) return
    entries.chunked(LibraryDao.FTS_INSERT_BATCH).forEach { chunk -> insertEntries(chunk) }
}

/**
 * Full paged rebuild. [deleteAllFts] is always the first call (clears old rows and the pending
 * marker), including on an empty library. Active items are read in keyset pages of [pageSize]
 * ordered by SQLite BINARY `key`; each page must be strictly increasing (within the page and
 * across the previous page's last key). Every page is split into `chunked(notesParentBatchSize)`
 * batches; callback exceptions propagate unchanged.
 */
internal suspend fun rebuildFtsIndexInPages(
    pageSize: Int = FTS_REBUILD_PAGE_SIZE,
    notesParentBatchSize: Int = FTS_REBUILD_NOTES_PARENT_BATCH_SIZE,
    notesPageSize: Int = FTS_REBUILD_NOTES_PAGE_SIZE,
    fetchFirstPage: suspend (limit: Int) -> List<ItemFtsSourceRow>,
    fetchAfterKeyPage: suspend (afterKey: String, limit: Int) -> List<ItemFtsSourceRow>,
    fetchTags: suspend (itemKeys: List<String>) -> List<ItemTagEntity>,
    fetchNotesPage: suspend (request: FtsNotesPageRequest) -> List<NoteFtsPageRow>,
    insertEntries: suspend (entries: List<ItemFtsEntity>) -> Unit,
    deleteAllFts: suspend () -> Unit
) {
    require(pageSize in 1..FTS_REBUILD_PAGE_SIZE) { "pageSize out of range: $pageSize" }
    require(notesParentBatchSize in 1..FTS_REBUILD_NOTES_PARENT_BATCH_SIZE) {
        "notesParentBatchSize out of range: $notesParentBatchSize"
    }
    require(notesPageSize in 1..FTS_REBUILD_NOTES_PAGE_SIZE) {
        "notesPageSize out of range: $notesPageSize"
    }

    deleteAllFts()

    var afterKey: String? = null
    while (true) {
        val page = if (afterKey == null) {
            fetchFirstPage(pageSize)
        } else {
            fetchAfterKeyPage(afterKey, pageSize)
        }
        require(page.size <= pageSize) { "item page exceeds pageSize: ${page.size}" }
        if (page.isEmpty()) break

        for (i in 1 until page.size) {
            require(compareSqliteBinary(page[i - 1].key, page[i].key) < 0) {
                "item page is not strictly increasing: ${page[i - 1].key} then ${page[i].key}"
            }
        }
        if (afterKey != null) {
            require(compareSqliteBinary(page.first().key, afterKey) > 0) {
                "item page did not advance past $afterKey: ${page.first().key}"
            }
        }

        for (batch in page.chunked(notesParentBatchSize)) {
            rebuildFtsEntriesForBatch(
                items = batch,
                notesPageSize = notesPageSize,
                fetchTags = fetchTags,
                fetchNotesPage = fetchNotesPage,
                insertEntries = insertEntries
            )
        }

        afterKey = page.last().key
        if (page.size < pageSize) break
    }
}

/**
 * Incremental entry point: normalizes input keys (trim, drop blanks, distinct preserving first
 * occurrence) and forwards to [rebuildFtsForNormalizedItemKeys]. Empty input performs no callback.
 */
internal suspend fun rebuildFtsForItemKeys(
    itemKeys: List<String>,
    fetchActiveItems: suspend (List<String>) -> List<ItemFtsSourceRow>,
    fetchTags: suspend (List<String>) -> List<ItemTagEntity>,
    fetchNotesPage: suspend (FtsNotesPageRequest) -> List<NoteFtsPageRow>,
    deleteEntries: suspend (List<String>) -> Unit,
    insertEntries: suspend (List<ItemFtsEntity>) -> Unit
) {
    val uniqueKeys = itemKeys.asSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .toList()
    if (uniqueKeys.isEmpty()) return
    rebuildFtsForNormalizedItemKeys(
        keys = uniqueKeys,
        fetchActiveItems = fetchActiveItems,
        fetchTags = fetchTags,
        fetchNotesPage = fetchNotesPage,
        deleteEntries = deleteEntries,
        insertEntries = insertEntries
    )
}

/**
 * Normalized incremental loop: the caller guarantees that [keys] are already trimmed and
 * non-empty, and duplicates are allowed. A duplicate simply repeats an idempotent delete
 * (`DELETE FROM item_fts WHERE itemKey IN (...)`); active items come from the SQL `IN` lookup,
 * which returns at most one row per active item key, so a duplicate never produces a duplicate
 * FTS row or trips the duplicate-key check. The only production caller,
 * [LibraryDao.applyDeletedKeysAndMaintainDerivedState], passes `uniqueItems + noteParentKeys`:
 * every `uniqueItems` entry was already marked deleted in the same transaction, so active items
 * can only come from the distinct `noteParentKeys`, and no active key repeats across batches.
 *
 * Does not trim, deduplicate or copy the input list. Deletes stay in 500-key chunks and
 * active-item/tags/notes/insert calls stay in batches of at most 25 parents, with the same
 * upper-bound checks as the legacy loop.
 */
internal suspend fun rebuildFtsForNormalizedItemKeys(
    keys: List<String>,
    fetchActiveItems: suspend (List<String>) -> List<ItemFtsSourceRow>,
    fetchTags: suspend (List<String>) -> List<ItemTagEntity>,
    fetchNotesPage: suspend (FtsNotesPageRequest) -> List<NoteFtsPageRow>,
    deleteEntries: suspend (List<String>) -> Unit,
    insertEntries: suspend (List<ItemFtsEntity>) -> Unit
) {
    if (keys.isEmpty()) return
    for (deleteChunk in keys.chunked(LibraryDao.SQLITE_BIND_CHUNK)) {
        require(deleteChunk.size <= LibraryDao.SQLITE_BIND_CHUNK)
        deleteEntries(deleteChunk)
        for (batch in deleteChunk.chunked(FTS_REBUILD_NOTES_PARENT_BATCH_SIZE)) {
            require(batch.size <= FTS_REBUILD_NOTES_PARENT_BATCH_SIZE)
            val activeItems = fetchActiveItems(batch)
            require(activeItems.size <= FTS_REBUILD_NOTES_PARENT_BATCH_SIZE)
            if (activeItems.isEmpty()) continue
            rebuildFtsEntriesForBatch(
                items = activeItems,
                fetchTags = fetchTags,
                fetchNotesPage = fetchNotesPage,
                insertEntries = insertEntries
            )
        }
    }
}
