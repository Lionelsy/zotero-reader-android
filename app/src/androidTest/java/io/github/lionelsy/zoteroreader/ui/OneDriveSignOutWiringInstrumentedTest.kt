package io.github.lionelsy.zoteroreader.ui

import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Settings sign-out button is wired to [MainViewModel.signOutOneDrive], and that method must
 * hand its report to the snackbar queue and ask for the removal for good rather than the plain
 * `signOut()`. The plain JVM test drives the extracted hand-off; only a real ViewModel can show
 * that the Settings sign-out reaches it.
 *
 * The auth service is wrapped so the outcome is deterministic and the test never ends the app's
 * real session; everything else runs against the app's real dependency graph.
 */
@RunWith(AndroidJUnit4::class)
class OneDriveSignOutWiringInstrumentedTest {

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class RecordingAuthService(
        delegate: OneDriveAuthService,
        private val outcome: OneDriveSignOut
    ) : OneDriveAuthService by delegate {

        var plainSignOuts = 0
        var signOutsForGood = 0

        override fun hasActiveOAuthSession(): Boolean = false

        override suspend fun signOut() {
            plainSignOuts++
        }

        override suspend fun signOutForGood(): OneDriveSignOut {
            signOutsForGood++
            return outcome
        }
    }

    /** The app's dependency graph with only the auth service replaced. */
    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val oneDriveAuth: OneDriveAuthService
    ) : AppDependencies by app

    @Test
    fun theSettingsSignOutQueuesTheRemovalForGood() = runBlocking {
        val auth = RecordingAuthService(app.oneDriveAuth, OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND)
        val viewModel = MainViewModel(Dependencies(app, auth), app)
        try {
            viewModel.signOutOneDrive()

            val queued = withTimeout(15_000) {
                viewModel.currentSnackbar.filterNotNull().first()
            }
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
            assertEquals(
                app.getString(
                    R.string.viewmodel_onedrive_signed_out_storage_left_behind,
                    app.getString(R.string.viewmodel_onedrive_sign_out_retry_promised)
                ),
                queued.snackbar.message
            )
            assertTrue("a report is marked must-read", queued.snackbar.mustRead)
            assertTrue(queued.snackbar.persistent)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }
}
