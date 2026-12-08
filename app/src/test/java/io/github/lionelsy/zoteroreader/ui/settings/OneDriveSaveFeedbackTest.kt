package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.R
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The one sentence a save of the OneDrive form reports.
 *
 * Saving from the screen and signing in both go through `MainViewModel.saveOneDriveConfig`, so the
 * chosen resource is what decides the wording there. A blank client id still saves the path and
 * says how sign-in can be enabled; a filled one confirms the app id together with the path.
 */
class OneDriveSaveFeedbackTest {

    @Test
    fun blankClientIdAsksForTheAppIdBeforeSignIn() {
        assertEquals(
            R.string.settings_onedrive_path_saved_needs_client_id,
            oneDriveConfigSavedMessage(clientIdBlank = true)
        )
    }

    @Test
    fun savedClientIdConfirmsTheAppIdAndThePath() {
        assertEquals(
            R.string.settings_onedrive_config_saved,
            oneDriveConfigSavedMessage(clientIdBlank = false)
        )
    }
}
