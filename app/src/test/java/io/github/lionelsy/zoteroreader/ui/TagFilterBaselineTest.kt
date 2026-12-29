package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.ItemTagEntity
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroSyncRepositoryTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * H3-07 red-existing baseline guard for the tag row query's default scope: with the "show
 * automatic tags" preference off (the default), tag rows must contain manual tags only.
 *
 * Only baseline symbols are used ([ZoteroSyncRepositoryTest.FakeLibraryDao], [ItemEntity],
 * [ItemTagEntity], `runTest`, `first()`), so the file compiles on the baseline and fails at run
 * time until `observeItemListRowsByTag` filters automatic rows by default.
 */
class TagFilterBaselineTest {

    @Test
    fun tagRowsDefaultToManualOnlyWhenShowAutoTagsIsOff() = runTest {
        val dao = ZoteroSyncRepositoryTest.FakeLibraryDao()
        dao.items["A"] = ItemEntity(key = "A", itemType = "journalArticle", title = "Manual AI")
        dao.items["B"] = ItemEntity(key = "B", itemType = "journalArticle", title = "Auto AI")
        dao.itemTags["A" to "AI"] = ItemTagEntity("A", "AI", isAutomatic = false)
        dao.itemTags["B" to "AI"] = ItemTagEntity("B", "AI", isAutomatic = true)

        val rows = dao.observeItemListRowsByTag("AI").first()
        assertEquals("OFF keeps only the manual tag row", listOf("A"), rows.map { it.key })
    }
}
