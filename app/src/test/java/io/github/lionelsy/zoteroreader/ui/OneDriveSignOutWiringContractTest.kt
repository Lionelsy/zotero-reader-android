package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.FakeOneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Settings button's sign-out must hand its report to the snackbar queue, and must ask for the
 * removal for good rather than the plain `signOut()`.
 *
 * [MainViewModel] cannot be built on the plain JVM (see `ClearAllDataFlowTest`), so the hand-off is
 * a small suspend function the ViewModel calls; this test drives it with the real [SnackbarQueue]
 * and records which sign-out the auth service was asked for. The notice's wording and timing are
 * covered by `OneDriveSignOutNoticeTest`.
 */
class OneDriveSignOutWiringContractTest {

    private class RecordingAuthService(private val outcome: OneDriveSignOut) :
        OneDriveAuthService by FakeOneDriveAuthService() {

        var plainSignOuts = 0
        var signOutsForGood = 0

        override suspend fun signOut() {
            plainSignOuts++
        }

        override suspend fun signOutForGood(): OneDriveSignOut {
            signOutsForGood++
            return outcome
        }
    }

    private val strings = ResourceFileAppStrings()

    @Test
    fun theSettingsSignOutReportIsQueuedAsAMustReadNotice() = runTest {
        val auth = RecordingAuthService(OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND)
        val queue = SnackbarQueue()

        enqueueOneDriveSignOutNotice(auth, strings, queue)

        val entry = queue.entries.value.single()
        assertEquals(
            "the removal for good is the only sign-out the Settings button may take",
            1,
            auth.signOutsForGood
        )
        assertEquals(
            "a plain sign-out would end the session without making sure it cannot be read back",
            0,
            auth.plainSignOuts
        )
        assertTrue(
            "the queue got the notice that names the consequence",
            entry.snackbar.message.contains("Zotero Key")
        )
        assertTrue("a report is marked must-read", entry.snackbar.mustRead)
        assertTrue(entry.snackbar.persistent)
        assertEquals(SnackbarTiming.UNTIL_DISMISSED, snackbarTiming(entry.snackbar))
    }
}
