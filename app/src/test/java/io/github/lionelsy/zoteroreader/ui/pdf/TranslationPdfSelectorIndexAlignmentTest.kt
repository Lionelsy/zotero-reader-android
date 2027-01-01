package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingEdition
import io.github.lionelsy.zoteroreader.domain.translation.PaperTranslationSelection
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import io.github.lionelsy.zoteroreader.domain.translation.TranslationPdfSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Index/slice alignment regressions for the filename short-marker lookup.
 *
 * U+0130 LATIN CAPITAL LETTER I WITH DOT ABOVE becomes two characters ("i" plus U+0307) under
 * whole-string lower-casing. Any marker occurrence after it is therefore found at a higher
 * index than the same occurrence in the original name, so slicing the original name with that
 * index either ran past its end or cut neighbouring characters. The names below spell U+0130,
 * U+015F, U+03A3 and U+02BC with Kotlin Unicode escapes so editor normalisation cannot change
 * the inputs.
 *
 * The first eight tests fail on the buggy build (the first call throws or asserts the shifted
 * marker text); the next eight pin decisions that must hold before and after the fix.
 *
 * These tests run on the JVM only and depend on the runtime's Unicode lower-case mapping data:
 * the claim that an input which does not throw is classified as it was before the fix is
 * verified against that data and has not been verified on the Android runtime; the continuation
 * and boundary tests appended at the end pin the fixed code's behaviour on that same data.
 */
class TranslationPdfSelectorIndexAlignmentTest {

    private fun item() = ItemEntity(
        key = "ITEM1",
        itemType = "journalArticle",
        title = "Paper"
    )

    private fun att(key: String, filename: String) = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM1",
        filename = filename,
        contentType = "application/pdf",
        tagsJson = "[]",
        isDeleted = false
    )

    private fun readingEditionPdf(
        filename: String,
        isBilingualDual: Boolean = false
    ) = AttachmentEntity(
        key = "ATT1",
        parentItemKey = "ITEM1",
        filename = filename,
        contentType = "application/pdf",
        isBilingualDual = isBilingualDual
    )

    private fun assertClassification(
        filename: String,
        format: TranslationFormat,
        marker: String?,
        hasDual: Boolean,
        hasMono: Boolean
    ) {
        val result = TranslationPdfSelector.classifyFilename(filename)
        assertEquals(
            "format for $filename: expected $format, was ${result.format}",
            format,
            result.format
        )
        assertEquals(
            "marker text for $filename: expected $marker, was ${result.marker}",
            marker,
            result.marker
        )
        assertEquals(
            "hasDual for $filename: expected $hasDual, was ${result.hasDual}",
            hasDual,
            result.hasDual
        )
        assertEquals(
            "hasMono for $filename: expected $hasMono, was ${result.hasMono}",
            hasMono,
            result.hasMono
        )
    }

    @Test
    fun aDottedCapitalIBeforeAShortMarkerDoesNotRunPastTheEnd() {
        // On the buggy build the marker index comes from the lower-cased name, which is longer
        // than the original by one character per U+0130, so every call here throws
        // StringIndexOutOfBoundsException instead of classifying the name.
        assertClassification("\u0130stanbul_mono.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
        assertClassification("\u0130stanbul_dual.pdf", TranslationFormat.DUAL, "_dual", hasDual = true, hasMono = false)
        assertClassification("\u0130leti\u015Fim_dual.pdf", TranslationFormat.DUAL, "_dual", hasDual = true, hasMono = false)
        assertClassification("\u0130stanbul_MONO.pdf", TranslationFormat.MONO, "_MONO", hasDual = false, hasMono = true)
        assertClassification("\u0130\u0130stanbul_mono.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
        assertClassification("non\u0130_mono.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
        assertClassification("non-\u0130stanbul_mono.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
    }

    @Test
    fun aShortMarkerAfterADottedCapitalIReportsItsOwnText() {
        // These names do not throw on the buggy build, which makes them the silent half of the
        // defect: the format is already right, only the marker text is cut from shifted
        // characters ("_ono_" instead of "_mono", "_ono " for the parenthesis suffix, "_ual_"
        // instead of "_dual"). The marker keeps the original name's capitalisation.
        assertClassification("\u0130stanbul_mono_v2.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
        assertClassification("\u0130stanbul_mono_copy.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
        assertClassification("A_\u0130stanbul_mono_v2.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
        assertClassification("\u0130stanbul_mono (1).pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
        assertClassification("\u0130stanbul_dual_v2.pdf", TranslationFormat.DUAL, "_dual", hasDual = true, hasMono = false)
        assertClassification("x\u0130y_dual_copy.pdf", TranslationFormat.DUAL, "_dual", hasDual = true, hasMono = false)
    }

    @Test
    fun siblingShortMarkersAfterADottedCapitalIAreBothDetected() {
        // The dual scan returns before the mono scan, but both findShortMarker calls always run:
        // on the buggy build the mono scan runs past the end of the name.
        assertClassification("\u0130stanbul_dual-mono.pdf", TranslationFormat.DUAL, "_dual", hasDual = true, hasMono = true)
        assertClassification("\u0130stanbul_dual_mono.pdf", TranslationFormat.DUAL, "_dual", hasDual = true, hasMono = true)
    }

    @Test
    fun aZhCnMarkerAtTheEndOfADottedCapitalINameSurvivesTheShortMarkerScan() {
        // The zh-CN regexes are evaluated first, but the short-marker scan still runs before the
        // zh result is returned and threw on the buggy build.
        assertClassification("\u0130stanbul_zh-CN_dual.pdf", TranslationFormat.DUAL, "_zh-CN_dual", hasDual = true, hasMono = false)
        assertClassification("\u0130stanbul_zh-CN_mono.pdf", TranslationFormat.MONO, "_zh-CN_mono", hasDual = false, hasMono = true)
    }

    @Test
    fun continueReadingEditionOfADottedCapitalINameIsResolved() {
        // The stored continue-reading edition goes through resolveContinueReadingEdition, which
        // only falls back to filename classification when isBilingualPdf is false.
        assertEquals(
            "a mono marker after U+0130 must resolve to the single-column edition",
            ContinueReadingEdition.SINGLE_COLUMN,
            resolveContinueReadingEdition(readingEditionPdf("\u0130stanbul_mono.pdf"))
        )
        assertEquals(
            "a dual marker after U+0130 must resolve to the bilingual dual edition",
            ContinueReadingEdition.BILINGUAL_DUAL,
            resolveContinueReadingEdition(readingEditionPdf("\u0130stanbul_dual.pdf"))
        )
        assertEquals(
            "a non-ASCII letter before the marker must not change the dual edition",
            ContinueReadingEdition.BILINGUAL_DUAL,
            resolveContinueReadingEdition(readingEditionPdf("\u0130leti\u015Fim_dual.pdf"))
        )
        assertEquals(
            "a zh-CN mono marker after U+0130 must resolve to the single-column edition",
            ContinueReadingEdition.SINGLE_COLUMN,
            resolveContinueReadingEdition(readingEditionPdf("\u0130stanbul_zh-CN_mono.pdf"))
        )
    }

    @Test
    fun selectionOfADottedCapitalINameCarriesTheAccurateMarker() {
        val mono = att("MONO", "\u0130stanbul_mono.pdf")
        val result = TranslationPdfSelector.select(item(), listOf(mono))
        assertTrue(
            "a live non-supplement PDF with a mono filename marker must be Selected, was $result",
            result is PaperTranslationSelection.Selected
        )
        val selected = result as PaperTranslationSelection.Selected
        assertEquals(
            "the selected target must be the dotted-capital-I attachment",
            listOf("MONO"),
            selected.targets.map { it.key }
        )
        assertEquals(
            "a filename marker selection must report FILENAME_MARKER evidence",
            TranslationEvidence.FILENAME_MARKER,
            selected.evidence
        )
        assertEquals(
            "the selected format must be MONO",
            listOf(TranslationFormat.MONO),
            selected.formats
        )
        val candidate = selected.candidates.single()
        assertEquals(
            "the candidate format must be MONO",
            TranslationFormat.MONO,
            candidate.format
        )
        assertEquals(
            "the candidate marker must be the name's own _mono token, not a shifted slice",
            "_mono",
            candidate.marker
        )
    }

    @Test
    fun selectionOfAMisalignedMarkerNameCarriesTheAccurateMarker() {
        val dual = att("DUAL", "\u0130stanbul_dual_copy.pdf")
        val result = TranslationPdfSelector.select(item(), listOf(dual))
        assertTrue(
            "a live non-supplement PDF with a dual filename marker must be Selected, was $result",
            result is PaperTranslationSelection.Selected
        )
        val selected = result as PaperTranslationSelection.Selected
        assertEquals(
            "the selected target must be the dotted-capital-I attachment",
            listOf("DUAL"),
            selected.targets.map { it.key }
        )
        assertEquals(
            "a filename marker selection must report FILENAME_MARKER evidence",
            TranslationEvidence.FILENAME_MARKER,
            selected.evidence
        )
        assertEquals(
            "the selected format must be DUAL",
            listOf(TranslationFormat.DUAL),
            selected.formats
        )
        val candidate = selected.candidates.single()
        assertEquals(
            "the candidate format must be DUAL",
            TranslationFormat.DUAL,
            candidate.format
        )
        assertEquals(
            "the candidate marker must be the name's own _dual token, not a shifted slice",
            "_dual",
            candidate.marker
        )
    }

    @Test
    fun everyLetterThatChangesWhenLowerCasedKeepsTheMarkerFindable() {
        val lowerChanging = mutableListOf<Int>()
        for (codePoint in 0..0x10FFFF) {
            if (codePoint in 0xD800..0xDFFF) continue // surrogates are not code points
            if (Character.toLowerCase(codePoint) != codePoint) lowerChanging.add(codePoint)
        }
        // Self-checks that the generated inputs really cover the cases this defect hinges on:
        // U+0130, which expands under whole-string lower-casing, and at least one supplementary
        // plane letter, which "a" + codePoint would turn into digits and Char.toChar() would
        // truncate into an unrelated BMP character.
        assertTrue("U+0130 must be among the generated inputs", 0x130 in lowerChanging)
        assertTrue(
            "the generated inputs must include supplementary-plane letters",
            lowerChanging.any { it > 0xFFFF }
        )

        lowerChanging.forEach { codePoint ->
            val letter = String(Character.toChars(codePoint))
            assertClassification(
                filename = "a" + letter + "_mono_v2.pdf",
                format = TranslationFormat.MONO,
                marker = "_mono",
                hasDual = false,
                hasMono = true
            )
            assertClassification(
                filename = "a" + letter + "_dual (1).pdf",
                format = TranslationFormat.DUAL,
                marker = "_dual",
                hasDual = true,
                hasMono = false
            )
        }
    }

    @Test
    fun aNameWhoseLowercaseKeepsItsLengthIsClassifiedAsBefore() {
        // Names without an expanding letter must keep the exact old classification: marker text
        // with the original capitalisation, keep the leading separator, and the negated control.
        assertClassification("Paper_MONO_v2.pdf", TranslationFormat.MONO, "_MONO", hasDual = false, hasMono = true)
        assertClassification("paper_mono.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
        assertClassification("mono.pdf", TranslationFormat.MONO, "mono", hasDual = false, hasMono = true)
        assertClassification("Paper-dual (1).pdf", TranslationFormat.DUAL, "-dual", hasDual = true, hasMono = false)
        assertClassification("non-mono.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
    }

    @Test
    fun anUnknownSuffixAfterAShortMarkerStaysUnclassified() {
        // "_extra" is neither a version/copy suffix nor a sibling format token, so the marker is
        // refused and the text handed back stays null. The fixed lookup gives U+0130 a position
        // of its own, so the name with U+0130 is classified like the one without it.
        assertClassification("\u0130stanbul_mono_extra.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        assertClassification("Paper_mono_extra.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
    }

    @Test
    fun theNegationDecisionIsUnchangedByADottedCapitalI() {
        // Whole-string lower-casing turns U+0130 followed by "non" into "i" + U+0307 + "non";
        // the combining dot is a token separator, so the last token is the negation word and the
        // marker is skipped. Deciding on the whole-string lower-cased slice keeps that verdict.
        assertClassification("\u0130non_mono.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        assertClassification("Host_\u0130non_mono.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        assertClassification("\u0130no_mono.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        assertClassification("\u0130not_dual.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        assertClassification("\u0130stanbul_non_mono.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
    }

    @Test
    fun aZhCnMarkerStillWinsOverAMisalignedShortMarker() {
        // On the buggy build the short-marker scan inside these names returns shifted text
        // ("_ual_", "_ono_"); the zh-CN match must still win, with its own original-case text.
        assertClassification("\u0130stanbul_zh-CN_dual_v2.pdf", TranslationFormat.DUAL, "_zh-CN_dual", hasDual = true, hasMono = false)
        assertClassification("\u0130stanbul_zh-CN_mono_v2.pdf", TranslationFormat.MONO, "_zh-CN_mono", hasDual = false, hasMono = true)
    }

    @Test
    fun theBilingualFlagStillWinsOverTheFilenameMarkers() {
        // The stored bilingual_dual flag is the only reason resolveContinueReadingEdition returns
        // early here; without it the single-column filename marker would decide the edition.
        assertEquals(
            "isBilingualDual=true must win over the mono filename marker after U+0130",
            ContinueReadingEdition.BILINGUAL_DUAL,
            resolveContinueReadingEdition(readingEditionPdf("\u0130stanbul_mono.pdf", isBilingualDual = true))
        )
    }

    @Test
    fun anUpperCaseNegationWordStillNegatesTheMarker() {
        // The text before the marker is lower-cased as a whole string, which turns NON/Non into
        // the negation token. Without that lower-casing the token splitter, which stops at any
        // character outside a-z, 0-9 and the CJK range, would take the whole uppercase word as a
        // separator and leave no negation token, so the marker would be accepted.
        assertClassification("NON-mono.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        assertClassification("Non-mono.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
    }

    @Test
    fun onlyNameSeparatorsBecomePartOfTheMarker() {
        // "." is a valid boundary before the marker but is not one of the separator characters
        // carried into the marker text; "_" is, so the control keeps its underscore.
        assertClassification("Paper.mono.pdf", TranslationFormat.MONO, "mono", hasDual = false, hasMono = true)
        assertClassification("Paper_mono.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
    }

    @Test
    fun aFinalSigmaNextToAMarkerChangesNoDecision() {
        // U+03A3 lower-cases to U+03C3 or final U+03C2 depending on its neighbours in the whole
        // string; neither form is a boundary character, a negation token or a marker letter, so
        // all seven names keep the same verdict before and after the fix. The Greek capital word
        // is ODYSSEUS with every sigma written as the U+03A3 escape.
        assertClassification("a\u03A3mono.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        assertClassification("ΟΔΥ\u03A3\u03A3ΕΥ\u03A3mono.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        assertClassification("a\u03A3_mono.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
        assertClassification("ΟΔΥ\u03A3\u03A3ΕΥ\u03A3_mono.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
        assertClassification("AAA_mono\u03A3.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        assertClassification("AAA_mono_\u03A3.pdf", TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        assertClassification("A\u03A3\u02BC_mono_v2.pdf", TranslationFormat.MONO, "_mono", hasDual = false, hasMono = true)
    }

    // Continuation search: a candidate rejected by a boundary does not end the scan. Before the
    // fix the lower-cased index sat to the right of U+0130, so the first name below ran past the
    // end of the original name when it reached the second dual.

    @Test
    fun theSearchContinuesPastARejectedDualInDualityAfterADottedCapitalI() {
        // "Duality" is a word, not a marker: the dual at index 9 is followed by "i", which is not
        // a boundary, so the scan must move on to the second dual at the end and return its own
        // "_dual". Returning null after the first rejection would lose the DUAL classification.
        assertClassification(
            "\u0130stanbul_duality_dual.pdf",
            TranslationFormat.DUAL,
            "_dual",
            hasDual = true,
            hasMono = false
        )
    }

    @Test
    fun aDualInsideGradualIsRejectedByTheCharacterBeforeIt() {
        // A control without U+0130: the dual inside "gradual" is preceded by "a", not a boundary,
        // so it is rejected and the scan moves on to the final dual. This pins the continuation
        // on a plain ASCII name as well as on the dotted-capital-I name above.
        assertClassification(
            "Paper-gradual_dual.pdf",
            TranslationFormat.DUAL,
            "_dual",
            hasDual = true,
            hasMono = false
        )
    }

    @Test
    fun aDualFollowedByASiblingDualIsAcceptedAtTheFirstHit() {
        // The first dual is followed by the sibling token "_dual", which the sibling rule allows,
        // so it is accepted at the first hit. Before the fix the shifted index cut "_ual_" out of
        // the name; after it the marker text is the first dual's own "_dual".
        assertClassification(
            "\u0130stanbul_dual_dual.pdf",
            TranslationFormat.DUAL,
            "_dual",
            hasDual = true,
            hasMono = false
        )
    }

    // Leading boundary and separator characters: a short marker may sit after a space, a tab,
    // an opening parenthesis or a closing bracket, and only "_- \t" are copied into the marker
    // text.

    @Test
    fun aSpaceBeforeAShortMarkerIsBothABoundaryAndTheSeparator() {
        // A space is a boundary before the marker and also a separator copied into its text:
        // "Paper mono" must classify as MONO with marker " mono". Dropping the space from either
        // character set would turn this common name into UNSPECIFIED or "mono".
        assertClassification(
            "Paper mono.pdf",
            TranslationFormat.MONO,
            " mono",
            hasDual = false,
            hasMono = true
        )
    }

    @Test
    fun aTabBeforeAShortMarkerIsBothABoundaryAndTheSeparator() {
        // U+0009 is treated like the space: it opens the boundary before the marker and becomes
        // the leading separator of the returned marker "\tmono".
        assertClassification(
            "Paper\tmono.pdf",
            TranslationFormat.MONO,
            "\tmono",
            hasDual = false,
            hasMono = true
        )
    }

    @Test
    fun anOpeningParenthesisBeforeAShortMarkerIsABoundaryButNotASeparator() {
        // An opening parenthesis is a valid boundary, so the mono marker is found, but it is not
        // one of the separator characters carried into the marker: the result is "mono".
        assertClassification(
            "Paper(mono.pdf",
            TranslationFormat.MONO,
            "mono",
            hasDual = false,
            hasMono = true
        )
    }

    @Test
    fun aClosingSquareBracketBeforeAShortMarkerIsABoundaryButNotASeparator() {
        // A closing square bracket is a valid boundary, and the preceding token is still "paper"
        // (negation is checked after TAG_SEPARATOR trims the bracket), while the bracket itself
        // is not kept: the marker is "mono".
        assertClassification(
            "[Paper]mono.pdf",
            TranslationFormat.MONO,
            "mono",
            hasDual = false,
            hasMono = true
        )
    }

    @Test
    fun aShortMarkerFollowedDirectlyByAParenthesisedCopyNumberIsAccepted() {
        // "(1)" starts with a boundary character and matches the copy-number suffix even with no
        // space in front of it, and the underscore before "mono" is kept: the marker is "_mono".
        assertClassification(
            "Paper_mono(1).pdf",
            TranslationFormat.MONO,
            "_mono",
            hasDual = false,
            hasMono = true
        )
    }

    @Test
    fun aSpaceSeparatorBeforeDualIsKeptWhenItIsFollowedByAParenthesisedCopyNumber() {
        // The space before "dual" is both the boundary and the separator (" dual"), while the
        // trailing " (1)" is accepted as a copy suffix even though it starts with a space.
        assertClassification(
            "Paper dual (1).pdf",
            TranslationFormat.DUAL,
            " dual",
            hasDual = true,
            hasMono = false
        )
    }

    // Controls for the remaining boundary characters and repeated-marker lookups: "[" and ")"
    // are boundaries like "(" and "]", the first accepted occurrence supplies the marker text,
    // and the continuation search stays case-insensitive after a rejected occurrence.

    @Test
    fun anOpeningSquareBracketBeforeAShortMarkerIsABoundaryButNotASeparator() {
        // "[" is a boundary before the marker and, like "(", is not copied into the marker text.
        // Dropping it from the boundary set turns these names into UNSPECIFIED.
        assertClassification("Paper[mono.pdf", TranslationFormat.MONO, "mono", hasDual = false, hasMono = true)
        assertClassification("[mono.pdf", TranslationFormat.MONO, "mono", hasDual = false, hasMono = true)
        assertClassification("Paper[dual_v2.pdf", TranslationFormat.DUAL, "dual", hasDual = true, hasMono = false)
    }

    @Test
    fun aClosingParenthesisBeforeAShortMarkerIsABoundaryButNotASeparator() {
        // ")" is a boundary before the marker and, like "(", is not copied into the marker text.
        // Dropping it from the boundary set turns these names into UNSPECIFIED.
        assertClassification("Paper)mono.pdf", TranslationFormat.MONO, "mono", hasDual = false, hasMono = true)
        assertClassification("Paper)dual.pdf", TranslationFormat.DUAL, "dual", hasDual = true, hasMono = false)
        assertClassification("Smith (2024)mono_v2.pdf", TranslationFormat.MONO, "mono", hasDual = false, hasMono = true)
    }

    @Test
    fun theFirstAcceptedShortMarkerSuppliesTheReturnedText() {
        // Both occurrences are accepted, the first through the sibling rule and the last at the
        // end of the name. The scan starts from the first hit, so the returned text keeps that
        // hit's own capitalisation and leading separator; starting from the last hit would
        // return "_dual", "_mono" and "_dual" instead.
        assertClassification("Paper_DUAL_dual.pdf", TranslationFormat.DUAL, "_DUAL", hasDual = true, hasMono = false)
        assertClassification("Paper_MONO_mono.pdf", TranslationFormat.MONO, "_MONO", hasDual = false, hasMono = true)
        assertClassification("dual_dual.pdf", TranslationFormat.DUAL, "dual", hasDual = true, hasMono = false)
    }

    @Test
    fun theSearchContinuesPastARejectedDualToAnUpperCaseMarker() {
        // The first dual is rejected (unknown suffix or not at a leading boundary) and the next
        // accepted occurrence is upper-case: the continuation search must stay case-insensitive
        // exactly like the initial lookup and keep that occurrence's own capitalisation.
        assertClassification("Paper_dual_extra_DUAL.pdf", TranslationFormat.DUAL, "_DUAL", hasDual = true, hasMono = false)
        assertClassification("Paper-gradual_DUAL.pdf", TranslationFormat.DUAL, "_DUAL", hasDual = true, hasMono = false)
        assertClassification("Paper_mono_extra_MONO.pdf", TranslationFormat.MONO, "_MONO", hasDual = false, hasMono = true)
        assertClassification("\u0130stanbul_duality_DUAL.pdf", TranslationFormat.DUAL, "_DUAL", hasDual = true, hasMono = false)
    }
}
