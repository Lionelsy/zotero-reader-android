package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.FakeOneDriveAuthService
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/**
 * H2-07 red-newapi wiring tests for `OneDriveSignInCancel` (#15-#18): the sequencer freezes the
 * attempt id / clears the pending UI / advances the epoch synchronously, then cancels only that
 * captured attempt off the caller's thread and shows no notice when it did not match.
 */
class OneDriveSignInCancelWiringTest {

    private val strings = ResourceFileAppStrings()

    private lateinit var server: MockWebServer
    private lateinit var fake: PersistentFakeSecretStore
    private lateinit var prefs: AppPreferences
    private lateinit var manager: OneDriveAuthManager
    private var currentTimeMs: Long = 1_700_000_000_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        fake = PersistentFakeSecretStore(strings)
        prefs = AppPreferences.createForTesting(secretStore = fake, strings = strings)
        manager = OneDriveAuthManager(
            prefs = prefs,
            tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
            graphMeEndpoint = server.url("/v1.0/me").toString(),
            strings = strings
        ).apply {
            clock = { currentTimeMs }
            ioDispatcher = Dispatchers.Unconfined
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /**
     * #15: `begin` captures the pending attempt id, clears the pending UI and advances the epoch
     * synchronously before any suspension; `run` then writes the marker, does the conditional
     * cancel on the injected IO dispatcher and only then shows the notice.
     */
    @Test
    fun begin_capturesAttemptIdClearsUiAndAdvancesEpochBeforeAnySuspension() = runTest {
        val order = mutableListOf<String>()
        val auth = H207WiringRecordingAuth(
            pendingId = 41L,
            conditionalResult = true,
            order = order
        )
        var uiPending = true
        var epoch = 0L
        var ioDispatches = 0
        val markerCalls = mutableListOf<Pair<Long, Long>>()

        val job = OneDriveSignInCancel.begin(
            scope = this,
            auth = auth,
            clearPendingUi = {
                uiPending = false
                order += "ui"
            },
            nextAttemptEpoch = {
                epoch += 1
                order += "epoch"
                epoch
            },
            writeAttemptMarker = { value, expectedEpoch ->
                markerCalls += value to expectedEpoch
                order += "marker:$value:$expectedEpoch"
            },
            onCancelled = { order += "notice" },
            ioDispatcher = H207WiringCountingDispatcher { ioDispatches++ }
        )

        // begin returned before the test dispatcher ran the launched coroutine.
        assertFalse(uiPending)
        assertEquals(1L, epoch)
        assertEquals(listOf("ui", "epoch"), order.toList())
        assertTrue(markerCalls.isEmpty())
        assertTrue(auth.conditionalCalls.isEmpty())
        assertEquals(0, auth.zeroArgCalls)
        assertEquals(0, ioDispatches)

        withTimeout(5_000) { job.join() }

        assertEquals(
            listOf("ui", "epoch", "marker:0:1", "cancel:41", "notice"),
            order.toList()
        )
        assertEquals(listOf(41L), auth.conditionalCalls.toList())
        assertEquals(0, auth.zeroArgCalls)
        assertEquals(1, ioDispatches)
    }

    /**
     * #16: an old cancel paused inside the marker write must not clear the UI, epoch or PKCE of a
     * sign-in started while it was paused; it shows no notice and the new callback still completes.
     */
    @Test
    fun staleCancel_pausedThenResumedAfterNewSignIn_leavesItIntactAndCallbackCompletes() = runTest {
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idA = manager.pendingOAuthAttemptId()

        var uiPending = true
        var epoch = 0L
        var persistedMarker: Long? = null
        var notices = 0
        val markerCalls = mutableListOf<Pair<Long, Long>>()
        val gate = CompletableDeferred<Unit>()
        val markerEntered = CompletableDeferred<Unit>()
        var job: Job? = null

        try {
            val beginJob = OneDriveSignInCancel.begin(
                scope = this,
                auth = manager,
                clearPendingUi = { uiPending = false },
                nextAttemptEpoch = {
                    epoch += 1
                    epoch
                },
                writeAttemptMarker = { value, expectedEpoch ->
                    markerCalls += value to expectedEpoch
                    markerEntered.complete(Unit)
                    gate.await()
                    if (epoch == expectedEpoch) persistedMarker = value
                },
                onCancelled = { notices++ },
                ioDispatcher = StandardTestDispatcher(testScheduler)
            )
            job = beginJob

            // begin returned synchronously: UI cleared, epoch advanced, no notice yet.
            assertFalse(uiPending)
            assertEquals(1L, epoch)
            assertEquals(0, notices)

            withTimeout(5_000) { markerEntered.await() }

            // A new sign-in starts while the old cancel is paused in the marker write.
            manager.buildAuthorizeUrl("client-a").getOrThrow()
            val idB = manager.pendingOAuthAttemptId()
            val verifierB = prefs.oneDrivePkceCodeVerifier
            val stateB = prefs.oneDriveOAuthState!!
            val createdAtB = prefs.oneDriveOAuthStateCreatedAt
            assertTrue("New attempt id must be newer: idA=$idA idB=$idB", idB > idA)

            epoch = 2L
            persistedMarker = 1_700_000_222_000L
            uiPending = true

            gate.complete(Unit)
            withTimeout(5_000) { beginJob.join() }

            assertEquals(1_700_000_222_000L, persistedMarker)
            assertTrue("Old cancel must not clear the new sign-in's pending UI", uiPending)
            assertEquals(0, notices)
            assertEquals(listOf(0L to 1L), markerCalls.toList())
            assertEquals(idB, manager.pendingOAuthAttemptId())
            assertEquals(verifierB, prefs.oneDrivePkceCodeVerifier)
            assertEquals(stateB, prefs.oneDriveOAuthState)
            assertEquals(createdAtB, prefs.oneDriveOAuthStateCreatedAt)
            assertTrue(manager.hasActiveOAuthSession())

            server.enqueue(MockResponse().setResponseCode(200).setBody(H207_WIRING_TOKEN_B))
            server.enqueue(MockResponse().setResponseCode(200).setBody(H207_WIRING_PROFILE_B))
            val result = manager.handleAuthCallbackUrl(h207WiringCallback(stateB))
            assertTrue(
                "New sign-in callback must complete: ${result.exceptionOrNull()}",
                result.isSuccess
            )
            assertEquals("b-access", prefs.oneDriveAccessToken)
            assertEquals("b@example.com", prefs.oneDriveAccountEmail)
            assertEquals(0L, manager.pendingOAuthAttemptId())
            assertFalse(manager.hasActiveOAuthSession())
        } finally {
            gate.complete(Unit)
            job?.cancelAndJoin()
        }
    }

    /**
     * #17: when no attempt is pending, the sequencer still writes the zero marker and calls only
     * the conditional cancel with id 0, never the legacy zero-argument one, and shows no notice.
     */
    @Test
    fun missingAttemptId_stillClearsMarkerButCallsOnlyConditionalCancel() = runTest {
        val auth = H207WiringRecordingAuth(pendingId = 0L, conditionalResult = false)
        val markerCalls = mutableListOf<Pair<Long, Long>>()
        var notices = 0
        var epoch = 0L

        val cancel = OneDriveSignInCancel.prepare(
            auth = auth,
            clearPendingUi = {},
            nextAttemptEpoch = {
                epoch += 1
                epoch
            },
            writeAttemptMarker = { value, expectedEpoch ->
                markerCalls += value to expectedEpoch
            },
            onCancelled = { notices++ },
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )
        cancel.run()

        assertEquals(listOf(0L to epoch), markerCalls.toList())
        assertEquals(listOf(0L), auth.conditionalCalls.toList())
        assertEquals(0, auth.zeroArgCalls)
        assertEquals(0, notices)
    }

    /**
     * #18: `prepare` freezes the pending id; even after the auth layer's pending id moves on, the
     * stale captured id is passed to the conditional cancel, the legacy zero-argument cancel is
     * never called and no notice is shown.
     */
    @Test
    fun staleAttemptId_neverCallsLegacyZeroArgCancelAndNeverShowsNotice() = runTest {
        val auth = H207WiringRecordingAuth(pendingId = 7L, conditionalResult = false)
        val markerCalls = mutableListOf<Pair<Long, Long>>()
        var notices = 0
        var epoch = 0L

        val cancel = OneDriveSignInCancel.prepare(
            auth = auth,
            clearPendingUi = {},
            nextAttemptEpoch = {
                epoch += 1
                epoch
            },
            writeAttemptMarker = { value, expectedEpoch ->
                markerCalls += value to expectedEpoch
            },
            onCancelled = { notices++ },
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )
        auth.pendingId = 8L
        cancel.run()

        assertEquals(listOf(7L), auth.conditionalCalls.toList())
        assertEquals(0, auth.zeroArgCalls)
        assertEquals(0, notices)
        assertEquals(listOf(0L to epoch), markerCalls.toList())
    }
}

private const val H207_WIRING_TOKEN_B =
    """{"token_type":"Bearer","expires_in":3600,"access_token":"b-access","refresh_token":"b-refresh","scope":"Files.Read User.Read offline_access"}"""

private const val H207_WIRING_PROFILE_B =
    """{"displayName":"B User","mail":"b@example.com"}"""

private fun h207WiringCallback(state: String): String =
    "zoterood://oauth/callback?code=c&state=$state"

/**
 * Auth service double that records the conditional and zero-argument cancel calls, while its
 * pending id and conditional result can be changed during a test.
 */
private class H207WiringRecordingAuth(
    var pendingId: Long,
    var conditionalResult: Boolean = false,
    var order: MutableList<String>? = null
) : OneDriveAuthService by FakeOneDriveAuthService() {
    val conditionalCalls: MutableList<Long> = mutableListOf()
    var zeroArgCalls: Int = 0
        private set

    override fun pendingOAuthAttemptId(): Long = pendingId

    override fun cancelPendingOAuthSession() {
        zeroArgCalls++
    }

    override fun cancelPendingOAuthSession(attemptId: Long): Boolean {
        conditionalCalls += attemptId
        order?.add("cancel:$attemptId")
        return conditionalResult
    }
}

/**
 * Coroutine dispatcher that runs dispatched blocks synchronously and counts how many times it was
 * asked to dispatch (used only for the non-suspending conditional cancel call).
 */
private class H207WiringCountingDispatcher(
    private val onDispatch: () -> Unit
) : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        onDispatch()
        block.run()
    }
}
