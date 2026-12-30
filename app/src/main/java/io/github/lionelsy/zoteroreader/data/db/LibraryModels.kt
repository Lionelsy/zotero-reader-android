package io.github.lionelsy.zoteroreader.data.db

import androidx.compose.runtime.Immutable
import androidx.room.Embedded
import androidx.room.Junction
import androidx.room.Relation
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class TagWithCount(
    val tag: String,
    val isAutomatic: Boolean,
    val itemCount: Int
)

data class CollectionWithCount(
    @Embedded val collection: CollectionEntity,
    val directItemCount: Int
)

/**
 * One live (collection, item) membership. A paper filed in both a parent and a child collection
 * appears once per collection, so the sidebar tree can union the item keys of a subtree and
 * count every paper once instead of adding up the per-collection direct counts.
 */
data class CollectionItemMembership(
    val collectionKey: String,
    val itemKey: String
)

/**
 * One item with a local read timestamp, for the optional reading-progress section of a
 * configuration backup. `lastReadAt > 0` is what selects the row; it also holds for an item read
 * and then marked unread, which is why the flag is carried along.
 */
data class ReadingProgressItemRow(
    val key: String,
    val isRead: Boolean,
    val lastReadAt: Long
)

/** One attachment with a saved page position, for the optional reading-progress backup section. */
data class ReadingProgressAttachmentRow(
    val key: String,
    val lastReadPage: Int,
    val totalPages: Int
)

/**
 * Lightweight key/version pair for one persisted sync record. Replay deduplication checks these
 * rows instead of loading potentially large note or item payloads.
 */
data class SyncedRecordKeyVersion(
    val key: String,
    val version: Long
)

/** Narrow local-only projection of one `items` row used by
 *  [LibraryDao.upsertItemsPreservingLocalState]: five local columns plus the primary key, never a
 *  text column, so legacy oversized rows stay CursorWindow-safe on the merge read. */
data class ItemLocalStateRow(
    val key: String,
    val isRead: Boolean = false,
    val lastReadAt: Long = 0L,
    val hasPdfAttachment: Boolean = false,
    val hasBilingualDualPdf: Boolean = false,
    val hasCachedPdf: Boolean = false
)

data class NoteWithItemInfo(
    @Embedded val note: NoteEntity,
    val parentItemTitle: String?
)

/**
 * Lightweight list projection for `items` (14 display/sort columns).
 * Deliberately excludes large text/JSON columns (`abstractNote`, `creatorsJson`, `extra`)
 * so large libraries (2,500+ papers) stay well within CursorWindow and heap budgets.
 *
 * `@Immutable`: every field is a `val` of a stable type and there are no collections, so Compose
 * may skip unchanged list cards by `equals` instead of re-running composition.
 */
@Immutable
data class ItemListRow(
    val key: String,
    val itemType: String,
    val title: String,
    val creatorsSummary: String = "",
    val date: String = "",
    val year: String = "",
    val publicationTitle: String = "",
    val dateAdded: String = "",
    val dateModified: String = "",
    val isRead: Boolean = false,
    val lastReadAt: Long = 0L,
    val hasPdfAttachment: Boolean = false,
    val hasBilingualDualPdf: Boolean = false,
    val hasCachedPdf: Boolean = false
)

/**
 * Search-result projection: the ordinary list row plus the raw creator array.
 *
 * Only the two search queries select this extra column. The list can then name the author a query
 * matched even when `creatorsSummary` is only "First et al.", while every ordinary list query keeps
 * its 14-column, CursorWindow-safe projection.
 */
data class ItemSearchListRow(
    @Embedded val item: ItemListRow,
    val creatorsJson: String = "[]"
)

/**
 * CursorWindow-safe projection for note lists.
 * Truncates `plainText` inside SQLite via `SUBSTR(...)` and never selects `htmlContent`,
 * preventing `SQLiteBlobTooBigException` even when legacy >2 MB HTML notes exist in SQLite.
 */
data class NoteSummaryRow(
    val key: String,
    val parentItemKey: String? = null,
    val title: String = "",
    val previewText: String = "",
    val dateAdded: String = "",
    val dateModified: String = "",
    val parentItemTitle: String? = null
)

data class ItemNoteCountRow(
    val itemKey: String,
    val noteCount: Int
)

data class ItemManualTagRow(
    val itemKey: String,
    val tag: String
)

/**
 * Single-row projection that replaces the five separate sidebar `COUNT` flows with one SQL
 * statement, so one `items`/`attachments`/`notes` invalidation re-runs a single query instead of
 * five. Each scalar subquery is intentionally identical to its legacy counterpart.
 */
data class SidebarCountsRow(
    val allItems: Int = 0,
    val unreadItems: Int = 0,
    val recentlyReadItems: Int = 0,
    val cachedItems: Int = 0,
    val allNotes: Int = 0
)

/**
 * Per-item projection combining the note count and manual tags shown on list cards, replacing the
 * `observeNoteCountsByItem()` + `observeManualItemTags()` pair with one query.
 * `manualTagsText` is `CHAR(10)` separated because real Zotero tag names never contain a newline.
 */
data class ItemListMetaRow(
    val itemKey: String,
    val noteCount: Int = 0,
    val manualTagsText: String = ""
)

/**
 * Lightweight projection used by [LibraryDao.rebuildFtsIndex] so abstract lengths are
 * capped inside SQLite and unused columns are never materialized.
 *
 * [creatorsJson] is the one large column this projection does need: the full author list only
 * lives there, and the FTS `creatorsText` column indexes all of it.
 */
data class ItemFtsSourceRow(
    val key: String,
    val title: String,
    val creatorsSummary: String,
    val publicationTitle: String,
    val abstractNote: String,
    val creatorsJson: String = "[]"
)

/**
 * Lightweight note projection kept for the legacy whole-table note queries and bounded
 * notes-text helpers; the paged index rebuild reads [FtsNotesPageRow] instead.
 * Never reads `htmlContent`, eliminating CursorWindow overflow & OOM during these reads.
 */
data class NoteFtsSourceRow(
    val parentItemKey: String?,
    val title: String,
    val plainText: String
)

/**
 * One page request for the paged FTS notes stream. It carries both the OFFSET window used by the
 * primary `@Query` and a `(afterParentKey, afterRowId)` cursor also consumed by the collector's
 * strictly-advancing guard; the primary path reads only [offset]. The initial cursor is
 * `("", Long.MIN_VALUE)`, which is below every non-blank parent key and every SQLite row id.
 */
data class FtsNotesPageRequest(
    val parentItemKeys: List<String>,
    val limit: Int,
    val offset: Int,
    val afterParentKey: String = "",
    val afterRowId: Long = Long.MIN_VALUE
)

/**
 * One row of the paged FTS notes projection (`rowid AS rowId`). [rowId] is the real SQLite
 * implicit row id required by the strictly-advancing page guard; it is mandatory and always
 * supplied by the query.
 */
data class NoteFtsPageRow(
    val parentItemKey: String?,
    val title: String,
    val plainText: String,
    val rowId: Long
)

/**
 * Metadata + character lengths of a single note row, used by [LibraryDao.loadNoteSafely]
 * to decide whether to read directly or stream `htmlContent`/`plainText` in safe `SUBSTR` chunks.
 */
data class NoteMetaWithLengths(
    val key: String,
    val parentItemKey: String? = null,
    val title: String = "",
    val dateAdded: String = "",
    val dateModified: String = "",
    val version: Long = 0L,
    val isDeleted: Boolean = false,
    val htmlLength: Int = 0,
    val plainTextLength: Int = 0
)

data class AttachmentWithAnnotations(
    @Embedded val attachment: AttachmentEntity,
    @Relation(
        parentColumn = "key",
        entityColumn = "parentAttachmentKey"
    )
    val annotations: List<AnnotationEntity>
) {
    val activeAnnotations: List<AnnotationEntity>
        get() = annotations
            .filter { !it.isDeleted }
            .sortedBy { it.sortIndex }
}

/**
 * CursorWindow-safe core details for a selected item.
 * Mirrors [ItemWithDetails] except `notes` are omitted so opening an item that contains
 * oversized (>2 MB) HTML notes never throws `SQLiteBlobTooBigException` in Room's relation query.
 */
data class ItemCoreDetails(
    @Embedded val item: ItemEntity,
    @Relation(
        entity = AttachmentEntity::class,
        parentColumn = "key",
        entityColumn = "parentItemKey"
    )
    val attachments: List<AttachmentWithAnnotations>,
    @Relation(
        parentColumn = "key",
        entityColumn = "itemKey"
    )
    val tags: List<ItemTagEntity>,
    @Relation(
        parentColumn = "key",
        entityColumn = "key",
        associateBy = Junction(
            value = ItemCollectionCrossRef::class,
            parentColumn = "itemKey",
            entityColumn = "collectionKey"
        )
    )
    val collections: List<CollectionEntity>
) {
    val activeAttachments: List<AttachmentWithAnnotations>
        get() = attachments
            .filter { !it.attachment.isDeleted }
            .sortedWith(
                compareByDescending<AttachmentWithAnnotations> { it.attachment.isBilingualDual }
                    .thenBy { it.attachment.filename.lowercase() }
            )

    val activeCollections: List<CollectionEntity>
        get() = collections
            .filter { !it.isDeleted }
            .sortedBy { it.name.lowercase() }

    val allActiveAnnotations: List<AnnotationEntity>
        get() = activeAttachments
            .flatMap { it.activeAnnotations }
            .sortedBy { it.sortIndex }
}

data class ItemWithDetails(
    @Embedded val item: ItemEntity,
    @Relation(
        entity = AttachmentEntity::class,
        parentColumn = "key",
        entityColumn = "parentItemKey"
    )
    val attachments: List<AttachmentWithAnnotations>,
    @Relation(
        parentColumn = "key",
        entityColumn = "parentItemKey"
    )
    val notes: List<NoteEntity>,
    @Relation(
        parentColumn = "key",
        entityColumn = "itemKey"
    )
    val tags: List<ItemTagEntity>,
    @Relation(
        parentColumn = "key",
        entityColumn = "key",
        associateBy = Junction(
            value = ItemCollectionCrossRef::class,
            parentColumn = "itemKey",
            entityColumn = "collectionKey"
        )
    )
    val collections: List<CollectionEntity>
) {
    val activeAttachments: List<AttachmentWithAnnotations>
        get() = attachments
            .filter { !it.attachment.isDeleted }
            .sortedWith(
                compareByDescending<AttachmentWithAnnotations> { it.attachment.isBilingualDual }
                    .thenBy { it.attachment.filename.lowercase() }
            )

    val activeNotes: List<NoteEntity>
        get() = notes
            .filter { !it.isDeleted }
            .sortedByDescending { it.dateModified }

    val activeCollections: List<CollectionEntity>
        get() = collections
            .filter { !it.isDeleted }
            .sortedBy { it.name.lowercase() }

    val allActiveAnnotations: List<AnnotationEntity>
        get() = activeAttachments
            .flatMap { it.activeAnnotations }
            .sortedBy { it.sortIndex }
}

/**
 * How long a reading session must be page-stable before the "pause" event refreshes
 * `items.lastReadAt`. The reader already debounces page writes by ~450 ms; this is the longer
 * idle window that separates a real pause from a page flip.
 */
internal const val LAST_READ_AT_PAUSE_MILLIS = 30_000L

/**
 * Coalesces `items.lastReadAt` writes for one reading session.
 *
 * `attachments.lastReadPage` is progress of the open document and is persisted for every
 * (debounced) page change, but `items.lastReadAt` is list-level metadata: every write invalidates
 * the whole library's list/metadata projections. So `items.lastReadAt` is only refreshed at the
 * three events that can change "when did the user last read this":
 *
 * - open — the open path writes it together with `isRead = true`; [onOpened] only takes ownership
 *   of the session and cancels a timer left over from a previous session.
 * - pause — [onPageSettled] arms a [pauseMillis] timer that fires once after page changes stop; a
 *   new page change restarts it, so continuous scrolling yields at most one write per pause.
 * - leave — [onLeft] flushes immediately and cancels the pending pause so it cannot double-write.
 *
 * Every write runs in its own coroutine on [scope] with [errorHandler] installed, so a failing
 * [write] (or [clock] read) is reported there instead of escaping to the scope's uncaught-exception
 * handler, which would crash the app. Cancellation is not an error: a cancelled write is dropped
 * silently and never reaches [errorHandler]. The default handler consumes failures and returns, so
 * a caller that does not care about reporting still cannot crash from this class.
 *
 * Pure coroutine logic (no DAO/Room dependency) so it is unit-testable with a virtual clock.
 */
internal class LastReadAtWriteCoalescer(
    private val scope: CoroutineScope,
    private val pauseMillis: Long = LAST_READ_AT_PAUSE_MILLIS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val write: suspend (itemKey: String, timestamp: Long) -> Unit,
    private val errorHandler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, _ -> }
) {
    private var pauseJob: Job? = null
    private var activeItemKey: String? = null
    /** Set only by [onOpened]; a failed/unverified session never arms a leave flush. */
    private var verifiedOpenItemKey: String? = null

    /** Reader opened: the existing open write owns `lastReadAt`; just take over the session. */
    fun onOpened(itemKey: String) {
        val previous = activeItemKey
        pauseJob?.cancel()
        pauseJob = null
        activeItemKey = itemKey
        verifiedOpenItemKey = itemKey
        if (previous != null && previous != itemKey) {
            // A different item superseded the old session without an explicit close: flush the
            // old item once so opening another paper cannot lose its last-read timestamp.
            scope.launch(errorHandler) { write(previous, clock()) }
        }
    }

    /** A persisted page change only arms the pause timer; it never writes `items.lastReadAt`. */
    fun onPageSettled(itemKey: String) {
        activeItemKey = itemKey
        pauseJob?.cancel()
        pauseJob = scope.launch(errorHandler) {
            delay(pauseMillis)
            write(itemKey, clock())
        }
    }

    /**
     * Reader closed (the "leave" event). Only a session armed by a verified [onOpened] flushes;
     * the pending pause is cancelled first so only this flush can write, and the write runs even
     * if the pause window never elapsed. A failed or unverified session clears the pending pause
     * without writing a read mark.
     */
    fun onLeft(itemKey: String? = activeItemKey) {
        val key = itemKey ?: return
        if (key != activeItemKey) return
        val shouldFlush = key == verifiedOpenItemKey
        cancel()
        if (!shouldFlush) return
        scope.launch(errorHandler) { write(key, clock()) }
    }

    /** Drops the pending pause without writing (clear-all / teardown). */
    fun cancel() {
        pauseJob?.cancel()
        pauseJob = null
        activeItemKey = null
        verifiedOpenItemKey = null
    }
}

/**
 * Utility helpers for multi-level collection trees and safe FTS4 / LIKE query formatting.
 */
object LibraryQueryHelpers {
    const val MAX_FTS_TOKENS = 32
    const val MAX_FTS_TOKEN_LENGTH = 64
    const val MAX_RAW_QUERY_SCAN_CHARS = 4_096
    const val MAX_LIKE_QUERY_LENGTH = 200

    /**
     * Matches any character outside Unicode letters/digits, matching SQLite FTS4's `simple`
     * tokenizer boundaries while stripping `#`, `*`, `"`, `:`, `(`, `)`, `_`, `-`, `+`, etc.
     */
    private val FTS_UNSAFE_REGEX = Regex("""[^\p{L}\p{N}]+""")
    private val FTS_RESERVED_OPERATORS = setOf("AND", "OR", "NOT", "NEAR")

    /**
     * A query split into the words a multi-word LIKE search requires.
     *
     * [terms] is the deduplicated word list [splitSearchTerms] would search, still set when
     * [exceedsLimit] is true. The flag is kept apart from an empty [terms] on purpose, so "no
     * words" and "too many words" never share the same empty-list branch.
     */
    data class SearchTermSplit(
        val terms: List<String>,
        val exceedsLimit: Boolean
    )

    /**
     * Returns [rootKey] plus all descendant collection keys (cycle-safe BFS).
     * Tolerates self-loops (`parentKey == key`), multi-node cycles (`A -> B -> A`),
     * and deleted collections without ever infinite-looping.
     */
    fun collectSubcollectionKeys(
        rootKey: String,
        allCollections: List<CollectionEntity>
    ): List<String> {
        val normalizedRoot = rootKey.trim()
        if (normalizedRoot.isEmpty()) return emptyList()
        val childrenByParent = allCollections
            .filter { !it.isDeleted && it.key.isNotBlank() && it.parentKey != it.key }
            .groupBy { it.parentKey }
        val result = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(normalizedRoot)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (result.add(current)) {
                childrenByParent[current].orEmpty().forEach { child ->
                    if (child.key !in result) {
                        queue.addLast(child.key)
                    }
                }
            }
        }
        return result.toList()
    }

    /**
     * Returns a cycle-free copy of active [collections] by breaking self-loops,
     * dangling parent references to missing/deleted collections, and ancestor cycles
     * (setting the cycle-closing edge's `parentKey = null`).
     */
    fun breakCollectionParentCycles(
        collections: List<CollectionEntity>
    ): List<CollectionEntity> {
        val activeByKey = LinkedHashMap<String, CollectionEntity>(collections.size)
        for (col in collections) {
            if (!col.isDeleted && col.key.isNotBlank()) {
                activeByKey[col.key] = col
            }
        }
        if (activeByKey.isEmpty()) return emptyList()

        // Track sanitized parent links; 0 = unvisited, 1 = visiting (on stack), 2 = verified acyclic.
        val parentMap = LinkedHashMap<String, String?>(activeByKey.size)
        for ((key, col) in activeByKey) {
            val rawParent = col.parentKey?.trim()?.ifEmpty { null }
            parentMap[key] = if (rawParent != null && rawParent != key && rawParent in activeByKey) {
                rawParent
            } else {
                null
            }
        }

        val state = HashMap<String, Int>(activeByKey.size)
        for (startKey in activeByKey.keys) {
            if (state[startKey] == 2) continue
            val path = ArrayList<String>()
            var current: String? = startKey
            while (current != null) {
                when (state[current]) {
                    2 -> break
                    1 -> {
                        // Cycle detected: sever the edge from the previous node in `path` to `current`.
                        val cycleCloser = path.lastOrNull()
                        if (cycleCloser != null) {
                            parentMap[cycleCloser] = null
                        }
                        break
                    }
                    else -> {
                        state[current] = 1
                        path.add(current)
                        current = parentMap[current]
                    }
                }
            }
            for (node in path) {
                state[node] = 2
            }
        }

        return activeByKey.values.map { col ->
            val safeParent = parentMap[col.key]
            if (safeParent == col.parentKey) col else col.copy(parentKey = safeParent)
        }
    }

    /**
     * Converts a user-entered search string into a safe, bounded SQLite FTS4 MATCH prefix query.
     *
     * Protections:
     * - Caps raw scan length ([MAX_RAW_QUERY_SCAN_CHARS]) to prevent stalls on huge pastes.
     * - Strips all FTS4 syntax metacharacters (`#`, `*`, `"`, `:`, `(`, `)`, `^`, `-`, `_`, etc.),
     *   e.g. `#世界模型` -> `世界模型*`.
     * - Lowercases reserved FTS4 boolean operator keywords (`AND`, `OR`, `NOT`, `NEAR`) so SQLite
     *   never throws `malformed MATCH expression`.
     * - Deduplicates tokens case-insensitively and caps at [MAX_FTS_TOKENS] tokens x
     *   [MAX_FTS_TOKEN_LENGTH] chars to prevent `FTS expression tree is too large`.
     *
     * Returns an empty string if there are no searchable tokens, or if the query needs more than
     * [MAX_FTS_TOKENS] tokens. In the latter case a truncated MATCH would keep rows that match
     * only the first tokens, so the caller must fall back to the single multi-term `LIKE` statement
     * built from [splitSearchTerms]'s terms, which applies the same cap and reports an over-limit
     * query instead of scanning only a prefix of the words.
     */
    fun buildFtsMatchQuery(rawQuery: String): String {
        val bounded = rawQuery.trim().take(MAX_RAW_QUERY_SCAN_CHARS)
        if (bounded.isEmpty()) return ""
        val seenLower = LinkedHashSet<String>()
        val tokens = ArrayList<String>(MAX_FTS_TOKENS)
        for (part in FTS_UNSAFE_REGEX.split(bounded)) {
            val cleaned = part.trim()
                .take(MAX_FTS_TOKEN_LENGTH)
                // A hard length cut can split a surrogate pair. Dropping a dangling high
                // surrogate keeps every emitted token well-formed UTF-16 for FTS4.
                .trimEnd { Character.isHighSurrogate(it) }
            if (cleaned.isEmpty()) continue
            val normalized = if (cleaned in FTS_RESERVED_OPERATORS) {
                cleaned.lowercase()
            } else {
                cleaned
            }
            if (seenLower.add(normalized.lowercase())) {
                if (tokens.size >= MAX_FTS_TOKENS) return ""
                tokens.add(normalized)
            }
        }
        if (tokens.isEmpty()) return ""
        return tokens.joinToString(" ") { "$it*" }
    }

    /**
     * Builds a bounded SQL `LIKE` pattern for the per-word fallback searches.
     *
     * The query is trimmed, stripped of NUL and cut to [MAX_LIKE_QUERY_LENGTH] — the cap that
     * avoids SQLite `LIKE or GLOB pattern too complex` — and only then are `\`, `%` and `_`
     * prefixed with the escape character. Escaping after the cut is what keeps an escape and the
     * character it escapes together; the pattern may therefore be longer than the cap. A wildcard
     * typed by the user is matched literally, so `smith_2020` finds the citation key
     * `smith_2020_deep` and not `smith2020x`. Every statement that binds this pattern must carry
     * `ESCAPE '\'` on its `LIKE`.
     */
    fun buildLikePattern(rawQuery: String): String {
        val bounded = rawQuery.trim()
            .replace("\u0000", "")
            .take(MAX_LIKE_QUERY_LENGTH)
        val escaped = StringBuilder(bounded.length)
        for (ch in bounded) {
            if (ch == '\\' || ch == '%' || ch == '_') escaped.append('\\')
            escaped.append(ch)
        }
        return "%$escaped%"
    }

    /**
     * Splits a user query into the words a multi-word LIKE search requires.
     *
     * Whitespace separates words, so "世界模型 检索" and "adaptive decoding" are both two words.
     * The words are trimmed, deduplicated case-insensitively and each bounded to
     * [MAX_LIKE_QUERY_LENGTH] characters. Every word is kept: each term gets its own `AND` group
     * in the single multi-term statement, so SQLite intersects them in one query and dropping a
     * word would weaken the "every word must match" rule. A blank or whitespace-only query yields
     * no words and therefore no search.
     *
     * After deduplication, a query with more than [MAX_FTS_TOKENS] words is reported through
     * [SearchTermSplit.exceedsLimit] instead of being cut to the first [MAX_FTS_TOKENS]: the item
     * and note searches build one `AND` group per word into a single multi-term LIKE statement, so
     * a huge paste would otherwise inflate the generated `AND` groups and full-table scans. The
     * count is taken over every whitespace-separated word of the whole query, not of a
     * total-length-truncated prefix, so many long words cannot hide behind a total-length
     * truncation. The caller must show no rows when the flag is set; [SearchTermSplit.terms] still
     * holds the words seen up to and including the one that crossed the cap.
     */
    fun splitSearchTerms(rawQuery: String): SearchTermSplit {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return SearchTermSplit(emptyList(), exceedsLimit = false)
        val seen = LinkedHashSet<String>()
        val terms = ArrayList<String>()
        var index = 0
        while (index < trimmed.length) {
            while (index < trimmed.length && isQueryTermSeparator(trimmed[index])) index++
            val start = index
            while (index < trimmed.length && !isQueryTermSeparator(trimmed[index])) index++
            if (start == index) break
            val cleaned = trimmed.substring(start, index).trim().take(MAX_LIKE_QUERY_LENGTH)
            if (cleaned.isEmpty()) continue
            if (seen.add(cleaned.lowercase())) {
                terms.add(cleaned)
                if (terms.size > MAX_FTS_TOKENS) {
                    return SearchTermSplit(terms, exceedsLimit = true)
                }
            }
        }
        return SearchTermSplit(terms, exceedsLimit = false)
    }

    /**
     * Classifies [rawQuery] once for the UI limit notice and both search chains. The trimmed query
     * is never truncated: more than [MAX_LIKE_QUERY_LENGTH] chars is [SearchQueryClassification.OverLimitChars];
     * otherwise the words are split with the same rules as [splitSearchTerms], and more than
     * [MAX_FTS_TOKENS] distinct words is [OverLimitTerms]. [Valid.tokens] are the deduplicated words to
     * search and [Valid.normalizedQuery] is the trimmed query.
     */
    fun classifySearchQuery(rawQuery: String): SearchQueryClassification {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return SearchQueryClassification.Empty
        if (trimmed.length > MAX_LIKE_QUERY_LENGTH) {
            return SearchQueryClassification.OverLimitChars(trimmed)
        }
        val split = splitSearchTerms(trimmed)
        if (split.exceedsLimit) {
            return SearchQueryClassification.OverLimitTerms(trimmed)
        }
        return SearchQueryClassification.Valid(tokens = split.terms, normalizedQuery = trimmed)
    }

    /**
     * True when [buildFtsMatchQuery] would cut any emitted token to [MAX_FTS_TOKEN_LENGTH]. Uses
     * the same unsafe-character token splitting as [buildFtsMatchQuery], so a long
     * whitespace-delimited word made only of short punctuation-separated pieces is not truncated.
     */
    fun ftsMatchQueryTruncatesTokens(rawQuery: String): Boolean {
        val bounded = rawQuery.trim().take(MAX_RAW_QUERY_SCAN_CHARS)
        if (bounded.isEmpty()) return false
        return FTS_UNSAFE_REGEX.split(bounded).any { part ->
            part.trim().length > MAX_FTS_TOKEN_LENGTH
        }
    }

    /** The same separators as a regex `\s+`, checked character by character. */
    private fun isQueryTermSeparator(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\n' || ch == '\u000B' || ch == '\u000C' || ch == '\r'

    /**
     * Keeps the rows whose [key] appears in every one of [lists], preserving the order (and the
     * first occurrence) of the first list. Retained for tests and the unenabled keys-only
     * fallback; production multi-word search now intersects inside SQLite via a single multi-term
     * statement, so every word has to match the same item or note.
     */
    fun <T> intersectByKey(lists: List<List<T>>, key: (T) -> String): List<T> {
        if (lists.isEmpty()) return emptyList()
        val first = lists.first()
        if (lists.size == 1) return first.distinctBy(key)
        val remainingKeys = lists.drop(1).map { rows -> rows.mapTo(HashSet()) { key(it) } }
        val seen = HashSet<String>(first.size)
        return first.filter { row ->
            val rowKey = key(row)
            seen.add(rowKey) && remainingKeys.all { rowKey in it }
        }
    }
}

/**
 * The single classification of a search query shared by the debounce chain, both query chains and
 * the list empty state. A query is never silently truncated: the over-limit variants run no SQL.
 */
sealed interface SearchQueryClassification {
    data object Empty : SearchQueryClassification
    data class Valid(
        val tokens: List<String>,
        val normalizedQuery: String
    ) : SearchQueryClassification
    data class OverLimitChars(val normalizedQuery: String) : SearchQueryClassification
    data class OverLimitTerms(val normalizedQuery: String) : SearchQueryClassification
}
