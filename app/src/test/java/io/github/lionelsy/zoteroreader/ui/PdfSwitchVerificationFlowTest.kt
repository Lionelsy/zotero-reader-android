package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.pdf.PdfOpenException
import io.github.lionelsy.zoteroreader.ui.pdf.PdfOpenVerifier
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Behaviour tests for H3-03 verified in-reader attachment switches:
 * [commitSwitchedSessionAfterVerify] keeps the source session and reports a verification
 * failure when the target cannot be opened, abandons without side effects when the request /
 * epoch / generation / live session changed, and on success clears progress, marks the source
 * item read and writes the switched session once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfSwitchVerificationFlowTest {

    private fun attachment(key: String): AttachmentEntity = AttachmentEntity(
        key = key,
        filename = "$key.pdf",
        contentType = "application/pdf"
    )

    /** Fixture mirroring the production call shape of `commitSwitchedSessionAfterVerify`. */
    private inner class SwitchHarness {
        val events = mutableListOf<String>()
        val gens = PdfSessionGenerationSource()
        val coordinator = ReaderRequestCoordinator()
        val source = PdfDocumentSession(
            itemKey = "ITEM",
            itemTitle = "Paper",
            activeAttachment = attachment("SOURCE"),
            filePath = "/cache/SOURCE.pdf",
            sessionGeneration = gens.allocate()
        )
        val attempt: Long = gens.allocate()
        val request: ReaderRequestCoordinator.Request =
            coordinator.begin(ReaderRequestCoordinator.Kind.SWITCH, "TARGET")
        val alternates = listOf(attachment("ALTERNATE"))
        var live: PdfDocumentSession? = source
        var stale: Boolean = false
        var verifyResult: Result<Unit> = Result.success(Unit)
        var onRefreshAlternates: suspend () -> List<AttachmentEntity> = { alternates }
        var onVerify: suspend () -> Unit = {}
        var verifies: Int = 0
        var clears: Int = 0
        var markReadCount: Int = 0
        var writeCalls: Int = 0
        val written = mutableListOf<Pair<PdfDocumentSession, List<AttachmentEntity>>>()
        val verifier = object : PdfOpenVerifier {
            override suspend fun verify(file: File): Result<Unit> {
                verifies++
                events += "verify"
                onVerify()
                return verifyResult
            }
        }
        val verifyOpen: suspend () -> Result<Unit> = { verifier.verify(File("/cache/TARGET.pdf")) }

        suspend fun commit(): PdfSwitchCommitOutcome = commitSwitchedSessionAfterVerify(
            readerCoordinator = coordinator,
            request = request,
            sourceSession = source,
            attemptGeneration = attempt,
            isStaleEpoch = { stale },
            currentSessionGeneration = gens::current,
            refreshAlternates = {
                events += "refresh"
                onRefreshAlternates()
            },
            verifyOpen = verifyOpen,
            readSession = { live },
            clearProgress = {
                clears++
                events += "clear"
            },
            markReadOnOpen = {
                markReadCount++
                events += "markReadOnOpen"
            },
            writeSession = { session, alternatesValue ->
                writeCalls++
                written += session to alternatesValue
                events += "write"
            }
        )
    }

    @Test
    fun corruptedTargetKeepsSourceSessionAndReturnsVerificationFailure() = runTest {
        val h = SwitchHarness()
        val corrupted = PdfOpenException.CorruptedPdfException("corrupt")
        h.verifyResult = Result.failure(corrupted)
        val outcome = h.commit()

        assertTrue(outcome is PdfSwitchCommitOutcome.VerificationFailed)
        assertSame(corrupted, (outcome as PdfSwitchCommitOutcome.VerificationFailed).error)
        assertEquals(listOf("refresh", "verify"), h.events)
        assertEquals(0, h.clears)
        assertEquals(0, h.writeCalls)
        assertEquals(0, h.markReadCount)
        assertSame(h.source, h.live)
    }

    @Test
    fun passwordProtectedTargetAbortsWithoutWritingSessionOrClearingProgress() = runTest {
        val h = SwitchHarness()
        h.verifyResult = Result.failure(
            PdfOpenException.PasswordProtectedException(strings = ResourceFileAppStrings())
        )
        val outcome = h.commit()

        assertTrue(outcome is PdfSwitchCommitOutcome.VerificationFailed)
        assertTrue(
            (outcome as PdfSwitchCommitOutcome.VerificationFailed).error
                is PdfOpenException.PasswordProtectedException
        )
        assertEquals(listOf("refresh", "verify"), h.events)
        assertEquals(0, h.clears)
        assertEquals(0, h.writeCalls)
        assertEquals(0, h.markReadCount)
    }

    @Test
    fun supersededDuringRefreshAbandonsBeforeVerification() = runTest {
        val h = SwitchHarness()
        h.onRefreshAlternates = {
            h.coordinator.begin(ReaderRequestCoordinator.Kind.SWITCH, "NEWER")
            h.alternates
        }
        val outcome = h.commit()

        assertEquals(PdfSwitchCommitOutcome.Abandoned, outcome)
        assertEquals(listOf("refresh"), h.events)
        assertEquals(0, h.verifies)
        assertEquals(0, h.clears)
        assertEquals(0, h.writeCalls)
        assertEquals(0, h.markReadCount)
    }

    @Test
    fun supersededDuringVerificationAbandonsInsteadOfReportingFailure() = runTest {
        val h = SwitchHarness()
        h.onVerify = { h.coordinator.begin(ReaderRequestCoordinator.Kind.SWITCH, "NEWER") }
        h.verifyResult = Result.failure(PdfOpenException.CorruptedPdfException("corrupt"))
        val outcome = h.commit()

        assertEquals(PdfSwitchCommitOutcome.Abandoned, outcome)
        assertFalse(outcome is PdfSwitchCommitOutcome.VerificationFailed)
        assertEquals(listOf("refresh", "verify"), h.events)
        assertEquals(0, h.clears)
        assertEquals(0, h.writeCalls)
        assertEquals(0, h.markReadCount)
    }

    @Test
    fun staleLibraryEpochDuringVerificationAbandons() = runTest {
        val h = SwitchHarness()
        h.onVerify = { h.stale = true }
        val outcome = h.commit()

        assertEquals(PdfSwitchCommitOutcome.Abandoned, outcome)
        assertEquals(listOf("refresh", "verify"), h.events)
        assertEquals(0, h.clears)
        assertEquals(0, h.writeCalls)
        assertEquals(0, h.markReadCount)
    }

    @Test
    fun liveSessionGenerationChangeDuringVerificationAbandons() = runTest {
        val h = SwitchHarness()
        h.onVerify = {
            h.live = h.source.copy(sessionGeneration = h.source.sessionGeneration + 1L)
        }
        val outcome = h.commit()

        assertEquals(PdfSwitchCommitOutcome.Abandoned, outcome)
        assertEquals(listOf("refresh", "verify"), h.events)
        assertEquals(0, h.clears)
        assertEquals(0, h.writeCalls)
        assertEquals(0, h.markReadCount)
    }

    @Test
    fun liveSessionAttachmentChangeDuringVerificationAbandons() = runTest {
        val h = SwitchHarness()
        h.onVerify = { h.live = h.source.copy(activeAttachment = attachment("OTHER")) }
        val outcome = h.commit()

        assertEquals(PdfSwitchCommitOutcome.Abandoned, outcome)
        assertEquals(listOf("refresh", "verify"), h.events)
        assertEquals(0, h.clears)
        assertEquals(0, h.writeCalls)
        assertEquals(0, h.markReadCount)
    }

    @Test
    fun verifiedSwitchClearsProgressThenWritesSessionOnce() = runTest {
        val h = SwitchHarness()
        val outcome = h.commit()

        assertEquals(PdfSwitchCommitOutcome.Committed, outcome)
        assertEquals(listOf("refresh", "verify", "clear", "markReadOnOpen", "write"), h.events)
        assertEquals(1, h.clears)
        assertEquals(1, h.markReadCount)
        assertEquals(1, h.writeCalls)
        val written = h.written.single()
        assertSame(h.source, written.first)
        assertEquals(h.alternates, written.second)
    }
}
