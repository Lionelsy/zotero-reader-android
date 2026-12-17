package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.ScopedDownloadCanceller
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Kind
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Behaviour tests for the detail-open request seams:
 *
 * - a repeat open of the attachment already in flight answers from the coordinator before it can
 *   reach `beginReaderRequest`, and only refines where the open lands ([openReaderRequestUnlessInFlight]);
 * - a genuinely superseding request aborts only the superseded operation's owned job through the
 *   scoped canceller, never whole-key cancelling the target, and refreshes offline truth after
 *   that abort ([abortSupersededReaderRequest]);
 * - cancelling an open ends only this ViewModel's OPEN request and forgets its landing page;
 *   another owner's SWITCH request for the same key stays alive ([endCancelledOpenRequest]).
 *
 * The coordinator itself is covered by `ReaderRequestCoordinatorTest` and
 * `ReaderRequestCancellationTest`; the top bar and picker UI are exercised on device by
 * `DetailDownloadActionUiTest`.
 */
class DetailOpenRequestContractTest {

    private class RecordingScopedService : OneDriveFileService, ScopedDownloadCanceller {
        val events = mutableListOf<String>()
        val cancelOperationCalls = mutableListOf<Pair<String, Job>>()
        val cancelActiveCalls = mutableListOf<String>()
        val cancelDownloadCalls = mutableListOf<String>()

        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(IllegalStateException("unused"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(IllegalStateException("unused"))

        override fun cancelDownload(attachmentKey: String) {
            cancelDownloadCalls += attachmentKey
            events += "cancelDownload:$attachmentKey"
        }

        override fun cancelOperation(attachmentKey: String, ownerJob: Job): Boolean {
            cancelOperationCalls += attachmentKey to ownerJob
            events += "cancelOperation:$attachmentKey"
            return true
        }

        override fun cancelActiveDownload(attachmentKey: String): Boolean {
            cancelActiveCalls += attachmentKey
            events += "cancelActive:$attachmentKey"
            return true
        }

        override fun cancelOperationsOwnedBy(ownerJob: Job): Int = 0
    }

    private class RecordingPlainService : OneDriveFileService {
        val cancelled = mutableListOf<String>()
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(IllegalStateException("unused"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(IllegalStateException("unused"))

        override fun cancelDownload(attachmentKey: String) {
            cancelled += attachmentKey
        }
    }

    @Test
    fun aRepeatOpenOfTheAttachmentAlreadyInFlightNeverReachesBeginReaderRequest() {
        val coordinator = ReaderRequestCoordinator()
        val original = coordinator.begin(Kind.OPEN, "ATTACH")
        val landing = OpenLandingPage(initialPage = null)
        val landings = mapOf("ATTACH" to landing)
        var beginCalls = 0

        val repeat = openReaderRequestUnlessInFlight(
            readerCoordinator = coordinator,
            attachmentKey = "ATTACH",
            activeOpenLandingPages = landings,
            initialPageOverride = 12
        ) {
            beginCalls++
            coordinator.begin(Kind.OPEN, "ATTACH")
        }

        assertNull("the repeat request is answered without beginning a new one", repeat)
        assertEquals(0, beginCalls)
        assertSame("the original open is still the current request", original, coordinator.inFlightFor("ATTACH"))
        assertTrue(coordinator.isCurrent(original))
        assertEquals("the repeat request only refines where the open lands", 12, landing.page)

        // A plain repeat tap must not erase the page the earlier repeat named.
        assertNull(
            openReaderRequestUnlessInFlight(
                readerCoordinator = coordinator,
                attachmentKey = "ATTACH",
                activeOpenLandingPages = landings,
                initialPageOverride = null
            ) {
                beginCalls++
                coordinator.begin(Kind.OPEN, "ATTACH")
            }
        )
        assertEquals(0, beginCalls)
        assertEquals(12, landing.page)

        // Another attachment is a real request and reaches the begin callback.
        var began: ReaderRequestCoordinator.Request? = null
        val next = openReaderRequestUnlessInFlight(
            readerCoordinator = coordinator,
            attachmentKey = "OTHER",
            activeOpenLandingPages = landings,
            initialPageOverride = 3
        ) {
            beginCalls++
            coordinator.begin(Kind.OPEN, "OTHER").also { began = it }
        }
        assertEquals(1, beginCalls)
        assertSame(began, next)
        assertTrue(coordinator.isCurrent(next))
    }

    @Test
    fun aSupersedingRequestAbortsOnlyTheOwnedOperationAndRefreshesOfflineTruth() {
        val coordinator = ReaderRequestCoordinator()
        val previous = coordinator.begin(Kind.OPEN, "OLD")
        val ownerJob: Job = Job()
        val activeOpenJobs = mapOf("OLD" to ownerJob)
        val service = RecordingScopedService()
        val refreshes = mutableListOf<Pair<Job?, String>>()
        val events = mutableListOf<String>()

        val request = abortSupersededReaderRequest(
            readerCoordinator = coordinator,
            kind = Kind.OPEN,
            attachmentKey = "NEW",
            activeOpenAttachmentJobs = activeOpenJobs,
            activePdfSwitchJob = null,
            files = service,
            refreshAfterAbort = { job, key ->
                events += service.events
                events += "refresh:$key"
                refreshes += job to key
            },
            beforeBegin = { events += "cleanup" }
        )

        assertEquals(listOf("OLD" to ownerJob), service.cancelOperationCalls)
        assertTrue(
            "a scoped service must not be whole-key cancelled for a superseding open",
            service.cancelDownloadCalls.isEmpty()
        )
        assertEquals(listOf(ownerJob to "OLD"), refreshes)
        assertEquals(
            "the superseded operation is stopped and offline truth refreshed before cleanup and the new owner begins",
            listOf("cancelOperation:OLD", "refresh:OLD", "cleanup"),
            events
        )
        assertFalse(coordinator.isCurrent(previous))
        assertTrue(coordinator.isCurrent(request))
        assertEquals("NEW", request.attachmentKey)
        assertEquals(Kind.OPEN, request.kind)

        // A superseded switch is owned by the active switch job.
        val switchCoordinator = ReaderRequestCoordinator()
        switchCoordinator.begin(Kind.SWITCH, "OLD_SWITCH")
        val switchJob: Job = Job()
        val switchService = RecordingScopedService()
        val switchRefresh = mutableListOf<Pair<Job?, String>>()
        abortSupersededReaderRequest(
            readerCoordinator = switchCoordinator,
            kind = Kind.OPEN,
            attachmentKey = "NEW",
            activeOpenAttachmentJobs = emptyMap(),
            activePdfSwitchJob = switchJob,
            files = switchService,
            refreshAfterAbort = { job, key -> switchRefresh += job to key }
        )
        assertEquals(listOf("OLD_SWITCH" to switchJob), switchService.cancelOperationCalls)
        assertEquals(listOf(switchJob to "OLD_SWITCH"), switchRefresh)

        // No owner job: the scoped canceller cancels the active transfer for that key only.
        val activeCoordinator = ReaderRequestCoordinator()
        activeCoordinator.begin(Kind.OPEN, "ACTIVE")
        val activeService = RecordingScopedService()
        abortSupersededReaderRequest(
            readerCoordinator = activeCoordinator,
            kind = Kind.OPEN,
            attachmentKey = "NEW",
            activeOpenAttachmentJobs = emptyMap(),
            activePdfSwitchJob = null,
            files = activeService,
            refreshAfterAbort = { _, _ -> }
        )
        assertEquals(listOf("ACTIVE"), activeService.cancelActiveCalls)
        assertTrue(activeService.cancelOperationCalls.isEmpty())
        assertTrue(activeService.cancelDownloadCalls.isEmpty())

        // A plain service keeps the existing whole-key cancellation fallback.
        val plainCoordinator = ReaderRequestCoordinator()
        plainCoordinator.begin(Kind.OPEN, "PLAIN")
        val plainService = RecordingPlainService()
        abortSupersededReaderRequest(
            readerCoordinator = plainCoordinator,
            kind = Kind.OPEN,
            attachmentKey = "NEW",
            activeOpenAttachmentJobs = emptyMap(),
            activePdfSwitchJob = null,
            files = plainService,
            refreshAfterAbort = { _, _ -> }
        )
        assertEquals(listOf("PLAIN"), plainService.cancelled)

        // With nothing in flight, no cancellation or refresh runs.
        val freshCoordinator = ReaderRequestCoordinator()
        val freshService = RecordingScopedService()
        var freshRefreshes = 0
        val fresh = abortSupersededReaderRequest(
            readerCoordinator = freshCoordinator,
            kind = Kind.OPEN,
            attachmentKey = "FIRST",
            activeOpenAttachmentJobs = emptyMap(),
            activePdfSwitchJob = null,
            files = freshService,
            refreshAfterAbort = { _, _ -> freshRefreshes++ }
        )
        assertTrue(freshService.events.isEmpty())
        assertEquals(0, freshRefreshes)
        assertTrue(freshCoordinator.isCurrent(fresh))
    }

    @Test
    fun aCancelledOpenEndsTheRequestAtOnce() {
        val coordinator = ReaderRequestCoordinator()
        val cancelled = coordinator.begin(Kind.OPEN, "ATTACH")
        val openJob: Job = Job()
        val jobs = mutableMapOf("ATTACH" to openJob)
        val landings = mutableMapOf("ATTACH" to OpenLandingPage(7))

        endCancelledOpenRequest(
            attachmentKey = "ATTACH",
            openJob = openJob,
            readerCoordinator = coordinator,
            activeOpenAttachmentJobs = jobs,
            activeOpenLandingPages = landings
        )

        assertNull(
            "a tap right after the cancel must not be taken for the cancelled open",
            coordinator.inFlightFor("ATTACH")
        )
        assertFalse("the cancelled open can no longer publish", coordinator.isCurrent(cancelled))
        assertTrue(jobs.isEmpty())
        assertTrue("the open's landing page is forgotten", landings.isEmpty())

        // Without an open job there is nothing to end: a switch owned elsewhere stays in flight.
        val switchCoordinator = ReaderRequestCoordinator()
        val switchRequest = switchCoordinator.begin(Kind.SWITCH, "ATTACH")
        val switchJobs = mutableMapOf("ATTACH" to openJob)
        val switchLandings = mutableMapOf("ATTACH" to OpenLandingPage(2))
        endCancelledOpenRequest(
            attachmentKey = "ATTACH",
            openJob = null,
            readerCoordinator = switchCoordinator,
            activeOpenAttachmentJobs = switchJobs,
            activeOpenLandingPages = switchLandings
        )
        assertSame(switchRequest, switchCoordinator.inFlightFor("ATTACH"))
        assertTrue(switchJobs.containsKey("ATTACH"))
        assertTrue(switchLandings.containsKey("ATTACH"))

        // An open job passed for a key whose in-flight request is a SWITCH does not finish the switch.
        endCancelledOpenRequest(
            attachmentKey = "ATTACH",
            openJob = openJob,
            readerCoordinator = switchCoordinator,
            activeOpenAttachmentJobs = switchJobs,
            activeOpenLandingPages = switchLandings
        )
        assertTrue(
            "a switch in flight for the same attachment key belongs to another owner",
            switchCoordinator.isCurrent(switchRequest)
        )
    }
}
