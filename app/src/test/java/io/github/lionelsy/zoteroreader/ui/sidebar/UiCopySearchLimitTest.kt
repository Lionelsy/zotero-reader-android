package io.github.lionelsy.zoteroreader.ui.sidebar

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the explicit search-limit copy: `UiCopy.searchLimitNotice` maps the shared
 * classification to `SearchLimitNotice`, over-limit empty states show the localized char/word
 * limit copy for every list view in Chinese and English, and unlimited search states keep the
 * existing wording unchanged.
 *
 * red-newapi: references `SearchLimitNotice`, `UiCopy.searchLimitNotice`, the `searchLimit`
 * parameter of `UiCopy.emptyState` and the two new sidebar string resources, all added by H3-08;
 * the baseline has none of them, so this class is expected to fail compilation until they land.
 */
class UiCopySearchLimitTest {

    private fun limitCopy(
        filter: NavigationFilter,
        searchLimit: SearchLimitNotice,
        strings: AppStrings
    ) = UiCopy.emptyState(
        filter = filter,
        isSearching = true,
        hasZoteroConfigured = true,
        hasEverSynced = true,
        strings = strings,
        searchLimit = searchLimit
    )

    private fun unlimitedCopy(
        filter: NavigationFilter,
        strings: AppStrings
    ) = UiCopy.emptyState(
        filter = filter,
        isSearching = true,
        hasZoteroConfigured = true,
        hasEverSynced = true,
        strings = strings
    )

    @Test
    fun searchLimitNotice_mapsTheSharedClassification() {
        val q200 = "a".repeat(200)
        val q201 = "a".repeat(201)
        val words32 = (1..32).map { "w$it" }.joinToString(" ")
        val words33 = (1..33).map { "w$it" }.joinToString(" ")
        val longWords33 = (1..33).map { "w$it".padEnd(20, 'x') }.joinToString(" ")

        assertEquals(SearchLimitNotice.None, UiCopy.searchLimitNotice(""))
        assertEquals(SearchLimitNotice.None, UiCopy.searchLimitNotice("   "))
        assertEquals(SearchLimitNotice.None, UiCopy.searchLimitNotice(q200))
        assertEquals(SearchLimitNotice.None, UiCopy.searchLimitNotice("  $q200 "))
        assertEquals(SearchLimitNotice.None, UiCopy.searchLimitNotice(words32))

        assertEquals(SearchLimitNotice.TooLong, UiCopy.searchLimitNotice(q201))
        assertEquals(SearchLimitNotice.TooLong, UiCopy.searchLimitNotice(longWords33))

        assertEquals(SearchLimitNotice.TooManyWords, UiCopy.searchLimitNotice(words33))
    }

    @Test
    fun emptyState_overLimitShowsLimitCopyForItemsAndNotesInChinese() {
        val strings = ResourceFileAppStrings()
        val expectedTooLongTitle = strings.format(R.string.sidebar_ui_copy_search_limit_chars, "200")
        val expectedTooManyWordsTitle = strings.format(R.string.sidebar_ui_copy_search_limit_terms, "32")
        val existingItemsSearchTitle = strings[R.string.sidebar_ui_copy_empty_items_search_title]
        val existingNotesSearchTitle = strings[R.string.sidebar_ui_copy_empty_notes_search_title]
        val genericSearchSubtitle = strings[R.string.sidebar_ui_copy_empty_search_subtitle_generic]

        val itemsTooLong = limitCopy(NavigationFilter.AllItems, SearchLimitNotice.TooLong, strings)
        assertEquals(expectedTooLongTitle, itemsTooLong.title)
        assertTrue(itemsTooLong.title.contains("200"))
        assertNull(itemsTooLong.subtitle)
        assertTrue(itemsTooLong.title != existingItemsSearchTitle)

        val itemsTooManyWords =
            limitCopy(NavigationFilter.AllItems, SearchLimitNotice.TooManyWords, strings)
        assertEquals(expectedTooManyWordsTitle, itemsTooManyWords.title)
        assertTrue(itemsTooManyWords.title.contains("32"))
        assertNull(itemsTooManyWords.subtitle)
        assertTrue(itemsTooManyWords.title != existingItemsSearchTitle)

        val notesTooLong = limitCopy(NavigationFilter.AllNotes, SearchLimitNotice.TooLong, strings)
        assertEquals(expectedTooLongTitle, notesTooLong.title)
        assertTrue(notesTooLong.title.contains("200"))
        assertNull(notesTooLong.subtitle)
        assertTrue(notesTooLong.title != existingNotesSearchTitle)

        val notesTooManyWords =
            limitCopy(NavigationFilter.AllNotes, SearchLimitNotice.TooManyWords, strings)
        assertEquals(expectedTooManyWordsTitle, notesTooManyWords.title)
        assertTrue(notesTooManyWords.title.contains("32"))
        assertNull(notesTooManyWords.subtitle)
        assertTrue(notesTooManyWords.title != existingNotesSearchTitle)

        val otherViews = listOf(
            NavigationFilter.Collection("C1", "Reading"),
            NavigationFilter.Tag("ml"),
            NavigationFilter.Unread
        )
        otherViews.forEach { filter ->
            val tooLong = limitCopy(filter, SearchLimitNotice.TooLong, strings)
            assertEquals(
                "$filter must show the same char-limit title as AllItems",
                itemsTooLong.title,
                tooLong.title
            )
            assertNull(tooLong.subtitle)

            val tooManyWords = limitCopy(filter, SearchLimitNotice.TooManyWords, strings)
            assertEquals(
                "$filter must show the same word-limit title as AllItems",
                itemsTooManyWords.title,
                tooManyWords.title
            )
            assertNull(tooManyWords.subtitle)

            val none = limitCopy(filter, SearchLimitNotice.None, strings)
            assertEquals(
                "$filter without a limit keeps the existing search copy",
                existingItemsSearchTitle,
                none.title
            )
            assertEquals(genericSearchSubtitle, none.subtitle)
            assertTrue(none.title != expectedTooLongTitle)
            assertTrue(none.title != expectedTooManyWordsTitle)
        }
    }

    @Test
    fun emptyState_overLimitShowsLimitCopyForItemsAndNotesInEnglish() {
        val strings = EnglishTestStrings()
        val expectedTooLongTitle = strings.format(R.string.sidebar_ui_copy_search_limit_chars, "200")
        val expectedTooManyWordsTitle = strings.format(R.string.sidebar_ui_copy_search_limit_terms, "32")
        val existingItemsSearchTitle = strings[R.string.sidebar_ui_copy_empty_items_search_title]
        val existingNotesSearchTitle = strings[R.string.sidebar_ui_copy_empty_notes_search_title]
        val genericSearchSubtitle = strings[R.string.sidebar_ui_copy_empty_search_subtitle_generic]
        assertEquals("No matching items found", existingItemsSearchTitle)
        assertEquals("No matching notes found", existingNotesSearchTitle)
        assertTrue(expectedTooLongTitle.contains("200"))
        assertTrue(expectedTooManyWordsTitle.contains("32"))

        val itemsTooLong = limitCopy(NavigationFilter.AllItems, SearchLimitNotice.TooLong, strings)
        assertEquals(expectedTooLongTitle, itemsTooLong.title)
        assertTrue(itemsTooLong.title.contains("200"))
        assertNull(itemsTooLong.subtitle)
        assertTrue(itemsTooLong.title != "No matching items found")

        val itemsTooManyWords =
            limitCopy(NavigationFilter.AllItems, SearchLimitNotice.TooManyWords, strings)
        assertEquals(expectedTooManyWordsTitle, itemsTooManyWords.title)
        assertTrue(itemsTooManyWords.title.contains("32"))
        assertNull(itemsTooManyWords.subtitle)
        assertTrue(itemsTooManyWords.title != "No matching items found")

        val notesTooLong = limitCopy(NavigationFilter.AllNotes, SearchLimitNotice.TooLong, strings)
        assertEquals(expectedTooLongTitle, notesTooLong.title)
        assertTrue(notesTooLong.title.contains("200"))
        assertNull(notesTooLong.subtitle)
        assertTrue(notesTooLong.title != "No matching notes found")

        val notesTooManyWords =
            limitCopy(NavigationFilter.AllNotes, SearchLimitNotice.TooManyWords, strings)
        assertEquals(expectedTooManyWordsTitle, notesTooManyWords.title)
        assertTrue(notesTooManyWords.title.contains("32"))
        assertNull(notesTooManyWords.subtitle)
        assertTrue(notesTooManyWords.title != "No matching notes found")

        val otherViews = listOf(
            NavigationFilter.Collection("C1", "Reading"),
            NavigationFilter.Tag("ml"),
            NavigationFilter.Unread
        )
        otherViews.forEach { filter ->
            val tooLong = limitCopy(filter, SearchLimitNotice.TooLong, strings)
            assertEquals(
                "$filter must show the same English char-limit title as AllItems",
                itemsTooLong.title,
                tooLong.title
            )
            assertNull(tooLong.subtitle)

            val tooManyWords = limitCopy(filter, SearchLimitNotice.TooManyWords, strings)
            assertEquals(
                "$filter must show the same English word-limit title as AllItems",
                itemsTooManyWords.title,
                tooManyWords.title
            )
            assertNull(tooManyWords.subtitle)

            val none = limitCopy(filter, SearchLimitNotice.None, strings)
            assertEquals("No matching items found", none.title)
            assertEquals(genericSearchSubtitle, none.subtitle)
            assertTrue(none.title != expectedTooLongTitle)
            assertTrue(none.title != expectedTooManyWordsTitle)
        }
    }

    @Test
    fun emptyState_withoutLimitKeepsExistingSearchCopy() {
        val strings = ResourceFileAppStrings()
        val limitCharsTitle = strings.format(R.string.sidebar_ui_copy_search_limit_chars, "200")
        val limitTermsTitle = strings.format(R.string.sidebar_ui_copy_search_limit_terms, "32")
        val itemsSearchTitle = "没有找到匹配的文献"
        val notesSearchTitle = "没有找到匹配的笔记"
        assertEquals(itemsSearchTitle, strings[R.string.sidebar_ui_copy_empty_items_search_title])
        assertEquals(notesSearchTitle, strings[R.string.sidebar_ui_copy_empty_notes_search_title])
        val genericSubtitle = strings[R.string.sidebar_ui_copy_empty_search_subtitle_generic]
        val notesSubtitle = strings[R.string.sidebar_ui_copy_empty_search_subtitle_notes]

        val itemViews = listOf(
            NavigationFilter.AllItems,
            NavigationFilter.Collection("C1", "Reading"),
            NavigationFilter.Tag("ml"),
            NavigationFilter.Unread
        )
        itemViews.forEach { filter ->
            val explicitNone = limitCopy(filter, SearchLimitNotice.None, strings)
            assertEquals(itemsSearchTitle, explicitNone.title)
            assertEquals(genericSubtitle, explicitNone.subtitle)
            assertTrue(explicitNone.title != limitCharsTitle)
            assertTrue(explicitNone.title != limitTermsTitle)

            val omitted = unlimitedCopy(filter, strings)
            assertEquals(
                "omitting searchLimit must keep the existing copy for $filter",
                explicitNone,
                omitted
            )
        }

        val notesExplicitNone = limitCopy(NavigationFilter.AllNotes, SearchLimitNotice.None, strings)
        assertEquals(notesSearchTitle, notesExplicitNone.title)
        assertEquals(notesSubtitle, notesExplicitNone.subtitle)
        assertTrue(notesExplicitNone.title != limitCharsTitle)
        assertTrue(notesExplicitNone.title != limitTermsTitle)

        val notesOmitted = unlimitedCopy(NavigationFilter.AllNotes, strings)
        assertEquals(notesExplicitNone, notesOmitted)
    }
}
