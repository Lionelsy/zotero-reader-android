package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.FakeOneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the user is told after signing out of OneDrive in Settings. The confirmation is the whole
 * truth only while the secure store kept persisting. When the store had to give that up, the Zotero
 * Key will be asked for again, and when the container survived, the deleted session may even come
 * back: both are said here, and the notice stays until it is dismissed and goes ahead of whatever
 * else is waiting in the queue.
 */
class OneDriveSignOutNoticeTest {

    /** The auth service as the Settings button sees it: which way it was asked, and what came back. */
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
    fun aSignOutTheStoreTookIsConfirmedBriefly() = runTest {
        val notice = signOutOneDriveFromSettings(RecordingAuthService(OneDriveSignOut.SIGNED_OUT), strings)

        assertEquals(strings[R.string.viewmodel_onedrive_signed_out], notice.message)
        assertFalse(notice.persistent)
        assertFalse(notice.mustRead)
        assertEquals(SnackbarTiming.SHORT, snackbarTiming(notice))
    }

    @Test
    fun aSignOutThatCostTheSavedCredentialsStaysUntilDismissed() = runTest {
        val notice = signOutOneDriveFromSettings(RecordingAuthService(OneDriveSignOut.SAVED_CREDENTIALS_CLEARED), strings)

        assertEquals(strings[R.string.viewmodel_onedrive_signed_out_storage_cleared], notice.message)
        assertTrue("it names the consequence: the Zotero Key is asked for again", notice.message.contains("Zotero Key"))
        assertTrue(notice.persistent)
        assertTrue("a report: it does not wait behind other messages", notice.mustRead)
        assertEquals(SnackbarTiming.UNTIL_DISMISSED, snackbarTiming(notice))
    }

    @Test
    fun aSignOutWhoseContainerSurvivedSaysTheSessionMayComeBack_andStaysUntilDismissed() = runTest {
        val notice = signOutOneDriveFromSettings(RecordingAuthService(OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND), strings)

        assertEquals(strings[R.string.viewmodel_onedrive_signed_out_storage_left_behind], notice.message)
        assertFalse("nothing has to be entered again while the old credentials can still be read", notice.message.contains("Zotero Key"))
        assertTrue("it names the way out", notice.message.contains(strings[R.string.settings_clear_all_action]))
        assertTrue(notice.persistent)
        assertTrue(notice.mustRead)
        assertEquals(SnackbarTiming.UNTIL_DISMISSED, snackbarTiming(notice))
    }

    @Test
    fun theSettingsButtonNeverTakesThePlainSignOut() = runTest {
        for (outcome in OneDriveSignOut.entries) {
            val auth = RecordingAuthService(outcome)

            signOutOneDriveFromSettings(auth, strings)

            assertEquals("one sign-out for good", 1, auth.signOutsForGood)
            assertEquals(
                "the plain sign-out ends a session without making sure it cannot be read back",
                0,
                auth.plainSignOuts
            )
        }
    }

    @Test
    fun theNoticesAreWordedInEnglishToo() = runTest {
        val english = EnglishTestStrings()

        val cleared = signOutOneDriveFromSettings(RecordingAuthService(OneDriveSignOut.SAVED_CREDENTIALS_CLEARED), english)
        val leftBehind = signOutOneDriveFromSettings(RecordingAuthService(OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND), english)

        assertEquals(english[R.string.viewmodel_onedrive_signed_out_storage_cleared], cleared.message)
        assertEquals(english[R.string.viewmodel_onedrive_signed_out_storage_left_behind], leftBehind.message)
        assertTrue(cleared.message.contains("Zotero Key"))
        assertTrue(leftBehind.message.contains(english[R.string.settings_clear_all_action]))
    }
}
