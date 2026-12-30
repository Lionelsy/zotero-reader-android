package io.github.lionelsy.zoteroreader.data.db

/**
 * SQL text plus its positional `?` bind arguments, in placeholder order.
 *
 * Free of Android/Room imports so the JVM tests can execute the exact statement on sqlite-jdbc
 * (the same approach as [LibraryDao.ITEM_LIST_LIKE_SEARCH_SQL] /
 * [LibraryDao.NOTE_SUMMARY_SEARCH_SQL]) and prove it is equivalent to the old per-word
 * intersection.
 */
internal data class BoundSearchSql(
    val sql: String,
    val args: List<String>
)

/**
 * Builds the single multi-word `LIKE` statements for the item and notes searches.
 *
 * Every word is one `AND` group; inside a group the word may match any branch (`OR`), so one
 * word can hit the title while another hits an author, a tag, a note, the abstract or the DOI.
 * Grouping by column instead of by word would require every word to match the same column and is
 * NOT equivalent to the per-word intersection it replaces. Each pattern comes from
 * [LibraryQueryHelpers.buildLikePattern] (trim, strip NUL, 200-char cap, then escape `\`, `%`,
 * `_`) and every `LIKE` carries `ESCAPE '\'`.
 *
 * Bind counts: items 9 per word (<= 9 * 32 = 288), notes 3 per word (<= 3 * 32 = 96), both far
 * below SQLite's 999 bind-parameter limit on every supported Android API level.
 */
internal object MultiTermSearchSql {

    /** `LIKE` branches per word in the item statement (matches ITEM_LIST_LIKE_SEARCH_SQL). */
    const val ITEM_BRANCHES_PER_TERM = 9

    /** `LIKE` branches per word in the note statement (matches NOTE_SUMMARY_SEARCH_SQL). */
    const val NOTE_BRANCHES_PER_TERM = 3

    /** Highest bind-parameter count a valid item query can bind (9 * MAX_FTS_TOKENS). */
    const val MAX_ITEM_BINDS = ITEM_BRANCHES_PER_TERM * LibraryQueryHelpers.MAX_FTS_TOKENS

    /** Highest bind-parameter count a valid notes query can bind (3 * MAX_FTS_TOKENS). */
    const val MAX_NOTE_BINDS = NOTE_BRANCHES_PER_TERM * LibraryQueryHelpers.MAX_FTS_TOKENS

    /**
     * One `AND ( ... OR ... )` group per word for the item list. Columns match
     * [LibraryDao.ITEM_LIST_LIKE_SEARCH_SQL] exactly: title, creatorsSummary, creatorsText via
     * the non-correlated `item_fts` subquery, abstractNote, publicationTitle, citationKey, doi,
     * `item_tags.tag` and undeleted note `plainText`; `creatorsJson` is never matched.
     * `ORDER BY dateModified DESC` matches the legacy statement, so the row set and order equal
     * intersecting the legacy per-word results in first-word order (modulo ties).
     */
    fun itemLikeSearchSql(terms: List<String>): BoundSearchSql {
        require(terms.isNotEmpty()) { "itemLikeSearchSql requires at least one term" }
        require(terms.size <= LibraryQueryHelpers.MAX_FTS_TOKENS) {
            "itemLikeSearchSql accepts at most ${LibraryQueryHelpers.MAX_FTS_TOKENS} terms"
        }
        val args = ArrayList<String>(terms.size * ITEM_BRANCHES_PER_TERM)
        val groups = terms.joinToString(separator = "\n  AND ") { term ->
            val pattern = LibraryQueryHelpers.buildLikePattern(term)
            repeat(ITEM_BRANCHES_PER_TERM) { args.add(pattern) }
            """
            (
                items.title LIKE ? ESCAPE '\' OR
                items.creatorsSummary LIKE ? ESCAPE '\' OR
                items.`key` IN (
                    SELECT itemKey FROM item_fts WHERE creatorsText LIKE ? ESCAPE '\'
                ) OR
                items.abstractNote LIKE ? ESCAPE '\' OR
                items.publicationTitle LIKE ? ESCAPE '\' OR
                items.citationKey LIKE ? ESCAPE '\' OR
                items.doi LIKE ? ESCAPE '\' OR
                EXISTS (
                    SELECT 1 FROM item_tags t
                    WHERE t.itemKey = items.`key` AND t.tag LIKE ? ESCAPE '\'
                ) OR
                EXISTS (
                    SELECT 1 FROM notes n
                    WHERE n.parentItemKey = items.`key`
                      AND n.isDeleted = 0
                      AND n.plainText LIKE ? ESCAPE '\'
                )
            )
            """.trimIndent()
        }
        val sql = """
            SELECT items.`key`, items.itemType, items.title, items.creatorsSummary, items.date,
                   items.year, items.publicationTitle, items.dateAdded, items.dateModified,
                   items.isRead, items.lastReadAt, items.hasPdfAttachment,
                   items.hasBilingualDualPdf, items.hasCachedPdf, items.creatorsJson
            FROM items
            WHERE items.deleted = 0 AND items.isTrashed = 0
              AND $groups
            ORDER BY items.dateModified DESC
        """.trimIndent()
        return BoundSearchSql(sql = sql, args = args)
    }

    /**
     * One `AND ( ... OR ... )` group per word for the notes list: `notes.plainText`,
     * `notes.title` and the parent item title (`i.title`; the LEFT JOIN keeps standalone and
     * orphaned notes, and a deleted/trashed parent yields NULL which never matches a LIKE).
     * Visibility matches [LibraryDao.NOTE_SUMMARY_SEARCH_SQL]: the note itself must not be
     * deleted and its parent must not be trashed/deleted; the projection keeps the bounded
     * 500-character preview.
     */
    fun noteSearchSql(terms: List<String>): BoundSearchSql {
        require(terms.isNotEmpty()) { "noteSearchSql requires at least one term" }
        require(terms.size <= LibraryQueryHelpers.MAX_FTS_TOKENS) {
            "noteSearchSql accepts at most ${LibraryQueryHelpers.MAX_FTS_TOKENS} terms"
        }
        val args = ArrayList<String>(terms.size * NOTE_BRANCHES_PER_TERM)
        val groups = terms.joinToString(separator = "\n  AND ") { term ->
            val pattern = LibraryQueryHelpers.buildLikePattern(term)
            repeat(NOTE_BRANCHES_PER_TERM) { args.add(pattern) }
            """
            (
                n.plainText LIKE ? ESCAPE '\' OR
                n.title LIKE ? ESCAPE '\' OR
                i.title LIKE ? ESCAPE '\'
            )
            """.trimIndent()
        }
        val sql = """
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
              AND ${LibraryDao.NOTE_PARENT_NOT_TRASHED_SQL}
              AND $groups
            ORDER BY n.dateModified DESC
        """.trimIndent()
        return BoundSearchSql(sql = sql, args = args)
    }
}
