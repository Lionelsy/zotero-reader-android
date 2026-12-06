package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Supplement to [AttachmentNameMatcherStrictTest] for more "similar but not equivalent" stems.
 *
 * The contract distinguishes:
 * - R1/R2/R3: exact, NFC/case-only, or same suffix with an equivalent (formatting-only) stem,
 * - R4: same suffix but only *stem containment* (`Paper_v2.pdf` for `Paper.pdf`), which must be
 *   refused for automatic selection even when it is the only/largest candidate,
 * - NONE: a different suffix or too-short stem is not even "similar".
 *
 * Every refused selection must carry the real candidate names and must never fall back to size.
 */
class StemSimilarityRefusalRegressionTest {

    private val strings = ResourceFileAppStrings()

    private fun candidate(
        id: String,
        name: String,
        size: Long = 100L,
        mime: String = "application/pdf"
    ) = MatchCandidate(
        id = id,
        name = name,
        sizeBytes = size,
        isFolder = false,
        mimeType = mime
    )

    private fun refusal(outcome: MatchOutcome): MatchOutcome.NoMatch {
        assertTrue("Expected a refusal, got: $outcome", outcome is MatchOutcome.NoMatch)
        return outcome as MatchOutcome.NoMatch
    }

    @Test
    fun commonSimilarSuffixesAreOnlyR4AndAreRefused() {
        val similarNames = listOf(
            "Paper_v2.pdf",
            "Paper-final.pdf",
            "Paper (1).pdf",
            "Papers.pdf",
            "Paper2.pdf",
            "Paper_补充材料.pdf",
            "paper supplement.pdf"
        )

        similarNames.forEach { name ->
            assertEquals(
                "$name is stem-containment only, not an equivalent stem",
                NameMatchRank.R4,
                AttachmentNameMatcher.rankForSelection("Paper.pdf", name)
            )

            val refused = refusal(
                AttachmentNameMatcher.selectUnique("Paper.pdf", listOf(candidate("c", name)))
            )
            assertEquals(
                "$name must be refused with the wrong-name reason",
                AttachmentMatchFailureReason.WRONG_NAME_ONLY,
                refused.reason
            )
            assertEquals("$name must be reported to the user", listOf(name), refused.candidateNames)
        }
    }

    @Test
    fun aSingleSimilarCandidateIsRefusedRegardlessOfItsSize() {
        val refused = refusal(
            AttachmentNameMatcher.selectUnique(
                "Paper.pdf",
                listOf(candidate("huge", "Paper_v2.pdf", size = Long.MAX_VALUE))
            )
        )
        assertEquals(AttachmentMatchFailureReason.WRONG_NAME_ONLY, refused.reason)
        assertEquals(listOf("Paper_v2.pdf"), refused.candidateNames)
    }

    @Test
    fun aTinyExactCandidateBeatsAnEnormousSimilarOne() {
        val outcome = AttachmentNameMatcher.selectUnique(
            "Paper.pdf",
            listOf(
                candidate("exact", "Paper.pdf", size = 1L),
                candidate("huge", "Paper_v2.pdf", size = Long.MAX_VALUE)
            )
        )

        assertEquals(
            "size must never promote an R4 candidate",
            "exact",
            (outcome as MatchOutcome.Selected).candidate.id
        )
    }

    @Test
    fun oneEquivalentFormattingVariantWinsOverManySimilarNames() {
        val outcome = AttachmentNameMatcher.selectUnique(
            "Paper.pdf",
            listOf(
                candidate("format", "Paper .pdf"),      // R3
                candidate("v2", "Paper_v2.pdf"),        // R4
                candidate("plural", "Papers.pdf")       // R4
            )
        )

        assertEquals("format", (outcome as MatchOutcome.Selected).candidate.id)
    }

    @Test
    fun caseOnlyVariantStillSelectsWhenItIsTheOnlyEquivalentCandidate() {
        val outcome = AttachmentNameMatcher.selectUnique(
            "Paper.pdf",
            listOf(
                candidate("case", "paper.PDF"),
                candidate("similar", "Paper_v2.pdf")
            )
        )

        assertEquals("case", (outcome as MatchOutcome.Selected).candidate.id)
    }

    @Test
    fun differentSuffixIsNotEvenStemSimilarity() {
        assertEquals(
            NameMatchRank.NONE,
            AttachmentNameMatcher.rankForSelection("Paper.pdf", "Paper.docx")
        )
        assertEquals(
            NameMatchRank.NONE,
            AttachmentNameMatcher.rankForSelection("Paper.pdf", "Paper.pdf.bak")
        )
        assertEquals(
            NameMatchRank.NONE,
            AttachmentNameMatcher.rankForSelection("Paper.pdf", "Paper")
        )
    }

    @Test
    fun accentDifferencesAreNotEquivalentStems() {
        assertEquals(
            "a diacritic difference is not a formatting-only stem variation",
            NameMatchRank.NONE,
            AttachmentNameMatcher.rankForSelection("Café.pdf", "Cafe_v2.pdf")
        )
        assertEquals(
            NameMatchRank.R1,
            AttachmentNameMatcher.rankForSelection("Café.pdf", "Café.pdf")
        )
    }

    @Test
    fun tooShortStemsCannotMatchByContainment() {
        assertEquals(
            NameMatchRank.NONE,
            AttachmentNameMatcher.rankForSelection("a.pdf", "ab.pdf")
        )
        val refused = refusal(
            AttachmentNameMatcher.selectUnique("a.pdf", listOf(candidate("ab", "ab.pdf")))
        )
        assertEquals(AttachmentMatchFailureReason.WRONG_NAME_ONLY, refused.reason)
    }

    @Test
    fun refusalListsEveryEligibleCandidateIncludingNonSimilarOnes() {
        val refused = refusal(
            AttachmentNameMatcher.selectUnique(
                "Paper.pdf",
                listOf(
                    candidate("similar", "Paper_v2.pdf"),
                    candidate("unrelated", "Other.pdf")
                )
            )
        )
        assertEquals(AttachmentMatchFailureReason.WRONG_NAME_ONLY, refused.reason)
        assertEquals(listOf("Paper_v2.pdf", "Other.pdf"), refused.candidateNames)
    }

    @Test
    fun candidateNamesInTheMessageAreTrimmedDedupedAndBounded() {
        val names = listOf("A.pdf", " A.pdf ", "B.pdf", "C.pdf", "D.pdf")
        val text = AttachmentNameMatcher.formatCandidateNamesForMessage(names, strings)

        assertEquals(
            listOf("A.pdf", "B.pdf", "C.pdf").joinToString(
                strings[R.string.data_onedrive_graph_candidate_list_separator]
            ) + "…",
            text
        )
    }
}
