package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.CreatorNames
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader

/**
 * Behavioral checks for the UTF-8 byte budgets applied to parsed item and annotation records.
 * Normal records stay unchanged; oversized text columns are truncated on code-point boundaries;
 * creators JSON stays a valid array of whole creator objects; keys are validated instead of
 * truncated; and the regular, streaming and small-body fallback batch paths agree.
 */
class ZoteroItemAnnotationBudgetTest {

    private fun str(value: String): JsonElement = JsonPrimitive(value)

    private fun obj(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(mapOf(*pairs))

    private fun creatorsElement(creators: List<ZoteroCreatorDto>): JsonElement =
        ZoteroJsonParser.json.parseToJsonElement(
            ZoteroJsonParser.json.encodeToString(ListSerializer(ZoteroCreatorDto.serializer()), creators)
        )

    private fun longNameCreators(count: Int): List<ZoteroCreatorDto> =
        (0 until count).map { index ->
            val suffix = index.toString().padStart(3, '0')
            ZoteroCreatorDto(
                creatorType = "author",
                firstName = "F".repeat(180) + suffix,
                lastName = "L".repeat(180) + suffix
            )
        }

    private fun itemRowUtf8Bytes(item: ItemEntity): Int =
        ZoteroJsonParser.utf8ByteLength(item.key) +
            ZoteroJsonParser.utf8ByteLength(item.itemType) +
            ZoteroJsonParser.utf8ByteLength(item.title) +
            ZoteroJsonParser.utf8ByteLength(item.creatorsJson) +
            ZoteroJsonParser.utf8ByteLength(item.creatorsSummary) +
            ZoteroJsonParser.utf8ByteLength(item.date) +
            ZoteroJsonParser.utf8ByteLength(item.year) +
            ZoteroJsonParser.utf8ByteLength(item.publicationTitle) +
            ZoteroJsonParser.utf8ByteLength(item.doi) +
            ZoteroJsonParser.utf8ByteLength(item.url) +
            ZoteroJsonParser.utf8ByteLength(item.abstractNote) +
            ZoteroJsonParser.utf8ByteLength(item.extra) +
            ZoteroJsonParser.utf8ByteLength(item.citationKey) +
            ZoteroJsonParser.utf8ByteLength(item.volume) +
            ZoteroJsonParser.utf8ByteLength(item.issue) +
            ZoteroJsonParser.utf8ByteLength(item.pages) +
            ZoteroJsonParser.utf8ByteLength(item.publisher) +
            ZoteroJsonParser.utf8ByteLength(item.dateAdded) +
            ZoteroJsonParser.utf8ByteLength(item.dateModified)

    private fun annotationRowUtf8Bytes(annotation: AnnotationEntity): Int =
        ZoteroJsonParser.utf8ByteLength(annotation.key) +
            ZoteroJsonParser.utf8ByteLength(annotation.parentAttachmentKey) +
            ZoteroJsonParser.utf8ByteLength(annotation.type) +
            ZoteroJsonParser.utf8ByteLength(annotation.text) +
            ZoteroJsonParser.utf8ByteLength(annotation.comment) +
            ZoteroJsonParser.utf8ByteLength(annotation.color) +
            ZoteroJsonParser.utf8ByteLength(annotation.pageLabel) +
            ZoteroJsonParser.utf8ByteLength(annotation.sortIndex) +
            ZoteroJsonParser.utf8ByteLength(annotation.dateModified)

    private fun assertPlainTruncation(text: String) {
        assertFalse(text.contains('\u2026'))
        assertFalse(text.contains('\uFFFD'))
    }

    private fun assertNoReplacementOrLoneSurrogates(text: String) {
        assertFalse(text.contains('\uFFFD'))
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            if (Character.isHighSurrogate(ch)) {
                assertTrue(index + 1 < text.length && Character.isLowSurrogate(text[index + 1]))
                index += 2
            } else {
                assertFalse(Character.isLowSurrogate(ch))
                index++
            }
        }
    }

    private fun encodeJsonString(value: String): String =
        ZoteroJsonParser.json.encodeToString(String.serializer(), value)

    private fun itemRecordJson(key: String, version: Long, title: String): String =
        """{"key":"$key","version":$version,"data":{"key":"$key","version":$version,"itemType":"journalArticle","title":"$title"}}"""

    private fun annotationRecordJson(key: String, version: Long, parentItem: String): String =
        """{"key":"$key","version":$version,"data":{"key":"$key","version":$version,"itemType":"annotation","parentItem":"$parentItem","annotationType":"highlight","annotationText":"note","annotationComment":"comment"}}"""

    @Test
    fun parseLibraryItem_normalLongItemStaysByteForByteUnchanged() {
        val title = "Title: " + "\u673A\u5668\u5B66\u4E60".repeat(150) + " " +
            String(Character.toChars(0x1F600)).repeat(50)
        val abstractNote = "Abstract: " + "A".repeat(49_000) + " end"
        val extra = "arXiv: 2401.00001\nDOI: 10.1000/normal.42\nCitation Key: norm2024\n" +
            "x".repeat(10_000)
        val url = "https://example.org/" + "p".repeat(2_000)
        val publicationTitle = "Journal of " + "P".repeat(1_000)
        val creators = (0 until 40).map { index ->
            val suffix = index.toString().padStart(3, '0')
            ZoteroCreatorDto(creatorType = "author", firstName = "First$suffix", lastName = "Last$suffix")
        }
        val data = obj(
            "itemType" to str("journalArticle"),
            "title" to str(title),
            "creators" to creatorsElement(creators),
            "abstractNote" to str(abstractNote),
            "extra" to str(extra),
            "url" to str(url),
            "publicationTitle" to str(publicationTitle),
            "date" to str("2024"),
            "volume" to str("12"),
            "issue" to str("3"),
            "pages" to str("100-120"),
            "publisher" to str("Test Press"),
            "dateAdded" to str("added-at-epoch-1"),
            "dateModified" to str("modified-at-epoch-2")
        )

        val parsed = ZoteroJsonParser.parseLibraryItem(
            "ITEM0001",
            42L,
            "journalArticle",
            ZoteroItemMetaDto(creatorSummary = "Meta Summary", parsedDate = "2024"),
            data
        )
        val item = parsed.item

        assertEquals("ITEM0001", item.key)
        assertEquals("journalArticle", item.itemType)
        assertEquals(title, item.title)
        assertEquals(abstractNote, item.abstractNote)
        assertEquals(extra, item.extra)
        assertEquals(url, item.url)
        assertEquals(publicationTitle, item.publicationTitle)
        assertEquals("2024", item.date)
        assertEquals("2024", item.year)
        assertEquals("10.1000/normal.42", item.doi)
        assertEquals("norm2024", item.citationKey)
        assertEquals("12", item.volume)
        assertEquals("3", item.issue)
        assertEquals("100-120", item.pages)
        assertEquals("Test Press", item.publisher)
        assertEquals("added-at-epoch-1", item.dateAdded)
        assertEquals("modified-at-epoch-2", item.dateModified)
        assertEquals("Last000 et al.", item.creatorsSummary)
        assertEquals(
            ZoteroJsonParser.json.encodeToString(ListSerializer(ZoteroCreatorDto.serializer()), creators),
            item.creatorsJson
        )
        assertEquals(42L, item.version)
        assertFalse(item.deleted)
        assertFalse(item.isTrashed)
        assertTrue(parsed.collectionRefs.isEmpty())
        assertTrue(parsed.tags.isEmpty())
        assertTrue(itemRowUtf8Bytes(item) <= 524_288)
    }

    @Test
    fun parseLibraryItem_oversizedColumnsAreClippedWithinRowBudget() {
        val extra = "x".repeat(200_000) + "\nDOI: 10.1000/" + "d".repeat(2_500_000) +
            "\nCitation Key: " + "k".repeat(200_000)
        val data = obj(
            "itemType" to str("journalArticle"),
            "title" to str("T".repeat(100_000)),
            "abstractNote" to str("A".repeat(2_500_000)),
            "extra" to str(extra),
            "url" to str("U".repeat(20_000)),
            "publicationTitle" to str("P".repeat(10_000)),
            "volume" to str("V".repeat(1_000)),
            "issue" to str("I".repeat(1_000)),
            "pages" to str("G".repeat(1_000)),
            "publisher" to str("B".repeat(5_000)),
            "date" to str("2024" + "D".repeat(1_000))
        )

        val item = ZoteroJsonParser.parseLibraryItem("ITEM0001", 5L, "journalArticle", null, data).item

        assertEquals("T".repeat(8_192), item.title)
        assertEquals(8_192, ZoteroJsonParser.utf8ByteLength(item.title))
        assertEquals("A".repeat(196_608), item.abstractNote)
        assertEquals(196_608, ZoteroJsonParser.utf8ByteLength(item.abstractNote))
        assertEquals("x".repeat(131_072), item.extra)
        assertEquals(131_072, ZoteroJsonParser.utf8ByteLength(item.extra))
        assertEquals("10.1000/" + "d".repeat(1_016), item.doi)
        assertEquals(1_024, ZoteroJsonParser.utf8ByteLength(item.doi))
        assertEquals("k".repeat(1_024), item.citationKey)
        assertEquals(1_024, ZoteroJsonParser.utf8ByteLength(item.citationKey))
        assertEquals("U".repeat(8_192), item.url)
        assertEquals("P".repeat(4_096), item.publicationTitle)
        assertEquals("V".repeat(256), item.volume)
        assertEquals("I".repeat(256), item.issue)
        assertEquals("G".repeat(256), item.pages)
        assertEquals("B".repeat(1_024), item.publisher)
        assertEquals("2024" + "D".repeat(252), item.date)
        assertEquals(256, ZoteroJsonParser.utf8ByteLength(item.date))
        assertEquals("2024", item.year)
        listOf(
            item.title, item.abstractNote, item.extra, item.doi, item.citationKey, item.url,
            item.publicationTitle, item.volume, item.issue, item.pages, item.publisher, item.date
        ).forEach { assertPlainTruncation(it) }
        assertTrue(itemRowUtf8Bytes(item) <= 524_288)
    }

    @Test
    fun parseAnnotation_oversizedColumnsAreClippedWithinRowBudget() {
        val data = obj(
            "parentItem" to str("ATT00001"),
            "annotationType" to str("T".repeat(1_000)),
            "annotationText" to str("X".repeat(2_500_000)),
            "annotationComment" to str("Y".repeat(2_500_000)),
            "annotationColor" to str("C".repeat(1_000)),
            "annotationPageLabel" to str("P".repeat(10_000)),
            "annotationSortIndex" to str("S".repeat(10_000)),
            "dateModified" to str("modified-" + "Z".repeat(200))
        )

        val parsed = ZoteroJsonParser.parseAnnotation("ANN00001", 12L, data)
        assertNotNull(parsed)
        val annotation = parsed!!

        assertEquals("ANN00001", annotation.key)
        assertEquals("ATT00001", annotation.parentAttachmentKey)
        assertEquals("T".repeat(64), annotation.type)
        assertEquals("X".repeat(196_608), annotation.text)
        assertEquals(196_608, ZoteroJsonParser.utf8ByteLength(annotation.text))
        assertEquals("Y".repeat(131_072), annotation.comment)
        assertEquals(131_072, ZoteroJsonParser.utf8ByteLength(annotation.comment))
        assertEquals("C".repeat(64), annotation.color)
        assertEquals("P".repeat(256), annotation.pageLabel)
        assertEquals("S".repeat(256), annotation.sortIndex)
        assertEquals("modified-" + "Z".repeat(55), annotation.dateModified)
        assertEquals(64, ZoteroJsonParser.utf8ByteLength(annotation.dateModified))
        listOf(
            annotation.type, annotation.text, annotation.comment, annotation.color,
            annotation.pageLabel, annotation.sortIndex, annotation.dateModified
        ).forEach { assertPlainTruncation(it) }
        assertEquals(328_400, annotationRowUtf8Bytes(annotation))
        assertTrue(annotationRowUtf8Bytes(annotation) <= 524_288)
    }

    @Test
    fun parseLibraryItem_unicodeBoundariesNeverSplitSurrogatePairs() {
        val highCjk = String(Character.toChars(0x20000))
        val emoji = String(Character.toChars(0x1F600))
        val cjk3 = String(Character.toChars(0x4E16))
        val data = obj(
            "itemType" to str("journalArticle"),
            "title" to str("x" + highCjk.repeat(3_000)),
            "abstractNote" to str("a" + emoji.repeat(600_000)),
            "extra" to str(cjk3.repeat(100_000))
        )

        val item = ZoteroJsonParser.parseLibraryItem("ITEM0001", 6L, "journalArticle", null, data).item

        val expectedTitle = "x" + highCjk.repeat(2_047)
        assertEquals(expectedTitle, item.title)
        assertEquals(8_189, ZoteroJsonParser.utf8ByteLength(item.title))
        assertEquals(2_048, item.title.codePointCount(0, item.title.length))
        assertTrue(item.title.endsWith(highCjk))
        assertTrue(Character.isHighSurrogate(item.title[item.title.length - 2]))
        assertTrue(Character.isLowSurrogate(item.title[item.title.length - 1]))
        assertNoReplacementOrLoneSurrogates(item.title)

        val expectedAbstract = "a" + emoji.repeat(49_151)
        assertEquals(expectedAbstract, item.abstractNote)
        assertEquals(196_605, ZoteroJsonParser.utf8ByteLength(item.abstractNote))
        assertEquals(98_303, item.abstractNote.length)
        assertTrue(item.abstractNote.endsWith(emoji))
        assertNoReplacementOrLoneSurrogates(item.abstractNote)

        val expectedExtra = cjk3.repeat(43_690)
        assertEquals(expectedExtra, item.extra)
        assertEquals(131_070, ZoteroJsonParser.utf8ByteLength(item.extra))
        assertEquals(43_690, item.extra.length)
        assertNoReplacementOrLoneSurrogates(item.extra)

        val annotationData = obj(
            "parentItem" to str("ATT00001"),
            "annotationType" to str("highlight"),
            "annotationText" to str(cjk3 + emoji.repeat(600_000)),
            "annotationComment" to str(highCjk.repeat(60_000))
        )
        val parsedAnnotation = ZoteroJsonParser.parseAnnotation("ANN00001", 7L, annotationData)
        assertNotNull(parsedAnnotation)
        val annotation = parsedAnnotation!!

        val expectedText = cjk3 + emoji.repeat(49_151)
        assertEquals(expectedText, annotation.text)
        assertEquals(196_607, ZoteroJsonParser.utf8ByteLength(annotation.text))
        assertEquals(98_303, annotation.text.length)
        assertTrue(annotation.text.endsWith(emoji))
        assertNoReplacementOrLoneSurrogates(annotation.text)

        val expectedComment = highCjk.repeat(32_768)
        assertEquals(expectedComment, annotation.comment)
        assertEquals(131_072, ZoteroJsonParser.utf8ByteLength(annotation.comment))
        assertEquals(65_536, annotation.comment.length)
        assertEquals(32_768, annotation.comment.codePointCount(0, annotation.comment.length))
        assertTrue(annotation.comment.endsWith(highCjk))
        assertTrue(Character.isHighSurrogate(annotation.comment[annotation.comment.length - 2]))
        assertTrue(Character.isLowSurrogate(annotation.comment[annotation.comment.length - 1]))
        assertNoReplacementOrLoneSurrogates(annotation.comment)
    }

    @Test
    fun parseLibraryItem_manyCreatorsAreClippedAtWholeObjectsWithConsistentSummary() {
        val creators = longNameCreators(600)
        val data = obj(
            "itemType" to str("journalArticle"),
            "title" to str("Many Creators"),
            "creators" to creatorsElement(creators)
        )

        val item = ZoteroJsonParser.parseLibraryItem("ITEM0001", 8L, "journalArticle", null, data).item

        val creatorsJsonBytes = ZoteroJsonParser.utf8ByteLength(item.creatorsJson)
        assertTrue(creatorsJsonBytes <= 131_072)
        assertTrue(creatorsJsonBytes > 130_000)
        val keptCreators = ZoteroJsonParser.json.decodeFromString(
            ListSerializer(ZoteroCreatorDto.serializer()),
            item.creatorsJson
        )
        assertTrue(keptCreators.size in 1..599)
        assertEquals(creators.take(keptCreators.size), keptCreators)
        assertEquals(
            item.creatorsJson,
            ZoteroJsonParser.json.encodeToString(
                ListSerializer(ZoteroCreatorDto.serializer()),
                keptCreators
            )
        )
        val nextPrefixBytes = ZoteroJsonParser.utf8ByteLength(
            ZoteroJsonParser.json.encodeToString(
                ListSerializer(ZoteroCreatorDto.serializer()),
                creators.take(keptCreators.size + 1)
            )
        )
        assertTrue(nextPrefixBytes > 131_072)
        assertEquals("L".repeat(180) + "000 et al.", item.creatorsSummary)
        assertEquals(ZoteroJsonParser.formatCreatorsSummary(keptCreators, null), item.creatorsSummary)
        val ftsText = CreatorNames.buildFtsText(item.creatorsJson)
        assertEquals(
            CreatorNames.buildFtsText(
                ZoteroJsonParser.json.encodeToString(
                    ListSerializer(ZoteroCreatorDto.serializer()),
                    keptCreators
                )
            ),
            ftsText
        )
        assertTrue(ftsText.contains(keptCreators.first().lastName!!))
        val firstDropped = creators[keptCreators.size]
        assertFalse(ftsText.contains(firstDropped.lastName!!))
    }

    @Test
    fun parseLibraryItem_singleOversizedCreatorFieldIsSubCappedAndIncluded() {
        val oversized = listOf(
            ZoteroCreatorDto(creatorType = "author", firstName = "Ada", lastName = "L".repeat(300_000)),
            ZoteroCreatorDto(creatorType = "author", firstName = "Bob", lastName = "Smith"),
            ZoteroCreatorDto(creatorType = "author", firstName = "Cara", lastName = "Jones")
        )
        val firstItem = ZoteroJsonParser.parseLibraryItem(
            "ITEM0001",
            9L,
            "journalArticle",
            null,
            obj(
                "itemType" to str("journalArticle"),
                "title" to str("Oversized Creator"),
                "creators" to creatorsElement(oversized)
            )
        ).item

        assertTrue(ZoteroJsonParser.utf8ByteLength(firstItem.creatorsJson) <= 131_072)
        val firstDecoded = ZoteroJsonParser.json.decodeFromString(
            ListSerializer(ZoteroCreatorDto.serializer()),
            firstItem.creatorsJson
        )
        assertEquals(3, firstDecoded.size)
        assertEquals(
            ZoteroCreatorDto(creatorType = "author", firstName = "Ada", lastName = "L".repeat(1_024)),
            firstDecoded[0]
        )
        assertEquals("L".repeat(1_024) + " et al.", firstItem.creatorsSummary)
        assertEquals(
            firstItem.creatorsJson,
            ZoteroJsonParser.json.encodeToString(ListSerializer(ZoteroCreatorDto.serializer()), firstDecoded)
        )

        val controlCreators = listOf(
            ZoteroCreatorDto(creatorType = "author", firstName = "Ctrl", lastName = "\u0001".repeat(50_000))
        )
        val secondItem = ZoteroJsonParser.parseLibraryItem(
            "ITEM0002",
            10L,
            "journalArticle",
            null,
            obj(
                "itemType" to str("journalArticle"),
                "title" to str("Control Creator"),
                "creators" to creatorsElement(controlCreators)
            )
        ).item

        assertTrue(ZoteroJsonParser.utf8ByteLength(secondItem.creatorsJson) <= 131_072)
        assertTrue(secondItem.creatorsJson.contains("\\u0001"))
        assertTrue(ZoteroJsonParser.utf8ByteLength(secondItem.creatorsJson) > 6_000)
        val secondDecoded = ZoteroJsonParser.json.decodeFromString(
            ListSerializer(ZoteroCreatorDto.serializer()),
            secondItem.creatorsJson
        )
        assertEquals(1, secondDecoded.size)
        assertEquals(
            ZoteroCreatorDto(creatorType = "author", firstName = "Ctrl", lastName = "\u0001".repeat(1_024)),
            secondDecoded[0]
        )

        val keptCreatorsItem = ZoteroJsonParser.parseLibraryItem(
            "ITEM0003",
            12L,
            "journalArticle",
            null,
            obj(
                "itemType" to str("journalArticle"),
                "title" to str("Kept Creator Summary Clip"),
                "creators" to creatorsElement(
                    listOf(
                        ZoteroCreatorDto(
                            creatorType = "author",
                            firstName = "Ada",
                            lastName = "L".repeat(12_000)
                        )
                    )
                )
            )
        ).item

        val keptCreatorsJsonBytes = ZoteroJsonParser.utf8ByteLength(keptCreatorsItem.creatorsJson)
        assertTrue(keptCreatorsJsonBytes in 12_001..131_072)
        assertTrue(keptCreatorsItem.creatorsJson.contains("L".repeat(12_000)))
        assertEquals("L".repeat(8_192), keptCreatorsItem.creatorsSummary)
        assertEquals(8_192, ZoteroJsonParser.utf8ByteLength(keptCreatorsItem.creatorsSummary))
        assertTrue(itemRowUtf8Bytes(keptCreatorsItem) <= 524_288)
    }

    @Test
    fun parseLibraryItem_emptyCreatorsClipOversizedMetaSummary() {
        val item = ZoteroJsonParser.parseLibraryItem(
            "ITEM0001",
            11L,
            "journalArticle",
            ZoteroItemMetaDto(creatorSummary = "S".repeat(20_000)),
            obj("itemType" to str("journalArticle"), "title" to str("Meta Summary Only"))
        ).item

        assertEquals("[]", item.creatorsJson)
        assertEquals("S".repeat(8_192), item.creatorsSummary)
        assertEquals(8_192, ZoteroJsonParser.utf8ByteLength(item.creatorsSummary))
    }

    @Test
    fun parseLibraryItem_allColumnsAtCapKeepRowWithinBudget() {
        val creators = longNameCreators(600)
        val data = obj(
            "itemType" to str("journalArticle"),
            "title" to str("T".repeat(9_000)),
            "creators" to creatorsElement(creators),
            "date" to str("2024" + "D".repeat(1_000)),
            "publicationTitle" to str("J".repeat(5_000)),
            "DOI" to str("10.1000/" + "d".repeat(2_000)),
            "url" to str("U".repeat(100_000)),
            "abstractNote" to str("A".repeat(2_500_000)),
            "extra" to str("x".repeat(150_000)),
            "citationKey" to str("k".repeat(2_000)),
            "volume" to str("V".repeat(1_000)),
            "issue" to str("I".repeat(1_000)),
            "pages" to str("G".repeat(1_000)),
            "publisher" to str("B".repeat(2_000)),
            "dateAdded" to str("A".repeat(200)),
            "dateModified" to str("M".repeat(200)),
            "collections" to JsonArray(listOf(JsonPrimitive("COL00001"))),
            "tags" to JsonArray(listOf(JsonObject(mapOf("tag" to JsonPrimitive("Tag One")))))
        )

        val parsed = ZoteroJsonParser.parseLibraryItem(
            "ITEM0001",
            13L,
            "journalArticle" + "Q".repeat(100),
            ZoteroItemMetaDto(creatorSummary = "Meta Summary"),
            data
        )
        val item = parsed.item

        assertEquals("ITEM0001", item.key)
        assertEquals(8, ZoteroJsonParser.utf8ByteLength(item.key))
        assertEquals("journalArticle" + "Q".repeat(50), item.itemType)
        assertEquals("T".repeat(8_192), item.title)
        assertEquals("2024" + "D".repeat(252), item.date)
        assertEquals("2024", item.year)
        assertEquals("J".repeat(4_096), item.publicationTitle)
        assertEquals("10.1000/" + "d".repeat(1_016), item.doi)
        assertEquals("U".repeat(8_192), item.url)
        assertEquals("A".repeat(196_608), item.abstractNote)
        assertEquals("x".repeat(131_072), item.extra)
        assertEquals("k".repeat(1_024), item.citationKey)
        assertEquals("V".repeat(256), item.volume)
        assertEquals("I".repeat(256), item.issue)
        assertEquals("G".repeat(256), item.pages)
        assertEquals("B".repeat(1_024), item.publisher)
        assertEquals("A".repeat(64), item.dateAdded)
        assertEquals("M".repeat(64), item.dateModified)

        val creatorsJsonBytes = ZoteroJsonParser.utf8ByteLength(item.creatorsJson)
        assertTrue(creatorsJsonBytes <= 131_072)
        assertTrue(creatorsJsonBytes > 130_000)
        val decodedCreators = ZoteroJsonParser.json.decodeFromString(
            ListSerializer(ZoteroCreatorDto.serializer()),
            item.creatorsJson
        )
        assertTrue(decodedCreators.size in 1..599)
        assertEquals(creators.take(decodedCreators.size), decodedCreators)
        assertEquals(ZoteroJsonParser.formatCreatorsSummary(decodedCreators, null), item.creatorsSummary)
        assertEquals("L".repeat(180) + "000 et al.", item.creatorsSummary)
        assertTrue(ZoteroJsonParser.utf8ByteLength(item.creatorsSummary) <= 8_192)

        assertEquals(1, parsed.collectionRefs.size)
        assertEquals("ITEM0001", parsed.collectionRefs.single().itemKey)
        assertEquals("COL00001", parsed.collectionRefs.single().collectionKey)
        assertEquals(1, parsed.tags.size)
        assertEquals("ITEM0001", parsed.tags.single().itemKey)
        assertEquals("Tag One", parsed.tags.single().tag)

        val rowBytes = itemRowUtf8Bytes(item)
        assertTrue(rowBytes in 480_000..524_288)
        assertTrue(rowBytes <= 524_288)
    }

    @Test
    fun parseAnnotation_allColumnsAtCapKeepRowWithinBudget() {
        val key = "K".repeat(64)
        val parentItem = "P".repeat(64)
        val data = obj(
            "parentItem" to str(parentItem),
            "annotationType" to str("T".repeat(1_000)),
            "annotationText" to str("X".repeat(2_500_000)),
            "annotationComment" to str("Y".repeat(2_500_000)),
            "annotationColor" to str("C".repeat(1_000)),
            "annotationPageLabel" to str("P".repeat(10_000)),
            "annotationSortIndex" to str("S".repeat(10_000)),
            "dateModified" to str("D".repeat(1_000))
        )

        val parsed = ZoteroJsonParser.parseAnnotation(key, 13L, data)
        assertNotNull(parsed)
        val annotation = parsed!!

        assertEquals(key, annotation.key)
        assertEquals(parentItem, annotation.parentAttachmentKey)
        assertEquals("T".repeat(64), annotation.type)
        assertEquals("X".repeat(196_608), annotation.text)
        assertEquals("Y".repeat(131_072), annotation.comment)
        assertEquals("C".repeat(64), annotation.color)
        assertEquals("P".repeat(256), annotation.pageLabel)
        assertEquals("S".repeat(256), annotation.sortIndex)
        assertEquals("D".repeat(64), annotation.dateModified)

        val columnBytes = listOf(
            annotation.key,
            annotation.parentAttachmentKey,
            annotation.type,
            annotation.text,
            annotation.comment,
            annotation.color,
            annotation.pageLabel,
            annotation.sortIndex,
            annotation.dateModified
        ).map { ZoteroJsonParser.utf8ByteLength(it) }
        assertEquals(listOf(64, 64, 64, 196_608, 131_072, 64, 256, 256, 64), columnBytes)
        assertEquals(328_512, columnBytes.sum())
        assertTrue(columnBytes.sum() <= 524_288)
        assertEquals(328_512, annotationRowUtf8Bytes(annotation))
        assertTrue(annotationRowUtf8Bytes(annotation) <= 524_288)
    }

    @Test
    fun parseItemsBatch_oversizedKeyRecordFailsInsteadOfTruncatingKey() {
        val itemKey64 = "A".repeat(64)
        val itemKey65 = "A".repeat(65)
        val parentKey64 = "B".repeat(64)
        val parentKey65 = "B".repeat(65)
        val annotationKey65 = "C".repeat(65)
        val records = listOf(
            itemRecordJson(itemKey64, 101L, "Item 64"),
            itemRecordJson(itemKey65, 102L, "Item 65"),
            annotationRecordJson("ANN00001", 103L, parentKey64),
            annotationRecordJson("ANN00002", 104L, parentKey65),
            annotationRecordJson(annotationKey65, 105L, "ATT00001")
        )
        val batchJson = records.joinToString(prefix = "[", postfix = "]", separator = ",")

        val batch = ZoteroJsonParser.parseItemsBatch(batchJson)

        assertEquals(5, batch.rawCount)
        assertEquals(105L, batch.maxVersion)
        assertEquals(listOf(itemKey64), batch.items.map { it.key })
        assertEquals(listOf(itemKey64), batch.itemKeysForRelations)
        assertEquals(listOf("ANN00001"), batch.annotations.map { it.key })
        assertEquals(parentKey64, batch.annotations.single().parentAttachmentKey)
        assertEquals(listOf(itemKey65, "ANN00002", annotationKey65), batch.failedParseKeys)
        assertEquals(
            mapOf(itemKey65 to 102L, "ANN00002" to 104L, annotationKey65 to 105L),
            batch.failedParseVersions
        )
        assertEquals(102L, batch.failedParseMinVersion)
        assertEquals(0, batch.unidentifiedParseFailureCount)
    }

    @Test
    fun parseItemsBatch_streamingAndLegacyProduceIdenticalTruncatedRecords() {
        val title = "T".repeat(20_000)
        val abstractNote = "A".repeat(300_000)
        val extra = "x".repeat(200_000) + "\nDOI: 10.1000/" + "d".repeat(100_000) +
            "\nCitation Key: " + "k".repeat(100_000)
        val url = "U".repeat(20_000)
        val creators = longNameCreators(600)
        val creatorsJsonText = ZoteroJsonParser.json.encodeToString(
            ListSerializer(ZoteroCreatorDto.serializer()),
            creators
        )
        val annotationText = "X".repeat(300_000)
        val annotationComment = "Y".repeat(200_000)
        val itemJson = """{"key":"ITEM0001","version":7,"data":{"key":"ITEM0001","version":7,"itemType":"journalArticle","title":${encodeJsonString(title)},"abstractNote":${encodeJsonString(abstractNote)},"extra":${encodeJsonString(extra)},"url":${encodeJsonString(url)},"creators":$creatorsJsonText}}"""
        val annotationJson = """{"key":"ANN00001","version":8,"data":{"key":"ANN00001","version":8,"itemType":"annotation","parentItem":"ATT00001","annotationType":"highlight","annotationText":${encodeJsonString(annotationText)},"annotationComment":${encodeJsonString(annotationComment)}}}"""
        val batchJson = "[$itemJson,$annotationJson]"

        val legacy = ZoteroJsonParser.parseItemsBatch(batchJson)
        val streamedNoBuffer = ZoteroJsonParser.parseItemsBatchStreaming(
            StringReader(batchJson),
            StreamParseLimits(fullBufferThresholdChars = 0)
        )
        val streamedSmallBatchFallback = ZoteroJsonParser.parseItemsBatchStreaming(
            StringReader(batchJson),
            StreamParseLimits(fullBufferThresholdChars = 2_000_000)
        )
        val streamedDefault = ZoteroJsonParser.parseItemsBatchStreaming(StringReader(batchJson))

        assertEquals(legacy, streamedNoBuffer)
        assertEquals(legacy, streamedSmallBatchFallback)
        assertEquals(legacy, streamedDefault)
        assertEquals(2, legacy.rawCount)
        assertEquals(1, legacy.items.size)
        assertEquals(1, legacy.annotations.size)
        assertTrue(legacy.failedParseKeys.isEmpty())

        val item = legacy.items.single()
        assertEquals("ITEM0001", item.key)
        assertEquals("T".repeat(8_192), item.title)
        assertEquals("A".repeat(196_608), item.abstractNote)
        assertEquals("x".repeat(131_072), item.extra)
        assertEquals("10.1000/" + "d".repeat(1_016), item.doi)
        assertEquals("k".repeat(1_024), item.citationKey)
        assertEquals("U".repeat(8_192), item.url)
        val creatorsBytes = ZoteroJsonParser.utf8ByteLength(item.creatorsJson)
        assertTrue(creatorsBytes <= 131_072)
        assertTrue(creatorsBytes > 130_000)
        val decodedCreators = ZoteroJsonParser.json.decodeFromString(
            ListSerializer(ZoteroCreatorDto.serializer()),
            item.creatorsJson
        )
        assertTrue(decodedCreators.size in 1..599)
        assertEquals(creators.take(decodedCreators.size), decodedCreators)
        assertEquals("L".repeat(180) + "000 et al.", item.creatorsSummary)

        val annotation = legacy.annotations.single()
        assertEquals("ANN00001", annotation.key)
        assertEquals("ATT00001", annotation.parentAttachmentKey)
        assertEquals("highlight", annotation.type)
        assertEquals("X".repeat(196_608), annotation.text)
        assertEquals("Y".repeat(131_072), annotation.comment)

        assertTrue(itemRowUtf8Bytes(item) <= 524_288)
        assertTrue(annotationRowUtf8Bytes(annotation) <= 524_288)
    }
}
