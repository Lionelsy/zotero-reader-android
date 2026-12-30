package io.github.lionelsy.zoteroreader.data.zotero

import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Frozen values for the item/annotation UTF-8 budget constants and the shared clipping helpers:
 * the per-column caps of a full row stay within the 512 KiB row ceiling, and the helpers keep
 * unchanged text by reference while truncating oversized text on a code-point boundary.
 */
class ZoteroItemAnnotationBudgetApiTest {

    @Test
    fun budgetConstantsAndHelpersHaveFrozenValues() {
        assertEquals(524_288, ZoteroJsonParser.MAX_ITEM_ROW_TEXT_UTF8_BYTES)
        assertEquals(524_288, ZoteroJsonParser.MAX_ANNOTATION_ROW_TEXT_UTF8_BYTES)
        assertEquals(131_072, ZoteroJsonParser.MAX_CREATORS_JSON_UTF8_BYTES)
        assertTrue(ZoteroJsonParser.MAX_CREATORS_JSON_UTF8_BYTES <= 262_144)
        assertEquals(1_024, ZoteroJsonParser.MAX_CREATOR_FIELD_UTF8_BYTES)

        val itemColumnCaps = listOf(
            ZoteroJsonParser.MAX_TEXT_KEY_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_TYPE_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_TITLE_UTF8_BYTES,
            ZoteroJsonParser.MAX_CREATORS_JSON_UTF8_BYTES,
            ZoteroJsonParser.MAX_CREATORS_SUMMARY_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_DATE_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_YEAR_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_PUBLICATION_TITLE_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_DOI_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_URL_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_ABSTRACT_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_EXTRA_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_CITATION_KEY_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_VOLUME_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_ISSUE_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_PAGES_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_PUBLISHER_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_DATE_ADDED_UTF8_BYTES,
            ZoteroJsonParser.MAX_ITEM_DATE_MODIFIED_UTF8_BYTES
        )
        assertEquals(19, itemColumnCaps.size)
        assertEquals(
            64 + 64 + 8_192 + 131_072 + 8_192 + 256 + 16 + 4_096 + 1_024 + 8_192 +
                196_608 + 131_072 + 1_024 + 256 + 256 + 256 + 1_024 + 64 + 64,
            itemColumnCaps.sum()
        )
        assertEquals(491_792, itemColumnCaps.sum())
        assertTrue(itemColumnCaps.sum() <= ZoteroJsonParser.MAX_ITEM_ROW_TEXT_UTF8_BYTES)

        val annotationColumnCaps = listOf(
            ZoteroJsonParser.MAX_TEXT_KEY_UTF8_BYTES,
            ZoteroJsonParser.MAX_TEXT_KEY_UTF8_BYTES,
            ZoteroJsonParser.MAX_ANNOTATION_TYPE_UTF8_BYTES,
            ZoteroJsonParser.MAX_ANNOTATION_TEXT_UTF8_BYTES,
            ZoteroJsonParser.MAX_ANNOTATION_COMMENT_UTF8_BYTES,
            ZoteroJsonParser.MAX_ANNOTATION_COLOR_UTF8_BYTES,
            ZoteroJsonParser.MAX_ANNOTATION_PAGE_LABEL_UTF8_BYTES,
            ZoteroJsonParser.MAX_ANNOTATION_SORT_INDEX_UTF8_BYTES,
            ZoteroJsonParser.MAX_ANNOTATION_DATE_MODIFIED_UTF8_BYTES
        )
        assertEquals(9, annotationColumnCaps.size)
        assertEquals(
            64 + 64 + 64 + 196_608 + 131_072 + 64 + 256 + 256 + 64,
            annotationColumnCaps.sum()
        )
        assertEquals(328_512, annotationColumnCaps.sum())
        assertTrue(
            annotationColumnCaps.sum() <= ZoteroJsonParser.MAX_ANNOTATION_ROW_TEXT_UTF8_BYTES
        )

        val unchanged = "normal title"
        assertSame(unchanged, ZoteroJsonParser.clipUtf8(unchanged, unchanged.length))
        assertEquals("", ZoteroJsonParser.clipUtf8("abc", 0))
        assertEquals("a".repeat(10), ZoteroJsonParser.clipUtf8("a".repeat(100), 10))

        val empty = ZoteroJsonParser.boundCreatorsJson(emptyList())
        assertEquals("[]", empty.creatorsJson)
        assertTrue(empty.keptCreators.isEmpty())
        assertFalse(empty.truncated)

        val creators = listOf(
            ZoteroCreatorDto(creatorType = "author", firstName = "Ada", lastName = "Lovelace"),
            ZoteroCreatorDto(creatorType = "author", firstName = "Alan", lastName = "Turing")
        )
        val bounded = ZoteroJsonParser.boundCreatorsJson(creators)
        assertFalse(bounded.truncated)
        assertEquals(creators, bounded.keptCreators)
        assertEquals(
            ZoteroJsonParser.json.encodeToString(
                ListSerializer(ZoteroCreatorDto.serializer()),
                creators
            ),
            bounded.creatorsJson
        )
        assertTrue(
            ZoteroJsonParser.utf8ByteLength(bounded.creatorsJson) <=
                ZoteroJsonParser.MAX_CREATORS_JSON_UTF8_BYTES
        )
    }
}
