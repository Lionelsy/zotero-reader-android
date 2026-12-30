package io.github.lionelsy.zoteroreader.data.db

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteProgram
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroCreatorDto
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroJsonParser
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * Executes the single multi-word item-list `LIKE` statement built by [MultiTermSearchSql] on a
 * real SQLite engine via sqlite-jdbc, binding every positional argument in order, and compares the
 * full projected rows against the legacy per-word statement intersected in Kotlin.
 */
class ItemListMultiTermLikeSearchSqlTest {

    @Test
    fun singleTermCombinedSqlMatchesTheLegacyStatementForEveryLikeBranch() {
        withDatabase { connection ->
            val matched = listOf(
                StoredItem(key = "ITEM_TITLE", title = "needlefield in title", dateModified = stamp(9)),
                StoredItem(key = "ITEM_SUMMARY", creatorsSummary = "needlefield et al.", dateModified = stamp(8)),
                StoredItem(
                    key = "ITEM_CREATORS_TEXT",
                    creatorsSummary = "Org",
                    creatorsJson = storedCreators(ZoteroCreatorDto(name = "needlefield")),
                    dateModified = stamp(7)
                ),
                StoredItem(key = "ITEM_ABSTRACT", abstractNote = "about needlefield", dateModified = stamp(6)),
                StoredItem(
                    key = "ITEM_PUBLICATION",
                    publicationTitle = "journal of needlefield",
                    dateModified = stamp(5)
                ),
                StoredItem(key = "ITEM_CITATION", citationKey = "needlefield_2024", dateModified = stamp(4)),
                StoredItem(key = "ITEM_DOI", doi = "10.1000/needlefield", dateModified = stamp(3)),
                StoredItem(key = "ITEM_TAG", tags = listOf("needlefield tag"), dateModified = stamp(2)),
                StoredItem(
                    key = "ITEM_NOTE",
                    notes = listOf(StoredNote(key = "NOTE_NEEDLE", plainText = "note about needlefield")),
                    dateModified = stamp(1)
                )
            )
            matched.forEach { insertItem(connection, it) }
            insertItem(
                connection,
                StoredItem(key = "ITEM_EXTRA_ONLY", extra = "needlefield hidden", dateModified = stamp(10))
            )
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_URL_ONLY",
                    url = "https://example.test/needlefield",
                    dateModified = stamp(11)
                )
            )
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_JSON_KEY_ONLY",
                    creatorsSummary = "Ada Lovelace",
                    creatorsJson = storedCreators(ZoteroCreatorDto(firstName = "Ada", lastName = "Lovelace")),
                    dateModified = stamp(12)
                )
            )

            val terms = listOf("needlefield")
            val bound = MultiTermSearchSql.itemLikeSearchSql(terms)
            assertBoundShape(bound, terms, MultiTermSearchSql.ITEM_BRANCHES_PER_TERM)
            assertEquals(9, bound.args.size)
            assertEquals(9, bound.sql.count { it == '?' })
            assertEquals(9, escapeClauseCount(bound.sql))

            val legacy = legacyItemSearch(connection, terms)
            val fresh = freshItemSearch(connection, bound)
            assertEquals(legacy, fresh)
            assertEquals(
                listOf(
                    "ITEM_TITLE", "ITEM_SUMMARY", "ITEM_CREATORS_TEXT", "ITEM_ABSTRACT",
                    "ITEM_PUBLICATION", "ITEM_CITATION", "ITEM_DOI", "ITEM_TAG", "ITEM_NOTE"
                ),
                fresh.map { it.item.key }
            )
            assertEquals(
                storedCreators(ZoteroCreatorDto(name = "needlefield")),
                fresh.first { it.item.key == "ITEM_CREATORS_TEXT" }.creatorsJson
            )
            val keys = fresh.map { it.item.key }
            assertFalse(keys.contains("ITEM_EXTRA_ONLY"))
            assertFalse(keys.contains("ITEM_URL_ONLY"))
            assertFalse(keys.contains("ITEM_JSON_KEY_ONLY"))

            val keyTerms = listOf("firstName")
            val keyBound = MultiTermSearchSql.itemLikeSearchSql(keyTerms)
            assertBoundShape(keyBound, keyTerms, MultiTermSearchSql.ITEM_BRANCHES_PER_TERM)
            assertEquals(emptyList<ItemSearchListRow>(), legacyItemSearch(connection, keyTerms))
            assertEquals(emptyList<ItemSearchListRow>(), freshItemSearch(connection, keyBound))
        }
    }

    @Test
    fun twoEightAnd32WordsMatchTheLegacyPerWordIntersectionAndOrder() {
        withDatabase { connection ->
            insertItem(connection, StoredItem(key = "ITEM_A_ONLY", title = "alpha only paper", dateModified = stamp(1)))
            insertItem(connection, StoredItem(key = "ITEM_B_ONLY", title = "beta only paper", dateModified = stamp(2)))
            insertItem(connection, StoredItem(key = "ITEM_BOTH", title = "alpha beta paper", dateModified = stamp(3)))
            assertTermsMatchLegacy(
                connection,
                terms = listOf("alpha", "beta"),
                expectedKeys = listOf("ITEM_BOTH"),
                expectedBindCount = 18
            )

            insertItem(connection, StoredItem(key = "ITEM_8_FIRST_ONLY", title = "m01 only paper", dateModified = stamp(10)))
            insertItem(connection, StoredItem(key = "ITEM_8_LAST_ONLY", title = "m08 only paper", dateModified = stamp(11)))
            insertItem(
                connection,
                StoredItem(key = "ITEM_8_MISSING", title = "m01 m02 m03 m04 m05 m06 m07", dateModified = stamp(12))
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_8_ALL_OLD", title = "m01 m02 m03 m04 m05 m06 m07 m08", dateModified = stamp(13))
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_8_ALL_NEW", title = "m01 m02 m03 m04 m05 m06 m07 m08", dateModified = stamp(14))
            )
            assertTermsMatchLegacy(
                connection,
                terms = (1..8).map { "m" + it.toString().padStart(2, '0') },
                expectedKeys = listOf("ITEM_8_ALL_NEW", "ITEM_8_ALL_OLD"),
                expectedBindCount = 72
            )

            val terms = (1..32).map { "k" + it.toString().padStart(2, '0') }
            val titleWords = listOf("k01", "k10", "k19", "k28")
            val summaryWords = listOf("k02", "k11", "k20", "k29")
            val creatorWords = listOf("k03", "k12", "k21", "k30")
            val abstractWords = listOf("k04", "k13", "k22", "k31")
            val publicationWords = listOf("k05", "k14", "k23", "k32")
            val citationWords = listOf("k06", "k15", "k24")
            val doiWords = listOf("k07", "k16", "k25")
            val tagWords = listOf("k08", "k17", "k26")
            val noteWords = listOf("k09", "k18", "k27")
            assertEquals(
                terms,
                (titleWords + summaryWords + creatorWords + abstractWords + publicationWords +
                    citationWords + doiWords + tagWords + noteWords).sorted()
            )
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_KITCHEN_SINK",
                    title = titleWords.joinToString(" "),
                    creatorsSummary = summaryWords.joinToString(" "),
                    creatorsJson = storedCreators(
                        *creatorWords.map { ZoteroCreatorDto(name = it) }.toTypedArray()
                    ),
                    abstractNote = abstractWords.joinToString(" "),
                    publicationTitle = publicationWords.joinToString(" "),
                    citationKey = citationWords.joinToString(" "),
                    doi = doiWords.joinToString(" "),
                    tags = tagWords + "misc",
                    notes = listOf(StoredNote(key = "NOTE_KITCHEN_SINK", plainText = noteWords.joinToString(" "))),
                    dateModified = stamp(23)
                )
            )
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_MISSING_K17",
                    title = terms.filter { it != "k17" }.joinToString(" "),
                    dateModified = stamp(22)
                )
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_ALL_IN_TITLE", title = terms.joinToString(" "), dateModified = stamp(21))
            )
            assertTermsMatchLegacy(
                connection,
                terms = terms,
                expectedKeys = listOf("ITEM_KITCHEN_SINK", "ITEM_ALL_IN_TITLE"),
                expectedBindCount = 288
            )
        }
    }

    @Test
    fun wildcardsAndEscapesAreMatchedLiterallyInEveryBranch() {
        withDatabase { connection ->
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_COMBO",
                    citationKey = "smith_2020_combo",
                    abstractNote = "100% combo",
                    dateModified = stamp(8)
                )
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_CITE", citationKey = "smith_2020_deep", dateModified = stamp(7))
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_CITE_OVER", citationKey = "smithX2020", dateModified = stamp(6))
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_PERCENT", abstractNote = "achieved 100% recall", dateModified = stamp(5))
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_PERCENT_OVER", abstractNote = "achieved 1000 recall", dateModified = stamp(4))
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_SLASH", title = "paths like a\\b in practice", dateModified = stamp(3))
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_SLASH_OVER", title = "paths like aXb in practice", dateModified = stamp(2))
            )

            val citeKeys = assertTermsMatchLegacy(
                connection,
                terms = listOf("smith_2020"),
                expectedKeys = listOf("ITEM_COMBO", "ITEM_CITE"),
                expectedBindCount = 9
            ).map { it.item.key }
            val percentKeys = assertTermsMatchLegacy(
                connection,
                terms = listOf("100%"),
                expectedKeys = listOf("ITEM_COMBO", "ITEM_PERCENT"),
                expectedBindCount = 9
            ).map { it.item.key }
            val slashKeys = assertTermsMatchLegacy(
                connection,
                terms = listOf("a\\b"),
                expectedKeys = listOf("ITEM_SLASH"),
                expectedBindCount = 9
            ).map { it.item.key }
            val backslashKeys = assertTermsMatchLegacy(
                connection,
                terms = listOf("\\"),
                expectedKeys = listOf("ITEM_SLASH"),
                expectedBindCount = 9
            ).map { it.item.key }
            val comboKeys = assertTermsMatchLegacy(
                connection,
                terms = listOf("smith_2020", "100%"),
                expectedKeys = listOf("ITEM_COMBO"),
                expectedBindCount = 18
            ).map { it.item.key }

            val allResultKeys = citeKeys + percentKeys + slashKeys + backslashKeys + comboKeys
            listOf("ITEM_CITE_OVER", "ITEM_PERCENT_OVER", "ITEM_SLASH_OVER").forEach { key ->
                assertFalse(allResultKeys.contains(key))
            }

            // 2) Every one of the 9 item LIKE branches matches "_" literally: an escaped
            // branch_x_y pattern hits only the branch_x_y row, never the branchXxY row.
            val literalPairs = listOf(
                "title_x_y" to (
                    StoredItem(key = "BR_TITLE_HIT", title = "contains title_x_y token", dateModified = stamp(20)) to
                        StoredItem(key = "BR_TITLE_MISS", title = "contains titleXxY token", dateModified = stamp(19))
                    ),
                "summary_x_y" to (
                    StoredItem(
                        key = "BR_SUMMARY_HIT",
                        creatorsSummary = "contains summary_x_y",
                        dateModified = stamp(18)
                    ) to StoredItem(
                        key = "BR_SUMMARY_MISS",
                        creatorsSummary = "contains summaryXxY",
                        dateModified = stamp(17)
                    )
                    ),
                "fts_x_y" to (
                    StoredItem(
                        key = "BR_FTS_HIT",
                        creatorsSummary = "Org",
                        creatorsJson = storedCreators(ZoteroCreatorDto(name = "fts_x_y")),
                        dateModified = stamp(16)
                    ) to StoredItem(
                        key = "BR_FTS_MISS",
                        creatorsSummary = "Org",
                        creatorsJson = storedCreators(ZoteroCreatorDto(name = "ftsXxY")),
                        dateModified = stamp(15)
                    )
                    ),
                "abstract_x_y" to (
                    StoredItem(
                        key = "BR_ABSTRACT_HIT",
                        abstractNote = "contains abstract_x_y",
                        dateModified = stamp(14)
                    ) to StoredItem(
                        key = "BR_ABSTRACT_MISS",
                        abstractNote = "contains abstractXxY",
                        dateModified = stamp(13)
                    )
                    ),
                "journal_x_y" to (
                    StoredItem(
                        key = "BR_JOURNAL_HIT",
                        publicationTitle = "contains journal_x_y",
                        dateModified = stamp(12)
                    ) to StoredItem(
                        key = "BR_JOURNAL_MISS",
                        publicationTitle = "contains journalXxY",
                        dateModified = stamp(11)
                    )
                    ),
                "cite_x_y" to (
                    StoredItem(
                        key = "BR_CITE_HIT",
                        citationKey = "contains cite_x_y",
                        dateModified = stamp(10)
                    ) to StoredItem(
                        key = "BR_CITE_MISS",
                        citationKey = "contains citeXxY",
                        dateModified = stamp(9)
                    )
                    ),
                "doi_x_y" to (
                    StoredItem(
                        key = "BR_DOI_HIT",
                        doi = "10.1000/doi_x_y",
                        dateModified = stamp(8)
                    ) to StoredItem(
                        key = "BR_DOI_MISS",
                        doi = "10.1000/doiXxY",
                        dateModified = stamp(7)
                    )
                    ),
                "tag_x_y" to (
                    StoredItem(
                        key = "BR_TAG_HIT",
                        tags = listOf("tag_x_y"),
                        dateModified = stamp(6)
                    ) to StoredItem(
                        key = "BR_TAG_MISS",
                        tags = listOf("tagXxY"),
                        dateModified = stamp(5)
                    )
                    ),
                "note_x_y" to (
                    StoredItem(
                        key = "BR_NOTE_HIT",
                        notes = listOf(StoredNote(key = "NOTE_BR_NOTE_HIT", plainText = "note_x_y")),
                        dateModified = stamp(4)
                    ) to StoredItem(
                        key = "BR_NOTE_MISS",
                        notes = listOf(StoredNote(key = "NOTE_BR_NOTE_MISS", plainText = "noteXxY")),
                        dateModified = stamp(3)
                    )
                    )
            )
            assertEquals(MultiTermSearchSql.ITEM_BRANCHES_PER_TERM, literalPairs.size)
            literalPairs.forEach { (term, pair) ->
                val hit = pair.first
                val miss = pair.second
                insertItem(connection, hit)
                insertItem(connection, miss)
                val matchedKeys = assertTermsMatchLegacy(
                    connection,
                    terms = listOf(term),
                    expectedKeys = listOf(hit.key),
                    expectedBindCount = 9
                ).map { it.item.key }
                assertEquals(listOf(hit.key), matchedKeys)
                assertFalse(matchedKeys.contains(miss.key))
            }
        }
    }

    @Test
    fun mixedChineseAndEnglishTermsMatchAcrossFields() {
        withDatabase { connection ->
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_BOTH_ABSTRACT",
                    title = "基于机器学习的方法",
                    abstractNote = "we use a transformer encoder",
                    dateModified = stamp(4)
                )
            )
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_BOTH_NOTE",
                    title = "机器学习综述",
                    notes = listOf(StoredNote(key = "NOTE_COMBO_ZH", plainText = "a transformer survey note")),
                    dateModified = stamp(3)
                )
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_ZH_ONLY", title = "机器学习入门", dateModified = stamp(2))
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_EN_ONLY", title = "transformer architectures", dateModified = stamp(1))
            )
            assertTermsMatchLegacy(
                connection,
                terms = listOf("机器学习", "transformer"),
                expectedKeys = listOf("ITEM_BOTH_ABSTRACT", "ITEM_BOTH_NOTE"),
                expectedBindCount = 18
            )
        }
    }

    @Test
    fun deletedTrashedAndDeletedNoteMatchesStayExcluded() {
        withDatabase { connection ->
            insertItem(
                connection,
                StoredItem(key = "ITEM_DELETED", title = "alpha beta paper", deleted = 1, dateModified = stamp(5))
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_TRASHED", title = "alpha beta paper", isTrashed = 1, dateModified = stamp(4))
            )
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_DELETED_NOTE_ONLY",
                    title = "plain title",
                    notes = listOf(StoredNote(key = "NOTE_DELETED", plainText = "alpha beta", isDeleted = 1)),
                    dateModified = stamp(3)
                )
            )
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_ACTIVE_NOTE",
                    title = "plain title",
                    notes = listOf(StoredNote(key = "NOTE_ACTIVE", plainText = "alpha beta")),
                    dateModified = stamp(2)
                )
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_ACTIVE_NO_NOTE", title = "plain title", dateModified = stamp(1))
            )
            assertTermsMatchLegacy(
                connection,
                terms = listOf("alpha", "beta"),
                expectedKeys = listOf("ITEM_ACTIVE_NOTE"),
                expectedBindCount = 18
            )
        }
    }
    @Test
    fun multiTermSqlReturnsOnlyTheIntersectionRowsFromSqlite() {
        withDatabase { connection ->
            val terms = listOf("t1", "t2", "t3", "t4", "t5", "t6")
            val allTitle = terms.joinToString(" ")
            for (index in 0 until 100) {
                insertItem(
                    connection,
                    StoredItem(
                        key = allKey(index),
                        title = "$allTitle paper $index",
                        dateModified = stamp(index)
                    )
                )
            }
            for (index in 0 until 150) {
                insertItem(
                    connection,
                    StoredItem(
                        key = firstKey(index),
                        title = "t1 only paper $index",
                        dateModified = stamp(100 + index)
                    )
                )
            }

            val legacyCounter = RowReadCounter()
            val legacy = legacyItemSearch(connection, terms, legacyCounter)
            val bound = MultiTermSearchSql.itemLikeSearchSql(terms)
            assertBoundShape(bound, terms, MultiTermSearchSql.ITEM_BRANCHES_PER_TERM)
            val freshCounter = RowReadCounter()
            val fresh = freshItemSearch(connection, bound, freshCounter)

            assertEquals(750, legacyCounter.rowsRead)
            assertEquals(100, freshCounter.rowsRead)
            assertEquals(100, fresh.size)
            assertEquals(legacy, fresh)
            val expectedKeys = (99 downTo 0).map { allKey(it) }
            assertEquals(expectedKeys, fresh.map { it.item.key })
            assertEquals(expectedKeys, legacy.map { it.item.key })
            val dates = fresh.map { it.item.dateModified }
            assertEquals(dates.sortedDescending(), dates)
            assertEquals(100, dates.toSet().size)
        }
    }

    @Test
    fun bindCountIsCappedAt288AndSimpleSqliteQueryCarriesEveryArgument() {
        val terms = (1..32).map { "w" + it.toString().padStart(2, '0') }
        val bound = MultiTermSearchSql.itemLikeSearchSql(terms)
        assertEquals(288, bound.args.size)
        assertEquals(288, bound.sql.count { it == '?' })
        assertEquals(288, escapeClauseCount(bound.sql))
        assertEquals(288, MultiTermSearchSql.MAX_ITEM_BINDS)
        assertEquals(9, MultiTermSearchSql.ITEM_BRANCHES_PER_TERM)
        assertTrue(bound.sql.length < 64_000)
        assertEquals(288, LibraryQueryHelpers.MAX_FTS_TOKENS * MultiTermSearchSql.ITEM_BRANCHES_PER_TERM)
        assertTrue(bound.args.size <= 999)

        val expectedArgs = terms.flatMap { term ->
            List(MultiTermSearchSql.ITEM_BRANCHES_PER_TERM) { LibraryQueryHelpers.buildLikePattern(term) }
        }
        assertEquals(expectedArgs, bound.args)
        val query = SimpleSQLiteQuery(bound.sql, bound.args.toTypedArray<Any?>())
        assertEquals(288, query.argCount)
        assertEquals(bound.sql, query.sql)
        val program = RecordingProgram()
        query.bindTo(program)
        assertEquals(expectedArgs, program.values)
        assertEquals(288, program.values.size)
        assertEquals((1..288).toList(), program.indexes)

        val overLimit = (1..33).map { "over$it" }
        assertThrows(IllegalArgumentException::class.java) {
            MultiTermSearchSql.itemLikeSearchSql(overLimit)
        }
    }

    // -------------------------------------------------------------------------
    // Fixtures
    // -------------------------------------------------------------------------

    private data class StoredItem(
        val key: String,
        val title: String = "A paper on attention",
        val creatorsJson: String = "[]",
        val creatorsSummary: String = "",
        val citationKey: String = "",
        val doi: String = "",
        val abstractNote: String = "",
        val publicationTitle: String = "",
        val extra: String = "",
        val url: String = "",
        val dateModified: String = "stamp-000000",
        val deleted: Int = 0,
        val isTrashed: Int = 0,
        val tags: List<String> = emptyList(),
        val notes: List<StoredNote> = emptyList()
    )

    private data class StoredNote(
        val key: String,
        val plainText: String,
        val title: String = "Note",
        val isDeleted: Int = 0,
        val dateModified: String = "stamp-000000"
    )

    private class RowReadCounter {
        var rowsRead: Int = 0
    }

    private class RecordingProgram : SupportSQLiteProgram {
        val indexes = ArrayList<Int>()
        val values = ArrayList<String>()

        override fun bindString(index: Int, value: String) {
            indexes.add(index)
            values.add(value)
        }

        override fun bindLong(index: Int, value: Long) {
            throw AssertionError("unexpected long bind at $index")
        }

        override fun bindDouble(index: Int, value: Double) {
            throw AssertionError("unexpected double bind at $index")
        }

        override fun bindNull(index: Int) {
            throw AssertionError("unexpected null bind at $index")
        }

        override fun bindBlob(index: Int, value: ByteArray) {
            throw AssertionError("unexpected blob bind at $index")
        }

        override fun clearBindings() {
            indexes.clear()
            values.clear()
        }

        override fun close() = Unit
    }

    private fun stamp(sequence: Int): String = "stamp-" + sequence.toString().padStart(6, '0')

    private fun allKey(index: Int): String = "ALL" + index.toString().padStart(3, '0')

    private fun firstKey(index: Int): String = "FIRST" + index.toString().padStart(3, '0')

    private fun storedCreators(vararg creators: ZoteroCreatorDto): String =
        ZoteroJsonParser.json.encodeToString(
            ListSerializer(ZoteroCreatorDto.serializer()),
            creators.toList()
        )

    private fun escapeClauseCount(sql: String): Int = sql.split("ESCAPE '\\'").size - 1

    private fun assertBoundShape(bound: BoundSearchSql, terms: List<String>, branches: Int) {
        val expectedArgs = terms.flatMap { term ->
            List(branches) { LibraryQueryHelpers.buildLikePattern(term) }
        }
        assertEquals(expectedArgs, bound.args)
        assertEquals(expectedArgs.size, bound.sql.count { it == '?' })
        assertEquals(expectedArgs.size, escapeClauseCount(bound.sql))
    }

    private fun assertTermsMatchLegacy(
        connection: Connection,
        terms: List<String>,
        expectedKeys: List<String>,
        expectedBindCount: Int
    ): List<ItemSearchListRow> {
        val bound = MultiTermSearchSql.itemLikeSearchSql(terms)
        assertBoundShape(bound, terms, MultiTermSearchSql.ITEM_BRANCHES_PER_TERM)
        assertEquals(expectedBindCount, bound.args.size)
        assertTrue(bound.args.size <= 999)
        val legacy = legacyItemSearch(connection, terms)
        val fresh = freshItemSearch(connection, bound)
        assertEquals(legacy, fresh)
        assertEquals(expectedKeys, fresh.map { it.item.key })
        assertEquals(expectedKeys, legacy.map { it.item.key })
        return fresh
    }

    // -------------------------------------------------------------------------
    // Database helpers
    // -------------------------------------------------------------------------

    private fun withDatabase(block: (Connection) -> Unit) {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE items (`key` TEXT NOT NULL PRIMARY KEY, itemType TEXT NOT NULL DEFAULT '', " +
                        "title TEXT NOT NULL DEFAULT '', creatorsJson TEXT NOT NULL DEFAULT '[]', " +
                        "creatorsSummary TEXT NOT NULL DEFAULT '', date TEXT NOT NULL DEFAULT '', " +
                        "year TEXT NOT NULL DEFAULT '', publicationTitle TEXT NOT NULL DEFAULT '', " +
                        "doi TEXT NOT NULL DEFAULT '', abstractNote TEXT NOT NULL DEFAULT '', " +
                        "citationKey TEXT NOT NULL DEFAULT '', dateAdded TEXT NOT NULL DEFAULT '', " +
                        "dateModified TEXT NOT NULL DEFAULT '', isRead INTEGER NOT NULL DEFAULT 0, " +
                        "lastReadAt INTEGER NOT NULL DEFAULT 0, hasPdfAttachment INTEGER NOT NULL DEFAULT 0, " +
                        "hasBilingualDualPdf INTEGER NOT NULL DEFAULT 0, hasCachedPdf INTEGER NOT NULL DEFAULT 0, " +
                        "deleted INTEGER NOT NULL DEFAULT 0, isTrashed INTEGER NOT NULL DEFAULT 0, " +
                        "extra TEXT NOT NULL DEFAULT '', url TEXT NOT NULL DEFAULT '')"
                )
                statement.executeUpdate(
                    "CREATE VIRTUAL TABLE item_fts USING FTS4(`itemKey` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, `creatorsSummary` TEXT NOT NULL, " +
                        "`creatorsText` TEXT NOT NULL, `publicationTitle` TEXT NOT NULL, " +
                        "`abstractNote` TEXT NOT NULL, `tagsText` TEXT NOT NULL, " +
                        "`notesText` TEXT NOT NULL, notindexed=`itemKey`)"
                )
                statement.executeUpdate(
                    "CREATE TABLE item_tags (`itemKey` TEXT NOT NULL, `tag` TEXT NOT NULL, " +
                        "isAutomatic INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`itemKey`, `tag`))"
                )
                statement.executeUpdate(
                    "CREATE TABLE notes (`key` TEXT NOT NULL PRIMARY KEY, parentItemKey TEXT, " +
                        "title TEXT NOT NULL DEFAULT '', plainText TEXT NOT NULL DEFAULT '', " +
                        "dateAdded TEXT NOT NULL DEFAULT '', dateModified TEXT NOT NULL DEFAULT '', " +
                        "isDeleted INTEGER NOT NULL DEFAULT 0)"
                )
            }
            block(connection)
        }
    }

    private fun insertItem(connection: Connection, item: StoredItem, creatorsText: String? = null) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, itemType, title, creatorsJson, creatorsSummary, date, year, " +
                "publicationTitle, doi, abstractNote, citationKey, dateAdded, dateModified, " +
                "deleted, isTrashed, extra, url) VALUES (?, 'journalArticle', ?, ?, ?, '2024', '2024', " +
                "?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, item.key)
            statement.setString(2, item.title)
            statement.setString(3, item.creatorsJson)
            statement.setString(4, item.creatorsSummary)
            statement.setString(5, item.publicationTitle)
            statement.setString(6, item.doi)
            statement.setString(7, item.abstractNote)
            statement.setString(8, item.citationKey)
            statement.setString(9, item.dateModified)
            statement.setString(10, item.dateModified)
            statement.setInt(11, item.deleted)
            statement.setInt(12, item.isTrashed)
            statement.setString(13, item.extra)
            statement.setString(14, item.url)
            statement.executeUpdate()
        }
        connection.prepareStatement(
            "INSERT INTO item_fts (`itemKey`, `title`, `creatorsSummary`, `creatorsText`, " +
                "`publicationTitle`, `abstractNote`, `tagsText`, `notesText`) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        ).use { statement ->
            statement.setString(1, item.key)
            statement.setString(2, item.title)
            statement.setString(3, item.creatorsSummary)
            statement.setString(4, creatorsText ?: CreatorNames.buildFtsText(item.creatorsJson))
            statement.setString(5, item.publicationTitle)
            statement.setString(6, item.abstractNote)
            statement.setString(7, item.tags.joinToString(" "))
            statement.setString(8, item.notes.joinToString(" ") { it.plainText })
            statement.executeUpdate()
        }
        for (tag in item.tags) {
            connection.prepareStatement(
                "INSERT INTO item_tags (`itemKey`, `tag`, isAutomatic) VALUES (?, ?, 0)"
            ).use { statement ->
                statement.setString(1, item.key)
                statement.setString(2, tag)
                statement.executeUpdate()
            }
        }
        for (note in item.notes) {
            connection.prepareStatement(
                "INSERT INTO notes (`key`, parentItemKey, title, plainText, dateAdded, dateModified, isDeleted) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, note.key)
                statement.setString(2, item.key)
                statement.setString(3, note.title)
                statement.setString(4, note.plainText)
                statement.setString(5, note.dateModified)
                statement.setString(6, note.dateModified)
                statement.setInt(7, note.isDeleted)
                statement.executeUpdate()
            }
        }
    }

    private fun readItemRows(resultSet: ResultSet): List<ItemSearchListRow> {
        val rows = ArrayList<ItemSearchListRow>()
        while (resultSet.next()) {
            val item = ItemListRow(
                key = resultSet.getString("key"),
                itemType = resultSet.getString("itemType"),
                title = resultSet.getString("title"),
                creatorsSummary = resultSet.getString("creatorsSummary"),
                date = resultSet.getString("date"),
                year = resultSet.getString("year"),
                publicationTitle = resultSet.getString("publicationTitle"),
                dateAdded = resultSet.getString("dateAdded"),
                dateModified = resultSet.getString("dateModified"),
                isRead = resultSet.getInt("isRead") != 0,
                lastReadAt = resultSet.getLong("lastReadAt"),
                hasPdfAttachment = resultSet.getInt("hasPdfAttachment") != 0,
                hasBilingualDualPdf = resultSet.getInt("hasBilingualDualPdf") != 0,
                hasCachedPdf = resultSet.getInt("hasCachedPdf") != 0
            )
            rows.add(ItemSearchListRow(item = item, creatorsJson = resultSet.getString("creatorsJson")))
        }
        return rows
    }

    private fun countingResultSet(resultSet: ResultSet, counter: RowReadCounter): ResultSet {
        val handler = InvocationHandler { _, method, args ->
            if (method.name == "next") {
                val hasRow = method.invoke(resultSet) as Boolean
                if (hasRow) counter.rowsRead++
                hasRow
            } else {
                try {
                    method.invoke(resultSet, *(args ?: emptyArray<Any?>()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        }
        return Proxy.newProxyInstance(
            ItemListMultiTermLikeSearchSqlTest::class.java.classLoader,
            arrayOf(ResultSet::class.java),
            handler
        ) as ResultSet
    }

    private fun legacyItemSearch(
        connection: Connection,
        terms: List<String>,
        counter: RowReadCounter? = null
    ): List<ItemSearchListRow> {
        val lists = terms.map { term ->
            val pattern = LibraryQueryHelpers.buildLikePattern(term)
            val sql = LibraryDao.ITEM_LIST_LIKE_SEARCH_SQL.replace(":pattern", "?")
            val bindCount = sql.count { it == '?' }
            assertEquals(9, bindCount)
            connection.prepareStatement(sql).use { statement ->
                repeat(bindCount) { index -> statement.setString(index + 1, pattern) }
                statement.executeQuery().use { resultSet ->
                    readItemRows(if (counter != null) countingResultSet(resultSet, counter) else resultSet)
                }
            }
        }
        return LibraryQueryHelpers.intersectByKey(lists) { it.item.key }
    }

    private fun freshItemSearch(
        connection: Connection,
        bound: BoundSearchSql,
        counter: RowReadCounter? = null
    ): List<ItemSearchListRow> {
        assertEquals(bound.args.size, bound.sql.count { it == '?' })
        connection.prepareStatement(bound.sql).use { statement ->
            bound.args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { resultSet ->
                return readItemRows(if (counter != null) countingResultSet(resultSet, counter) else resultSet)
            }
        }
    }
}
