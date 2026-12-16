package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.util.SecretRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.text.Normalizer

/**
 * Table-driven tests for the strict selection policy in the "附件匹配" section of
 * `docs/architecture.md`: automatic selection acts only on R1-R3 and refuses the merely similar
 * R4.
 *
 * The point of this class is the negative space: every name that is merely *similar* by stem
 * containment (`Paper_v2.pdf`, `Paper_补充材料.pdf`) must produce `WRONG_NAME_ONLY` with the real
 * candidate names, and size must never be used to break the refusal. Exact / NFC / case-only
 * matches (and the formatting-only stem equivalence) must keep selecting.
 */
class AttachmentNameMatcherStrictTest {

    private val strings = ResourceFileAppStrings()

    private fun wrongNamePdfMessage(vararg candidateNames: String): String =
        strings[R.string.data_onedrive_graph_match_wrong_name_pdf] +
            strings[R.string.data_onedrive_graph_match_candidates_prefix] +
            candidateNames.joinToString(
                strings[R.string.data_onedrive_graph_candidate_list_separator]
            ) +
            strings[R.string.data_onedrive_graph_match_sentence_end]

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
    fun nfcExactName_isR1_andSelected() {
        val expected = Normalizer.normalize("Café_Paper.pdf", Normalizer.Form.NFC)
        val nfd = Normalizer.normalize("Café_Paper.pdf", Normalizer.Form.NFD)

        assertEquals(NameMatchRank.R1, AttachmentNameMatcher.rankForSelection(expected, nfd))
        val outcome = AttachmentNameMatcher.selectUnique(
            expected,
            listOf(candidate("nfd", nfd, size = 10), candidate("other", "OtherBig.pdf", size = 9_000))
        )
        assertEquals("nfd", (outcome as MatchOutcome.Selected).candidate.id)
    }

    @Test
    fun caseOnlyDifference_isR2_andSelectedOnlyWhenUnique() {
        assertEquals(
            NameMatchRank.R2,
            AttachmentNameMatcher.rankForSelection("Paper.pdf", "paper.PDF")
        )
        val selected = AttachmentNameMatcher.selectUnique(
            "Paper.pdf",
            listOf(candidate("case", "paper.PDF"))
        )
        assertEquals("case", (selected as MatchOutcome.Selected).candidate.id)

        val duplicate = AttachmentNameMatcher.selectUnique(
            "Paper.pdf",
            listOf(candidate("a", "paper.pdf"), candidate("b", "PAPER.PDF"))
        )
        assertEquals(
            AttachmentMatchFailureReason.AMBIGUOUS,
            refusal(duplicate).reason
        )
    }

    @Test
    fun sameSuffixWithEquivalentStem_isR3_andSelectable() {
        assertEquals(
            NameMatchRank.R3,
            AttachmentNameMatcher.rankForSelection("Paper.pdf", "Paper .pdf")
        )
        val outcome = AttachmentNameMatcher.selectUnique(
            "Paper.pdf",
            listOf(candidate("format", "Paper .pdf"))
        )
        assertEquals("format", (outcome as MatchOutcome.Selected).candidate.id)

        val duplicate = AttachmentNameMatcher.selectUnique(
            "Paper.pdf",
            listOf(candidate("a", "Paper .pdf"), candidate("b", "Paper .PDF"))
        )
        assertEquals(
            AttachmentMatchFailureReason.AMBIGUOUS,
            refusal(duplicate).reason
        )
    }

    @Test
    fun stemContainment_isOnlyR4_andNeverSelected() {
        assertEquals(
            NameMatchRank.R4,
            AttachmentNameMatcher.rankForSelection("Paper.pdf", "Paper_v2.pdf")
        )
        assertEquals(
            NameMatchRank.R4,
            AttachmentNameMatcher.rankForSelection("Paper.pdf", "Paper_补充材料.pdf")
        )

        val outcome = AttachmentNameMatcher.selectUnique(
            "Paper.pdf",
            listOf(candidate("supplement", "Paper_补充材料.pdf"))
        )
        val refused = refusal(outcome)
        assertEquals(AttachmentMatchFailureReason.WRONG_NAME_ONLY, refused.reason)
        assertEquals(listOf("Paper_补充材料.pdf"), refused.candidateNames)
    }

    @Test
    fun twoStemSimilarCandidates_areRefusedRegardlessOfSize() {
        val outcome = AttachmentNameMatcher.selectUnique(
            "Paper.pdf",
            listOf(
                candidate("v1", "Paper_v1.pdf", size = 100L),
                candidate("v2", "Paper_v2.pdf", size = 200L)
            )
        )
        val refused = refusal(outcome)
        assertEquals(AttachmentMatchFailureReason.WRONG_NAME_ONLY, refused.reason)
        assertEquals(listOf("Paper_v1.pdf", "Paper_v2.pdf"), refused.candidateNames)
    }

    @Test
    fun rankForCache_keepsLegacyStemContainmentEvidence() {
        assertEquals(
            NameMatchRank.R4,
            AttachmentNameMatcher.rankForCache("Paper.pdf", "Paper_v2.pdf")
        )
        assertTrue(AttachmentNameMatcher.rankForCache("Paper.pdf", "Paper_v2.pdf") != NameMatchRank.NONE)
    }

    @Test
    fun differentSuffix_isNone_evenWithEquivalentStem() {
        assertEquals(
            NameMatchRank.NONE,
            AttachmentNameMatcher.rankForSelection("Paper.pdf", "Paper.docx")
        )
    }

    @Test
    fun allNonPdfCandidates_reportNonPdfOnly_withoutCandidateNames() {
        val outcome = AttachmentNameMatcher.selectUnique(
            "Paper.pdf",
            listOf(candidate("txt", "notes.txt", mime = "text/plain"))
        )
        val refused = refusal(outcome)
        assertEquals(AttachmentMatchFailureReason.NON_PDF_ONLY, refused.reason)
        assertTrue(refused.candidateNames.isEmpty())
    }

    @Test
    fun failureMessage_namesTheActualCandidates() {
        val message = OneDriveGraphClient.matchFailureMessage(
            reason = AttachmentMatchFailureReason.WRONG_NAME_ONLY,
            isPdf = true,
            candidateNames = listOf("Paper_v2.pdf", "Paper_补充材料.pdf"),
            strings = strings
        )
        assertEquals(
            wrongNamePdfMessage("Paper_v2.pdf", "Paper_补充材料.pdf"),
            message
        )
    }

    @Test
    fun localOnlyMirrorRefusalUsesTheSameCandidateMessage() {
        val exception = LocalMirrorMatchException(
            reason = AttachmentMatchFailureReason.WRONG_NAME_ONLY,
            candidateNames = listOf("Paper_v2.pdf"),
            isPdf = true,
            strings = strings
        )
        assertEquals(
            wrongNamePdfMessage("Paper_v2.pdf"),
            exception.message
        )
        val message = safeDownloadFailureMessage(
            exception,
            strings
        )
        assertEquals(
            wrongNamePdfMessage("Paper_v2.pdf"),
            message
        )
    }

    @Test
    fun graphWrongNameFailureMessageSurvivesTheSnackbarSanitizer() {
        val message = OneDriveGraphClient.matchFailureMessage(
            reason = AttachmentMatchFailureReason.WRONG_NAME_ONLY,
            isPdf = true,
            candidateNames = listOf("Paper_v2.pdf"),
            strings = strings
        )
        val error = SafeAttachmentNotFoundException(message)

        // Still a FileNotFoundException for the retry classifier, but now explicitly user-safe so
        // the reader snackbar (formatAttachmentError) keeps the actual candidate names.
        assertTrue(error is FileNotFoundException)
        assertEquals(
            wrongNamePdfMessage("Paper_v2.pdf"),
            SecretRedactor.userFacing(error, "fallback must not be used")
        )
    }
}
