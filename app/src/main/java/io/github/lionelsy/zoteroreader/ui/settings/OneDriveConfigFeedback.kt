package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.R

internal fun oneDriveConfigSavedMessage(clientIdBlank: Boolean): Int =
    if (clientIdBlank) R.string.settings_onedrive_path_saved_needs_client_id else R.string.settings_onedrive_config_saved
