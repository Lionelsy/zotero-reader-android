package io.github.lionelsy.zoteroreader.data.db

import io.github.lionelsy.zoteroreader.data.zotero.ZoteroCreatorDto
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroJsonParser
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Executes the production item-list `LIKE` statement (`LibraryDao.ITEM_LIST_LIKE_SEARCH_SQL`, the
 * exact string behind `searchItemListRowsLike`) against a real SQLite engine via sqlite-jdbc,
 * binding the pattern built by the production [LibraryQueryHelpers.buildLikePattern]. The two
 * have to agree: the pattern escapes `\`, `%` and `_`, and every `LIKE` in the statement carries
 * `ESCAPE '\'`.
 *
 * This is the regression test for two old bugs. A creator was matched on the `items.creatorsJson`
 * raw text, whose `firstName` and `lastName` keys made `name`, `first` or `last` hit nearly every
 * item that has authors. And the pattern dropped `_` and `%` instead of escaping them, so
 * `smith_2020` could not find the citation key `smith_2020_deep`.
 *
 * The creators here are encoded by [ZoteroJsonParser.json], the instance that stores them, so the
 * raw text is the real format rather than a hand-written approximation of it.
 */
class ItemListLikeSearchSqlTest {

    private val seungwooShin = ZoteroCreatorDto(firstName = "Seungwoo", lastName = "Shin")
    private val minsooKim = ZoteroCreatorDto(firstName = "Minsoo", lastName = "Kim")
    private val jaehoonLee = ZoteroCreatorDto(firstName = "Jaehoon", lastName = "Lee")

    @Test
    fun aCreatorIsMatchedOnCreatorsTextNotOnTheJsonKeyNames() {
        withDatabase { connection ->
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_EDITOR",
                    title = "Attention is all you need",
                    creatorsSummary = "Seungwoo Shin",
                    creatorsJson = storedCreators(seungwooShin, ZoteroCreatorDto(creatorType = "editor", firstName = "Minsoo", lastName = "Kim"))
                )
            )
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_ORGANISATION",
                    title = "World health report",
                    creatorsSummary = "WHO",
                    creatorsJson = storedCreators(ZoteroCreatorDto(name = "WHO"))
                )
            )
            insertItem(
                connection,
                StoredItem(
                    key = "ITEM_TITLED",
                    title = "Named entity recognition",
                    creatorsJson = storedCreators(ZoteroCreatorDto(firstName = "Ada", lastName = "Lovelace"))
                )
            )

            // The premise of the regression: the stored raw text carries the key names.
            assertEquals(
                """[{"firstName":"Seungwoo","lastName":"Shin"},{"creatorType":"editor","firstName":"Minsoo","lastName":"Kim"}]""",
                creatorsJsonOf(connection, "ITEM_EDITOR")
            )

            // Whole words, the states passed through while typing them, and the fields of a
            // non-author role. Only the title that really contains the word may match.
            val expected: Map<String, List<String>> = mapOf(
                "name" to listOf("ITEM_TITLED"),
                "nam" to listOf("ITEM_TITLED"),
                "first" to emptyList(),
                "fir" to emptyList(),
                "last" to emptyList(),
                "las" to emptyList(),
                "creator" to emptyList(),
                "type" to emptyList(),
                "editor" to emptyList()
            )
            assertEquals(
                "a JSON key name must not stand in for a creator",
                expected,
                expected.keys.associateWith { term -> search(connection, term) }
            )
        }
    }

    @Test
    fun aThirdAuthorIsStillFoundThroughCreatorsText() {
        withDatabase { connection ->
            insertItem(connection, itemWithThirdCreator("ITEM_THIRD", jaehoonLee))

            assertEquals(listOf("ITEM_THIRD"), search(connection, "Jaehoon"))
        }
    }

    @Test
    fun aSingleFieldChineseNameIsStillFoundThroughCreatorsText() {
        withDatabase { connection ->
            insertItem(connection, itemWithThirdCreator("ITEM_SINGLE_FIELD", ZoteroCreatorDto(name = "伟")))

            assertEquals(listOf("ITEM_SINGLE_FIELD"), search(connection, "伟"))
        }
    }

    @Test
    fun anUnspacedChineseFullNameIsStillFoundThroughCreatorsText() {
        withDatabase { connection ->
            // The raw JSON keeps 伟 and 王 apart; only `creatorsText` joins them into 王伟.
            insertItem(
                connection,
                itemWithThirdCreator("ITEM_UNSPACED", ZoteroCreatorDto(firstName = "伟", lastName = "王"))
            )

            assertEquals(listOf("ITEM_UNSPACED"), search(connection, "王伟"))
        }
    }

    @Test
    fun anInnerChineseSubstringIsFoundByTheLikeStatement() {
        withDatabase { connection ->
            insertItem(
                connection,
                StoredItem(key = "ITEM_INNER_SUBSTRING", title = "基于深度学习的目标检测")
            )
            insertItem(
                connection,
                StoredItem(key = "ITEM_FULLWIDTH_COLON", title = "深度学习：原理")
            )

            assertEquals(
                "LIKE is what finds a substring inside a continuous Chinese title",
                setOf("ITEM_INNER_SUBSTRING", "ITEM_FULLWIDTH_COLON"),
                search(connection, "深度学习").toSet()
            )
            assertEquals(
                "a suffix after a full-width colon is matched by LIKE as a plain substring",
                listOf("ITEM_FULLWIDTH_COLON"),
                search(connection, "原理")
            )
        }
    }

    @Test
    fun aCitationKeyIsFoundWithItsUnderscores() {
        withDatabase { connection ->
            insertItem(connection, StoredItem(key = "ITEM_BETTER_BIBTEX", title = "A paper", citationKey = "smith_2020_deep"))
            insertItem(connection, StoredItem(key = "ITEM_FLAT_KEY", title = "Another paper", citationKey = "smith2020x"))

            assertEquals(listOf("ITEM_BETTER_BIBTEX"), search(connection, "smith_2020"))
        }
    }

    @Test
    fun aPercentSignIsMatchedLiterally() {
        withDatabase { connection ->
            insertItem(connection, StoredItem(key = "ITEM_RECALL", title = "Achieving 100% recall"))
            insertItem(connection, StoredItem(key = "ITEM_THOUSAND", title = "Evaluating 1000 items"))

            assertEquals(listOf("ITEM_RECALL"), search(connection, "100%"))
        }
    }

    @Test
    fun aBackslashIsMatchedLiterally() {
        withDatabase { connection ->
            insertItem(connection, StoredItem(key = "ITEM_BACKSLASH", title = """Paths like a\b in practice"""))
            insertItem(connection, StoredItem(key = "ITEM_PLAIN", title = "Paths like ab in practice"))

            assertEquals(listOf("ITEM_BACKSLASH"), search(connection, """a\b"""))
        }
    }

    @Test
    fun everyLikeBranchMatchesAnUnderscoreLiterally() {
        withDatabase { connection ->
            // One `LIKE` per column of the statement. For each of them: an item whose text holds
            // `x_y`, and one whose text holds `xy` instead.
            val columns = listOf(
                "TITLE", "CREATORS_SUMMARY", "CREATORS_TEXT", "ABSTRACT", "PUBLICATION",
                "CITATION_KEY", "DOI", "TAG", "NOTE"
            )
            for (column in columns) {
                insertItem(connection, itemMarked("ITEM_$column", column, "x_y"))
                insertItem(connection, itemMarked("ITEM_FLAT_$column", column, "xy"))
            }

            assertEquals(
                "each column's `LIKE` must honour the escape, or that column cannot be searched for `_`",
                columns.map { "ITEM_$it" }.toSet(),
                search(connection, "x_y").toSet()
            )
            assertEquals(
                "an underscore in the stored text is not dropped to match a plain keyword",
                columns.map { "ITEM_FLAT_$it" }.toSet(),
                search(connection, "xy").toSet()
            )
        }
    }

    @Test
    fun whileCreatorsTextIsStillEmptyAfterTheV4UpgradeOnlyTheSummarisedAuthorIsFound() {
        withDatabase { connection ->
            // `MIGRATION_3_4` refills `item_fts` with an empty `creatorsText`; it stays empty
            // until `FtsCreatorsIndexUpgrade.runOnce` rebuilds the index in the background.
            insertItem(
                connection,
                itemWithThirdCreator("ITEM_WINDOW", jaehoonLee).copy(creatorsSummary = "Seungwoo Shin et al."),
                creatorsText = ""
            )

            assertEquals(
                "the first author is still found through creatorsSummary",
                listOf("ITEM_WINDOW"),
                search(connection, "Seungwoo")
            )
            assertEquals(
                "a later author has to wait for the rebuild; this is the accepted trade-off",
                emptyList<String>(),
                search(connection, "Jaehoon")
            )
        }
    }

    // -------------------------------------------------------------------------
    // Fixtures
    // -------------------------------------------------------------------------

    /** One row of `items`, plus the `item_fts`, `item_tags` and `notes` rows that belong to it. */
    private data class StoredItem(
        val key: String,
        val title: String = "A paper on attention",
        val creatorsJson: String = "[]",
        val creatorsSummary: String = "",
        val citationKey: String = "",
        val doi: String = "",
        val abstractNote: String = "",
        val publicationTitle: String = "",
        val tag: String? = null,
        val noteText: String? = null
    )

    /**
     * An item with three creators, so `creatorsSummary` shows only the first one: nothing but
     * `creatorsText` can match [third]'s name.
     */
    private fun itemWithThirdCreator(key: String, third: ZoteroCreatorDto): StoredItem = StoredItem(
        key = key,
        creatorsSummary = "Shin et al.",
        creatorsJson = storedCreators(seungwooShin, minsooKim, third)
    )

    /** An item in which [marker] appears in the column [column] reads, and nowhere else. */
    private fun itemMarked(key: String, column: String, marker: String): StoredItem = when (column) {
        "TITLE" -> StoredItem(key, title = "A study of $marker")
        "CREATORS_SUMMARY" -> StoredItem(key, creatorsSummary = "$marker et al.")
        "CREATORS_TEXT" -> StoredItem(key, creatorsJson = storedCreators(ZoteroCreatorDto(name = marker)))
        "ABSTRACT" -> StoredItem(key, abstractNote = "We study $marker.")
        "PUBLICATION" -> StoredItem(key, publicationTitle = "Journal of $marker")
        "CITATION_KEY" -> StoredItem(key, citationKey = "${marker}_2024")
        "DOI" -> StoredItem(key, doi = "10.1000/$marker")
        "TAG" -> StoredItem(key, tag = "$marker tag")
        "NOTE" -> StoredItem(key, noteText = "A note about $marker")
        else -> throw IllegalArgumentException("unknown LIKE column: $column")
    }

    /** `items.creatorsJson` exactly as [ZoteroJsonParser] stores it. */
    private fun storedCreators(vararg creators: ZoteroCreatorDto): String =
        ZoteroJsonParser.json.encodeToString(
            ListSerializer(ZoteroCreatorDto.serializer()),
            creators.toList()
        )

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
                        "deleted INTEGER NOT NULL DEFAULT 0, isTrashed INTEGER NOT NULL DEFAULT 0)"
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

    /** Writes [item] the way the sync path does; [creatorsText] defaults to the production value. */
    private fun insertItem(connection: Connection, item: StoredItem, creatorsText: String? = null) {
        connection.prepareStatement(
            "INSERT INTO items (`key`, itemType, title, creatorsJson, creatorsSummary, citationKey, doi, " +
                "abstractNote, publicationTitle, dateModified) VALUES (?, 'journalArticle', ?, ?, ?, ?, ?, ?, ?, '2024-01-01')"
        ).use { statement ->
            statement.setString(1, item.key)
            statement.setString(2, item.title)
            statement.setString(3, item.creatorsJson)
            statement.setString(4, item.creatorsSummary)
            statement.setString(5, item.citationKey)
            statement.setString(6, item.doi)
            statement.setString(7, item.abstractNote)
            statement.setString(8, item.publicationTitle)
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
            statement.setString(7, item.tag.orEmpty())
            statement.setString(8, item.noteText.orEmpty())
            statement.executeUpdate()
        }
        if (item.tag != null) {
            connection.prepareStatement(
                "INSERT INTO item_tags (`itemKey`, `tag`, isAutomatic) VALUES (?, ?, 0)"
            ).use { statement ->
                statement.setString(1, item.key)
                statement.setString(2, item.tag)
                statement.executeUpdate()
            }
        }
        if (item.noteText != null) {
            connection.prepareStatement(
                "INSERT INTO notes (`key`, parentItemKey, title, plainText, isDeleted) " +
                    "VALUES (?, ?, 'Note', ?, 0)"
            ).use { statement ->
                statement.setString(1, "NOTE_OF_${item.key}")
                statement.setString(2, item.key)
                statement.setString(3, item.noteText)
                statement.executeUpdate()
            }
        }
    }

    private fun creatorsJsonOf(connection: Connection, key: String): String =
        connection.prepareStatement("SELECT creatorsJson FROM items WHERE `key` = ?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { resultSet ->
                resultSet.next()
                resultSet.getString(1)
            }
        }

    /** Runs the production statement with the production pattern for [rawQuery]; returns the keys. */
    private fun search(connection: Connection, rawQuery: String): List<String> {
        val pattern = LibraryQueryHelpers.buildLikePattern(rawQuery)
        val sql = LibraryDao.ITEM_LIST_LIKE_SEARCH_SQL.replace(":pattern", "?")
        val bindCount = sql.count { it == '?' }
        assertTrue("the statement must bind the pattern", bindCount >= 1)

        connection.prepareStatement(sql).use { statement ->
            repeat(bindCount) { index -> statement.setString(index + 1, pattern) }
            statement.executeQuery().use { resultSet ->
                val keys = ArrayList<String>()
                while (resultSet.next()) {
                    keys.add(resultSet.getString("key"))
                }
                return keys
            }
        }
    }
}
