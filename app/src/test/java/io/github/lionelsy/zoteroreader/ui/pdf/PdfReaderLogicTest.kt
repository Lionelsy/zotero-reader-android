package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.domain.translation.isSupplementLikePdfFilename
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM unit tests for the Android-free PDF reader policy extracted into `PdfReaderLogic.kt`:
 * annotation page parsing, Original <-> Bilingual target selection / page transfer, neighbour
 * prefetch planning, bitmap sizing / duplicate-render suppression, error actions and the
 * adaptive top-bar layout.
 *
 * No device, Robolectric or PdfRenderer is involved.
 */
class PdfReaderLogicTest {

    private val strings = ResourceFileAppStrings()

    private fun pdfAttachment(
        key: String,
        filename: String = "$key.pdf",
        contentType: String = "application/pdf",
        bilingual: Boolean = false,
        deleted: Boolean = false,
        parentItemKey: String? = null
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = parentItemKey,
        filename = filename,
        contentType = contentType,
        isBilingualDual = bilingual,
        isDeleted = deleted
    )

    private fun manualPair(
        itemKey: String = "ITEM",
        originalKey: String?,
        translationKey: String?
    ): BilingualPairEntity = BilingualPairEntity(
        itemKey = itemKey,
        originalAttachmentKey = originalKey,
        bilingualAttachmentKey = translationKey
    )

    // ------------------------------------------------------------------
    // Original <-> Bilingual target selection
    // ------------------------------------------------------------------

    @Test
    fun resolvePdfCandidates_filtersDeletedAndNonPdfAndKeepsOneEntryPerKey() {
        val current = pdfAttachment("ACTIVE")
        val bilingual = pdfAttachment("BI", filename = "paper_zh-CN_dual.pdf")
        val deleted = pdfAttachment("DEL", deleted = true)
        val htmlNote = AttachmentEntity(key = "NOTE", filename = "note.html", contentType = "text/html")

        val candidates = resolvePdfCandidates(current, listOf(current, bilingual, deleted, htmlNote))

        assertEquals(listOf("ACTIVE", "BI"), candidates.map { it.key })
    }

    @Test
    fun resolveBilingualTargets_findsBothSidesRegardlessOfWhichOneIsActive() {
        val original = pdfAttachment("ORIG")
        val bilingual = pdfAttachment("BI", filename = "paper_zh-CN_dual.pdf")
        val candidates = resolvePdfCandidates(original, listOf(original, bilingual))

        val fromOriginal = resolveBilingualTargets(original, candidates)
        assertEquals("ORIG", fromOriginal.original?.key)
        assertEquals("BI", fromOriginal.bilingual?.key)
        assertTrue(fromOriginal.canToggle)

        val fromBilingual = resolveBilingualTargets(bilingual, candidates)
        assertEquals("ORIG", fromBilingual.original?.key)
        assertEquals("BI", fromBilingual.bilingual?.key)
        assertTrue(fromBilingual.canToggle)
    }

    @Test
    fun resolveBilingualTargets_singlePdfCannotToggle() {
        val only = pdfAttachment("ONLY")

        val targets = resolveBilingualTargets(only, resolvePdfCandidates(only, emptyList()))

        assertNull("A single PDF has no pair; no side may be guessed", targets.original)
        assertNull(targets.bilingual)
        assertFalse(targets.canToggle)
    }

    @Test
    fun resolveBilingualTargets_detectsFlagAndFilenameMarker() {
        val flagged = pdfAttachment("FLAG", bilingual = true)
        val marker = pdfAttachment("MARK", filename = "b_zh-CN_dual.pdf")
        val plain = pdfAttachment("PLAIN")

        assertTrue(isBilingualPdf(flagged))
        assertTrue(isBilingualPdf(marker))
        assertFalse(isBilingualPdf(plain))
        // The legacy alias used by the viewer must stay in sync with the shared rule.
        assertTrue(isBilingualAttachment(flagged))

        val targets = resolveBilingualTargets(plain, listOf(plain, marker))
        assertEquals("MARK", targets.bilingual?.key)
        assertEquals("PLAIN", targets.original?.key)
        assertTrue(targets.canToggle)
    }

    @Test
    fun isBilingualPdf_detectsDownloadedAndVersionSuffixedDualFilenames() {
        val downloaded = pdfAttachment(
            "DUAL1",
            filename = "Paper_zh-CN_dual (1).pdf",
            bilingual = false
        )
        val versioned = pdfAttachment(
            "DUAL2",
            filename = "Paper_zh-CN_dual_v2.pdf",
            bilingual = false
        )

        assertTrue(
            "A browser-duplicated dual filename is still the bilingual side",
            isBilingualPdf(downloaded)
        )
        assertTrue(
            "A version suffix after the marker must not hide the bilingual side",
            isBilingualPdf(versioned)
        )
    }

    @Test
    fun resolveBilingualTargets_downloadedDualFilenamePairsWithOrdinaryPdf() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf")
        val dual = pdfAttachment(
            "DUAL",
            filename = "Paper_zh-CN_dual (1).pdf",
            bilingual = false
        )
        val candidates = listOf(original, dual)

        val fromOriginal = resolveBilingualTargets(original, candidates)
        assertEquals("ORIG", fromOriginal.original?.key)
        assertEquals("DUAL", fromOriginal.bilingual?.key)
        assertTrue(fromOriginal.canToggle)

        val fromDual = resolveBilingualTargets(dual, candidates)
        assertEquals("ORIG", fromDual.original?.key)
        assertEquals("DUAL", fromDual.bilingual?.key)
        assertTrue(fromDual.canToggle)
    }

    @Test
    fun resolveBilingualPair_downloadedAndVersionedDualFilenamePairsWithOrdinaryPdf() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf")
        val downloaded = pdfAttachment(
            "DUAL1",
            filename = "Paper_zh-CN_dual (1).pdf",
            bilingual = false
        )
        val versioned = pdfAttachment(
            "DUAL2",
            filename = "Paper_zh-CN_dual_v2.pdf",
            bilingual = false
        )

        val downloadedPair = resolveBilingualPair(listOf(original, downloaded))
        assertEquals("ORIG", downloadedPair.original?.key)
        assertEquals("DUAL1", downloadedPair.bilingual?.key)
        assertTrue(downloadedPair.canToggle)

        val versionedPair = resolveBilingualPair(listOf(original, versioned))
        assertEquals("ORIG", versionedPair.original?.key)
        assertEquals("DUAL2", versionedPair.bilingual?.key)
        assertTrue(versionedPair.canToggle)
    }

    @Test
    fun resolveBilingualTargets_currentPlusOneBilingual_isAPair() {
        val current = pdfAttachment("CURRENT", filename = "Paper.pdf")
        val bilingual = pdfAttachment("BI", filename = "x_zh-CN_dual.pdf")

        // Exactly one ordinary (the current attachment) + one bilingual sibling.
        val targets = resolveBilingualTargets(current, listOf(bilingual))

        assertEquals("CURRENT", targets.original?.key)
        assertEquals("BI", targets.bilingual?.key)
        assertTrue(targets.canToggle)
    }

    @Test
    fun resolveBilingualTargets_currentOutsideTheCandidatePairHasNoToggle() {
        val supplement = pdfAttachment("CURRENT", filename = "Paper_补充材料.pdf")
        val original = pdfAttachment("ORIG", filename = "Paper.pdf")
        val bilingual = pdfAttachment("BI", filename = "Paper_zh-CN_dual.pdf")

        // The original and the bilingual copy prove a pair, but the supplement is neither side,
        // so opening the supplement must not offer that pair.
        val targets = resolveBilingualTargets(supplement, listOf(original, bilingual))

        assertNull(targets.original)
        assertNull(targets.bilingual)
        assertFalse(targets.canToggle)
    }

    @Test
    fun resolveBilingualTargets_supplementDoesNotOccupyTheOrdinarySlot() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf")
        val bilingual = pdfAttachment("BI", filename = "Paper_zh-CN_dual.pdf")
        val supplement = pdfAttachment("SUPP", filename = "Paper_补充材料.pdf")
        val candidates = resolvePdfCandidates(original, listOf(original, bilingual, supplement))

        for (current in listOf(original, bilingual)) {
            val targets = resolveBilingualTargets(current, candidates)
            assertTrue(
                "A supplement must not make the folder look like two ordinary PDFs",
                targets.canToggle
            )
            assertEquals("ORIG", targets.original?.key)
            assertEquals("BI", targets.bilingual?.key)
        }

        // The supplement itself is never one of the two sides.
        val fromSupplement = resolveBilingualTargets(supplement, candidates)
        assertFalse(fromSupplement.canToggle)
        assertNull(fromSupplement.original)
        assertNull(fromSupplement.bilingual)
    }

    @Test
    fun resolveBilingualTargets_bilingualPlusTwoOrdinaryPdfs_hasNoPair() {
        val bilingual = pdfAttachment("BI", filename = "Paper_zh-CN_dual.pdf")
        val scans = pdfAttachment("SCAN", filename = "Paper_scan.pdf")
        val prints = pdfAttachment("PRINT", filename = "Paper_print.pdf")
        val candidates = resolvePdfCandidates(bilingual, listOf(bilingual, scans, prints))

        val fromBilingual = resolveBilingualTargets(bilingual, candidates)
        assertFalse(
            "Two ordinary PDFs make it impossible to prove which one is the original",
            fromBilingual.canToggle
        )
        assertNull(fromBilingual.original)

        val fromScan = resolveBilingualTargets(scans, candidates)
        assertFalse("A non-pair current attachment must not get a pair", fromScan.canToggle)
    }

    @Test
    fun resolveBilingualTargets_supplementDoesNotCountAsASecondOrdinaryPdf() {
        val bilingual = pdfAttachment("BI", filename = "Paper_zh-CN_dual.pdf")
        val scans = pdfAttachment("SCAN", filename = "Paper_scan.pdf")
        val supplement = pdfAttachment("SUPP", filename = "Paper_补充材料.pdf")
        val candidates = resolvePdfCandidates(bilingual, listOf(bilingual, scans, supplement))

        val targets = resolveBilingualTargets(bilingual, candidates)

        assertTrue("The only ordinary PDF still proves the pair", targets.canToggle)
        assertEquals("SCAN", targets.original?.key)
        assertEquals("BI", targets.bilingual?.key)
    }

    @Test
    fun resolveBilingualTargets_exactlyOneEach_isTheOnlyPair() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf")
        val bilingual = pdfAttachment("BI", filename = "Paper_zh-CN_dual.pdf")
        val candidates = resolvePdfCandidates(original, listOf(original, bilingual))

        val targets = resolveBilingualTargets(original, candidates)
        assertTrue(targets.canToggle)
        assertEquals("ORIG", targets.original?.key)
        assertEquals("BI", targets.bilingual?.key)
    }

    @Test
    fun isProvenBilingualPairSwitch_onlyAllowsTheTwoProvenSides() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf")
        val bilingual = pdfAttachment("BI", filename = "Paper_zh-CN_dual.pdf")
        val supplement = pdfAttachment("SUPP", filename = "Paper_补充材料.pdf")
        val pair = listOf(original, bilingual)
        val withSupplement = listOf(original, bilingual, supplement)

        assertTrue(isProvenBilingualPairSwitch(original, bilingual, pair))
        assertTrue(isProvenBilingualPairSwitch(bilingual, original, pair))
        assertFalse(
            "A supplement must never receive the pair page transfer",
            isProvenBilingualPairSwitch(original, supplement, withSupplement)
        )
        assertTrue(
            "A supplement is neither side and must not break the proven pair",
            isProvenBilingualPairSwitch(original, bilingual, withSupplement)
        )
        assertFalse(isProvenBilingualPairSwitch(original, original, pair))
    }

    // ------------------------------------------------------------------
    // Manual original <-> translation pair
    // ------------------------------------------------------------------

    @Test
    fun manualPair_switchesAmongThreePdfsAndOnlyItsTwoSidesTransferPages() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf", parentItemKey = "ITEM")
        val translation = pdfAttachment("TRANS", filename = "Paper_translated.pdf", parentItemKey = "ITEM")
        val third = pdfAttachment("THIRD", filename = "Paper_scan.pdf", parentItemKey = "ITEM")
        val candidates = listOf(original, translation, third)
        val pair = manualPair(originalKey = "ORIG", translationKey = "TRANS")

        for (current in listOf(original, translation)) {
            val targets = resolveBilingualTargets(current, candidates, pair)
            assertTrue("both sides of the manual pair must be switchable", targets.canToggle)
            assertEquals("ORIG", targets.original?.key)
            assertEquals("TRANS", targets.bilingual?.key)
        }
        assertFalse(
            "a third PDF never inherits the manual pair",
            resolveBilingualTargets(third, candidates, pair).canToggle
        )

        assertTrue(isProvenBilingualPairSwitch(original, translation, candidates, pair))
        assertTrue(isProvenBilingualPairSwitch(translation, original, candidates, pair))
        assertFalse(
            "the page may only move between the two paired files",
            isProvenBilingualPairSwitch(original, third, candidates, pair)
        )
        assertFalse(isProvenBilingualPairSwitch(translation, third, candidates, pair))

        val betweenPair = resolveBilingualSwitchPage(
            isProvenPair = isProvenBilingualPairSwitch(original, translation, candidates, pair),
            sourcePageIndex = 7,
            sourceTotalPages = 20,
            targetSavedPage = 0
        )
        assertTrue(betweenPair.transfersPage)
        assertEquals(7, betweenPair.targetPageIndex)

        val toThird = resolveBilingualSwitchPage(
            isProvenPair = isProvenBilingualPairSwitch(original, third, candidates, pair),
            sourcePageIndex = 7,
            sourceTotalPages = 20,
            targetSavedPage = 3
        )
        assertFalse("an unrelated PDF opens at its own saved page", toThird.transfersPage)
        assertEquals(3, toThird.targetPageIndex)
    }

    @Test
    fun manualPair_oneSidedChoiceDoesNotPairYet() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf", parentItemKey = "ITEM")
        val translation = pdfAttachment("TRANS", filename = "Paper_translated.pdf", parentItemKey = "ITEM")
        val candidates = listOf(original, translation)

        val originalOnly = manualPair(originalKey = "ORIG", translationKey = null)
        val translationOnly = manualPair(originalKey = null, translationKey = "TRANS")

        for (pair in listOf(originalOnly, translationOnly)) {
            assertFalse(resolveBilingualPair(candidates, pair).canToggle)
            assertFalse(resolveBilingualTargets(original, candidates, pair).canToggle)
            assertFalse(isProvenBilingualPairSwitch(original, translation, candidates, pair))
        }
    }

    @Test
    fun manualPair_deletedOrMissingSideStopsApplying() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf", parentItemKey = "ITEM")
        val translation = pdfAttachment("TRANS", filename = "Paper_translated.pdf", parentItemKey = "ITEM")
        val deletedTranslation = translation.copy(isDeleted = true)
        val pair = manualPair(originalKey = "ORIG", translationKey = "TRANS")

        assertFalse(
            "a pairing whose translation was deleted/trashed must not resolve",
            resolveBilingualPair(listOf(original, deletedTranslation), pair).canToggle
        )
        assertFalse(resolveBilingualTargets(original, listOf(original, deletedTranslation), pair).canToggle)
        assertFalse(
            "no page may be transferred from a file that no longer exists in the pair",
            isProvenBilingualPairSwitch(original, deletedTranslation, listOf(original, deletedTranslation), pair)
        )
        assertFalse(
            "a row pointing at an attachment that is no longer a candidate is ignored too",
            resolveBilingualPair(listOf(original, translation), pair.copy(bilingualAttachmentKey = "GONE")).canToggle
        )
    }

    @Test
    fun manualPair_requiresBothSidesToBelongToTheSameItem() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf", parentItemKey = "ITEM")
        val foreign = pdfAttachment("FOREIGN", filename = "Other.pdf", parentItemKey = "OTHER_ITEM")
        val pair = manualPair(originalKey = "ORIG", translationKey = "FOREIGN")

        assertFalse(
            "an attachment of another item must not become this item's translation",
            resolveBilingualPair(listOf(original, foreign), pair).canToggle
        )
        assertFalse(resolveBilingualTargets(original, listOf(original, foreign), pair).canToggle)
    }

    @Test
    fun manualPair_survivesRenamingEitherOrBothFiles() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf", parentItemKey = "ITEM")
        val translation = pdfAttachment("TRANS", filename = "Paper_translated.pdf", parentItemKey = "ITEM")
        val pair = manualPair(originalKey = "ORIG", translationKey = "TRANS")
        val renames = listOf(
            "only the original renamed" to (
                original.copy(filename = "renamed-original.pdf") to translation
            ),
            "only the translation renamed" to (
                original to translation.copy(filename = "renamed-translation.pdf")
            ),
            "both renamed" to (
                original.copy(filename = "renamed-original.pdf") to
                    translation.copy(filename = "renamed-translation.pdf")
            )
        )

        renames.forEach { (label, pairAttachments) ->
            val (renamedOriginal, renamedTranslation) = pairAttachments
            val candidates = listOf(renamedOriginal, renamedTranslation)
            listOf(
                "original side" to (renamedOriginal to renamedTranslation),
                "translation side" to (renamedTranslation to renamedOriginal)
            ).forEach { (side, sides) ->
                val (current, target) = sides
                val targets = resolveBilingualTargets(current, candidates, pair)
                assertTrue("$label / $side: the stored keys, not the filenames, define the pair", targets.canToggle)
                assertEquals("$label / $side: original", "ORIG", targets.original?.key)
                assertEquals("$label / $side: bilingual", "TRANS", targets.bilingual?.key)
                assertTrue(
                    "$label / $side: page may transfer between the proven pair",
                    isProvenBilingualPairSwitch(current, target, candidates, pair)
                )
            }
        }
    }

    @Test
    fun manualPair_takesPrecedenceOverAutomaticDetection() {
        val plain = pdfAttachment("PLAIN", filename = "Paper.pdf", parentItemKey = "ITEM")
        val dual = pdfAttachment("DUAL", filename = "Paper_zh-CN_dual.pdf", parentItemKey = "ITEM")
        val candidates = listOf(plain, dual)

        val automatic = resolveBilingualPair(candidates)
        assertEquals("PLAIN", automatic.original?.key)
        assertEquals("DUAL", automatic.bilingual?.key)

        // The user may disagree with the filename heuristic about which file is the original.
        val reversed = manualPair(originalKey = "DUAL", translationKey = "PLAIN")
        val manual = resolveBilingualPair(candidates, reversed)
        assertEquals("DUAL", manual.original?.key)
        assertEquals("PLAIN", manual.bilingual?.key)

        val fromPlain = resolveBilingualTargets(plain, candidates, reversed)
        assertEquals("DUAL", fromPlain.original?.key)
        assertEquals("PLAIN", fromPlain.bilingual?.key)
        assertTrue("both sides remain switch targets", fromPlain.canToggle)
        assertTrue(isProvenBilingualPairSwitch(plain, dual, candidates, reversed))
    }

    @Test
    fun manualPair_worksForTwoOrdinaryFilenamesThatAutomaticDetectionCannotPair() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf", parentItemKey = "ITEM")
        val translation = pdfAttachment("TRANS", filename = "Paper_cn.pdf", parentItemKey = "ITEM")
        val candidates = listOf(original, translation)
        val pair = manualPair(originalKey = "ORIG", translationKey = "TRANS")

        assertFalse("no filename proves a pair", resolveBilingualPair(candidates).canToggle)
        val manual = resolveBilingualPair(candidates, pair)
        assertTrue("the user's explicit choice does", manual.canToggle)
        assertEquals("ORIG", manual.original?.key)
        assertEquals("TRANS", manual.bilingual?.key)
    }

    @Test
    fun manualPair_ineffectivePrefersTheSameResultAsNoPreference() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf", parentItemKey = "ITEM")
        val bilingual = pdfAttachment("BI", filename = "Paper_zh-CN_dual.pdf", parentItemKey = "ITEM")
        val candidates = listOf(original, bilingual)

        val withoutPreference = resolveBilingualPair(candidates)
        assertTrue(withoutPreference.canToggle)

        for (ineffective in listOf(
            manualPair(originalKey = null, translationKey = null),
            manualPair(originalKey = "ORIG", translationKey = null),
            manualPair(originalKey = "MISSING", translationKey = "BI"),
            manualPair(originalKey = "ORIG", translationKey = "ORIG")
        )) {
            assertEquals(
                "an unusable manual row leaves automatic detection exactly as it was",
                withoutPreference,
                resolveBilingualPair(candidates, ineffective)
            )
            assertEquals(
                resolveBilingualTargets(original, candidates),
                resolveBilingualTargets(original, candidates, ineffective)
            )
        }
    }

    @Test
    fun assignBilingualPairSide_buildsEitherOrderAndRejectsTheSameFileForBothSides() {
        val originalFirst = assignBilingualPairSide(
            itemKey = "ITEM",
            attachmentKey = "ORIG",
            side = BilingualPairSide.ORIGINAL,
            current = null
        )
        assertEquals(BilingualPairAssignOutcome.ORIGINAL_ONLY, originalFirst.outcome)
        assertEquals("ORIG", originalFirst.persist?.originalAttachmentKey)
        assertNull(originalFirst.persist?.bilingualAttachmentKey)

        val paired = assignBilingualPairSide(
            itemKey = "ITEM",
            attachmentKey = "TRANS",
            side = BilingualPairSide.BILINGUAL,
            current = originalFirst.persist
        )
        assertEquals(BilingualPairAssignOutcome.PAIRED, paired.outcome)
        assertEquals("ORIG", paired.persist?.originalAttachmentKey)
        assertEquals("TRANS", paired.persist?.bilingualAttachmentKey)

        val translationFirst = assignBilingualPairSide(
            itemKey = "ITEM",
            attachmentKey = "TRANS",
            side = BilingualPairSide.BILINGUAL,
            current = null
        )
        assertEquals(BilingualPairAssignOutcome.BILINGUAL_ONLY, translationFirst.outcome)
        assertNull(translationFirst.persist?.originalAttachmentKey)
        assertEquals("TRANS", translationFirst.persist?.bilingualAttachmentKey)

        val rejected = assignBilingualPairSide(
            itemKey = "ITEM",
            attachmentKey = "TRANS",
            side = BilingualPairSide.ORIGINAL,
            current = paired.persist
        )
        assertEquals(
            "one PDF cannot be both the original and its translation",
            BilingualPairAssignOutcome.REJECTED_SAME_ATTACHMENT,
            rejected.outcome
        )
        assertNull("a rejected choice must not overwrite the stored pair", rejected.persist)
    }

    @Test
    fun isSupplementLikePdfFilename_matchesWholeTokensAcrossSeparators() {
        assertTrue(isSupplementLikePdfFilename("Paper_supplement.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper-Supplement.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper.supplements.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper Supplemental Material.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper_supplementary_material.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper Supporting Information.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper_supporting_information.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper_appendix.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper (Appendices).pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper_SI.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper（SI）.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper-MMC.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper_补充材料.pdf"))
        assertTrue(isSupplementLikePdfFilename("Paper（补充材料）.pdf"))
    }

    @Test
    fun isSupplementLikePdfFilename_doesNotMatchInsideOtherWords() {
        assertFalse("SI must not match the end of design", isSupplementLikePdfFilename("design.pdf"))
        assertFalse(isSupplementLikePdfFilename("thesis.pdf"))
        assertFalse(isSupplementLikePdfFilename("residual.pdf"))
        assertFalse(
            "the words may contain the letters without being the marker",
            isSupplementLikePdfFilename("Paper_design_thesis_residual.pdf")
        )
        assertFalse(
            "no separator means one token, not a supplement marker",
            isSupplementLikePdfFilename("Paper_supplementalanalysis.pdf")
        )
        assertFalse(isSupplementLikePdfFilename("Paper.pdf"))
        assertFalse(isSupplementLikePdfFilename(""))
    }

    @Test
    fun resolveBilingualTargets_neverPairsASupplementAsTheOriginal() {
        val supplement = pdfAttachment("SUPP", filename = "Paper_补充材料.pdf")
        val bilingual = pdfAttachment("BI", filename = "Paper_zh-CN_dual.pdf")
        val candidates = resolvePdfCandidates(supplement, listOf(supplement, bilingual))

        val targets = resolveBilingualTargets(supplement, candidates)

        assertNull("A supplement must not stand in for the missing original", targets.original)
        assertNull(targets.bilingual)
        assertFalse(targets.canToggle)
        assertFalse(
            "The supplement must not receive a pair page transfer",
            isProvenBilingualPairSwitch(supplement, bilingual, candidates)
        )
    }

    @Test
    fun resolveBilingualTargets_neverPairsABilingualSupplementAsTheTranslation() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf")
        val translatedSupplement = pdfAttachment(
            "BI_SUPP",
            filename = "Paper_supplement_zh-CN_dual.pdf"
        )
        val candidates = resolvePdfCandidates(original, listOf(original, translatedSupplement))

        val targets = resolveBilingualTargets(original, candidates)

        assertNull("A translated supplement is not the paper's translation", targets.bilingual)
        assertNull(targets.original)
        assertFalse(targets.canToggle)
    }

    @Test
    fun resolveBilingualTargets_translatedSupplementsDoNotTakeTheBilingualSlot() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf")
        val translation = pdfAttachment("TRANS", filename = "Paper_zh-CN_dual.pdf")
        val translatedSupplements = listOf(
            pdfAttachment("SUPP_MARK", filename = "Paper_supplement_zh-CN_dual.pdf"),
            pdfAttachment("SUPP_INFO", filename = "Paper_supporting information_zh-CN_dual.pdf")
        )

        for (supplement in translatedSupplements) {
            val files = listOf(original, translation, supplement)

            // The folder proves the same pair whichever of its three PDFs is open.
            for (current in files) {
                val pair = resolveBilingualPair(resolvePdfCandidates(current, files))
                assertEquals("ORIG", pair.original?.key)
                assertEquals("TRANS", pair.bilingual?.key)
                assertTrue(pair.canToggle)
            }

            val candidates = resolvePdfCandidates(original, files)
            for (current in listOf(original, translation)) {
                val targets = resolveBilingualTargets(current, candidates)
                assertEquals("ORIG", targets.original?.key)
                assertEquals("TRANS", targets.bilingual?.key)
                assertTrue(
                    "A translated supplement must not hide the true translation",
                    targets.canToggle
                )
            }

            assertTrue(isProvenBilingualPairSwitch(original, translation, candidates))
            assertTrue(isProvenBilingualPairSwitch(translation, original, candidates))
            assertFalse(
                "A translated supplement must never be paired with the original",
                isProvenBilingualPairSwitch(original, supplement, candidates)
            )
        }
    }

    @Test
    fun resolveBilingualTargets_twoBilingualCopies_hasNoPair() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf")
        val bilingual = pdfAttachment("BI", filename = "Paper_zh-CN_dual.pdf")
        val secondBilingual = pdfAttachment("BI2", filename = "Paper_v2_zh-CN_dual.pdf")
        val candidates = resolvePdfCandidates(original, listOf(original, bilingual, secondBilingual))

        for (current in listOf(original, bilingual, secondBilingual)) {
            val targets = resolveBilingualTargets(current, candidates)
            assertFalse(
                "Two bilingual copies make it impossible to prove which one is the translation",
                targets.canToggle
            )
        }
        assertNull(resolveBilingualTargets(original, candidates).original)
        assertNull(resolveBilingualTargets(original, candidates).bilingual)
        assertNull(resolveBilingualPair(candidates).bilingual)
    }

    @Test
    fun buildPdfPickerEntries_listsEveryRealFilenameWithItsOwnState() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf")
        val bilingual = pdfAttachment("BI", filename = "Paper_zh-CN_dual.pdf")
        val supplement = pdfAttachment("SUPP", filename = "Paper_补充材料.pdf")
            .copy(lastReadPage = 4)
        val candidates = listOf(supplement, bilingual, original)

        val entries = buildPdfPickerEntries(
            currentAttachment = bilingual,
            candidates = candidates,
            downloadingKeys = setOf("SUPP"),
            failedKeys = setOf("ORIG"),
            offlineKeys = setOf("ORIG"),
            strings = strings
        )

        assertEquals(
            listOf("Paper.pdf", "Paper_zh-CN_dual.pdf", "Paper_补充材料.pdf"),
            entries.map { it.displayName }
        )
        val byKey = entries.associateBy { it.attachment.key }
        assertEquals(strings[R.string.reader_pdf_picker_status_current], byKey.getValue("BI").statusLabel(strings))
        assertEquals(strings[R.string.reader_pdf_picker_status_downloading], byKey.getValue("SUPP").statusLabel(strings))
        assertEquals(strings[R.string.reader_pdf_picker_status_failed], byKey.getValue("ORIG").statusLabel(strings))
        assertTrue(byKey.getValue("BI").isBilingual)
        assertFalse(byKey.getValue("ORIG").isBilingual)
        assertEquals(4, byKey.getValue("SUPP").lastReadPage)
    }

    @Test
    fun buildPdfPickerEntries_marksThePairSidesAndNothingElse() {
        val original = pdfAttachment("ORIG", filename = "Paper.pdf", parentItemKey = "ITEM")
        val translation = pdfAttachment("TRANS", filename = "Paper_translated.pdf", parentItemKey = "ITEM")
        val third = pdfAttachment("THIRD", filename = "Paper_scan.pdf", parentItemKey = "ITEM")
        val candidates = listOf(original, translation, third)
        val pair = manualPair(originalKey = "ORIG", translationKey = "TRANS")

        val entries = buildPdfPickerEntries(
            currentAttachment = null,
            candidates = candidates,
            strings = strings,
            bilingualPair = resolveBilingualPair(candidates, pair)
        )
        val byKey = entries.associateBy { it.attachment.key }

        assertEquals(PdfPairSide.ORIGINAL, byKey.getValue("ORIG").pairSide)
        assertEquals(PdfPairSide.TRANSLATION, byKey.getValue("TRANS").pairSide)
        assertNull("an unrelated PDF is not part of the pair", byKey.getValue("THIRD").pairSide)
        assertEquals(
            strings[R.string.reader_pdf_picker_pair_original],
            byKey.getValue("ORIG").pairSideLabel(strings)
        )
        assertEquals(
            strings[R.string.reader_pdf_picker_pair_translation],
            byKey.getValue("TRANS").pairSideLabel(strings)
        )
        assertNull(byKey.getValue("THIRD").pairSideLabel(strings))

        // The automatic pair is labelled exactly the same way.
        val automaticEntries = buildPdfPickerEntries(
            currentAttachment = null,
            candidates = listOf(original, third.copy(filename = "Paper_zh-CN_dual.pdf")),
            strings = strings,
            bilingualPair = resolveBilingualPair(
                listOf(original, third.copy(filename = "Paper_zh-CN_dual.pdf"))
            )
        ).associateBy { it.attachment.key }
        assertEquals(PdfPairSide.ORIGINAL, automaticEntries.getValue("ORIG").pairSide)
        assertEquals(PdfPairSide.TRANSLATION, automaticEntries.getValue("THIRD").pairSide)
    }

    @Test
    fun buildPdfPickerEntries_neverUsesTitleAsTheFilename() {
        val titled = pdfAttachment("KEYONLY", filename = "").copy(title = "A Nice Paper Title")

        val entry = buildPdfPickerEntries(null, listOf(titled), strings = strings).single()

        assertTrue(
            "The picker must show the real filename placeholder, not the Zotero title: ${entry.displayName}",
            entry.displayName.contains("KEYONLY") && !entry.displayName.contains("A Nice Paper Title")
        )
    }

    // ------------------------------------------------------------------
    // Page transfer across attachments
    // ------------------------------------------------------------------

    @Test
    fun resolveBilingualSwitchPage_unknownSourcePageCountNeverTransfersThePage() {
        val switchPage = resolveBilingualSwitchPage(
            isProvenPair = true,
            sourcePageIndex = 0,
            sourceTotalPages = 0,
            targetSavedPage = 12
        )

        assertEquals(
            "an unknown source count must open the target at its own saved page, not page 0",
            12,
            switchPage.targetPageIndex
        )
        assertFalse("there is no reading position to migrate yet", switchPage.transfersPage)

        val negativeSavedPage = resolveBilingualSwitchPage(
            isProvenPair = true,
            sourcePageIndex = 0,
            sourceTotalPages = 0,
            targetSavedPage = -4
        )
        assertEquals(0, negativeSavedPage.targetPageIndex)
        assertFalse(negativeSavedPage.transfersPage)
    }

    @Test
    fun resolveBilingualSwitchPage_knownSourcePageCountStillTransfersThePage() {
        val switchPage = resolveBilingualSwitchPage(
            isProvenPair = true,
            sourcePageIndex = 7,
            sourceTotalPages = 40,
            targetSavedPage = 21
        )

        assertEquals(7, switchPage.targetPageIndex)
        assertTrue("a known source count keeps the relative-progress transfer", switchPage.transfersPage)
        assertEquals(4, mapTransferredPage(switchPage.targetPageIndex, 40, 21))

        // A one-page source already counted as known must keep the old behaviour too.
        val onePageSource = resolveBilingualSwitchPage(
            isProvenPair = true,
            sourcePageIndex = 0,
            sourceTotalPages = 1,
            targetSavedPage = 9
        )
        assertTrue(onePageSource.transfersPage)
        assertEquals(0, onePageSource.targetPageIndex)
    }

    @Test
    fun resolveBilingualSwitchPage_unrelatedSwitchOpensTheTargetSavedPage() {
        val switchPage = resolveBilingualSwitchPage(
            isProvenPair = false,
            sourcePageIndex = 7,
            sourceTotalPages = 40,
            targetSavedPage = 12
        )

        assertEquals(12, switchPage.targetPageIndex)
        assertFalse(switchPage.transfersPage)
    }

    @Test
    fun planPdfViewerAttachmentSwitch_plainSwitchUsesTargetLastReadPageAndClearsTransfer() {
        val renderer = Any()
        val current = pdfAttachment("CURRENT")
        val target = pdfAttachment("TARGET").copy(lastReadPage = 4)
        val plan = planPdfViewerAttachmentSwitch(
            current = current,
            target = target,
            candidates = listOf(current, target),
            manualPair = null,
            currentPageIndex = 3,
            pageCount = 10,
            activeRenderer = renderer,
            settledRenderer = renderer
        )

        assertEquals(4, plan.switchPage.targetPageIndex)
        assertFalse("an unrelated PDF must not transfer the reading page", plan.switchPage.transfersPage)
        assertNull(plan.pendingPageTransfer)

        val negativeSaved = planPdfViewerAttachmentSwitch(
            current = current,
            target = target.copy(lastReadPage = -3),
            candidates = listOf(current, target),
            manualPair = null,
            currentPageIndex = 3,
            pageCount = 10,
            activeRenderer = renderer,
            settledRenderer = renderer
        )
        assertEquals(0, negativeSaved.switchPage.targetPageIndex)
        assertFalse(negativeSaved.switchPage.transfersPage)
        assertNull(negativeSaved.pendingPageTransfer)
    }

    @Test
    fun planPdfViewerAttachmentSwitch_bilingualDifferenceAloneDoesNotTransferWhenAnotherPdfExists() {
        val renderer = Any()
        val current = pdfAttachment("CURRENT", filename = "paper.pdf")
        val translated = pdfAttachment("TRANS", filename = "paper_zh-CN_dual.pdf")
        val extraOrdinary = pdfAttachment("EXTRA", filename = "paper_scan.pdf")
        val candidates = listOf(current, translated, extraOrdinary)

        assertFalse(
            "two ordinary PDFs mean no proven pair, regardless of filename differences",
            resolveBilingualTargets(current, candidates).canToggle
        )
        val plan = planPdfViewerAttachmentSwitch(
            current = current,
            target = translated.copy(lastReadPage = 6),
            candidates = candidates,
            manualPair = null,
            currentPageIndex = 3,
            pageCount = 10,
            activeRenderer = renderer,
            settledRenderer = renderer
        )

        assertEquals(6, plan.switchPage.targetPageIndex)
        assertFalse(plan.switchPage.transfersPage)
        assertNull(plan.pendingPageTransfer)
    }

    @Test
    fun planPdfViewerAttachmentSwitch_provenAndManualPairTransferWithPendingState() {
        val renderer = Any()

        val original = pdfAttachment("ORIG", filename = "paper.pdf")
        val bilingual = pdfAttachment("BI", filename = "paper_zh-CN_dual.pdf")
        val automatic = planPdfViewerAttachmentSwitch(
            current = original,
            target = bilingual.copy(lastReadPage = 9),
            candidates = listOf(original, bilingual),
            manualPair = null,
            currentPageIndex = 3,
            pageCount = 10,
            activeRenderer = renderer,
            settledRenderer = renderer
        )
        assertTrue(automatic.switchPage.transfersPage)
        assertEquals(3, automatic.switchPage.targetPageIndex)
        assertEquals(
            PageTransferState(
                targetAttachmentKey = "BI",
                sourcePageIndex = 3,
                sourceTotalPages = 10
            ),
            automatic.pendingPageTransfer
        )

        val manualOriginal = pdfAttachment("M_ORIG", filename = "alpha.pdf", parentItemKey = "ITEM")
        val manualTrans = pdfAttachment("M_TRANS", filename = "beta.pdf", parentItemKey = "ITEM")
        val third = pdfAttachment("THIRD", filename = "gamma.pdf", parentItemKey = "ITEM")
        val manualCandidates = listOf(manualOriginal, manualTrans, third)
        val pair = manualPair(
            itemKey = "ITEM",
            originalKey = manualOriginal.key,
            translationKey = manualTrans.key
        )
        val manual = planPdfViewerAttachmentSwitch(
            current = manualOriginal,
            target = manualTrans.copy(lastReadPage = 8),
            candidates = manualCandidates,
            manualPair = pair,
            currentPageIndex = 5,
            pageCount = 20,
            activeRenderer = renderer,
            settledRenderer = renderer
        )
        assertTrue(manual.switchPage.transfersPage)
        assertEquals(5, manual.switchPage.targetPageIndex)
        assertEquals(
            PageTransferState(
                targetAttachmentKey = "M_TRANS",
                sourcePageIndex = 5,
                sourceTotalPages = 20
            ),
            manual.pendingPageTransfer
        )

        val toThird = planPdfViewerAttachmentSwitch(
            current = manualOriginal,
            target = third.copy(lastReadPage = 2),
            candidates = manualCandidates,
            manualPair = pair,
            currentPageIndex = 5,
            pageCount = 20,
            activeRenderer = renderer,
            settledRenderer = renderer
        )
        assertEquals("a third PDF opens at its own saved page", 2, toThird.switchPage.targetPageIndex)
        assertFalse(toThird.switchPage.transfersPage)
        assertNull(toThird.pendingPageTransfer)
    }

    @Test
    fun planPdfViewerAttachmentSwitch_unsettledOrUnknownSourceDoesNotTransfer() {
        val renderer = Any()
        val original = pdfAttachment("ORIG", filename = "paper.pdf")
        val bilingual = pdfAttachment("BI", filename = "paper_zh-CN_dual.pdf").copy(lastReadPage = 11)

        val unknownCount = planPdfViewerAttachmentSwitch(
            current = original,
            target = bilingual,
            candidates = listOf(original, bilingual),
            manualPair = null,
            currentPageIndex = 0,
            pageCount = 0,
            activeRenderer = renderer,
            settledRenderer = renderer
        )
        assertEquals(11, unknownCount.switchPage.targetPageIndex)
        assertFalse(unknownCount.switchPage.transfersPage)
        assertNull(unknownCount.pendingPageTransfer)

        val unsettled = planPdfViewerAttachmentSwitch(
            current = original,
            target = bilingual,
            candidates = listOf(original, bilingual),
            manualPair = null,
            currentPageIndex = 0,
            pageCount = 12,
            activeRenderer = renderer,
            settledRenderer = null
        )
        assertEquals(11, unsettled.switchPage.targetPageIndex)
        assertFalse(unsettled.switchPage.transfersPage)
        assertNull(unsettled.pendingPageTransfer)
    }

    @Test
    fun mapTransferredPage_keepsExactPageWhenPageCountsAreClose() {
        assertEquals(7, mapTransferredPage(7, 40, 41))
        assertEquals(0, mapTransferredPage(0, 40, 42))
        assertEquals(39, mapTransferredPage(41, 42, 40))
        assertEquals(5, mapTransferredPage(5, 1, 10))
        assertEquals(0, mapTransferredPage(5, 10, 1))
    }

    @Test
    fun mapTransferredPage_scalesRelativeProgressForInterleavedBilingualPdf() {
        assertEquals(11, mapTransferredPage(5, 10, 20))
        assertEquals(19, mapTransferredPage(9, 10, 20))
        assertEquals(0, mapTransferredPage(0, 10, 20))
        assertEquals(10, mapTransferredPage(5, 11, 21))
    }

    @Test
    fun mapTransferredPage_clampsOutOfRangeSourceIndex() {
        assertEquals(19, mapTransferredPage(999, 10, 20))
        assertEquals(0, mapTransferredPage(-5, 10, 20))
    }

    // ------------------------------------------------------------------
    // Annotation page parsing
    // ------------------------------------------------------------------

    @Test
    fun resolveAnnotationPageIndex_prefersPhysicalSortIndexOverPageLabel() {
        assertEquals(2, resolveAnnotationPageIndex("00002|000120|00045", "1248"))
        assertEquals(0, resolveAnnotationPageIndex("00000|000000|00000", "i"))
        assertEquals(11, resolveAnnotationPageIndex("00011", "999"))
        assertEquals(4, resolveAnnotationPageIndex("", "5"))
        assertNull(resolveAnnotationPageIndex("", "iv"))
        assertNull(resolveAnnotationPageIndex("abc|1", ""))
        assertNull(resolveAnnotationPageIndex("-3|1", ""))
    }

    @Test
    fun parsePageIndexFromLabel_takesFirstPositiveInteger() {
        assertEquals(11, parsePageIndexFromLabel("p. 12"))
        assertEquals(2, parsePageIndexFromLabel("3"))
        assertNull(parsePageIndexFromLabel("page 0"))
        assertNull(parsePageIndexFromLabel("iv"))
        assertNull(parsePageIndexFromLabel(""))
    }

    // ------------------------------------------------------------------
    // Neighbour prefetch planning
    // ------------------------------------------------------------------

    @Test
    fun planPrefetchWindow_walksForwardFirstThenBackward() {
        assertEquals(listOf(1, 2), planPrefetchWindow(0, 10, isTwoPageSpread = false, maxPages = 2))
        assertEquals(listOf(6, 4), planPrefetchWindow(5, 10, isTwoPageSpread = false, maxPages = 2))
        assertEquals(listOf(8, 7), planPrefetchWindow(9, 10, isTwoPageSpread = false, maxPages = 2))
    }

    @Test
    fun planPrefetchWindow_advancesWholeRowsInSpreadMode() {
        // Row 2 shows pages 4-5; warm the next full row (6-7) before the previous one.
        assertEquals(listOf(6, 7), planPrefetchWindow(4, 10, isTwoPageSpread = true, maxPages = 2))
        assertEquals(listOf(8, 9), planPrefetchWindow(6, 10, isTwoPageSpread = true, maxPages = 2))
        assertEquals(
            listOf(6, 7, 2, 3),
            planPrefetchWindow(4, 10, isTwoPageSpread = true, maxPages = 4)
        )
        // Odd page count: the incomplete final row contributes only its existing page.
        assertEquals(listOf(6, 2), planPrefetchWindow(4, 7, isTwoPageSpread = true, maxPages = 2))
    }

    @Test
    fun planPrefetchWindow_handlesEmptyPageCountAndZeroBudget() {
        assertTrue(planPrefetchWindow(0, 0, isTwoPageSpread = false, maxPages = 3).isEmpty())
        assertTrue(planPrefetchWindow(0, 10, isTwoPageSpread = false, maxPages = 0).isEmpty())
        assertEquals(listOf(1), planPrefetchWindow(0, 2, isTwoPageSpread = false, maxPages = 6))
        assertEquals(
            listOf(4, 3, 2, 1, 0),
            planPrefetchWindow(5, 6, isTwoPageSpread = false, maxPages = 6)
        )
        assertEquals(listOf(1, 2), planPrefetchWindow(-3, 5, isTwoPageSpread = false, maxPages = 2))
    }

    @Test
    fun planPageMetricProbeOrder_startsAtReadingPositionAndCoversEveryPageOnce() {
        assertEquals(listOf(0, 1, 2, 3, 4), planPageMetricProbeOrder(0, 5))
        assertEquals(listOf(4, 3, 2, 1, 0), planPageMetricProbeOrder(4, 5))
        assertEquals(listOf(2, 3, 1, 4, 0), planPageMetricProbeOrder(2, 5))
        assertEquals(listOf(3, 4, 2, 5, 1, 6, 0, 7, 8, 9), planPageMetricProbeOrder(3, 10))
        assertEquals(listOf(2, 1, 0), planPageMetricProbeOrder(99, 3))
        assertEquals(listOf(0, 1, 2), planPageMetricProbeOrder(-5, 3))
        assertTrue(planPageMetricProbeOrder(0, 0).isEmpty())

        val order = planPageMetricProbeOrder(5, 12)
        assertEquals((0 until 12).toSet(), order.toSet())
        assertEquals(12, order.size)
    }

    @Test
    fun planPageMetricProbeOrder_honoursBudgetAroundTheRestorePage() {
        assertEquals(listOf(7, 8, 6, 9), planPageMetricProbeOrder(7, 20, maxPages = 4))
        assertEquals(listOf(0, 1, 2), planPageMetricProbeOrder(0, 20, maxPages = 3))
        assertEquals(listOf(19, 18, 17), planPageMetricProbeOrder(19, 20, maxPages = 3))
        assertEquals(listOf(2), planPageMetricProbeOrder(2, 20, maxPages = 1))
        assertTrue(planPageMetricProbeOrder(2, 20, maxPages = 0).isEmpty())

        // Opening deep in a scan must not spend the synchronous probe on the cover pages.
        val openProbe = planPageMetricProbeOrder(
            anchorPageIndex = 300,
            pageCount = 1_000,
            maxPages = PDF_INITIAL_METRIC_PROBE_PAGES
        )
        assertEquals(PDF_INITIAL_METRIC_PROBE_PAGES, openProbe.size)
        assertEquals(300, openProbe.first())
        assertFalse(openProbe.contains(0))

        // The background sweep is a bounded window around the reading position, not the document.
        val background = planPageMetricProbeOrder(
            anchorPageIndex = 500,
            pageCount = 1_000,
            maxPages = PDF_BACKGROUND_METRIC_PROBE_PAGES
        )
        assertEquals(PDF_BACKGROUND_METRIC_PROBE_PAGES, background.size)
        assertEquals(500, background.first())
        assertEquals(background.size, background.distinct().size)
    }

    @Test
    fun planPageMetricProbeOrder_initialProbeIsTheBoundedPrefixOfTheRestorePageOrder() {
        val full = planPageMetricProbeOrder(anchorPageIndex = 37, pageCount = 80)
        val initial = planPageMetricProbeOrder(
            anchorPageIndex = 37,
            pageCount = 80,
            maxPages = PDF_INITIAL_METRIC_PROBE_PAGES
        )
        val background = planPageMetricProbeOrder(
            anchorPageIndex = 37,
            pageCount = 80,
            maxPages = PDF_BACKGROUND_METRIC_PROBE_PAGES
        )

        assertEquals("the open probe must stay a bounded prefix of the full order", full.take(PDF_INITIAL_METRIC_PROBE_PAGES), initial)
        assertEquals("the background window must stay a bounded prefix too", full.take(PDF_BACKGROUND_METRIC_PROBE_PAGES), background)
        assertEquals("the restore page itself is always first", 37, initial.first())
        assertTrue("the open probe must be cheaper than the background sweep", initial.size < background.size)
    }

    @Test
    fun visiblePageIndicesForPrefetch_coversBothSpreadSheets() {
        assertEquals(listOf(4), visiblePageIndicesForPrefetch(4, 10, isTwoPageSpread = false))
        assertEquals(listOf(4, 5), visiblePageIndicesForPrefetch(4, 10, isTwoPageSpread = true))
        // Defensive: an odd (right-hand) anchor still resolves to its row's left page.
        assertEquals(listOf(4, 5), visiblePageIndicesForPrefetch(5, 10, isTwoPageSpread = true))
        assertEquals(listOf(8), visiblePageIndicesForPrefetch(8, 9, isTwoPageSpread = true))
        assertEquals(listOf(4), visiblePageIndicesForPrefetch(99, 5, isTwoPageSpread = false))
        assertTrue(visiblePageIndicesForPrefetch(0, 0, isTwoPageSpread = true).isEmpty())
    }

    @Test
    fun planPrefetchPageCount_reservesAtLeastTwoVisiblePagesAndCapsTheWindow() {
        val mib = 1024L * 1024L
        assertEquals(1, planPrefetchPageCount(3 * mib, mib, visiblePageCount = 1))
        assertEquals(0, planPrefetchPageCount(2 * mib, mib, visiblePageCount = 2))
        assertEquals(2, planPrefetchPageCount(4 * mib, mib, visiblePageCount = 2))
        assertEquals(PDF_MAX_PREFETCH_PAGES, planPrefetchPageCount(128 * mib, mib, visiblePageCount = 2))

        // The largest visible page (mixed sizes / high-resolution tier) decides the budget:
        // a 30 MiB page never leaves room in a 16 MiB cache, and a 128 MiB cache fits only the
        // two visible pages plus two neighbours.
        assertEquals(0, planPrefetchPageCount(16 * mib, 30 * mib, visiblePageCount = 1))
        assertEquals(0, planPrefetchPageCount(64 * mib, 30 * mib, visiblePageCount = 2))
        assertEquals(2, planPrefetchPageCount(128 * mib, 30 * mib, visiblePageCount = 2))
        assertEquals(0, planPrefetchPageCount(0L, mib, visiblePageCount = 2))
        assertEquals(0, planPrefetchPageCount(mib, 0L, visiblePageCount = 2))
    }

    @Test
    fun planPrefetchPageCount_alwaysReservesTwoPageSlotsEvenInSinglePageMode() {
        val mib = 1024L * 1024L

        assertEquals("the reserve is a constant, not the current visible count", 2, PDF_VISIBLE_PAGE_RESERVE_MIN)
        // Four page-sized slots fit; two must always stay free for the visible page(s) and a
        // temporary zoom-tier copy, regardless of how many sheets are strictly visible.
        assertEquals(2, planPrefetchPageCount(4 * mib, mib, visiblePageCount = 0))
        assertEquals(2, planPrefetchPageCount(4 * mib, mib, visiblePageCount = 1))
        assertEquals(2, planPrefetchPageCount(4 * mib, mib, visiblePageCount = 2))
        // Exactly two slots fit: there is no room to warm even the nearest neighbour.
        assertEquals(0, planPrefetchPageCount(2 * mib, mib, visiblePageCount = 0))
        assertEquals(0, planPrefetchPageCount(2 * mib, mib, visiblePageCount = 1))
    }

    @Test
    fun planPrefetchPagesWithinBudget_skipsMixedSizePagesThatWouldOverflow() {
        val pageSizes = mapOf(1 to 10L, 2 to 30L, 3 to 5L)

        // Page 2 alone is larger than the remaining budget, so it is skipped instead of
        // evicting the visible pages; the smaller farther page still fits.
        assertEquals(
            listOf(1, 3),
            planPrefetchPagesWithinBudget(listOf(1, 2, 3), availableBytes = 20L) {
                pageSizes.getValue(it)
            }
        )
        assertEquals(
            listOf(1),
            planPrefetchPagesWithinBudget(listOf(1), availableBytes = 10L) { 10L }
        )
        assertTrue(planPrefetchPagesWithinBudget(listOf(1), availableBytes = 0L) { 1L }.isEmpty())
        assertTrue(planPrefetchPagesWithinBudget(emptyList(), availableBytes = 10L) { 1L }.isEmpty())
    }

    // ------------------------------------------------------------------
    // Bitmap sizing / duplicate-render suppression
    // ------------------------------------------------------------------

    @Test
    fun bucketPdfWidth_quantizesTo32PxStepsAndClamps() {
        assertEquals(1056, bucketPdfWidth(1056))
        assertEquals(2272, bucketPdfWidth(2256))
        assertEquals(64, bucketPdfWidth(1))
        assertEquals(3840, bucketPdfWidth(9999))
    }

    @Test
    fun computePdfBitmapSize_scalesTierUpgradeOnNarrowViewport() {
        assertEquals(1056 to 1493, computePdfBitmapSize(1056, 1.0f, 0.7071f))
        assertEquals(1584 to 2240, computePdfBitmapSize(1056, 1.5f, 0.7071f))
    }

    @Test
    fun computePdfBitmapSize_clampsLargeViewportTiersToNearlyIdenticalSizes() {
        // 2256 px pane on the inner display; tier upgrades cannot materially improve on the
        // 3840 px / 8 MP ceilings, which is why the renderer must reuse near-identical bitmaps.
        val standard = computePdfBitmapSize(2272, 1.0f, 0.7071f)
        val high = computePdfBitmapSize(2272, 2.2f, 0.7071f)
        val ultra = computePdfBitmapSize(2272, 3.0f, 0.7071f)

        assertEquals(2272 to 3213, standard)
        assertEquals(2379 to 3363, high)
        assertEquals(high, ultra)
        assertTrue(isCachedBitmapSufficient(standard.first, high.first))
        assertTrue(isCachedBitmapSufficient(high.first, standard.first))
    }

    @Test
    fun computePdfBitmapSize_respectsDimensionAndPixelCaps() {
        val (portraitWidth, portraitHeight) = computePdfBitmapSize(3840, 4.0f, 0.5f)
        assertTrue(portraitWidth <= PDF_MAX_BITMAP_DIMENSION_PX)
        assertTrue(portraitHeight <= PDF_MAX_BITMAP_DIMENSION_PX)
        assertTrue(portraitWidth.toLong() * portraitHeight.toLong() <= PDF_MAX_BITMAP_PIXELS)

        val (landscapeWidth, landscapeHeight) = computePdfBitmapSize(3840, 4.0f, 2.0f)
        assertTrue(landscapeWidth <= PDF_MAX_BITMAP_DIMENSION_PX)
        assertTrue(landscapeHeight <= PDF_MAX_BITMAP_DIMENSION_PX)
        assertTrue(landscapeWidth.toLong() * landscapeHeight.toLong() <= PDF_MAX_BITMAP_PIXELS)
    }

    @Test
    fun computePdfBitmapSize_handlesNonFiniteInputs() {
        assertEquals(2272 to 3213, computePdfBitmapSize(2272, 1.0f, Float.NaN))
        assertEquals(2272 to 3213, computePdfBitmapSize(2272, Float.NaN, 0.7071f))
        assertEquals(2272 to 3213, computePdfBitmapSize(2272, 1.0f, 0f))
    }

    @Test
    fun isCachedBitmapSufficient_rejectsRealTierUpgrades() {
        assertTrue(isCachedBitmapSufficient(2272, 2378))
        assertTrue(isCachedBitmapSufficient(2379, 2272))
        assertFalse(isCachedBitmapSufficient(1056, 1584))
        assertFalse(isCachedBitmapSufficient(0, 2272))
        assertFalse(isCachedBitmapSufficient(2272, 0))
    }

    @Test
    fun pdfRenderTier_forZoomMapsExactThresholds() {
        assertEquals(PdfRenderTier.STANDARD, PdfRenderTier.forZoom(0.5f))
        assertEquals(PdfRenderTier.STANDARD, PdfRenderTier.forZoom(1.0f))
        assertEquals(PdfRenderTier.MEDIUM, PdfRenderTier.forZoom(1.25f))
        assertEquals(PdfRenderTier.HIGH, PdfRenderTier.forZoom(1.85f))
        assertEquals(PdfRenderTier.ULTRA, PdfRenderTier.forZoom(2.65f))
    }

    // ------------------------------------------------------------------
    // Error classification / actions
    // ------------------------------------------------------------------

    @Test
    fun classifyPdfOpenException_mapsEveryFailureKind() {
        assertEquals(
            PdfErrorKind.MISSING,
            classifyPdfOpenException(PdfOpenException.FileMissingException(File("/tmp/a.pdf"), strings))
        )
        assertEquals(
            PdfErrorKind.EMPTY,
            classifyPdfOpenException(PdfOpenException.EmptyFileException(File("/tmp/a.pdf"), strings))
        )
        assertEquals(
            PdfErrorKind.PASSWORD_PROTECTED,
            classifyPdfOpenException(PdfOpenException.PasswordProtectedException(strings = strings))
        )
        assertEquals(
            PdfErrorKind.CORRUPTED,
            classifyPdfOpenException(PdfOpenException.CorruptedPdfException("bad"))
        )
        assertEquals(PdfErrorKind.CORRUPTED, classifyPdfOpenException(IllegalStateException("boom")))
    }

    @Test
    fun pdfOpenExceptionsCarryTheSameUserFacingWording() {
        val missing = PdfOpenException.FileMissingException(File("/tmp/paper.pdf"), strings)
        assertEquals("PDF 文件不存在：paper.pdf", missing.message)

        val empty = PdfOpenException.EmptyFileException(File("/tmp/paper.pdf"), strings)
        assertEquals("PDF 文件为空，可能尚未下载完整：paper.pdf", empty.message)

        val password = PdfOpenException.PasswordProtectedException(strings = strings)
        assertEquals("此 PDF 受密码保护，内置只读阅读器暂不支持解密", password.message)
    }

    @Test
    fun resolvePdfErrorPresentation_prefersRedownloadForIncompleteDownloads() {
        val presentation = resolvePdfErrorPresentation(
            kind = PdfErrorKind.EMPTY,
            rawDetail = null,
            canRedownload = true,
            strings = strings
        )

        assertEquals(strings[R.string.reader_pdf_error_incomplete_title], presentation.title)
        assertEquals(strings[R.string.reader_pdf_error_incomplete_detail], presentation.detail)
        assertEquals(PdfErrorPrimaryAction.REDOWNLOAD, presentation.primaryAction)
        assertTrue(presentation.showRetryOpen)
        assertTrue(presentation.showRedownload)
        assertTrue(presentation.showOpenExternal)
    }

    @Test
    fun resolvePdfErrorPresentation_promotesExternalOpenForPasswordProtected() {
        val presentation = resolvePdfErrorPresentation(
            kind = PdfErrorKind.PASSWORD_PROTECTED,
            rawDetail = "此 PDF 受密码保护",
            canRedownload = true,
            strings = strings
        )

        assertEquals(PdfErrorPrimaryAction.OPEN_EXTERNAL, presentation.primaryAction)
        assertFalse("Re-downloading cannot remove encryption", presentation.showRetryOpen)
        assertFalse(presentation.showRedownload)
        assertTrue("External open is the last-resort read path", presentation.showOpenExternal)
        assertEquals("此 PDF 受密码保护", presentation.detail)
    }

    @Test
    fun resolvePdfErrorPresentation_keepsRetryAndExternalFallbackWithoutRedownload() {
        val presentation = resolvePdfErrorPresentation(
            kind = PdfErrorKind.CORRUPTED,
            rawDetail = "   ",
            canRedownload = false,
            strings = strings
        )

        assertEquals(strings[R.string.reader_pdf_error_corrupted_title], presentation.title)
        assertEquals(strings[R.string.reader_pdf_error_corrupted_detail], presentation.detail)
        assertEquals(PdfErrorPrimaryAction.RETRY_OPEN, presentation.primaryAction)
        assertTrue(presentation.showRetryOpen)
        assertFalse(presentation.showRedownload)
        assertTrue(presentation.showOpenExternal)
    }

    @Test
    fun resolvePdfErrorPresentation_preservesRendererDetailAndMissingCopy() {
        val missing = resolvePdfErrorPresentation(
            kind = PdfErrorKind.MISSING,
            rawDetail = "PDF 文件不存在：paper.pdf",
            canRedownload = true,
            strings = strings
        )
        assertEquals(strings[R.string.reader_pdf_error_missing_title], missing.title)
        assertEquals("PDF 文件不存在：paper.pdf", missing.detail)
        assertEquals(PdfErrorPrimaryAction.REDOWNLOAD, missing.primaryAction)

        val fallback = resolvePdfErrorPresentation(
            kind = PdfErrorKind.MISSING,
            rawDetail = "",
            canRedownload = false,
            strings = strings
        )
        assertEquals(strings[R.string.reader_pdf_error_missing_detail], fallback.detail)
    }

    // ------------------------------------------------------------------
    // Adaptive top bar
    // ------------------------------------------------------------------

    @Test
    fun resolvePdfTopBarLayout_keepsControlsInlineOnWideExpandedPanes() {
        val wide = resolvePdfTopBarLayout(paneWidthDp = 700, isExpandedScreen = true)
        assertTrue(wide.inlineBilingualCapsule)
        assertTrue(wide.showToggleLabels)
        assertTrue(wide.inlineModeToggles)
        assertTrue(wide.inlineNightInvert)

        val medium = resolvePdfTopBarLayout(paneWidthDp = 560, isExpandedScreen = true)
        assertFalse("Capsule moves to the second row", medium.inlineBilingualCapsule)
        assertTrue(medium.showToggleLabels)
        assertTrue(medium.inlineModeToggles)
        assertTrue(medium.inlineNightInvert)

        // 58% of an 840 dp inner display: labels no longer fit, icon toggles still do.
        val splitPane = resolvePdfTopBarLayout(paneWidthDp = 487, isExpandedScreen = true)
        assertFalse(splitPane.inlineBilingualCapsule)
        assertFalse(splitPane.showToggleLabels)
        assertTrue(splitPane.inlineModeToggles)
        assertTrue(splitPane.inlineNightInvert)
    }

    @Test
    fun resolvePdfTopBarLayout_shedsLowFrequencyControlsOnNarrowPanes() {
        val narrow = resolvePdfTopBarLayout(paneWidthDp = 400, isExpandedScreen = true)
        assertFalse(narrow.inlineBilingualCapsule)
        assertFalse(narrow.showToggleLabels)
        assertFalse("Spread / split toggles move into overflow", narrow.inlineModeToggles)
        assertFalse("Night invert moves into overflow", narrow.inlineNightInvert)

        val compact = resolvePdfTopBarLayout(paneWidthDp = 400, isExpandedScreen = false)
        assertFalse(compact.inlineBilingualCapsule)
        assertFalse(compact.inlineModeToggles)
        assertFalse(compact.inlineNightInvert)

        val compactWide = resolvePdfTopBarLayout(paneWidthDp = 700, isExpandedScreen = false)
        assertFalse("Compact screens never inline the capsule", compactWide.inlineBilingualCapsule)
        assertFalse(compactWide.inlineModeToggles)
        assertTrue(compactWide.inlineNightInvert)
    }
}
