package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * JVM behaviour tests for the P2-21 page-transfer persistence contract: the saved payload carries
 * the format version, the reading-session token, the target attachment key and the source page
 * bounds; malformed, out-of-range, missing-field, old-version and foreign-session payloads all
 * restore as null; the session token is a fresh UUID per ViewModel instance; and a restored
 * transfer maps the target attachment's landing page exactly once while other attachments leave
 * it untouched.
 *
 * `pendingPageTransfer` itself stays a Compose `rememberSaveable` state; these tests drive the
 * pure encode/decode functions, the token-injected Saver the viewer wires to it, and the existing
 * landing/mapping seams. Real Activity recreation and Compose saver wiring are outside JVM reach
 * (`NOT-RUN-DEVICE`).
 */
class PdfPageTransferPersistenceTest {

    private val transfer = PageTransferState(
        targetAttachmentKey = "BI",
        sourcePageIndex = 5,
        sourceTotalPages = 10
    )

    private companion object {
        const val SESSION_A = "session-A"
        const val SESSION_B = "session-B"
        const val SESSION_C = "session-C"
    }

    private fun saveWith(
        saver: Saver<PageTransferState?, List<String>>,
        value: PageTransferState?
    ): List<String>? = with(saver) { with(SaverScope { true }) { save(value) } }

    @Test
    fun encodeDecodeRoundTripsAValidTransferWithVersionAndSessionToken() {
        val encoded = encodePageTransferState(transfer, SESSION_A)

        assertEquals(listOf("v1", "session-A", "BI", "5", "10"), encoded)
        assertEquals(transfer, decodePageTransferState(encoded, SESSION_A))
    }

    @Test
    fun nullTransferEncodesEmptyAndRestoresNull() {
        assertEquals(emptyList<String>(), encodePageTransferState(null, SESSION_A))
        assertNull(decodePageTransferState(emptyList(), SESSION_A))
        assertNull(decodePageTransferState(emptyList(), ""))
    }

    @Test
    fun transferSavedByAnotherSessionIsRejected() {
        val encoded = encodePageTransferState(transfer, SESSION_A)

        assertNull(decodePageTransferState(encoded, SESSION_B))
        assertNull(decodePageTransferState(encoded, SESSION_C))
        assertNull(decodePageTransferState(encoded, ""))
        assertNull(decodePageTransferState(encoded, " "))
    }

    @Test
    fun malformedSavedTransfersRestoreNull() {
        val overlongKey = "a".repeat(257)
        val malformed: List<List<String>> = listOf(
            emptyList(),
            listOf("v1", "session-A", "BI", "5"),
            listOf("v1", "session-A", "BI", "5", "10", "extra"),
            listOf("v0", "session-A", "BI", "5", "10"),
            listOf("v2", "session-A", "BI", "5", "10"),
            listOf("2", "session-A", "BI", "5", "10"),
            listOf("v1 ", "session-A", "BI", "5", "10"),
            listOf("v1", "", "BI", "5", "10"),
            listOf("v1", " ", "BI", "5", "10"),
            listOf("v1", "session-B", "BI", "5", "10"),
            listOf("v1", "session-A", "", "5", "10"),
            listOf("v1", "session-A", "   ", "5", "10"),
            listOf("v1", "session-A", "BI X", "5", "10"),
            listOf("v1", "session-A", "BI\n", "5", "10"),
            listOf("v1", "session-A", "BI\u0001", "5", "10"),
            listOf("v1", "session-A", overlongKey, "5", "10"),
            listOf("v1", "session-A", "BI", "abc", "10"),
            listOf("v1", "session-A", "BI", "-1", "10"),
            listOf("v1", "session-A", "BI", "+5", "10"),
            listOf("v1", "session-A", "BI", " 5", "10"),
            listOf("v1", "session-A", "BI", "5.0", "10"),
            listOf("v1", "session-A", "BI", "999999999999", "10"),
            listOf("v1", "session-A", "BI", "5", "0"),
            listOf("v1", "session-A", "BI", "5", "-3"),
            listOf("v1", "session-A", "BI", "5", "abc"),
            listOf("v1", "session-A", "BI", "5", "1000001"),
            listOf("v1", "session-A", "BI", "10", "10"),
            listOf("v1", "session-A", "BI", "40", "40"),
            listOf("v1", "session-A", "BI", "11", "10")
        )

        for (encoded in malformed) {
            assertNull(
                "malformed saved transfer must restore null: $encoded",
                decodePageTransferState(encoded, SESSION_A)
            )
        }
    }

    @Test
    fun invalidTransferStatesAndBlankSessionTokensAreNeverEncoded() {
        val invalidStates = listOf(
            PageTransferState("BI", -1, 10),
            PageTransferState("BI", 10, 10),
            PageTransferState("BI", 11, 10),
            PageTransferState("", 1, 10),
            PageTransferState("BI X", 1, 10),
            PageTransferState("BI\u0001", 1, 10),
            PageTransferState("BI", 1, 0),
            PageTransferState("BI", 1, -3),
            PageTransferState("BI", 1, PAGE_TRANSFER_MAX_PAGES + 1)
        )
        for (state in invalidStates) {
            assertEquals(
                "invalid state must not be encoded: $state",
                emptyList<String>(),
                encodePageTransferState(state, SESSION_A)
            )
        }
        for (blankToken in listOf("", " ", "\t")) {
            assertEquals(
                "blank session token must not encode: '$blankToken'",
                emptyList<String>(),
                encodePageTransferState(transfer, blankToken)
            )
        }
    }

    @Test
    fun boundaryPageValuesRoundTrip() {
        val cases = listOf(
            Triple(PageTransferState("BI", 0, 1), "0", "1"),
            Triple(PageTransferState("X", 999_999, 1_000_000), "999999", "1000000"),
            Triple(PageTransferState("X", 0, 1_000_000), "0", "1000000"),
            Triple(PageTransferState("a".repeat(256), 0, 1_000_000), "0", "1000000")
        )

        for ((state, pageText, totalText) in cases) {
            val encoded = encodePageTransferState(state, SESSION_A)
            assertEquals(5, encoded.size)
            assertEquals("v1", encoded[0])
            assertEquals(SESSION_A, encoded[1])
            assertEquals(state.targetAttachmentKey, encoded[2])
            assertEquals(pageText, encoded[3])
            assertEquals(totalText, encoded[4])
            assertEquals(state, decodePageTransferState(encoded, SESSION_A))
        }
    }

    @Test
    fun saverRoundTripsAcrossRepeatedRecreationsAndClearsAfterConsumption() {
        val saver = pendingPageTransferSaver(SESSION_A)
        val saved = saveWith(saver, transfer)
        assertEquals(listOf("v1", "session-A", "BI", "5", "10"), saved)
        assertEquals(transfer, saver.restore(saved!!))

        var current: PageTransferState? = transfer
        repeat(3) { recreation ->
            val roundTripped = saveWith(saver, current)!!
            assertEquals("recreation ${recreation + 1} saves the same payload", saved, roundTripped)
            current = saver.restore(roundTripped)!!
            assertEquals("recreation ${recreation + 1} restores the same transfer", transfer, current)
        }

        val savedNull = saveWith(saver, null)
        assertEquals(emptyList<String>(), savedNull)
        assertNull(saver.restore(savedNull!!))

        // After the target consumes the transfer the state is cleared, and a later restore is null.
        val consumed = saveWith(saver, null)
        assertEquals(emptyList<String>(), consumed)
        assertNull(saver.restore(consumed!!))
    }

    @Test
    fun saverRejectsASaveFromAnotherSession() {
        val saved = saveWith(pendingPageTransferSaver(SESSION_A), transfer)!!

        assertNull(pendingPageTransferSaver(SESSION_B).restore(saved))
        assertNull(pendingPageTransferSaver(SESSION_C).restore(saved))
        assertNull(pendingPageTransferSaver("").restore(saved))
    }

    @Test
    fun landingSessionTokenIsAFreshUuidPerViewModelInstance() {
        val first = PdfViewerLandingSessionToken()
        val second = PdfViewerLandingSessionToken()

        assertFalse(first.token.isBlank())
        assertEquals(36, first.token.length)
        val parsed = UUID.fromString(first.token)
        assertEquals("the token is in canonical UUID form", first.token, parsed.toString())
        assertEquals("UUID.randomUUID() produces a version 4 UUID", 4, parsed.version())
        assertEquals("repeated reads keep the same token", first.token, first.token)
        assertNotEquals("each ViewModel instance gets a fresh token", first.token, second.token)
        assertNotEquals(SESSION_A, first.token)

        val saved = saveWith(pendingPageTransferSaver(first.token), transfer)!!
        assertEquals(transfer, pendingPageTransferSaver(first.token).restore(saved))
        assertNull(
            "another ViewModel instance's token rejects the saved transfer",
            pendingPageTransferSaver(second.token).restore(saved)
        )
    }

    @Test
    fun recreatedReaderAppliesTheMappedTransferForItsTarget() {
        val saver = pendingPageTransferSaver(SESSION_A)
        val saved = saveWith(saver, PageTransferState("BI", 5, 10))!!
        val restored = saver.restore(saved)
        assertNotNull("the same session token restores the pending transfer", restored)
        val pending = restored!!

        val landing = resolvePdfViewerLanding(
            initialPage = 5,
            totalPages = 20,
            pendingTransfer = pending,
            targetAttachmentKey = "BI"
        )
        assertSame(pending, landing.transfer)
        assertEquals(11, landing.pageIndex)

        // The viewer clears the pending transfer as soon as the target consumed it.
        val consumed: PageTransferState? = if (landing.transfer != null) null else pending
        assertNull(consumed)
        val again = resolvePdfViewerLanding(
            initialPage = 5,
            totalPages = 20,
            pendingTransfer = consumed,
            targetAttachmentKey = "BI"
        )
        assertNull(again.transfer)
        assertEquals(5, again.pageIndex)
    }

    @Test
    fun recreatedReaderAfterLandedSessionResumesTheMappedPageWithoutAPendingTransfer() {
        val attachment = AttachmentEntity(
            key = "BI",
            filename = "bi.pdf",
            contentType = "application/pdf"
        )
        val session = PdfDocumentSession(
            itemKey = "I",
            itemTitle = "T",
            activeAttachment = attachment,
            filePath = "/tmp/bi.pdf",
            initialPage = 5,
            hasLanded = false,
            showSplitNotes = false,
            reloadToken = 0L
        )

        val landed = pdfSessionAfterPageReport(
            session = session,
            attachmentKey = "BI",
            pageIndex = 11,
            totalPages = 20
        )
        assertNotNull(landed)
        val landedSession = landed!!
        assertTrue(landedSession.hasLanded)
        assertEquals(11, landedSession.activeAttachment.lastReadPage)

        val page = resolveSessionLandingPage(landedSession)
        assertEquals(11, page)
        val landing = resolvePdfViewerLanding(
            initialPage = page,
            totalPages = 20,
            pendingTransfer = null,
            targetAttachmentKey = "BI"
        )
        assertNull(landing.transfer)
        assertEquals(11, landing.pageIndex)
    }

    @Test
    fun sourceAttachmentReopenDoesNotConsumeOrChangeThePendingTransfer() {
        val saver = pendingPageTransferSaver(SESSION_A)
        val pending = saver.restore(saveWith(saver, PageTransferState("BI", 5, 10))!!)!!

        val sourceLanding = resolvePdfViewerLanding(
            initialPage = 4,
            totalPages = 10,
            pendingTransfer = pending,
            targetAttachmentKey = "ORIG"
        )
        assertNull(sourceLanding.transfer)
        assertEquals(4, sourceLanding.pageIndex)
        assertEquals(PageTransferState("BI", 5, 10), pending)
        assertEquals(
            "the pending transfer survives a source-attachment landing untouched",
            listOf("v1", "session-A", "BI", "5", "10"),
            saveWith(saver, pending)
        )

        val targetLanding = resolvePdfViewerLanding(
            initialPage = 4,
            totalPages = 20,
            pendingTransfer = pending,
            targetAttachmentKey = "BI"
        )
        assertSame(pending, targetLanding.transfer)
        assertEquals(11, targetLanding.pageIndex)
    }

    @Test
    fun mapTransferredPageOnlyDiffersFromTheUnmappedPageBeyondTheToleranceAndAtNonZeroEndpoints() {
        // |target - source| <= 2: the mapped page is exactly the clamped source page.
        val withinTolerance = listOf(
            Triple(7, 40, 42),
            Triple(7, 40, 39),
            Triple(41, 42, 40),
            Triple(0, 40, 42),
            Triple(5, 10, 12),
            Triple(5, 10, 8),
            Triple(7, 40, 40)
        )
        for ((sourcePage, sourceTotal, targetTotal) in withinTolerance) {
            val unmapped = sourcePage.coerceIn(0, targetTotal - 1)
            assertEquals(
                "within two pages the transfer keeps the exact page ($sourcePage/$sourceTotal -> $targetTotal)",
                unmapped,
                mapTransferredPage(sourcePage, sourceTotal, targetTotal)
            )
        }

        // |target - source| > 2 with a non-zero source page: relative progress differs from the raw page.
        assertEquals(11, mapTransferredPage(5, 10, 20))
        assertEquals(7, mapTransferredPage(5, 10, 13))
        assertEquals(3, mapTransferredPage(5, 10, 7))
        assertNotEquals(5, mapTransferredPage(5, 10, 20))
        assertNotEquals(5, mapTransferredPage(5, 10, 13))
        assertNotEquals(5, mapTransferredPage(5, 10, 7))

        // The cover endpoint has no relative offset to preserve, so both routes agree on page 0.
        val coverMapped = mapTransferredPage(0, 10, 20)
        val coverUnmapped = 0.coerceIn(0, 20 - 1)
        assertEquals(0, coverMapped)
        assertEquals(coverMapped, coverUnmapped)

        // A target without two pages always lands on its only/first page.
        for ((sourcePage, sourceTotal, targetTotal) in listOf(
            Triple(5, 10, 1),
            Triple(5, 10, 0),
            Triple(0, 10, 0)
        )) {
            assertEquals(
                "a target with <= 1 page always maps to 0 ($sourcePage/$sourceTotal -> $targetTotal)",
                0,
                mapTransferredPage(sourcePage, sourceTotal, targetTotal)
            )
        }
    }
}
