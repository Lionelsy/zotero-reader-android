package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import io.github.lionelsy.zoteroreader.domain.BilingualPdfDetector
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoteroJsonParserTest {

    @Test
    fun parseCollections_handlesBooleanFalseAndNestedStringParentCollection() {
        val json = """
            [
              {
                "key": "COLROOT1",
                "version": 12,
                "data": {
                  "key": "COLROOT1",
                  "version": 12,
                  "name": "LLM Systems",
                  "parentCollection": false
                }
              },
              {
                "key": "COLSUB01",
                "version": 15,
                "data": {
                  "key": "COLSUB01",
                  "version": 15,
                  "name": "Speculative Decoding",
                  "parentCollection": "COLROOT1"
                }
              },
              {
                "key": "COLSUB02",
                "version": 18,
                "data": {
                  "key": "COLSUB02",
                  "version": 18,
                  "name": "KV Cache Compression",
                  "parentCollection": "COLSUB01"
                }
              },
              {
                "key": "COLROOT2",
                "version": 19,
                "data": {
                  "key": "COLROOT2",
                  "version": 19,
                  "name": "Inbox",
                  "parentCollection": ""
                }
              }
            ]
        """.trimIndent()

        val page = ZoteroJsonParser.parseCollectionsPage(json)
        assertEquals(4, page.rawCount)
        assertEquals(19L, page.maxVersion)
        assertEquals(4, page.collections.size)

        val byKey = page.collections.associateBy { it.key }
        assertNull(byKey.getValue("COLROOT1").parentKey)
        assertEquals("LLM Systems", byKey.getValue("COLROOT1").name)
        assertEquals("COLROOT1", byKey.getValue("COLSUB01").parentKey)
        assertEquals("COLSUB01", byKey.getValue("COLSUB02").parentKey)
        assertNull(byKey.getValue("COLROOT2").parentKey)
    }

    @Test
    fun parseItemsBatch_parsesPreprintArxivWithAuthorsTagsAndCitationKey() {
        val json = """
            [
              {
                "key": "PREPR001",
                "version": 42,
                "meta": {
                  "creatorSummary": "Shin et al.",
                  "parsedDate": "2025-02-18"
                },
                "data": {
                  "key": "PREPR001",
                  "version": 42,
                  "itemType": "preprint",
                  "title": "Adaptive Speculative Decoding for Long-Context LLMs",
                  "creators": [
                    {"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"},
                    {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"},
                    {"creatorType": "author", "firstName": "Jaehoon", "lastName": "Lee"}
                  ],
                  "abstractNote": "We introduce adaptive draft-length scheduling for speculative decoding.",
                  "repository": "arXiv",
                  "archiveID": "arXiv:2502.12345",
                  "date": "2025-02-18",
                  "DOI": "10.48550/arXiv.2502.12345",
                  "url": "https://arxiv.org/abs/2502.12345",
                  "extra": "arXiv:2502.12345 [cs.CL]\nCitation Key: shin2025adaptive",
                  "collections": ["COLROOT1", "COLSUB01"],
                  "tags": [
                    {"tag": "Speculative Decoding"},
                    {"tag": "To-Read", "type": 0},
                    {"tag": "Computer Science - Computation and Language", "type": 1},
                    {"tag": "Speculative Decoding", "type": 1}
                  ],
                  "dateAdded": "2025-02-19T08:00:00Z",
                  "dateModified": "2025-02-20T09:30:00Z"
                }
              }
            ]
        """.trimIndent()

        val batch = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(1, batch.items.size)
        assertEquals(42L, batch.maxVersion)

        val item = batch.items.single()
        assertEquals("PREPR001", item.key)
        assertEquals("preprint", item.itemType)
        assertEquals("Adaptive Speculative Decoding for Long-Context LLMs", item.title)
        assertEquals("Shin et al.", item.creatorsSummary)
        assertTrue(item.creatorsJson.contains("Seungwoo"))
        assertEquals("2025-02-18", item.date)
        assertEquals("2025", item.year)
        assertEquals("arXiv", item.publicationTitle)
        assertEquals("10.48550/arXiv.2502.12345", item.doi)
        assertEquals("https://arxiv.org/abs/2502.12345", item.url)
        assertEquals("shin2025adaptive", item.citationKey)
        assertFalse(item.isTrashed)

        assertEquals(setOf("COLROOT1", "COLSUB01"), batch.collectionRefs.map { it.collectionKey }.toSet())

        val tagsByName = batch.tags.associateBy { it.tag }
        assertEquals(3, tagsByName.size)
        // Duplicate manual + auto tag must preserve manual (isAutomatic = false)
        assertFalse(tagsByName.getValue("Speculative Decoding").isAutomatic)
        assertFalse(tagsByName.getValue("To-Read").isAutomatic)
        assertTrue(tagsByName.getValue("Computer Science - Computation and Language").isAutomatic)
    }

    @Test
    fun parseItemsBatch_venueFallbackChainAndCreatorFormatting() {
        val json = """
            [
              {
                "key": "CONF0001",
                "version": 10,
                "data": {
                  "itemType": "conferencePaper",
                  "title": "FlashAttention-3",
                  "creators": [
                    {"creatorType": "author", "firstName": "Jay", "lastName": "Shah"},
                    {"creatorType": "author", "firstName": "Tri", "lastName": "Dao"}
                  ],
                  "proceedingsTitle": "Advances in Neural Information Processing Systems (NeurIPS)",
                  "date": "December 2024",
                  "citationKey": "shah2024flash3"
                }
              },
              {
                "key": "BOOK0001",
                "version": 11,
                "data": {
                  "itemType": "bookSection",
                  "title": "Attention Mechanisms",
                  "creators": [
                    {"creatorType": "author", "name": "DeepSeek-AI"}
                  ],
                  "bookTitle": "Modern Foundation Models",
                  "date": "2025年3月",
                  "extra": "DOI: 10.1000/test.doi"
                }
              }
            ]
        """.trimIndent()

        val batch = ZoteroJsonParser.parseItemsBatch(json)
        val byKey = batch.items.associateBy { it.key }

        val conf = byKey.getValue("CONF0001")
        assertEquals("Advances in Neural Information Processing Systems (NeurIPS)", conf.publicationTitle)
        assertEquals("Shah and Dao", conf.creatorsSummary)
        assertEquals("2024", conf.year)
        assertEquals("shah2024flash3", conf.citationKey)

        val book = byKey.getValue("BOOK0001")
        assertEquals("Modern Foundation Models", book.publicationTitle)
        assertEquals("DeepSeek-AI", book.creatorsSummary)
        assertEquals("2025", book.year)
        assertEquals("10.1000/test.doi", book.doi)
    }

    @Test
    fun parseItemsBatch_detectsBilingualDualPdfByTagAndFilename() {
        val json = """
            [
              {
                "key": "ATTDUAL1",
                "version": 50,
                "data": {
                  "key": "ATTDUAL1",
                  "itemType": "attachment",
                  "parentItem": "PREPR001",
                  "linkMode": "imported_file",
                  "title": "双语对照 PDF",
                  "filename": "Shin_2025_translated.pdf",
                  "contentType": "application/pdf",
                  "md5": "abc123def456",
                  "mtime": 1740000000000,
                  "tags": [{"tag": "BabelDOC_translated"}]
                }
              },
              {
                "key": "ATTDUAL2",
                "version": 51,
                "data": {
                  "key": "ATTDUAL2",
                  "itemType": "attachment",
                  "parentItem": "PREPR001",
                  "linkMode": "imported_file",
                  "title": "Dual Filename Only",
                  "filename": "Shin_2025_zh-CN_dual.pdf",
                  "contentType": "application/pdf",
                  "tags": []
                }
              },
              {
                "key": "ATTORIG1",
                "version": 52,
                "data": {
                  "key": "ATTORIG1",
                  "itemType": "attachment",
                  "parentItem": "PREPR001",
                  "linkMode": "imported_url",
                  "title": "Full Text PDF",
                  "filename": "Shin_2025_original.pdf",
                  "contentType": "application/pdf",
                  "md5": "999888777",
                  "mtime": 1739999000000,
                  "tags": [{"tag": "arXiv"}]
                }
              }
            ]
        """.trimIndent()

        val batch = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(3, batch.attachments.size)
        val byKey = batch.attachments.associateBy { it.key }

        val dualByTag = byKey.getValue("ATTDUAL1")
        assertTrue(dualByTag.isBilingualDual)
        assertEquals("PREPR001", dualByTag.parentItemKey)
        assertEquals("Shin_2025_translated.pdf", dualByTag.filename)
        assertEquals("application/pdf", dualByTag.contentType)
        assertEquals("imported_file", dualByTag.linkMode)
        assertEquals("abc123def456", dualByTag.md5)
        assertEquals(1740000000000L, dualByTag.mtime)
        assertTrue(dualByTag.tagsJson.contains("BabelDOC_translated"))

        val dualByName = byKey.getValue("ATTDUAL2")
        assertTrue(dualByName.isBilingualDual)

        val orig = byKey.getValue("ATTORIG1")
        assertFalse(orig.isBilingualDual)
        assertTrue(orig.isPdf())
    }

    @Test
    fun parseItemsBatch_bilingualFlagMatchesSharedDetectorForUntaggedFilenames() {
        val filenames = listOf(
            "Paper_zh-CN_dual.pdf",
            "Paper_zh-CN_dual (1).pdf",
            "Paper_zh-CN_dual_v2.pdf",
            "Paper_zh-CN_dual.mono.pdf",
            "Paper_ZH-CN_DUAL.PDF",
            "Paper.pdf",
            "Paper_original.pdf"
        )
        val json = filenames.mapIndexed { index, filename ->
            """
              {
                "key": "ATTB${index + 1}",
                "version": ${100 + index},
                "data": {
                  "key": "ATTB${index + 1}",
                  "itemType": "attachment",
                  "parentItem": "PREPR001",
                  "linkMode": "imported_file",
                  "title": "$filename",
                  "filename": "$filename",
                  "contentType": "application/pdf",
                  "tags": []
                }
              }
            """.trimIndent()
        }.joinToString(",\n").let { "[\n$it\n]" }

        val batch = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(filenames.size, batch.attachments.size)
        val byFilename = batch.attachments.associateBy { it.filename }

        for (filename in filenames) {
            val attachment = byFilename.getValue(filename)
            assertTrue(
                "Parser flag must match the shared detector for $filename",
                attachment.isBilingualDual ==
                    BilingualPdfDetector.isBilingualDual(filename, emptyList())
            )
        }
        assertTrue(byFilename.getValue("Paper_zh-CN_dual (1).pdf").isBilingualDual)
        assertTrue(byFilename.getValue("Paper_zh-CN_dual_v2.pdf").isBilingualDual)
        assertFalse(byFilename.getValue("Paper.pdf").isBilingualDual)
    }

    @Test
    fun parseItemsBatch_preservesImageAttachmentMetadataAndNoteAttachmentKeyReferences() {
        val noteHtml = """
            <p>Diagram</p>
            <img data-attachment-key="IMGKEY01" alt="diagram" width="640" height="480">
        """.trimIndent()
        val json = """
            [
              {
                "key": "IMGKEY01",
                "version": 70,
                "data": {
                  "key": "IMGKEY01",
                  "itemType": "attachment",
                  "parentItem": "ITEM0001",
                  "linkMode": "imported_url",
                  "title": "diagram",
                  "filename": "diagram.png",
                  "contentType": "image/png",
                  "md5": "0123456789abcdef0123456789abcdef",
                  "mtime": 1740000000000,
                  "tags": []
                }
              },
              {
                "key": "IMGKEY02",
                "version": 71,
                "data": {
                  "key": "IMGKEY02",
                  "itemType": "attachment",
                  "parentItem": "ITEM0001",
                  "linkMode": "imported_file",
                  "title": "deleted diagram",
                  "filename": "deleted.png",
                  "contentType": "image/png",
                  "deleted": 1,
                  "tags": []
                }
              },
              {
                "key": "IMGNOTE1",
                "version": 72,
                "data": {
                  "key": "IMGNOTE1",
                  "itemType": "note",
                  "parentItem": "ITEM0001",
                  "note": ${ZoteroJsonParser.json.encodeToString(String.serializer(), noteHtml)}
                }
              }
            ]
        """.trimIndent()

        val batch = ZoteroJsonParser.parseItemsBatch(json)
        val attachments = batch.attachments.associateBy { it.key }

        val image = attachments.getValue("IMGKEY01")
        assertEquals("ITEM0001", image.parentItemKey)
        assertEquals("diagram.png", image.filename)
        assertEquals("image/png", image.contentType)
        assertEquals("imported_url", image.linkMode)
        assertEquals("0123456789abcdef0123456789abcdef", image.md5)
        assertEquals(1740000000000L, image.mtime)
        assertFalse(image.isPdf())
        assertFalse(image.isDeleted)

        val deletedImage = attachments.getValue("IMGKEY02")
        assertEquals("image/png", deletedImage.contentType)
        assertTrue(deletedImage.isDeleted)

        val note = batch.notes.single { it.key == "IMGNOTE1" }
        assertTrue(note.htmlContent.contains("data-attachment-key=\"IMGKEY01\""))
        assertTrue(note.htmlContent.contains("<img"))

        val payload = "A".repeat(80)
        val stripped = ZoteroJsonParser.stripInlineBase64DataUris(
            "<img data-attachment-key=\"IMGKEY01\" src=\"data:image/png;base64,$payload\">"
        )
        assertTrue("stripping inline base64 must keep data-attachment-key",
            stripped.contains("data-attachment-key=\"IMGKEY01\""))
        assertFalse("base64 payload must be removed", stripped.contains(payload))
    }

    @Test
    fun parseItemsBatch_parsesClaudeHtmlNoteAndStandaloneNote() {
        val claudeHtml = """
            <div data-schema-version="9">
              <p><br></p>
              <script>alert('ignore')</script>
              <h1>Claude 论文精读：Adaptive Speculative Decoding</h1>
              <p><strong>核心亮点：</strong>动态调整草稿长度，加速比 &ge; 2.4&times;。</p>
              <ul>
                <li>接收率公式：&alpha; = min(1, p / q) &amp; 复杂度 O(d &lt; N)</li>
                <li>转义保护示例：&amp;lt;tag&amp;gt; 不会二次解码 &#x2728;</li>
              </ul>
            </div>
        """.trimIndent()

        val json = """
            [
              {
                "key": "NOTE0001",
                "version": 60,
                "data": {
                  "key": "NOTE0001",
                  "itemType": "note",
                  "parentItem": "PREPR001",
                  "note": ${ZoteroJsonParser.json.encodeToString(String.serializer(), claudeHtml)},
                  "dateAdded": "2025-02-21T10:00:00Z",
                  "dateModified": "2025-02-21T11:00:00Z"
                }
              },
              {
                "key": "NOTE0002",
                "version": 61,
                "data": {
                  "key": "NOTE0002",
                  "itemType": "note",
                  "note": "<p>每周阅读清单</p><p>1. FlashAttention-3</p>",
                  "dateAdded": "2025-02-22T09:00:00Z",
                  "dateModified": "2025-02-22T09:05:00Z"
                }
              }
            ]
        """.trimIndent()

        val batch = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(2, batch.notes.size)
        val byKey = batch.notes.associateBy { it.key }

        val childNote = byKey.getValue("NOTE0001")
        assertEquals("PREPR001", childNote.parentItemKey)
        assertEquals("Claude 论文精读：Adaptive Speculative Decoding", childNote.title)
        assertEquals(claudeHtml, childNote.htmlContent)
        assertFalse(childNote.plainText.contains("<h1>"))
        assertFalse(childNote.plainText.contains("alert"))
        assertTrue(childNote.plainText.contains("加速比 ≥ 2.4×"))
        assertTrue(childNote.plainText.contains("α = min(1, p / q) & 复杂度 O(d < N)"))
        assertTrue(childNote.plainText.contains("&lt;tag&gt;"))
        assertTrue(childNote.plainText.contains("✨"))

        val standalone = byKey.getValue("NOTE0002")
        assertNull(standalone.parentItemKey)
        assertEquals("每周阅读清单", standalone.title)
        assertEquals("每周阅读清单\n1. FlashAttention-3", standalone.plainText)
    }

    @Test
    fun parseItemsBatch_parsesPdfAnnotations() {
        val json = """
            [
              {
                "key": "ANN00001",
                "version": 70,
                "data": {
                  "key": "ANN00001",
                  "itemType": "annotation",
                  "parentItem": "ATTORIG1",
                  "annotationType": "highlight",
                  "annotationText": "Our dynamic scheduler achieves 2.4x speedup without quality loss.",
                  "annotationComment": "关键实验结论，可写入综述",
                  "annotationColor": "#ffd400",
                  "annotationPageLabel": "5",
                  "annotationSortIndex": "00004|000312|00105",
                  "dateModified": "2025-02-23T14:20:00Z"
                }
              }
            ]
        """.trimIndent()

        val batch = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(1, batch.annotations.size)
        val ann = batch.annotations.single()
        assertEquals("ANN00001", ann.key)
        assertEquals("ATTORIG1", ann.parentAttachmentKey)
        assertEquals("highlight", ann.type)
        assertEquals("Our dynamic scheduler achieves 2.4x speedup without quality loss.", ann.text)
        assertEquals("关键实验结论，可写入综述", ann.comment)
        assertEquals("#ffd400", ann.color)
        assertEquals("5", ann.pageLabel)
        assertEquals("00004|000312|00105", ann.sortIndex)
        assertFalse(ann.isDeleted)
    }

    @Test
    fun parseKeyInfo_checksReadOnlyAndWritePermissions() {
        val readOnlyJson = """
            {
              "key": "ro_secret_key_1234",
              "userID": 9876543,
              "username": "test-user",
              "access": {
                "user": {
                  "library": true,
                  "notes": true,
                  "write": false
                },
                "groups": {
                  "all": {
                    "library": true,
                    "write": false
                  }
                }
              }
            }
        """.trimIndent()

        val readOnly = ZoteroJsonParser.parseKeyInfo(readOnlyJson)
        assertEquals("9876543", readOnly.userId)
        assertEquals("test-user", readOnly.username)
        assertTrue(readOnly.canReadLibrary)
        assertTrue(readOnly.canReadNotes)
        assertFalse(readOnly.hasWriteAccess)
        assertTrue(readOnly.readOnlyVerified)

        val writableJson = """
            {
              "key": "rw_secret_key_5678",
              "userID": "9876543",
              "displayName": "Test User",
              "access": {
                "user": {
                  "library": true,
                  "write": true
                }
              }
            }
        """.trimIndent()

        val writable = ZoteroJsonParser.parseKeyInfo(writableJson)
        assertEquals("9876543", writable.userId)
        assertEquals("Test User", writable.username)
        assertTrue(writable.canReadLibrary)
        assertTrue(writable.hasWriteAccess)
        assertFalse(writable.readOnlyVerified)

        // Zotero PHP backend may return `"groups": []` when key has no group grants
        val emptyGroupsArrayJson = """
            {
              "key": "ro_no_groups_key",
              "userID": 9876543,
              "username": "test-user",
              "access": {
                "user": {
                  "library": true
                },
                "groups": []
              }
            }
        """.trimIndent()
        val roNoGroups = ZoteroJsonParser.parseKeyInfo(emptyGroupsArrayJson)
        assertTrue(roNoGroups.canReadLibrary)
        assertTrue(roNoGroups.canReadNotes)
        assertFalse(roNoGroups.hasWriteAccess)
        assertTrue(roNoGroups.readOnlyVerified)
    }

    @Test
    fun parseVersionsAndDeleted_tolerateEmptyPhpArrayAndMalformedItems() {
        assertTrue(ZoteroJsonParser.parseItemVersions("[]").isEmpty())
        assertTrue(ZoteroJsonParser.parseItemVersions("{}").isEmpty())
        assertEquals(
            mapOf("ITEM1" to 10L, "ITEM2" to 25L),
            ZoteroJsonParser.parseItemVersions("""{"ITEM1": 10, "ITEM2": 25}""")
        )

        val emptyDeleted = ZoteroJsonParser.parseDeleted("[]")
        assertTrue(emptyDeleted.collections.isEmpty())
        assertTrue(emptyDeleted.items.isEmpty())

        val mixedBatch = ZoteroJsonParser.parseItemsBatch(
            """
            [
              {"broken": true},
              {
                "key": "VALID001",
                "version": 3,
                "data": {
                  "itemType": "journalArticle",
                  "title": "Resilient Parsing",
                  "publicationTitle": "JMLR"
                }
              }
            ]
            """.trimIndent()
        )
        assertEquals(1, mixedBatch.items.size)
        assertEquals("VALID001", mixedBatch.items.single().key)
        // The unidentifiable record is reported, never silently dropped: the sync engine
        // holds its checkpoint below this batch and quarantines it after repeated failures.
        assertEquals(1, mixedBatch.unidentifiedParseFailureCount)

        val missingDataBatch = ZoteroJsonParser.parseItemsBatch(
            """
            [
              {"key": "BROKEN01", "version": 7},
              {
                "key": "VALID002",
                "version": 8,
                "data": {
                  "itemType": "journalArticle",
                  "title": "Still Parsed"
                }
              }
            ]
            """.trimIndent()
        )
        assertEquals(1, missingDataBatch.items.size)
        assertEquals("VALID002", missingDataBatch.items.single().key)
        assertEquals(listOf("BROKEN01"), missingDataBatch.failedParseKeys)
        assertEquals(7L, missingDataBatch.failedParseVersions.getValue("BROKEN01"))
        assertEquals(0, missingDataBatch.unidentifiedParseFailureCount)
    }

    @Test
    fun parseKeyInfo_rejectsNonNumericAndOverlongUserId() {
        val invalidUserIds = listOf("\"abc\"", "\"../12345\"", "\"1234567890123\"", "\"\"", "null")
        for (rawUid in invalidUserIds) {
            val payload = """
                {
                  "key": "secret_key",
                  "userID": $rawUid,
                  "username": "tester",
                  "access": {"user": {"library": true, "write": false}}
                }
            """.trimIndent()
            try {
                ZoteroJsonParser.parseKeyInfo(payload)
                org.junit.Assert.fail("Expected invalid userID $rawUid to throw")
            } catch (expected: IllegalArgumentException) {
                assertEquals(ZoteroJsonParser.INVALID_USER_ID_ERROR, expected.message)
            }
        }
    }

    @Test
    fun parseItemsBatch_toleratesPhpEmptyArrayMetaAndMalformedSiblings() {
        val json = """
            [
              {
                "key": "PHPMETA1",
                "version": 80,
                "meta": [],
                "data": {
                  "key": "PHPMETA1",
                  "version": 80,
                  "itemType": "journalArticle",
                  "title": "World Models Survey",
                  "tags": [{"tag": "#世界模型"}, {"tag": "Robotics", "type": 1}],
                  "collections": ["COL1", "COL1"]
                }
              },
              {
                "key": "PHPNOTE1",
                "version": 81,
                "meta": [],
                "data": {
                  "key": "PHPNOTE1",
                  "version": 81,
                  "itemType": "note",
                  "parentItem": "PHPMETA1",
                  "note": "<p>Note with empty PHP meta array</p>"
                }
              },
              {
                "key": "BADVER01",
                "version": -5,
                "meta": false,
                "data": {
                  "itemType": "preprint",
                  "title": "Negative Version Clamped",
                  "creators": "not-an-array"
                }
              }
            ]
        """.trimIndent()

        val batch = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(2, batch.items.size)
        assertEquals(1, batch.notes.size)
        assertEquals(1, batch.collectionRefs.size) // deduplicated COL1
        val paper = batch.items.first { it.key == "PHPMETA1" }
        assertEquals("World Models Survey", paper.title)
        assertEquals(0L, batch.items.first { it.key == "BADVER01" }.version)
        assertEquals("Note with empty PHP meta array", batch.notes.single().title)
    }

    @Test
    fun parseCollections_breaksSelfReferencingParentLoop() {
        val json = """
            [
              {
                "key": "SELF0001",
                "version": 10,
                "data": {
                  "key": "SELF0001",
                  "version": 10,
                  "name": "Corrupt Self Loop",
                  "parentCollection": "SELF0001"
                }
              }
            ]
        """.trimIndent()

        val cols = ZoteroJsonParser.parseCollections(json)
        assertEquals(1, cols.size)
        assertNull(cols.single().parentKey)
    }

    @Test
    fun parseNote_stripsOversizedInlineBase64AndBoundsPlainTextFast() {
        val threeMbBase64 = "A".repeat(3_000_000)
        val rawHtml = """
            <div>
              <h1>#世界模型 精读笔记</h1>
              <p>核心结论：世界模型预测未来潜变量状态。</p>
              <img src="data:image/png;base64,$threeMbBase64" alt="diagram" />
              <p>尾部总结段落保留。</p>
            </div>
        """.trimIndent()

        val json = """
            [
              {
                "key": "BIGNOTE1",
                "version": 99,
                "meta": [],
                "data": {
                  "key": "BIGNOTE1",
                  "version": 99,
                  "itemType": "note",
                  "parentItem": "ITEM0001",
                  "note": ${ZoteroJsonParser.json.encodeToString(String.serializer(), rawHtml)}
                }
              }
            ]
        """.trimIndent()

        val startMs = System.currentTimeMillis()
        val batch = ZoteroJsonParser.parseItemsBatch(json)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals(1, batch.notes.size)
        val note = batch.notes.single()
        assertEquals("#世界模型 精读笔记", note.title)
        assertTrue(note.plainText.contains("核心结论：世界模型预测未来潜变量状态。"))
        assertTrue(note.plainText.contains("尾部总结段落保留。"))
        assertFalse("plainText must not contain base64 payload", note.plainText.contains("AAAA".repeat(16)))
        assertTrue(note.plainText.length <= ZoteroJsonParser.MAX_NOTE_PLAIN_TEXT_CHARS)
        assertTrue(
            "Stored htmlContent must stay safely below Android 2MB CursorWindow",
            note.htmlContent.length <= ZoteroJsonParser.MAX_STORED_NOTE_HTML_CHARS
        )
        assertTrue(note.htmlContent.toByteArray(Charsets.UTF_8).size <= ZoteroJsonParser.MAX_STORED_NOTE_HTML_UTF8_BYTES)
        assertTrue(note.plainText.toByteArray(Charsets.UTF_8).size <= ZoteroJsonParser.MAX_NOTE_PLAIN_TEXT_UTF8_BYTES)
        assertTrue(note.htmlContent.contains(NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER))
        assertEquals(
            """<p data-zoterood-note-notice="oversized-inline-images"></p>""",
            NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER
        )
        assertFalse(
            "the stored row must keep the language-neutral marker, not the old Chinese sentence",
            note.htmlContent.contains("部分超大内嵌图片")
        )
        assertTrue("Expected linear-time parsing (<5000ms), took ${elapsedMs}ms", elapsedMs < 5_000L)
    }

    @Test
    fun parseNote_scansInlineBase64OncePerNoteInsteadOfOncePerDerivedField() {
        val threeMbBase64 = "A".repeat(3_000_000)
        val oversizedHtml = """
            <div>
              <h1>单遍剥离</h1>
              <p>正文段落保留。</p>
              <img src="data:image/png;base64,$threeMbBase64" alt="diagram" />
            </div>
        """.trimIndent()
        val smallHtml = """<p>短笔记 <img src="data:image/png;base64,${"B".repeat(200)}" /></p>"""

        fun noteJson(key: String, html: String): String = """
            [
              {
                "key": "$key",
                "version": 5,
                "meta": [],
                "data": {
                  "key": "$key",
                  "version": 5,
                  "itemType": "note",
                  "parentItem": "ITEM0001",
                  "note": ${ZoteroJsonParser.json.encodeToString(String.serializer(), html)}
                }
              }
            ]
        """.trimIndent()

        // Oversized note: the stripped HTML feeds both plainText and the stored HTML.
        var oversizedStripCalls = 0
        val oversized = ZoteroJsonParser.parseItemsBatch(noteJson("BIGONCE1", oversizedHtml)) { html ->
            oversizedStripCalls++
            ZoteroJsonParser.stripInlineBase64DataUris(html)
        }.notes.single()
        assertEquals(
            "an oversized note must be scanned once, not once for plainText and again for stored HTML",
            1,
            oversizedStripCalls
        )
        assertEquals("单遍剥离", oversized.title)
        assertTrue(oversized.plainText.contains("正文段落保留。"))
        assertFalse(oversized.plainText.contains("AAAA".repeat(16)))
        assertTrue(oversized.htmlContent.contains(NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER))
        assertFalse(oversized.htmlContent.contains("AAAA".repeat(16)))

        // Small note: plainText strips once and the stored HTML keeps the raw markup unchanged.
        var smallStripCalls = 0
        val small = ZoteroJsonParser.parseItemsBatch(noteJson("SMALLONCE", smallHtml)) { html ->
            smallStripCalls++
            ZoteroJsonParser.stripInlineBase64DataUris(html)
        }.notes.single()
        assertEquals("a small note is scanned once as well", 1, smallStripCalls)
        assertEquals(smallHtml, small.htmlContent)
        assertFalse(small.plainText.contains("BBBB".repeat(16)))
    }

    @Test
    fun parseNote_boundsChineseCjkNoteByUtf8BytesAndZoteroKeyInfoMasksToString() {
        // 500,000 Chinese chars = ~1.5 MB UTF-8 for HTML alone (plus plainText would exceed 2 MB CursorWindow).
        val hugeCjkBody = "世".repeat(500_000)
        val rawHtml = "<p>中文超大笔记标题</p><p>$hugeCjkBody</p>"
        val json = """
            [
              {
                "key": "CJKNOTE1",
                "version": 100,
                "meta": [],
                "data": {
                  "key": "CJKNOTE1",
                  "version": 100,
                  "itemType": "note",
                  "parentItem": "ITEM0001",
                  "note": ${ZoteroJsonParser.json.encodeToString(String.serializer(), rawHtml)}
                }
              }
            ]
        """.trimIndent()

        val note = ZoteroJsonParser.parseItemsBatch(json).notes.single()
        val htmlUtf8 = note.htmlContent.toByteArray(Charsets.UTF_8).size
        val plainUtf8 = note.plainText.toByteArray(Charsets.UTF_8).size
        assertTrue("HTML UTF-8 bytes must be <= 1MB, got $htmlUtf8", htmlUtf8 <= ZoteroJsonParser.MAX_STORED_NOTE_HTML_UTF8_BYTES)
        assertTrue("PlainText UTF-8 bytes must be <= 200KB, got $plainUtf8", plainUtf8 <= ZoteroJsonParser.MAX_NOTE_PLAIN_TEXT_UTF8_BYTES)
        assertTrue("Combined UTF-8 row payload must stay <= 1.2MB, got ${htmlUtf8 + plainUtf8}", htmlUtf8 + plainUtf8 <= 1_200_000)
        assertFalse("UTF-8 truncation must not produce replacement chars", note.htmlContent.contains('\uFFFD'))
        assertFalse("UTF-8 truncation must not produce replacement chars", note.plainText.contains('\uFFFD'))
        assertTrue(note.htmlContent.contains(NoteStoredNotice.TRUNCATED_END_MARKER))
        assertEquals(
            """<p data-zoterood-note-notice="truncated-end"></p>""",
            NoteStoredNotice.TRUNCATED_END_MARKER
        )
        assertFalse(
            "the stored row must keep the language-neutral marker, not the old Chinese sentence",
            note.htmlContent.contains("笔记内容过大")
        )

        val keyInfo = ZoteroJsonParser.parseKeyInfo(
            """{"key":"PLAIN_SECRET_ZOTERO_KEY_9876","userID":12345,"username":"alice","access":{"user":{"library":true,"write":false}}}"""
        )
        val rendered = keyInfo.toString()
        assertFalse("ZoteroKeyInfo.toString() must mask plaintext key", rendered.contains("PLAIN_SECRET_ZOTERO_KEY_9876"))
        assertTrue(rendered.contains("9876"))
    }
}
