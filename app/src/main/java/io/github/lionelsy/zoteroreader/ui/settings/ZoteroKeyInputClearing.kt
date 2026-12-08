package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState

internal fun clearsZoteroKeyInputAfter(state: ZoteroKeyValidationUiState): Boolean =
    state is ZoteroKeyValidationUiState.Success
