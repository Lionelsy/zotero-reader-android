package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.domain.BilingualPdfDetector
import io.github.lionelsy.zoteroreader.domain.translation.PaperTranslationSelection
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.domain.translation.TranslationPdfSelector
import io.github.lionelsy.zoteroreader.domain.translation.TranslationSelectionPolicy
import io.github.lionelsy.zoteroreader.domain.translation.TranslationSkipReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationPdfSelectorTest {

    private fun item(
        key: String = "ITEM1",
        deleted: Boolean = false,
        trashed: Boolean = false
    ) = ItemEntity(
        key = key,
        itemType = "journalArticle",
        title = "Paper",
        deleted = deleted,
        isTrashed = trashed
    )

    private fun att(
        key: String,
        filename: String,
        parent: String = "ITEM1",
        tags: String = "[]",
        deleted: Boolean = false,
        contentType: String = "application/pdf"
    ) = AttachmentEntity(
        key = key,
        parentItemKey = parent,
        filename = filename,
        contentType = contentType,
        tagsJson = tags,
        isDeleted = deleted
    )

    private fun selected(
        attachments: List<AttachmentEntity>,
        manualPair: BilingualPairEntity? = null,
        policy: TranslationSelectionPolicy = TranslationSelectionPolicy()
    ) = TranslationPdfSelector.select(item(), attachments, manualPair, policy)
        as PaperTranslationSelection.Selected

    @Test
    fun manualPairIsAuthoritativeAndUsesOnlyLivePdfsOfTheSameItem() {
        val original = att("ORIG", "Paper.pdf")
        val chosen = att("CHOSEN", "Paper.pdf")
        val otherTranslation = att("MONO", "Paper_zh-CN_mono.pdf")
        val pair = BilingualPairEntity("ITEM1", "ORIG", "CHOSEN")

        val result = selected(
            listOf(original, chosen, otherTranslation),
            manualPair = pair,
            policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.BOTH)
        )
        assertEquals(listOf("CHOSEN"), result.targets.map { it.key })
        assertEquals(TranslationEvidence.MANUAL_PAIR, result.evidence)
        assertEquals(TranslationFormat.UNSPECIFIED, result.formats.single())
    }

    @Test
    fun manualPairMayPointToASupplementOrAFileWithoutMarkers() {
        val original = att("ORIG", "Paper.pdf")
        val supplement = att("SUPP", "Paper_supplementary_material.pdf")
        val pair = BilingualPairEntity("ITEM1", "ORIG", "SUPP")
        val result = selected(listOf(original, supplement), manualPair = pair)
        assertEquals(listOf("SUPP"), result.targets.map { it.key })
        assertEquals(TranslationEvidence.MANUAL_PAIR, result.evidence)
    }

    @Test
    fun invalidManualPairsFallBackToAutomaticEvidenceWithoutGuesswork() {
        val original = att("ORIG", "Paper.pdf")
        val mono = att("MONO", "Paper_zh-CN_mono.pdf")
        val deletedSide = att("GONE", "Paper.pdf", deleted = true)
        val otherItem = att("OTHER", "Paper.pdf", parent = "ITEM2")

        val cases = listOf(
            BilingualPairEntity("ITEM1", "ORIG", "MONO2"),
            BilingualPairEntity("ITEM1", "ORIG", "GONE"),
            BilingualPairEntity("ITEM1", "ORIG", "OTHER"),
            BilingualPairEntity("ITEM1", "ORIG", "ORIG"),
            BilingualPairEntity("ITEM1", null, "MONO"),
            BilingualPairEntity("ITEM1", "ORIG", null),
            BilingualPairEntity("ITEM2", "ORIG", "MONO"),
            BilingualPairEntity(" ", "ORIG", "MONO")
        )
        cases.forEach { pair ->
            val result = selected(listOf(original, mono, deletedSide, otherItem), manualPair = pair)
            assertEquals("invalid pair must fall back to marker layer: $pair", listOf("MONO"), result.targets.map { it.key })
            assertEquals(TranslationEvidence.FILENAME_MARKER, result.evidence)
        }
    }

    @Test
    fun staleOrTrashedItemRejectsEvenALiveManualPair() {
        val original = att("ORIG", "Paper.pdf")
        val translated = att("TR", "Paper.pdf")
        val pair = BilingualPairEntity("ITEM1", "ORIG", "TR")
        val deleted = TranslationPdfSelector.select(
            item(deleted = true),
            listOf(original, translated),
            pair
        )
        val trashed = TranslationPdfSelector.select(
            item(trashed = true),
            listOf(original, translated),
            pair
        )
        assertEquals(
            PaperTranslationSelection.Skipped("ITEM1", TranslationSkipReason.STALE_ITEM),
            deleted
        )
        assertEquals(
            PaperTranslationSelection.Skipped("ITEM1", TranslationSkipReason.STALE_ITEM),
            trashed
        )
    }

    @Test
    fun tagsJsonIsParsedAsExactTrimmedStringsAndNeverSubstringMatched() {
        assertEquals(listOf("a", "BabelDOC_translated"), TranslationPdfSelector.parseTagsJson("""[" a ", "BabelDOC_translated", 3, null]"""))
        assertTrue(TranslationPdfSelector.hasBabelDocTag("""[" x ", "babeldoc_translated", "y"]"""))
        assertFalse(TranslationPdfSelector.hasBabelDocTag("""["BabelDOC_translated_copy"]"""))
        assertFalse(TranslationPdfSelector.hasBabelDocTag("""["not_BabelDOC_translated"]"""))
        assertFalse(TranslationPdfSelector.hasBabelDocTag("""{"tag":"BabelDOC_translated"}"""))
        assertFalse(TranslationPdfSelector.hasBabelDocTag("["))
        assertFalse(TranslationPdfSelector.hasBabelDocTag(null))
        assertFalse(TranslationPdfSelector.hasBabelDocTag(""))

        val tagged = att("T", "Paper.pdf", tags = """["BabelDOC_translated"]""")
        val fakeSubstring = att("F", "Paper_zh-CN_mono.pdf", tags = """["xBabelDOC_translatedx"]""")
        val result = selected(listOf(fakeSubstring, tagged))
        assertEquals(TranslationEvidence.BABELDOC_TAG, result.evidence)
        assertEquals(TranslationFormat.UNSPECIFIED, result.formats.single())
    }

    @Test
    fun tagLayerWinsOverMarkerLayerAndTagFormatComesFromFilename() {
        val tagDual = att("TAG", "Paper_zh-CN_dual.pdf", tags = """["BabelDOC_translated"]""")
        val markerMono = att("MARK", "Paper_zh-CN_mono.pdf")
        val result = selected(
            listOf(tagDual, markerMono),
            policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.MONO_FIRST)
        )
        assertEquals(listOf("TAG"), result.targets.map { it.key })
        assertEquals(TranslationEvidence.BABELDOC_TAG, result.evidence)
        assertEquals(TranslationFormat.DUAL, result.formats.single())

        val tagMono = att("TM", "Paper_mono.pdf", tags = """["BabelDOC_translated"]""")
        val dualMarker = att("DM", "Paper_dual.pdf")
        val tagMonoWins = selected(
            listOf(tagMono, dualMarker),
            policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.DUAL_FIRST)
        )
        assertEquals(listOf("TM"), tagMonoWins.targets.map { it.key })
        assertEquals(TranslationFormat.MONO, tagMonoWins.formats.single())
    }

    @Test
    fun chineseFilenameMarkersUseStrictBoundariesAndCaseInsensitivity() {
        val positivesDual = listOf(
            "Paper_zh-CN_dual.pdf",
            "Paper-zh-CN-dual_v2.pdf",
            "Paper_zh-CN_dual (1).pdf",
            "Paper_ZH-CN_DUAL.PDF",
            "Paper_zH-cN_DuAl (2).pdf"
        )
        positivesDual.forEach { name ->
            val result = TranslationPdfSelector.classifyFilename(name)
            assertEquals("expected dual marker in $name", TranslationFormat.DUAL, result.format)
            assertTrue(result.hasDual)
        }
        val positivesMono = listOf(
            "Paper_zh-CN_mono.pdf",
            "Paper_zh-CN_mono_v2.pdf",
            "Paper-zh-CN-mono.PDF",
            "Paper_ZH_CN_MONO_copy.pdf"
        )
        positivesMono.forEach { name ->
            val result = TranslationPdfSelector.classifyFilename(name)
            assertEquals("expected mono marker in $name", TranslationFormat.MONO, result.format)
            assertTrue(result.hasMono)
        }
        val negatives = listOf(
            "Paper.pdf",
            "Paper_original.pdf",
            "Paper_zh-CN_duality.pdf",
            "Paper_zh-CN_monolithic.pdf",
            "Paper_zh-CN_mono2.pdf",
            "Paper_zh-CNduality.pdf"
        )
        negatives.forEach { name ->
            assertEquals(
                "must not match translation marker in $name",
                TranslationFormat.UNSPECIFIED,
                TranslationPdfSelector.classifyFilename(name).format
            )
        }
    }

    @Test
    fun shortMarkersRequireEndOrVersionSuffixAndRejectNegationTokens() {
        val positives = mapOf(
            "Paper-dual.pdf" to TranslationFormat.DUAL,
            "Paper_dual_v2.pdf" to TranslationFormat.DUAL,
            "Paper-dual (1).pdf" to TranslationFormat.DUAL,
            "Paper_dual_copy.pdf" to TranslationFormat.DUAL,
            "Paper_dual_副本.pdf" to TranslationFormat.DUAL,
            "Paper-mono.pdf" to TranslationFormat.MONO,
            "Paper-mono_v2.pdf" to TranslationFormat.MONO,
            "Paper_mono_copy.pdf" to TranslationFormat.MONO,
            "Paper_mono (3).pdf" to TranslationFormat.MONO
        )
        positives.forEach { (name, expected) ->
            assertEquals(name, expected, TranslationPdfSelector.classifyFilename(name).format)
        }
        val negatives = listOf(
            "Paper-gradual.pdf",
            "Paper-dual-energy.pdf",
            "Paper-dual-final.pdf",
            "Paper-non-dual.pdf",
            "Paper-not_dual.pdf",
            "Paper-no-dual.pdf",
            "Paper-anti-dual.pdf",
            "Paper-semi-dual.pdf",
            "Paper-pseudo-dual.pdf",
            "Paper-monograph.pdf",
            "Paper-monochrome.pdf",
            "Paper-monoclonal.pdf",
            "Paper-monolingual.pdf",
            "Paper-non-mono.pdf",
            "Paper-mono_v2_final.pdf"
        )
        negatives.forEach { name ->
            assertEquals(
                name,
                TranslationFormat.UNSPECIFIED,
                TranslationPdfSelector.classifyFilename(name).format
            )
        }
    }

    @Test
    fun oneFileWithBothMarkersIsDualAndLosesToNoOtherEvidence() {
        val both = TranslationPdfSelector.classifyFilename("Paper_zh-CN_dual.mono.pdf")
        assertEquals(TranslationFormat.DUAL, both.format)
        assertTrue(both.hasDual)
        assertTrue(both.hasMono)
        assertEquals(TranslationFormat.DUAL, TranslationPdfSelector.classifyFilename("Paper-dual-mono.pdf").format)
        assertEquals(TranslationFormat.DUAL, TranslationPdfSelector.classifyFilename("Paper_zh-CN_mono_dual.pdf").format)
        listOf(
            "Paper-dual-mono_v2.pdf",
            "Paper_dual_mono_copy.pdf",
            "Paper-dual-mono (1).pdf"
        ).forEach { name ->
            assertEquals(
                "a dual+mono sibling with a trailing suffix must stay DUAL: $name",
                TranslationFormat.DUAL,
                TranslationPdfSelector.classifyFilename(name).format
            )
        }
        val tagged = att("T", "Paper_zh-CN_dual_mono.pdf", tags = """["BabelDOC_translated"]""")
        val result = selected(listOf(tagged))
        assertEquals(TranslationFormat.DUAL, result.formats.single())
        assertEquals(TranslationEvidence.BABELDOC_TAG, result.evidence)
    }

    @Test
    fun strictFilenameBoundaryIsADocumentedDivergenceFromTheLegacyDetector() {
        assertTrue(BilingualPdfDetector.isBilingualDual("Paper_zh-CN_duality.pdf", emptyList()))
        assertEquals(
            TranslationFormat.UNSPECIFIED,
            TranslationPdfSelector.classifyFilename("Paper_zh-CN_duality.pdf").format
        )
        assertTrue(BilingualPdfDetector.isBilingualDual("Paper_zh-CN_dual.mono.pdf", emptyList()))
        assertEquals(TranslationFormat.DUAL, TranslationPdfSelector.classifyFilename("Paper_zh-CN_dual.mono.pdf").format)
        assertEquals(
            TranslationFormat.DUAL,
            TranslationPdfSelector.classifyFilename("Paper_zh-CN_dual.pdf").format
        )
        assertFalse(TranslationPdfSelector.classifyFilename("Paper_zh-CN_duality.pdf").hasDual)
    }

    @Test
    fun supplementsAreExcludedFromAutomaticSelectionIncludingTagHits() {
        val supplementMarker = att("S1", "Paper_zh-CN_dual_supplementary_material.pdf")
        val supplementTag = att("S2", "Paper_supplementary.pdf", tags = """["BabelDOC_translated"]""")
        val original = att("O", "Paper.pdf")
        val onlySupplements = TranslationPdfSelector.select(
            item(),
            listOf(supplementMarker, supplementTag)
        )
        assertEquals(
            PaperTranslationSelection.Skipped("ITEM1", TranslationSkipReason.SUPPLEMENT_ONLY),
            onlySupplements
        )
        val onlyOriginal = TranslationPdfSelector.select(item(), listOf(original))
        assertEquals(
            PaperTranslationSelection.Skipped("ITEM1", TranslationSkipReason.NO_TRANSLATION),
            onlyOriginal
        )

        val realMono = att("M", "Paper_zh-CN_mono.pdf")
        val mixed = selected(listOf(original, supplementMarker, supplementTag, realMono))
        assertEquals(listOf("M"), mixed.targets.map { it.key })
    }

    @Test
    fun allPdfsScopeSelectsEveryLivePdfOfTheItemIncludingSupplements() {
        val original = att("O", "Paper.pdf")
        val dual = att("D", "Paper_zh-CN_dual.pdf")
        val supplement = att("S", "Paper_supplementary.pdf")
        val deleted = att("X", "Paper_old.pdf", deleted = true)
        val other = att("OTHER", "Other.pdf", parent = "ITEM2")
        val nonPdf = att("TXT", "Paper.txt", contentType = "text/plain")
        val result = selected(
            listOf(original, dual, supplement, deleted, other, nonPdf),
            policy = TranslationSelectionPolicy(scope = TranslationDownloadScope.ALL_PDFS)
        )
        assertEquals(listOf("O", "D", "S"), result.targets.map { it.key })
        assertEquals(null, result.evidence)
    }

    @Test
    fun missingPdfsReturnNoPdfOrSupplementOnly() {
        val noPdf = TranslationPdfSelector.select(item(), listOf(att("T", "Paper.txt", contentType = "text/plain")))
        assertEquals(PaperTranslationSelection.NoPdf("ITEM1"), noPdf)
        val noAttachments = TranslationPdfSelector.select(item(), emptyList())
        assertEquals(PaperTranslationSelection.NoPdf("ITEM1"), noAttachments)
        val supplementOnly = TranslationPdfSelector.select(
            item(),
            listOf(att("S", "Paper_supplementary_material.pdf"))
        )
        assertEquals(
            PaperTranslationSelection.Skipped("ITEM1", TranslationSkipReason.SUPPLEMENT_ONLY),
            supplementOnly
        )
    }

    @Test
    fun translationsOnlySkipsUntranslatedPapers() {
        val result = TranslationPdfSelector.select(item(), listOf(att("O", "Paper.pdf")))
        assertEquals(
            PaperTranslationSelection.Skipped("ITEM1", TranslationSkipReason.NO_TRANSLATION),
            result
        )
    }

    @Test
    fun fallbackScopeSelectsOnlyAnUnambiguousOriginal() {
        val original = att("O", "Paper.pdf")
        val supplement = att("S", "Paper_supplementary_material.pdf")
        val result = selected(
            listOf(supplement, original),
            policy = TranslationSelectionPolicy(scope = TranslationDownloadScope.FALLBACK_TO_ORIGINAL)
        )
        assertEquals(listOf("O"), result.targets.map { it.key })
        assertEquals(null, result.evidence)
        assertEquals(TranslationFormat.UNSPECIFIED, result.formats.single())

        val twoOriginals = TranslationPdfSelector.select(
            item(),
            listOf(original, att("O2", "Paper_second_edition.pdf")),
            policy = TranslationSelectionPolicy(scope = TranslationDownloadScope.FALLBACK_TO_ORIGINAL)
        )
        assertEquals(
            PaperTranslationSelection.Skipped("ITEM1", TranslationSkipReason.AMBIGUOUS_ORIGINAL),
            twoOriginals
        )

        val translated = selected(
            listOf(original, att("D", "Paper_zh-CN_dual.pdf")),
            policy = TranslationSelectionPolicy(scope = TranslationDownloadScope.FALLBACK_TO_ORIGINAL)
        )
        assertEquals("fallback must never download the original when a translation exists", listOf("D"), translated.targets.map { it.key })
    }

    @Test
    fun formatPreferenceChoosesWithinTheSelectedLayer() {
        val mono = att("M", "Paper_zh-CN_mono.pdf")
        val dual = att("D", "Paper_zh-CN_dual.pdf")
        val attachments = listOf(dual, mono)

        val monoFirst = selected(attachments, policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.MONO_FIRST))
        assertEquals(listOf("M"), monoFirst.targets.map { it.key })
        val dualFirst = selected(attachments, policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.DUAL_FIRST))
        assertEquals(listOf("D"), dualFirst.targets.map { it.key })
        val both = selected(attachments, policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.BOTH))
        assertEquals(listOf("M", "D"), both.targets.map { it.key })
        assertEquals(listOf(TranslationFormat.MONO, TranslationFormat.DUAL), both.formats)

        val dualFallback = selected(
            listOf(dual, att("U", "Paper_translated.pdf")),
            policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.MONO_FIRST)
        )
        assertEquals(listOf("D"), dualFallback.targets.map { it.key })
        val unspecifiedOnly = selected(
            listOf(att("U", "Paper_translated.pdf", tags = """["BabelDOC_translated"]""")),
            policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.BOTH)
        )
        assertEquals(listOf("U"), unspecifiedOnly.targets.map { it.key })
        assertEquals(TranslationFormat.UNSPECIFIED, unspecifiedOnly.formats.single())
    }

    @Test
    fun duplicateCandidatesOfTheSameFormatAreAmbiguousInsteadOfGuessed() {
        val mono1 = att("M1", "Paper_zh-CN_mono_v1.pdf")
        val mono2 = att("M2", "Paper_zh-CN_mono_v2.pdf")
        val dual = att("D", "Paper_zh-CN_dual.pdf")
        val list = listOf(dual, mono1, mono2)

        listOf(TranslationFormatPreference.MONO_FIRST, TranslationFormatPreference.BOTH)
            .forEach { preference ->
                val result = TranslationPdfSelector.select(
                    item(),
                    list,
                    policy = TranslationSelectionPolicy(formatPreference = preference)
                )
                assertTrue("preference $preference must not guess among mono copies", result is PaperTranslationSelection.Ambiguous)
                assertEquals(3, (result as PaperTranslationSelection.Ambiguous).candidates.size)
            }
        val dualFirst = selected(
            list,
            policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.DUAL_FIRST)
        )
        assertEquals("a unique preferred dual wins despite duplicate lower-priority mono copies", listOf("D"), dualFirst.targets.map { it.key })

        val twoDual = TranslationPdfSelector.select(
            item(),
            listOf(att("D1", "Paper_dual_v1.pdf"), att("D2", "Paper_dual_v2.pdf")),
            policy = TranslationSelectionPolicy(formatPreference = TranslationFormatPreference.DUAL_FIRST)
        )
        assertTrue(twoDual is PaperTranslationSelection.Ambiguous)

        val twoUnspecifiedTags = TranslationPdfSelector.select(
            item(),
            listOf(
                att("T1", "Paper.pdf", tags = """["BabelDOC_translated"]"""),
                att("T2", "Paper_copy.pdf", tags = """["BabelDOC_translated"]""")
            )
        )
        assertTrue(twoUnspecifiedTags is PaperTranslationSelection.Ambiguous)
    }

    @Test
    fun selectBatchKeepsInputOrderAndPairsByItemKey() {
        val itemA = item("A")
        val itemB = item("B")
        val aOrig = att("AO", "Paper.pdf", parent = "A")
        val aTrans = att("AT", "Paper.pdf", parent = "A")
        val bMono = att("BM", "B_zh-CN_mono.pdf", parent = "B")
        val results = TranslationPdfSelector.selectBatch(
            listOf(itemA to listOf(aOrig, aTrans), itemB to listOf(bMono)),
            manualPairsByItem = mapOf("A" to BilingualPairEntity("A", "AO", "AT"))
        )
        assertEquals(listOf("A", "B"), results.map { it.itemKey })
        assertEquals(listOf("AT"), (results[0] as PaperTranslationSelection.Selected).targets.map { it.key })
        assertEquals(listOf("BM"), (results[1] as PaperTranslationSelection.Selected).targets.map { it.key })
    }
}
