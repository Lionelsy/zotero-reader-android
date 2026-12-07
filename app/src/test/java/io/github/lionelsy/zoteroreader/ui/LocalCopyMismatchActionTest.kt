package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ui.LocalCopyMismatchAction.CANCEL
import io.github.lionelsy.zoteroreader.ui.LocalCopyMismatchAction.OPEN_ANYWAY
import io.github.lionelsy.zoteroreader.ui.LocalCopyMismatchAction.REDOWNLOAD_FROM_ONEDRIVE
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Which buttons the local-copy mismatch dialog offers. The dialog itself is Compose and only runs
 * on a device; this decision is a pure function so the rule can be stated without one.
 *
 * "仍打开" and "取消" always exist. "改从 OneDrive 重新下载" is the one source-dependent action:
 * a folder-only setup has no OneDrive copy to fetch, so it must not be shown a button that cannot
 * work.
 */
class LocalCopyMismatchActionTest {

    @Test
    fun folderOnlySetupOffersOpenAnywayAndCancelOnly() {
        assertEquals(
            listOf(OPEN_ANYWAY, CANCEL),
            localCopyMismatchActions(hasOneDriveSource = false)
        )
    }

    @Test
    fun aConfiguredOneDriveAddsTheRedownloadChoice() {
        assertEquals(
            listOf(OPEN_ANYWAY, REDOWNLOAD_FROM_ONEDRIVE, CANCEL),
            localCopyMismatchActions(hasOneDriveSource = true)
        )
    }
}
