package io.github.lionelsy.zoteroreader.ui.list

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The title order on the device's ICU. `ListOrderingTest` keeps the JVM to what is the same on
 * the JDK's collation (Latin letters, case, accents, stability); the order of Chinese characters
 * is pinned here instead.
 */
@RunWith(AndroidJUnit4::class)
class ListOrderingInstrumentedTest {

    private fun row(key: String, title: String) =
        ItemListRow(key = key, itemType = "journalArticle", title = title)

    private fun titlesByTitleOrder(vararg titles: String): List<String> =
        sortItems(
            titles.mapIndexed { index, title -> row("ROW_$index", title) },
            ItemSortOrder.TITLE_ASC
        ).map { it.title }

    @Test
    fun chineseTitlesFollowTheirPinyinReading() {
        assertEquals(listOf("李四", "王五", "张三"), titlesByTitleOrder("张三", "李四", "王五"))
    }

    @Test
    fun chineseTitlesComeBeforeLatinTitles() {
        // Android's ICU zh-CN pinyin collation puts Han ahead of Latin (`[reorder Hani]`).
        assertEquals(listOf("苹果", "apple", "Zebra"), titlesByTitleOrder("Zebra", "苹果", "apple"))
    }

    @Test
    fun latinTitlesKeepTheirAlphabeticalOrderIgnoreCase() {
        assertEquals(
            listOf("Apple", "banana", "cherry"),
            titlesByTitleOrder("banana", "Apple", "cherry")
        )
    }

    @Test
    fun equalTitlesKeepTheirIncomingOrder() {
        val rows = listOf(
            row("A3", "Apple"),
            row("C1", "苹果"),
            row("A1", "apple"),
            row("C2", "苹果"),
            row("B", "banana")
        )

        // Chinese titles come first. Within one script, case variants and equal titles share a
        // key and keep their incoming order.
        assertEquals(
            listOf("C1", "C2", "A3", "A1", "B"),
            sortItems(rows, ItemSortOrder.TITLE_ASC).map { it.key }
        )
    }

    @Test
    fun anEmptyTitleComesFirstAndAnUntitledItemStaysAheadOfTitlesStartingWithALetterOrDigit() {
        // The parser stores "(Untitled)" for an item without a title.
        assertEquals(
            listOf("", "(Untitled)", "1 paper", "A paper"),
            titlesByTitleOrder("A paper", "(Untitled)", "1 paper", "")
        )
    }
}
