package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.ui.pdf.PdfOpenException
import io.github.lionelsy.zoteroreader.ui.pdf.PdfOpenVerifier
import io.github.lionelsy.zoteroreader.ui.pdf.openedPdfSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Behaviour tests for H3-03 PDF open verification: [publishPdfSessionAfterVerify] checks the
 * request/generation/epoch ownership before and after opening the candidate file, and only a
 * verified file clears switch progress, marks the item read and publishes the session.
 * Verification failures still write the `openVerified=false` session but never mark read or
 * clear/mark progress; a superseded or stale attempt abandons without side effects.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfOpenVerificationFlowTest {

    private fun attachment(key: String): AttachmentEntity = AttachmentEntity(
        key = key,
        filename = "$key.pdf",
        contentType = "application/pdf"
    )

    /** Fixture mirroring the production call shape of `publishPdfSessionAfterVerify`. */
    private inner class OpenFlowHarness {
        val events = mutableListOf<String>()
        val coordinator = ReaderRequestCoordinator()
        val gens = PdfSessionGenerationSource()
        val freshAttachment = attachment("FRESH")
        val alternates = listOf(attachment("ALT"))
        var request: ReaderRequestCoordinator.Request =
            coordinator.begin(ReaderRequestCoordinator.Kind.OPEN, "FRESH")
        var attemptGeneration: Long = gens.allocate()
        var stale: Boolean = false
        var verifyResult: Result<Unit> = Result.success(Unit)
        var onRefreshAlternates: suspend () -> List<AttachmentEntity> = { alternates }
        var onVerify: suspend () -> Unit = {}
        var onMarkReadOnOpen: suspend () -> Unit = {}
        var verifies: Int = 0
        var clears: Int = 0
        var markFailedCalls: Int = 0
        var markReadCalls: Int = 0
        val writes = mutableListOf<Triple<AttachmentEntity, List<AttachmentEntity>, Boolean>>()
        val verifier = object : PdfOpenVerifier {
            override suspend fun verify(file: File): Result<Unit> {
                verifies++
                events += "verifyOpen"
                onVerify()
                return verifyResult
            }
        }
        val verifyOpen: suspend () -> Result<Unit> = { verifier.verify(File("/cache/FRESH.pdf")) }

        suspend fun publish(): PdfOpenPublishOutcome = publishPdfSessionAfterVerify(
            readerCoordinator = coordinator,
            request = request,
            isStaleEpoch = { stale },
            attemptGeneration = attemptGeneration,
            currentSessionGeneration = gens::current,
            refreshAttachment = {
                events += "refreshAttachment"
                freshAttachment
            },
            refreshAlternates = {
                events += "refreshAlternates"
                onRefreshAlternates()
            },
            verifyOpen = verifyOpen,
            clearProgress = {
                clears++
                events += "clearProgress"
            },
            markFailedKey = { key ->
                markFailedCalls++
                events += "markFailed:$key"
            },
            markReadOnOpen = {
                markReadCalls++
                events += "markReadOnOpen"
                onMarkReadOnOpen()
            },
            writeSession = { attachmentValue, alternatesValue, openVerified ->
                writes += Triple(attachmentValue, alternatesValue, openVerified)
                events += "write:${attachmentValue.key}:$openVerified"
            }
        )
    }

    @Test
    fun corruptedPdfPublishesUnverifiedSessionWithoutReadMarkOrCard() = runTest {
        val h = OpenFlowHarness()
        h.verifyResult = Result.failure(PdfOpenException.CorruptedPdfException("corrupt"))
        val outcome = h.publish()

        assertEquals(PdfOpenPublishOutcome.Unverified, outcome)
        assertEquals(
            listOf("refreshAttachment", "refreshAlternates", "verifyOpen", "write:FRESH:false"),
            h.events
        )
        assertEquals(0, h.markReadCalls)
        assertEquals(0, h.clears)
        assertEquals(0, h.markFailedCalls)
        assertEquals(1, h.writes.size)
        assertFalse(h.writes.single().third)
    }

    @Test
    fun passwordProtectedPdfFailsVerificationWithoutReadMarkOrCard() = runTest {
        val h = OpenFlowHarness()
        h.verifyResult = Result.failure(
            PdfOpenException.PasswordProtectedException(strings = ResourceFileAppStrings())
        )
        val outcome = h.publish()

        assertEquals(PdfOpenPublishOutcome.Unverified, outcome)
        assertEquals(
            listOf("refreshAttachment", "refreshAlternates", "verifyOpen", "write:FRESH:false"),
            h.events
        )
        assertEquals(0, h.markReadCalls)
        assertEquals(0, h.clears)
        assertEquals(0, h.markFailedCalls)
        assertEquals(1, h.writes.size)
        assertFalse(h.writes.single().third)
    }

    @Test
    fun supersededDuringRefreshAbandonsBeforeVerificationWithNoRead() = runTest {
        val h = OpenFlowHarness()
        h.onRefreshAlternates = {
            h.coordinator.begin(ReaderRequestCoordinator.Kind.OPEN, "B")
            h.alternates
        }
        val outcome = h.publish()

        assertEquals(PdfOpenPublishOutcome.Abandoned, outcome)
        assertEquals(listOf("refreshAttachment", "refreshAlternates"), h.events)
        assertEquals(0, h.verifies)
        assertEquals(0, h.markReadCalls)
        assertEquals(0, h.writes.size)
        assertEquals(0, h.clears)
    }

    @Test
    fun supersededDuringVerificationAbandonsWithoutReadOrSession() = runTest {
        val h = OpenFlowHarness()
        h.onVerify = { h.coordinator.begin(ReaderRequestCoordinator.Kind.OPEN, "B") }
        val outcome = h.publish()

        assertEquals(PdfOpenPublishOutcome.Abandoned, outcome)
        assertEquals(
            listOf("refreshAttachment", "refreshAlternates", "verifyOpen"),
            h.events
        )
        assertEquals(0, h.clears)
        assertEquals(0, h.markFailedCalls)
        assertEquals(0, h.markReadCalls)
        assertEquals(0, h.writes.size)
    }

    @Test
    fun staleLibraryEpochDuringVerificationAbandonsWithoutReadOrSession() = runTest {
        val h = OpenFlowHarness()
        h.onVerify = { h.stale = true }
        val outcome = h.publish()

        assertEquals(PdfOpenPublishOutcome.Abandoned, outcome)
        assertEquals(
            listOf("refreshAttachment", "refreshAlternates", "verifyOpen"),
            h.events
        )
        assertEquals(0, h.clears)
        assertEquals(0, h.markFailedCalls)
        assertEquals(0, h.markReadCalls)
        assertEquals(0, h.writes.size)
    }

    @Test
    fun newerSessionGenerationDuringVerificationAbandonsWithoutReadOrSession() = runTest {
        val h = OpenFlowHarness()
        assertEquals(1L, h.attemptGeneration)
        h.onVerify = { assertEquals(2L, h.gens.allocate()) }
        val outcome = h.publish()

        assertEquals(2L, h.gens.current())
        assertEquals(PdfOpenPublishOutcome.Abandoned, outcome)
        assertEquals(
            listOf("refreshAttachment", "refreshAlternates", "verifyOpen"),
            h.events
        )
        assertEquals(0, h.clears)
        assertEquals(0, h.markFailedCalls)
        assertEquals(0, h.markReadCalls)
        assertEquals(0, h.writes.size)
    }

    @Test
    fun verifyCancellationPropagatesWithoutSessionOrRead() = runTest {
        val h = OpenFlowHarness()
        val cancellation = CancellationException("cancelled")
        h.verifyResult = Result.failure(cancellation)
        var propagated: CancellationException? = null
        try {
            h.publish()
        } catch (c: CancellationException) {
            propagated = c
        }

        assertSame(cancellation, propagated)
        assertEquals(
            listOf("refreshAttachment", "refreshAlternates", "verifyOpen"),
            h.events
        )
        assertEquals(0, h.clears)
        assertEquals(0, h.markFailedCalls)
        assertEquals(0, h.markReadCalls)
        assertEquals(0, h.writes.size)
    }

    @Test
    fun verifiedOpenCommitsInFrozenOrderWithOneReadWrite() = runTest {
        val h = OpenFlowHarness()
        val outcome = h.publish()

        assertEquals(PdfOpenPublishOutcome.Verified, outcome)
        assertEquals(
            listOf(
                "refreshAttachment",
                "refreshAlternates",
                "verifyOpen",
                "clearProgress",
                "markFailed:FRESH",
                "markReadOnOpen",
                "write:FRESH:true"
            ),
            h.events
        )
        assertEquals(1, h.verifies)
        assertEquals(1, h.clears)
        assertEquals(1, h.markFailedCalls)
        assertEquals(1, h.markReadCalls)
        assertEquals(1, h.writes.size)
        val write = h.writes.single()
        assertSame(h.freshAttachment, write.first)
        assertEquals(h.alternates, write.second)
        assertTrue(write.third)
    }

    @Test
    fun retryAfterFailedVerificationMarksReadOnlyOnTheVerifiedAttempt() = runTest {
        val h = OpenFlowHarness()
        h.verifyResult = Result.failure(PdfOpenException.CorruptedPdfException("corrupt"))
        val firstRequest = h.request
        assertEquals(1L, h.attemptGeneration)

        val first = h.publish()
        assertEquals(PdfOpenPublishOutcome.Unverified, first)
        assertEquals(0, h.markReadCalls)
        assertEquals(0, h.clears)
        assertEquals(0, h.markFailedCalls)
        assertEquals(1, h.writes.size)
        assertFalse(h.writes.single().third)
        assertTrue(h.coordinator.finish(firstRequest))

        h.request = h.coordinator.begin(ReaderRequestCoordinator.Kind.OPEN, "FRESH")
        h.attemptGeneration = h.gens.allocate()
        assertEquals(2L, h.attemptGeneration)
        h.verifyResult = Result.success(Unit)

        val second = h.publish()
        assertEquals(PdfOpenPublishOutcome.Verified, second)
        assertEquals(1, h.markReadCalls)
        assertEquals(1, h.clears)
        assertEquals(1, h.markFailedCalls)
        assertEquals(2, h.writes.size)
        assertEquals(1, h.writes.count { it.third })
    }

    @Test
    fun supersessionDuringReadMarkWriteNeverPublishesSession() = runTest {
        val h = OpenFlowHarness()
        h.onMarkReadOnOpen = { h.coordinator.begin(ReaderRequestCoordinator.Kind.OPEN, "B") }
        val outcome = h.publish()

        assertEquals(PdfOpenPublishOutcome.Abandoned, outcome)
        assertEquals(
            listOf(
                "refreshAttachment",
                "refreshAlternates",
                "verifyOpen",
                "clearProgress",
                "markFailed:FRESH",
                "markReadOnOpen"
            ),
            h.events
        )
        assertEquals(1, h.clears)
        assertEquals(1, h.markFailedCalls)
        assertEquals(1, h.markReadCalls)
        assertEquals(0, h.writes.size)
        // Accepted L1 residual: the read mark may already have been written between
        // markReadOnOpen and check4, but no session/card is published after supersession.
    }

    @Test
    fun sessionGenerationSourceAllocatesMonotonically() {
        val gens = PdfSessionGenerationSource()
        assertEquals(0L, gens.current())
        assertEquals(1L, gens.allocate())
        assertEquals(2L, gens.allocate())
        assertEquals(2L, gens.current())
    }

    @Test
    fun openedSessionCarriesOpenVerificationFlagAndGeneration() {
        val item = ItemEntity(key = "ITEM", itemType = "journalArticle", title = "Paper")
        val att = attachment("ATT")

        val opened = openedPdfSession(
            item = item,
            attachment = att,
            filePath = "/cache/ATT.pdf",
            alternateAttachments = listOf(att),
            landingPage = 3,
            showTwoPageSpread = false,
            sessionGeneration = 7L,
            openVerified = false
        )
        assertEquals(7L, opened.sessionGeneration)
        assertFalse(opened.openVerified)
        assertEquals(3, opened.initialPage)
        assertFalse(opened.hasLanded)

        val defaulted = openedPdfSession(
            item = item,
            attachment = att,
            filePath = "/cache/ATT.pdf",
            alternateAttachments = emptyList(),
            landingPage = 3,
            showTwoPageSpread = false
        )
        assertTrue(defaulted.openVerified)
        assertEquals(0L, defaulted.sessionGeneration)
    }

    @Test
    fun publishOutcomeRefreshesCacheOnceForPublishedSessionsAndNeverWhenAbandoned() = runTest {
        val verifiedEvents = mutableListOf<String>()
        val verified = publishOpenedPdfOutcome(
            publish = { PdfOpenPublishOutcome.Verified },
            onVerified = { verifiedEvents += "verified" },
            refreshCache = { verifiedEvents += "refresh" }
        )
        assertTrue(verified)
        assertEquals(listOf("verified", "refresh"), verifiedEvents)

        val unverifiedEvents = mutableListOf<String>()
        val unverified = publishOpenedPdfOutcome(
            publish = { PdfOpenPublishOutcome.Unverified },
            onVerified = { unverifiedEvents += "verified" },
            refreshCache = { unverifiedEvents += "refresh" }
        )
        assertTrue(unverified)
        assertEquals(listOf("refresh"), unverifiedEvents)

        val abandonedEvents = mutableListOf<String>()
        val abandoned = publishOpenedPdfOutcome(
            publish = { PdfOpenPublishOutcome.Abandoned },
            onVerified = { abandonedEvents += "verified" },
            refreshCache = { abandonedEvents += "refresh" }
        )
        assertFalse(abandoned)
        assertEquals(emptyList<String>(), abandonedEvents)
    }
}
