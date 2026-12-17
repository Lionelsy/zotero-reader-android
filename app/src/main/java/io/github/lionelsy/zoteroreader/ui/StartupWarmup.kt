package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.onedrive.OrphanPartSweeper
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Launches the startup `.part` sweep. The service provider is evaluated inside the launched
 * coroutine so the lazy service graph is never forced on the caller's thread before the launch.
 */
internal fun launchOrphanPartSweep(
    scope: CoroutineScope,
    files: () -> OneDriveFileService,
    onFailure: (Throwable) -> Unit
) {
    scope.launch {
        runCatching { (files() as? OrphanPartSweeper)?.sweepOrphanPartFiles() }
            .onFailure(onFailure)
    }
}
