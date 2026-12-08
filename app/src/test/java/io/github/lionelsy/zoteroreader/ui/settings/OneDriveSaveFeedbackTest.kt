package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.R
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The sentence a save of the OneDrive form reports for the configuration itself.
 *
 * Saving from the screen and signing in both go through `MainViewModel.saveOneDriveConfig`, so the
 * chosen resource is what decides the wording there. A blank client id still saves the path and
 * says how sign-in can be enabled; a filled one confirms the app id together with the path.
 *
 * A changed folder's probe reports separately from `updateLocalMirrorPath`, so a save that changes
 * the folder shows that outcome in addition to this configuration line.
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
